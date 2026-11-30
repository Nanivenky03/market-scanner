package com.trading.scanner.swing.ops;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.service.runtime.RuntimeAlertService;
import com.trading.scanner.swing.SwingDbTestBase;
import com.trading.scanner.swing.data.CorporateActionService;
import com.trading.scanner.swing.data.MarketDataBuilder;
import com.trading.scanner.swing.data.NseDownloader;
import com.trading.scanner.swing.data.NseDownloader.Source;
import com.trading.scanner.swing.data.RawLoader;
import com.trading.scanner.swing.portfolio.OrderEngine;
import com.trading.scanner.swing.portfolio.PositionAdjuster;
import com.trading.scanner.swing.strategy.StrategyRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** The orchestration of the nightly run with the heavy collaborators replaced by mocks and a real ops_job_run table. */
class SwingPipelineDbTest extends SwingDbTestBase {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 27), PREVIOUS = LocalDate.of(2026, 11, 26);
    private NseDownloader downloader;
    private RawLoader loader;
    private CorporateActionService actions;
    private MarketDataBuilder builder;
    private PositionAdjuster positions;
    private OrderEngine engine;
    private StrategyRunner runner;
    private RuntimeAlertService alerts;
    private TradingCalendar calendar;
    private SwingPipeline pipeline;

    @BeforeEach
    void setUp() throws Exception {
        downloader = mock(NseDownloader.class);
        loader = mock(RawLoader.class);
        actions = mock(CorporateActionService.class);
        builder = mock(MarketDataBuilder.class);
        positions = mock(PositionAdjuster.class);
        engine = mock(OrderEngine.class);
        runner = mock(StrategyRunner.class);
        alerts = mock(RuntimeAlertService.class);
        calendar = mock(TradingCalendar.class);
        when(calendar.isTradingDay(any())).thenReturn(true);
        when(calendar.previousTradingDay(DAY)).thenReturn(PREVIOUS);
        when(calendar.nextTradingDay(DAY)).thenReturn(LocalDate.of(2026, 11, 30));
        var props = new SwingProperties(true, "x", "x", "", "", "", "", "", 1, 0, List.of("EQ"), 0.10, 30, "18:30", "00:30", "07:30", "08:45", 10, 3);
        pipeline = new SwingPipeline(jdbc, downloader, loader, actions, builder, positions, engine, runner, alerts, calendar, props);
        when(downloader.fetch(eq(Source.BHAVCOPY), eq(DAY))).thenReturn(Optional.of(new NseDownloader.Download(Source.BHAVCOPY, DAY, Path.of("b.zip"), 1, false)));
        when(downloader.fetch(eq(Source.INDEX), eq(DAY))).thenReturn(Optional.empty());
        when(downloader.fetch(eq(Source.DELIVERY), eq(DAY))).thenThrow(new java.io.IOException("blocked"));
        when(loader.loadBhavcopy(any())).thenReturn(3700);
        when(loader.loadAnnouncements(any())).thenReturn(40);
        when(actions.rightsReminders(any())).thenReturn(List.of());
        when(actions.openReviews()).thenReturn(List.of());
        when(runner.runAll(DAY)).thenReturn(List.of());
        when(engine.runPaperDay(anyLong(), any(), any())).thenReturn(new OrderEngine.DayResult(1, 2, 0, List.of()));
        registered(Source.BHAVCOPY, "DOWNLOADED");
        registered(Source.CORPORATE_ACTIONS, "DOWNLOADED");
    }

    private void registered(Source source, String status) {
        jdbc.update("INSERT INTO swing.raw_file_registry (source_code, business_date, file_path, file_size_bytes, sha256, load_status) VALUES (?,?,?,1,?,?)", source.code, DAY, "f-" + source.code, source.code + status + System.nanoTime(), status);
    }

    private String step(String step) {
        return jdbc.queryForList("SELECT job_status FROM swing.ops_job_run WHERE job_code = 'NIGHTLY' AND step_code = ? AND business_date = ?", String.class, step, DAY).stream().findFirst().orElse("NONE");
    }

    private static long anyLong() { return org.mockito.ArgumentMatchers.anyLong(); }

    @Test
    void aNonTradingDayWithoutAPublishedFileIsDoneAtOnce() throws Exception {
        when(calendar.isTradingDay(DAY)).thenReturn(false);
        jdbc.update("DELETE FROM swing.raw_file_registry");
        when(downloader.fetch(Source.BHAVCOPY, DAY)).thenReturn(Optional.empty());
        assertEquals(SwingPipeline.State.DONE, pipeline.runNight(DAY).state());
        verify(loader, never()).loadBhavcopy(any());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.ops_job_run", Integer.class));
    }

    @Test
    void aSessionNseHeldOnADayTheCalendarCallsAHolidayIsProcessedLikeAnyOther() {
        when(calendar.isTradingDay(DAY)).thenReturn(false);          // a Budget-day Saturday or a moved holiday: the file is there
        var r = pipeline.runNight(DAY);
        assertEquals(SwingPipeline.State.DONE, r.state(), r.message());
        assertTrue(pipeline.isDone(DAY));
        assertTrue(pipeline.sessionDay(DAY));
    }

    @Test
    void aSessionDayThatIsProbedOnlyByTheDownloadIsRecognisedWithoutARegistryRow() throws Exception {
        when(calendar.isTradingDay(DAY)).thenReturn(false);
        jdbc.update("DELETE FROM swing.raw_file_registry");
        assertTrue(pipeline.sessionDay(DAY), "the probe found a file");
        when(downloader.fetch(Source.BHAVCOPY, DAY)).thenThrow(new java.io.IOException("blocked"));
        assertFalse(pipeline.sessionDay(DAY), "a probe that fails is never taken as a session");
    }

    @Test
    void anotherInstanceRunningAStepMakesThisOneWaitAndTouchNothing() throws Exception {
        jdbc.update("INSERT INTO swing.ops_job_run (job_code, step_code, business_date, job_status) VALUES ('NIGHTLY', 'DOWNLOAD', ?, 'RUNNING')", DAY);
        var r = pipeline.runNight(DAY);
        assertEquals(SwingPipeline.State.WAITING, r.state());
        assertTrue(r.message().contains("another instance"), r.message());
        verify(downloader, never()).fetch(eq(Source.BHAVCOPY), eq(DAY));
        assertEquals("RUNNING", step("DOWNLOAD"));
    }

    @Test
    void aStepLeftRunningByACrashedInstanceIsTakenOverAfterHalfAnHour() {
        jdbc.update("INSERT INTO swing.ops_job_run (job_code, step_code, business_date, job_status, started_at) VALUES ('NIGHTLY', 'DOWNLOAD', ?, 'RUNNING', now() - interval '31 minutes')", DAY);
        assertEquals(SwingPipeline.State.DONE, pipeline.runNight(DAY).state());
        assertEquals("SUCCEEDED", step("DOWNLOAD"));
        assertEquals(2, jdbc.queryForObject("SELECT attempt_no FROM swing.ops_job_run WHERE step_code = 'DOWNLOAD'", Integer.class));
    }

    @Test
    void aStepThatSucceededIsNeverClaimedAgainByAnotherPass() throws Exception {
        pipeline.runNight(DAY);
        verify(downloader, times(1)).fetch(eq(Source.BHAVCOPY), eq(DAY));
        jdbc.update("UPDATE swing.ops_job_run SET job_status = 'FAILED' WHERE step_code = 'REPORT'");   // only the last step is open
        pipeline.runNight(DAY);
        verify(downloader, times(1)).fetch(eq(Source.BHAVCOPY), eq(DAY));
        assertEquals("SUCCEEDED", step("REPORT"));
    }

    @Test
    void anUnpublishedBhavcopyMeansWaitingWithoutLaterStepsOrAlerts() throws Exception {
        when(downloader.fetch(Source.BHAVCOPY, DAY)).thenReturn(Optional.empty());
        var r = pipeline.runNight(DAY);
        assertEquals(SwingPipeline.State.WAITING, r.state());
        assertTrue(step("DOWNLOAD").equals("FAILED"));
        assertTrue(jdbc.queryForObject("SELECT message FROM swing.ops_job_run WHERE step_code = 'DOWNLOAD'", String.class).startsWith("WAITING"));
        assertEquals("NONE", step("LOAD"));
        verifyNoInteractions(alerts);
        assertFalse(pipeline.isDone(DAY));
    }

    @Test
    void aFullNightRunsEveryStepOnceAndNeverRepeatsFinishedWork() throws Exception {
        var r = pipeline.runNight(DAY);
        assertEquals(SwingPipeline.State.DONE, r.state(), r.message());
        for (String s : SwingPipeline.STEPS) assertEquals("SUCCEEDED", step(s), s);
        assertTrue(pipeline.isDone(DAY));
        assertTrue(jdbc.queryForObject("SELECT message FROM swing.ops_job_run WHERE step_code = 'DOWNLOAD'", String.class).contains("optional files missing"));
        assertEquals("3700", jdbc.queryForObject("SELECT observed_value FROM swing.ops_data_quality_check WHERE check_code = 'BHAVCOPY_ROWS'", String.class));
        verify(alerts).reportScheduledJobResult(eq("swing-nightly"), eq(true), anyString(), any());
        pipeline.runNight(DAY);
        verify(downloader, times(1)).fetch(Source.BHAVCOPY, DAY);
        verify(builder, times(1)).buildPrices(DAY, DAY);
    }

    @Test
    void aFailedStepResumesWhereItStoppedAndAlertsOnlyOnTheFirstAndEverySixthAttempt() throws Exception {
        when(builder.buildPrices(DAY, DAY)).thenThrow(new IllegalStateException("db down"));
        for (int attempt = 1; attempt <= 6; attempt++) {
            var r = pipeline.runNight(DAY);
            assertEquals(SwingPipeline.State.FAILED, r.state());
            assertTrue(r.message().contains("BUILD failed"));
        }
        assertEquals("SUCCEEDED", step("CORP_ACTIONS"));
        assertEquals("FAILED", step("BUILD"));
        assertEquals("NONE", step("SETTLE"), "later steps wait for the failed one");
        verify(downloader, times(1)).fetch(Source.BHAVCOPY, DAY);
        verify(alerts, times(2)).reportScheduledJobResult(eq("swing-nightly-build"), eq(false), anyString(), any());
        assertEquals(6, jdbc.queryForObject("SELECT attempt_no FROM swing.ops_job_run WHERE step_code = 'BUILD'", Integer.class));
        doReturn(1).when(builder).buildPrices(DAY, DAY);
        assertEquals(SwingPipeline.State.DONE, pipeline.runNight(DAY).state());
    }

    @Test
    void withoutALoadableBhavcopyTheLoadStepFailsAndWaitsForACorrectedFile() throws Exception {
        jdbc.update("UPDATE swing.raw_file_registry SET load_status = 'REJECTED' WHERE source_code = 'NSE_BHAVCOPY'");
        var r = pipeline.runNight(DAY);
        assertEquals(SwingPipeline.State.FAILED, r.state());
        assertTrue(r.message().contains("no NSE_BHAVCOPY file to load"));
        registered(Source.BHAVCOPY, "DOWNLOADED");
        assertEquals(SwingPipeline.State.DONE, pipeline.runNight(DAY).state(), "a corrected file lets the night finish");
    }

    @Test
    void aRejectedOptionalFileDoesNotStopTheNight() throws Exception {
        registered(Source.INDEX, "DOWNLOADED");
        when(loader.loadIndex(any())).thenThrow(new java.io.IOException("no Nifty row"));
        assertEquals(SwingPipeline.State.DONE, pipeline.runNight(DAY).state());
        assertTrue(jdbc.queryForObject("SELECT message FROM swing.ops_job_run WHERE step_code = 'LOAD'", String.class).contains("NSE_INDEX_CLOSE rejected"));
        verify(loader, never()).loadDelivery(any());
    }

    @Test
    void optionalFilesThatLoadAreLoaded() throws Exception {
        registered(Source.INDEX, "DOWNLOADED");
        registered(Source.DELIVERY, "DOWNLOADED");
        assertEquals(SwingPipeline.State.DONE, pipeline.runNight(DAY).state());
        verify(loader).loadIndex(any());
        verify(loader).loadDelivery(any());
    }

    @Test
    void appliedFactorsNotYetInPricesAreCarriedOverFromTheDatabaseAndResearchRowsAreIgnored() {
        long sec = secId("SPL");
        long action = jdbc.queryForObject("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, action_status) VALUES (?,?,'MANUAL','SPLIT','APPLIED') RETURNING corporate_action_id", Long.class, sec, DAY);
        jdbc.update("INSERT INTO swing.price_adjustment_config (security_id, ex_date, corporate_action_id, adjustment_factor, created_by) VALUES (?,?,?,0.2,'AUTO')", sec, DAY, action);
        long old = jdbc.queryForObject("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, action_status) VALUES (?,'2020-01-01','HISTORY_LOAD','HISTORY_FACTOR','APPLIED') RETURNING corporate_action_id", Long.class, sec);
        jdbc.update("INSERT INTO swing.price_adjustment_config (security_id, ex_date, corporate_action_id, adjustment_factor, created_by) VALUES (?,'2020-01-01',?,0.5,'RESEARCH_LOAD')", sec, old);
        when(positions.apply(any())).thenReturn(2);
        assertEquals(SwingPipeline.State.DONE, pipeline.runNight(DAY).state());
        verify(builder, times(1)).recordAdjustment(any(), eq("AUTO"));
        verify(positions, times(1)).apply(argThat(a -> a.securityId() == sec && a.factor() == 0.2 && a.exDate().equals(DAY)));
        assertTrue(jdbc.queryForObject("SELECT message FROM swing.ops_job_run WHERE step_code = 'CORP_ACTIONS'", String.class).contains("1 price adjustments (2 positions changed)"));
    }

    @Test
    void theMonthlyUniverseIsRebuiltOnlyWhenTheMonthHasNone() {
        pipeline.runNight(DAY);
        verify(builder).buildUniverse(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        jdbc.update("DELETE FROM swing.ops_job_run");
        jdbc.update("INSERT INTO swing.monthly_trade_universe (universe_month, security_id, turnover_rank, avg_turnover_6m, is_eligible) VALUES ('2026-11-01', ?, 1, 1, true)", secId("U"));
        clearInvocations(builder);
        pipeline.runNight(DAY);
        verify(builder, never()).buildUniverse(any(), any());
    }

    @Test
    void onTheLastTradingDayOfAMonthTheNextMonthsUniverseIsBuiltAheadFromCompleteMonthsOnly() {
        when(calendar.nextTradingDay(DAY)).thenReturn(LocalDate.of(2026, 12, 1));
        pipeline.runNight(DAY);
        verify(builder).buildUniverse(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 1));
        verify(builder).buildUniverse(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 1));
        assertTrue(jdbc.queryForObject("SELECT message FROM swing.ops_job_run WHERE step_code = 'BUILD'", String.class).contains("new monthly universe"));
    }

    @Test
    void aThinSpecialSessionMakesEveryLaterStepAQuietNoOpAndRaisesNoAlert() throws Exception {
        when(loader.loadBhavcopy(any())).thenAnswer(i -> { jdbc.update("UPDATE swing.raw_file_registry SET load_status = 'SKIPPED' WHERE source_code = ?", Source.BHAVCOPY.code); return 0; });
        var r = pipeline.runNight(DAY);
        assertEquals(SwingPipeline.State.DONE, r.state());
        assertTrue(pipeline.isDone(DAY));
        assertTrue(jdbc.queryForObject("SELECT message FROM swing.ops_job_run WHERE step_code = 'LOAD'", String.class).contains("special session"));
        assertTrue(jdbc.queryForObject("SELECT message FROM swing.ops_job_run WHERE step_code = 'STRATEGY'", String.class).contains("special session"));
        verifyNoInteractions(builder, runner, engine, actions);
        verify(alerts, never()).reportScheduledJobResult(anyString(), anyBoolean(), anyString(), any());
    }

    @Test
    void aDemergerAppliedToAHeldPositionRaisesOneAlertAndNothingElseDoes() {
        long sec = secId("DEMCO");
        long action = jdbc.queryForObject("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, action_status) VALUES (?,?,'MANUAL','DEMERGER','APPLIED') RETURNING corporate_action_id", Long.class, sec, DAY);
        jdbc.update("INSERT INTO swing.price_adjustment_config (security_id, ex_date, corporate_action_id, adjustment_factor, created_by) VALUES (?,?,?,0.6,'AUTO')", sec, DAY, action);
        when(positions.apply(any())).thenReturn(1);
        pipeline.runNight(DAY);
        verify(alerts).reportScheduledJobResult(eq("swing-demerger"), eq(false), argThat((String m) -> m.contains("DEMCO") && m.contains("0.6000") && m.contains("keep or sell")), any());
    }

    @Test
    void theReplaysSettlementUsesTheLastCompletedStrategyRunNotJustTheCalendarsPreviousDay() throws Exception {
        long strategy = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config LIMIT 1", Long.class);
        long paper = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date) VALUES (?, 'A', 'PAPER', 1, '2026-01-01') RETURNING portfolio_id", Long.class, strategy);
        LocalDate lastRun = LocalDate.of(2026, 11, 24);                 // the 26th was a skipped special session
        jdbc.update("INSERT INTO swing.strategy_run (portfolio_id, rules_version, rules_snapshot, business_date, run_status) VALUES (?,1,'{}',?,'COMPLETED')", paper, lastRun);
        pipeline.execute("SETTLE", DAY);
        verify(engine).runPaperDay(paper, DAY, lastRun);
    }

    @Test
    void onlyActivePaperPortfoliosAreSettledByTheReplayAgainstThePreviousTradingDaysSignals() throws Exception {
        long strategy = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config LIMIT 1", Long.class);
        long paper = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date) VALUES (?, 'A', 'PAPER', 1, '2026-01-01') RETURNING portfolio_id", Long.class, strategy);
        jdbc.update("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date) VALUES (?, 'B', 'LIVE', 1, '2026-01-01')", strategy);
        jdbc.update("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date, portfolio_status) VALUES (?, 'C', 'PAPER', 1, '2026-01-01', 'PAUSED')", strategy);
        String message = pipeline.execute("SETTLE", DAY);
        verify(engine, times(1)).runPaperDay(anyLong(), any(), any());
        verify(engine).runPaperDay(paper, DAY, PREVIOUS);
        assertTrue(message.contains("1 sells, 2 buys"), message);
    }

    @Test
    void aFailedStrategyRunStopsTheNightWithAnAlert() {
        when(runner.runAll(DAY)).thenReturn(List.of(new StrategyRunner.RunResult(7, 1, "FAILED", 0, 0, 0, false, "boom")));
        var r = pipeline.runNight(DAY);
        assertEquals(SwingPipeline.State.FAILED, r.state());
        assertTrue(r.message().contains("strategy run failed for portfolio 7"));
        assertEquals("FAILED", step("STRATEGY"));
        assertEquals("NONE", step("REPORT"));
        verify(alerts).reportScheduledJobResult(eq("swing-nightly-strategy"), eq(false), anyString(), any());
    }

    @Test
    void strategyResultsAreSummarisedInTheStepMessage() {
        when(runner.runAll(DAY)).thenReturn(List.of(new StrategyRunner.RunResult(7, 1, "COMPLETED", 5, 2, 1, true, null), new StrategyRunner.RunResult(8, 2, "COMPLETED", 0, 0, 0, false, null)));
        pipeline.runNight(DAY);
        String m = jdbc.queryForObject("SELECT message FROM swing.ops_job_run WHERE step_code = 'STRATEGY'", String.class);
        assertTrue(m.contains("5 entries, 2 exits, 1 partial exits, purchases allowed") && m.contains("purchases gated"), m);
    }

    @Test
    void theReportRaisesCriticalAlertsForReviewsAndRightsEntitlements() {
        when(actions.openReviews()).thenReturn(List.of(new CorporateActionService.Review(11, "ABC", DAY, "DEMERGER", "DEMERGER", true), new CorporateActionService.Review(12, "XYZ", DAY, "SPLIT", "MISMATCH", false)));
        when(actions.rightsReminders(DAY)).thenReturn(List.of("RIGHTS ISSUE OPEN: SELL ABC"));
        pipeline.runNight(DAY);
        verify(alerts).reportScheduledJobResult(eq("swing-corporate-action-review"), eq(false), argThat((String t) -> t.contains("id 11 ABC DEMERGER") && t.contains("HELD") && t.contains("id 12 XYZ")), any());
        verify(alerts).reportScheduledJobResult(eq("swing-rights-entitlement"), eq(false), argThat((String t) -> t.contains("SELL ABC")), any());
        assertTrue(jdbc.queryForObject("SELECT message FROM swing.ops_job_run WHERE step_code = 'REPORT'", String.class).contains("2 open reviews, 1 rights messages"));
    }

    @Test
    void aBlockedAnnouncementFeedNeverStopsTheNightAndOnlyMakesPriceJumpsWaitForTheOwner() throws Exception {
        doThrow(new java.io.IOException("NSE blocked")).when(downloader).fetchCorporateActions(any(), any(), any());
        assertFalse(pipeline.syncCorporateActions(DAY));
        var r = pipeline.runNight(DAY);
        assertEquals(SwingPipeline.State.DONE, r.state(), r.message());
        verify(actions).detectJumps(DAY, false);
        verify(builder).buildPrices(any(), any());
        assertEquals("FAILED", step("CA_SYNC"));
    }

    @Test
    void aCurrentFeedMakesAnUnannouncedJumpARealMoveForTwoDays() throws Exception {
        assertTrue(pipeline.syncCorporateActions(DAY));
        assertEquals("SUCCEEDED", step("CA_SYNC"));
        verify(loader).loadAnnouncements(any());
        assertTrue(pipeline.corporateActionsFresh(DAY));
        assertTrue(pipeline.corporateActionsFresh(DAY.minusDays(10)), "a feed loaded later covers an earlier day too (a catch-up day)");
        assertTrue(pipeline.corporateActionsFresh(DAY.plusDays(2)));
        assertFalse(pipeline.corporateActionsFresh(DAY.plusDays(3)), "a feed older than two days is not current");
        pipeline.runNight(DAY);
        verify(actions).detectJumps(DAY, true);
        assertTrue(pipeline.syncCorporateActions(DAY), "once synced the day is not fetched again");
        verify(downloader, times(1)).fetchCorporateActions(any(), any(), any());
    }

    @Test
    void theFeedIsRetriedOnlyEveryFifteenMinutesAndNeverRunsTwiceAtOnce() throws Exception {
        doThrow(new java.io.IOException("NSE blocked")).doReturn(null).when(downloader).fetchCorporateActions(any(), any(), any());
        assertFalse(pipeline.syncCorporateActions(DAY));
        assertFalse(pipeline.syncCorporateActions(DAY), "too soon after the last try");
        verify(downloader, times(1)).fetchCorporateActions(any(), any(), any());
        jdbc.update("UPDATE swing.ops_job_run SET started_at = now() - interval '16 minutes' WHERE step_code = 'CA_SYNC'");
        assertTrue(pipeline.syncCorporateActions(DAY));
        assertEquals(2, jdbc.queryForObject("SELECT attempt_no FROM swing.ops_job_run WHERE step_code = 'CA_SYNC'", Integer.class));
        jdbc.update("UPDATE swing.ops_job_run SET job_status = 'RUNNING', started_at = now() - interval '2 minutes' WHERE step_code = 'CA_SYNC'");
        assertFalse(pipeline.syncCorporateActions(DAY), "another instance is on it");
    }

    @Test
    void aMissingFeedAfterTheWindowIsReportedOnceAndNotWhenCurrent() {
        pipeline.alertIfFeedMissing(DAY);
        pipeline.alertIfFeedMissing(DAY);
        verify(alerts, times(1)).reportScheduledJobResult(eq("swing-ca-feed"), eq(false), anyString(), any());
        jdbc.update("INSERT INTO swing.ops_job_run (job_code, step_code, business_date, job_status) VALUES ('NIGHTLY', 'CA_SYNC', ?, 'SUCCEEDED')", DAY.plusDays(1));
        pipeline.alertIfFeedMissing(DAY.plusDays(1));
        verify(alerts, times(1)).reportScheduledJobResult(eq("swing-ca-feed"), eq(false), anyString(), any());
    }

    private long holdUntil(String symbol, LocalDate lastPrice) {
        long strategy = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config LIMIT 1", Long.class);
        long pf = jdbc.queryForList("SELECT portfolio_id FROM swing.portfolio", Long.class).stream().findFirst().orElseGet(() ->
                jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date) VALUES (?, 'H', 'PAPER', 1, '2026-01-01') RETURNING portfolio_id", Long.class, strategy));
        price(symbol, lastPrice, 100);
        jdbc.update("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',10,100,'2026-01-05')", pf, secId(symbol));
        return pf;
    }

    @Test
    void aHeldStockWithNoPriceForThreeMarketDaysIsReportedEveryNightUntilItTradesAgain() {
        for (int i = 0; i <= 4; i++) price("MARKET", DAY.minusDays(i), 100);               // the market traded on five days
        holdUntil("GONE", DAY.minusDays(5));                                                 // last price: four market days ago
        holdUntil("QUIET", DAY.minusDays(2));                                                // two market days ago: not yet
        holdUntil("FRESH", DAY);
        jdbc.update("INSERT INTO swing.symbol_config (current_symbol, current_isin, security_type, current_series) VALUES ('NOPRICE','INE9','EQUITY','EQ')");
        jdbc.update("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES ((SELECT min(portfolio_id) FROM swing.portfolio), (SELECT security_id FROM swing.symbol_config WHERE current_symbol = 'NOPRICE'), 'OPEN', 1, 1, '2026-01-05')");
        var stale = pipeline.staleHoldings();
        assertEquals(2, stale.size(), stale.toString());
        assertTrue(stale.get(0).startsWith("GONE (last price " + DAY.minusDays(5)) || stale.get(1).startsWith("GONE (last price " + DAY.minusDays(5)), stale.toString());
        assertTrue(stale.stream().anyMatch(x -> x.startsWith("NOPRICE (last price never")));
        pipeline.runNight(DAY);
        verify(alerts).reportScheduledJobResult(eq("swing-held-stale"), eq(false), argThat((String m) -> m.contains("GONE") && m.contains("NOPRICE") && !m.contains("FRESH") && !m.contains("QUIET")), any());
    }

    // ---------------------------------------------------------------- catching up, re-opening, alerts (found in review)

    private void registerFor(LocalDate day, Source source) {
        jdbc.update("INSERT INTO swing.raw_file_registry (source_code, business_date, file_path, file_size_bytes, sha256, load_status) VALUES (?,?,?,1,?,'DOWNLOADED')", source.code, day, "f-" + day, source.code + day + System.nanoTime());
    }

    private void rawPriceOn(LocalDate day) {
        jdbc.update("INSERT INTO swing.raw_nse_stock_prices (trade_date, symbol, series, isin, open_price, high_price, low_price, close_price, volume) VALUES (?,'ZZZ','EQ','INE0',1,1,1,1,1)", day);
    }

    @Test
    void tradingDaysMissedSinceTheLastProcessedDayAreProcessedFirstAndInOrder() throws Exception {
        LocalDate d24 = LocalDate.of(2026, 11, 24), d25 = LocalDate.of(2026, 11, 25);
        rawPriceOn(d24);                                              // the history was loaded up to the 24th
        when(calendar.nextTradingDay(d24)).thenReturn(d25);
        when(calendar.nextTradingDay(d25)).thenReturn(PREVIOUS);
        when(calendar.nextTradingDay(PREVIOUS)).thenReturn(DAY);
        when(calendar.previousTradingDay(any())).thenAnswer(i -> ((LocalDate) i.getArgument(0)).minusDays(1));
        for (LocalDate d : new LocalDate[]{d25, PREVIOUS}) {
            when(downloader.fetch(eq(Source.BHAVCOPY), eq(d))).thenReturn(Optional.of(new NseDownloader.Download(Source.BHAVCOPY, d, Path.of("b.zip"), 1, false)));
            registerFor(d, Source.BHAVCOPY);
            registerFor(d, Source.CORPORATE_ACTIONS);
        }
        when(runner.runAll(any())).thenReturn(List.of());
        var r = pipeline.runNight(DAY);
        assertEquals(SwingPipeline.State.DONE, r.state(), r.message());
        assertEquals(List.of(d25, PREVIOUS, DAY), jdbc.queryForList("SELECT business_date FROM swing.ops_job_run WHERE step_code = 'DOWNLOAD' ORDER BY job_run_id", java.sql.Date.class).stream().map(java.sql.Date::toLocalDate).toList());
        assertTrue(pipeline.isDone(d25) && pipeline.isDone(PREVIOUS) && pipeline.isDone(DAY));
        verify(downloader).fetchCorporateActions(eq(d24), any(), eq(DAY));                  // the announcements of the whole gap, asked for once, from the last processed day
    }

    @Test
    void aMissedDayThatCannotBeProcessedStopsEverythingAfterIt() throws Exception {
        LocalDate d24 = LocalDate.of(2026, 11, 24), d25 = LocalDate.of(2026, 11, 25);
        rawPriceOn(d24);
        when(calendar.nextTradingDay(d24)).thenReturn(d25);
        when(calendar.nextTradingDay(d25)).thenReturn(DAY);
        when(downloader.fetch(eq(Source.BHAVCOPY), eq(d25))).thenReturn(Optional.empty());
        var r = pipeline.runNight(DAY);
        assertEquals(SwingPipeline.State.WAITING, r.state());
        assertTrue(r.message().startsWith("catching up 2026-11-25"), r.message());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.ops_job_run WHERE business_date = ? AND step_code <> 'CA_SYNC'", Integer.class, DAY));
    }

    @Test
    void aGapOfManyWeeksNeedsAPerson() {
        rawPriceOn(LocalDate.of(2026, 1, 1));
        var r = pipeline.runNight(DAY);
        assertEquals(SwingPipeline.State.FAILED, r.state());
        assertTrue(r.message().contains("too far before"), r.message());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.ops_job_run", Integer.class));
    }

    @Test
    void moreMissedSessionsThanTheLimitNeedAPerson() throws Exception {
        pipeline.maxCatchUpDays = 3;
        LocalDate last = LocalDate.of(2026, 11, 20);
        rawPriceOn(last);
        when(calendar.nextTradingDay(any())).thenAnswer(i -> ((LocalDate) i.getArgument(0)).plusDays(1));
        when(calendar.previousTradingDay(any())).thenAnswer(i -> ((LocalDate) i.getArgument(0)).minusDays(1));
        for (LocalDate d = last.plusDays(1); d.isBefore(DAY); d = d.plusDays(1)) {
            when(downloader.fetch(eq(Source.BHAVCOPY), eq(d))).thenReturn(Optional.of(new NseDownloader.Download(Source.BHAVCOPY, d, Path.of("b.zip"), 1, false)));
            registerFor(d, Source.BHAVCOPY);
        }
        var r = pipeline.runNight(DAY);
        assertEquals(SwingPipeline.State.FAILED, r.state());
        assertTrue(r.message().contains("more than 3 trading days are missing"), r.message());
        assertEquals("NONE", step("DOWNLOAD"), "nothing of the day itself was started");
    }

    @Test
    void aFailedLoadReopensTheDownloadSoACorrectedFileIsFetchedAgain() throws Exception {
        jdbc.update("UPDATE swing.raw_file_registry SET load_status = 'REJECTED' WHERE source_code = 'NSE_BHAVCOPY'");
        assertEquals(SwingPipeline.State.FAILED, pipeline.runNight(DAY).state());
        assertEquals("FAILED", step("DOWNLOAD"));
        assertEquals(SwingPipeline.State.FAILED, pipeline.runNight(DAY).state());
        verify(downloader, times(2)).fetch(Source.BHAVCOPY, DAY);
    }

    @Test
    void theReplaysSettlementRaisesAnAlertForAPortfolioWithoutAStrategyRunExceptOnItsFirstDay() throws Exception {
        long strategy = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config LIMIT 1", Long.class);
        long old = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date) VALUES (?, 'OLD', 'PAPER', 1, '2026-01-01') RETURNING portfolio_id", Long.class, strategy);
        jdbc.update("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date) VALUES (?, 'NEW', 'PAPER', 1, ?)", strategy, DAY);
        when(engine.runPaperDay(anyLong(), any(), any())).thenReturn(new OrderEngine.DayResult(0, 0, 0, List.of("no completed signal run for 2026-11-26: strategy signals are not traded")));
        pipeline.execute("SETTLE", DAY);
        verify(alerts, times(1)).reportScheduledJobResult(eq("swing-no-signals"), eq(false), argThat((String t) -> t.contains("Portfolio " + old)), any());
    }

    @Test
    void positionsAreAdjustedBeforeTheDiaryRowSoACrashBetweenTheTwoIsRepaired() {
        long sec = secId("ORD");
        long action = jdbc.queryForObject("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, action_status) VALUES (?,?,'MANUAL','SPLIT','APPLIED') RETURNING corporate_action_id", Long.class, sec, DAY);
        jdbc.update("INSERT INTO swing.price_adjustment_config (security_id, ex_date, corporate_action_id, adjustment_factor, created_by) VALUES (?,?,?,0.5,'AUTO')", sec, DAY, action);
        pipeline.runNight(DAY);
        var order = inOrder(positions, builder);
        order.verify(positions).apply(any());
        order.verify(builder).recordAdjustment(any(), eq("AUTO"));
    }

    @Test
    void whenEveryOptionalFileIsPublishedTheDownloadSaysSo() throws Exception {
        when(downloader.fetch(eq(Source.INDEX), eq(DAY))).thenReturn(Optional.of(new NseDownloader.Download(Source.INDEX, DAY, Path.of("i.csv"), 2, false)));
        when(downloader.fetch(eq(Source.DELIVERY), eq(DAY))).thenReturn(Optional.of(new NseDownloader.Download(Source.DELIVERY, DAY, Path.of("d.dat"), 3, false)));
        pipeline.runNight(DAY);
        assertEquals("all files downloaded", jdbc.queryForObject("SELECT message FROM swing.ops_job_run WHERE step_code = 'DOWNLOAD'", String.class));
    }
}
