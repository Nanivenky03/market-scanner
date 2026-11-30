package com.trading.scanner.swing.portfolio;

import com.trading.scanner.swing.SwingDbTestBase;
import com.trading.scanner.swing.portfolio.OrderEngine.Bar;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class OrderEngineDbTest extends SwingDbTestBase {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 30), SIGNAL_DAY = LocalDate.of(2026, 11, 27);
    private final Map<String, Bar> market = new HashMap<>();
    private OrderEngine engine;
    private long strategy, portfolio, run;

    @BeforeEach
    void setUp() {
        market.clear();
        engine = new OrderEngine(jdbc);
        strategy = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config WHERE strategy_code = 'TREND_MOMENTUM'", Long.class);
        portfolio = newPortfolio(false);
    }

    private OrderEngine.DayPrices prices() {
        return symbols -> {
            Map<String, Bar> out = new HashMap<>();
            for (String s : symbols) if (market.containsKey(s)) out.put(s, market.get(s));
            return out;
        };
    }

    private OrderEngine.DayResult cycle() {
        return engine.runDay(portfolio, DAY, SIGNAL_DAY, prices());
    }

    private long newPortfolio(boolean withParking) {
        if (withParking) secId("LIQUIDBEES");
        long id = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date, parking_security_id) VALUES (?, ?, 'PAPER', 100000, '2026-01-01', ?) RETURNING portfolio_id",
                Long.class, strategy, "P" + System.nanoTime(), withParking ? secId("LIQUIDBEES") : null);
        run = jdbc.queryForObject("INSERT INTO swing.strategy_run (portfolio_id, rules_version, rules_snapshot, business_date, run_status) VALUES (?,1,'{}',?,'COMPLETED') RETURNING run_id", Long.class, id, SIGNAL_DAY);
        return id;
    }

    /** A flat-ish day: the average traded price, open and previous close all at the given level. */
    private void bar(String symbol, double px) { market.put(symbol, new Bar(px, px * 1.02, px * 0.98, px, px, px)); }

    private void deposit(double amount) { engine.deposit(portfolio, BigDecimal.valueOf(amount), DAY, "test"); }

    private void signal(String symbol, String type, String reason, Integer rank, Double fraction, String stageUpdate) {
        jdbc.update("INSERT INTO swing.strategy_signal (run_id, security_id, signal_type, reason_code, rank_no, exit_fraction, stage_update) VALUES (?,?,?,?,?,?,?::jsonb)", run, secId(symbol), type, reason, rank, fraction, stageUpdate);
    }

    private void entry(String symbol, int rank) { signal(symbol, "ENTRY", "TEST", rank, null, null); }

    /** An existing holding that was paid for from the portfolio's cash. */
    private long hold(String symbol, long qty, double cost) {
        long pos = jdbc.queryForObject("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',?,?,'2026-10-01') RETURNING position_id", Long.class, portfolio, secId(symbol), qty, cost);
        jdbc.update("INSERT INTO swing.sim_position_event (position_id, event_date, event_type, quantity_change, quantity_after, average_cost_after) VALUES (?,'2026-10-01','BUY',?,?,?)", pos, qty, qty, cost);
        jdbc.update("INSERT INTO swing.sim_cash_ledger (portfolio_id, entry_date, entry_type, amount) VALUES (?,'2026-10-01','BUY',?)", portfolio, -qty * cost);
        return pos;
    }

    private long qty(String symbol) {
        return jdbc.queryForList("SELECT quantity FROM swing.sim_position p JOIN swing.symbol_config c USING (security_id) WHERE p.portfolio_id = ? AND c.current_symbol = ? AND p.position_status = 'OPEN'", Long.class, portfolio, symbol).stream().findFirst().orElse(0L);
    }

    private String status(String symbol, String type) {
        return jdbc.queryForObject("SELECT signal_status FROM swing.strategy_signal s JOIN swing.symbol_config c USING (security_id) WHERE s.run_id = ? AND c.current_symbol = ? AND s.signal_type = ? ORDER BY signal_id LIMIT 1", String.class, run, symbol, type);
    }

    private String reason(String symbol, String type) {
        return jdbc.queryForObject("SELECT status_reason FROM swing.strategy_signal s JOIN swing.symbol_config c USING (security_id) WHERE s.run_id = ? AND c.current_symbol = ? AND s.signal_type = ? ORDER BY signal_id LIMIT 1", String.class, run, symbol, type);
    }

    private int orders(String where) { return jdbc.queryForObject("SELECT count(*) FROM swing.sim_trade_order WHERE portfolio_id = ? AND " + where, Integer.class, portfolio); }

    // ---------------------------------------------------------------- entries and sizing

    @Test
    void entriesAreTenPercentOfTheAccountValueInRankOrderAndIdleCashIsParkedLast() {
        portfolio = newPortfolio(true);
        deposit(100000);
        bar("LIQUIDBEES", 1000);
        bar("AAA", 100); bar("BBB", 200); bar("CCC", 50);
        entry("AAA", 1); entry("BBB", 2); entry("CCC", 3);

        var r = cycle();
        assertEquals(3, r.buys());
        assertEquals(99, qty("AAA"), "10% of 100,000 at the average traded price 100 plus 0.5% slippage is 99 shares");
        assertEquals(49, qty("BBB"));
        assertEquals(198, qty("CCC"), "every buy of the day has the same target, set once (the research keeps a 0.06% margin for charges)");
        assertTrue(qty("LIQUIDBEES") > 60, "the rest is parked in the ETF");
        long lastBuy = jdbc.queryForObject("SELECT max(order_id) FROM swing.sim_trade_order WHERE order_purpose = 'ENTRY'", Long.class);
        long park = jdbc.queryForObject("SELECT max(order_id) FROM swing.sim_trade_order WHERE order_purpose = 'PARKING'", Long.class);
        assertTrue(park > lastBuy, "parking is always the last order of the day");
        assertEquals(engine.cash(portfolio), jdbc.queryForObject("SELECT sum(amount)::float8 FROM swing.sim_cash_ledger WHERE portfolio_id = ?", Double.class, portfolio), 1e-6);
        assertEquals("EXECUTED", status("AAA", "ENTRY"));
        assertEquals(3, orders("order_purpose = 'ENTRY'"));
    }

    @Test
    void runningTheSameDayTwiceChangesNothing() {
        portfolio = newPortfolio(true);
        deposit(100000);
        bar("LIQUIDBEES", 1000); bar("AAA", 100);
        entry("AAA", 1);
        cycle();
        int ordersBefore = orders("1=1");
        double cashBefore = engine.cash(portfolio);
        var again = cycle();
        assertEquals(0, again.sells() + again.buys() + again.parkOrders());
        assertEquals(ordersBefore, orders("1=1"));
        assertEquals(cashBefore, engine.cash(portfolio), 1e-9);
    }

    @Test
    void aPositionIsNeverToppedUp() {
        deposit(100000);
        hold("HHH", 10, 100);
        bar("HHH", 100);
        entry("HHH", 1);
        var r = cycle();
        assertEquals(0, r.buys());
        assertEquals(10, qty("HHH"));
        assertEquals("SKIPPED", status("HHH", "ENTRY"));
        assertEquals("ALREADY_HELD", reason("HHH", "ENTRY"));
    }

    @Test
    void aStockTheBudgetCannotAffordIsSkippedAndTheCheaperOnesBehindItAreStillBought() {
        deposit(100000);                                   // a position is 10,000
        bar("PRICEY", 20000); bar("CHEAP", 100); bar("MIDDLE", 500);
        entry("PRICEY", 1); entry("CHEAP", 2); entry("MIDDLE", 3);
        var r = cycle();
        assertEquals(2, r.buys());
        assertEquals(0, qty("PRICEY"));
        assertTrue(qty("CHEAP") > 0 && qty("MIDDLE") > 0);
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("PRICEY") && n.contains("too much")), r.notes().toString());
        assertTrue(r.notes().stream().noneMatch(n -> n.contains("no more purchases today")));
    }

    @Test
    void aWholeAccountTooSmallForTheMinimumStillStopsTheDaysBuying() {
        deposit(106000);
        hold("BIG", 1000, 100);                            // cash left: 6,000 of an account of 106,000
        bar("BIG", 100); bar("FIRST", 100); bar("SECOND", 100);
        entry("FIRST", 1); entry("SECOND", 2);
        var r = cycle();
        assertEquals(1, r.buys(), "the first order takes the money; what is left is below the minimum");
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("not enough usable money")), r.notes().toString());
    }

    @Test
    void anOrderBelowTheMinimumIsNotPlacedAndBuyingStopsForTheDay() {
        deposit(4000);                              // the account is below the Rs 5,000 order floor
        bar("SMALL", 100); entry("SMALL", 1);
        var r = cycle();
        assertEquals(0, r.buys());
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("not enough usable money")) || r.notes().isEmpty());
        assertEquals("CANCELLED", status("SMALL", "ENTRY"));
        assertEquals("EXPIRED_UNFILLED", reason("SMALL", "ENTRY"), "signals live for one day only");
    }

    @Test
    void aPartialSizedBuyIsAllowedDownToTheMinimumWhenMoneyIsShort() {
        deposit(100000);
        hold("BIG", 1000, 90);                       // 90,000 invested, 10,000 cash, account about 100,000
        bar("BIG", 100);
        bar("N1", 100); bar("N2", 100);
        entry("N1", 1); entry("N2", 2);
        var r = cycle();
        assertEquals(1, r.buys(), "the first buy uses almost all the cash, the second has less than the minimum");
        assertTrue(qty("N1") >= 98 && qty("N1") <= 99);
        assertEquals(0, qty("N2"));
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("no more purchases today")));
    }

    @Test
    void blockedStocksAreSkippedWithTheReasonAndBoughtOnceTheBlockEnds() {
        deposit(100000);
        bar("BLK", 100); entry("BLK", 1);
        jdbc.update("INSERT INTO swing.sim_trade_block (portfolio_id, security_id, blocked_until, block_reason) VALUES (?,?,?,'news')", portfolio, secId("BLK"), DAY.plusDays(5));
        cycle();
        assertEquals("BLOCKED_BY_OWNER", reason("BLK", "ENTRY"));
        assertEquals(0, qty("BLK"));
        jdbc.update("UPDATE swing.sim_trade_block SET blocked_until = ?", DAY.minusDays(1));
        jdbc.update("UPDATE swing.strategy_signal SET signal_status = 'PLANNED', status_reason = NULL WHERE run_id = ?", run);
        assertEquals(1, cycle().buys());
    }

    // ---------------------------------------------------------------- exits, funding and the usable-cash rule

    private void sameDayUsable(double share) {
        jdbc.update("UPDATE swing.strategy_config SET rules_json = rules_json || ?::jsonb", "{\"same_day_sale_usable\":" + share + "}");
    }

    @Test
    void theWholeSaleIsUsableTheSameDayByDefaultAndEveryEntryIsFunded() {
        deposit(100000);
        hold("XXX", 1000, 100);
        bar("XXX", 100);
        signal("XXX", "EXIT", "CLOSE_BELOW_SMA200", null, 1.0, null);
        for (int i = 1; i <= 9; i++) { bar("Y" + i, 100); entry("Y" + i, i); }
        cycle();
        int bought = 0;
        for (int i = 1; i <= 9; i++) if (qty("Y" + i) > 0) bought++;
        assertEquals(9, bought, "the full proceeds of about 99,500 pay for nine entries of about 10,000");
        assertEquals(engine.cash(portfolio), engine.usableCash(portfolio, DAY), 1e-6, "nothing of the sale stays locked");
    }

    @Test
    void exitsRunFirstAndOnlyEightyPercentOfTheSaleIsUsableTheSameDayWhenTheRuleSaysSo() {
        sameDayUsable(0.8);
        deposit(100000);
        hold("XXX", 1000, 100);                        // all the money is in one stock: cash 0
        bar("XXX", 100);
        signal("XXX", "EXIT", "CLOSE_BELOW_SMA200", null, 1.0, null);
        for (int i = 1; i <= 9; i++) { bar("Y" + i, 100); entry("Y" + i, i); }

        var r = cycle();
        assertEquals(1, r.sells());
        assertEquals(0, qty("XXX"));
        long sellExec = jdbc.queryForObject("SELECT min(e.execution_id) FROM swing.sim_trade_execution e JOIN swing.sim_trade_order o USING (order_id) WHERE o.side = 'SELL'", Long.class);
        long firstBuy = jdbc.queryForObject("SELECT min(e.execution_id) FROM swing.sim_trade_execution e JOIN swing.sim_trade_order o USING (order_id) WHERE o.side = 'BUY'", Long.class);
        assertTrue(sellExec < firstBuy, "the sale is booked before any purchase");
        int bought = 0;
        for (int i = 1; i <= 9; i++) if (qty("Y" + i) > 0) bought++;
        assertEquals(8, bought, "sale proceeds of about 99,500 give about 79,600 usable: seven full buys and one part-sized buy, the ninth has nothing left");
        assertTrue(engine.usableCash(portfolio, DAY) < 1000);
        assertTrue(engine.cash(portfolio) > 19000, "the locked 20% is still the portfolio's cash");
        assertTrue(engine.usableCash(portfolio, DAY.plusDays(1)) > 19000, "and usable from the next day");
        assertEquals("EXECUTED", status("XXX", "EXIT"));
    }

    @Test
    void oneParkingEtfSaleFundsAllTheEntriesTheMoneyCanPayFor() {
        portfolio = newPortfolio(true);
        deposit(100000);
        bar("LIQUIDBEES", 1000);
        cycle();                                      // everything above the buffer is parked
        long parked = qty("LIQUIDBEES");
        assertTrue(parked > 90);
        for (String s : new String[]{"E1", "E2", "E3"}) bar(s, 100);
        entry("E1", 1); entry("E2", 2); entry("E3", 3);
        int etfSellsBefore = orders("order_purpose = 'PARKING' AND side = 'SELL'");
        int etfBuysBefore = orders("order_purpose = 'PARKING' AND side = 'BUY'");

        var r = cycle();
        assertEquals(3, r.buys());
        assertEquals(etfSellsBefore + 1, orders("order_purpose = 'PARKING' AND side = 'SELL'"), "one ETF sale for the three purchases");
        assertEquals(etfBuysBefore, orders("order_purpose = 'PARKING' AND side = 'BUY'"), "no re-parking on the day the ETF was sold");
        assertTrue(qty("LIQUIDBEES") < parked);
        assertTrue(qty("E1") > 90 && qty("E2") > 90 && qty("E3") > 90);
        assertTrue(engine.usableCash(portfolio, DAY) >= 0);
    }

    @Test
    void parkingOnlyUsesUsableCashAndNeverTheLockedPartOfASale() {
        sameDayUsable(0.8);
        portfolio = newPortfolio(true);
        deposit(100000);
        hold("SOLD", 1000, 100);
        bar("LIQUIDBEES", 1000); bar("SOLD", 100);
        signal("SOLD", "EXIT", "CLOSE_BELOW_SMA200", null, 1.0, null);
        cycle();
        double locked = engine.cash(portfolio) - engine.usableCash(portfolio, DAY);
        assertTrue(locked > 19000, "20% of the sale stays locked today");
        assertTrue(engine.usableCash(portfolio, DAY) < 0.005 * engine.equity(portfolio, DAY, market) + 1100, "the usable part was parked, the locked part was not touched");
        assertTrue(qty("LIQUIDBEES") > 70);
    }

    @Test
    void partialExitsRunInSequenceAndRecordTheStrategyState() {
        deposit(100000);
        long pos = hold("PPP", 100, 100);
        bar("PPP", 300);
        signal("PPP", "PARTIAL_EXIT", "PROFIT_TARGET_REACHED", null, 0.10, "{\"done_partial\":true}");
        signal("PPP", "PARTIAL_EXIT", "HALF_BELOW_SMA50_AFTER_PROFIT", null, 0.50, "{\"done_half\":true}");
        var r = cycle();
        assertEquals(2, r.sells());
        assertEquals(45, qty("PPP"), "10% of 100 is 10, then half of the remaining 90 is 45");
        String state = jdbc.queryForObject("SELECT stage_state::text FROM swing.sim_position WHERE position_id = ?", String.class, pos);
        assertTrue(state.contains("done_partial") && state.contains("done_half"), state);
        assertEquals("PARTIAL_SELL", jdbc.queryForObject("SELECT event_type FROM swing.sim_position_event ORDER BY event_id DESC LIMIT 1", String.class));
    }

    @Test
    void ownersManualExitSellsFirstEvenWithoutARunAndBlocksBuyingBack() {
        deposit(100000);
        hold("MMM", 100, 100);
        bar("MMM", 100);
        entry("MMM", 1);                              // the strategy would like to hold it
        long order = engine.requestManualExit(portfolio, "MMM", "fraud news", DAY);
        assertEquals(order, engine.requestManualExit(portfolio, "MMM", "fraud news", DAY), "asking twice gives the same order");
        var r = cycle();
        assertEquals(1, r.sells());
        assertEquals(0, qty("MMM"));
        assertEquals("BLOCKED_BY_OWNER", reason("MMM", "ENTRY"));
        assertEquals("MANUAL_EXIT", jdbc.queryForObject("SELECT order_purpose FROM swing.sim_trade_order WHERE order_id = ?", String.class, order));
        assertThrows(IllegalArgumentException.class, () -> engine.requestManualExit(portfolio, "MMM", "again", DAY), "nothing left to sell");
        engine.clearBlock(portfolio, "MMM");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.sim_trade_block", Integer.class));
    }

    @Test
    void theParkingEtfCannotBeSoldAsAStrategyPosition() {
        portfolio = newPortfolio(true);
        deposit(100000);
        bar("LIQUIDBEES", 1000);
        cycle();
        assertThrows(IllegalArgumentException.class, () -> engine.requestManualExit(portfolio, "LIQUIDBEES", "oops", DAY));
    }

    @Test
    void aManualExitWaitsForAPriceAndTheStockIsHeldMeanwhile() {
        deposit(100000);
        hold("WAIT", 10, 100);
        engine.requestManualExit(portfolio, "WAIT", "news", DAY);
        var none = cycle();
        assertEquals(0, none.sells());
        assertEquals(10, qty("WAIT"));
        assertTrue(none.notes().stream().anyMatch(n -> n.contains("no usable price for WAIT")));
        bar("WAIT", 100);
        assertEquals(1, cycle().sells());
    }

    // ---------------------------------------------------------------- never forced

    @Test
    void missingPricesAndPriceBandLocksNeverForceATrade() {
        deposit(100000);
        hold("OLD", 100, 100);
        signal("OLD", "EXIT", "CLOSE_BELOW_SMA200", null, 1.0, null);
        entry("NEWCO", 1);
        var none = cycle();
        assertEquals(0, none.sells() + none.buys());
        assertEquals(100, qty("OLD"));

        // each day expires that night's signals and their orders; a fresh night (new signals, new orders) is put back by hand for this test
        jdbc.update("DELETE FROM swing.sim_trade_order WHERE order_status = 'CANCELLED'");
        jdbc.update("UPDATE swing.strategy_signal SET signal_status = 'PLANNED', status_reason = NULL WHERE run_id = ?", run);
        market.put("OLD", new Bar(90, 90, 90, 90, 90, 100));          // flat bar, down 10% on the previous close: locked down
        market.put("NEWCO", new Bar(105, 105, 105, 105, 105, 100));   // flat bar, up 5%: locked up
        var locked = cycle();
        assertEquals(0, locked.sells() + locked.buys());
        assertTrue(locked.notes().stream().anyMatch(n -> n.contains("locked down")) && locked.notes().stream().anyMatch(n -> n.contains("locked up")));

        jdbc.update("DELETE FROM swing.sim_trade_order WHERE order_status = 'CANCELLED'");
        jdbc.update("UPDATE swing.strategy_signal SET signal_status = 'PLANNED', status_reason = NULL WHERE run_id = ?", run);
        bar("OLD", 100); bar("NEWCO", 100);
        var open = cycle();
        assertEquals(1, open.sells());
        assertEquals(1, open.buys());
    }

    @Test
    void withoutACompletedRunSignalsAreNotTradedButManualExitsAre() {
        deposit(100000);
        hold("MAN", 10, 100);
        bar("MAN", 100); bar("ENT", 100);
        entry("ENT", 1);
        engine.requestManualExit(portfolio, "MAN", "news", DAY);
        jdbc.update("UPDATE swing.strategy_run SET run_status = 'FAILED'");
        var r = cycle();
        assertEquals(1, r.sells());
        assertEquals(0, r.buys());
        assertTrue(r.notes().get(0).contains("no completed signal run"));
    }

    @Test
    void signalsOfAnOlderRunAreCancelledWhenANewerRunExists() {
        deposit(100000);
        bar("OLDSIG", 100);
        entry("OLDSIG", 1);
        jdbc.update("INSERT INTO swing.strategy_run (portfolio_id, rules_version, rules_snapshot, business_date, run_status) VALUES (?,1,'{}',?,'COMPLETED')", portfolio, SIGNAL_DAY.plusDays(3));
        engine.runDay(portfolio, DAY.plusDays(3), SIGNAL_DAY.plusDays(3), prices());
        assertEquals("CANCELLED", status("OLDSIG", "ENTRY"));
        assertEquals("SUPERSEDED", reason("OLDSIG", "ENTRY"));
        assertEquals(0, qty("OLDSIG"));
    }

    @Test
    void exitSignalForAPositionThatIsAlreadyGoneIsSkipped() {
        deposit(100000);
        signal("GONE", "EXIT", "CLOSE_BELOW_SMA200", null, 1.0, null);
        cycle();
        assertEquals("SKIPPED", status("GONE", "EXIT"));
        assertEquals("NO_OPEN_POSITION", reason("GONE", "EXIT"));
    }

    // ---------------------------------------------------------------- money handling

    @Test
    void liveModeIsRefusedAndWithdrawalsOnlyTakeUsableCash() {
        jdbc.update("UPDATE swing.portfolio SET trading_mode = 'LIVE' WHERE portfolio_id = ?", portfolio);
        assertThrows(IllegalStateException.class, this::cycle);
        jdbc.update("UPDATE swing.portfolio SET trading_mode = 'PAPER' WHERE portfolio_id = ?", portfolio);
        deposit(1000);
        assertThrows(IllegalArgumentException.class, () -> engine.withdraw(portfolio, BigDecimal.valueOf(1000.01), DAY, "too much"));
        assertThrows(IllegalArgumentException.class, () -> engine.withdraw(portfolio, BigDecimal.ZERO, DAY, "zero"));
        assertThrows(IllegalArgumentException.class, () -> engine.deposit(portfolio, BigDecimal.valueOf(-5), DAY, "negative"));
        engine.withdraw(portfolio, BigDecimal.valueOf(400), DAY, "ok");
        assertEquals(600, engine.cash(portfolio), 1e-9);
    }

    @Test
    void newPaperPortfolioNeedsAKnownStrategyAndParkingEtf() {
        secId("LIQUIDBEES");
        long id = engine.createPaperPortfolio("TREND_MOMENTUM", "Main", BigDecimal.valueOf(100000), "LIQUIDBEES", DAY);
        assertEquals(100000, engine.cash(id), 1e-9);
        assertThrows(IllegalArgumentException.class, () -> engine.createPaperPortfolio("NOPE", "X", BigDecimal.TEN, "LIQUIDBEES", DAY));
        assertThrows(IllegalArgumentException.class, () -> engine.createPaperPortfolio("TREND_MOMENTUM", "X", BigDecimal.TEN, "RELIANCE", DAY));
        assertThrows(IllegalArgumentException.class, () -> engine.createPaperPortfolio("TREND_MOMENTUM", " ", BigDecimal.TEN, "LIQUIDBEES", DAY));
        assertThrows(IllegalArgumentException.class, () -> engine.createPaperPortfolio("TREND_MOMENTUM", "Y", BigDecimal.ZERO, "LIQUIDBEES", DAY));
    }

    @Test
    void sizingComesFromTheStrategyRules() {
        jdbc.update("UPDATE swing.strategy_config SET rules_json = '{\"position_fraction\":0.2}'");
        deposit(100000);
        bar("AAA", 100); entry("AAA", 1);
        cycle();
        assertEquals(198, qty("AAA"), "20% of 100,000 at Rs 100.5 with the charge margin is 198 shares");
    }

    // ---------------------------------------------------------------- paper prices from the NSE file

    @Test
    void paperDayUsesTheOpenForExitsAndTheAverageTradedPriceForPurchases() {
        deposit(100000);
        LocalDate prev = LocalDate.of(2026, 11, 27);
        price("SEL", prev, 100);
        price("SEL", DAY, 98, 103, 97, 101, 1000, 100000);            // open 98
        price("BUY", prev, 50);
        price("BUY", DAY, 49, 53, 48, 52, 2000, 104000);              // average traded price 52
        hold("SEL", 100, 100);
        signal("SEL", "EXIT", "CLOSE_BELOW_SMA200", null, 1.0, null);
        entry("BUY", 1);
        var r = engine.runPaperDay(portfolio, DAY, SIGNAL_DAY);
        assertEquals(1, r.sells());
        assertEquals(1, r.buys());
        assertEquals(98 * (1 - 0.005), jdbc.queryForObject("SELECT fill_price::float8 FROM swing.sim_trade_execution e JOIN swing.sim_trade_order o USING (order_id) WHERE o.side = 'SELL'", Double.class), 0.01);
        assertEquals(52 * (1 + 0.005), jdbc.queryForObject("SELECT fill_price::float8 FROM swing.sim_trade_execution e JOIN swing.sim_trade_order o USING (order_id) WHERE o.side = 'BUY'", Double.class), 0.01);
    }

    @Test
    void aDayWithoutTradedValueUsesTheCloseAsItsAveragePrice() {
        deposit(100000);
        price("NOVAL", LocalDate.of(2026, 11, 27), 100);
        price("NOVAL", DAY, 100, 100, 100, 101, 0, 0);
        entry("NOVAL", 1);
        engine.runPaperDay(portfolio, DAY, SIGNAL_DAY);
        assertEquals(101 * 1.005, jdbc.queryForObject("SELECT fill_price::float8 FROM swing.sim_trade_execution", Double.class), 0.01);
    }

    @Test
    void slippageFollowsTheStocksLiquidity() {
        deposit(100000);
        long id = secId("LIQ");
        jdbc.update("INSERT INTO swing.daily_stock_indicators (security_id, trade_date, avg_turnover_60) VALUES (?, '2026-11-27', 200000000)", id);
        bar("LIQ", 100); entry("LIQ", 1);
        cycle();
        assertEquals(100 * 1.0015, jdbc.queryForObject("SELECT fill_price::float8 FROM swing.sim_trade_execution", Double.class), 0.01);
    }

    @Test
    void equityValuesPositionsAtThePreviousCloseOrTheLastKnownClose() {
        deposit(100000);
        hold("VAL", 100, 100);                         // cash 90,000
        assertEquals(90000 + 100 * 120, engine.equity(portfolio, DAY, Map.of("VAL", new Bar(1, 1, 1, 1, 1, 120))), 1e-6);
        price("VAL", LocalDate.of(2026, 11, 27), 130);
        assertEquals(90000 + 100 * 130, engine.equity(portfolio, DAY, Map.of()), 1e-6, "no bar today: the last known close");
    }

    @Test
    void aBarMustHaveAPriceAndAPreviousCloseToBeUsable() {
        assertFalse(new Bar(0, 1, 1, 1, 1, 1).usable());
        assertFalse(new Bar(1, 1, 1, 1, 0, 1).usable());
        assertFalse(new Bar(1, 1, 1, 1, 1, 0).usable());
        assertTrue(new Bar(1, 2, 1, 1, 1, 1).usable());
        assertFalse(new Bar(1, 2, 1, 1, 1, 1).flat());
    }

    // ---------------------------------------------------------------- stale orders (found in review)

    @Test
    void aSignalsSaleThatFoundNoPriceDiesWithTheSignalButTheOwnersManualOrderWaits() {
        deposit(100000);
        hold("NP", 10, 100);
        hold("MP", 10, 100);
        signal("NP", "EXIT", "CLOSE_BELOW_SMA200", null, 1.0, null);
        engine.requestManualExit(portfolio, "MP", "news", DAY);
        cycle();                                                // no prices at all today
        assertEquals("CANCELLED", jdbc.queryForObject("SELECT order_status FROM swing.sim_trade_order WHERE signal_id IS NOT NULL", String.class));
        assertEquals("PLANNED", jdbc.queryForObject("SELECT order_status FROM swing.sim_trade_order WHERE order_purpose = 'MANUAL_EXIT'", String.class));
        bar("NP", 100); bar("MP", 100);
        cycle();                                                // the strategy must decide again tomorrow night; only the owner's order is still alive
        assertEquals(10, qty("NP"));
        assertEquals(0, qty("MP"));
    }

    @Test
    void aStaleManualOrderCanNeverSellAPositionBoughtLater() {
        deposit(100000);
        hold("XX", 10, 100);
        bar("XX", 100);
        engine.requestManualExit(portfolio, "XX", "news", DAY);
        signal("XX", "EXIT", "CLOSE_BELOW_SMA200", null, 1.0, null);
        cycle();
        assertEquals(0, qty("XX"));
        assertEquals(1, orders("order_status = 'FILLED' AND security_id = " + secId("XX")));
        assertEquals(1, orders("order_status = 'CANCELLED' AND security_id = " + secId("XX")), "the second sale of the same position is void");
        hold("XX", 20, 100);                                    // bought again after the block ended
        cycle();
        assertEquals(20, qty("XX"));
    }

    @Test
    void aFullSaleAndAPartialSaleOfTheSamePositionNeverSellMoreThanIsHeld() {
        deposit(100000);
        hold("PF", 100, 100);
        bar("PF", 100);
        engine.requestManualExit(portfolio, "PF", "news", DAY);
        signal("PF", "PARTIAL_EXIT", "PROFIT_TARGET_REACHED", null, 0.10, "{\"done_partial\":true}");
        var r = cycle();
        assertEquals(1, r.sells());
        assertEquals(0, qty("PF"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.sim_position WHERE quantity < 0", Integer.class));
    }

    @Test
    void missingOrDuplicateInputsGiveClearErrorsNotServerFailures() {
        secId("LIQUIDBEES");
        assertThrows(IllegalArgumentException.class, () -> engine.deposit(portfolio, null, DAY, "x"));
        assertThrows(IllegalArgumentException.class, () -> engine.withdraw(portfolio, null, DAY, "x"));
        hold("RSN", 1, 1);
        assertThrows(IllegalArgumentException.class, () -> engine.requestManualExit(portfolio, "RSN", " ", DAY));
        assertThrows(IllegalArgumentException.class, () -> engine.requestManualExit(portfolio, "RSN", null, DAY));
        engine.createPaperPortfolio("TREND_MOMENTUM", "Twin", BigDecimal.TEN, "LIQUIDBEES", DAY);
        assertThrows(IllegalArgumentException.class, () -> engine.createPaperPortfolio("TREND_MOMENTUM", "Twin", BigDecimal.TEN, "LIQUIDBEES", DAY));
    }

    // ---------------------------------------------------------------- parking and bookkeeping corners

    @Test
    void aSecondParkingBuyAddsToTheExistingEtfPositionAtAWeightedCost() {
        portfolio = newPortfolio(true);
        deposit(100000);
        bar("LIQUIDBEES", 1000);
        cycle();
        long first = qty("LIQUIDBEES");
        deposit(50000);
        bar("LIQUIDBEES", 1010);
        cycle();
        assertTrue(qty("LIQUIDBEES") > first + 40, "the new money was parked too");
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.sim_position WHERE position_status = 'OPEN' AND security_id = ?", Integer.class, secId("LIQUIDBEES")), "one ETF position, not two");
        double avg = jdbc.queryForObject("SELECT average_cost::float8 FROM swing.sim_position WHERE security_id = ?", Double.class, secId("LIQUIDBEES"));
        assertTrue(avg > 1000 && avg < 1012, "weighted cost between the two buying prices: " + avg);
    }

    @Test
    void withoutAnEtfPriceIdleCashStaysCashAndTheDayCarriesOn() {
        portfolio = newPortfolio(true);
        deposit(100000);
        var r = cycle();
        assertEquals(0, r.parkOrders());
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("idle cash not parked")));
        assertEquals(100000, engine.cash(portfolio), 1e-9);
    }

    @Test
    void aBuyOrderThatAlreadyExistsForTheDayIsNeverPlacedTwice() {
        deposit(100000);
        bar("DUP", 100);
        entry("DUP", 1);
        jdbc.update("INSERT INTO swing.sim_trade_order (portfolio_id, security_id, side, order_purpose, planned_for_date, quantity, client_ref, order_status) VALUES (?,?,'BUY','ENTRY',?,1,?,'FILLED')", portfolio, secId("DUP"), DAY, "P" + portfolio + ":" + DAY + ":DUP:BUY");
        var r = cycle();
        assertEquals(0, r.buys());
        assertEquals(0, qty("DUP"));
        assertEquals(100000, engine.cash(portfolio), 1e-9);
    }

    @Test
    void theValueOfAHoldingFallsBackToTheLastCloseWhenTheBarHasNoPreviousClose() {
        deposit(100000);
        hold("FB", 10, 100);
        price("FB", LocalDate.of(2026, 11, 27), 120);
        assertEquals(99000 + 10 * 120, engine.equity(portfolio, DAY, Map.of("FB", new Bar(1, 1, 1, 1, 1, 0))), 1e-6);
    }

    @Test
    void priceBandLocksNeedAFlatBarAndAGapOfAtLeastFourAndAHalfPercent() {
        assertTrue(new Bar(105, 105, 105, 105, 105, 100).lockedUp());
        assertFalse(new Bar(104, 104, 104, 104, 104, 100).lockedUp(), "a 4% gap is not a lock");
        assertFalse(new Bar(105, 106, 105, 105, 105, 100).lockedUp(), "a bar that moved is not a lock");
        assertTrue(new Bar(95, 95, 95, 95, 95, 100).lockedDown());
        assertFalse(new Bar(105, 105, 105, 105, 105, 100).lockedDown());
        assertTrue(new Bar(100, 100, 100, 100, 100, 100).flat());
    }
}
