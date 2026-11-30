package com.trading.scanner.swing.ops;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Read-only views for the swing screen (/swing): portfolios with their positions, orders, signals and the workflow of the last days. Only reads, so it never changes anything. */
@Service
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class SwingViewService {

    /** An annualised return of a few days is meaningless (a 1% day becomes thousands of percent a year), so XIRR is shown from this age of the account on. */
    static final int XIRR_MIN_DAYS = 90;

    private final JdbcTemplate jdbc;

    public SwingViewService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static double num(Map<String, Object> row, String key) {
        Object v = row.get(key);
        return v == null ? 0 : ((Number) v).doubleValue();
    }

    /** Every active portfolio: cash, value at the latest prices, and its open positions with profit, the 200-day average (the exit level) and the move of the last 5 trading days. */
    public List<Map<String, Object>> portfolios(LocalDate today) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (var pf : jdbc.queryForList("SELECT portfolio_id, portfolio_name, trading_mode, start_date FROM swing.portfolio WHERE portfolio_status = 'ACTIVE' ORDER BY portfolio_id")) {
            long id = ((Number) pf.get("portfolio_id")).longValue();
            double cash = jdbc.queryForObject("SELECT COALESCE(sum(amount), 0)::float8 FROM swing.sim_cash_ledger WHERE portfolio_id = ?", Double.class, id);
            double usable = jdbc.queryForObject("SELECT (COALESCE(sum(amount), 0) - COALESCE(sum(locked_amount) FILTER (WHERE locked_until > ?), 0))::float8 FROM swing.sim_cash_ledger WHERE portfolio_id = ?", Double.class, Date.valueOf(today), id);
            var rows = jdbc.queryForList("SELECT c.current_symbol symbol, c.security_type type, p.quantity, p.average_cost::float8 average_cost, p.opened_on, p.auto_sell_locked locked, p.strategy_sell_hold_until hold_until, "
                    + "(SELECT x.close_price::float8 FROM swing.daily_stock_prices x WHERE x.security_id = p.security_id ORDER BY x.trade_date DESC LIMIT 1) price, "
                    + "(SELECT x.close_price::float8 FROM swing.daily_stock_prices x WHERE x.security_id = p.security_id ORDER BY x.trade_date DESC OFFSET 5 LIMIT 1) week_ago, "
                    + "(SELECT i.sma_200::float8 FROM swing.daily_stock_indicators i WHERE i.security_id = p.security_id ORDER BY i.trade_date DESC LIMIT 1) sma200 "
                    + "FROM swing.sim_position p JOIN swing.symbol_config c USING (security_id) WHERE p.portfolio_id = ? AND p.position_status = 'OPEN' ORDER BY c.security_type, p.quantity * p.average_cost DESC", id);
            double invested = 0;
            for (var r : rows) invested += num(r, "quantity") * num(r, "price");
            double total = cash + invested, parked = 0;
            for (var r : rows) if ("ETF".equals(r.get("type"))) parked += num(r, "quantity") * num(r, "price");
            var flows = jdbc.queryForList("SELECT entry_date, amount::float8 AS amount FROM swing.sim_cash_ledger WHERE portfolio_id = ? AND entry_type IN ('DEPOSIT', 'WITHDRAWAL') AND entry_date <= ? ORDER BY entry_date, ledger_id", id, Date.valueOf(today));
            double capital = 0;
            List<LocalDate> dates = new ArrayList<>();
            List<Double> cashFlows = new ArrayList<>();
            for (var f : flows) { double a = num(f, "amount"); capital += a; dates.add(((Date) f.get("entry_date")).toLocalDate()); cashFlows.add(-a); }
            dates.add(today); cashFlows.add(total);
            double xirr = dates.size() > 1 && ChronoUnit.DAYS.between(dates.get(0), today) >= XIRR_MIN_DAYS ? SwingReportMailer.xirr(dates, cashFlows) : Double.NaN;
            List<Map<String, Object>> positions = new ArrayList<>();
            for (var r : rows) {
                double qty = num(r, "quantity"), px = num(r, "price"), avg = num(r, "average_cost");
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("symbol", r.get("symbol"));
                p.put("type", r.get("type"));
                p.put("quantity", (long) qty);
                p.put("averageCost", avg);
                p.put("price", px);
                p.put("value", qty * px);
                p.put("percentOfPortfolio", total > 0 ? qty * px / total * 100 : 0);
                p.put("profitPercent", avg > 0 ? (px / avg - 1) * 100 : null);
                p.put("months", Math.round(ChronoUnit.DAYS.between(((Date) r.get("opened_on")).toLocalDate(), today) / 30.44 * 10) / 10.0);
                p.put("sma200", r.get("sma200"));
                p.put("cushionPercent", r.get("sma200") == null || num(r, "sma200") == 0 ? null : (px / num(r, "sma200") - 1) * 100);
                p.put("weekPercent", r.get("week_ago") == null ? null : (px / num(r, "week_ago") - 1) * 100);
                p.put("locked", Boolean.TRUE.equals(r.get("locked")));
                p.put("protectedUntil", r.get("hold_until") != null && ((Date) r.get("hold_until")).toLocalDate().isAfter(today) ? r.get("hold_until").toString() : null);
                positions.add(p);
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", pf.get("portfolio_name"));
            m.put("mode", pf.get("trading_mode"));
            m.put("cash", cash);
            m.put("usableCash", usable);
            m.put("value", total);
            m.put("capital", capital);
            m.put("availableCash", usable + parked);
            m.put("xirrPercent", Double.isNaN(xirr) ? null : xirr * 100);
            m.put("totalReturnPercent", capital > 0 ? (total / capital - 1) * 100 : null);
            m.put("positions", positions);
            out.add(m);
        }
        return out;
    }

    public List<Map<String, Object>> orders(Long portfolioId, int days) {
        return jdbc.queryForList("SELECT o.order_id, o.planned_for_date AS day, c.current_symbol AS symbol, o.side, o.order_purpose AS purpose, o.quantity, o.filled_quantity, o.limit_price::float8 AS limit_price, o.order_status AS status, o.attempts, o.reject_code, o.order_note AS note, "
                + "(SELECT sum(e.gross_value) / NULLIF(sum(e.quantity), 0) FROM swing.sim_trade_execution e WHERE e.order_id = o.order_id)::float8 AS average_price, "
                + "(SELECT sum(e.charges_total)::float8 FROM swing.sim_trade_execution e WHERE e.order_id = o.order_id) AS charges "
                + "FROM swing.sim_trade_order o JOIN swing.symbol_config c USING (security_id) WHERE (?::bigint IS NULL OR o.portfolio_id = ?) AND o.planned_for_date >= current_date - ?::int ORDER BY o.order_id DESC LIMIT 300",
                portfolioId, portfolioId, Math.max(1, Math.min(days, 365)));
    }

    /** The signals of the latest completed evening run of the portfolio, with the data behind them. */
    public List<Map<String, Object>> signals(long portfolioId) {
        return jdbc.queryForList("SELECT r.business_date AS run_date, s.signal_type AS type, s.rank_no AS rank, c.current_symbol AS symbol, s.reason_code AS reason, s.signal_status AS status, s.status_reason, s.signal_close_price::float8 AS close, "
                + "i.sma_50::float8 AS sma50, i.sma_200::float8 AS sma200, i.high_252::float8 AS high252, i.momentum_126::float8 AS momentum "
                + "FROM swing.strategy_signal s JOIN swing.strategy_run r USING (run_id) JOIN swing.symbol_config c USING (security_id) LEFT JOIN swing.daily_stock_indicators i ON i.security_id = s.security_id AND i.trade_date = r.business_date "
                + "WHERE r.portfolio_id = ? AND r.run_status = 'COMPLETED' AND r.business_date = (SELECT max(business_date) FROM swing.strategy_run WHERE portfolio_id = ? AND run_status = 'COMPLETED') ORDER BY (s.signal_type = 'ENTRY'), s.rank_no, c.current_symbol", portfolioId, portfolioId);
    }

    /** The steps of the nightly run and of the trading day for the last days, newest first. */
    public List<Map<String, Object>> workflow(int days) {
        return jdbc.queryForList("SELECT business_date AS day, job_code AS job, step_code AS step, job_status AS status, attempt_no AS attempt, to_char(started_at AT TIME ZONE 'Asia/Kolkata', 'HH24:MI:SS') AS started, to_char(finished_at AT TIME ZONE 'Asia/Kolkata', 'HH24:MI:SS') AS finished, message "
                + "FROM swing.ops_job_run WHERE business_date >= current_date - ?::int AND step_code NOT LIKE 'ALERT%' ORDER BY business_date DESC, job_code, job_run_id", Math.max(1, Math.min(days, 60)));
    }

    /** Corporate actions waiting for a decision. */
    public List<Map<String, Object>> reviews() {
        return jdbc.queryForList("SELECT a.corporate_action_id AS id, c.current_symbol AS symbol, a.action_type AS type, a.ex_date, a.review_reason AS reason, a.held_by_portfolio AS held FROM swing.corporate_actions a JOIN swing.symbol_config c USING (security_id) WHERE a.action_status = 'NEEDS_REVIEW' ORDER BY a.ex_date");
    }

    /**
     * The corporate actions still to come this month (from today to the month end) and, in the last 10 days of the month, the whole of next month, each month as its own list.
     * Price-jump rows (a move the feed never announced) are left out unless a person has to decide on them or a holding is affected.
     */
    public List<Map<String, Object>> corporateActions(LocalDate today) {
        List<Map<String, Object>> months = new ArrayList<>();
        months.add(month(today, today.withDayOfMonth(today.lengthOfMonth())));
        if (today.getDayOfMonth() > today.lengthOfMonth() - 10) {
            LocalDate next = today.plusMonths(1).withDayOfMonth(1);
            months.add(month(next, next.withDayOfMonth(next.lengthOfMonth())));
        }
        return months;
    }

    private Map<String, Object> month(LocalDate from, LocalDate to) {
        var rows = jdbc.queryForList("SELECT a.ex_date, c.current_symbol AS symbol, a.action_type AS type, a.action_status AS status, a.review_reason AS reason, r.subject, "
                + "EXISTS (SELECT 1 FROM swing.sim_position p WHERE p.security_id = a.security_id AND p.position_status = 'OPEN') AS held "
                + "FROM swing.corporate_actions a JOIN swing.symbol_config c USING (security_id) LEFT JOIN swing.raw_nse_corporate_actions r USING (raw_action_id) "
                + "WHERE a.ex_date BETWEEN ? AND ? AND (a.action_type <> 'PRICE_JUMP' OR a.action_status = 'NEEDS_REVIEW' OR EXISTS (SELECT 1 FROM swing.sim_position p WHERE p.security_id = a.security_id AND p.position_status = 'OPEN')) "
                + "ORDER BY a.ex_date, c.current_symbol", Date.valueOf(from), Date.valueOf(to));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("month", from.getMonth().getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH) + " " + from.getYear());
        m.put("from", from.toString());
        m.put("to", to.toString());
        m.put("rows", rows);
        return m;
    }
}
