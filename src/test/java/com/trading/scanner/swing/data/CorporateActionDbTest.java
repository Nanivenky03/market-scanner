package com.trading.scanner.swing.data;

import com.trading.scanner.swing.SwingDbTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/** The corporate-action rules on prices built by hand: combinations, rejections, reviews, rights corner cases and the owner's decisions. */
class CorporateActionDbTest extends SwingDbTestBase {

    private static final LocalDate PREV = LocalDate.of(2026, 11, 9), EX = LocalDate.of(2026, 11, 10);
    private CorporateActionService actions;

    @BeforeEach
    void setUp() { actions = new CorporateActionService(jdbc); }

    private void bars(String symbol, double before, double after) {
        price(symbol, PREV, before);
        price(symbol, EX, after);
    }

    private void announce(String symbol, String subject, String faceValue, LocalDate ex) {
        jdbc.update("INSERT INTO swing.raw_nse_corporate_actions (symbol, isin, series, subject, face_value, ex_date, first_seen_on) VALUES (?,?,'EQ',?,?,?,?)", symbol, "INE_" + symbol, subject, faceValue, ex, ex.minusDays(10));
    }

    private String status(String symbol) { return status(symbol, 0); }

    private String status(String symbol, int nth) {
        return jdbc.queryForList("SELECT action_status FROM swing.corporate_actions a JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = ? ORDER BY corporate_action_id", String.class, symbol).get(nth);
    }

    private String reason(String symbol) {
        return jdbc.queryForObject("SELECT review_reason FROM swing.corporate_actions a JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = ?", String.class, symbol);
    }

    @Test
    void aSplitAndABonusOnTheSameDayAreCombinedWhenThePriceShowsBoth() {
        bars("COMBO", 1000, 100);
        announce("COMBO", "Face Value Split (Sub-Division) - From Rs 10/- Per Share To Rs 2/- Per Share", "10", EX);
        announce("COMBO", "Bonus 1:1", "10", EX);
        actions.classifyNew();
        var applied = actions.settle(EX);
        assertEquals(1, applied.size());
        assertEquals(0.1, applied.get(0).factor(), 1e-12);
        assertEquals("APPLIED", status("COMBO", 0));
        assertEquals("APPLIED", status("COMBO", 1));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.price_adjustment_config", Integer.class), "one factor per security and ex-date");
    }

    @Test
    void anAnnouncementThatDidNotMovethePriceIsRejectedWhenAnotherOneExplainsTheMove() {
        bars("ONLY", 1000, 205);
        announce("ONLY", "Face Value Split (Sub-Division) - From Rs 10/- Per Share To Rs 2/- Per Share", "10", EX);
        announce("ONLY", "Bonus 1:1", "10", EX);
        actions.classifyNew();
        assertEquals(0.2, actions.settle(EX).get(0).factor(), 1e-12);
        assertEquals("APPLIED", status("ONLY", 0));
        assertEquals("REJECTED", status("ONLY", 1));
        assertEquals("not part of the price move on the ex-date", jdbc.queryForObject("SELECT review_note FROM swing.corporate_actions WHERE action_status = 'REJECTED'", String.class));
    }

    @Test
    void aConsolidationIsAFactorAboveOne() {
        bars("CONS", 10, 102);
        announce("CONS", "Consolidation Of Equity Shares From Re 1 Per Share To Rs 10 Per Share", "10", EX);
        actions.classifyNew();
        assertEquals(10.0, actions.settle(EX).get(0).factor(), 1e-12);
    }

    @Test
    void aSplitThatMovedThePriceTheWrongWayGoesToReview() {
        bars("WRONG", 100, 200);
        announce("WRONG", "Bonus 1:1", "10", EX);
        actions.classifyNew();
        assertTrue(actions.settle(EX).isEmpty());
        assertEquals("NEEDS_REVIEW", status("WRONG"));
        assertEquals("MISMATCH", reason("WRONG"));
        assertEquals(2.0, jdbc.queryForObject("SELECT observed_factor FROM swing.corporate_actions", Double.class), 1e-9);
    }

    @Test
    void anActionWithoutAnyPriceAroundTheExDateWaitsAWeekThenNeedsAPerson() {
        price("WAIT", PREV, 100);
        announce("WAIT", "Bonus 1:1", "10", EX);
        actions.classifyNew();
        assertTrue(actions.settle(EX.plusDays(3)).isEmpty());
        assertEquals("PENDING", status("WAIT"));
        assertTrue(actions.settle(EX.plusDays(8)).isEmpty());
        assertEquals("NEEDS_REVIEW", status("WAIT"));
        assertEquals("NO_PRICE_DATA", reason("WAIT"));
    }

