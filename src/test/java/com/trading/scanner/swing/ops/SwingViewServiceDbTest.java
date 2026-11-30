package com.trading.scanner.swing.ops;

import com.trading.scanner.swing.SwingDbTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class SwingViewServiceDbTest extends SwingDbTestBase {

    private static final LocalDate DAY = LocalDate.now();
    private SwingViewService view;
    private long portfolio;

    @BeforeEach
    void setUp() {
        view = new SwingViewService(jdbc);
        long strategy = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config LIMIT 1", Long.class);
        secId("LIQUIDBEES");
        portfolio = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date, parking_security_id) VALUES (?, 'Paper-1', 'PAPER', 100000, '2026-01-01', ?) RETURNING portfolio_id", Long.class, strategy, secId("LIQUIDBEES"));
        jdbc.update("INSERT INTO swing.sim_cash_ledger (portfolio_id, entry_date, entry_type, amount, locked_amount, locked_until) VALUES (?,'2026-01-05','DEPOSIT',100000,0,NULL), (?,?,'SELL',0,5000,?)", portfolio, portfolio, DAY, DAY.plusDays(1));
    }

    @Test
    void thePortfolioShowsValueCashAndPositionsWithTheExitLevelAndTheWeeksMove() {
        for (int i = 0; i < 8; i++) price("HELDCO", DAY.minusDays(i), 120 - i);
        jdbc.update("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',100,100,?)", portfolio, secId("HELDCO"), DAY.minusDays(100));
        jdbc.update("INSERT INTO swing.daily_stock_indicators (security_id, trade_date, sma_200) VALUES (?,?,115)", secId("HELDCO"), DAY);
        var list = view.portfolios(DAY);
        assertEquals(1, list.size());
        var p = list.get(0);
        assertEquals("Paper-1", p.get("name"));
        assertEquals(100000.0 + 100 * 120, (Double) p.get("value"), 1e-6);
        assertEquals(100000.0, (Double) p.get("cash"), 1e-6);
        assertEquals(95000.0, (Double) p.get("usableCash"), 1e-6, "the locked part of a sale is not usable today");
        @SuppressWarnings("unchecked") var positions = (java.util.List<java.util.Map<String, Object>>) p.get("positions");
        var h = positions.get(0);
        assertEquals("HELDCO", h.get("symbol"));
        assertEquals(20.0, (Double) h.get("profitPercent"), 1e-6);
        assertEquals((120.0 / 115 - 1) * 100, (Double) h.get("cushionPercent"), 1e-6);
        assertEquals((120.0 / 115 - 1) * 100, (Double) h.get("cushionPercent"), 1e-6);
        assertEquals((120.0 / 115 - 1) * 100 > 0, true);
        assertEquals((120.0 / (120 - 5) - 1) * 100, (Double) h.get("weekPercent"), 1e-6);
        assertEquals(3.3, (Double) h.get("months"), 0.05);
    }

    @Test
    void theOverviewGivesCapitalAvailableCashTheReturnsAndTheLock() {
        for (int i = 0; i < 8; i++) { price("HELDCO", DAY.minusDays(i), 120 - i); price("LIQUIDBEES", DAY.minusDays(i), 1000); }
        jdbc.update("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on, auto_sell_locked) VALUES (?,?,'OPEN',100,100,?,TRUE)", portfolio, secId("HELDCO"), DAY.minusDays(100));
        jdbc.update("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',20,1000,?)", portfolio, secId("LIQUIDBEES"), DAY.minusDays(100));
        var p = view.portfolios(DAY).get(0);
        double total = 100000 + 100 * 120 + 20 * 1000;
        assertEquals(100000.0, (Double) p.get("capital"), 1e-6);
        assertEquals(95000.0 + 20 * 1000, (Double) p.get("availableCash"), 1e-6, "usable cash plus the liquid fund");
        assertEquals((total / 100000 - 1) * 100, (Double) p.get("totalReturnPercent"), 1e-6);
        assertNotNull(p.get("xirrPercent"), "the account is older than 3 months");
        @SuppressWarnings("unchecked") var positions = (java.util.List<java.util.Map<String, Object>>) p.get("positions");
        assertEquals(Boolean.TRUE, positions.stream().filter(x -> "HELDCO".equals(x.get("symbol"))).findFirst().get().get("locked"));
        assertEquals(Boolean.FALSE, positions.stream().filter(x -> "LIQUIDBEES".equals(x.get("symbol"))).findFirst().get().get("locked"));
        jdbc.update("UPDATE swing.sim_cash_ledger SET entry_date = ? WHERE entry_type = 'DEPOSIT'", DAY.minusDays(10));
        assertNull(view.portfolios(DAY).get(0).get("xirrPercent"), "an annualised return of ten days is not shown");
    }

    @Test
    void theCorporateActionsOfTheMonthAndInTheLastTenDaysOfNextMonthToo() {
        long held = secId("HELDCO"), other = secId("OTHERCO");
        jdbc.update("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',100,100,'2026-10-01')", portfolio, held);
        for (Object[] a : new Object[][]{{held, "2026-11-10", "SPLIT", "PENDING"}, {other, "2026-11-20", "DEMERGER", "PENDING"}, {other, "2026-11-22", "PRICE_JUMP", "IGNORED"}, {held, "2026-12-08", "RIGHTS", "PENDING"}, {other, "2026-10-30", "SPLIT", "APPLIED"}})
            jdbc.update("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, action_status) VALUES (?,?::date,'MANUAL',?,?)", a[0], a[1], a[2], a[3]);
        var mid = view.corporateActions(LocalDate.of(2026, 11, 12));
        assertEquals(1, mid.size(), "before the last 10 days only this month");
        @SuppressWarnings("unchecked") var rows = (java.util.List<java.util.Map<String, Object>>) mid.get(0).get("rows");
        assertEquals(1, rows.size(), "from today on: the split of the 10th is past, the price jump of a stock not held is left out");
        assertEquals("DEMERGER", rows.get(0).get("type"));
        assertEquals("November 2026", mid.get(0).get("month"));
        var late = view.corporateActions(LocalDate.of(2026, 11, 25));
        assertEquals(2, late.size(), "the last 10 days of the month show next month as well");
        assertEquals("December 2026", late.get(1).get("month"));
        @SuppressWarnings("unchecked") var next = (java.util.List<java.util.Map<String, Object>>) late.get(1).get("rows");
        assertEquals(Boolean.TRUE, next.get(0).get("held"));
        assertEquals(1, view.corporateActions(LocalDate.of(2026, 11, 20)).size(), "ten days to go is not yet the last ten");
    }

    @Test
    void ordersSignalsWorkflowAndReviewsAreListed() {
        long sec = secId("AAA");
        long run = jdbc.queryForObject("INSERT INTO swing.strategy_run (portfolio_id, rules_version, rules_snapshot, business_date, run_status) VALUES (?,1,'{}',?,'COMPLETED') RETURNING run_id", Long.class, portfolio, DAY);
        jdbc.update("INSERT INTO swing.strategy_signal (run_id, security_id, signal_type, reason_code, rank_no) VALUES (?,?,'ENTRY','TREND_UP_RANKED_BY_MOMENTUM',1)", run, sec);
        long order = jdbc.queryForObject("INSERT INTO swing.sim_trade_order (portfolio_id, security_id, side, order_purpose, planned_for_date, quantity, client_ref, order_status, filled_quantity) VALUES (?,?,'BUY','MANUAL_BUY',?,10,'R1','FILLED',10) RETURNING order_id", Long.class, portfolio, sec, DAY);
        jdbc.update("INSERT INTO swing.sim_trade_execution (order_id, execution_date, quantity, reference_price, slippage_pct, fill_price, gross_value, charges_total) VALUES (?,?,10,100,0,100,1000,5)", order, DAY);
        jdbc.update("INSERT INTO swing.ops_job_run (job_code, step_code, business_date, job_status, message) VALUES ('MORNING', 'EXITS', ?, 'SUCCEEDED', 'ok'), ('MORNING', 'ALERT_BLOCKED', ?, 'SUCCEEDED', 'hidden')", DAY, DAY);
        jdbc.update("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, action_status, review_reason) VALUES (?,?,'MANUAL','DEMERGER','NEEDS_REVIEW','MISMATCH')", sec, DAY);

        var orders = view.orders(portfolio, 14);
        assertEquals(1, orders.size());
        assertEquals(100.0, (Double) orders.get(0).get("average_price"), 1e-9);
        assertEquals(5.0, (Double) orders.get(0).get("charges"), 1e-9);
        assertEquals(1, view.orders(null, 14).size(), "no portfolio given: all of them");
        assertEquals(0, view.orders(portfolio + 99, 14).size());
        var signals = view.signals(portfolio);
        assertEquals("AAA", signals.get(0).get("symbol"));
        var steps = view.workflow(7);
        assertEquals(1, steps.size(), "alert markers are not workflow steps");
        assertEquals("EXITS", steps.get(0).get("step"));
        assertEquals("DEMERGER", view.reviews().get(0).get("type"));
        assertEquals(0, view.signals(portfolio + 99).size());
        assertEquals(1, view.orders(portfolio, 100000).size(), "the number of days is capped, not refused");
    }
}
