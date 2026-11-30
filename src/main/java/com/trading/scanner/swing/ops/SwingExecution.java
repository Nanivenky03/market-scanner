package com.trading.scanner.swing.ops;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.service.runtime.RuntimeAlertService;
import com.trading.scanner.swing.broker.Broker;
import com.trading.scanner.swing.broker.KotakBroker;
import com.trading.scanner.swing.broker.OrderExecutor;
import com.trading.scanner.swing.broker.PaperBroker;
import com.trading.scanner.swing.broker.QuoteSource;
import com.trading.scanner.swing.portfolio.OrderEngine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The trading day of the swing system, a workflow of five steps recorded in ops_job_run (job MORNING) and run in this order, each in its own time window:
 * PRE_MARKET (08:45) checks that the plan and the live prices are there; EXITS (09:17-10:00) sells; ENTRIES (10:00-11:00) buys, one parking-ETF sale paying for them
 * when cash is short; PARKING (11:00-12:00) puts the idle cash in the liquid ETF; CLOSE_DAY (from 12:00) expires what is left of the day's signals and reports.
 * Inside a step every order is sent through the portfolio's broker ONE AT A TIME and the next one starts when the broker has reported the final state of the last.
 * A paper portfolio trades against live quotes and order books exactly as a real one would; a LIVE portfolio goes through Kotak. A step whose window has passed
 * before it could start is SKIPPED with an alert (nothing is traded late: signals live one day). A finished step is never repeated, a crashed one is resumed.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class SwingExecution {

    static final String JOB = "MORNING";

    record Window(String step, LocalTime start, LocalTime end) {}

    static final List<Window> WINDOWS = List.of(
            new Window("PRE_MARKET", LocalTime.of(8, 45), LocalTime.of(9, 15)),
            new Window("EXITS", LocalTime.of(9, 17), LocalTime.of(10, 0)),
            new Window("ENTRIES", LocalTime.of(10, 0), LocalTime.of(11, 0)),
            new Window("PARKING", LocalTime.of(11, 0), LocalTime.of(12, 0)),
            new Window("CLOSE_DAY", LocalTime.of(12, 0), LocalTime.of(23, 59)));

    public record Result(boolean complete, String message) {}

    private final JdbcTemplate jdbc;
    private final OrderEngine engine;
    private final QuoteSource quotes;
    private final ObjectProvider<KotakBroker.KotakApi> kotak;
    private final RuntimeAlertService alerts;
    private final TradingCalendar calendar;
    private final TimeProvider time;
    private final OrderExecutor executor;

    @org.springframework.beans.factory.annotation.Autowired
    public SwingExecution(JdbcTemplate jdbc, OrderEngine engine, QuoteSource quotes, ObjectProvider<KotakBroker.KotakApi> kotak, RuntimeAlertService alerts, TradingCalendar calendar, TimeProvider time) {
        this(jdbc, engine, quotes, kotak, alerts, calendar, time, new OrderExecutor(OrderExecutor.Policy.live(), SwingExecution::sleep));
    }

    SwingExecution(JdbcTemplate jdbc, OrderEngine engine, QuoteSource quotes, ObjectProvider<KotakBroker.KotakApi> kotak, RuntimeAlertService alerts, TradingCalendar calendar, TimeProvider time, OrderExecutor executor) {
        this.jdbc = jdbc;
        this.engine = engine;
        this.quotes = quotes;
        this.kotak = kotak;
        this.alerts = alerts;
        this.calendar = calendar;
        this.time = time;
        this.executor = executor;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** True if every step of the day is finished (SUCCEEDED or SKIPPED). */
    public boolean isDone(LocalDate day) {
        return jdbc.queryForObject("SELECT count(*) FROM swing.ops_job_run WHERE job_code = ? AND business_date = ? AND job_status IN ('SUCCEEDED', 'SKIPPED') AND step_code = ANY(?)", Integer.class,
                JOB, Date.valueOf(day), WINDOWS.stream().map(Window::step).toArray(String[]::new)) == WINDOWS.size();
    }

    /** Runs what is due at this moment, in order; stops at the first step that is not yet due, is being run by another instance, or failed. Never throws. */
    public Result runDue(LocalDate day, LocalDateTime now) {
        for (Window w : WINDOWS) {
            String status = JobLog.status(jdbc, JOB, w.step(), day);
            if (status.equals("SUCCEEDED") || status.equals("SKIPPED")) continue;
            LocalTime t = now.toLocalTime();
            if (t.isBefore(w.start())) return new Result(false, w.step() + " is due at " + w.start());
            int attempt = JobLog.claim(jdbc, JOB, w.step(), day, 120);
            if (attempt < 0) return new Result(false, w.step() + " of " + day + " is being run by another instance");
            String blocked = w.step().equals("PRE_MARKET") || w.step().equals("CLOSE_DAY") ? null : tradingBlocked(day);
            if (blocked != null) {                                    // the books are not up to date: nothing is traded today, even if the night is finished later in the day
                JobLog.finish(jdbc, JOB, w.step(), day, "SKIPPED", "BLOCKED: " + blocked);
                alertBlockedOnce(day, blocked);
                continue;
            }
            if (!t.isBefore(w.end()) && !w.step().equals("CLOSE_DAY")) {
                String message = "the window " + w.start() + "-" + w.end() + " had passed before " + w.step() + " could start: nothing was traded";
                JobLog.finish(jdbc, JOB, w.step(), day, "SKIPPED", message);
                if (!w.step().equals("PRE_MARKET")) alerts.reportScheduledJobResult("swing-step-missed", false, message + " (" + day + ")", Map.of("businessDate", day.toString(), "step", w.step()));
                continue;
            }
            try {
                String message = runStep(w, day);
                JobLog.finish(jdbc, JOB, w.step(), day, "SUCCEEDED", message);
            } catch (Exception e) {
                String message = w.step() + " failed on " + day + " (attempt " + attempt + "): " + e;
                log.error(message, e);
                JobLog.finish(jdbc, JOB, w.step(), day, "FAILED", String.valueOf(e));
                if (attempt == 1 || attempt % 10 == 0) alerts.reportScheduledJobResult("swing-morning-" + w.step().toLowerCase(), false, message, Map.of("businessDate", day.toString(), "step", w.step(), "attempt", attempt));
                return new Result(false, message);
            }
        }
        return new Result(true, "all steps done for " + day);
    }

    /**
     * Trading needs the previous trading day's night to be complete (data loaded, corporate actions, indicators, the evening strategy run): until it is, and for the
     * rest of that day, nothing is traded, neither exits nor buys. Returns the reason, or null when trading may go on.
     */
    String tradingBlocked(LocalDate day) {
        LocalDate previous = calendar.previousTradingDay(day);
        int done = jdbc.queryForObject("SELECT count(*) FROM swing.ops_job_run WHERE job_code = 'NIGHTLY' AND business_date = ? AND job_status = 'SUCCEEDED' AND step_code = ANY(?)", Integer.class,
                Date.valueOf(previous), SwingPipeline.STEPS.toArray(new String[0]));
        if (done < SwingPipeline.STEPS.size()) return "the night of " + previous + " is not complete (" + done + " of " + SwingPipeline.STEPS.size() + " steps): the missed days are being caught up first";
        var earlier = jdbc.queryForList("SELECT message FROM swing.ops_job_run WHERE job_code = ? AND business_date = ? AND job_status = 'SKIPPED' AND message LIKE 'BLOCKED:%' ORDER BY job_run_id LIMIT 1", String.class, JOB, Date.valueOf(day));
        return earlier.isEmpty() ? null : earlier.get(0).substring("BLOCKED: ".length());
    }

    private void alertBlockedOnce(LocalDate day, String reason) {
        int sent = jdbc.queryForObject("SELECT count(*) FROM swing.ops_job_run WHERE job_code = ? AND step_code = 'ALERT_BLOCKED' AND business_date = ?", Integer.class, JOB, Date.valueOf(day));
        if (sent > 0) return;
        String text = "No trading on " + day + ": " + reason + ". Exits and buys wait for the next trading day.";
        alerts.reportScheduledJobResult("swing-trading-blocked", false, text, Map.of("businessDate", day.toString()));
        jdbc.update("INSERT INTO swing.ops_job_run (job_code, step_code, business_date, job_status, message) VALUES (?,'ALERT_BLOCKED',?,'SUCCEEDED',?) ON CONFLICT DO NOTHING", JOB, Date.valueOf(day), text);
    }

    /**
     * An order the owner places by hand from the screen, executed at once through the portfolio's broker (so it carries no broker commission) while the market is open.
     * Orders wait for no window and are not blocked by an incomplete night (the owner is deciding with his own eyes), but they need live prices.
     */
    public OrderEngine.ManualResult manualOrder(long portfolio, String symbol, String side, long quantity, Double limitPrice) {
        LocalDateTime now = time.nowDateTime();
        LocalDate day = now.toLocalDate();
        if (!calendar.isTradingDay(day) || now.toLocalTime().isBefore(LocalTime.of(9, 15)) || !now.toLocalTime().isBefore(LocalTime.of(15, 30)))
            throw new IllegalArgumentException("the market is closed now (orders can be placed on a trading day from 09:15 to 15:30)");
        OrderExecutor manual = new OrderExecutor(new OrderExecutor.Policy(0.01, 0.003, 5, 2, 2_000), SwingExecution::sleep);
        String mode = jdbc.queryForList("SELECT trading_mode FROM swing.portfolio WHERE portfolio_id = ?", String.class, portfolio).stream().findFirst().orElseThrow(() -> new IllegalArgumentException("unknown portfolio " + portfolio));
        Broker broker = "LIVE".equals(mode) ? new KotakBroker(kotak.getIfAvailable(KotakBroker.NotConnected::new), 90_000, 2_000, SwingExecution::sleep) : new PaperBroker(quotes, engine::slippage);
        return engine.manualOrder(portfolio, day, symbol == null ? "" : symbol.trim().toUpperCase(java.util.Locale.ROOT), side == null ? "" : side.trim().toUpperCase(java.util.Locale.ROOT), quantity, limitPrice,
                engine.liveSession(day, broker, quotes, manual, () -> false));
    }

    private String runStep(Window w, LocalDate day) {
        LocalDate signalDate = signalDate(day);
        List<String> out = new ArrayList<>();
        if (w.step().equals("PRE_MARKET")) {
            String blocked = tradingBlocked(day);
            if (blocked != null) alertBlockedOnce(day, blocked);
            return preMarket(day, signalDate) + (blocked == null ? "" : "; BLOCKED: " + blocked);
        }
        for (long portfolio : portfolios()) {
            OrderEngine.Session session = session(portfolio, day, w);
            switch (w.step()) {
                case "EXITS" -> out.add(describe(portfolio, engine.exitStage(portfolio, day, signalDate, session)));
                case "ENTRIES" -> out.add(describe(portfolio, engine.entryStage(portfolio, day, signalDate, session)));
                case "PARKING" -> out.add(describe(portfolio, engine.parkStage(portfolio, day, session)));
                default -> engine.closeDay(portfolio, signalDate);
            }
        }
        if (w.step().equals("CLOSE_DAY")) return closeDay(day, out);
        return out.isEmpty() ? "no active portfolio" : String.join("; ", out);
    }

    private static String describe(long portfolio, OrderEngine.DayResult r) {
        return "portfolio " + portfolio + ": " + r.sells() + " sells, " + r.buys() + " buys, " + r.parkOrders() + " parking orders" + (r.notes().isEmpty() ? "" : " " + r.notes());
    }

    private List<Long> portfolios() {
        return jdbc.queryForList("SELECT portfolio_id FROM swing.portfolio WHERE portfolio_status = 'ACTIVE' ORDER BY portfolio_id", Long.class);
    }

    /** The evening run whose signals are traded today: the last completed strategy run before the day (a skipped session has none), else the previous trading day. */
    LocalDate signalDate(LocalDate day) {
        return jdbc.queryForList("SELECT max(business_date) FROM swing.strategy_run WHERE run_status = 'COMPLETED' AND business_date < ?", Date.class, Date.valueOf(day)).stream()
                .filter(java.util.Objects::nonNull).map(Date::toLocalDate).findFirst().orElseGet(() -> calendar.previousTradingDay(day));
    }

    /** Paper portfolios trade against the live order book, LIVE ones through Kotak; the window of the step ends the stage's retries. */
    private OrderEngine.Session session(long portfolio, LocalDate day, Window w) {
        String mode = jdbc.queryForObject("SELECT trading_mode FROM swing.portfolio WHERE portfolio_id = ?", String.class, portfolio);
        Broker broker = "LIVE".equals(mode) ? new KotakBroker(kotak.getIfAvailable(KotakBroker.NotConnected::new), 90_000, 2_000, SwingExecution::sleep) : new PaperBroker(quotes, engine::slippage);
        return engine.liveSession(day, broker, quotes, executor, () -> !time.nowDateTime().toLocalTime().isBefore(w.end()) && !w.step().equals("CLOSE_DAY"));
    }

    /** Before the market: the plan must exist (a completed strategy run for the last session) and live prices must be readable; neither stops anything, both alert. */
    private String preMarket(LocalDate day, LocalDate signalDate) {
        List<String> out = new ArrayList<>();
        for (long portfolio : portfolios()) {
            var run = jdbc.queryForList("SELECT run_id FROM swing.strategy_run WHERE portfolio_id = ? AND business_date = ? AND run_status = 'COMPLETED'", Long.class, portfolio, Date.valueOf(signalDate));
            boolean firstDay = jdbc.queryForObject("SELECT start_date >= ? FROM swing.portfolio WHERE portfolio_id = ?", Boolean.class, Date.valueOf(day), portfolio);
            if (run.isEmpty()) {
                out.add("portfolio " + portfolio + ": no completed strategy run for " + signalDate);
                if (!firstDay) alerts.reportScheduledJobResult("swing-no-signals", false, "Portfolio " + portfolio + " has no completed strategy run for " + signalDate + ": no strategy trades will be made on " + day + " (manual exits still are).", Map.of("businessDate", day.toString(), "portfolio", portfolio));
                continue;
            }
            var plan = jdbc.queryForList("SELECT signal_type || ' ' || count(*) FROM swing.strategy_signal WHERE run_id = ? AND signal_status = 'PLANNED' GROUP BY signal_type ORDER BY 1", String.class, run.get(0));
            out.add("portfolio " + portfolio + ": plan from " + signalDate + ": " + (plan.isEmpty() ? "nothing to do" : String.join(", ", plan)));
            if ("LIVE".equals(jdbc.queryForObject("SELECT trading_mode FROM swing.portfolio WHERE portfolio_id = ?", String.class, portfolio))) {
                var credits = engine.reconcileCredits(portfolio, new KotakBroker(kotak.getIfAvailable(KotakBroker.NotConnected::new), 90_000, 2_000, SwingExecution::sleep), day);
                if (!credits.isEmpty()) {
                    out.add(String.join("; ", credits));
                    alerts.reportScheduledJobResult("swing-share-credit", false, String.join("; ", credits), Map.of("businessDate", day.toString(), "portfolio", portfolio));
                }
            }
        }
        var parking = jdbc.queryForList("SELECT DISTINCT c.current_symbol FROM swing.portfolio p JOIN swing.symbol_config c ON c.security_id = p.parking_security_id WHERE p.portfolio_status = 'ACTIVE'", String.class);
        // every stock the day may trade: the planned entries and exits and everything held; a symbol the live feed cannot quote (unknown to the broker's instrument list, renamed) is found now, not at 09:17
        var needed = new java.util.LinkedHashSet<String>(parking);
        needed.addAll(jdbc.queryForList("SELECT DISTINCT c.current_symbol FROM swing.strategy_signal s JOIN swing.strategy_run r USING (run_id) JOIN swing.symbol_config c ON c.security_id = s.security_id WHERE r.business_date = ? AND r.run_status = 'COMPLETED' AND s.signal_status = 'PLANNED'", String.class, Date.valueOf(signalDate)));
        needed.addAll(jdbc.queryForList("SELECT DISTINCT c.current_symbol FROM swing.sim_position p JOIN swing.symbol_config c USING (security_id) WHERE p.position_status = 'OPEN'", String.class));
        if (!needed.isEmpty() && !quotes.quotes(needed).isEmpty()) {
            var got = quotes.quotes(needed).keySet();
            var missing = needed.stream().filter(x -> !got.contains(x)).sorted().toList();
            if (!missing.isEmpty()) {
                out.add("no live quote for " + missing);
                alerts.reportScheduledJobResult("swing-quotes", false, "No live quote could be read before the market opened for " + missing + " (planned or held): they cannot be priced or traded until the broker's instrument list knows them.", Map.of("businessDate", day.toString()));
            }
        }
        if (!parking.isEmpty() && quotes.quotes(parking).isEmpty()) {
            out.add("no live quotes");
            alerts.reportScheduledJobResult("swing-quotes", false, "No live quote could be read for " + parking + " before the market opened: swing orders cannot be priced. Check the Angel One session.", Map.of("businessDate", day.toString()));
        }
        return out.isEmpty() ? "no active portfolio" : String.join("; ", out);
    }

    /** The day's trading in one message: what each stage did, and every note (partial fills, refusals, skipped stocks). */
    private String closeDay(LocalDate day, List<String> unused) {
        List<String> parts = new ArrayList<>();
        boolean quiet = true;
        for (String step : List.of("EXITS", "ENTRIES", "PARKING")) {
            String m = JobLog.message(jdbc, JOB, step, day);
            parts.add(step + ": " + (m.isEmpty() ? "skipped" : m));
            if (m.contains("[") || m.isEmpty()) quiet = false;
        }
        String text = "Swing trading of " + day + ". " + String.join(" | ", parts);
        alerts.reportScheduledJobResult("swing-morning", quiet, text, Map.of("businessDate", day.toString()));
        return text;
    }
}