    @Test
    void rightsEdgeCases() {
        // a factor under one half, a rights issue next to a split, and a rights issue with no price at all
        bars("DEEP", 1000, 100);
        announce("DEEP", "Rights 10:1 @ Premium Rs 0/-", "10", EX);
        bars("MIXED", 1000, 930);
        long mixed = secId("MIXED");
        long other = jdbc.queryForObject("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, action_status) VALUES (?,?,'MANUAL','SPLIT','APPLIED') RETURNING corporate_action_id", Long.class, mixed, EX);
        jdbc.update("INSERT INTO swing.price_adjustment_config (security_id, ex_date, corporate_action_id, adjustment_factor, created_by) VALUES (?,?,?,0.99,'AUTO')", mixed, EX, other);
        announce("MIXED", "Rights 1:10 @ Premium Rs 197/- Per Share", "10", EX);
        price("NOPRICE", PREV, 1000);
        announce("NOPRICE", "Rights 1:10 @ Premium Rs 197/- Per Share", "10", EX);
        actions.classifyNew();
        actions.settle(EX.plusDays(3));
        assertEquals("NEEDS_REVIEW", status("DEEP"));
        assertEquals("RIGHTS_FACTOR_TOO_LOW", reason("DEEP"));
        assertEquals("APPLIED", status("MIXED", 0), "another factor already exists for that ex-date");
        assertEquals("NEEDS_REVIEW", status("MIXED", 1));
        assertEquals("PENDING", status("NOPRICE"));
        actions.settle(EX.plusDays(9));
        assertEquals("NEEDS_REVIEW", status("NOPRICE"));
        assertEquals("NO_PRICE_DATA", reason("NOPRICE"));
        assertTrue(actions.openReviews().stream().anyMatch(r -> r.symbol().equals("MIXED") && r.reason().equals("RIGHTS_WITH_OTHER_ACTION")));
    }

    @Test
    void anAnnouncementForAnUnknownSecurityIsLeftAloneUntilTheSecurityExists() {
        announce("LATER", "Bonus 1:1", "10", EX);
        assertEquals(0, actions.classifyNew());
        price("LATER", PREV, 100);
        assertEquals(1, actions.classifyNew());
        assertEquals(0, actions.classifyNew());
    }

