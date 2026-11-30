package com.trading.scanner.swing.strategy;

import com.fasterxml.jackson.databind.JsonNode;
import com.trading.scanner.swing.SwingDbTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StrategyRunnerDbTest extends SwingDbTestBase {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 27);
    private StrategyFacts facts;
    private StrategyRunner runner;
    private long portfolio, strategyId;

    @BeforeEach
    void setUp() {
        facts = new StrategyFacts(jdbc);
        runner = new StrategyRunner(jdbc, facts, tx, List.of(new TrendMomentumStrategy()));
        strategyId = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config WHERE strategy_code = 'TREND_MOMENTUM'", Long.class);
        portfolio = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date) VALUES (?, 'P', 'PAPER', 100000, '2026-01-01') RETURNING portfolio_id", Long.class, strategyId);
        // one stock that qualifies, one held stock under its 200-day average, gates open
        stock("GOOD", 100, 90, 85, 70, 105, 0.5, 5e7, 110);
        stock("LOSER", 60, 90, 85, 70, 105, 0.1, 5e7, 120);
        long held = secId("LOSER");
        long pos = jdbc.queryForObject("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',10,80,'2026-10-01') RETURNING position_id", Long.class, portfolio, held);
        jdbc.update("INSERT INTO swing.sim_position_event (position_id, event_date, event_type, quantity_change, quantity_after, average_cost_after) VALUES (?,'2026-10-01','BUY',10,10,80)", pos);
        jdbc.update("INSERT INTO swing.daily_market_regime (trade_date, nifty_volatility_20, small_index_value, small_index_sma_50) VALUES (?, 0.14, 110, 100)", DAY);
    }

    private void stock(String symbol, double close, double sma50, double sma100, double sma200, double high252, double mom, double turnover, int rank) {
        price(symbol, DAY, close);
        long id = secId(symbol);
        jdbc.update("INSERT INTO swing.daily_stock_indicators (security_id, trade_date, sma_50, sma_100, sma_200, high_252, momentum_126, avg_turnover_60) VALUES (?,?,?,?,?,?,?,?)", id, DAY, sma50, sma100, sma200, high252, mom, turnover);
        jdbc.update("INSERT INTO swing.monthly_trade_universe (universe_month, security_id, turnover_rank, avg_turnover_6m, is_eligible) VALUES ('2026-11-01', ?, ?, ?, true)", id, rank, turnover);
    }

    @Test
    void aRunRecordsSignalsGatesAndOneSummaryRowForTheDay() {
        var r = runner.run(portfolio, DAY);
        assertEquals("COMPLETED", r.status());
        assertEquals(1, r.entries());
        assertEquals(1, r.exits());
        assertEquals(0, r.partialExits());
        assertTrue(r.purchasesAllowed());
        var run = jdbc.queryForMap("SELECT run_status, signals_summary::text AS summary, gate_snapshot::text AS gates, rules_version, rules_snapshot::text AS rules FROM swing.strategy_run WHERE run_id = ?", r.runId());
        assertEquals("COMPLETED", run.get("run_status"));
        assertTrue(((String) run.get("summary")).contains("GOOD") && ((String) run.get("summary")).contains("LOSER"), (String) run.get("summary"));
        assertTrue(((String) run.get("gates")).contains("\"new_purchases_allowed\": true"), (String) run.get("gates"));
        assertTrue(((String) run.get("rules")).contains("position_fraction"), "the rules used are stored with the run");
        assertEquals("ENTRY", jdbc.queryForObject("SELECT signal_type FROM swing.strategy_signal s JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = 'GOOD'", String.class));
        assertEquals("PLANNED", jdbc.queryForObject("SELECT signal_status FROM swing.strategy_signal s JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = 'LOSER'", String.class));
        assertTrue(jdbc.queryForObject("SELECT stage_state::text FROM swing.sim_position", String.class).contains("highest_close"), "position state is kept");
    }

    @Test
    void aCompletedDayIsNeverRunAgainAndReportsTheSameResult() {
        var first = runner.run(portfolio, DAY);
        var second = runner.run(portfolio, DAY);
        assertEquals(first.runId(), second.runId());
        assertEquals(first.entries(), second.entries());
        assertEquals(first.exits(), second.exits());
        assertEquals(first.purchasesAllowed(), second.purchasesAllowed());
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM swing.strategy_signal", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.strategy_run", Integer.class));
    }

    @Test
    void anInterruptedRunIsWipedAndRunAgainFromScratch() {
        long old = jdbc.queryForObject("INSERT INTO swing.strategy_run (portfolio_id, rules_version, rules_snapshot, business_date, run_status) VALUES (?,1,'{}',?,'RUNNING') RETURNING run_id", Long.class, portfolio, DAY);
        jdbc.update("INSERT INTO swing.strategy_signal (run_id, security_id, signal_type, reason_code, rank_no) VALUES (?,?,'ENTRY','LEFTOVER',1)", old, secId("GOOD"));
        var r = runner.run(portfolio, DAY);
        assertEquals("COMPLETED", r.status());
        assertNotEquals(old, r.runId());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.strategy_signal WHERE reason_code = 'LEFTOVER'", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.strategy_run", Integer.class));
    }

    @Test
    void aFailingStrategyMarksItsRunFailedAndTheNextAttemptStartsClean() {
        var broken = new SwingStrategy() {
            @Override public String key() { return "TREND_MOMENTUM"; }
            @Override public Decision decide(StrategyFacts f, LocalDate d, long p, JsonNode rules) { throw new IllegalStateException("boom"); }
        };
        var failing = new StrategyRunner(jdbc, facts, tx, List.of(broken));
        var r = failing.run(portfolio, DAY);
        assertEquals("FAILED", r.status());
        assertTrue(r.error().contains("boom"));
        assertEquals("FAILED", jdbc.queryForObject("SELECT run_status FROM swing.strategy_run", String.class));
        assertTrue(jdbc.queryForObject("SELECT error_message FROM swing.strategy_run", String.class).contains("boom"));
        assertEquals("COMPLETED", runner.run(portfolio, DAY).status());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.strategy_run", Integer.class));
    }

    @Test
    void aSignalThatCannotBeWrittenRollsBackTheWholeRunAndIsReportedAsFailed() {
        var odd = new SwingStrategy() {
            @Override public String key() { return "TREND_MOMENTUM"; }
            @Override public Decision decide(StrategyFacts f, LocalDate d, long p, JsonNode rules) {
                return new Decision(List.of(new Signal(secId("GOOD"), "ENTRY", "OK", 1, null, 1.0, null), new Signal(-5, "ENTRY", "BAD", 2, null, 1.0, null)), List.of(), Map.of());
            }
        };
        var r = new StrategyRunner(jdbc, facts, tx, List.of(odd)).run(portfolio, DAY);
        assertEquals("FAILED", r.status());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.strategy_signal", Integer.class), "nothing half-written");
    }

    @Test
    void anUnknownStrategyClassFailsTheRunWithAClearMessage() {
        jdbc.update("UPDATE swing.strategy_config SET implementation_key = 'MISSING'");
        var r = runner.run(portfolio, DAY);
        assertEquals("FAILED", r.status());
        assertTrue(r.error().contains("no strategy class with key MISSING"));
    }

    @Test
    void runAllRunsActivePortfoliosOfActiveStrategiesOnly() {
        long paused = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date, portfolio_status) VALUES (?, 'PAUSED', 'PAPER', 1, '2026-01-01', 'PAUSED') RETURNING portfolio_id", Long.class, strategyId);
        var results = runner.runAll(DAY);
        assertEquals(1, results.size());
        assertEquals(portfolio, results.get(0).portfolioId());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.strategy_run WHERE portfolio_id = ?", Integer.class, paused));
        jdbc.update("UPDATE swing.strategy_config SET strategy_status = 'PAUSED'");
        assertTrue(runner.runAll(DAY.plusDays(1)).isEmpty());
    }

    @Test
    void closedGatesAreRecordedAndNoEntryIsSignalled() {
        jdbc.update("UPDATE swing.daily_market_regime SET small_index_value = 90");
        var r = runner.run(portfolio, DAY);
        assertEquals(0, r.entries());
        assertFalse(r.purchasesAllowed());
        assertEquals(1, r.exits(), "the exit still goes out");
        assertTrue(jdbc.queryForObject("SELECT gate_snapshot::text FROM swing.strategy_run", String.class).contains("\"small_index_gate_open\": false"));
    }

    @Test
    void theFactsReadTheUniverseRegimeAndPositions() {
        assertEquals(0.14, facts.regime(DAY).niftyVolatility20(), 1e-9);
        assertNull(facts.regime(DAY.minusDays(3)).niftyVolatility20(), "a day without regime data keeps the gates closed");
        assertEquals(2, facts.universe(DAY, 750).size());
        assertEquals(1, facts.universe(DAY, 115).size(), "only ranks up to the limit");
        assertEquals(1, facts.universe(DAY, 111, 750).size(), "the stock ranked 110 is left out when the universe starts at 111");
        assertEquals(2, facts.universe(DAY, 101, 750).size(), "the real universe: ranks 101 to 750");
        assertEquals(0, facts.universe(DAY, 1, 100).size(), "the 100 most traded stocks are not in it");
        long sec = secId("UPCOMING");
        jdbc.update("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, action_status) VALUES (?,?,'MANUAL','DEMERGER','PENDING'), (?,?,'MANUAL','SPLIT','PENDING'), (?,?,'MANUAL','MERGER','APPLIED')", sec, DAY.plusDays(5), secId("SPLITCO"), DAY.plusDays(5), secId("DONEMERGE"), DAY.plusDays(5));
        jdbc.update("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, action_status) VALUES (?,?,'MANUAL','RIGHTS','PENDING')", secId("LATER"), DAY.plusDays(30));
        assertEquals(java.util.Set.of(sec), facts.securitiesWithActionsComingUp(DAY, 10), "only an unfinished demerger, merger, reduction or rights issue within ten days: not a split, not a finished one, not a far one");
        assertTrue(facts.universe(DAY.plusDays(40), 750).isEmpty(), "no universe month, no stocks");
        var held = facts.positions(portfolio, DAY);
        assertEquals(1, held.size());
        assertEquals(60.0, held.get(0).close(), 1e-9);
        assertEquals(60.0, held.get(0).closeRaw(), 1e-9);
        assertTrue(facts.securitiesUnderReview().isEmpty());
        jdbc.update("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, action_status) VALUES (?, ?, 'MANUAL', 'MERGER', 'NEEDS_REVIEW')", secId("LOSER"), DAY);
        assertEquals(1, facts.securitiesUnderReview().size());
    }

    @Test
    void theJumpGuardLooksAtTheAdjustedCloseOverTheLastSessions() {
        long id = secId("GOOD");
        for (int i = 1; i <= 5; i++) jdbc.update("INSERT INTO swing.daily_stock_prices (security_id, trade_date, open_price, high_price, low_price, close_price, volume) VALUES (?,?,1,1,1,?,1)", id, DAY.minusDays(i), i == 3 ? 40.0 : 100.0);
        assertTrue(facts.hadBigJump(id, DAY, 0.40, 260));
        assertFalse(facts.hadBigJump(id, DAY, 1.60, 260), "the fall of 60% and the rebound of 150% are both under a threshold of 160%");
        assertFalse(facts.hadBigJump(id, DAY, 0.40, 1), "the jump is older than the window");
    }

    @Test
    void partialExitSignalsAreCountedInTheResultAndWhenTheDayIsReadBack() {
        stock("WINNER", 70, 60, 50, 30, 75, 0.2, 5e7, 130);
        long pos = jdbc.queryForObject("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',10,20,'2026-10-01') RETURNING position_id", Long.class, portfolio, secId("WINNER"));
        jdbc.update("INSERT INTO swing.sim_position_event (position_id, event_date, event_type, quantity_change, quantity_after, average_cost_after) VALUES (?,'2026-10-01','BUY',10,10,20)", pos);
        var first = runner.run(portfolio, DAY);
        assertEquals(1, first.partialExits());
        var again = runner.run(portfolio, DAY);
        assertEquals(1, again.partialExits());
        assertEquals(first.exits(), again.exits());
    }
}
