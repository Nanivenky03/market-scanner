package com.trading.scanner.swing.ops;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.service.runtime.RuntimeAlertService;
import com.trading.scanner.swing.data.CorporateActionService;
import com.trading.scanner.swing.data.MarketDataBuilder;
import com.trading.scanner.swing.data.NseDownloader;
import com.trading.scanner.swing.data.RawLoader;
import com.trading.scanner.swing.portfolio.OrderEngine;
import com.trading.scanner.swing.portfolio.PositionAdjuster;
import com.trading.scanner.swing.strategy.StrategyFacts;
import com.trading.scanner.swing.strategy.StrategyRunner;
import com.trading.scanner.swing.strategy.TrendMomentumStrategy;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.PrintWriter;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Full-system replay on a COPY of a history database (never production; it truncates and rewrites everything derived).
 * It keeps the raw NSE tables, throws away every derived table, and then runs the production nightly steps (CORP_ACTIONS, BUILD, SETTLE, STRATEGY, REPORT)
 * day by day from swing.replay.from, exactly as the pipeline would have run them, with a paper portfolio started on swing.replay.start.
 * The owner is simulated by an ideal one: a corporate action under review is resolved with the factor the research data used (rejected if the research
 * had none) the evening after it is raised, and a rights entitlement is sold at its estimated value. The report is compared with the research result.
 * Run: -Dtest=SwingReplayTest -Dtest.excluded.groups=none -Dswing.test.url/user/password (the copy) -Dswing.replay.out=report.txt
 * [-Dswing.replay.from=2017-09-01 -Dswing.replay.start=2018-11-01 -Dswing.replay.capital=100000 -Dswing.replay.to=2026-11-27]
 */
@Tag("replay")
class SwingReplayTest {

    private static LocalDate date(String key, String fallback) { return LocalDate.parse(System.getProperty(key, fallback)); }

