package com.trading.scanner.service.runtime;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.RuntimeAutomationProperties;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.config.provider.AngelOneProperties;
import com.trading.scanner.model.InstrumentMaster;
import com.trading.scanner.model.StockUniverse;
import com.trading.scanner.model.WorkflowStatus;
import com.trading.scanner.repository.InstrumentMasterRepository;
import com.trading.scanner.repository.StockUniverseRepository;
import com.trading.scanner.service.data.EodDataEntryService;
import com.trading.scanner.service.engine.VolumeBaselineService;
import com.trading.scanner.service.instrument.AngelOneInstrumentCatalogSyncService;
import com.trading.scanner.service.instrument.InstrumentMasterSyncService;
import com.trading.scanner.service.instrument.InstrumentTokenSyncService;
import com.trading.scanner.service.provider.angelone.AngelOneSessionService;
import com.trading.scanner.service.workflow.WorkflowStatusService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Slf4j
@Service
public class PreMarketWorkflowService {

    private final MarketCalendarService marketCalendarService;
    private final TradingCalendar tradingCalendar;
    private final RuntimeHousekeepingService runtimeHousekeepingService;
    private final AngelOneInstrumentCatalogSyncService catalogSyncService;
    private final InstrumentMasterSyncService instrumentMasterSyncService;
    private final AngelOneSessionService angelOneSessionService;
    private final InstrumentTokenSyncService instrumentTokenSyncService;
    private final StockUniverseRepository stockUniverseRepository;
    private final InstrumentMasterRepository instrumentMasterRepository;
    private final EodDataEntryService eodDataEntryService;
    private final VolumeBaselineService volumeBaselineService;
    private final RuntimeSettingService runtimeSettingService;
    private final WorkflowStatusService workflowStatusService;
    private final RuntimeAutomationService runtimeAutomationService;
    private final RuntimeAutomationProperties runtimeAutomationProperties;
    private final AngelOneProperties angelOneProperties;
    private final TimeProvider timeProvider;
    private final com.trading.scanner.service.data.EodReconciliationService eodReconciliationService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.trading.scanner.service.instrument.MarketIndexRegistry marketIndexRegistry;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.trading.scanner.repository.StockPriceRepository stockPriceRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RuntimeAlertService runtimeAlertService;

    public void setRuntimeAlertService(RuntimeAlertService runtimeAlertService) {
        this.runtimeAlertService = runtimeAlertService;
    }

    public void setMarketIndexRegistry(com.trading.scanner.service.instrument.MarketIndexRegistry registry) {
        this.marketIndexRegistry = registry;
    }

