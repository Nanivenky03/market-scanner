package com.trading.scanner.swing.portfolio;

import com.trading.scanner.swing.SwingDbTestBase;
import com.trading.scanner.swing.broker.Broker;
import com.trading.scanner.swing.broker.OrderExecutor;
import com.trading.scanner.swing.broker.PaperBroker;
import com.trading.scanner.swing.broker.QuoteSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** The live stages (exits, entries, parking, end of day) with a paper broker on a scripted order book, and with refusing brokers. */
class OrderEngineStagesDbTest extends SwingDbTestBase {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 30), SIGNAL_DAY = LocalDate.of(2026, 11, 27);

    /** A live book the test can change between two tries (the executor's pause is the moment to do it). */
    static final class Book implements QuoteSource {
        final Map<String, Quote> quotes = new HashMap<>();
        void set(String symbol, double ltp, List<Level> bids, List<Level> asks) { quotes.put(symbol, new Quote(ltp, ltp, ltp * 1.01, ltp * 0.99, ltp, bids, asks, null, null)); }
        @Override public Map<String, Quote> quotes(Collection<String> symbols) {
            Map<String, Quote> out = new HashMap<>();
            for (String s : symbols) if (quotes.containsKey(s)) out.put(s, quotes.get(s));
            return out;
        }
    }

    private static QuoteSource.Level lv(double p, long q) { return new QuoteSource.Level(p, q); }

    private final Book book = new Book();
    private final List<Runnable> afterPause = new ArrayList<>();
    private OrderEngine engine;
    private OrderExecutor executor;
    private long strategy, portfolio, run;

    @BeforeEach
    void setUp() {
        book.quotes.clear();
        afterPause.clear();
        engine = new OrderEngine(jdbc);
        executor = new OrderExecutor(new OrderExecutor.Policy(0.01, 0.003, 6, 3, 1), ms -> { if (!afterPause.isEmpty()) afterPause.remove(0).run(); });
        strategy = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config WHERE strategy_code = 'TREND_MOMENTUM'", Long.class);
        portfolio = newPortfolio(false);
    }

    private long newPortfolio(boolean withParking) {
        Long park = withParking ? secId("LIQUIDBEES") : null;
        long id = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date, parking_security_id) VALUES (?, ?, 'PAPER', 100000, '2026-01-01', ?) RETURNING portfolio_id", Long.class, strategy, "P" + System.nanoTime(), park);
        run = jdbc.queryForObject("INSERT INTO swing.strategy_run (portfolio_id, rules_version, rules_snapshot, business_date, run_status) VALUES (?,1,'{}',?,'COMPLETED') RETURNING run_id", Long.class, id, SIGNAL_DAY);
        return id;
    }

    private OrderEngine.Session session(Broker broker, BooleanSupplier expired) { return engine.liveSession(DAY, broker, book, executor, expired); }

    private OrderEngine.Session paper() { return session(new PaperBroker(book, engine::slippage), () -> false); }

    private void deposit(double amount) { engine.deposit(portfolio, BigDecimal.valueOf(amount), DAY, "t"); }

    private long hold(String symbol, long qty, double cost) {
        price(symbol, SIGNAL_DAY, cost);
        long pos = jdbc.queryForObject("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',?,?,'2026-10-01') RETURNING position_id", Long.class, portfolio, secId(symbol), qty, cost);
        jdbc.update("INSERT INTO swing.sim_position_event (position_id, event_date, event_type, quantity_change, quantity_after, average_cost_after) VALUES (?,'2026-10-01','BUY',?,?,?)", pos, qty, qty, cost);
        jdbc.update("INSERT INTO swing.sim_cash_ledger (portfolio_id, entry_date, entry_type, amount) VALUES (?,'2026-10-01','BUY',?)", portfolio, -qty * cost);
        return pos;
    }

    private void signal(String symbol, String type, Integer rank, Double fraction) {
        jdbc.update("INSERT INTO swing.strategy_signal (run_id, security_id, signal_type, reason_code, rank_no, exit_fraction) VALUES (?,?,?,'TEST',?,?)", run, secId(symbol), type, rank, fraction);
    }

    private long qty(String symbol) {
        return jdbc.queryForList("SELECT quantity FROM swing.sim_position p JOIN swing.symbol_config c USING (security_id) WHERE p.portfolio_id = ? AND c.current_symbol = ? AND p.position_status = 'OPEN'", Long.class, portfolio, symbol).stream().findFirst().orElse(0L);
    }

    private Map<String, Object> order(String symbol, String side) {
        return jdbc.queryForMap("SELECT o.* FROM swing.sim_trade_order o JOIN swing.symbol_config c USING (security_id) WHERE o.portfolio_id = ? AND c.current_symbol = ? AND o.side = ? ORDER BY order_id DESC LIMIT 1", portfolio, symbol, side);
    }

    private int executions(String symbol) {
        return jdbc.queryForObject("SELECT count(*) FROM swing.sim_trade_execution e JOIN swing.sim_trade_order o USING (order_id) JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = ? AND o.portfolio_id = ?", Integer.class, symbol, portfolio);
    }

    // ---------------------------------------------------------------- exits

    @Test
    void aLockedHoldingIsNeverSoldByTheStrategyButTheOwnerStillCan() {
        deposit(150000);
        hold("XXX", 100, 100);
        hold("YYY", 100, 100);
        signal("XXX", "EXIT", null, null);
        signal("YYY", "EXIT", null, null);
        engine.setAutoSellLock(portfolio, "XXX", true);
        book.set("XXX", 110, List.of(lv(110, 500)), List.of(lv(110.2, 500)));
        book.set("YYY", 110, List.of(lv(110, 500)), List.of(lv(110.2, 500)));
        var r = engine.exitStage(portfolio, DAY, SIGNAL_DAY, paper());
        assertEquals(1, r.sells(), "only the unlocked holding is sold");
        assertEquals(100, qty("XXX"));
        assertEquals(0, qty("YYY"));
        assertEquals("LOCKED_BY_OWNER", jdbc.queryForObject("SELECT status_reason FROM swing.strategy_signal s JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = 'XXX'", String.class));
        assertEquals("SKIPPED", jdbc.queryForObject("SELECT signal_status FROM swing.strategy_signal s JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = 'XXX'", String.class));
        engine.setAutoSellLock(portfolio, "XXX", false);
        assertFalse(jdbc.queryForObject("SELECT auto_sell_locked FROM swing.sim_position WHERE security_id = ?", Boolean.class, secId("XXX")));
        assertThrows(IllegalArgumentException.class, () -> engine.setAutoSellLock(portfolio, "NOSUCH", true));
        assertThrows(IllegalArgumentException.class, () -> engine.setAutoSellLock(portfolio, "LIQUIDBEES", true), "the parking ETF is not a strategy position");
    }

    @Test
    void aSaleThatFillsInPartIsCompletedOnTheNextLookAndEveryFillIsBooked() {
        deposit(150000);
        hold("XXX", 100, 100);
        signal("XXX", "EXIT", null, null);
        book.set("XXX", 110, List.of(lv(110, 40)), List.of(lv(110.2, 500)));
        afterPause.add(() -> book.set("XXX", 110, List.of(lv(109.8, 200)), List.of()));
        var r = engine.exitStage(portfolio, DAY, SIGNAL_DAY, paper());
        assertEquals(1, r.sells());
        assertEquals(0, qty("XXX"));
        assertEquals(2, executions("XXX"), "one execution per fill: the average price is not guessed");
        var o = order("XXX", "SELL");
        assertEquals("FILLED", o.get("order_status"));
        assertEquals(100L, ((Number) o.get("filled_quantity")).longValue());
        assertEquals(2, o.get("attempts"));
        double proceeds = jdbc.queryForObject("SELECT sum(gross_value)::float8 FROM swing.sim_trade_execution", Double.class);
        assertEquals(40 * 110.0 + 60 * 109.8, proceeds, 1e-6);
        assertTrue(jdbc.queryForObject("SELECT sum(charges_total)::float8 FROM swing.sim_trade_execution", Double.class) > 0);
        assertEquals("EXECUTED", jdbc.queryForObject("SELECT signal_status FROM swing.strategy_signal WHERE signal_type = 'EXIT'", String.class));
        double dp = DeliveryChargeCalculator.KOTAK_DP_CHARGE;
        double second = jdbc.queryForObject("SELECT charges_total::float8 FROM swing.sim_trade_execution ORDER BY execution_id DESC LIMIT 1", Double.class);
        double first = jdbc.queryForObject("SELECT charges_total::float8 FROM swing.sim_trade_execution ORDER BY execution_id LIMIT 1", Double.class);
        assertTrue(first > dp && second < dp, "the DP charge is paid once for the sale, on the first fill: " + first + " / " + second);
    }

    @Test
    void aSaleTheWindowEndsOnLeavesTheRestHeldAndTheOrderPartial() {
        deposit(150000);
        hold("XXX", 100, 100);
        signal("XXX", "EXIT", null, null);
        book.set("XXX", 110, List.of(lv(110, 30)), List.of());
        int[] looks = {0};
        var r = engine.exitStage(portfolio, DAY, SIGNAL_DAY, session(new PaperBroker(book, engine::slippage), () -> ++looks[0] > 2));
        assertEquals(1, r.sells());
        assertEquals(70, qty("XXX"), "what was not sold is still held; tomorrow's run signals the exit again");
        assertEquals("PARTIAL", order("XXX", "SELL").get("order_status"));
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("sold 30 of 100")), r.notes().toString());
    }

    @Test
    void anExitStageThatStartsAfterItsWindowTradesNothing() {
        deposit(150000);
        hold("XXX", 100, 100);
        signal("XXX", "EXIT", null, null);
        book.set("XXX", 110, List.of(lv(110, 500)), List.of());
        var r = engine.exitStage(portfolio, DAY, SIGNAL_DAY, session(new PaperBroker(book, engine::slippage), () -> true));
        assertEquals(0, r.sells());
        assertEquals(100, qty("XXX"));
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("window ended")));
    }

    @Test
    void aSaleTheBrokerRefusedIsRejectedWithItsCodeAndTheSignalWaitsToExpire() {
        deposit(150000);
        hold("XXX", 100, 100);
        signal("XXX", "EXIT", null, null);
        book.set("XXX", 110, List.of(lv(110, 500)), List.of());
        Broker refusing = r -> Broker.Result.rejected("K7", "RMS:55", "security is suspended");
        var out = engine.exitStage(portfolio, DAY, SIGNAL_DAY, session(refusing, () -> false));
        assertEquals(0, out.sells());
        assertEquals(100, qty("XXX"));
        var o = order("XXX", "SELL");
        assertEquals("REJECTED", o.get("order_status"));
        assertEquals("RMS:55", o.get("reject_code"));
        assertEquals("K7", o.get("broker_order_ref"));
        assertEquals("PLANNED", jdbc.queryForObject("SELECT signal_status FROM swing.strategy_signal WHERE signal_type = 'EXIT'", String.class));
        engine.closeDay(portfolio, SIGNAL_DAY);
        assertEquals("CANCELLED", jdbc.queryForObject("SELECT signal_status FROM swing.strategy_signal WHERE signal_type = 'EXIT'", String.class));
    }

    @Test
    void theOwnersManualSaleThatCouldNotBeFilledWaitsForTomorrowInsteadOfDying() {
        deposit(150000);
        hold("XXX", 100, 100);
        engine.requestManualExit(portfolio, "XXX", "bad news", DAY);
        book.set("XXX", 110, List.of(), List.of());
        int[] looks = {0};
        engine.exitStage(portfolio, DAY, SIGNAL_DAY, session(new Broker() { public Result place(Request r) { return Result.of("K", List.of()); } }, () -> ++looks[0] > 1));
        assertEquals("PLANNED", order("XXX", "SELL").get("order_status"));
        assertEquals(100, qty("XXX"));
        engine.closeDay(portfolio, SIGNAL_DAY);
        assertEquals("PLANNED", order("XXX", "SELL").get("order_status"), "closing the day does not touch an order without a signal");
    }

    // ---------------------------------------------------------------- entries

    @Test
    void entriesAreSentOneAtATimeInRankOrderAndABuyFillingInPartAveragesItsCost() {
        deposit(100000);
        signal("AAA", "ENTRY", 1, null);
        signal("BBB", "ENTRY", 2, null);
        price("AAA", SIGNAL_DAY, 100); price("BBB", SIGNAL_DAY, 50);
        book.set("AAA", 100, List.of(), List.of(lv(100.0, 30), lv(100.4, 500)));
        book.set("BBB", 50, List.of(), List.of(lv(50.0, 5000)));
        List<String> seen = new ArrayList<>();
        PaperBroker inner = new PaperBroker(book, engine::slippage);
        Broker spy = r -> { seen.add(r.symbol() + ":" + r.quantity()); return inner.place(r); };
        var r = engine.entryStage(portfolio, DAY, SIGNAL_DAY, session(spy, () -> false));
        assertEquals(2, r.buys());
        assertEquals("AAA", seen.get(0).split(":")[0]);
        assertEquals("BBB", seen.get(seen.size() - 1).split(":")[0], "the second stock is only sent after the first order is finished");
        long a = qty("AAA");
        assertTrue(a >= 90 && a <= 100, "10% of the account at about 100 each: " + a);
        double cost = jdbc.queryForObject("SELECT average_cost::float8 FROM swing.sim_position p JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = 'AAA'", Double.class);
        assertEquals((30 * 100.0 + (a - 30) * 100.4) / a, cost, 1e-3, "the cost is the average of the two fills");
        assertEquals(2, executions("AAA"));
        var o = order("AAA", "BUY");
        assertEquals(101.0, ((Number) o.get("limit_price")).doubleValue(), 1e-9, "the limit is the plan plus the 1% cap");
        assertEquals("EXECUTED", jdbc.queryForObject("SELECT signal_status FROM swing.strategy_signal s JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = 'AAA'", String.class));
    }

    @Test
    void aBuyTheBrokerRefusedDoesNotStopTheNextCandidate() {
        deposit(100000);
        signal("AAA", "ENTRY", 1, null);
        signal("BBB", "ENTRY", 2, null);
        price("AAA", SIGNAL_DAY, 100); price("BBB", SIGNAL_DAY, 50);
        book.set("AAA", 100, List.of(), List.of(lv(100.0, 5000)));
        book.set("BBB", 50, List.of(), List.of(lv(50.0, 5000)));
        PaperBroker inner = new PaperBroker(book, engine::slippage);
        Broker picky = r -> r.symbol().equals("AAA") ? Broker.Result.rejected("K1", "E7", "security is suspended") : inner.place(r);
        var r = engine.entryStage(portfolio, DAY, SIGNAL_DAY, session(picky, () -> false));
        assertEquals(1, r.buys());
        assertEquals(0, qty("AAA"));
        assertTrue(qty("BBB") > 0);
        assertEquals("REJECTED", order("AAA", "BUY").get("order_status"));
        assertEquals("PLANNED", jdbc.queryForObject("SELECT signal_status FROM swing.strategy_signal s JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = 'AAA'", String.class));
    }

    @Test
    void aBuyThatNeverFillsIsCancelledAndNoPositionIsCreated() {
        deposit(100000);
        signal("AAA", "ENTRY", 1, null);
        price("AAA", SIGNAL_DAY, 100);
        book.set("AAA", 100, List.of(), List.of(lv(103.0, 5000)));                   // every ask is above the cap
        var r = engine.entryStage(portfolio, DAY, SIGNAL_DAY, session(new PaperBroker(book, engine::slippage), new BooleanSupplier() { int n; public boolean getAsBoolean() { return ++n > 3; } }));
        assertEquals(0, r.buys());
        assertEquals(0, qty("AAA"));
        assertEquals("CANCELLED", order("AAA", "BUY").get("order_status"));
        assertEquals(0, ((Number) order("AAA", "BUY").get("filled_quantity")).longValue());
    }

    @Test
    void theParkingEtfSaleThatFundsTheBuysSellsOnlyWhatTheBrokerFilled() {
        portfolio = newPortfolio(true);
        deposit(100000);
        price("LIQUIDBEES", SIGNAL_DAY, 1000);
        book.set("LIQUIDBEES", 1000, List.of(lv(999.9, 1000)), List.of(lv(1000.1, 1000)));
        var parkResult = engine.parkStage(portfolio, DAY, paper());                // park everything above the buffer
        assertEquals(1, parkResult.parkOrders());
        long parked = qty("LIQUIDBEES");
        assertTrue(parked > 90);
        signal("AAA", "ENTRY", 1, null);
        price("AAA", SIGNAL_DAY, 100);
        book.set("AAA", 100, List.of(), List.of(lv(100.0, 5000)));
        var r = engine.entryStage(portfolio, DAY, SIGNAL_DAY, paper());
        assertEquals(1, r.buys());
        assertEquals(1, r.parkOrders(), "one ETF sale");
        assertTrue(qty("LIQUIDBEES") < parked);
        assertTrue(qty("AAA") > 90);
    }

    @Test
    void theStagesRunInOrderOnTheSameDayAndTheLeftoverIsParkedLast() {
        portfolio = newPortfolio(true);
        deposit(100000);
        price("LIQUIDBEES", SIGNAL_DAY, 1000);
        book.set("LIQUIDBEES", 1000, List.of(lv(999.9, 1000)), List.of(lv(1000.1, 1000)));
        signal("AAA", "ENTRY", 1, null);
        price("AAA", SIGNAL_DAY, 100);
        book.set("AAA", 100, List.of(), List.of(lv(100.0, 5000)));
        engine.exitStage(portfolio, DAY, SIGNAL_DAY, paper());
        engine.entryStage(portfolio, DAY, SIGNAL_DAY, paper());
        var parked = engine.parkStage(portfolio, DAY, paper());
        assertEquals(1, parked.parkOrders());
        assertTrue(qty("AAA") > 90 && qty("LIQUIDBEES") > 70);
        engine.closeDay(portfolio, SIGNAL_DAY);
        long lastBuy = jdbc.queryForObject("SELECT max(order_id) FROM swing.sim_trade_order WHERE order_purpose = 'ENTRY'", Long.class);
        long park = jdbc.queryForObject("SELECT max(order_id) FROM swing.sim_trade_order WHERE order_purpose = 'PARKING'", Long.class);
        assertTrue(park > lastBuy);
    }

    // ---------------------------------------------------------------- shares credited later than the ex-date (real money)

    private Broker withHoldings(java.util.function.Function<String, Long> held) {
        PaperBroker inner = new PaperBroker(book, engine::slippage);
        return new Broker() {
            @Override public Result place(Request r) { return inner.place(r); }
            @Override public java.util.OptionalLong holdings(String symbol) { Long h = held.apply(symbol); return h == null ? java.util.OptionalLong.empty() : java.util.OptionalLong.of(h); }
        };
    }

    @Test
    void aSaleIsCappedAtWhatTheBrokerShowsAndTheRestIsSoldWhenItAppears() {
        deposit(150000);
        hold("XXX", 200, 100);                                  // the position says 200 shares (a bonus is expected), the broker shows 100
        signal("XXX", "EXIT", null, null);
        book.set("XXX", 110, List.of(lv(110, 1000)), List.of());
        var r = engine.exitStage(portfolio, DAY, SIGNAL_DAY, session(withHoldings(sym -> 100L), () -> false));
        assertEquals(1, r.sells());
        assertEquals(100, qty("XXX"), "100 sold, 100 still held");
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("the broker shows 100 of 200")), r.notes().toString());
        assertEquals(100L, ((Number) order("XXX", "SELL").get("filled_quantity")).longValue());
    }

    @Test
    void aSaleWhenTheBrokerShowsNothingWaitsAndAnUnknownHoldingIsNotAnObstacle() {
        deposit(150000);
        hold("XXX", 100, 100);
        signal("XXX", "EXIT", null, null);
        book.set("XXX", 110, List.of(lv(110, 1000)), List.of());
        var wait = engine.exitStage(portfolio, DAY, SIGNAL_DAY, session(withHoldings(sym -> 0L), () -> false));
        assertEquals(0, wait.sells());
        assertEquals(100, qty("XXX"));
        var unknown = engine.exitStage(portfolio, DAY, SIGNAL_DAY, session(withHoldings(sym -> null), () -> false));
        assertEquals(1, unknown.sells(), "if the holdings cannot be read the order goes with our quantity and the broker's own refusal rules apply");
    }

    @Test
    void theCreditOfBonusSharesIsPickedUpOnceTheyShowAndAMissingOneIsReportedAfterTenDays() {
        deposit(150000);
        long pos = hold("XXX", 100, 50);
        jdbc.update("UPDATE swing.sim_position SET stage_state = '{\"credit_expected\":200}'::jsonb WHERE position_id = ?", pos);
        jdbc.update("INSERT INTO swing.sim_position_event (position_id, event_date, event_type, quantity_change, quantity_after, average_cost_after, note) VALUES (?,?,'CORPORATE_ACTION',0,100,50,'price factor 0.5: 200 shares expected, waiting for the broker to credit them (100 held)')", pos, DAY.minusDays(2));
        assertTrue(engine.reconcileCredits(portfolio, withHoldings(sym -> 100L), DAY).isEmpty(), "not credited yet, and only two days: nothing to say");
        assertEquals(100, qty("XXX"));
        assertTrue(engine.reconcileCredits(portfolio, withHoldings(sym -> null), DAY).isEmpty(), "unknown holdings change nothing");
        var late = engine.reconcileCredits(portfolio, withHoldings(sym -> 100L), DAY.plusDays(12));
        assertTrue(late.get(0).contains("still not credited after ten days"), late.toString());
        var done = engine.reconcileCredits(portfolio, withHoldings(sym -> 200L), DAY);
        assertTrue(done.get(0).contains("credited, 200 held"));
        assertEquals(200, qty("XXX"));
        assertFalse(jdbc.queryForObject("SELECT jsonb_exists(stage_state, 'credit_expected') FROM swing.sim_position WHERE position_id = ?", Boolean.class, pos));
        assertTrue(engine.reconcileCredits(portfolio, withHoldings(sym -> 200L), DAY).isEmpty(), "done once");
        assertEquals(3, jdbc.queryForObject("SELECT count(*) FROM swing.sim_position_event WHERE position_id = ?", Integer.class, pos));
    }

    // ---------------------------------------------------------------- the broker's real funds and order book

    /** A paper broker that also reports funds and open orders the way a real one does. */
    private Broker realLike(double funds, boolean fundsReadable, java.util.Set<String> open) {
        PaperBroker inner = new PaperBroker(book, engine::slippage);
        double[] left = {funds};
        return new Broker() {
            @Override public Result place(Request r) {
                Result res = inner.place(r);
                for (Fill f : res.fills()) left[0] += (r.buy() ? -1 : 1) * f.quantity() * f.price();
                return res;
            }
            @Override public java.util.OptionalDouble availableFunds() { return fundsReadable ? java.util.OptionalDouble.of(left[0]) : java.util.OptionalDouble.empty(); }
            @Override public boolean requiresFunds() { return true; }
            @Override public boolean hasOpenOrder(String symbol) { return open.contains(symbol); }
        };
    }

    @Test
    void theBrokersRealFundsLimitEveryPurchaseEvenWhenOurOwnLedgerHasMore() {
        deposit(100000);
        signal("AAA", "ENTRY", 1, null);
        signal("BBB", "ENTRY", 2, null);
        price("AAA", SIGNAL_DAY, 100); price("BBB", SIGNAL_DAY, 100);
        book.set("AAA", 100, List.of(), List.of(lv(100.0, 5000)));
        book.set("BBB", 100, List.of(), List.of(lv(100.0, 5000)));
        var r = engine.entryStage(portfolio, DAY, SIGNAL_DAY, session(realLike(7000, true, java.util.Set.of()), () -> false));
        assertEquals(1, r.buys(), "the broker has 7,000: one purchase of about that size, then nothing is left for the second");
        long a = qty("AAA");
        assertTrue(a >= 60 && a <= 69, "bought " + a + " shares for a budget of 7,000 and not the 10,000 target");
        assertEquals(0, qty("BBB"));
    }

    @Test
    void realMoneyThatCannotReadTheBrokersFundsSendsNothing() {
        deposit(100000);
        signal("AAA", "ENTRY", 1, null);
        price("AAA", SIGNAL_DAY, 100);
        book.set("AAA", 100, List.of(), List.of(lv(100.0, 5000)));
        var r = engine.entryStage(portfolio, DAY, SIGNAL_DAY, session(realLike(0, false, java.util.Set.of()), () -> false));
        assertEquals(0, r.buys());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.sim_trade_order", Integer.class), "no order was even created");
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("funds could not be read")), r.notes().toString());
    }

    @Test
    void aStockWithAnOpenOrderAtTheBrokerIsNeverOrderedAgainNeitherBoughtNorSold() {
        deposit(150000);
        hold("XXX", 100, 100);
        signal("XXX", "EXIT", null, null);
        signal("AAA", "ENTRY", 1, null);
        price("AAA", SIGNAL_DAY, 100);
        book.set("XXX", 110, List.of(lv(110, 1000)), List.of());
        book.set("AAA", 100, List.of(), List.of(lv(100.0, 5000)));
        var open = java.util.Set.of("XXX", "AAA");
        var out = engine.exitStage(portfolio, DAY, SIGNAL_DAY, session(realLike(1e9, true, open), () -> false));
        assertEquals(0, out.sells());
        assertEquals(100, qty("XXX"));
        assertTrue(out.notes().stream().anyMatch(n -> n.contains("open order at the broker")));
        var in = engine.entryStage(portfolio, DAY, SIGNAL_DAY, session(realLike(1e9, true, open), () -> false));
        assertEquals(0, in.buys());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.sim_trade_order WHERE side = 'BUY'", Integer.class));
    }

    @Test
    void aStockTheOwnerBuysIsNotSoldByTheStrategyForFortyFiveDaysAndBuyingMoreChangesNothing() {
        deposit(100000);
        price("NEWCO", SIGNAL_DAY, 100);
        book.set("NEWCO", 100, List.of(lv(99.9, 5000)), List.of(lv(100.1, 5000)));
        assertEquals("FILLED", manual("NEWCO", "BUY", 10, null).status());
        assertEquals(DAY.plusDays(45), jdbc.queryForObject("SELECT strategy_sell_hold_until FROM swing.sim_position WHERE security_id = ?", java.sql.Date.class, secId("NEWCO")).toLocalDate());
        signal("NEWCO", "EXIT", null, null);
        var r = engine.exitStage(portfolio, DAY, SIGNAL_DAY, paper());
        assertEquals(0, r.sells(), "inside the 45 days the strategy sells nothing of it");
        assertEquals(10, qty("NEWCO"));
        assertEquals("NEW_MANUAL_BUY", jdbc.queryForObject("SELECT status_reason FROM swing.strategy_signal", String.class));
        jdbc.update("UPDATE swing.sim_position SET strategy_sell_hold_until = ? WHERE security_id = ?", java.sql.Date.valueOf(DAY), secId("NEWCO"));       // the 45 days are over
        jdbc.update("UPDATE swing.strategy_signal SET signal_status = 'PLANNED', status_reason = NULL");
        assertEquals(1, engine.exitStage(portfolio, DAY, SIGNAL_DAY, paper()).sells(), "after the 45 days the same rules sell it");
        // buying more of a stock the strategy already holds does not start a protection
        hold("OLDCO", 100, 100);
        book.set("OLDCO", 100, List.of(lv(99.9, 5000)), List.of(lv(100.1, 5000)));
        assertEquals("FILLED", manual("OLDCO", "BUY", 5, null).status());
        assertNull(jdbc.queryForObject("SELECT strategy_sell_hold_until FROM swing.sim_position WHERE security_id = ?", java.sql.Date.class, secId("OLDCO")));
        // the owner's own full sale blocks buying the stock back for the 45 days
        assertEquals("FILLED", manual("OLDCO", "SELL", 105, null).status());
        assertEquals(DAY.plusDays(45), jdbc.queryForObject("SELECT blocked_until FROM swing.sim_trade_block WHERE security_id = ?", java.sql.Date.class, secId("OLDCO")).toLocalDate());
    }

    @Test
    void aManualBuyUsesTheBrokersFundsAndRefusesWhenTheyCannotBeRead() {
        deposit(100000);
        price("NEWCO", SIGNAL_DAY, 100);
        book.set("NEWCO", 100, List.of(), List.of(lv(100.0, 5000)));
        assertThrows(IllegalArgumentException.class, () -> engine.manualOrder(portfolio, DAY, "NEWCO", "BUY", 100, null, session(realLike(5000, true, java.util.Set.of()), () -> false)), "5,000 at the broker is not enough for 100 shares");
        assertThrows(IllegalArgumentException.class, () -> engine.manualOrder(portfolio, DAY, "NEWCO", "BUY", 10, null, session(realLike(0, false, java.util.Set.of()), () -> false)));
        assertThrows(IllegalArgumentException.class, () -> engine.manualOrder(portfolio, DAY, "NEWCO", "BUY", 10, null, session(realLike(1e9, true, java.util.Set.of("NEWCO")), () -> false)));
        assertEquals("FILLED", engine.manualOrder(portfolio, DAY, "NEWCO", "BUY", 10, null, session(realLike(1e9, true, java.util.Set.of()), () -> false)).status());
    }

    @Test
    void idleCashIsParkedDownToTheSmallBufferAndASmallAmountIsParkedToo() {
        portfolio = newPortfolio(true);
        deposit(3000);
        price("LIQUIDBEES", SIGNAL_DAY, 1000);
        book.set("LIQUIDBEES", 1000, List.of(lv(999.9, 1000)), List.of(lv(1000.1, 1000)));
        var r = engine.parkStage(portfolio, DAY, paper());
        assertEquals(1, r.parkOrders(), "3,000 is parked: the minimum is 1,000 now");
        assertEquals(2, qty("LIQUIDBEES"), "whole units only: the leftover is less than one unit plus the small buffer");
        assertTrue(engine.cash(portfolio) < 1000 + 0.002 * 3000 + 50, "left in cash: " + engine.cash(portfolio));
    }

    // ---------------------------------------------------------------- the owner's own orders

    private OrderEngine.ManualResult manual(String symbol, String side, long qty, Double limit) {
        return engine.manualOrder(portfolio, DAY, symbol, side, qty, limit, paper());
    }

    @Test
    void aManualBuyOpensAPositionAtTheAverageOfItsFillsThroughTheSameBookkeeping() {
        deposit(100000);
        price("NEWCO", SIGNAL_DAY, 100);
        book.set("NEWCO", 100, List.of(), List.of(lv(100.0, 30), lv(100.3, 500)));
        var r = manual("newco".toUpperCase(), "BUY", 50, 101.0);
        assertEquals("FILLED", r.status());
        assertEquals(50, r.filled());
        assertEquals((30 * 100.0 + 20 * 100.3) / 50, r.averagePrice(), 0.006);
        assertEquals(50, qty("NEWCO"));
        var o = order("NEWCO", "BUY");
        assertEquals("MANUAL_BUY", o.get("order_purpose"));
        assertEquals(101.0, ((Number) o.get("limit_price")).doubleValue(), 1e-9);
        assertEquals(2, executions("NEWCO"));
        assertTrue(engine.cash(portfolio) < 100000 - 5000);
    }

    @Test
    void aManualBuyOfAHeldStockAddsAtTheWeightedCost() {
        deposit(200000);
        hold("HELD", 100, 100);
        book.set("HELD", 120, List.of(), List.of(lv(120.0, 1000)));
        manual("HELD", "BUY", 100, null);
        assertEquals(200, qty("HELD"));
        double avg = jdbc.queryForObject("SELECT average_cost::float8 FROM swing.sim_position p JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = 'HELD' AND p.position_status = 'OPEN'", Double.class);
        assertEquals(110.0, avg, 0.01);
    }

    @Test
    void aManualSalePartOrAllReducesThePositionAndAFullSaleBlocksBuyingItBack() {
        deposit(150000);
        hold("XXX", 100, 100);
        book.set("XXX", 110, List.of(lv(110, 1000)), List.of());
        var part = manual("XXX", "SELL", 40, null);
        assertEquals(40, part.filled());
        assertEquals(60, qty("XXX"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.sim_trade_block", Integer.class), "a part sale blocks nothing");
        manual("XXX", "SELL", 60, 109.0);
        assertEquals(0, qty("XXX"));
        assertEquals("MANUAL_SELL", order("XXX", "SELL").get("order_purpose"));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.sim_trade_block", Integer.class), "a full sale blocks the stock like a manual exit");
    }

    @Test
    void aManualOrderThatCannotBeDoneIsRefusedBeforeAnythingIsSent() {
        deposit(10000);
        hold("XXX", 10, 100);
        book.set("XXX", 110, List.of(lv(110, 1000)), List.of(lv(110, 1000)));
        assertThrows(IllegalArgumentException.class, () -> manual("XXX", "SELL", 11, null), "more than held");
        assertThrows(IllegalArgumentException.class, () -> manual("XXX", "BUY", 1000, null), "not enough cash");
        assertThrows(IllegalArgumentException.class, () -> manual("NOSUCH", "BUY", 1, null), "unknown symbol");
        assertThrows(IllegalArgumentException.class, () -> manual("XXX", "HOLD", 1, null));
        assertThrows(IllegalArgumentException.class, () -> manual("XXX", "BUY", 0, null));
        assertThrows(IllegalArgumentException.class, () -> manual("XXX", "BUY", 1, -5.0));
        secId("NOQUOTE");
        assertThrows(IllegalArgumentException.class, () -> manual("NOQUOTE", "BUY", 1, null), "no live price");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.sim_trade_order WHERE order_purpose LIKE 'MANUAL_%' AND order_status <> 'PLANNED'", Integer.class));
    }

    @Test
    void aManualLimitBuyThatTheMarketNeverReachesIsCancelledAndLeavesNothingBehind() {
        deposit(100000);
        price("NEWCO", SIGNAL_DAY, 100);
        book.set("NEWCO", 100, List.of(), List.of(lv(100.0, 500)));
        var r = manual("NEWCO", "BUY", 10, 95.0);
        assertEquals("CANCELLED", r.status());
        assertEquals(0, r.filled());
        assertEquals(0, qty("NEWCO"));
        assertEquals(100000.0, engine.cash(portfolio), 1e-6);
    }

    @Test
    void twoManualOrdersOnTheSameDayGetTheirOwnReferences() {
        deposit(100000);
        price("NEWCO", SIGNAL_DAY, 100);
        book.set("NEWCO", 100, List.of(lv(100, 1000)), List.of(lv(100.0, 1000)));
        manual("NEWCO", "BUY", 10, null);
        manual("NEWCO", "BUY", 10, null);
        assertEquals(2, jdbc.queryForObject("SELECT count(DISTINCT client_ref) FROM swing.sim_trade_order WHERE order_purpose = 'MANUAL_BUY'", Integer.class));
        assertEquals(20, qty("NEWCO"));
    }

    // ---------------------------------------------------------------- end of day and live prices

    @Test
    void closingTheDayExpiresWhatWasNotTradedAndSupersededOldSignalsNeverTrade() {
        deposit(100000);
        signal("AAA", "ENTRY", 1, null);
        price("AAA", SIGNAL_DAY, 100);
        engine.closeDay(portfolio, SIGNAL_DAY);
        assertEquals("EXPIRED_UNFILLED", jdbc.queryForObject("SELECT status_reason FROM swing.strategy_signal", String.class));
        engine.closeDay(portfolio, LocalDate.of(2026, 1, 1));                     // no run for that date: nothing happens
    }

    @Test
    void liveBarsComeFromTheQuoteAndThePreviousCloseFromOurOwnAdjustedPrices() {
        price("AAA", SIGNAL_DAY, 100);
        book.set("AAA", 104, List.of(), List.of());
        var bars = engine.liveBars(DAY, book).bars(List.of("AAA", "NOQUOTE"));
        assertEquals(1, bars.size());
        var b = bars.get("AAA");
        assertEquals(104, b.vwap());
        assertEquals(104, b.open(), "the live price is the price we can trade at now");
        assertEquals(100, b.prevClose(), 1e-9);
    }
}
