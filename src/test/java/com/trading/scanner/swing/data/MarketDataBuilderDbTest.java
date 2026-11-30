package com.trading.scanner.swing.data;

import com.trading.scanner.swing.SwingDbTestBase;
import com.trading.scanner.swing.data.CorporateActionService.Applied;
import com.trading.scanner.swing.data.MarketDataBuilder.Indicators;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MarketDataBuilderDbTest extends SwingDbTestBase {

    private MarketDataBuilder builder;

    @BeforeEach
    void setUp() { builder = new MarketDataBuilder(jdbc); }

    /** Raw prices only (what the loader writes); the builder derives the adjusted rows. */
    private void raw(String symbol, LocalDate day, double open, double high, double low, double close, long volume, double tradedValue) {
        long id = secId(symbol);
        if (jdbc.queryForObject("SELECT count(*) FROM swing.symbol_config_history WHERE security_id = ?", Integer.class, id) == 0) {
            jdbc.update("INSERT INTO swing.symbol_config_history (security_id, symbol, isin, valid_from) VALUES (?,?,?,'2000-01-01')", id, symbol, "INE_" + symbol);
        }
        jdbc.update("INSERT INTO swing.raw_nse_stock_prices (trade_date, symbol, series, isin, open_price, high_price, low_price, close_price, volume, traded_value) VALUES (?,?,'EQ',?,?,?,?,?,?,?)", day, symbol, "INE_" + symbol, open, high, low, close, volume, tradedValue);
    }

    private void raw(String symbol, LocalDate day, double close, double tradedValue) { raw(symbol, day, close, close, close, close, 1000, tradedValue); }

    private static List<LocalDate> weekdays(LocalDate from, int count) {
        List<LocalDate> out = new ArrayList<>();
        for (LocalDate d = from; out.size() < count; d = d.plusDays(1)) if (d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY) out.add(d);
        return out;
    }

    // ---------------------------------------------------------------- indicators (pure arithmetic)

    @Test
    void indicatorsFollowTheResearchDefinitionsOnADenseRamp() {
        int n = 300;
        double[] c = new double[n], h = new double[n], lo = new double[n];
        float[] v = new float[n], t = new float[n];
        for (int i = 0; i < n; i++) { c[i] = i + 1; h[i] = i + 2; lo[i] = i; v[i] = 1000 + i; t[i] = 2e7f; }
        var ind = new Indicators(c, h, lo, v, t, 0, n - 1);
        assertTrue(Float.isNaN(ind.sma200[198]));
        assertEquals(100.5, ind.sma200[199], 1e-3, "mean of 1..200");
        assertEquals(241.5, ind.sma20[250], 1e-3);
        assertEquals(226.0, ind.sma50[250], 1e-3 + 1);
        assertEquals(251.0, ind.high55[250], 1e-3, "highest high of the PRIOR 55 days excludes today");
        assertEquals(261.0, ind.high252[260], 1e-3);
        assertEquals(2.0, ind.atr14[100], 1e-6);
        assertEquals(180.0 / 75.0 - 1, ind.mom126[200], 1e-4, "return from 126 days ago to 21 days ago");
        assertEquals(279.0 / 48.0 - 1, ind.mom252[299], 1e-4);
        assertEquals(1000 + 99.5, ind.avgVol20[110], 1e-3, "average of the 20 days before today (days 90 to 109), today excluded");
        assertEquals(2e7, ind.avgTv60[100], 1);
        assertTrue(ind.vol60[100] > 0 && ind.vol60[100] < 0.05);
        assertTrue(Float.isNaN(ind.vol60[60]));
        assertTrue(Float.isNaN(ind.sma100[98]) && !Float.isNaN(ind.sma100[99]));
    }

    @Test
    void indicatorsStartCountingFromTheFirstTradedDay() {
        int n = 100;
        double[] c = new double[n], h = new double[n], lo = new double[n];
        float[] v = new float[n], t = new float[n];
        for (int i = 0; i < n; i++) { c[i] = 10; h[i] = 11; lo[i] = 9; }
        var ind = new Indicators(c, h, lo, v, t, 10, 90);
        assertTrue(Float.isNaN(ind.sma20[28]));
        assertFalse(Float.isNaN(ind.sma20[29]));
        assertTrue(Float.isNaN(ind.sma20[91]), "nothing after the last traded day");
        var none = new Indicators(c, h, lo, v, t, 0, -1);
        assertTrue(Float.isNaN(none.sma20[50]));
    }

    // ---------------------------------------------------------------- adjusted prices

    private long splitConfig(long sec, LocalDate ex, double factor) {
        long action = jdbc.queryForObject("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, action_status) VALUES (?,?,'MANUAL','SPLIT','APPLIED') RETURNING corporate_action_id", Long.class, sec, ex);
        jdbc.update("INSERT INTO swing.price_adjustment_config (security_id, ex_date, corporate_action_id, adjustment_factor, created_by) VALUES (?,?,?,?,'AUTO')", sec, ex, action, factor);
        return action;
    }

    @Test
    void adjustedPricesApplyTheFactorsOfLaterExDatesAndNothingElse() {
        LocalDate d1 = LocalDate.of(2026, 11, 2), d2 = LocalDate.of(2026, 11, 3), d3 = LocalDate.of(2026, 11, 4);
        raw("SPL", d1, 1000, 1000, 900, 950, 100, 95000);
        raw("SPL", d2, 960, 980, 940, 960, 100, 96000);
        raw("SPL", d3, 190, 200, 185, 195, 500, 97500);
        splitConfig(secId("SPL"), d3, 0.2);
        assertEquals(3, builder.buildPrices(d1, d3));
        var p1 = jdbc.queryForMap("SELECT open_price, close_price, volume, traded_value, cumulative_factor FROM swing.daily_stock_prices WHERE trade_date = ?", d1);
        assertEquals(1000 * 0.2, (Double) p1.get("open_price"), 1e-9);
        assertEquals(950 * 0.2, (Double) p1.get("close_price"), 1e-9);
        assertEquals(500L, ((Number) p1.get("volume")).longValue(), "volume is divided by the factor");
        assertEquals(95000.0, (Double) p1.get("traded_value"), 1e-9, "rupee turnover is not adjusted");
        assertEquals(0.2, (Double) p1.get("cumulative_factor"), 1e-12);
        assertEquals(195.0, jdbc.queryForObject("SELECT close_price FROM swing.daily_stock_prices WHERE trade_date = ?", Double.class, d3), 1e-9, "the ex-date itself and later are untouched");
        assertEquals(0, builder.buildPrices(d1, d3), "building again changes nothing");
    }

    @Test
    void severalFactorsMultiplyAndInactiveOnesAreIgnored() {
        LocalDate d1 = LocalDate.of(2026, 11, 2), d2 = LocalDate.of(2026, 11, 3), d3 = LocalDate.of(2026, 11, 4);
        raw("MUL", d1, 100, 1000); raw("MUL", d2, 50, 1000); raw("MUL", d3, 25, 1000);
        long sec = secId("MUL");
        splitConfig(sec, d2, 0.5);
        splitConfig(sec, d3, 0.5);
        builder.buildPrices(d1, d3);
        assertEquals(100 * 0.25, jdbc.queryForObject("SELECT close_price FROM swing.daily_stock_prices WHERE trade_date = ?", Double.class, d1), 1e-9);
        assertEquals(50 * 0.5, jdbc.queryForObject("SELECT close_price FROM swing.daily_stock_prices WHERE trade_date = ?", Double.class, d2), 1e-9);
        jdbc.update("UPDATE swing.price_adjustment_config SET is_active = false WHERE ex_date = ?", d3);
        assertEquals(2, builder.rebuildSecurityPrices(sec).size(), "the two earlier days changed");
        assertEquals(100 * 0.5, jdbc.queryForObject("SELECT close_price FROM swing.daily_stock_prices WHERE trade_date = ?", Double.class, d1), 1e-9);
    }

    @Test
    void recordingAnAdjustmentRebuildsTheSecurityAndKeepsADiaryOfWhatChanged() {
        LocalDate d1 = LocalDate.of(2026, 11, 2), d2 = LocalDate.of(2026, 11, 3), d3 = LocalDate.of(2026, 11, 4);
        raw("DIA", d1, 100, 1000); raw("DIA", d2, 100, 1000); raw("DIA", d3, 25, 1000);
        long sec = secId("DIA");
        builder.buildPrices(d1, d3);                                      // before the action is known: unadjusted
        long action = splitConfig(sec, d3, 0.25);
        builder.recordAdjustment(new Applied(sec, d3, action, 0.25), "AUTO");
        var h = jdbc.queryForMap("SELECT change_type, rows_changed, first_date_changed, last_date_changed, close_before, close_after, performed_by, adjustment_factor FROM swing.price_adjustment_history");
        assertEquals("APPLIED", h.get("change_type"));
        assertEquals(2, ((Number) h.get("rows_changed")).intValue());
        assertEquals(java.sql.Date.valueOf(d1), h.get("first_date_changed"));
        assertEquals(java.sql.Date.valueOf(d2), h.get("last_date_changed"));
        assertEquals(100.0, (Double) h.get("close_before"), 1e-9);
        assertEquals(25.0, (Double) h.get("close_after"), 1e-9);
        assertEquals("AUTO", h.get("performed_by"));
        builder.recordAdjustment(new Applied(sec, d3, action, 0.25), "AUTO");
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM swing.price_adjustment_history", Integer.class), "the diary records every attempt, even one that changes nothing");
        assertNull(jdbc.queryForList("SELECT first_date_changed FROM swing.price_adjustment_history ORDER BY history_id DESC LIMIT 1", java.sql.Date.class).get(0));
    }

    // ---------------------------------------------------------------- universe

    /** Twenty trading days a month for the given months of a year (the test calendar). */
    private void months(String symbol, int year, int from, int to, double tradedValue) {
        for (int m = from; m <= to; m++) for (int day = 1; day <= 20; day++) raw(symbol, LocalDate.of(year, m, day), 100, tradedValue);
    }

    @Test
    void theUniverseRanksOnlyStocksThatCanBeTradedAndTheyNeedHundredWindowDaysAndAYearOfHistory() {
        months("ALPHA", 2025, 1, 12, 1000); months("ALPHA", 2026, 1, 7, 1000);
        months("BRAVO", 2025, 1, 12, 500); months("BRAVO", 2026, 1, 7, 500);
        months("CHARLIE", 2026, 6, 7, 2000);                       // highest turnover, two months old: cannot be traded, takes no place
        months("GAMMA", 2026, 1, 7, 3000);                         // seven months of trading (120 days in the window) but less than a year of history
        months("ETFBEES", 2025, 1, 12, 9000); months("ETFBEES", 2026, 1, 7, 9000);   // an ETF is never ranked
        months("DELTA", 2025, 1, 12, 700); months("DELTA", 2026, 1, 6, 700);          // stopped trading after June: not alive in the last 10 trading days before August
        jdbc.update("UPDATE swing.symbol_config SET security_type = 'ETF' WHERE current_symbol = 'ETFBEES'");
        builder.buildPrices(LocalDate.of(2025, 1, 1), LocalDate.of(2026, 8, 31));
        jdbc.update("INSERT INTO swing.monthly_trade_universe (universe_month, security_id, turnover_rank, avg_turnover_6m, is_eligible) VALUES ('2026-03-01', ?, 99, 1, true)", secId("ALPHA"));
        builder.buildUniverse(LocalDate.of(2026, 8, 15), LocalDate.of(2026, 8, 20));   // any days of the months: rounded to the month start; August has no prices at all yet
        var rows = jdbc.queryForList("SELECT c.current_symbol AS symbol, turnover_rank, is_eligible, exclusion_reason FROM swing.monthly_trade_universe u JOIN swing.symbol_config c USING (security_id) WHERE universe_month = '2026-08-01' ORDER BY turnover_rank");
        assertEquals(2, rows.size(), "CHARLIE and GAMMA are too young, DELTA stopped trading and ETFBEES is an ETF: " + rows);
        assertEquals("ALPHA", rows.get(0).get("symbol"));
        assertEquals(1, ((Number) rows.get(0).get("turnover_rank")).intValue(), "ranks are counted among the stocks that can be traded");
        assertEquals(true, rows.get(0).get("is_eligible"));
        assertEquals("BRAVO", rows.get(1).get("symbol"));
        assertEquals(2, ((Number) rows.get(1).get("turnover_rank")).intValue());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.monthly_trade_universe WHERE universe_month = '2026-03-01'", Integer.class), "earlier months are not rebuilt");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.monthly_trade_universe WHERE universe_month = '2025-01-01'", Integer.class), "a month with no earlier history has no ranking");
    }

    @Test
    void aStockBecomesRankedInTheMonthItHasAYearOfHistoryAndTheStocksBehindItMoveUpUntilThen() {
        months("OLD1", 2025, 1, 12, 500); months("OLD1", 2026, 1, 7, 500);
        months("OLD2", 2025, 1, 12, 400); months("OLD2", 2026, 1, 7, 400);
        months("IPO", 2025, 7, 12, 5000); months("IPO", 2026, 1, 7, 5000);   // listed in July 2025, huge turnover
        builder.buildPrices(LocalDate.of(2025, 1, 1), LocalDate.of(2026, 8, 31));
        builder.buildUniverse(LocalDate.of(2026, 3, 1), LocalDate.of(2026, 8, 1));
        java.util.function.Function<String, String> ranks = month -> String.join(",", jdbc.queryForList("SELECT c.current_symbol || '=' || u.turnover_rank FROM swing.monthly_trade_universe u JOIN swing.symbol_config c USING (security_id) WHERE universe_month = ?::date ORDER BY turnover_rank", String.class, month));
        assertEquals("OLD1=1,OLD2=2", ranks.apply("2026-03-01"), "IPO has under a year of history: not ranked, so the next stock has its place");
        assertEquals("OLD1=1,OLD2=2", ranks.apply("2026-06-01"));
        assertEquals("IPO=1,OLD1=2,OLD2=3", ranks.apply("2026-08-01"), "a year after listing it takes its place on turnover");
    }

    @Test
    void aMonthsRankingDoesNotDependOnWhenItIsBuiltOrOnWhetherTheMonthHasStartedTrading() {
        months("ALPHA", 2025, 1, 12, 1000); months("ALPHA", 2026, 1, 7, 1000);
        months("BRAVO", 2025, 1, 12, 500); months("BRAVO", 2026, 1, 7, 500);
        builder.buildPrices(LocalDate.of(2025, 1, 1), LocalDate.of(2026, 7, 31));
        builder.buildUniverse(LocalDate.of(2026, 8, 1), LocalDate.of(2026, 8, 1));        // built before August has a single bar
        var before = jdbc.queryForList("SELECT security_id, turnover_rank, avg_turnover_6m, is_eligible FROM swing.monthly_trade_universe WHERE universe_month = '2026-08-01' ORDER BY turnover_rank");
        assertEquals(2, before.size());
        raw("ALPHA", LocalDate.of(2026, 8, 3), 100, 1); raw("BRAVO", LocalDate.of(2026, 8, 3), 100, 99999);   // August trading changes nothing about August's ranking
        builder.buildPrices(LocalDate.of(2026, 8, 1), LocalDate.of(2026, 8, 31));
        builder.buildUniverse(LocalDate.of(2026, 8, 1), LocalDate.of(2026, 8, 1));
        assertEquals(before, jdbc.queryForList("SELECT security_id, turnover_rank, avg_turnover_6m, is_eligible FROM swing.monthly_trade_universe WHERE universe_month = '2026-08-01' ORDER BY turnover_rank"));
    }

    @Test
    void theOneArgumentBuildStopsAtTheMonthOfTheNewestPrice() {
        months("ALPHA", 2025, 1, 12, 1000); months("ALPHA", 2026, 1, 7, 1000);
        builder.buildPrices(LocalDate.of(2025, 1, 1), LocalDate.of(2026, 7, 31));
        builder.buildUniverse(LocalDate.of(2026, 6, 10));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM swing.monthly_trade_universe", Integer.class), "June and July only; August is not built from a half-finished July");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.monthly_trade_universe WHERE universe_month >= '2026-08-01'", Integer.class));
    }

    // ---------------------------------------------------------------- indicator rows

    @Test
    void indicatorRowsExistForEtfsEligibleStocksAndHeldStocksOnly() {
        List<LocalDate> days = weekdays(LocalDate.of(2026, 9, 1), 40);
        for (LocalDate d : days) {
            raw("ETFBEES", d, 100, 5e7); raw("ELIG", d, 100, 5e7); raw("OUTSIDE", d, 100, 5e7); raw("HELD", d, 100, 5e7);
        }
        jdbc.update("UPDATE swing.symbol_config SET security_type = 'ETF' WHERE current_symbol = 'ETFBEES'");
        builder.buildPrices(days.get(0), days.get(39));
        jdbc.update("INSERT INTO swing.monthly_trade_universe (universe_month, security_id, turnover_rank, avg_turnover_6m, is_eligible) VALUES ('2026-09-01', ?, 1, 1, true), ('2026-10-01', ?, 1, 1, true)", secId("ELIG"), secId("ELIG"));
        long strategy = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config LIMIT 1", Long.class);
        long pf = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date) VALUES (?, 'P', 'PAPER', 1, '2026-01-01') RETURNING portfolio_id", Long.class, strategy);
        LocalDate heldFrom = days.get(20);
        jdbc.update("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',1,100,?)", pf, secId("HELD"), heldFrom);

        builder.buildIndicators(days.get(0), days.get(39));
        assertEquals(40, rows("ETFBEES"));
        assertEquals(40, rows("ELIG"), "September and October are both eligible months here");
        assertEquals(0, rows("OUTSIDE"), "not eligible, not held");
        assertEquals(20, rows("HELD"), "from the day the position was opened");
        assertNotNull(jdbc.queryForObject("SELECT sma_20 FROM swing.daily_stock_indicators i JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = 'ETFBEES' AND trade_date = ?", Float.class, days.get(39)));
        assertNull(jdbc.queryForList("SELECT sma_20 FROM swing.daily_stock_indicators i JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = 'ETFBEES' AND trade_date = ?", Float.class, days.get(5)).get(0), "too little history: no average");
        assertEquals(1, builder.indicatorSecurities(days.get(0), days.get(39)).stream().filter(id -> id == secId("HELD")).count());
        assertEquals(0, builder.buildIndicators(secId("NOSUCHBARS"), days.get(0), days.get(39)), "a security without prices has nothing to build");
    }

    private int rows(String symbol) {
        return jdbc.queryForObject("SELECT count(*) FROM swing.daily_stock_indicators i JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = ?", Integer.class, symbol);
    }

    @Test
    void aSecurityThatMissedADayStillGetsConsistentAveragesBecauseTheGapIsFilled() {
        List<LocalDate> days = weekdays(LocalDate.of(2026, 9, 1), 30);
        for (int i = 0; i < days.size(); i++) {
            raw("ETFBEES", days.get(i), 100, 5e7);
            if (i != 10) raw("GAPPY", days.get(i), 100 + i, 5e7);          // no bar on day 10
        }
        jdbc.update("UPDATE swing.symbol_config SET security_type = 'ETF'");
        builder.buildPrices(days.get(0), days.get(29));
        builder.buildIndicators(days.get(0), days.get(29));
        assertEquals(29, rows("GAPPY"), "no row for the day without a bar");
        // sma_20 on day 25 uses days 6..25 of the dense series where day 10 repeats the close of day 9
        double expected = 0;
        for (int i = 6; i <= 25; i++) expected += i == 10 ? 100 + 9 : 100 + i;
        assertEquals(expected / 20, jdbc.queryForObject("SELECT sma_20 FROM swing.daily_stock_indicators i JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol = 'GAPPY' AND trade_date = ?", Double.class, days.get(25)), 1e-3);
    }

    // ---------------------------------------------------------------- market regime

    @Test
    void theRegimeHasNiftyVolatilityTheEqualWeightSmallStockIndexAndItsAverage() {
        List<LocalDate> days = weekdays(LocalDate.of(2026, 8, 3), 70);
        double nifty = 100;
        for (int i = 0; i < days.size(); i++) {
            nifty *= i % 2 == 0 ? 1.01 : 0.99;
            raw("NIFTYBEES", days.get(i), nifty, 1e9);
            for (String s : new String[]{"SMA", "SMB", "SMC"}) raw(s, days.get(i), 100 * Math.pow(1.005, i), 1e8);
        }
        jdbc.update("UPDATE swing.symbol_config SET security_type = 'ETF' WHERE current_symbol = 'NIFTYBEES'");
        builder.buildPrices(days.get(0), days.get(69));
        for (String month : new String[]{"2026-08-01", "2026-09-01", "2026-10-01", "2026-11-01"}) {
            for (String s : new String[]{"SMA", "SMB", "SMC"}) jdbc.update("INSERT INTO swing.monthly_trade_universe (universe_month, security_id, turnover_rank, avg_turnover_6m, is_eligible) VALUES (?::date, ?, 300, 1, true)", month, secId(s));
        }
        jdbc.update("INSERT INTO swing.monthly_trade_universe (universe_month, security_id, turnover_rank, avg_turnover_6m, is_eligible) SELECT universe_month, ?, 10, 1, true FROM (SELECT DISTINCT universe_month FROM swing.monthly_trade_universe) m", secId("LARGE"));
        raw("LARGE", days.get(0), 100, 1e9);
        assertTrue(builder.buildRegime(days.get(0), days.get(69)) >= 69);
        var last = jdbc.queryForMap("SELECT nifty_volatility_20, small_index_value, small_index_sma_50 FROM swing.daily_market_regime WHERE trade_date = ?", days.get(69));
        double vol = (Double) last.get("nifty_volatility_20");
        assertTrue(vol > 0.15 && vol < 0.18, "alternating +1% and -1% days give about 16% a year, got " + vol);
        assertTrue((Double) last.get("small_index_value") > (Double) last.get("small_index_sma_50"), "the index rises every day, so it stands above its average");
        assertNull(jdbc.queryForList("SELECT nifty_volatility_20 FROM swing.daily_market_regime WHERE trade_date = ?", Double.class, days.get(5)).get(0), "volatility needs 20 daily returns");
        assertNull(jdbc.queryForList("SELECT small_index_sma_50 FROM swing.daily_market_regime WHERE trade_date = ?", Double.class, days.get(30)).get(0), "the average needs 50 days");
        assertEquals(1.005 * 1.005 * 100 / 100, (Double) jdbc.queryForObject("SELECT small_index_value FROM swing.daily_market_regime WHERE trade_date = ?", Double.class, days.get(2)) / (Double) jdbc.queryForObject("SELECT small_index_value FROM swing.daily_market_regime WHERE trade_date = ?", Double.class, days.get(1)) * 1.005, 1e-6);
        builder.buildRegime(days.get(69), days.get(69));
        assertEquals(70 - 1, jdbc.queryForObject("SELECT count(*) FROM swing.daily_market_regime WHERE small_index_value IS NOT NULL", Integer.class), "rebuilding one day changes nothing else");
    }

    @Test
    void breadthIsTheShareOfEligibleStocksAboveTheirTwoHundredDayAverage() {
        LocalDate d = LocalDate.of(2026, 11, 2), prev = LocalDate.of(2026, 10, 30);
        for (String s : new String[]{"UP1", "UP2", "DOWN1"}) { raw(s, prev, 100, 1e8); raw(s, d, 100, 1e8); }
        builder.buildPrices(prev, d);
        for (String s : new String[]{"UP1", "UP2", "DOWN1"}) {
            jdbc.update("INSERT INTO swing.daily_stock_indicators (security_id, trade_date, sma_200) VALUES (?,?,?)", secId(s), d, s.startsWith("UP") ? 90.0 : 110.0);
        }
        builder.buildRegime(d, d);
        assertEquals(2.0 / 3, jdbc.queryForObject("SELECT breadth_above_200 FROM swing.daily_market_regime WHERE trade_date = ?", Double.class, d), 1e-9);
    }

    @Test
    void anAdjustmentOfASecurityWithNoEarlierPriceStillLeavesADiaryRowWithNoBeforeValue() {
        LocalDate ex = LocalDate.of(2026, 11, 4);
        raw("NOPRIOR", ex, 25, 1000);
        long sec = secId("NOPRIOR");
        long action = splitConfig(sec, ex, 0.25);
        builder.recordAdjustment(new Applied(sec, ex, action, 0.25), "AUTO");
        assertNull(jdbc.queryForList("SELECT close_before FROM swing.price_adjustment_history", Double.class).get(0));
    }

    @Test
    void aCalendarThatMissesADayJustSkipsThatDay() {
        List<LocalDate> days = weekdays(LocalDate.of(2026, 9, 1), 10);
        for (LocalDate d : days) raw("ETFBEES", d, 100, 5e7);
        jdbc.update("UPDATE swing.symbol_config SET security_type = 'ETF'");
        builder.buildPrices(days.get(0), days.get(9));
        assertEquals(9, builder.buildIndicators(secId("ETFBEES"), days.get(0), days.get(9), new ArrayList<>(days.subList(0, 9))));
    }

    @Test
    void indicatorsCanBeBuiltForAPartOfThePeriodAndHeldRangesEndWhenThePositionCloses() {
        List<LocalDate> days = weekdays(LocalDate.of(2026, 9, 1), 30);
        for (LocalDate d : days) { raw("ETFBEES", d, 100, 5e7); raw("ONCE", d, 100, 5e7); }
        jdbc.update("UPDATE swing.symbol_config SET security_type = 'ETF' WHERE current_symbol = 'ETFBEES'");
        builder.buildPrices(days.get(0), days.get(29));
        long strategy = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config LIMIT 1", Long.class);
        long pf = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date) VALUES (?, 'P', 'PAPER', 1, '2026-01-01') RETURNING portfolio_id", Long.class, strategy);
        jdbc.update("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on, closed_on) VALUES (?,?,'CLOSED',1,100,?,?)", pf, secId("ONCE"), days.get(5), days.get(8));
        builder.buildIndicators(days.get(0), days.get(29));
        assertEquals(4, rows("ONCE"), "only the days the position was open");
        assertEquals(30, rows("ETFBEES"));
        jdbc.update("DELETE FROM swing.daily_stock_indicators");
        builder.buildIndicators(days.get(10), days.get(14));
        assertEquals(5, rows("ETFBEES"), "a part of the period: from the first day to the last, with history before it as warm-up");
    }
}
