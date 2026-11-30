package com.trading.scanner.swing.portfolio;

import com.trading.scanner.swing.SwingDbTestBase;
import com.trading.scanner.swing.data.CorporateActionService.Applied;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class PositionAdjusterDbTest extends SwingDbTestBase {

    private static final LocalDate EX = LocalDate.of(2026, 11, 10);
    private PositionAdjuster adjuster;
    private long portfolio, security;

    @BeforeEach
    void setUp() {
        adjuster = new PositionAdjuster(jdbc);
        long strategy = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config LIMIT 1", Long.class);
        portfolio = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date) VALUES (?, 'P', 'PAPER', 100000, '2026-01-01') RETURNING portfolio_id", Long.class, strategy);
        security = secId("ABC");
    }

    private long action(String type) { return action(security, type); }

    private long action(long sec, String type) {
        return jdbc.queryForObject("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, action_status) VALUES (?,?,'MANUAL',?,'APPLIED') RETURNING corporate_action_id", Long.class, sec, EX, type);
    }

    private long position(long qty, double avg, LocalDate opened, LocalDate closed, String state) { return position(security, qty, avg, opened, closed, state); }

    private long position(long sec, long qty, double avg, LocalDate opened, LocalDate closed, String state) {
        return jdbc.queryForObject("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on, closed_on, stage_state) VALUES (?,?,?,?,?,?,?,?::jsonb) RETURNING position_id",
                Long.class, portfolio, sec, closed == null ? "OPEN" : "CLOSED", qty, avg, opened, closed, state);
    }

    private Applied applied(long actionId, double factor) { return applied(security, actionId, factor); }

    private Applied applied(long sec, long actionId, double factor) { return new Applied(sec, EX, actionId, factor); }

    @Test
    void aSplitMultipliesSharesDividesCostRescalesTheHighestCloseAndResizesWaitingSales() {
        long pos = position(100, 500, EX.minusDays(30), null, "{\"highest_close\":600,\"done_partial\":true}");
        jdbc.update("INSERT INTO swing.sim_trade_order (portfolio_id, security_id, side, order_purpose, planned_for_date, quantity, client_ref, order_status) VALUES (?,?,'SELL','EXIT',?,100,'EXIT1','PLANNED')", portfolio, security, EX);
        assertEquals(1, adjuster.apply(applied(action("SPLIT"), 0.2)));

        var p = jdbc.queryForMap("SELECT quantity, average_cost::float8 AS avg, stage_state::text AS st FROM swing.sim_position WHERE position_id = ?", pos);
        assertEquals(500L, ((Number) p.get("quantity")).longValue());
        assertEquals(100.0, (Double) p.get("avg"), 1e-9, "the money invested is unchanged: 50,000 over 500 shares");
        assertTrue(((String) p.get("st")).contains("120") && ((String) p.get("st")).contains("done_partial"), (String) p.get("st"));
        assertEquals(500L, jdbc.queryForObject("SELECT quantity FROM swing.sim_trade_order WHERE client_ref = 'EXIT1'", Long.class), "a waiting 'sell everything' still sells everything");
        var e = jdbc.queryForMap("SELECT event_type, quantity_change, quantity_after, adjustment_ex_date FROM swing.sim_position_event WHERE position_id = ?", pos);
        assertEquals("CORPORATE_ACTION", e.get("event_type"));
        assertEquals(400L, ((Number) e.get("quantity_change")).longValue());
    }

    @Test
    void aPositionIsAdjustedOnlyOncePerExDate() {
        long pos = position(100, 500, EX.minusDays(30), null, "{}");
        long id = action("SPLIT");
        assertEquals(1, adjuster.apply(applied(id, 0.2)));
        assertEquals(0, adjuster.apply(applied(id, 0.2)));
        assertEquals(500L, jdbc.queryForObject("SELECT quantity FROM swing.sim_position WHERE position_id = ?", Long.class, pos));
    }

    @Test
    void positionsBoughtOnOrAfterTheExDateOrAlreadyClosedAreLeftAlone() {
        long s1 = secId("S1"), s2 = secId("S2"), s3 = secId("S3");
        position(s1, 100, 50, EX, null, "{}");                           // bought on the ex-date at the new price
        position(s2, 100, 50, EX.plusDays(1), null, "{}");
        position(s3, 100, 500, EX.minusDays(30), EX.minusDays(2), "{}"); // sold before the ex-date
        for (long sec : new long[]{s1, s2, s3}) assertEquals(0, adjuster.apply(applied(sec, action(sec, "SPLIT"), 0.2)));
        assertEquals(300L, jdbc.queryForObject("SELECT sum(quantity) FROM swing.sim_position", Long.class));
    }

    @Test
    void aBonusKeepsTheTotalCostAndFractionsLapse() {
        long sa = secId("BA"), sb = secId("BB");
        long a = position(sa, 100, 300, EX.minusDays(5), null, "{}");
        long b = position(sb, 7, 300, EX.minusDays(5), null, "{}");
        adjuster.apply(applied(sa, action(sa, "BONUS"), 2.0 / 3));          // 1 bonus share for every 2
        adjuster.apply(applied(sb, action(sb, "BONUS"), 2.0 / 3));
        assertEquals(150L, jdbc.queryForObject("SELECT quantity FROM swing.sim_position WHERE position_id = ?", Long.class, a));
        assertEquals(10L, jdbc.queryForObject("SELECT quantity FROM swing.sim_position WHERE position_id = ?", Long.class, b), "7 shares become 10.5: the half share lapses");
        assertEquals(7 * 300.0 / 10, jdbc.queryForObject("SELECT average_cost::float8 FROM swing.sim_position WHERE position_id = ?", Double.class, b), 1e-9);
    }

    @Test
    void aConsolidationReducesSharesButNeverToZero() {
        long sa = secId("CA"), sb = secId("CB");
        long a = position(sa, 100, 10, EX.minusDays(5), null, "{}");
        long b = position(sb, 3, 10, EX.minusDays(5), null, "{}");
        adjuster.apply(applied(sa, action(sa, "CONSOLIDATION"), 10));
        adjuster.apply(applied(sb, action(sb, "CONSOLIDATION"), 10));
        assertEquals(10L, jdbc.queryForObject("SELECT quantity FROM swing.sim_position WHERE position_id = ?", Long.class, a));
        assertEquals(100.0, jdbc.queryForObject("SELECT average_cost::float8 FROM swing.sim_position WHERE position_id = ?", Double.class, a), 1e-9);
        assertEquals(1L, jdbc.queryForObject("SELECT quantity FROM swing.sim_position WHERE position_id = ?", Long.class, b), "the position is kept at one share (cash in lieu is not modelled)");
    }

    @Test
    void actionsThatOnlyChangePricesLeaveTheShareCountAlone() {
        position(100, 500, EX.minusDays(30), null, "{\"highest_close\":600}");
        for (String type : new String[]{"RIGHTS", "MERGER", "PRICE_JUMP", "HISTORY_FACTOR", "CAPITAL_REDUCTION"}) {
            assertEquals(0, adjuster.apply(applied(action(type), 0.9)), type);
        }
        assertEquals(100L, jdbc.queryForObject("SELECT quantity FROM swing.sim_position", Long.class));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.sim_position_event", Integer.class));
    }

    @Test
    void forRealMoneyABonusKeepsTheHeldQuantityUntilTheBrokerCreditsTheNewSharesButMovesThePriceBasisAtOnce() {
        jdbc.update("UPDATE swing.portfolio SET trading_mode = 'LIVE' WHERE portfolio_id = ?", portfolio);
        long pos = position(100, 500, EX.minusDays(30), null, "{\"highest_close\":800,\"done_half\":false}");
        jdbc.update("INSERT INTO swing.sim_trade_order (portfolio_id, security_id, side, order_purpose, planned_for_date, quantity, client_ref, order_status) VALUES (?,?,'SELL','EXIT',?,100,'EXITLIVE','PLANNED')", portfolio, security, EX);
        long id = action("BONUS");
        assertEquals(1, adjuster.apply(applied(id, 0.5)));
        var p = jdbc.queryForMap("SELECT quantity, average_cost::float8 AS avg, stage_state->>'highest_close' AS hc, (stage_state->>'credit_expected')::bigint AS expected FROM swing.sim_position WHERE position_id = ?", pos);
        assertEquals(100L, ((Number) p.get("quantity")).longValue(), "the broker has not credited the 100 new shares yet");
        assertEquals(250.0, (Double) p.get("avg"), 1e-9, "cost per share is already the post-bonus one");
        assertEquals(400.0, Double.parseDouble((String) p.get("hc")), 1e-9);
        assertEquals(200L, ((Number) p.get("expected")).longValue());
        assertEquals(100L, jdbc.queryForObject("SELECT quantity FROM swing.sim_trade_order WHERE client_ref = 'EXITLIVE'", Long.class), "a waiting sale is not resized: it can only sell what is held");
        assertTrue(jdbc.queryForObject("SELECT note FROM swing.sim_position_event WHERE position_id = ?", String.class, pos).contains("waiting for the broker"));
        assertEquals(0, adjuster.apply(applied(id, 0.5)), "once per ex-date");
    }

    @Test
    void forPaperTheSharesAreCreditedOnTheExDateAsBefore() {
        long pos = position(100, 500, EX.minusDays(30), null, "{}");
        assertEquals(1, adjuster.apply(applied(action("SPLIT"), 0.2)));
        assertEquals(500L, jdbc.queryForObject("SELECT quantity FROM swing.sim_position WHERE position_id = ?", Long.class, pos));
        assertFalse(jdbc.queryForObject("SELECT jsonb_exists(stage_state, 'credit_expected') FROM swing.sim_position WHERE position_id = ?", Boolean.class, pos));
    }

    @Test
    void aDemergerKeepsTheSharesAndScalesTheCostAndTheHighestCloseAndLeavesWaitingSalesAlone() {
        long pos = position(100, 500, EX.minusDays(30), null, "{\"highest_close\":800,\"done_half\":false}");
        jdbc.update("INSERT INTO swing.sim_trade_order (portfolio_id, security_id, side, order_purpose, planned_for_date, quantity, client_ref, order_status) VALUES (?,?,'SELL','EXIT',?,100,'EXIT2','PLANNED')", portfolio, security, EX);
        long id = action("DEMERGER");
        assertEquals(1, adjuster.apply(applied(id, 0.6)));
        assertEquals(0, adjuster.apply(applied(id, 0.6)), "once per ex-date");
        var p = jdbc.queryForMap("SELECT quantity, average_cost::float8 AS avg, stage_state->>'highest_close' AS hc FROM swing.sim_position WHERE position_id = ?", pos);
        assertEquals(100L, ((Number) p.get("quantity")).longValue());
        assertEquals(300.0, (Double) p.get("avg"), 1e-9);
        assertEquals(480.0, Double.parseDouble((String) p.get("hc")), 1e-9);
        assertEquals(100L, jdbc.queryForObject("SELECT quantity FROM swing.sim_trade_order WHERE client_ref = 'EXIT2'", Long.class));
        assertTrue(jdbc.queryForObject("SELECT note FROM swing.sim_position_event WHERE position_id = ?", String.class, pos).contains("demerger"));
    }

    private long mergerAction() { return jdbc.queryForObject("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, action_status) VALUES (?,?,'MANUAL','MERGER','NEEDS_REVIEW') RETURNING corporate_action_id", Long.class, security, EX); }

    @Test
    void anAcquiredCompanysPositionBecomesAPositionInTheAcquirer() {
        long acquirer = secId("BIGCO");
        long pos = position(100, 500, EX.minusDays(30), null, "{\"highest_close\":600,\"done_partial\":true}");
        jdbc.update("INSERT INTO swing.sim_trade_order (portfolio_id, security_id, side, order_purpose, planned_for_date, quantity, client_ref, order_status) VALUES (?,?,'SELL','EXIT',?,100,'EXIT3','PLANNED')", portfolio, security, EX);
        long id = mergerAction();
        assertEquals(1, adjuster.convertMerger(id, " bigco ", 2, 5, "venky"));   // 2 BIGCO for every 5 held: 100 shares become 40
        var old = jdbc.queryForMap("SELECT position_status, quantity, closed_on FROM swing.sim_position WHERE position_id = ?", pos);
        assertEquals("CLOSED", old.get("position_status"));
        assertEquals(0L, ((Number) old.get("quantity")).longValue());
        var n = jdbc.queryForMap("SELECT quantity, average_cost::float8 AS avg, opened_on, stage_state::text AS st FROM swing.sim_position WHERE security_id = ? AND position_status = 'OPEN'", acquirer);
        assertEquals(40L, ((Number) n.get("quantity")).longValue());
        assertEquals(1250.0, (Double) n.get("avg"), 1e-9, "50,000 over 40 shares");
        assertEquals(EX.minusDays(30), ((java.sql.Date) n.get("opened_on")).toLocalDate());
        assertTrue(((String) n.get("st")).contains("1500") && ((String) n.get("st")).contains("done_partial"), (String) n.get("st"));
        assertEquals("CANCELLED", jdbc.queryForObject("SELECT order_status FROM swing.sim_trade_order WHERE client_ref = 'EXIT3'", String.class));
        assertEquals("APPLIED", jdbc.queryForObject("SELECT action_status FROM swing.corporate_actions WHERE corporate_action_id = ?", String.class, id));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM swing.sim_position_event", Integer.class));
        assertThrows(IllegalArgumentException.class, () -> adjuster.convertMerger(id, "BIGCO", 2, 5, "venky"), "decided only once");
    }

    @Test
    void aLockFollowsAHoldingIntoItsAcquirer() {
        long acquirer = secId("HAVE");
        position(100, 500, EX.minusDays(30), null, "{}");
        jdbc.update("UPDATE swing.sim_position SET auto_sell_locked = TRUE WHERE position_status = 'OPEN'");
        adjuster.convertMerger(mergerAction(), "HAVE", 1, 2, null);
        assertTrue(jdbc.queryForObject("SELECT auto_sell_locked FROM swing.sim_position WHERE security_id = ? AND position_status = 'OPEN'", Boolean.class, acquirer), "the new position is locked as the old one was");
        jdbc.update("UPDATE swing.sim_position SET auto_sell_locked = FALSE WHERE security_id = ?", acquirer);
        long second = jdbc.queryForObject("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, action_status) VALUES (?,?,'MANUAL','MERGER','NEEDS_REVIEW') RETURNING corporate_action_id", Long.class, secId("ZZZ2"), EX);
        position(secId("ZZZ2"), 100, 500, EX.minusDays(30), null, "{}");
        jdbc.update("UPDATE swing.sim_position SET auto_sell_locked = TRUE WHERE security_id = ?", secId("ZZZ2"));
        adjuster.convertMerger(second, "HAVE", 1, 2, null);
        assertTrue(jdbc.queryForObject("SELECT auto_sell_locked FROM swing.sim_position WHERE security_id = ? AND position_status = 'OPEN'", Boolean.class, acquirer), "a lock is kept when the shares join a holding that was not locked");
    }

    @Test
    void aConvertedPositionIsAddedToAnAcquirerPositionAlreadyHeldAtTheWeightedCost() {
        long acquirer = secId("HAVE");
        position(acquirer, 10, 1000, EX.minusDays(60), null, "{}");
        position(100, 500, EX.minusDays(30), null, "{}");
        assertEquals(1, adjuster.convertMerger(mergerAction(), "HAVE", 1, 2, null));   // 100 shares become 50 at 1,000 each
        var n = jdbc.queryForMap("SELECT quantity, average_cost::float8 AS avg FROM swing.sim_position WHERE security_id = ? AND position_status = 'OPEN'", acquirer);
        assertEquals(60L, ((Number) n.get("quantity")).longValue());
        assertEquals((10 * 1000.0 + 50000) / 60, (Double) n.get("avg"), 1e-6);
        assertEquals("OWNER", jdbc.queryForObject("SELECT reviewed_by FROM swing.corporate_actions WHERE action_type = 'MERGER'", String.class));
    }

    @Test
    void aBadMergerConversionIsRefusedWithAClearMessageAndChangesNothing() {
        position(100, 500, EX.minusDays(30), null, "{}");
        long id = mergerAction();
        secId("OK");
        assertThrows(IllegalArgumentException.class, () -> adjuster.convertMerger(id, "OK", 0, 5, "x"));
        assertThrows(IllegalArgumentException.class, () -> adjuster.convertMerger(id, "NOSUCH", 1, 1, "x"));
        assertThrows(IllegalArgumentException.class, () -> adjuster.convertMerger(id, null, 1, 1, "x"));
        assertThrows(IllegalArgumentException.class, () -> adjuster.convertMerger(id, "ABC", 1, 1, "x"), "the acquirer is the same company");
        assertThrows(IllegalArgumentException.class, () -> adjuster.convertMerger(id, "OK", 1, 500, "x"), "a position that converts to no whole share");
        assertThrows(IllegalArgumentException.class, () -> adjuster.convertMerger(action("SPLIT"), "OK", 1, 1, "x"), "not a merger waiting for a decision");
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.sim_position WHERE position_status = 'OPEN'", Integer.class));
    }

    @Test
    void aPositionWithoutAHighestCloseIsAdjustedWithoutError() {
        long pos = position(100, 500, EX.minusDays(30), null, "{}");
        adjuster.apply(applied(action("SPLIT"), 0.5));
        assertEquals("{}", jdbc.queryForObject("SELECT stage_state::text FROM swing.sim_position WHERE position_id = ?", String.class, pos));
        assertEquals(0, adjuster.apply(applied(action("SPLIT"), 0)), "a zero factor is ignored, never divided by");
    }
}