    public void setStockPriceRepository(com.trading.scanner.repository.StockPriceRepository repository) {
        this.stockPriceRepository = repository;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private NseFlagService nseFlagService;

    void setNseFlagService(NseFlagService nseFlagService) {
        this.nseFlagService = nseFlagService;
    }

    private final org.springframework.beans.factory.ObjectProvider<com.trading.scanner.risk.RiskEngine> riskEngineProvider;
    private final org.springframework.beans.factory.ObjectProvider<com.trading.scanner.position.PositionManagerService> positionManagerServiceProvider;
    private final org.springframework.beans.factory.ObjectProvider<com.trading.scanner.service.provider.angelone.AngelOneMarketDataProvider> angelOneMarketDataProvider;

    private final Object workflowLock = new Object();

    @org.springframework.beans.factory.annotation.Autowired
    public PreMarketWorkflowService(
            MarketCalendarService marketCalendarService,
            TradingCalendar tradingCalendar,
            RuntimeHousekeepingService runtimeHousekeepingService,
            AngelOneInstrumentCatalogSyncService catalogSyncService,
            InstrumentMasterSyncService instrumentMasterSyncService,
            AngelOneSessionService angelOneSessionService,
            InstrumentTokenSyncService instrumentTokenSyncService,
            StockUniverseRepository stockUniverseRepository,
            InstrumentMasterRepository instrumentMasterRepository,
            EodDataEntryService eodDataEntryService,
            VolumeBaselineService volumeBaselineService,
            RuntimeSettingService runtimeSettingService,
            WorkflowStatusService workflowStatusService,
            RuntimeAutomationService runtimeAutomationService,
            RuntimeAutomationProperties runtimeAutomationProperties,
            AngelOneProperties angelOneProperties,
            TimeProvider timeProvider,
            com.trading.scanner.service.data.EodReconciliationService eodReconciliationService,
            org.springframework.beans.factory.ObjectProvider<com.trading.scanner.risk.RiskEngine> riskEngineProvider,
            org.springframework.beans.factory.ObjectProvider<com.trading.scanner.position.PositionManagerService> positionManagerServiceProvider,
            org.springframework.beans.factory.ObjectProvider<com.trading.scanner.service.provider.angelone.AngelOneMarketDataProvider> angelOneMarketDataProvider) {
        this.marketCalendarService = marketCalendarService;
        this.tradingCalendar = tradingCalendar;
        this.runtimeHousekeepingService = runtimeHousekeepingService;
        this.catalogSyncService = catalogSyncService;
        this.instrumentMasterSyncService = instrumentMasterSyncService;
        this.angelOneSessionService = angelOneSessionService;
        this.instrumentTokenSyncService = instrumentTokenSyncService;
        this.stockUniverseRepository = stockUniverseRepository;
        this.instrumentMasterRepository = instrumentMasterRepository;
        this.eodDataEntryService = eodDataEntryService;
        this.volumeBaselineService = volumeBaselineService;
        this.runtimeSettingService = runtimeSettingService;
        this.workflowStatusService = workflowStatusService;
        this.runtimeAutomationService = runtimeAutomationService;
        this.runtimeAutomationProperties = runtimeAutomationProperties;
        this.angelOneProperties = angelOneProperties;
        this.timeProvider = timeProvider;
        this.eodReconciliationService = eodReconciliationService;
        this.riskEngineProvider = riskEngineProvider;
        this.positionManagerServiceProvider = positionManagerServiceProvider;
        this.angelOneMarketDataProvider = angelOneMarketDataProvider;
    }

    // Convenience constructor for tests and backward compatibility
    public PreMarketWorkflowService(
            MarketCalendarService marketCalendarService,
            TradingCalendar tradingCalendar,
            RuntimeHousekeepingService runtimeHousekeepingService,
            AngelOneInstrumentCatalogSyncService catalogSyncService,
            InstrumentMasterSyncService instrumentMasterSyncService,
            AngelOneSessionService angelOneSessionService,
            InstrumentTokenSyncService instrumentTokenSyncService,
            StockUniverseRepository stockUniverseRepository,
            InstrumentMasterRepository instrumentMasterRepository,
            EodDataEntryService eodDataEntryService,
            VolumeBaselineService volumeBaselineService,
            RuntimeSettingService runtimeSettingService,
            WorkflowStatusService workflowStatusService,
            RuntimeAutomationService runtimeAutomationService,
            RuntimeAutomationProperties runtimeAutomationProperties,
            AngelOneProperties angelOneProperties,
            TimeProvider timeProvider,
            com.trading.scanner.service.data.EodReconciliationService eodReconciliationService) {
        this(marketCalendarService, tradingCalendar, runtimeHousekeepingService, catalogSyncService,
                instrumentMasterSyncService, angelOneSessionService, instrumentTokenSyncService,
                stockUniverseRepository, instrumentMasterRepository, eodDataEntryService,
                volumeBaselineService, runtimeSettingService, workflowStatusService,
                runtimeAutomationService, runtimeAutomationProperties, angelOneProperties,
                timeProvider, eodReconciliationService, null, null, null);
    }

    /**
     * 07:00 AM Morning Maintenance Chain:
     * 1. Startup Bootstrap Verification (Fail-closed if runtime-bootstrap-complete
     * is not SUCCESS)
     * 2. trading-day-init (Checks holiday calendar, updates runtime.process.date;
     * skips if weekend/holiday)
     * 3. premarket-housekeeping (Purges candles, signals, snapshots beyond
     * retention days & clears memory)
     */
    public WorkflowResult runMorningMaintenance() {
        synchronized (workflowLock) {
            LocalDate today = timeProvider.today();

            // Prerequisite: Verify one-time startup bootstrap is complete
            if (!workflowStatusService
                    .isSuccessfulActiveStartupWorkflow(WorkflowStatusService.RUNTIME_BOOTSTRAP_COMPLETE)) {
                throw new IllegalStateException(
                        "Morning maintenance blocked: Startup bootstrap sequence is not complete");
            }

            // Refresh official NSE holiday calendar
            try {
                marketCalendarService.refreshFromOfficialSourceIfDue(timeProvider.nowDateTime());
            } catch (Exception ex) {
                log.warn("Official NSE holiday refresh failed during morning maintenance: {}", ex.getMessage());
            }

            // Daily NSE flags (F&O ban, corporate actions, results meetings): independent of the holiday refresh
            // and of each other; a failure is logged inside and never blocks the day.
            if (nseFlagService != null && tradingCalendar.isTradingDay(today)) {
                try {
                    nseFlagService.refresh(today);
                } catch (Exception ex) {
                    log.error("NSE flag refresh failed during morning maintenance: {}", ex.getMessage(), ex);
                }
            }

            if (!tradingCalendar.isTradingDay(today)) {
                log.info(
                        "Today ({}) is not a trading day (Weekend / NSE Holiday). Skipping daily pre-market workflows.",
                        today);
                return skipped(WorkflowStatusService.TRADING_DAY_INIT, today,
                        "Non-trading day. Daily workflows skipped.");
            }

            // Step 1: trading-day-init
            WorkflowStatus dayInit = executeStage(WorkflowStatusService.TRADING_DAY_INIT, today, null, () -> {
                runtimeSettingService.setProcessDate(today);

                // Fail-safe daily reset for Risk Engine and Position Manager
                try {
                    com.trading.scanner.risk.RiskEngine re = riskEngineProvider != null ? riskEngineProvider.getIfAvailable() : null;
                    if (re != null) {
                        re.resetForNewDay(today);
                    }
                } catch (Exception ex) {
                    log.error("RiskEngine resetForNewDay FAILED: {}", ex.getMessage(), ex);
                    throw new IllegalStateException("trading-day-init failed: risk reset failed", ex);
                }

                try {
                    com.trading.scanner.position.PositionManagerService pms = positionManagerServiceProvider != null
                            ? positionManagerServiceProvider.getIfAvailable() : null;
                    if (pms != null) {
                        pms.resetForNewDay(today);
                    }
                } catch (Exception ex) {
                    log.error("PositionManagerService resetForNewDay FAILED: {}", ex.getMessage(), ex);
                    throw new IllegalStateException("trading-day-init failed: position manager reset failed", ex);
                }

                return "Trading day initialized successfully for date: " + today;
            });

            // Step 2: premarket-housekeeping (Chained to trading-day-init)
            executeStage(WorkflowStatusService.PREMARKET_HOUSEKEEPING, today, dayInit.getWorkflowId(), () -> {
                RuntimeHousekeepingService.HousekeepingResult result = runtimeHousekeepingService.runHousekeeping();
                return "Housekeeping completed. deletedCandles="
                        + (result.deletedOneMinuteCandles() + result.deletedFiveMinuteCandles()
                                + result.deletedFifteenMinuteCandles())
                        + ", deletedSignals=" + result.deletedLiveSignals();
            });

            return complete(WorkflowStatusService.PREMARKET_HOUSEKEEPING, today,
                    "Morning maintenance chain completed successfully");
        }
    }

    /**
     * 08:00 AM Pre-Market Data Preparation Chain:
     * 3. premarket-catalog-sync (Catalog download, NIFTY check, session login,
     * token sync)
     * 4. premarket-universe-sync (Reconcile stock_universe with instrument_master +
     * prior day EOD completeness)
     * 5. premarket-morning-reference (Compute CPR, ADR, resistance, volume
     * baselines)
     */
    public WorkflowResult runPreMarketDataPipeline() {
        synchronized (workflowLock) {
            LocalDate today = timeProvider.today();

            if (!tradingCalendar.isTradingDay(today)) {
                return skipped(WorkflowStatusService.PREMARKET_CATALOG_SYNC, today,
                        "Non-trading day. Data pipeline skipped.");
            }

            // Prerequisite: Verify both morning maintenance steps succeeded for today
            if (!workflowStatusService.isSuccessfulActiveDailyWorkflow(WorkflowStatusService.TRADING_DAY_INIT,
                    WorkflowStatusService.PREMARKET_GROUP, today.toString())) {
                throw new IllegalStateException(
                        "Pre-market data pipeline blocked: trading-day-init is not SUCCESS for today (" + today + ")");
            }

            if (!workflowStatusService.isSuccessfulActiveDailyWorkflow(WorkflowStatusService.PREMARKET_HOUSEKEEPING,
                    WorkflowStatusService.PREMARKET_GROUP, today.toString())) {
                throw new IllegalStateException(
                        "Pre-market data pipeline blocked: premarket-housekeeping is not SUCCESS for today (" + today
                                + ")");
            }

            // Step 3: premarket-catalog-sync
            WorkflowStatus catalogStep = executeStage(WorkflowStatusService.PREMARKET_CATALOG_SYNC, today, null, () -> {
                if (!angelOneProperties.enabled()) {
                    throw new IllegalStateException("Angel One provider is disabled");
                }

                AngelOneInstrumentCatalogSyncService.CatalogSyncResult catalogResult = catalogSyncService
                        .syncNseCatalog();
                if (catalogResult == null || catalogResult.importedRecords() == 0 || !catalogResult.niftyImported()) {
                    throw new IllegalStateException("Instrument catalog synchronization failed or missing NIFTY");
                }

                int requiredChanges = instrumentMasterSyncService.ensureRequiredMarketReferences();

                // Authenticate broker session early
                angelOneSessionService.createSessionTokens();

                // Sync active instruments tokens
                InstrumentTokenSyncService.TokenSyncResult tokenResult = instrumentTokenSyncService
                        .syncActiveInstruments();
                if (tokenResult == null || tokenResult.failed() > 0) {
                    throw new IllegalStateException("Token synchronization failed. failed="
                            + (tokenResult != null ? tokenResult.failed() : "null"));
                }

                return "Catalog synced (imported=" + catalogResult.importedRecords() + "), market references verified ("
                        + requiredChanges + "), tokens mapped (" + tokenResult.mapped() + ")";
            });

            // Step 4: premarket-universe-sync (Chained to premarket-catalog-sync)
            WorkflowStatus universeStep = executeStage(WorkflowStatusService.PREMARKET_UNIVERSE_SYNC, today,
                    catalogStep.getWorkflowId(), () -> {
                        LocalDate prevDay = tradingCalendar.previousTradingDay(today);
                        LocalTime nowTime = timeProvider.nowDateTime().toLocalTime();

                        // Auto-catchup prior day EOD reconciliation if evening runs were missed or
                        // incomplete, strictly before 08:50 AM (prior to NSE pre-open quote state
                        // transition)
                        if (nowTime.isBefore(LocalTime.of(8, 50)) && eodReconciliationService != null) {
                            try {
                                eodReconciliationService.reconcilePreviousTradingDay();
                            } catch (Exception ex) {
                                log.warn("Auto-catchup EOD reconciliation for {} had issues: {}", prevDay,
                                        ex.getMessage());
                            }
                        } else if (!nowTime.isBefore(LocalTime.of(8, 50))) {
                            log.warn(
                                    "Skipping prior day EOD auto-catchup for {} because current time ({}) is at or after 08:50 AM pre-open safety cutoff",
                                    prevDay, nowTime);
                        }

                        List<StockUniverse> universe = stockUniverseRepository.findAll();
                        List<String> untradableSymbols = new ArrayList<>();
                        List<String> promotedSymbols = new ArrayList<>();
                        int activeCount = 0;
                        int tradableCount = 0;

                        for (StockUniverse stock : universe) {
                            String exchange = stock.getExchange() != null ? stock.getExchange().name() : "NSE";
                            InstrumentMaster inst = instrumentMasterRepository
                                    .findBySymbolAndExchange(stock.getSymbol(), exchange).orElse(null);

                            // Reconcile with instrument_master
                            if (inst == null || !Boolean.TRUE.equals(inst.getIsActive())) {
                                stock.setIsActive(false);
                                stock.setIsTradable(false);
                                stockUniverseRepository.save(stock);
                                continue;
                            }

                            if (Boolean.TRUE.equals(stock.getIsActive())) {
                                activeCount++;

                                boolean isIndex = marketIndexRegistry != null && marketIndexRegistry.isRegisteredIndex(stock.getSymbol());
                                boolean hasValidMaster = Boolean.TRUE.equals(inst.getIsActive());
                                boolean eodComplete = eodDataEntryService.isSuccessful(stock.getSymbol(), exchange, prevDay);
                                long historyBars = stockPriceRepository != null
                                        ? stockPriceRepository.countBySymbolAndDateLessThanEqual(stock.getSymbol(), prevDay)
                                        : 20L;
                                boolean has20DaysHistory = historyBars >= 20;

                                if (!isIndex && hasValidMaster && eodComplete && has20DaysHistory) {
                                    if (!Boolean.TRUE.equals(stock.getIsTradable())) {
                                        stock.setIsTradable(true);
                                        stockUniverseRepository.save(stock);
                                        promotedSymbols.add(stock.getSymbol());
                                    }
                                    tradableCount++;
                                } else {
                                    if (Boolean.TRUE.equals(stock.getIsTradable())) {
                                        stock.setIsTradable(false);
                                        stockUniverseRepository.save(stock);
                                        untradableSymbols.add(stock.getSymbol());
                                    }
                                }
                            }
                        }

                        if (!promotedSymbols.isEmpty()) {
                            log.info("Promoted {} symbols to isTradable=true (EOD verified + >=20 days history): {}",
                                    promotedSymbols.size(), String.join(", ", promotedSymbols));
                        }
                        if (!untradableSymbols.isEmpty()) {
                            log.warn("Demoted {} symbols to isTradable=false due to incomplete EOD data or <20 days history for {}: {}",
                                    untradableSymbols.size(), prevDay, String.join(", ", untradableSymbols));
                        }

                        return "Universe reconciled. active=" + activeCount + ", tradable=" + tradableCount
                                + ", promoted=" + promotedSymbols.size() + ", demoted=" + untradableSymbols.size();
                    });

            // Step 5: premarket-morning-reference (Chained to premarket-universe-sync)
            executeStage(WorkflowStatusService.PREMARKET_MORNING_REFERENCE, today, universeStep.getWorkflowId(), () -> {
                LocalDate prevDay = tradingCalendar.previousTradingDay(today);
                VolumeBaselineService.PreCalculationResult baselineResult = volumeBaselineService
                        .preCalculateForCompletedTradingDay(prevDay);
                if (baselineResult.processedSymbols() == 0) {
                    // Do not fail the stage: a FAILED stage blocks premarket-live-start and therefore the
                    // websocket feed and data capture. Trading is blocked per symbol (missing volX rejects).
                    String warning = "NO VOLUME BASELINES for " + today + ": baseline pre-calculation for " + prevDay
                            + " processed 0 symbols (" + baselineResult.message()
                            + "). volX will be missing, so FCHB will reject every candidate today.";
                    log.error("[BASELINE_EMPTY] {}", warning);
                    if (runtimeAlertService != null) {
                        runtimeAlertService.reportEmptyVolumeBaselines(today, prevDay, warning);
                    }
                    return "WARNING: " + warning;
                }
                return "Morning baselines pre-calculated for " + prevDay + ". processedSymbols="
                        + baselineResult.processedSymbols();
            });

            return complete(WorkflowStatusService.PREMARKET_MORNING_REFERENCE, today,
                    "Pre-market data preparation pipeline completed successfully");
        }
    }

    /**
     * 08:55 AM Final Pre-Market Live Start Gate:
     * 6. premarket-live-start (Verifies all 5 prior steps SUCCESS, connects
     * WebSocket & subscribes)
     */
    public WorkflowResult startLiveRuntime() {
        synchronized (workflowLock) {
            LocalDate today = timeProvider.today();

            if (!tradingCalendar.isTradingDay(today)) {
                return skipped(WorkflowStatusService.PREMARKET_LIVE_START, today,
                        "Non-trading day. Live start skipped.");
            }

            if (!runtimeAutomationProperties.getLive().isAutoRun()) {
                return skipped(WorkflowStatusService.PREMARKET_LIVE_START, today, "Live runtime auto-run is disabled");
            }

            // Verify all previous 5 steps for today are SUCCESS
            String dateStr = today.toString();
            List<String> requiredStages = List.of(
                    WorkflowStatusService.TRADING_DAY_INIT,
                    WorkflowStatusService.PREMARKET_HOUSEKEEPING,
                    WorkflowStatusService.PREMARKET_CATALOG_SYNC,
                    WorkflowStatusService.PREMARKET_UNIVERSE_SYNC,
                    WorkflowStatusService.PREMARKET_MORNING_REFERENCE);

            for (String stage : requiredStages) {
                if (!workflowStatusService.isSuccessfulActiveDailyWorkflow(stage, WorkflowStatusService.PREMARKET_GROUP,
                        dateStr)) {
                    throw new IllegalStateException("Live runtime start blocked: prerequisite stage [" + stage
                            + "] is not SUCCESS for today (" + dateStr + ")");
                }
            }

            // Step 6: premarket-live-start
            executeStage(WorkflowStatusService.PREMARKET_LIVE_START, today, null, () -> {
                RuntimeAutomationService.RuntimeActionResult result = runtimeAutomationService.connectAndSubscribe();
                if (!result.websocketConnected()) {
                    throw new IllegalStateException("WebSocket connection failed: " + result.message());
                }

                // Synchronize live opening trading capital from Angel One RMS
                try {
                    com.trading.scanner.risk.RiskEngine re = riskEngineProvider != null ? riskEngineProvider.getIfAvailable() : null;
                    com.trading.scanner.service.provider.angelone.AngelOneMarketDataProvider dp = angelOneMarketDataProvider != null ? angelOneMarketDataProvider.getIfAvailable() : null;
                    if (re != null && dp != null && dp.isAvailable()) {
                        com.trading.scanner.service.provider.angelone.dto.AngelOneMarketDtos.AngelOneRmsResponse rms = dp.fetchLiveRmsLimits();
                        if (rms != null && rms.data() != null) {
                            Double liveCash = rms.data().getAvailableCashAsDouble();
                            if (liveCash != null && liveCash > 0.0) {
                                re.syncBrokerCapital(com.trading.scanner.risk.model.PortfolioMode.LIVE, liveCash);
                                log.info("Synchronized LIVE portfolio capital from Angel One RMS: Rs. {}", liveCash);
                            }
                        }
                    }
                } catch (Exception ex) {
                    log.warn("Angel One RMS live capital sync warning: {}", ex.getMessage());
                }

                return "Live WebSocket connected and active universe subscribed successfully: " + result.message();
            });

            WorkflowResult runResult = complete(WorkflowStatusService.PREMARKET_LIVE_START, today, "Live runtime started successfully");

            runtimeAutomationService.markMarketHoursRunningIfApplicable();

            return runResult;
        }
    }

    /**
     * Checks time of day and catches up any missed pre-market workflow stages in
     * sequence.
     */
    public void catchUpPreMarketWorkflowsIfDue() {
        synchronized (workflowLock) {
            LocalDate today = timeProvider.today();
            if (!tradingCalendar.isTradingDay(today)) {
                return;
            }

            java.time.LocalTime now = timeProvider.nowDateTime().toLocalTime();

            // 1. Morning Maintenance (due >= 07:00 AM)
            if (!now.isBefore(java.time.LocalTime.of(7, 0))) {
                boolean maintenanceDone = workflowStatusService.isSuccessfulActiveDailyWorkflow(
                        WorkflowStatusService.PREMARKET_HOUSEKEEPING,
                        WorkflowStatusService.PREMARKET_GROUP,
                        today.toString());
                if (!maintenanceDone) {
                    log.info("Auto-catching up morning maintenance for date={}", today);
                    try {
                        runMorningMaintenance();
                    } catch (Exception ex) {
                        log.warn("Morning maintenance auto-catchup failed: {}", ex.getMessage(), ex);
                    }
                }
            }

            // 2. Pre-Market Data Pipeline (due >= 08:00 AM)
            if (!now.isBefore(java.time.LocalTime.of(8, 0))) {
                boolean pipelineDone = workflowStatusService.isSuccessfulActiveDailyWorkflow(
                        WorkflowStatusService.PREMARKET_MORNING_REFERENCE,
                        WorkflowStatusService.PREMARKET_GROUP,
                        today.toString());
                if (!pipelineDone) {
                    log.info("Auto-catching up pre-market data pipeline for date={}", today);
                    try {
                        runPreMarketDataPipeline();
                    } catch (Exception ex) {
                        log.warn("Pre-market data pipeline auto-catchup failed: {}", ex.getMessage(), ex);
                    }
                }
            }

            // 3. Live Start Gate (due >= 08:55 AM until market close 15:30)
            if (!now.isBefore(java.time.LocalTime.of(8, 55)) && now.isBefore(java.time.LocalTime.of(15, 30))) {
                boolean liveStartDone = workflowStatusService.isSuccessfulActiveDailyWorkflow(
                        WorkflowStatusService.PREMARKET_LIVE_START,
                        WorkflowStatusService.PREMARKET_GROUP,
                        today.toString());
                if (!liveStartDone) {
                    log.info("Auto-catching up live runtime start for date={}", today);
                    try {
                        startLiveRuntime();
                    } catch (Exception ex) {
                        log.warn("Live runtime start auto-catchup failed: {}", ex.getMessage(), ex);
                    }
                }
            }
        }
    }

    private WorkflowStatus executeStage(String stageName, LocalDate date, UUID dependsOnId, StageAction action) {
        String dateStr = date.toString();
        WorkflowStatus workflow = workflowStatusService.prepareForDaily(
                stageName,
                WorkflowStatusService.PREMARKET_GROUP,
                dateStr,
                dependsOnId);

        if (workflow.getStatus() == WorkflowStatus.Status.SUCCESS) {
            log.info("Daily stage [{}] already SUCCESS for date={}", stageName, dateStr);
            return workflow;
        }

        WorkflowStatus running = workflowStatusService.markRunning(workflow.getWorkflowId());
        try {
            String message = action.execute();
            WorkflowStatus success = workflowStatusService.markSuccess(running.getWorkflowId(), message);
            log.info("Daily stage [{}] completed successfully for date={}: {}", stageName, dateStr, message);
            return success;
        } catch (Exception ex) {
            workflowStatusService.markFailed(running.getWorkflowId(), "Daily stage failed: " + stageName, ex);
            log.error("Daily stage [{}] failed for date={}: {}", stageName, dateStr, ex.getMessage(), ex);
            throw new IllegalStateException("Daily stage [" + stageName + "] failed for date=" + dateStr, ex);
        }
    }

    private WorkflowResult complete(String stage, LocalDate date, String message) {
        return new WorkflowResult(stage, date, "COMPLETE", message);
    }

    private WorkflowResult skipped(String stage, LocalDate date, String message) {
        return new WorkflowResult(stage, date, "SKIPPED", message);
    }

    public record WorkflowResult(
            String stage,
            LocalDate workflowDate,
            String status,
            String message) {
    }

    @FunctionalInterface
    private interface StageAction {
        String execute() throws Exception;
    }
}