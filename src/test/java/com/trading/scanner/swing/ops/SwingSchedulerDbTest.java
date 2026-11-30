package com.trading.scanner.swing.ops;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.service.runtime.RuntimeAlertService;
import com.trading.scanner.swing.SwingDbTestBase;
import com.trading.scanner.swing.data.NseDownloader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class SwingSchedulerDbTest extends SwingDbTestBase {

    // Thursday 26 Nov 2026 is a trading day, Friday 27 too, Saturday 28 and Sunday 29 are not
    private static final LocalDate THU = LocalDate.of(2026, 11, 26), FRI = LocalDate.of(2026, 11, 27), SAT = LocalDate.of(2026, 11, 28), MON = LocalDate.of(2026, 11, 30);
    private SwingPipeline pipeline;
    private TradingCalendar calendar;
    private RuntimeAlertService alerts;
    private NseDownloader downloader;
    private TimeProvider time;
    private com.trading.scanner.service.backup.DatabaseBackupService backups;
    private SwingExecution execution;
    private SwingReportMailer mailer;
    private SwingHeartbeat heartbeat;
    private SwingScheduler scheduler;

    @BeforeEach
    void setUp() {
        pipeline = mock(SwingPipeline.class);
        calendar = mock(TradingCalendar.class);
        alerts = mock(RuntimeAlertService.class);
        downloader = mock(NseDownloader.class);
        time = mock(TimeProvider.class);
        backups = mock(com.trading.scanner.service.backup.DatabaseBackupService.class);
        execution = mock(SwingExecution.class);
        mailer = mock(SwingReportMailer.class);
        heartbeat = mock(SwingHeartbeat.class);
        when(heartbeat.ping()).thenReturn(true);
        when(calendar.isTradingDay(any())).thenAnswer(i -> {
            LocalDate d = i.getArgument(0);
            return d.getDayOfWeek().getValue() < 6;
        });
        when(calendar.previousTradingDay(any())).thenAnswer(i -> {
            LocalDate d = ((LocalDate) i.getArgument(0)).minusDays(1);
            while (d.getDayOfWeek().getValue() >= 6) d = d.minusDays(1);
            return d;
        });
        when(pipeline.runNight(any())).thenReturn(new SwingPipeline.Result(SwingPipeline.State.WAITING, "later"));
        when(backups.createSwingBackup(anyString())).thenReturn(new com.trading.scanner.service.backup.DatabaseBackupService.BackupResult(true, "f.dump", 1, 1, 0, "ok"));
        var props = new SwingProperties(true, "x", "x", "", "", "", "", "", 1, 0, List.of("EQ"), 0.10, 30, "18:30", "00:30", "07:30", "08:45", 10, 3);
        scheduler = new SwingScheduler(pipeline, calendar, props, jdbc, alerts, downloader, time, backups, execution, mailer, heartbeat);
    }

    private static LocalDateTime at(LocalDate d, String hhmm) { return LocalDateTime.of(d, java.time.LocalTime.parse(hhmm)); }

    @Test
    void theDayToProcessFollowsTheEveningMidnightAndMorningWindows() {
        assertEquals(FRI, scheduler.dayToProcess(at(FRI, "18:30")), "evening of a trading day");
        assertEquals(FRI, scheduler.dayToProcess(at(FRI, "23:50")));
        assertEquals(THU, scheduler.dayToProcess(at(FRI, "18:20")), "before the evening run: Thursday's night is still checked");
        assertEquals(FRI, scheduler.dayToProcess(at(SAT, "00:20")), "after midnight it is still Friday's night");
        assertNull(scheduler.dayToProcess(at(SAT, "00:40")));
        assertNull(scheduler.dayToProcess(at(SAT, "20:00")), "the evening of a non-trading day");
        assertNull(scheduler.dayToProcess(at(LocalDate.of(2026, 11, 29), "00:10")), "after midnight of a Sunday follows a non-trading Saturday");
        assertEquals(FRI, scheduler.dayToProcess(at(MON, "07:30")), "Monday's catch-up covers the last trading day");
        assertEquals(THU, scheduler.dayToProcess(at(FRI, "08:45")));
        assertEquals(THU, scheduler.dayToProcess(at(FRI, "08:46")), "the catch-up goes on all day: a missed night is finished as soon as the application is up");
        assertEquals(THU, scheduler.dayToProcess(at(FRI, "12:00")));
        assertNull(scheduler.dayToProcess(at(FRI, "03:00")), "the quiet hours");
    }

    @Test
    void theAnnouncementFeedIsTriedInTheEveningWindowAndReportedMissingAfterIt() {
        scheduler.tick(at(FRI, "17:55"));
        scheduler.tick(at(SAT, "19:00"));
        verify(pipeline, never()).syncCorporateActions(any());
        scheduler.tick(at(FRI, "18:00"));
        scheduler.tick(at(FRI, "19:55"));
        verify(pipeline, times(2)).syncCorporateActions(FRI);
        scheduler.tick(at(FRI, "20:00"));
        verify(pipeline, times(2)).syncCorporateActions(FRI);
        verify(pipeline).alertIfFeedMissing(FRI);
    }

    @Test
    void aFailingFeedPassNeverStopsTheRestOfThePass() {
        when(pipeline.syncCorporateActions(any())).thenThrow(new IllegalStateException("db"));
        assertDoesNotThrow(() -> scheduler.tick(at(FRI, "18:30")));
        verify(pipeline).runNight(FRI);
    }

    @Test
    void aSessionOnADayTheCalendarCallsNonTradingIsRunWhenNseHeldIt() {
        when(pipeline.sessionDay(SAT)).thenReturn(true);
        scheduler.tick(at(SAT, "20:00"));
        verify(pipeline).runNight(SAT);
        assertEquals(SAT, scheduler.unlistedSessionCandidate(at(SAT, "20:00")));
        assertEquals(SAT, scheduler.unlistedSessionCandidate(at(LocalDate.of(2026, 11, 29), "00:10")));
        assertNull(scheduler.unlistedSessionCandidate(at(FRI, "20:00")), "a trading day has its own path");
        assertNull(scheduler.unlistedSessionCandidate(at(SAT, "12:00")));
    }

    @Test
    void anOrdinaryWeekendProbesAndRunsNothing() {
        when(pipeline.sessionDay(SAT)).thenReturn(false);
        scheduler.tick(at(SAT, "20:00"));
        verify(pipeline, never()).runNight(any());
    }

    @Test
    void theSwingSchemaIsDumpedOnceAfterTheNightIsDoneAndAFailureAlertsOnce() {
        when(pipeline.isDone(FRI)).thenReturn(true);
        scheduler.tick(at(FRI, "21:00"));
        scheduler.tick(at(FRI, "21:05"));
        verify(backups, times(1)).createSwingBackup("SWING_NIGHT_" + FRI);
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.ops_job_run WHERE step_code = 'BACKUP' AND job_status = 'SUCCEEDED'", Integer.class));

        when(pipeline.isDone(THU)).thenReturn(true);
        when(backups.createSwingBackup(anyString())).thenReturn(new com.trading.scanner.service.backup.DatabaseBackupService.BackupResult(false, null, 0, 0, 0, "disk full"));
        scheduler.tick(at(FRI, "08:00"));
        scheduler.tick(at(FRI, "08:05"));
        verify(backups, times(1)).createSwingBackup("SWING_NIGHT_" + THU);
        verify(alerts, times(1)).reportScheduledJobResult(eq("swing-alert_backup"), eq(false), argThat((String m) -> m.contains("disk full")), any());
    }

    @Test
    void noDumpIsTakenWhileTheNightIsNotDone() {
        when(pipeline.isDone(FRI)).thenReturn(false);
        scheduler.tick(at(FRI, "21:00"));
        verify(backups, never()).createSwingBackup(anyString());
    }

    @Test
    void theTradingDayIsDrivenEveryMinuteOnTradingDaysUntilItIsDone() throws Exception {
        when(execution.runDue(any(), any())).thenReturn(new SwingExecution.Result(false, "EXITS is due at 09:17"));
        scheduler.morning(at(FRI, "09:00"));
        verify(execution).runDue(FRI, at(FRI, "09:00"));
        scheduler.morning(at(SAT, "09:00"));                       // not a trading day
        verify(execution, times(1)).runDue(any(), any());
        when(execution.isDone(FRI)).thenReturn(true);
        scheduler.morning(at(FRI, "13:00"));
        verify(execution, times(1)).runDue(any(), any());
    }

    @Test
    void aFailingTradingDayPassNeverEscapesTheScheduler() {
        when(execution.runDue(any(), any())).thenThrow(new IllegalStateException("boom"));
        assertDoesNotThrow(() -> scheduler.morning(at(FRI, "09:20")));
        scheduler.morning(at(FRI, "09:21"));
        verify(execution, times(2)).runDue(any(), any());
    }

    @Test
    void aMorningPassThatFindsTheNightRunningDoesNothing() throws Exception {
        CountDownLatch inside = new CountDownLatch(1), release = new CountDownLatch(1);
        when(pipeline.runNight(FRI)).thenAnswer(i -> {
            inside.countDown();
            release.await(5, TimeUnit.SECONDS);
            return new SwingPipeline.Result(SwingPipeline.State.DONE, "ok");
        });
        Thread night = new Thread(() -> scheduler.tick(at(FRI, "19:00")));
        night.start();
        assertTrue(inside.await(5, TimeUnit.SECONDS));
        scheduler.morning(at(FRI, "09:20"));
        release.countDown();
        night.join(5000);
        verify(execution, never()).runDue(any(), any());
    }

    @Test
    void theSummaryMailGoesOutAsSoonAsTheNightIsDoneThenTheCleanUpRuns() throws Exception {
        when(pipeline.isDone(FRI)).thenReturn(false);
        when(mailer.sendDaily(FRI)).thenReturn("mailed");
        when(mailer.cleanup(FRI)).thenReturn(2);
        scheduler.tick(at(FRI, "18:25"));
        verify(mailer, never()).sendDaily(any());
        when(pipeline.isDone(FRI)).thenReturn(true);
        scheduler.tick(at(FRI, "18:35"));
        scheduler.tick(at(FRI, "18:40"));
        verify(mailer, times(1)).sendDaily(FRI);
        verify(mailer, times(1)).cleanup(FRI);
        assertEquals("SUCCEEDED", jdbc.queryForObject("SELECT job_status FROM swing.ops_job_run WHERE step_code = 'EMAIL'", String.class));
        assertEquals("2 old summaries removed", jdbc.queryForObject("SELECT message FROM swing.ops_job_run WHERE step_code = 'CLEANUP'", String.class));
    }

    @Test
    void aNightThatFinishedAfterMidnightIsMailedAtOnce() throws Exception {
        when(pipeline.isDone(FRI)).thenReturn(true);
        scheduler.tick(at(SAT, "00:10"));
        verify(mailer).sendDaily(FRI);
    }

    @Test
    void aFailedMailAlertsOnceIsTriedAgainAndGivesUpAfterTwelveAttempts() throws Exception {
        when(pipeline.isDone(FRI)).thenReturn(true);
        when(mailer.sendDaily(FRI)).thenThrow(new IllegalStateException("smtp down"));
        for (int i = 0; i < 15; i++) scheduler.tick(at(FRI, "20:" + (30 + i)));
        verify(alerts, times(1)).reportScheduledJobResult(eq("swing-email"), eq(false), argThat((String m) -> m.contains("smtp down")), any());
        verify(mailer, times(12)).sendDaily(FRI);
        verify(mailer, never()).cleanup(any());
        assertEquals("FAILED", jdbc.queryForObject("SELECT job_status FROM swing.ops_job_run WHERE step_code = 'EMAIL'", String.class));
    }

    @Test
    void aFailedCleanUpNeverStopsAnything() throws Exception {
        when(pipeline.isDone(FRI)).thenReturn(true);
        when(mailer.cleanup(FRI)).thenThrow(new java.io.IOException("disk"));
        assertDoesNotThrow(() -> scheduler.tick(at(FRI, "20:30")));
        assertEquals("FAILED", jdbc.queryForObject("SELECT job_status FROM swing.ops_job_run WHERE step_code = 'CLEANUP'", String.class));
    }

    @Test
    void theHeartbeatGoesOutOnceADayAfterTheMailOnATradingDay() throws Exception {
        when(pipeline.isDone(FRI)).thenReturn(false);
        scheduler.tick(at(FRI, "18:25"));
        verify(heartbeat, never()).ping();
        when(pipeline.isDone(FRI)).thenReturn(true);
        scheduler.tick(at(FRI, "18:35"));          // the night is done: the mail goes and the ping follows in the same pass
        scheduler.tick(at(FRI, "18:40"));
        verify(heartbeat, times(1)).ping();
        assertEquals("SUCCEEDED", jdbc.queryForObject("SELECT job_status FROM swing.ops_job_run WHERE job_code = 'HEARTBEAT'", String.class));
    }

    @Test
    void noHeartbeatWhenTheMailDidNotGoOutBecauseTheAbsenceIsTheAlarm() throws Exception {
        when(pipeline.isDone(FRI)).thenReturn(true);
        when(mailer.sendDaily(FRI)).thenThrow(new IllegalStateException("smtp down"));
        scheduler.tick(at(FRI, "20:30"));
        scheduler.tick(at(FRI, "20:40"));
        verify(heartbeat, never()).ping();
    }

    @Test
    void onAClosedDayTheHeartbeatGoesOutAtHalfPastEightWithoutAMail() {
        scheduler.tick(at(SAT, "20:29"));
        verify(heartbeat, never()).ping();
        scheduler.tick(at(SAT, "20:31"));
        verify(heartbeat, times(1)).ping();
        verifyNoInteractions(mailer);
    }

    @Test
    void aHeartbeatTheMonitorDidNotAnswerIsTriedAgainOnTheNextPass() {
        when(heartbeat.ping()).thenReturn(false, true);
        scheduler.tick(at(SAT, "20:31"));
        assertEquals("FAILED", jdbc.queryForObject("SELECT job_status FROM swing.ops_job_run WHERE job_code = 'HEARTBEAT'", String.class));
        scheduler.tick(at(SAT, "20:36"));
        assertEquals("SUCCEEDED", jdbc.queryForObject("SELECT job_status FROM swing.ops_job_run WHERE job_code = 'HEARTBEAT'", String.class));
        verify(heartbeat, times(2)).ping();
    }

    @Test
    void aFinishedDayCostsNothingAndAnUnfinishedDayIsRun() {
        when(pipeline.isDone(FRI)).thenReturn(true);
        scheduler.tick(at(FRI, "19:00"));
        verify(pipeline, never()).runNight(any());
        when(pipeline.isDone(FRI)).thenReturn(false);
        scheduler.tick(at(FRI, "19:10"));
        verify(pipeline).runNight(FRI);
    }

    @Test
    void duringTheQuietHoursNothingRunsAndMiddayOnlyFinishesAnUnfinishedPreviousNight() {
        scheduler.tick(at(FRI, "03:00"));
        verify(pipeline, never()).runNight(any());
        when(pipeline.isDone(THU)).thenReturn(true);
        scheduler.tick(at(FRI, "12:00"));
        verify(pipeline, never()).runNight(any());
        when(pipeline.isDone(THU)).thenReturn(false);
        scheduler.tick(at(FRI, "12:05"));
        verify(pipeline).runNight(THU);
    }

    @Test
    void aPassThatFindsAnotherPassRunningDoesNothing() throws Exception {
        CountDownLatch inside = new CountDownLatch(1), release = new CountDownLatch(1);
        when(pipeline.runNight(FRI)).thenAnswer(i -> {
            inside.countDown();
            release.await(5, TimeUnit.SECONDS);
            return new SwingPipeline.Result(SwingPipeline.State.DONE, "ok");
        });
        Thread first = new Thread(() -> scheduler.tick(at(FRI, "19:00")));
        first.start();
        assertTrue(inside.await(5, TimeUnit.SECONDS));
        scheduler.tick(at(FRI, "19:00"));
        release.countDown();
        first.join(5000);
        verify(pipeline, times(1)).runNight(FRI);
    }

    @Test
    void aCrashInThePipelineIsLoggedAndNeverEscapesTheScheduler() {
        when(pipeline.runNight(FRI)).thenThrow(new IllegalStateException("unexpected"));
        assertDoesNotThrow(() -> scheduler.tick(at(FRI, "19:00")));
        scheduler.tick(at(FRI, "19:10"));
        verify(pipeline, times(2)).runNight(FRI);
    }

    @Test
    void theDeadlineAlertIsRaisedOnceWhenTheNightIsNotCompleteAtHalfPastMidnight() {
        scheduler.tick(at(SAT, "00:20"));
        verifyNoInteractions(alerts);
        scheduler.tick(at(SAT, "01:00"));
        verify(alerts, times(1)).reportScheduledJobResult(eq("swing-alert_deadline"), eq(false), anyString(), any());
        scheduler.tick(at(SAT, "01:10"));
        verify(alerts, times(1)).reportScheduledJobResult(eq("swing-alert_deadline"), eq(false), anyString(), any());
        verify(alerts, never()).reportScheduledJobResult(eq("swing-alert_final"), eq(false), anyString(), any());
    }

    @Test
    void theFinalAlertComesOnlyAfterTheMorningCatchUpFailed() {
        scheduler.tick(at(MON, "08:30"));
        verify(alerts, never()).reportScheduledJobResult(eq("swing-alert_final"), eq(false), anyString(), any());
        scheduler.tick(at(MON, "09:00"));
        verify(alerts, times(1)).reportScheduledJobResult(eq("swing-alert_final"), eq(false), anyString(), any());
        verify(alerts, times(1)).reportScheduledJobResult(eq("swing-alert_deadline"), eq(false), anyString(), any());
        scheduler.tick(at(MON, "09:10"));
        verify(alerts, times(1)).reportScheduledJobResult(eq("swing-alert_final"), eq(false), anyString(), any());
    }

    @Test
    void noDeadlineAlertWhenTheNightIsDoneOrDuringTheEvening() {
        when(pipeline.isDone(any())).thenReturn(true);
        scheduler.tick(at(MON, "09:00"));
        scheduler.tick(at(FRI, "19:00"));
        verifyNoInteractions(alerts);
        when(pipeline.isDone(any())).thenReturn(false);
        scheduler.tick(at(FRI, "19:10"));
        verifyNoInteractions(alerts);
    }

    @Test
    void theWeeklyPurgeRemovesOldJobRecordsAndAsksForTheArchivePurge() {
        LocalDate today = LocalDate.of(2026, 11, 29);
        when(time.today()).thenReturn(today);
        when(downloader.purgeOldFiles(today)).thenReturn(4);
        jdbc.update("INSERT INTO swing.ops_job_run (job_code, step_code, business_date, job_status) VALUES ('NIGHTLY','DOWNLOAD','2025-01-10','SUCCEEDED'), ('NIGHTLY','DOWNLOAD','2026-11-20','SUCCEEDED')");
        jdbc.update("INSERT INTO swing.ops_data_quality_check (business_date, check_code, check_result) VALUES ('2025-01-10','X','PASS'), ('2026-11-20','X','PASS')");
        scheduler.weeklyPurge();
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.ops_job_run", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.ops_data_quality_check", Integer.class));
        verify(downloader).purgeOldFiles(today);
    }

    @Test
    void theScheduledEntryPointUsesTheClockOfTheApplication() {
        when(time.nowDateTime()).thenReturn(at(FRI, "19:00"));
        when(pipeline.runNight(FRI)).thenReturn(new SwingPipeline.Result(SwingPipeline.State.DONE, "ok"));
        scheduler.tick();
        verify(pipeline, timeout(5000)).runNight(FRI);          // runs on the swing worker thread, not on the caller's
    }

    @Test
    void theScheduledEntryPointDoesNotQueueAnotherPassWhileOneIsRunning() throws Exception {
        CountDownLatch inside = new CountDownLatch(1), release = new CountDownLatch(1);
        when(time.nowDateTime()).thenReturn(at(FRI, "19:00"));
        when(pipeline.runNight(FRI)).thenAnswer(i -> {
            inside.countDown();
            release.await(5, TimeUnit.SECONDS);
            return new SwingPipeline.Result(SwingPipeline.State.DONE, "ok");
        });
        scheduler.tick();
        assertTrue(inside.await(5, TimeUnit.SECONDS));
        scheduler.tick();                                        // the lock is held: nothing is queued
        release.countDown();
        verify(pipeline, timeout(5000).times(1)).runNight(FRI);
    }

    @Test
    void theWeeklyPurgeAlsoRunsOnTheWorkerThread() {
        when(time.today()).thenReturn(LocalDate.of(2026, 11, 29));
        scheduler.weeklyPurgeAsync();
        verify(downloader, timeout(5000)).purgeOldFiles(LocalDate.of(2026, 11, 29));
        scheduler.stop();
    }
}