    @Test
    void replay() throws Exception {
        String url = System.getProperty("swing.test.url");
        if (url == null || !System.getProperty("swing.replay.out", "").endsWith(".txt")) return;
        var ds = new DriverManagerDataSource(url, System.getProperty("swing.test.user"), System.getProperty("swing.test.password"));
        var jdbc = new JdbcTemplate(ds);
        jdbc.setQueryTimeout(0);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        LocalDate from = date("swing.replay.from", "2017-09-01"), start = date("swing.replay.start", "2018-11-01");
        LocalDate to = date("swing.replay.to", jdbc.queryForObject("SELECT max(trade_date) FROM swing.raw_nse_stock_prices", Date.class).toString());
        BigDecimal capital = new BigDecimal(System.getProperty("swing.replay.capital", "100000"));

        // ---- start from the raw tables only; remember the research factors for the simulated owner
        tx.executeWithoutResult(s -> {
            jdbc.execute("CREATE TABLE IF NOT EXISTS swing.replay_factors AS SELECT security_id, ex_date, adjustment_factor FROM swing.price_adjustment_config WHERE created_by = 'RESEARCH_LOAD'");
            jdbc.execute("TRUNCATE swing.portfolio, swing.corporate_actions, swing.daily_stock_prices, swing.daily_stock_indicators, swing.daily_market_regime, swing.monthly_trade_universe, swing.price_adjustment_history, swing.price_adjustment_config, swing.ops_job_run, swing.ops_data_quality_check RESTART IDENTITY CASCADE");
        });

        List<LocalDate> days = jdbc.queryForList("SELECT DISTINCT trade_date FROM swing.raw_nse_stock_prices WHERE trade_date BETWEEN ? AND ? ORDER BY 1", LocalDate.class, Date.valueOf(from), Date.valueOf(to));
        TradingCalendar calendar = mock(TradingCalendar.class);
        when(calendar.isTradingDay(any())).thenAnswer(i -> days.contains((LocalDate) i.getArgument(0)));
        when(calendar.nextTradingDay(any())).thenAnswer(i -> days.stream().filter(d -> d.isAfter(i.getArgument(0))).findFirst().orElse(((LocalDate) i.getArgument(0)).plusDays(1)));
        when(calendar.previousTradingDay(any())).thenAnswer(i -> days.stream().filter(d -> d.isBefore(i.getArgument(0))).reduce((a, b) -> b).orElse(((LocalDate) i.getArgument(0)).minusDays(1)));
        RuntimeAlertService alerts = mock(RuntimeAlertService.class);
        var props = new SwingProperties(true, "x", "x", "", "", "", "", "", 1, 0, List.of("EQ", "BE", "BZ", "SM", "ST"), 0.10, 30, "18:30", "00:30", "07:30", "08:45", 10, 3);
        var actions = new CorporateActionService(jdbc);
        var builder = new MarketDataBuilder(jdbc);
        var engine = new OrderEngine(jdbc);
        var runner = new StrategyRunner(jdbc, new StrategyFacts(jdbc), tx, List.of(new TrendMomentumStrategy()));
        var pipeline = new SwingPipeline(jdbc, mock(NseDownloader.class), mock(RawLoader.class), actions, builder, new PositionAdjuster(jdbc), engine, runner, alerts, calendar, props);

        long portfolio = 0;
        List<double[]> nav = new ArrayList<>();         // {day index, value}
        List<LocalDate> navDays = new ArrayList<>();
        int reviews = 0, resolved = 0, rejected = 0, soldRights = 0;
        long t0 = System.currentTimeMillis();
        for (LocalDate day : days) {
            if (portfolio == 0 && !day.isBefore(start)) {
                portfolio = tx.execute(s -> engine.createPaperPortfolio("TREND_MOMENTUM", "Replay", capital, "LIQUIDBEES", calendar.previousTradingDay(start)));
            }
            // the history database has no NSE announcement feed for old splits and bonuses, so the research factors stand in for a perfect feed on their ex-date
            tx.executeWithoutResult(s -> {
                jdbc.update("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, action_status, reviewed_by) SELECT f.security_id, f.ex_date, 'MANUAL', CASE WHEN f.adjustment_factor >= 1 THEN 'CONSOLIDATION' ELSE 'SPLIT' END, 'APPLIED', 'REPLAY_FEED' "
                        + "FROM swing.replay_factors f WHERE f.ex_date = ? AND NOT EXISTS (SELECT 1 FROM swing.corporate_actions a WHERE a.security_id = f.security_id AND a.ex_date = f.ex_date AND a.action_status = 'APPLIED')", Date.valueOf(day));
                jdbc.update("INSERT INTO swing.price_adjustment_config (security_id, ex_date, corporate_action_id, adjustment_factor, created_by) SELECT f.security_id, f.ex_date, a.corporate_action_id, f.adjustment_factor, 'REPLAY_FEED' "
                        + "FROM swing.replay_factors f JOIN swing.corporate_actions a ON a.security_id = f.security_id AND a.ex_date = f.ex_date AND a.reviewed_by = 'REPLAY_FEED' WHERE f.ex_date = ? ON CONFLICT (security_id, ex_date) DO NOTHING", Date.valueOf(day));
            });
            for (String step : new String[]{"CORP_ACTIONS", "BUILD", "SETTLE", "STRATEGY", "REPORT"}) {
                final String st = step;
                tx.executeWithoutResult(s -> { try { pipeline.execute(st, day); } catch (Exception e) { throw new IllegalStateException(st + " " + day + ": " + e, e); } });
                if (step.equals("CORP_ACTIONS")) tx.executeWithoutResult(s -> { jdbc.update("DELETE FROM swing.daily_stock_prices WHERE trade_date > ?", Date.valueOf(day)); jdbc.update("DELETE FROM swing.daily_stock_indicators WHERE trade_date > ?", Date.valueOf(day)); });
            }
            // a rebuilt security also gets its later days from the raw table; the real run has no later days, so cut them to keep the replay honest and fast
            tx.executeWithoutResult(s -> {
                jdbc.update("DELETE FROM swing.daily_stock_prices WHERE trade_date > ?", Date.valueOf(day));
                jdbc.update("DELETE FROM swing.daily_stock_indicators WHERE trade_date > ?", Date.valueOf(day));
            });
            // the ideal owner, in the evening after the run
            for (var r : actions.openReviews()) {
                reviews++;
                var f = jdbc.queryForList("SELECT adjustment_factor FROM swing.replay_factors WHERE security_id = (SELECT security_id FROM swing.corporate_actions WHERE corporate_action_id = ?) AND ex_date = ?", Double.class, r.actionId(), Date.valueOf(r.exDate()));
                boolean apply = !f.isEmpty();
                tx.executeWithoutResult(s -> actions.resolve(r.actionId(), apply ? f.get(0) : null, "REPLAY_OWNER", "replay"));
                if (apply) resolved++; else rejected++;
            }
            for (var e : jdbc.queryForList("SELECT entitlement_id, estimated_value FROM swing.sim_rights_entitlement WHERE entitlement_status = 'OPEN'")) {
                final var row = e;
                tx.executeWithoutResult(s -> actions.confirmEntitlementSold(((Number) row.get("entitlement_id")).longValue(), new BigDecimal(String.valueOf(row.get("estimated_value"))), day));
                soldRights++;
            }
            if (portfolio != 0) {
                double value = engine.cash(portfolio) + jdbc.queryForObject("SELECT COALESCE(sum(p.quantity * r.close_price), 0)::float8 FROM swing.sim_position p JOIN swing.v_security_raw_price r ON r.security_id = p.security_id "
                        + "AND r.trade_date = (SELECT max(y.trade_date) FROM swing.daily_stock_prices y WHERE y.security_id = p.security_id AND y.trade_date <= ?) WHERE p.position_status = 'OPEN' AND p.portfolio_id = ?", Double.class, Date.valueOf(day), portfolio);
                nav.add(new double[]{navDays.size(), value});
                navDays.add(day);
            }
            if (days.indexOf(day) % 100 == 0) System.out.println("REPLAY " + day + " nav " + (nav.isEmpty() ? "-" : Math.round(nav.get(nav.size() - 1)[1])) + " elapsed " + (System.currentTimeMillis() - t0) / 1000 + "s");
        }

        // ---- the report
        double first = capital.doubleValue(), last = nav.get(nav.size() - 1)[1], peak = first, maxDd = 0;
        LocalDate peakDay = navDays.get(0), ddFrom = peakDay, ddTo = peakDay;
        for (int i = 0; i < nav.size(); i++) {
            double v = nav.get(i)[1];
            if (v > peak) { peak = v; peakDay = navDays.get(i); }
            double dd = 1 - v / peak;
            if (dd > maxDd) { maxDd = dd; ddFrom = peakDay; ddTo = navDays.get(i); }
        }
        double years = ChronoUnit.DAYS.between(start, navDays.get(navDays.size() - 1)) / 365.25;
        double cagr = Math.pow(last / first, 1 / years) - 1;
        var trades = jdbc.queryForMap("SELECT count(*) FILTER (WHERE e.event_type IN ('SELL','PARTIAL_SELL')) AS sells, count(*) FILTER (WHERE e.event_type = 'BUY') AS buys "
                + "FROM swing.sim_position_event e JOIN swing.sim_position p USING (position_id) JOIN swing.symbol_config c ON c.security_id = p.security_id WHERE c.security_type = 'EQUITY'");
        var costs = jdbc.queryForMap("SELECT COALESCE(sum(x.charges_total), 0) AS charges, COALESCE(sum(abs(x.fill_price - x.reference_price) * x.quantity), 0) AS slip FROM swing.sim_trade_execution x JOIN swing.sim_trade_order o USING (order_id) JOIN swing.symbol_config c ON c.security_id = o.security_id WHERE c.security_type = 'EQUITY'");
        var blocked = jdbc.queryForObject("SELECT count(*) FROM swing.corporate_actions WHERE action_status = 'NEEDS_REVIEW'", Integer.class);
        var byStatus = jdbc.queryForList("SELECT action_type || ' ' || action_status AS k, count(*) AS n FROM swing.corporate_actions GROUP BY 1 ORDER BY 1");
        var years2 = new StringBuilder();
        for (int y = start.getYear(); y <= navDays.get(navDays.size() - 1).getYear(); y++) {
            final int yy = y;
            double a = 0, b = 0; boolean seen = false;
            for (int i = 0; i < nav.size(); i++) if (navDays.get(i).getYear() == yy) { if (!seen) { a = i == 0 ? first : nav.get(i - 1)[1]; seen = true; } b = nav.get(i)[1]; }
            if (seen) years2.append(yy).append(String.format(" %+.0f%% | ", (b / a - 1) * 100));
        }
        Path out = Path.of(System.getProperty("swing.replay.out"));
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out))) {
            w.println("# Full-system replay of the production nightly steps on the raw NSE history. Window " + start + " .. " + navDays.get(navDays.size() - 1) + ", warm-up from " + from + ", Rs " + capital + " start.");
            w.printf("End value Rs %,.0f, CAGR %.1f%%, maximum drawdown %.1f%% (%s -> %s)%n", last, cagr * 100, maxDd * 100, ddFrom, ddTo);
            w.println("Calendar years: " + years2);
            w.println("Stock sells (full and partial) " + trades.get("sells") + ", stock buys " + trades.get("buys") + ", stock charges Rs " + costs.get("charges") + ", stock slippage Rs " + String.format("%.0f", ((Number) costs.get("slip")).doubleValue()));
            w.println("Corporate actions by outcome: " + byStatus);
            w.println("Reviews raised for the owner " + reviews + " (resolved with the research factor " + resolved + ", rejected " + rejected + "), still open at the end " + blocked + ", rights entitlements sold " + soldRights);
            w.println("Research baseline (S9, rights-adjusted, same window, Rs 1 lakh): CAGR 46.0%, max drawdown 30.8%, end Rs 21,15,777, 151 stock sells.");
            w.println("Corporate-action feed: splits and bonuses of the research data are injected on their ex-date (the history database holds no NSE announcements for them); rights, demergers and mergers go through the production rules.");
            w.println("Differences by design: production buys after 10:00 at the day's average price instead of the open, never more than 10% per stock, minimum 3% and Rs 5,000, 100% of sale proceeds usable the same day (confirmed for Kotak Neo), and signals are executed the day after.");
        }
        System.out.println("REPLAY done in " + (System.currentTimeMillis() - t0) / 1000 + "s, report " + out);
    }
}
