package com.trading.scanner.swing.ops;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.service.runtime.RuntimeAlertService;
import com.trading.scanner.service.backup.DatabaseBackupService;
import com.trading.scanner.swing.data.NseDownloader;
import lombok.extern.slf4j.Slf4j;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Drives the nightly pipeline on its own timetable, separate from the intraday jobs. Every five minutes it asks which trading day, if any, is
 * still to be processed: the evening of a trading day from the first attempt time (18:30), the small hours up to the last attempt (00:30), and a
 * morning catch-up (07:30-08:45) for the previous trading day. A finished day costs one query. Two critical alerts exist: one if the night is
 * not complete at the last attempt, one if it is still not complete after the catch-up (no new trades are planned for that day). A weekly job
 * purges old archive files and old job records.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class SwingScheduler {

    private final SwingPipeline pipeline;
    private final TradingCalendar calendar;
    private final SwingProperties props;
    private final JdbcTemplate jdbc;
    private final RuntimeAlertService alerts;
    private final NseDownloader downloader;
    private final TimeProvider time;
    private final DatabaseBackupService backups;
    private final SwingExecution execution;
    private final SwingReportMailer mailer;
    private final SwingHeartbeat heartbeat;
    private final ReentrantLock running = new ReentrantLock();
    /** The swing jobs run on their own thread so a long night can never hold up the shared scheduler threads of the intraday application (the catch-up window overlaps its pre-market jobs). */
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "swing-worker"); t.setDaemon(true); return t; });

    public SwingScheduler(SwingPipeline pipeline, TradingCalendar calendar, SwingProperties props, JdbcTemplate jdbc, RuntimeAlertService alerts, NseDownloader downloader, TimeProvider time, DatabaseBackupService backups, SwingExecution execution, SwingReportMailer mailer, SwingHeartbeat heartbeat) {
        this.pipeline = pipeline;
        this.calendar = calendar;
        this.props = props;
        this.jdbc = jdbc;
        this.alerts = alerts;
        this.downloader = downloader;
        this.time = time;
        this.backups = backups;
        this.execution = execution;
        this.mailer = mailer;
        this.heartbeat = heartbeat;
    }

    @Scheduled(cron = "0 */5 * * * *", zone = "Asia/Kolkata")
    public void tick() {
        if (running.isLocked()) return;                       // the previous pass is still working: do not queue another
        LocalDateTime now = time.nowDateTime();
        worker.execute(() -> tick(now));
    }

    /** Every minute from 08:00 to 19:59 on weekdays: the trading day's steps are due at their own times (see SwingExecution). */
    @Scheduled(cron = "0 * 8-19 * * MON-FRI", zone = "Asia/Kolkata")
    public void morningTick() {
        if (running.isLocked()) return;
        LocalDateTime now = time.nowDateTime();
        worker.execute(() -> morning(now));
    }

    /** One pass of the trading day at the given moment. Never throws. */
    void morning(LocalDateTime now) {
        if (!running.tryLock()) return;
        try {
            LocalDate today = now.toLocalDate();
            if (!calendar.isTradingDay(today) || execution.isDone(today)) return;
            var result = execution.runDue(today, now);
            if (result.complete()) log.info("Swing trading day {}: {}", today, result.message());
        } catch (Exception e) {
            log.error("Swing morning pass failed: {}", e.getMessage(), e);
        } finally {
            running.unlock();
        }
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    /** One pass at the given moment. Only one pass runs at a time; a pass that finds another running does nothing. */
    void tick(LocalDateTime now) {
        if (!running.tryLock()) return;
        try {
            LocalDate day = dayToProcess(now);
            if (day != null && !pipeline.isDone(day)) {
                var result = pipeline.runNight(day);
                log.info("Swing nightly {} for {}: {}", result.state(), day, result.message());
            }
            if (day != null) { mailOnce(day, now); backupOnce(day); }       // the newsletter first: the dump takes minutes
            LocalDate session = day != null ? day : unlistedSessionCandidate(now);
            if (day == null && session != null && !pipeline.isDone(session) && pipeline.sessionDay(session)) {      // a session on a day the calendar calls a holiday
                var result = pipeline.runNight(session);
                log.info("Swing nightly {} for the unlisted session day {}: {}", result.state(), session, result.message());
            }
            feedSync(now);
            heartbeatOnce(now);
            deadlineAlerts(now);
        } catch (Exception e) {
            log.error("Swing scheduler pass failed: {}", e.getMessage(), e);
        } finally {
            running.unlock();
        }
    }

    /** The announcement feed is tried every 15 minutes from 18:00 to 20:00 on the day being processed; after the window an alert says if it is still missing. Never throws. */
    private void feedSync(LocalDateTime now) {
        try {
            LocalTime t = now.toLocalTime();
            LocalDate today = now.toLocalDate();
            if (!calendar.isTradingDay(today)) return;
            if (!t.isBefore(CA_WINDOW_START) && t.isBefore(CA_WINDOW_END)) pipeline.syncCorporateActions(today);
            else if (!t.isBefore(CA_WINDOW_END)) pipeline.alertIfFeedMissing(today);
        } catch (Exception e) {
            log.warn("Corporate-action sync pass failed: {}", e.getMessage());
        }
    }

    /** The swing schema is dumped once after each finished night, to its own file (the intraday dump leaves the schema out). A failed dump is retried on the next pass and alerts once. */
    private void backupOnce(LocalDate day) {
        try {
            if (!pipeline.isDone(day) || jdbc.queryForObject("SELECT count(*) FROM swing.ops_job_run WHERE job_code = ? AND step_code = 'ALERT_BACKUP' AND business_date = ?", Integer.class, SwingPipeline.JOB, Date.valueOf(day)) > 0 || jdbc.queryForObject("SELECT count(*) FROM swing.ops_job_run WHERE job_code = ? AND step_code = 'BACKUP' AND business_date = ? AND job_status = 'SUCCEEDED'", Integer.class, SwingPipeline.JOB, Date.valueOf(day)) > 0) return;
            var result = backups.createSwingBackup("SWING_NIGHT_" + day);
            if (result.success()) {
                jdbc.update("INSERT INTO swing.ops_job_run (job_code, step_code, business_date, job_status, message) VALUES (?,'BACKUP',?,'SUCCEEDED',?) ON CONFLICT (job_code, step_code, business_date) DO UPDATE SET job_status = 'SUCCEEDED', message = excluded.message, finished_at = now()", SwingPipeline.JOB, Date.valueOf(day), result.message());
            } else {
                alertOnce(day, "ALERT_BACKUP", "The backup of the swing schema for " + day + " failed: " + result.message());
            }
        } catch (Exception e) {
            log.error("Swing backup pass failed: {}", e.getMessage(), e);
        }
    }

    /**
     * The daily "I am alive" ping to the outside monitor: once a day, on a trading day as soon as the night is mailed, on a closed day from 20:30. A missing ping is
     * the alarm (app or laptop down, night not finished, mail not sent). A failed ping is tried again on the next passes.
     */
    private void heartbeatOnce(LocalDateTime now) {
        try {
            LocalDate today = now.toLocalDate();
            boolean trading = calendar.isTradingDay(today);
            if (!trading && now.toLocalTime().isBefore(MAIL_TIME)) return;
            if (JobLog.status(jdbc, "HEARTBEAT", "PING", today).equals("SUCCEEDED")) return;
            if (trading && !JobLog.status(jdbc, SwingPipeline.JOB, "EMAIL", today).equals("SUCCEEDED")) return;
            if (JobLog.claim(jdbc, "HEARTBEAT", "PING", today) < 0) return;
            boolean ok = heartbeat.ping();
            JobLog.finish(jdbc, "HEARTBEAT", "PING", today, ok ? "SUCCEEDED" : "FAILED", ok ? (heartbeat.configured() ? "pinged" : "no monitor configured") : "the monitor did not answer");
        } catch (Exception e) {
            log.error("Swing heartbeat pass failed: {}", e.getMessage(), e);
        }
    }

    static final LocalTime MAIL_TIME = LocalTime.of(20, 30);
    static final int MAIL_MAX_ATTEMPTS = 12;

    /**
     * The daily summary mail and then the clean-up, the last two steps of the night, as soon as the night is done (no fixed hour: a night that finishes at 18:30 is mailed at 18:30, one that finishes after midnight at once). A failed mail is tried again on the next passes, up to MAIL_MAX_ATTEMPTS, and alerts on the first failure.
     */
    private void mailOnce(LocalDate day, LocalDateTime now) {
        try {
            if (!pipeline.isDone(day)) return;
            String job = SwingPipeline.JOB;
            if (!JobLog.status(jdbc, job, "EMAIL", day).equals("SUCCEEDED")) {
                if (jdbc.queryForObject("SELECT COALESCE(max(attempt_no), 0) FROM swing.ops_job_run WHERE job_code = ? AND step_code = 'EMAIL' AND business_date = ?", Integer.class, job, Date.valueOf(day)) >= MAIL_MAX_ATTEMPTS) return;
                int attempt = JobLog.claim(jdbc, job, "EMAIL", day);
                if (attempt < 0) return;
                try {
                    JobLog.finish(jdbc, job, "EMAIL", day, "SUCCEEDED", mailer.sendDaily(day));
                } catch (Exception e) {
                    JobLog.finish(jdbc, job, "EMAIL", day, "FAILED", String.valueOf(e));
                    if (attempt == 1) alerts.reportScheduledJobResult("swing-email", false, "The swing summary mail for " + day + " failed: " + e, Map.of("businessDate", day.toString()));
                    return;
                }
            }
            if (!JobLog.status(jdbc, job, "CLEANUP", day).equals("SUCCEEDED") && JobLog.claim(jdbc, job, "CLEANUP", day) >= 0) {
                try {
                    JobLog.finish(jdbc, job, "CLEANUP", day, "SUCCEEDED", mailer.cleanup(day) + " old summaries removed");
                } catch (Exception e) {
                    JobLog.finish(jdbc, job, "CLEANUP", day, "FAILED", String.valueOf(e));
                }
            }
        } catch (Exception e) {
            log.error("Swing mail pass failed: {}", e.getMessage(), e);
        }
    }

    static final LocalTime CA_WINDOW_START = LocalTime.of(18, 0), CA_WINDOW_END = LocalTime.of(20, 0);

    /** The date of an evening or small-hours window that falls on a day the calendar calls a non-trading day (null otherwise): NSE may still have held a session. */
    LocalDate unlistedSessionCandidate(LocalDateTime now) {
        LocalTime t = now.toLocalTime();
        LocalDate today = now.toLocalDate();
        if (!t.isBefore(LocalTime.parse(props.firstAttemptTime()))) return calendar.isTradingDay(today) ? null : today;
        if (!t.isAfter(LocalTime.parse(props.lastAttemptTime()))) return calendar.isTradingDay(today.minusDays(1)) ? null : today.minusDays(1);
        return null;
    }

    /** The trading day whose night is to be (re)run at this moment, or null outside the windows. */
    LocalDate dayToProcess(LocalDateTime now) {
        LocalTime t = now.toLocalTime();
        LocalDate today = now.toLocalDate();
        if (!t.isBefore(LocalTime.parse(props.firstAttemptTime()))) return calendar.isTradingDay(today) ? today : null;
        if (!t.isAfter(LocalTime.parse(props.lastAttemptTime()))) return calendar.isTradingDay(today.minusDays(1)) ? today.minusDays(1) : null;
        // from the morning catch-up on, and all day long: if the application was off (or the night failed) the previous trading day, and every day missed before it, is finished
        // as soon as the application is up again; the trading day stays blocked until that is done (see SwingExecution)
        if (!t.isBefore(LocalTime.parse(props.catchUpStartTime()))) return calendar.previousTradingDay(today);
        return null;
    }

    /** Critical alerts, each raised once per day: not complete at the last attempt, and still not complete after the morning catch-up. */
    private void deadlineAlerts(LocalDateTime now) {
        LocalTime t = now.toLocalTime();
        if (!t.isAfter(LocalTime.parse(props.lastAttemptTime())) || !t.isBefore(LocalTime.parse(props.firstAttemptTime()))) return;
        LocalDate day = calendar.previousTradingDay(now.toLocalDate());
        if (pipeline.isDone(day)) return;
        alertOnce(day, "ALERT_DEADLINE", "Swing nightly run for " + day + " is NOT complete at " + props.lastAttemptTime() + ". A catch-up runs from " + props.catchUpStartTime() + ".");
        if (t.isAfter(LocalTime.parse(props.catchUpEndTime()))) {
            alertOnce(day, "ALERT_FINAL", "Swing nightly run for " + day + " is still NOT complete after the morning catch-up: no new trades are planned for today. Open positions stay as they are.");
        }
    }

    private void alertOnce(LocalDate day, String code, String message) {
        int sent = jdbc.queryForObject("SELECT count(*) FROM swing.ops_job_run WHERE job_code = ? AND step_code = ? AND business_date = ?", Integer.class, SwingPipeline.JOB, code, Date.valueOf(day));
        if (sent > 0) return;
        alerts.reportScheduledJobResult("swing-" + code.toLowerCase(), false, message, Map.of("businessDate", day.toString()));
        jdbc.update("INSERT INTO swing.ops_job_run (job_code, step_code, business_date, job_status, message) VALUES (?,?,?,'SUCCEEDED',?) ON CONFLICT DO NOTHING", SwingPipeline.JOB, code, Date.valueOf(day), message);
    }

    /** Sundays at 03:30: archive files older than the retention period (only if loaded and unchanged) and job records older than a year. */
    @Scheduled(cron = "0 30 3 * * SUN", zone = "Asia/Kolkata")
    public void weeklyPurgeAsync() {
        worker.execute(this::weeklyPurge);
    }

    void weeklyPurge() {
        LocalDate today = time.today();
        int files = downloader.purgeOldFiles(today);
        int records = jdbc.update("DELETE FROM swing.ops_job_run WHERE business_date < ?", Date.valueOf(today.minusYears(1)))
                + jdbc.update("DELETE FROM swing.ops_data_quality_check WHERE business_date < ?", Date.valueOf(today.minusYears(1)));
        log.info("Swing purge: {} archive files and {} old job records removed", files, records);
    }
}
