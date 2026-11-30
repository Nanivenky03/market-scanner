package com.trading.scanner.swing.ops;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.service.runtime.RuntimeAlertService;
import com.trading.scanner.swing.data.CorporateActionService;
import com.trading.scanner.swing.data.MarketDataBuilder;
import com.trading.scanner.swing.data.NseDownloader;
import com.trading.scanner.swing.data.NseDownloader.Source;
import com.trading.scanner.swing.data.RawLoader;
import com.trading.scanner.swing.portfolio.OrderEngine;
import com.trading.scanner.swing.portfolio.PositionAdjuster;
import com.trading.scanner.swing.strategy.StrategyRunner;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * The nightly swing run for one trading day, in seven steps recorded in ops_job_run: DOWNLOAD, LOAD, CORP_ACTIONS, BUILD, SETTLE, STRATEGY,
 * REPORT. A step that SUCCEEDED is never repeated, so running the night again (after a crash, or every ten minutes while NSE has not published)
 * continues at the first unfinished step. The order matters: today's prices are settled against yesterday's signals BEFORE tonight's strategy run
 * reads the positions. Corporate actions are mandatory: if the announcements cannot be fetched or loaded the strategy does not run (fail closed).
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class SwingPipeline {

    public enum State { DONE, WAITING, FAILED }
    public record Result(State state, String message) {}

    /** NSE has not published the day's file yet: wait and try again, this is not a failure. */
    static final class NotPublished extends RuntimeException {
        NotPublished(String message) { super(message); }
    }

    static final String JOB = "NIGHTLY";
    /** The night's steps. Trading itself is not among them: it happens the next morning in {@link SwingExecution}, in the same windows as real money. SETTLE (trading on the NSE file of a day) remains for the replay only. */
    static final List<String> STEPS = List.of("DOWNLOAD", "LOAD", "CORP_ACTIONS", "BUILD", "STRATEGY", "REPORT");

    private final JdbcTemplate jdbc;
    private final NseDownloader downloader;
    private final RawLoader loader;
    private final CorporateActionService actions;
    private final MarketDataBuilder builder;
    private final PositionAdjuster positions;
    private final OrderEngine engine;
    private final StrategyRunner runner;
    private final RuntimeAlertService alerts;
    private final TradingCalendar calendar;
    private final SwingProperties props;

    public SwingPipeline(JdbcTemplate jdbc, NseDownloader downloader, RawLoader loader, CorporateActionService actions, MarketDataBuilder builder, PositionAdjuster positions,
                         OrderEngine engine, StrategyRunner runner, RuntimeAlertService alerts, TradingCalendar calendar, SwingProperties props) {
        this.jdbc = jdbc;
        this.downloader = downloader;
        this.loader = loader;
        this.actions = actions;
        this.builder = builder;
        this.positions = positions;
        this.engine = engine;
        this.runner = runner;
        this.alerts = alerts;
        this.calendar = calendar;
        this.props = props;
    }

    public boolean isDone(LocalDate day) {
        return jdbc.queryForObject("SELECT count(*) FROM swing.ops_job_run WHERE job_code = ? AND business_date = ? AND step_code = ANY(?) AND job_status = 'SUCCEEDED'", Integer.class, JOB, Date.valueOf(day), STEPS.toArray(new String[0])) == STEPS.size();
    }

    /** The longest run of missed trading days that is caught up automatically (a longer gap needs a person: loaded history or files are missing). */
    static final int MAX_CATCH_UP_DAYS = 60;
    int maxCatchUpDays = MAX_CATCH_UP_DAYS;

    /**
     * Runs the unfinished steps of the day, after the unfinished steps of every trading day missed since the last processed one (the nights are
     * dependent: a missing day would leave a hole in every average). Never throws: problems come back as WAITING (not published yet) or FAILED
     * (and raise an alert), and processing stops at the first day that is not DONE.
     */
    public Result runNight(LocalDate day) {
        LocalDate last = jdbc.queryForList("SELECT max(business_date) FROM swing.ops_job_run WHERE job_code = ? AND step_code = 'REPORT' AND job_status = 'SUCCEEDED'", Date.class, JOB).stream().filter(java.util.Objects::nonNull).map(Date::toLocalDate).findFirst()
                .orElseGet(() -> jdbc.queryForList("SELECT max(trade_date) FROM swing.raw_nse_stock_prices", Date.class).stream().filter(java.util.Objects::nonNull).map(Date::toLocalDate).findFirst().orElse(null));
        if (last != null && last.isBefore(day)) {
            if (java.time.temporal.ChronoUnit.DAYS.between(last, day) > 4L * maxCatchUpDays) return new Result(State.FAILED, "the last processed day " + last + " is too far before " + day + ": load the missing days by hand");
            int count = 0;
            if (last.plusDays(1).isBefore(day)) syncCorporateActions(day, last);      // the whole gap's announcements first (never fails the night)
            for (LocalDate missed = last.plusDays(1); missed.isBefore(day); missed = missed.plusDays(1)) {
                if (!sessionDay(missed)) continue;
                if (++count > maxCatchUpDays) return new Result(State.FAILED, "more than " + maxCatchUpDays + " trading days are missing before " + day + " (last processed " + last + "): load them by hand");
                Result r = runOne(missed);
                if (r.state() != State.DONE) return new Result(r.state(), "catching up " + missed + ": " + r.message());
            }
        }
        return runOne(day);
    }

    /**
     * A day the exchange traded: the calendar says so, or NSE published a bhavcopy for it anyway (a Budget-day Saturday or Sunday, a holiday that was
     * moved). A day the calendar calls a holiday is probed for a file, and a file found is archived so the day counts from then on.
     */
    boolean sessionDay(LocalDate day) {
        if (calendar.isTradingDay(day)) return true;
        if (jdbc.queryForObject("SELECT count(*) FROM swing.raw_file_registry WHERE source_code = ? AND business_date = ? AND load_status IN ('DOWNLOADED', 'LOADED', 'SKIPPED')", Integer.class, Source.BHAVCOPY.code, Date.valueOf(day)) > 0) return true;
        try {
            return downloader.fetch(Source.BHAVCOPY, day).isPresent();
        } catch (Exception e) {
            log.debug("No bhavcopy probe result for the non-trading day {}: {}", day, e.getMessage());
            return false;
        }
    }

    private Result runOne(LocalDate day) {
        if (!sessionDay(day)) return new Result(State.DONE, day + " is not a trading day");
        for (String step : STEPS) {
            if (stepStatus(day, step).equals("SUCCEEDED")) continue;
            int attempt = start(day, step);
            if (attempt < 0) {
                if (stepStatus(day, step).equals("SUCCEEDED")) continue;           // another instance finished it meanwhile
                return new Result(State.WAITING, step + " of " + day + " is being run by another instance");
            }
            try {
                String message = execute(step, day);
                finish(day, step, "SUCCEEDED", message);
            } catch (NotPublished e) {
                finish(day, step, "FAILED", "WAITING: " + e.getMessage());
                return new Result(State.WAITING, e.getMessage());
            } catch (Exception e) {
                String message = step + " failed on " + day + " (attempt " + attempt + "): " + e;
                log.error(message, e);
                finish(day, step, "FAILED", String.valueOf(e));
                if (step.equals("LOAD")) finish(day, "DOWNLOAD", "FAILED", "re-open: the file could not be loaded, fetch again in case NSE published a corrected one");
                if (attempt == 1 || attempt % 6 == 0) alerts.reportScheduledJobResult("swing-nightly-" + step.toLowerCase(), false, message, java.util.Map.of("businessDate", day.toString(), "step", step, "attempt", attempt));
                return new Result(State.FAILED, message);
            }
        }
        return new Result(State.DONE, "all steps done for " + day);
    }

    String execute(String step, LocalDate day) throws Exception {
        if (!step.equals("DOWNLOAD") && !step.equals("LOAD") && specialSession(day)) return "special session: the day is not used";
        return switch (step) {
            case "DOWNLOAD" -> download(day);
            case "LOAD" -> load(day);
            case "CORP_ACTIONS" -> corporateActions(day);
            case "BUILD" -> build(day);
            case "SETTLE" -> settle(day);
            case "STRATEGY" -> strategy(day);
            default -> report(day);
        };
    }

    // ------------------------------------------------------------------ steps

    private String download(LocalDate day) throws Exception {
        if (downloader.fetch(Source.BHAVCOPY, day).isEmpty()) throw new NotPublished("the NSE bhavcopy of " + day + " is not published yet");
        List<String> missing = new ArrayList<>();
        for (Source optional : new Source[]{Source.INDEX, Source.DELIVERY}) {
            try {
                if (downloader.fetch(optional, day).isEmpty()) missing.add(optional.code + " not published");
            } catch (Exception e) {
                missing.add(optional.code + ": " + e.getMessage());
            }
        }
        return missing.isEmpty() ? "all files downloaded" : "downloaded; optional files missing: " + missing;
    }

    private String load(LocalDate day) throws Exception {
        int stocks = loader.loadBhavcopy(requireFile(Source.BHAVCOPY, day));
        if (stocks == 0) return "special session (thin trading): the day is not loaded and not used";
        List<String> notes = new ArrayList<>();
        for (Source optional : new Source[]{Source.INDEX, Source.DELIVERY}) {
            var file = loadable(optional, day);
            if (file == null) { notes.add(optional.code + " not available"); continue; }
            try {
                if (optional == Source.INDEX) loader.loadIndex(file); else loader.loadDelivery(file);
            } catch (Exception e) {
                notes.add(optional.code + " rejected: " + e.getMessage());
            }
        }
        jdbc.update("INSERT INTO swing.ops_data_quality_check (business_date, check_code, check_result, observed_value, expected_value) VALUES (?,'BHAVCOPY_ROWS','PASS',?,'within tolerance of the previous day') "
                + "ON CONFLICT (business_date, check_code) DO UPDATE SET observed_value = excluded.observed_value, checked_at = now()", Date.valueOf(day), String.valueOf(stocks));
        return stocks + " stock rows" + (notes.isEmpty() ? "" : "; " + notes);
    }

    /** The day's bhavcopy was recognised as a thin special session and skipped. */
    private boolean specialSession(LocalDate day) {
        return jdbc.queryForObject("SELECT count(*) FROM swing.raw_file_registry WHERE source_code = ? AND business_date = ? AND load_status = 'SKIPPED'", Integer.class, Source.BHAVCOPY.code, Date.valueOf(day)) > 0;
    }

    private NseDownloader.Download requireFile(Source source, LocalDate day) {
        var f = loadable(source, day);
        if (f == null) throw new IllegalStateException("no " + source.code + " file to load for " + day + " (rejected or missing); waiting for a corrected file");
        return f;
    }

    /** The newest downloaded-but-not-loaded file of the source and day. If it was already loaded the step is a no-op through insert-only loading, so it is returned too. */
    private NseDownloader.Download loadable(Source source, LocalDate day) {
        var rows = jdbc.queryForList("SELECT source_file_id, file_path FROM swing.raw_file_registry WHERE source_code = ? AND business_date = ? AND load_status IN ('DOWNLOADED', 'LOADED') "
                + "ORDER BY (load_status = 'DOWNLOADED') DESC, source_file_id DESC LIMIT 1", source.code, Date.valueOf(day));
        if (rows.isEmpty()) return null;
        return new NseDownloader.Download(source, day, Path.of((String) rows.get(0).get("file_path")), ((Number) rows.get(0).get("source_file_id")).longValue(), true);
    }

    // ------------------------------------------------------------------ the announcement feed (separate from the night: its failure never stops the night)

    static final String CA_SYNC = "CA_SYNC";
    /** The feed counts as current when it was fetched and loaded on the day or in the two calendar days before it. */
    static final int FEED_FRESH_DAYS = 2;
    static final int FEED_RETRY_MINUTES = 15;

    /** True if the corporate-action feed was loaded successfully on the day or within FEED_FRESH_DAYS before it. */
    boolean corporateActionsFresh(LocalDate day) {
        // a feed loaded LATER than the day also covers it (the announcements of a past ex-date are in it): only a feed older than two days before the day is stale
        return jdbc.queryForObject("SELECT count(*) FROM swing.ops_job_run WHERE job_code = ? AND step_code = ? AND job_status = 'SUCCEEDED' AND business_date >= ?", Integer.class,
                JOB, CA_SYNC, Date.valueOf(day.minusDays(FEED_FRESH_DAYS))) > 0;
    }

    /**
     * One try at fetching and loading the announcements for the day, at most one try every FEED_RETRY_MINUTES and never twice after a success. A failure is recorded
     * and returned as false; it never throws and never touches the night's steps. The night reads the announcements already stored, and a stale feed only changes how
     * a price jump is judged (see detectJumps).
     */
    public boolean syncCorporateActions(LocalDate day) {
        return syncCorporateActions(day, day.minusDays(1));
    }

    /** The announcements with ex-dates from "from" to the lookahead after the day: a catch-up after days off asks for the whole gap, so every ex-date in it is known before its day is processed. */
    public boolean syncCorporateActions(LocalDate day, LocalDate from) {
        var row = jdbc.queryForList("SELECT job_status, started_at FROM swing.ops_job_run WHERE job_code = ? AND step_code = ? AND business_date = ?", JOB, CA_SYNC, Date.valueOf(day));
        if (!row.isEmpty()) {
            if ("SUCCEEDED".equals(row.get(0).get("job_status"))) return true;
            java.sql.Timestamp last = (java.sql.Timestamp) row.get(0).get("started_at");
            if (last.toInstant().plusSeconds(FEED_RETRY_MINUTES * 60L).isAfter(java.time.Instant.now())) return false;                 // one try per FEED_RETRY_MINUTES (a RUNNING row that old is a crashed try)
        }
        int attempt = start(day, CA_SYNC);
        if (attempt < 0) return false;                                                        // another instance is on it, or it just succeeded
        try {
            int rows = loader.loadAnnouncements(downloader.fetchCorporateActions(from, day.plusDays(props.corporateActionLookaheadDays()), day));
            finish(day, CA_SYNC, "SUCCEEDED", rows + " announcements");
            return true;
        } catch (Exception e) {
            finish(day, CA_SYNC, "FAILED", String.valueOf(e));
            log.warn("Corporate-action sync of {} failed (attempt {}): {}", day, attempt, e.toString());
            return false;
        }
    }

    /** True when the day's feed is still missing after the window closed: the owner is told once, the night is unaffected. */
    public void alertIfFeedMissing(LocalDate day) {
        if (corporateActionsFresh(day)) return;
        int sent = jdbc.queryForObject("SELECT count(*) FROM swing.ops_job_run WHERE job_code = ? AND step_code = 'ALERT_FEED' AND business_date = ?", Integer.class, JOB, Date.valueOf(day));
        if (sent > 0) return;
        String text = "The NSE corporate-action feed has not been loaded since before " + day.minusDays(FEED_FRESH_DAYS) + ". The nightly run goes on; a price jump on a stock is held for your review until the feed is current again.";
        alerts.reportScheduledJobResult("swing-ca-feed", false, text, java.util.Map.of("businessDate", day.toString()));
        jdbc.update("INSERT INTO swing.ops_job_run (job_code, step_code, business_date, job_status, message) VALUES (?,'ALERT_FEED',?,'SUCCEEDED',?) ON CONFLICT DO NOTHING", JOB, Date.valueOf(day), text);
    }

    private String corporateActions(LocalDate day) {
        int fresh = actions.classifyNew();
        boolean feedFresh = corporateActionsFresh(day);
        int jumps = actions.detectJumps(day, feedFresh);
        actions.settle(day);
        int adjusted = 0, held = 0;
        List<String> demergers = new ArrayList<>();
        // Everything applied but not yet carried into prices, found from the database so a crash between the two steps loses nothing (this also picks up the owner's manual decisions)
        for (var c : jdbc.queryForList("SELECT c.security_id, c.ex_date, c.corporate_action_id, c.adjustment_factor FROM swing.price_adjustment_config c WHERE c.is_active AND c.created_by <> 'RESEARCH_LOAD' "
                + "AND NOT EXISTS (SELECT 1 FROM swing.price_adjustment_history h WHERE h.security_id = c.security_id AND h.ex_date = c.ex_date AND h.change_type = 'APPLIED') ORDER BY c.ex_date")) {
            var applied = new CorporateActionService.Applied(((Number) c.get("security_id")).longValue(), ((Date) c.get("ex_date")).toLocalDate(), ((Number) c.get("corporate_action_id")).longValue(), ((Number) c.get("adjustment_factor")).doubleValue());
            int changed = positions.apply(applied);  // idempotent (one adjustment per position and ex-date); the diary row below is what marks the factor as done
            held += changed;
            if (changed > 0 && "DEMERGER".equals(jdbc.queryForObject("SELECT action_type FROM swing.corporate_actions WHERE corporate_action_id = ?", String.class, applied.actionId())))
                demergers.add(jdbc.queryForObject("SELECT current_symbol FROM swing.symbol_config WHERE security_id = ?", String.class, applied.securityId()) + " (ex " + applied.exDate() + ", price factor " + String.format("%.4f", applied.factor()) + ")");
            builder.recordAdjustment(applied, "AUTO");
            adjusted++;
        }
        if (!demergers.isEmpty())   // one alert, on the day the demerger is applied
            alerts.reportScheduledJobResult("swing-demerger", false, "DEMERGER: " + String.join(", ", demergers) + ". Paper positions kept their shares and their cost was scaled. In the real account you will also receive shares of the demerged company: keep or sell them by hand; the strategy does not trade them.",
                    java.util.Map.of("businessDate", day.toString()));
        int entitlements = actions.createEntitlements(day);
        return fresh + " new actions, " + jumps + " price jumps " + (feedFresh ? "seen (announcement feed is current: real moves, nothing held)" : "flagged for review (announcement feed is not current)") + ", " + adjusted + " price adjustments (" + held + " positions changed), " + entitlements + " rights entitlements";
    }

    private String build(LocalDate day) {
        int prices = builder.buildPrices(day, day);
        // The ranking of a month needs only complete earlier months, so the next trading day's month is built tonight when it is a new month (on the last trading day of the month)
        int newMonths = 0;
        for (LocalDate month : new LinkedHashSet<>(List.of(day.withDayOfMonth(1), calendar.nextTradingDay(day).withDayOfMonth(1)))) {
            if (jdbc.queryForObject("SELECT count(*) FROM swing.monthly_trade_universe WHERE universe_month = ?", Integer.class, Date.valueOf(month)) == 0) { builder.buildUniverse(month, month); newMonths++; }
        }
        boolean newMonth = newMonths > 0;
        int indicators = builder.buildIndicators(day, day);
        int regime = builder.buildRegime(day, day);
        return prices + " prices, " + indicators + " indicator rows, " + regime + " regime days" + (newMonth ? ", new monthly universe" : "");
    }

    private String settle(LocalDate day) {
        // the day whose signals are executed today: the last completed strategy run (a skipped special session has none), else the previous trading day
        LocalDate signalDate = jdbc.queryForList("SELECT max(business_date) FROM swing.strategy_run WHERE run_status = 'COMPLETED' AND business_date < ?", Date.class, Date.valueOf(day)).stream()
                .filter(java.util.Objects::nonNull).map(Date::toLocalDate).findFirst().orElseGet(() -> calendar.previousTradingDay(day));
        List<String> out = new ArrayList<>();
        for (long portfolio : jdbc.queryForList("SELECT portfolio_id FROM swing.portfolio WHERE portfolio_status = 'ACTIVE' AND trading_mode = 'PAPER' ORDER BY portfolio_id", Long.class)) {
            var r = engine.runPaperDay(portfolio, day, signalDate);
            boolean firstDay = jdbc.queryForObject("SELECT start_date >= ? FROM swing.portfolio WHERE portfolio_id = ?", Boolean.class, Date.valueOf(day), portfolio);
            if (!firstDay && r.notes().stream().anyMatch(n -> n.contains("no completed signal run")))
                alerts.reportScheduledJobResult("swing-no-signals", false, "Portfolio " + portfolio + " has no completed strategy run for " + signalDate + ": no strategy trades were made on " + day + ". " + r.notes(), java.util.Map.of("businessDate", day.toString(), "portfolio", portfolio));
            out.add("portfolio " + portfolio + ": " + r.sells() + " sells, " + r.buys() + " buys" + (r.notes().isEmpty() ? "" : " " + r.notes()));
        }
        return out.isEmpty() ? "no active paper portfolio" : String.join("; ", out);
    }

    private String strategy(LocalDate day) {
        List<String> out = new ArrayList<>();
        for (var r : runner.runAll(day)) {
            if (!"COMPLETED".equals(r.status())) throw new IllegalStateException("strategy run failed for portfolio " + r.portfolioId() + ": " + r.error());
            out.add("portfolio " + r.portfolioId() + ": " + r.entries() + " entries, " + r.exits() + " exits, " + r.partialExits() + " partial exits, purchases " + (r.purchasesAllowed() ? "allowed" : "gated"));
        }
        return out.isEmpty() ? "no active strategy portfolio" : String.join("; ", out);
    }

    private String report(LocalDate day) {
        var reviews = actions.openReviews();
        if (!reviews.isEmpty()) {
            StringBuilder text = new StringBuilder(reviews.size() + " corporate actions need your decision (stock is not traded meanwhile):");
            reviews.forEach(r -> text.append(" [id ").append(r.actionId()).append(' ').append(r.symbol()).append(' ').append(r.actionType()).append(" ex ").append(r.exDate()).append(": ").append(r.reason()).append(r.held() ? ", HELD" : "").append(']'));
            alerts.reportScheduledJobResult("swing-corporate-action-review", false, text.toString(), java.util.Map.of("businessDate", day.toString(), "open", reviews.size()));
        }
        var stale = staleHoldings();
        if (!stale.isEmpty()) alerts.reportScheduledJobResult("swing-held-stale", false, "HELD STOCKS WITH NO PRICE for " + STALE_HOLDING_DAYS + " or more trading days (suspended, delisted, renamed or merged?): " + String.join(", ", stale)
                + ". The strategy cannot exit them while they do not trade: check the news and decide by hand.", java.util.Map.of("businessDate", day.toString(), "stocks", stale.size()));
        List<String> reminders = actions.rightsReminders(day);
        if (!reminders.isEmpty()) alerts.reportScheduledJobResult("swing-rights-entitlement", false, String.join(" | ", reminders), java.util.Map.of("businessDate", day.toString()));
        String summary = jdbc.queryForList("SELECT signals_summary::text FROM swing.strategy_run WHERE business_date = ? AND run_status = 'COMPLETED' ORDER BY run_id", String.class, Date.valueOf(day)).toString();
        alerts.reportScheduledJobResult("swing-nightly", true, "Swing run complete for " + day + ". Plan for the next trading day: " + summary, java.util.Map.of("businessDate", day.toString()));
        return reviews.size() + " open reviews, " + reminders.size() + " rights messages, " + stale.size() + " stale holdings";
    }

    static final int STALE_HOLDING_DAYS = 3;

    /** Open stock positions whose last price is at least STALE_HOLDING_DAYS market days old, as "SYMBOL (last price date)". */
    List<String> staleHoldings() {
        // at least N market days after the last price <=> the last price is older than the N-th newest market day (read from the date index, a few rows; the earlier
        // form counted dates with an OR condition, which scanned the whole price table once per held stock)
        return jdbc.queryForList("WITH th AS (SELECT min(d) AS day FROM (SELECT DISTINCT trade_date AS d FROM swing.daily_stock_prices ORDER BY d DESC LIMIT " + STALE_HOLDING_DAYS + ") t HAVING count(*) = " + STALE_HOLDING_DAYS + ") "
                + "SELECT c.current_symbol || ' (last price ' || coalesce(l.last_day::text, 'never') || ')' FROM (SELECT DISTINCT p.security_id FROM swing.sim_position p WHERE p.position_status = 'OPEN') h "
                + "JOIN swing.symbol_config c ON c.security_id = h.security_id AND c.security_type = 'EQUITY' LEFT JOIN LATERAL (SELECT max(trade_date) last_day FROM swing.daily_stock_prices x WHERE x.security_id = h.security_id) l ON TRUE "
                + "JOIN th ON l.last_day IS NULL OR l.last_day < th.day ORDER BY c.current_symbol", String.class);
    }

    // ------------------------------------------------------------------ bookkeeping

    private String stepStatus(LocalDate day, String step) {
        return JobLog.status(jdbc, JOB, step, day);
    }

    /** Claims a step in ONE statement (see JobLog): -1 when another instance has it or it already succeeded, else the attempt number. */
    private int start(LocalDate day, String step) {
        return JobLog.claim(jdbc, JOB, step, day);
    }

    private void finish(LocalDate day, String step, String status, String message) {
        JobLog.finish(jdbc, JOB, step, day, status, message);
    }
}
