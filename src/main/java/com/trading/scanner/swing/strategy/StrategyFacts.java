package com.trading.scanner.swing.strategy;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Date;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** The canonical facts a strategy may read, one query each (shared facts are calculated once by the builder, never by a strategy). */
@Component
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class StrategyFacts {

    /** Market-wide gate inputs of a day. Any value can be missing, which keeps a gate closed. */
    public record Regime(Double niftyVolatility20, Double smallIndex, Double smallIndexSma50) {}

    /** A stock of the day's universe with its adjusted close and indicators. */
    public record Stock(long securityId, String symbol, double close, Double sma50, Double sma100, Double sma200, Double high252, Double momentum126, Double avgTurnover60, int rank) {}

    /** An open position with the prices and averages needed to judge it. closeRaw is in the position's own share basis, close is adjusted. */
    public record Held(long positionId, long securityId, String symbol, long quantity, double averageCost, String stageState, double close, double closeRaw, Double sma50, Double sma100, Double sma200) {}

    private final JdbcTemplate jdbc;

    public StrategyFacts(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Regime regime(LocalDate date) {
        var r = jdbc.query("SELECT nifty_volatility_20, small_index_value, small_index_sma_50 FROM swing.daily_market_regime WHERE trade_date = ?",
                (rs, i) -> new Regime((Double) rs.getObject(1), (Double) rs.getObject(2), (Double) rs.getObject(3)), Date.valueOf(date));
        return r.isEmpty() ? new Regime(null, null, null) : r.get(0);
    }

    /** Eligible stocks of the date's universe month ranked within maxRank, that traded in series EQ on the date and have indicators. */
    public List<Stock> universe(LocalDate date, int maxRank) {
        return universe(date, 1, maxRank);
    }

    /** The same, for the ranks minRank..maxRank (the swing universe is ranks 101 to 750: the 100 most traded stocks are left out). */
    public List<Stock> universe(LocalDate date, int minRank, int maxRank) {
        return jdbc.query("SELECT c.security_id, c.current_symbol, p.close_price::float8, i.sma_50::float8, i.sma_100::float8, i.sma_200::float8, i.high_252::float8, i.momentum_126::float8, i.avg_turnover_60::float8, u.turnover_rank "
                + "FROM swing.monthly_trade_universe u JOIN swing.symbol_config c ON c.security_id = u.security_id AND c.security_type = 'EQUITY' "
                + "JOIN swing.daily_stock_prices p ON p.security_id = u.security_id AND p.trade_date = ? JOIN swing.daily_stock_indicators i ON i.security_id = u.security_id AND i.trade_date = ? "
                + "WHERE u.universe_month = date_trunc('month', ?::date)::date AND u.is_eligible AND u.turnover_rank >= ? AND u.turnover_rank <= ? "
                + "AND EXISTS (SELECT 1 FROM swing.v_security_raw_price r WHERE r.security_id = u.security_id AND r.trade_date = ? AND r.series = 'EQ')",
                (rs, n) -> new Stock(rs.getLong(1), rs.getString(2), rs.getDouble(3), (Double) rs.getObject(4), (Double) rs.getObject(5), (Double) rs.getObject(6), (Double) rs.getObject(7), (Double) rs.getObject(8), (Double) rs.getObject(9), rs.getInt(10)),
                Date.valueOf(date), Date.valueOf(date), Date.valueOf(date), minRank, maxRank, Date.valueOf(date));
    }

    /** True if the adjusted close moved by more than threshold (0.40 = 40%) in a day within the last tradingDays sessions: a corporate-action guard. */
    public boolean hadBigJump(long securityId, LocalDate date, double threshold, int tradingDays) {
        return jdbc.queryForObject("SELECT count(*) FROM (SELECT close_price / lag(close_price) OVER (ORDER BY trade_date) AS r FROM "
                + "(SELECT trade_date, close_price FROM swing.daily_stock_prices WHERE security_id = ? AND trade_date <= ? ORDER BY trade_date DESC LIMIT ?) x) y WHERE abs(r - 1) > ?",
                Integer.class, securityId, Date.valueOf(date), tradingDays + 1, threshold) > 0;
    }

    /** Open stock positions (not the parking ETF) with their latest prices at or before the date. */
    public List<Held> positions(long portfolioId, LocalDate date) {
        return jdbc.query("SELECT p.position_id, p.security_id, c.current_symbol, p.quantity, p.average_cost::float8, p.stage_state::text, "
                + "(SELECT x.close_price::float8 FROM swing.daily_stock_prices x WHERE x.security_id = p.security_id AND x.trade_date <= ? ORDER BY x.trade_date DESC LIMIT 1), "
                // the raw close of that same latest day (an exact-date read: the view cannot use a descending limit and would rebuild every raw row of the security)
                + "(SELECT x.close_price::float8 FROM swing.v_security_raw_price x WHERE x.security_id = p.security_id AND x.trade_date = (SELECT max(y.trade_date) FROM swing.daily_stock_prices y WHERE y.security_id = p.security_id AND y.trade_date <= ?)), "
                + "i.sma_50::float8, i.sma_100::float8, i.sma_200::float8 "
                + "FROM swing.sim_position p JOIN swing.symbol_config c USING (security_id) LEFT JOIN swing.daily_stock_indicators i ON i.security_id = p.security_id AND i.trade_date = ? "
                + "WHERE p.portfolio_id = ? AND p.position_status = 'OPEN' AND c.security_type = 'EQUITY'",
                (rs, n) -> new Held(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getLong(4), rs.getDouble(5), rs.getString(6), rs.getDouble(7), rs.getDouble(8), (Double) rs.getObject(9), (Double) rs.getObject(10), (Double) rs.getObject(11)),
                Date.valueOf(date), Date.valueOf(date), Date.valueOf(date), portfolioId);
    }

    /**
     * Securities whose demerger, merger, capital reduction or rights issue goes ex within the next days: a new purchase just before such an event buys into a price break
     * that has to be handled by hand, so the strategy does not open a position in them (it still exits one it holds).
     */
    public Set<Long> securitiesWithActionsComingUp(LocalDate date, int days) {
        return new HashSet<>(jdbc.queryForList("SELECT DISTINCT security_id FROM swing.corporate_actions WHERE action_type IN ('DEMERGER', 'MERGER', 'CAPITAL_REDUCTION', 'RIGHTS') "
                + "AND action_status IN ('PENDING', 'NEEDS_REVIEW') AND ex_date BETWEEN ? AND ?::date + ?", Long.class, Date.valueOf(date), Date.valueOf(date), days));
    }

    /** Securities with a corporate action waiting for a person: a strategy must not trade them. */
    public Set<Long> securitiesUnderReview() {
        return new HashSet<>(jdbc.queryForList("SELECT DISTINCT security_id FROM swing.corporate_actions WHERE action_status = 'NEEDS_REVIEW'", Long.class));
    }
}