    @Test
    void anUnexplainedJumpIsFlaggedBothWaysOnlyWhenBigEnough() {
        bars("UPJ", 100, 190);          // +90%: above the 80% bar
        bars("MILD", 100, 170);         // +70%: a big but ordinary move
        bars("DOWNJ", 100, 56);         // -44%: above the 45% bar? no: 56% of the price is above 55%
        bars("CRASH", 100, 54);         // -46%: flagged
        assertEquals(2, actions.detectJumps(EX));
        assertEquals("NEEDS_REVIEW", status("UPJ"));
        assertEquals("NEEDS_REVIEW", status("CRASH"));
        assertEquals("JUMP_WITHOUT_ACTION", reason("UPJ"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.corporate_actions a JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol IN ('MILD', 'DOWNJ')", Integer.class));
    }

    @Test
    void whenTheAnnouncementFeedIsCurrentAnUnannouncedJumpIsARealMoveAndHoldsNothing() {
        bars("CRASHED", 100, 40);
        bars("SPLITCO", 100, 20);
        announce("SPLITCO", "Face Value Split (Sub-Division) - From Rs 10/- Per Share To Rs 2/- Per Share", "10", EX);
        actions.classifyNew();
        assertEquals(1, actions.detectJumps(EX, true), "the announced split is not a jump; the crash with no announcement is");
        assertEquals("IGNORED", status("CRASHED"));
        assertEquals("REAL_MOVE", reason("CRASHED"));
        assertEquals(0, actions.openReviews().size(), "nothing waits for the owner and so nothing is held");
        assertEquals(0, actions.detectJumps(EX, true), "recorded once per security and day");
        assertEquals(0, actions.detectJumps(EX, false), "a later pass with a stale feed does not turn it into a review");
        assertEquals("PENDING", status("SPLITCO"));
    }

    @Test
    void aJumpWithAStaleFeedStillWaitsForTheOwnerAndTheOneArgumentFormIsTheSafeReading() {
        bars("STALE", 100, 40);
        assertEquals(1, actions.detectJumps(EX));
        assertEquals("NEEDS_REVIEW", status("STALE"));
        assertEquals(1, actions.openReviews().size());
    }

    @Test
    void theOwnerCanRejectOrApplyAndCannotDecideTwice() {
        bars("REJ", 100, 200);
        announce("REJ", "Bonus 1:1", "10", EX);
        actions.classifyNew();
        actions.settle(EX);
        long id = actions.openReviews().get(0).actionId();
        assertTrue(actions.resolve(id, null, "venky", "no real action").isEmpty());
        assertEquals("REJECTED", status("REJ"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.price_adjustment_config", Integer.class));
        assertThrows(IllegalArgumentException.class, () -> actions.resolve(id, 0.5, "venky", "again"));
        assertThrows(IllegalArgumentException.class, () -> actions.resolve(99999, 0.5, "venky", "unknown"));

        bars("APP", 1000, 130);
        announce("APP", "Demerger", "10", EX);
        actions.classifyNew();
        actions.settle(EX);                 // a fall to 13 percent is far outside what a demerger does: the owner decides
        long demerger = actions.openReviews().get(0).actionId();
        var applied = actions.resolve(demerger, 0.13, "venky", "checked the scheme").orElseThrow();
        assertEquals(0.13, applied.factor(), 1e-12);
        assertEquals("APPLIED", status("APP"));
        assertEquals("venky", jdbc.queryForObject("SELECT created_by FROM swing.price_adjustment_config", String.class));
    }

    @Test
    void aDemergerThatCutTheCloseIsAppliedWithTheObservedFactor() {
        bars("DEMA", 1000, 640);
        announce("DEMA", "Scheme Of Demerger", "10", EX);
        actions.classifyNew();
        var applied = actions.settle(EX);
        assertEquals(1, applied.size());
        assertEquals(0.64, applied.get(0).factor(), 1e-12);
        assertEquals("APPLIED", status("DEMA"));
        assertEquals("AUTO", jdbc.queryForObject("SELECT created_by FROM swing.price_adjustment_config", String.class));
    }

    @Test
    void aDemergerWithoutAPriceEffectOrWithAnImplausibleMoveOrNextToAnotherActionIsNotApplied() {
        bars("DEMNONE", 1000, 995);
        announce("DEMNONE", "Demerger", "10", EX);
        bars("DEMUP", 1000, 1300);
        announce("DEMUP", "Demerger", "10", EX);
        bars("DEMTWO", 1000, 500);
        announce("DEMTWO", "Bonus 1:1", "10", EX);
        announce("DEMTWO", "Demerger", "10", EX);
        price("DEMLATE", PREV, 1000);
        announce("DEMLATE", "Demerger", "10", EX);
        actions.classifyNew();
        actions.settle(EX.plusDays(3));
        assertEquals("IGNORED", status("DEMNONE"));
        assertEquals("NO_PRICE_EFFECT", reason("DEMNONE"));
        assertEquals("NEEDS_REVIEW", status("DEMUP"));
        assertEquals("MISMATCH", reason("DEMUP"));
        assertEquals("PENDING", status("DEMLATE"));
        actions.settle(EX.plusDays(9));
        assertEquals("NO_PRICE_DATA", reason("DEMLATE"));
        assertEquals("APPLIED", status("DEMTWO", 0), "the bonus explains the move of x0.5");
        assertEquals("NEEDS_REVIEW", status("DEMTWO", 1));
        assertEquals("DEMERGER_WITH_OTHER_ACTION", jdbc.queryForObject("SELECT review_reason FROM swing.corporate_actions WHERE action_type = 'DEMERGER' AND review_reason IS NOT NULL AND security_id = ?", String.class, secId("DEMTWO")));
    }

    @Test
    void aMergerOfTheAcquirerChangesNothingAndAnAcquiredCompanyThatStopsTradingNeedsAPerson() {
        bars("ACQ", 1000, 1010);
        announce("ACQ", "Composite Scheme Of Amalgamation", "10", EX);
        price("GONE", PREV, 100);
        announce("GONE", "Scheme Of Amalgamation", "10", EX);
        bars("ODD", 100, 40);
        announce("ODD", "Scheme Of Merger", "10", EX);
        actions.classifyNew();
        actions.settle(EX.plusDays(3));
        assertEquals("IGNORED", status("ACQ"));
        assertEquals("PENDING", status("GONE"));
        assertEquals("NEEDS_REVIEW", status("ODD"));
        assertEquals("MISMATCH", reason("ODD"));
        actions.settle(EX.plusDays(9));
        assertEquals("MERGER_STOPPED_TRADING", reason("GONE"));
    }

    @Test
    void aHeldStockUnderReviewIsMarkedAsHeld() {
        long strategy = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config LIMIT 1", Long.class);
        long pf = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date) VALUES (?, 'P', 'PAPER', 1, '2026-01-01') RETURNING portfolio_id", Long.class, strategy);
        bars("HELDX", 100, 200);
        jdbc.update("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',1,100,'2026-10-01')", pf, secId("HELDX"));
        announce("HELDX", "Bonus 1:1", "10", EX);
        actions.classifyNew();
        actions.settle(EX);
        assertTrue(actions.openReviews().get(0).held());
        bars("HELDJ", 100, 40);
        jdbc.update("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',1,100,'2026-10-01')", pf, secId("HELDJ"));
        actions.detectJumps(EX);
        assertEquals(2, actions.openReviews().stream().filter(r -> r.held()).count());
    }

    @Test
    void entitlementsFractionsHeadsUpAndDoubleConfirmation() {
        long strategy = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config LIMIT 1", Long.class);
        long pf = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date) VALUES (?, 'P', 'PAPER', 1, '2026-01-01') RETURNING portfolio_id", Long.class, strategy);
        bars("TINY", 1000, 930);
        long pos = jdbc.queryForObject("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',5,100,'2026-10-01') RETURNING position_id", Long.class, pf, secId("TINY"));
        jdbc.update("INSERT INTO swing.sim_position_event (position_id, event_date, event_type, quantity_change, quantity_after, average_cost_after) VALUES (?,'2026-10-01','BUY',5,5,100)", pos);
        announce("TINY", "Rights 1:10 @ Premium Rs 197/- Per Share", "10", EX);
        // an upcoming rights issue on a held stock
        price("COMING", PREV, 500);
        jdbc.update("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',50,100,'2026-10-01')", pf, secId("COMING"));
        announce("COMING", "Rights 1:10 @ Premium Rs 100/- Per Share", "10", EX.plusDays(5));
        actions.classifyNew();
        actions.settle(EX);
        assertEquals(1, actions.createEntitlements(EX), "COMING has not gone ex yet");
        assertEquals("NOT_VALUABLE", jdbc.queryForObject("SELECT entitlement_status FROM swing.sim_rights_entitlement", String.class), "5 shares at 1 for 10 is half a right: it lapses");
        var msgs = actions.rightsReminders(EX);
        assertEquals(1, msgs.size());
        assertTrue(msgs.get(0).startsWith("RIGHTS ISSUE COMING") && msgs.get(0).contains("COMING"), msgs.get(0));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.sim_rights_entitlement WHERE entitlement_status = 'OPEN'", Integer.class));
        assertThrows(IllegalArgumentException.class, () -> actions.confirmEntitlementSold(12345, BigDecimal.ONE, EX));
        assertThrows(IllegalArgumentException.class, () -> actions.confirmEntitlementSold(12345, null, EX));
        assertThrows(IllegalArgumentException.class, () -> actions.confirmEntitlementSold(12345, BigDecimal.valueOf(-1), EX));
    }

    @Test
    void entitlementsSkipPositionsWithoutShareHistoryAndCountAMissingPriceAsNoValue() {
        long strategy = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config LIMIT 1", Long.class);
        long pf = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date) VALUES (?, 'P', 'PAPER', 1, '2026-01-01') RETURNING portfolio_id", Long.class, strategy);
        bars("NOEV", 1000, 930);
        jdbc.update("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',100,100,'2026-10-01')", pf, secId("NOEV"));
        announce("NOEV", "Rights 1:10 @ Premium Rs 197/- Per Share", "10", EX);
        long nopx = secId("NOPX");
        jdbc.update("INSERT INTO swing.symbol_config_history (security_id, symbol, isin, valid_from) VALUES (?,'NOPX','INE_NOPX','2000-01-01')", nopx);
        long pos = jdbc.queryForObject("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',100,100,'2026-10-01') RETURNING position_id", Long.class, pf, nopx);
        jdbc.update("INSERT INTO swing.sim_position_event (position_id, event_date, event_type, quantity_change, quantity_after, average_cost_after) VALUES (?,'2026-10-01','BUY',100,100,100)", pos);
        announce("NOPX", "Rights 1:10 @ Premium Rs 197/- Per Share", "10", EX);
        actions.classifyNew();
        actions.settle(EX);
        assertEquals(1, actions.createEntitlements(EX), "the position without a share history is skipped");
        assertEquals("NOT_VALUABLE", jdbc.queryForObject("SELECT entitlement_status FROM swing.sim_rights_entitlement", String.class));
    }
}
