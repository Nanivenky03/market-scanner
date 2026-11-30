package com.trading.scanner.swing.data;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds everything derived from the raw prices: adjusted prices, the monthly universe, indicators and market regime.
 * The formulas are those of the research engine (ArchData, Features, ExpBuildV2Test, ExpTop1000Test.buildIndices), so the
 * production numbers can be compared with the back-test. Every step is an upsert and can be repeated safely.
 */
@Component
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class MarketDataBuilder {

    /** Trading days of price history loaded before the first day to compute: more than the longest indicator (252 + 21 days). */
    static final int WARM_UP_DAYS = 330;

    private final JdbcTemplate jdbc;

    public MarketDataBuilder(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ adjusted prices

    private static final String ADJUSTED = "SELECT r.security_id, r.trade_date, r.open_price * f.cum, r.high_price * f.cum, r.low_price * f.cum, r.close_price * f.cum, round(r.volume / f.cum)::bigint, r.traded_value, f.cum "
            + "FROM swing.v_security_raw_price r CROSS JOIN LATERAL (SELECT COALESCE(exp(sum(ln(c.adjustment_factor))), 1) AS cum FROM swing.price_adjustment_config c "
            + "WHERE c.security_id = r.security_id AND c.is_active AND c.ex_date > r.trade_date) f WHERE %s";
    private static final String UPSERT_PRICES = "INSERT INTO swing.daily_stock_prices (security_id, trade_date, open_price, high_price, low_price, close_price, volume, traded_value, cumulative_factor) %s "
            + "ON CONFLICT (security_id, trade_date) DO UPDATE SET open_price = excluded.open_price, high_price = excluded.high_price, low_price = excluded.low_price, close_price = excluded.close_price, "
            + "volume = excluded.volume, traded_value = excluded.traded_value, cumulative_factor = excluded.cumulative_factor "
            + "WHERE (daily_stock_prices.close_price, daily_stock_prices.cumulative_factor, daily_stock_prices.volume) IS DISTINCT FROM (excluded.close_price, excluded.cumulative_factor, excluded.volume)";

    /** Adjusted prices of every security for the dates in [from, to]. Returns the rows written. */
    @Transactional
    public int buildPrices(LocalDate from, LocalDate to) {
        return jdbc.update(String.format(UPSERT_PRICES, String.format(ADJUSTED, "r.trade_date BETWEEN ? AND ?")), Date.valueOf(from), Date.valueOf(to));
    }

    /** Recalculates the whole price history of one security (after a factor started or stopped being used). Returns the dates that changed. */
    @Transactional
    public List<LocalDate> rebuildSecurityPrices(long securityId) {
        return jdbc.queryForList(String.format(UPSERT_PRICES, String.format(ADJUSTED, "r.security_id = ?")) + " RETURNING trade_date", LocalDate.class, securityId);
    }

    /** Rebuilds prices and indicators of a security for a newly applied factor and writes the diary row (before and after close, dates changed). */
    @Transactional
    public void recordAdjustment(CorporateActionService.Applied a, String by) {
        Double before = closeBefore(a);
        List<LocalDate> changed = rebuildSecurityPrices(a.securityId());
        Double after = closeBefore(a);
        if (!changed.isEmpty()) buildIndicators(a.securityId(), changed.stream().min(LocalDate::compareTo).get(), LocalDate.of(9999, 12, 31));
        jdbc.update("INSERT INTO swing.price_adjustment_history (security_id, ex_date, corporate_action_id, change_type, adjustment_factor, rows_changed, first_date_changed, last_date_changed, close_before, close_after, performed_by) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                a.securityId(), Date.valueOf(a.exDate()), a.actionId(), "APPLIED", a.factor(), changed.size(),
                changed.isEmpty() ? null : Date.valueOf(changed.stream().min(LocalDate::compareTo).get()), changed.isEmpty() ? null : Date.valueOf(changed.stream().max(LocalDate::compareTo).get()), before, after, by);
    }

    private Double closeBefore(CorporateActionService.Applied a) {
        var r = jdbc.queryForList("SELECT close_price FROM swing.daily_stock_prices WHERE security_id = ? AND trade_date < ? ORDER BY trade_date DESC LIMIT 1", Double.class, a.securityId(), Date.valueOf(a.exDate()));
        return r.isEmpty() ? null : r.get(0);
    }

    // ------------------------------------------------------------------ universe

    /** A stock needs this many trading days in the 6-month window, and this many days of price history before the month, to be ranked at all (a younger stock cannot be bought and must not take a place). */
    static final int MIN_WINDOW_DAYS = 100, MIN_HISTORY_DAYS = 253;

    /**
     * Monthly point-in-time universe: stocks (not ETFs) ranked by average daily traded value over the 6 complete calendar months before the
     * month (the month itself is never used). Only a stock that CAN be traded is ranked: at least 100 trading days in that window and at least 253 trading
     * days of history before the month (the strategy needs a 200-day average and a 252-day high), so a new listing takes no place until it is old enough and the
     * next stock moves up. Only the ranked top 1000 are stored, all of them eligible. Because only complete earlier months count, the ranking of a month can be built at any time after the previous
     * month ends (the nightly run builds it on the last trading day of the month before) and always gives the same answer. A stock that
     * has not traded in the last 10 trading days before the month (delisted, suspended) is not ranked.
     * Builds every month from fromMonth to the month of the newest price.
     */
    @Transactional
    public int buildUniverse(LocalDate fromMonth) {
        LocalDate last = jdbc.queryForObject("SELECT max(trade_date) FROM swing.daily_stock_prices", Date.class).toLocalDate();
        return buildUniverse(fromMonth, last);
    }

    /** Builds the universe of every month from the month of fromMonth to the month of toMonth (both rounded to the month start); those months are rebuilt. */
    @Transactional
    public int buildUniverse(LocalDate fromMonth, LocalDate toMonth) {
        LocalDate first = fromMonth.withDayOfMonth(1), to = toMonth.withDayOfMonth(1);
        jdbc.update("DELETE FROM swing.monthly_trade_universe WHERE universe_month BETWEEN ? AND ?", Date.valueOf(first), Date.valueOf(to));
        return jdbc.update("INSERT INTO swing.monthly_trade_universe (universe_month, security_id, turnover_rank, avg_turnover_6m, is_eligible, exclusion_reason) "
                + "WITH m AS (SELECT p.security_id, date_trunc('month', p.trade_date)::date mth, sum(p.traded_value) tv, count(*) n FROM swing.daily_stock_prices p JOIN swing.symbol_config c USING (security_id) "
                + "WHERE p.traded_value IS NOT NULL AND c.security_type = 'EQUITY' AND p.trade_date >= ?::date - interval '7 months' AND p.trade_date < ?::date GROUP BY 1, 2), "
                + "t AS (SELECT g::date mth FROM generate_series(?::date, ?::date, interval '1 month') g), "
                + "cal AS (SELECT d, row_number() OVER (ORDER BY d) rn FROM (SELECT DISTINCT trade_date d FROM swing.daily_stock_prices) x), "
                + "fd AS (SELECT f.security_id, c.rn frn FROM (SELECT security_id, min(trade_date) fdate FROM swing.daily_stock_prices GROUP BY 1) f JOIN cal c ON c.d = f.fdate), "
                + "w AS MATERIALIZED (SELECT t.mth, (SELECT max(rn) FROM cal WHERE d < t.mth) lrn, (SELECT min(d) FROM (SELECT DISTINCT trade_date d FROM swing.daily_stock_prices WHERE trade_date < t.mth AND trade_date >= t.mth - 45 ORDER BY d DESC LIMIT 10) x) since FROM t), "
                + "s AS (SELECT w.mth, m.security_id, sum(m.tv) / sum(m.n) avg_tv, sum(m.n) n6, max(w.lrn) - max(fd.frn) + 1 hist FROM w JOIN m ON m.mth >= w.mth - interval '6 months' AND m.mth < w.mth JOIN fd ON fd.security_id = m.security_id GROUP BY w.mth, w.since, m.security_id "
                + "HAVING EXISTS (SELECT 1 FROM swing.daily_stock_prices q WHERE q.security_id = m.security_id AND q.trade_date >= w.since AND q.trade_date < w.mth)), "
                // only a stock that can be traded takes a place in the ranking: 100 trading days in the window and the 253 days of history the strategy's averages and 52-week high need
                + "r AS (SELECT s.*, rank() OVER (PARTITION BY mth ORDER BY avg_tv DESC) rk FROM s WHERE n6 >= " + MIN_WINDOW_DAYS + " AND hist >= " + MIN_HISTORY_DAYS + ") "
                + "SELECT mth, security_id, rk::int, avg_tv, TRUE, NULL FROM r WHERE rk <= 1000",
                Date.valueOf(first), Date.valueOf(to), Date.valueOf(first), Date.valueOf(to));
    }

    // ------------------------------------------------------------------ indicators

    /** The indicators of one security on dense daily arrays (same arithmetic as the research Features class). NaN means not enough history yet. */
    static final class Indicators {
        final float[] sma20, sma50, sma100, sma200, high55, high252, atr14, avgVol20, avgTv60, mom126, mom252, vol60;

        /** c,h,lo are adjusted prices, v and t volume and traded value, all indexed by calendar day; first and last are the first and last traded day. */
        Indicators(double[] c, double[] h, double[] lo, float[] v, float[] t, int first, int last) {
            int n = c.length;
            sma20 = nan(n); sma50 = nan(n); sma100 = nan(n); sma200 = nan(n); high55 = nan(n); high252 = nan(n); atr14 = nan(n);
            avgVol20 = nan(n); avgTv60 = nan(n); mom126 = nan(n); mom252 = nan(n); vol60 = nan(n);
            if (last < 0) return;
            double[] tr = new double[n], lr = new double[n];
            for (int i = first + 1; i <= last; i++) {
                tr[i] = Math.max(h[i] - lo[i], Math.max(Math.abs(h[i] - c[i - 1]), Math.abs(lo[i] - c[i - 1])));
                lr[i] = Math.log(c[i] / c[i - 1]);
            }
            for (int i = first; i <= last; i++) {
                int k = i - first;
                if (k >= 19) sma20[i] = (float) mean(c, i - 19, i);
                if (k >= 49) sma50[i] = (float) mean(c, i - 49, i);
                if (k >= 99) sma100[i] = (float) mean(c, i - 99, i);
                if (k >= 199) sma200[i] = (float) mean(c, i - 199, i);
                if (k >= 55) high55[i] = (float) max(h, i - 55, i - 1);
                if (k >= 252) high252[i] = (float) max(h, i - 252, i - 1);
                if (k >= 14) atr14[i] = (float) mean(tr, i - 13, i);
                if (k >= 20) avgVol20[i] = (float) mean(v, i - 20, i - 1);
                if (k >= 60) avgTv60[i] = (float) mean(t, i - 60, i - 1);
                if (k >= 126) mom126[i] = (float) (c[i - 21] / c[i - 126] - 1);
                if (k >= 252) mom252[i] = (float) (c[i - 21] / c[i - 252] - 1);
                if (k >= 61) {
                    double mu = mean(lr, i - 59, i), ss = 0;
                    for (int j = i - 59; j <= i; j++) ss += (lr[j] - mu) * (lr[j] - mu);
                    vol60[i] = (float) Math.sqrt(ss / 59.0);
                }
            }
        }

        private static float[] nan(int n) { float[] a = new float[n]; Arrays.fill(a, Float.NaN); return a; }
        private static double mean(double[] a, int from, int to) { double s = 0; for (int i = from; i <= to; i++) s += a[i]; return s / (to - from + 1); }
        private static double mean(float[] a, int from, int to) { double s = 0; for (int i = from; i <= to; i++) s += a[i]; return s / (to - from + 1); }
        private static double max(double[] a, int from, int to) { double m = Double.NEGATIVE_INFINITY; for (int i = from; i <= to; i++) if (a[i] > m) m = a[i]; return m; }
    }

    /** Trading days from far enough before `from` to hold the warm-up window (a bounded read: the whole history is not scanned for one night). */
    private List<LocalDate> calendar(LocalDate from) {
        return jdbc.queryForList("SELECT DISTINCT trade_date FROM swing.daily_stock_prices WHERE trade_date >= ? ORDER BY 1", LocalDate.class, Date.valueOf(from.minusDays(2L * WARM_UP_DAYS)));
    }

    /** Securities that need indicators: ETFs, stocks eligible in some month of the period, and every stock held in a portfolio (its exits need them even after it left the universe). */
    List<Long> indicatorSecurities(LocalDate from, LocalDate to) {
        return jdbc.queryForList("SELECT security_id FROM swing.symbol_config WHERE security_type = 'ETF' UNION SELECT security_id FROM swing.monthly_trade_universe WHERE is_eligible AND universe_month BETWEEN date_trunc('month', ?::date) AND ? "
                + "UNION SELECT security_id FROM swing.sim_position WHERE closed_on IS NULL OR closed_on >= ? ORDER BY 1",
                Long.class, Date.valueOf(from), Date.valueOf(to), Date.valueOf(from));
    }

    /** Indicators of one security for the dates in [from, to]; rows are written only for days the security traded and was in that month's universe (ETFs always). */
    @Transactional
    public int buildIndicators(long securityId, LocalDate from, LocalDate to) {
        return buildIndicators(securityId, from, to, calendar(from));
    }

    int buildIndicators(long securityId, LocalDate from, LocalDate to, List<LocalDate> cal) {
        Map<LocalDate, Integer> idx = new HashMap<>();
        for (int i = 0; i < cal.size(); i++) idx.put(cal.get(i), i);
        int fromIdx = 0;
        while (fromIdx < cal.size() - 1 && cal.get(fromIdx).isBefore(from)) fromIdx++;
        int windowStart = Math.max(0, fromIdx - WARM_UP_DAYS);
        LocalDate startDate = cal.get(windowStart);
        int n = cal.size() - windowStart;
        double[] o = new double[n], h = new double[n], lo = new double[n], c = new double[n];
        float[] v = new float[n], t = new float[n];
        boolean[] traded = new boolean[n];
        int[] firstLast = {Integer.MAX_VALUE, -1};
        jdbc.query("SELECT trade_date, open_price, high_price, low_price, close_price, volume, traded_value FROM swing.daily_stock_prices WHERE security_id = ? AND trade_date >= ? AND close_price > 0 ORDER BY trade_date",
                rs -> {
                    Integer day = idx.get(rs.getDate(1).toLocalDate());
                    if (day == null) return;
                    int i = day - windowStart;
                    o[i] = rs.getDouble(2); h[i] = rs.getDouble(3); lo[i] = rs.getDouble(4); c[i] = rs.getDouble(5); v[i] = rs.getLong(6); t[i] = rs.getFloat(7);
                    traded[i] = true;
                    firstLast[0] = Math.min(firstLast[0], i); firstLast[1] = Math.max(firstLast[1], i);
                }, securityId, Date.valueOf(startDate));
        if (firstLast[1] < 0) return 0;
        for (int i = firstLast[0] + 1; i <= firstLast[1]; i++) if (!traded[i]) { c[i] = c[i - 1]; h[i] = c[i - 1]; lo[i] = c[i - 1]; o[i] = c[i - 1]; }
        // a security that started before the warm-up window has at least WARM_UP_DAYS of history, so its first loaded day can stand in for its listing day
        Indicators ind = new Indicators(c, h, lo, v, t, firstLast[0], firstLast[1]);

        boolean etf = Boolean.TRUE.equals(jdbc.queryForObject("SELECT security_type = 'ETF' FROM swing.symbol_config WHERE security_id = ?", Boolean.class, securityId));
        Set<LocalDate> months = new HashSet<>(jdbc.queryForList("SELECT universe_month FROM swing.monthly_trade_universe WHERE security_id = ? AND is_eligible", LocalDate.class, securityId));
        List<LocalDate[]> holds = jdbc.query("SELECT opened_on, closed_on FROM swing.sim_position WHERE security_id = ?", (rs, i) -> new LocalDate[]{rs.getDate(1).toLocalDate(), rs.getDate(2) == null ? null : rs.getDate(2).toLocalDate()}, securityId);
        List<Object[]> rows = new ArrayList<>();
        for (int i = Math.max(firstLast[0], fromIdx - windowStart); i <= firstLast[1]; i++) {
            LocalDate d = cal.get(i + windowStart);
            boolean held = holds.stream().anyMatch(range -> !range[0].isAfter(d) && (range[1] == null || !range[1].isBefore(d)));
            if (!traded[i] || d.isAfter(to) || !(etf || held || months.contains(d.withDayOfMonth(1)))) continue;
            rows.add(new Object[]{securityId, Date.valueOf(d), nz(ind.sma20[i]), nz(ind.sma50[i]), nz(ind.sma100[i]), nz(ind.sma200[i]), nz(ind.high55[i]), nz(ind.high252[i]), nz(ind.atr14[i]),
                    nz(ind.avgVol20[i]), nz(ind.avgTv60[i]), nz(ind.mom126[i]), nz(ind.mom252[i]), nz(ind.vol60[i])});
        }
        jdbc.batchUpdate("INSERT INTO swing.daily_stock_indicators (security_id, trade_date, sma_20, sma_50, sma_100, sma_200, high_55, high_252, atr_14, avg_volume_20, avg_turnover_60, momentum_126, momentum_252, volatility_60) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT (security_id, trade_date) DO UPDATE SET sma_20 = excluded.sma_20, sma_50 = excluded.sma_50, sma_100 = excluded.sma_100, sma_200 = excluded.sma_200, "
                + "high_55 = excluded.high_55, high_252 = excluded.high_252, atr_14 = excluded.atr_14, avg_volume_20 = excluded.avg_volume_20, avg_turnover_60 = excluded.avg_turnover_60, "
                + "momentum_126 = excluded.momentum_126, momentum_252 = excluded.momentum_252, volatility_60 = excluded.volatility_60", rows, 2000, (ps, r) -> { for (int k = 0; k < r.length; k++) ps.setObject(k + 1, r[k]); });
        return rows.size();
    }

    private static Float nz(float f) { return Float.isNaN(f) ? null : f; }

    /** Indicators of every needed security for the dates in [from, to]. Returns the rows written. */
    public int buildIndicators(LocalDate from, LocalDate to) {
        List<LocalDate> cal = calendar(from);
        int total = 0;
        for (long id : indicatorSecurities(from, to)) total += buildIndicators(id, from, to, cal);
        return total;
    }

    // ------------------------------------------------------------------ market regime

    /**
     * Gate inputs for the dates in [from, to]:
     * Nifty 20-day volatility = sample standard deviation of the last 20 daily log returns of NIFTYBEES times sqrt(252);
     * small-stock index = equal-weight index of the eligible stocks ranked 251 to 1000 (previous day's month universe, both days traded,
     * daily return limited to plus or minus 25 percent), compounded from 100 on the first day with data, with its 50-day average;
     * breadth = share of eligible stocks above their 200-day average (informational, not used by Strategy 1).
     */
    @Transactional
    public int buildRegime(LocalDate from, LocalDate to) {
        LocalDate seed = from.minusDays(120);
        return jdbc.update("INSERT INTO swing.daily_market_regime (trade_date, nifty_volatility_20, small_index_value, small_index_sma_50, breadth_above_200) "
                + "WITH cal AS (SELECT trade_date, lag(trade_date) OVER (ORDER BY trade_date) prev FROM (SELECT DISTINCT trade_date FROM swing.daily_stock_prices WHERE trade_date >= ?) x), "
                + "ret AS (SELECT cal.trade_date, avg(least(0.25, greatest(-0.25, p.close_price / q.close_price - 1))) r FROM cal "
                + "JOIN swing.monthly_trade_universe u ON u.universe_month = date_trunc('month', cal.prev)::date AND u.is_eligible AND u.turnover_rank > 250 "
                + "JOIN swing.daily_stock_prices p ON p.security_id = u.security_id AND p.trade_date = cal.trade_date "
                + "JOIN swing.daily_stock_prices q ON q.security_id = u.security_id AND q.trade_date = cal.prev GROUP BY cal.trade_date), "
                + "lvl AS (SELECT trade_date, 100 * exp(sum(ln(1 + r)) OVER (ORDER BY trade_date)) v FROM ret), "
                + "idx AS (SELECT trade_date, v, CASE WHEN count(*) OVER w >= 50 THEN avg(v) OVER w END s50 FROM lvl WINDOW w AS (ORDER BY trade_date ROWS BETWEEN 49 PRECEDING AND CURRENT ROW)), "
                + "nb AS (SELECT p.trade_date, ln(p.close_price / lag(p.close_price) OVER (ORDER BY p.trade_date)) lr FROM swing.daily_stock_prices p JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = 'NIFTYBEES' AND p.trade_date >= ?), "
                + "vol AS (SELECT trade_date, CASE WHEN count(lr) OVER w = 20 THEN stddev_samp(lr) OVER w * sqrt(252) END v20 FROM nb WINDOW w AS (ORDER BY trade_date ROWS BETWEEN 19 PRECEDING AND CURRENT ROW)), "
                + "br AS (SELECT i.trade_date, avg((p.close_price > i.sma_200)::int)::float8 b FROM swing.daily_stock_indicators i JOIN swing.daily_stock_prices p USING (security_id, trade_date) "
                + "JOIN swing.symbol_config c USING (security_id) WHERE c.security_type = 'EQUITY' AND i.sma_200 IS NOT NULL AND i.trade_date BETWEEN ? AND ? GROUP BY i.trade_date) "
                + "SELECT cal.trade_date, vol.v20, idx.v, idx.s50, br.b FROM cal LEFT JOIN vol USING (trade_date) LEFT JOIN idx USING (trade_date) LEFT JOIN br USING (trade_date) "
                + "WHERE cal.trade_date BETWEEN ? AND ? "
                + "ON CONFLICT (trade_date) DO UPDATE SET nifty_volatility_20 = excluded.nifty_volatility_20, small_index_value = excluded.small_index_value, small_index_sma_50 = excluded.small_index_sma_50, breadth_above_200 = excluded.breadth_above_200",
                Date.valueOf(seed), Date.valueOf(seed), Date.valueOf(from), Date.valueOf(to), Date.valueOf(from), Date.valueOf(to));
    }
}
