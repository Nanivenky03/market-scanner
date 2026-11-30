package com.trading.scanner.swing.ops;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.service.runtime.RuntimeAlertService;
import com.trading.scanner.swing.SwingDbTestBase;
import com.trading.scanner.swing.broker.KotakBroker;
import com.trading.scanner.swing.broker.OrderExecutor;
import com.trading.scanner.swing.broker.QuoteSource;
import com.trading.scanner.swing.portfolio.OrderEngine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class SwingExecutionDbTest extends SwingDbTestBase {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 30), SIGNAL_DAY = LocalDate.of(2026, 11, 27);

    private final Map<String, QuoteSource.Quote> quotes = new HashMap<>();
    private final QuoteSource source = new QuoteSource() {
        @Override public Map<String, Quote> quotes(Collection<String> symbols) {
            Map<String, Quote> out = new HashMap<>();
            for (String s : symbols) if (quotes.containsKey(s)) out.put(s, quotes.get(s));
            return out;
        }
    };
    private RuntimeAlertService alerts;
    private TradingCalendar calendar;
    private TimeProvider time;
    private OrderEngine engine;
    private SwingExecution execution;
    private ObjectProvider<KotakBroker.KotakApi> kotak;
    private long strategy;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        quotes.clear();
        alerts = mock(RuntimeAlertService.class);
        calendar = mock(TradingCalendar.class);
        time = mock(TimeProvider.class);
        kotak = mock(ObjectProvider.class);
        when(kotak.getIfAvailable(any(java.util.function.Supplier.class))).thenAnswer(i -> ((java.util.function.Supplier<?>) i.getArgument(0)).get());
        when(calendar.previousTradingDay(DAY)).thenReturn(SIGNAL_DAY);
        engine = new OrderEngine(jdbc);
        execution = new SwingExecution(jdbc, engine, source, kotak, alerts, calendar, time, new OrderExecutor(new OrderExecutor.Policy(0.01, 0.003, 4, 2, 0), ms -> { }));
        strategy = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config WHERE strategy_code = 'TREND_MOMENTUM'", Long.class);
        nightDone(SIGNAL_DAY, 6);                               // the books are up to date unless a test says otherwise
    }

    private static LocalDateTime at(String hhmm) { return LocalDateTime.of(DAY, LocalTime.parse(hhmm)); }

    private Result run(String hhmm) {
        when(time.nowDateTime()).thenReturn(at(hhmm));
        var r = execution.runDue(DAY, at(hhmm));
        return new Result(r.complete(), r.message());
    }

    private record Result(boolean complete, String message) {}

    private String step(String step) {
        return jdbc.queryForList("SELECT job_status FROM swing.ops_job_run WHERE job_code = 'MORNING' AND step_code = ? AND business_date = ?", String.class, step, DAY).stream().findFirst().orElse("NONE");
    }

    private long portfolio(String mode, boolean withRun) {
        secId("LIQUIDBEES");
        long id = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date, parking_security_id) VALUES (?, ?, ?, 100000, '2026-01-01', ?) RETURNING portfolio_id", Long.class, strategy, "P" + System.nanoTime(), mode, secId("LIQUIDBEES"));
        engine.deposit(id, BigDecimal.valueOf(100000), DAY, "t");
        if (withRun) jdbc.update("INSERT INTO swing.strategy_run (portfolio_id, rules_version, rules_snapshot, business_date, run_status) VALUES (?,1,'{}',?,'COMPLETED')", id, SIGNAL_DAY);
        return id;
    }

    /** The nightly steps of a day all done (or not): what the trading day needs before it may trade. */
    private void nightDone(LocalDate day, int steps) {
        String[] all = {"DOWNLOAD", "LOAD", "CORP_ACTIONS", "BUILD", "STRATEGY", "REPORT"};
        for (int i = 0; i < steps; i++) jdbc.update("INSERT INTO swing.ops_job_run (job_code, step_code, business_date, job_status) VALUES ('NIGHTLY', ?, ?, 'SUCCEEDED')", all[i], day);
    }

    private void quote(String symbol, double ltp, long askQty) {
        price(symbol, SIGNAL_DAY, ltp);
        quotes.put(symbol, new QuoteSource.Quote(ltp, ltp, ltp * 1.01, ltp * 0.99, ltp, List.of(new QuoteSource.Level(ltp * 0.999, 100000)), List.of(new QuoteSource.Level(ltp * 1.001, askQty)), null, null));
    }

    private void entrySignal(long portfolio, String symbol) {
        long runId = jdbc.queryForObject("SELECT run_id FROM swing.strategy_run WHERE portfolio_id = ? AND business_date = ?", Long.class, portfolio, SIGNAL_DAY);
        jdbc.update("INSERT INTO swing.strategy_signal (run_id, security_id, signal_type, reason_code, rank_no) VALUES (?,?,'ENTRY','TEST',1)", runId, secId(symbol));
    }

    @Test
    void theStepsAreDueInTheirWindowsAndTheDayRunsInOrderEndToEnd() {
        long pf = portfolio("PAPER", true);
        quote("LIQUIDBEES", 1000, 100000);
        quote("AAA", 100, 100000);
        entrySignal(pf, "AAA");

        var early = run("08:30");
        assertFalse(early.complete());
        assertTrue(early.message().contains("PRE_MARKET is due at 08:45"));
        assertEquals("NONE", step("PRE_MARKET"));

        assertTrue(run("08:50").message().contains("EXITS is due at 09:17"));
        assertEquals("SUCCEEDED", step("PRE_MARKET"));
        assertTrue(jdbc.queryForObject("SELECT message FROM swing.ops_job_run WHERE step_code = 'PRE_MARKET'", String.class).contains("ENTRY 1"));

        assertTrue(run("09:20").message().contains("ENTRIES is due at 10:00"));
        assertEquals("SUCCEEDED", step("EXITS"));
        assertTrue(run("10:05").message().contains("PARKING is due at 11:00"));
        assertEquals("SUCCEEDED", step("ENTRIES"));
        assertTrue(jdbc.queryForObject("SELECT quantity FROM swing.sim_position p JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = 'AAA'", Long.class) > 90);

        assertTrue(run("11:05").message().contains("CLOSE_DAY is due at 12:00"));
        assertEquals("SUCCEEDED", step("PARKING"));
        assertTrue(jdbc.queryForObject("SELECT quantity FROM swing.sim_position p JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = 'LIQUIDBEES'", Long.class) > 50, "the idle cash is parked last");

        var end = run("12:05");
        assertTrue(end.complete(), end.message());
        assertTrue(execution.isDone(DAY));
        assertEquals("SUCCEEDED", step("CLOSE_DAY"));
        verify(alerts).reportScheduledJobResult(eq("swing-morning"), anyBoolean(), argThat((String m) -> m.contains("EXITS:") && m.contains("ENTRIES:") && m.contains("PARKING:")), any());
        assertEquals("EXPIRED_UNFILLED", jdbc.queryForList("SELECT status_reason FROM swing.strategy_signal WHERE status_reason IS NOT NULL", String.class).stream().findFirst().orElse("EXPIRED_UNFILLED"));
        assertTrue(run("12:10").complete(), "a finished day is a no-op");
    }

    @Test
    void whenThePreviousNightIsNotCompleteNothingIsTradedThatWholeDayEvenIfTheNightFinishesLater() {
        long pf = portfolio("PAPER", true);
        quote("LIQUIDBEES", 1000, 100000);
        quote("AAA", 100, 100000);
        entrySignal(pf, "AAA");
        jdbc.update("DELETE FROM swing.ops_job_run WHERE job_code = 'NIGHTLY'");
        nightDone(SIGNAL_DAY, 5);                               // the report step is still missing: the app was off for days
        var pre = run("08:50");
        assertEquals("SUCCEEDED", step("PRE_MARKET"));
        assertTrue(jdbc.queryForObject("SELECT message FROM swing.ops_job_run WHERE step_code = 'PRE_MARKET'", String.class).contains("BLOCKED: the night of 2026-11-27 is not complete (5 of 6"), pre.message());
        run("09:20");
        assertEquals("SKIPPED", step("EXITS"));
        nightDone(SIGNAL_DAY, 0);
        jdbc.update("DELETE FROM swing.ops_job_run WHERE job_code = 'NIGHTLY'");
        nightDone(SIGNAL_DAY, 6);                               // the catch-up finishes at 10:05
        run("10:05");
        assertEquals("SKIPPED", step("ENTRIES"), "the day stays blocked once it was blocked");
        assertTrue(jdbc.queryForObject("SELECT message FROM swing.ops_job_run WHERE step_code = 'ENTRIES'", String.class).startsWith("BLOCKED:"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.sim_trade_order", Integer.class), "nothing was traded");
        verify(alerts, times(1)).reportScheduledJobResult(eq("swing-trading-blocked"), eq(false), argThat((String m) -> m.contains("No trading on 2026-11-30")), any());
        run("12:05");
        assertEquals("SUCCEEDED", step("CLOSE_DAY"));
    }

    @Test
    void aCompleteNightLetsTheDayTradeAndTheNextDayIsNotBlockedByYesterdaysBlock() {
        long pf = portfolio("PAPER", true);
        quote("LIQUIDBEES", 1000, 100000);
        quote("AAA", 100, 100000);
        entrySignal(pf, "AAA");
        assertNull(execution.tradingBlocked(DAY));
        run("10:05");
        assertEquals("SUCCEEDED", step("ENTRIES"));
        assertTrue(jdbc.queryForObject("SELECT count(*) FROM swing.sim_trade_order WHERE order_purpose = 'ENTRY'", Integer.class) > 0);
        jdbc.update("INSERT INTO swing.ops_job_run (job_code, step_code, business_date, job_status, message) VALUES ('MORNING', 'EXITS', ?, 'SKIPPED', 'BLOCKED: yesterday')", DAY.minusDays(3));
        assertNull(execution.tradingBlocked(DAY), "a block of another day does not carry over");
    }

    @Test
    void anOrderFromTheScreenIsExecutedAtOnceInMarketHoursThroughThePaperBroker() {
        long pf = portfolio("PAPER", true);
        quote("AAA", 100, 100000);
        when(calendar.isTradingDay(DAY)).thenReturn(true);
        when(time.nowDateTime()).thenReturn(at("11:30"));
        var r = execution.manualOrder(pf, " aaa ", "buy", 20, null);
        assertEquals("FILLED", r.status());
        assertEquals(20, r.filled());
        assertEquals(20, jdbc.queryForObject("SELECT quantity FROM swing.sim_position p JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = 'AAA'", Long.class));
        assertEquals("MANUAL_BUY", jdbc.queryForObject("SELECT order_purpose FROM swing.sim_trade_order", String.class));
    }

    @Test
    void anOrderFromTheScreenIsRefusedWhenTheMarketIsClosedOrThePortfolioUnknown() {
        long pf = portfolio("PAPER", true);
        quote("AAA", 100, 100000);
        when(calendar.isTradingDay(DAY)).thenReturn(true);
        when(time.nowDateTime()).thenReturn(at("09:00"));
        assertThrows(IllegalArgumentException.class, () -> execution.manualOrder(pf, "AAA", "BUY", 1, null));
        when(time.nowDateTime()).thenReturn(at("15:30"));
        assertThrows(IllegalArgumentException.class, () -> execution.manualOrder(pf, "AAA", "BUY", 1, null));
        when(time.nowDateTime()).thenReturn(at("12:00"));
        assertThrows(IllegalArgumentException.class, () -> execution.manualOrder(999, "AAA", "BUY", 1, null));
        when(calendar.isTradingDay(DAY)).thenReturn(false);
        assertThrows(IllegalArgumentException.class, () -> execution.manualOrder(pf, "AAA", "BUY", 1, null));
    }

    @Test
    void aStepWhoseWindowPassedBeforeItCouldStartIsSkippedWithAnAlertAndNothingIsTradedLate() {
        long pf = portfolio("PAPER", true);
        quote("LIQUIDBEES", 1000, 100000);
        quote("AAA", 100, 100000);
        entrySignal(pf, "AAA");
        run("10:30");                                           // the app came up at 10:30
        assertEquals("SKIPPED", step("PRE_MARKET"));
        assertEquals("SKIPPED", step("EXITS"));
        assertEquals("SUCCEEDED", step("ENTRIES"), "its window (10:00-11:00) is still open");
        verify(alerts, times(1)).reportScheduledJobResult(eq("swing-step-missed"), eq(false), argThat((String m) -> m.contains("EXITS")), any());
        run("12:30");
        assertEquals("SKIPPED", step("PARKING"));
        assertEquals("SUCCEEDED", step("CLOSE_DAY"), "the end of the day always runs");
        assertTrue(execution.isDone(DAY));
    }

    @Test
    void aStepAnotherInstanceIsRunningIsLeftAlone() {
        portfolio("PAPER", true);
        jdbc.update("INSERT INTO swing.ops_job_run (job_code, step_code, business_date, job_status) VALUES ('MORNING', 'PRE_MARKET', ?, 'RUNNING')", DAY);
        var r = run("08:50");
        assertFalse(r.complete());
        assertTrue(r.message().contains("another instance"));
    }

    @Test
    void aFailedStepAlertsOnceAndIsRetriedOnTheNextPass() {
        portfolio("PAPER", true);
        quote("LIQUIDBEES", 1000, 100000);
        OrderEngine broken = mock(OrderEngine.class);
        when(broken.exitStage(anyLong(), any(), any(), any())).thenThrow(new IllegalStateException("db down")).thenReturn(new OrderEngine.DayResult(0, 0, 0, List.of()));
        var failing = new SwingExecution(jdbc, broken, source, kotak, alerts, calendar, time, new OrderExecutor(OrderExecutor.Policy.historical(), ms -> { }));
        when(time.nowDateTime()).thenReturn(at("09:20"));
        var first = failing.runDue(DAY, at("09:20"));
        assertFalse(first.complete());
        assertEquals("FAILED", step("EXITS"));
        verify(alerts, times(1)).reportScheduledJobResult(eq("swing-morning-exits"), eq(false), argThat((String m) -> m.contains("db down")), any());
        failing.runDue(DAY, at("09:21"));
        assertEquals("SUCCEEDED", step("EXITS"));
        assertEquals(2, jdbc.queryForObject("SELECT attempt_no FROM swing.ops_job_run WHERE step_code = 'EXITS'", Integer.class));
        verify(alerts, times(1)).reportScheduledJobResult(eq("swing-morning-exits"), eq(false), anyString(), any());
    }

    private static long anyLong() { return org.mockito.ArgumentMatchers.anyLong(); }

    @Test
    void beforeTheMarketAMissingPlanAndMissingQuotesAreAlertedButNothingStops() {
        long old = portfolio("PAPER", false);
        run("08:50");
        verify(alerts).reportScheduledJobResult(eq("swing-no-signals"), eq(false), argThat((String m) -> m.contains("Portfolio " + old)), any());
        verify(alerts).reportScheduledJobResult(eq("swing-quotes"), eq(false), anyString(), any());
        assertEquals("SUCCEEDED", step("PRE_MARKET"));
    }

    @Test
    void aPlannedOrHeldStockTheFeedCannotQuoteIsFoundBeforeTheMarketOpens() {
        long pf = portfolio("PAPER", true);
        quote("LIQUIDBEES", 1000, 100000);
        quote("QUOTED", 100, 100000);
        secId("NOQUOTE");
        entrySignal(pf, "NOQUOTE");
        jdbc.update("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',5,100,'2026-10-01')", pf, secId("QUOTED"));
        run("08:50");
        verify(alerts).reportScheduledJobResult(eq("swing-quotes"), eq(false), argThat((String m) -> m.contains("NOQUOTE") && !m.contains("QUOTED, ")), any());
        assertTrue(jdbc.queryForObject("SELECT message FROM swing.ops_job_run WHERE step_code = 'PRE_MARKET'", String.class).contains("no live quote for [NOQUOTE]"));
    }

    @Test
    void aPortfolioOnItsFirstDayWithoutAPlanIsNotAlerted() {
        long first = portfolio("PAPER", false);
        jdbc.update("UPDATE swing.portfolio SET start_date = ? WHERE portfolio_id = ?", DAY, first);
        quote("LIQUIDBEES", 1000, 100000);
        run("08:50");
        verify(alerts, never()).reportScheduledJobResult(eq("swing-no-signals"), anyBoolean(), anyString(), any());
    }

    @Test
    void aLivePortfolioGoesThroughKotakAndWhileItIsNotConnectedNothingIsSentOnAGuess() {
        long pf = portfolio("LIVE", true);
        quote("LIQUIDBEES", 1000, 100000);
        quote("AAA", 100, 100000);
        entrySignal(pf, "AAA");
        run("10:05");
        assertEquals("SUCCEEDED", step("ENTRIES"), "the stage finishes; the reason is in its message");
        assertTrue(jdbc.queryForObject("SELECT message FROM swing.ops_job_run WHERE step_code = 'ENTRIES'", String.class).contains("funds could not be read"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.sim_trade_order WHERE order_purpose = 'ENTRY'", Integer.class), "real money does not send an order without knowing the broker's funds");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.sim_position WHERE position_status = 'OPEN'", Integer.class));
    }

    @Test
    void theSignalDateIsTheLastCompletedRunBeforeTheDayOtherwiseThePreviousTradingDay() {
        assertEquals(SIGNAL_DAY, execution.signalDate(DAY));
        long pf = portfolio("PAPER", true);
        jdbc.update("INSERT INTO swing.strategy_run (portfolio_id, rules_version, rules_snapshot, business_date, run_status) VALUES (?,1,'{}',?,'COMPLETED')", pf, LocalDate.of(2026, 11, 29));
        assertEquals(LocalDate.of(2026, 11, 29), execution.signalDate(DAY));
    }
}
