package com.trading.scanner.service.runtime;

import com.trading.scanner.config.RuntimeAutomationProperties;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.model.WorkflowStatus;
import com.trading.scanner.service.data.LiveMarketCandleService;
import com.trading.scanner.service.provider.angelone.AngelOneSessionService;
import com.trading.scanner.service.provider.angelone.AngelOneWebSocketService;
import com.trading.scanner.service.provider.angelone.UniverseWebSocketSubscriptionService;
import com.trading.scanner.service.provider.angelone.WebSocketFrameCaptureService;
import com.trading.scanner.service.workflow.WorkflowStatusService;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.UUID;

@Service
@Slf4j
public class RuntimeAutomationService {

        private static final String UPDATED_BY_SYSTEM = "system";

        private static final String KEY_LIFECYCLE_STATE = "runtime.lifecycle.state";

        private static final String KEY_LAST_STARTUP_AT = "runtime.last.startup.at";

        private static final String KEY_LAST_SHUTDOWN_AT = "runtime.last.shutdown.at";

        private static final String KEY_LAST_SHUTDOWN_GRACEFUL = "runtime.last.shutdown.graceful";

        private static final String KEY_LAST_SHUTDOWN_MESSAGE = "runtime.last.shutdown.message";

        private static final String STATE_STARTING = "STARTING";

        private static final String STATE_RUNNING = "RUNNING";

        private static final String STATE_STOPPING = "STOPPING";

        private static final String STATE_STOPPED = "STOPPED";

        private final AngelOneSessionService angelOneSessionService;

        private final AngelOneWebSocketService angelOneWebSocketService;

        private final UniverseWebSocketSubscriptionService universeWebSocketSubscriptionService;

        private final LiveMarketCandleService liveMarketCandleService;

        private final WebSocketFrameCaptureService webSocketFrameCaptureService;

        private final RuntimeSettingService runtimeSettingService;

        private final RuntimeAutomationProperties runtimeAutomationProperties;

        private final RuntimeReadinessService runtimeReadinessService;

        private final RuntimeBootstrapService runtimeBootstrapService;

        private final TimeProvider timeProvider;

        private final WorkflowStatusService workflowStatusService;

        private final org.springframework.beans.factory.ObjectProvider<MarketQuoteSyncService> marketQuoteSyncServiceProvider;

        @org.springframework.beans.factory.annotation.Autowired
        public RuntimeAutomationService(
                        AngelOneSessionService angelOneSessionService,
                        AngelOneWebSocketService angelOneWebSocketService,
                        UniverseWebSocketSubscriptionService universeWebSocketSubscriptionService,
                        LiveMarketCandleService liveMarketCandleService,
                        WebSocketFrameCaptureService webSocketFrameCaptureService,
                        RuntimeSettingService runtimeSettingService,
                        RuntimeAutomationProperties runtimeAutomationProperties,
                        RuntimeReadinessService runtimeReadinessService,
                        RuntimeBootstrapService runtimeBootstrapService,
                        TimeProvider timeProvider,
                        WorkflowStatusService workflowStatusService,
                        org.springframework.beans.factory.ObjectProvider<MarketQuoteSyncService> marketQuoteSyncServiceProvider) {
                this.angelOneSessionService = angelOneSessionService;
                this.angelOneWebSocketService = angelOneWebSocketService;
                this.universeWebSocketSubscriptionService = universeWebSocketSubscriptionService;
                this.liveMarketCandleService = liveMarketCandleService;
                this.webSocketFrameCaptureService = webSocketFrameCaptureService;
                this.runtimeSettingService = runtimeSettingService;
                this.runtimeAutomationProperties = runtimeAutomationProperties;
                this.runtimeReadinessService = runtimeReadinessService;
                this.runtimeBootstrapService = runtimeBootstrapService;
                this.timeProvider = timeProvider;
                this.workflowStatusService = workflowStatusService;
                this.marketQuoteSyncServiceProvider = marketQuoteSyncServiceProvider;
        }

        // Convenience constructor for tests and backward compatibility
        public RuntimeAutomationService(
                        AngelOneSessionService angelOneSessionService,
                        AngelOneWebSocketService angelOneWebSocketService,
                        UniverseWebSocketSubscriptionService universeWebSocketSubscriptionService,
                        LiveMarketCandleService liveMarketCandleService,
                        WebSocketFrameCaptureService webSocketFrameCaptureService,
                        RuntimeSettingService runtimeSettingService,
                        RuntimeAutomationProperties runtimeAutomationProperties,
                        RuntimeReadinessService runtimeReadinessService,
                        RuntimeBootstrapService runtimeBootstrapService,
                        TimeProvider timeProvider,
                        WorkflowStatusService workflowStatusService) {
                this(angelOneSessionService, angelOneWebSocketService, universeWebSocketSubscriptionService,
                                liveMarketCandleService, webSocketFrameCaptureService, runtimeSettingService,
                                runtimeAutomationProperties, runtimeReadinessService, runtimeBootstrapService,
                                timeProvider, workflowStatusService, null);
        }

        private volatile LocalDateTime nextWebsocketCloseCheckAt;

        private volatile String startupRecoveryWarning;

        private volatile LocalDateTime lastRecoveryAttemptAt;

        private volatile LocalDateTime lastRecoverySuccessAt;

        private volatile LocalDateTime lastRecoveryFailureAt;

        private volatile String lastRecoveryMessage;

        private final java.util.concurrent.atomic.AtomicBoolean watchdogHold = new java.util.concurrent.atomic.AtomicBoolean(false);
        private volatile LocalDateTime watchdogSuspendedUntil;

        public void acquireWatchdogHold() {
                this.watchdogHold.set(true);
                log.info("Runtime watchdog placed on HOLD for workflow restart");
        }

        public void releaseWatchdogHold() {
                this.watchdogHold.set(false);
                this.watchdogSuspendedUntil = null;
                log.info("Runtime watchdog HOLD released; normal monitoring resumed");
        }

        public boolean isWatchdogHeld() {
                return watchdogHold.get();
        }

        public void suspendWatchdogUntil(LocalDateTime until) {
                this.watchdogSuspendedUntil = until;
                log.info("Runtime watchdog suspended until {}", until);
        }

        public void resumeWatchdog() {
                releaseWatchdogHold();
        }

        public boolean isWatchdogSuspended(LocalDateTime now) {
                return isWatchdogHeld() || (watchdogSuspendedUntil != null && now.isBefore(watchdogSuspendedUntil));
        }

        public RuntimeActionResult warmUpBrokerSession() {

                AngelOneSessionService.SessionWarmupResult result = angelOneSessionService.warmUpSession();

                return new RuntimeActionResult(
                                "BROKER_SESSION_WARMUP",
                                angelOneWebSocketService.status().connected(),
                                0,
                                liveMarketCandleService.openCandles().size(),
                                result.message());
        }

        public RuntimeActionResult connectAndSubscribe() {

                RuntimeActionResult blocked = liveReadinessBlocked();

                if (blocked != null) {
                        return blocked;
                }

                webSocketFrameCaptureService.clear();

                AngelOneWebSocketService.Status websocketStatus = angelOneWebSocketService.connect();

                UniverseWebSocketSubscriptionService.SubscriptionResult subscriptionResult = universeWebSocketSubscriptionService
                                .subscribeActiveUniverse(
                                                runtimeSettingService.subscriptionMode());

                if (websocketStatus.connected()) {
                        markMarketHoursRunningIfApplicable();
                }

                return new RuntimeActionResult(
                                "CONNECT_AND_SUBSCRIBE",
                                websocketStatus.connected(),
                                subscriptionResult.processedSubscriptions(),
                                liveMarketCandleService.openCandles().size(),
                                "Connected websocket and subscribed active universe");
        }

        public RuntimeActionResult flushAndDisconnect() {

                LiveMarketCandleService.FlushResult flushResult = liveMarketCandleService.flushOpenCandles();

                AngelOneWebSocketService.Status websocketStatus = angelOneWebSocketService.disconnect();

                nextWebsocketCloseCheckAt = null;

                LocalDateTime now = timeProvider.nowDateTime();
                LocalTime disconnectCheckTime = runtimeSettingService != null
                                ? runtimeSettingService.websocketDisconnectTime()
                                : LocalTime.of(15, 30);
                if (disconnectCheckTime != null && !now.toLocalTime().isBefore(disconnectCheckTime)) {
                        markMarketHoursCompletedIfApplicable(now.toLocalDate());
                }

                return new RuntimeActionResult(
                                "FLUSH_AND_DISCONNECT",
                                websocketStatus.connected(),
                                0,
                                flushResult.flushed(),
                                "Flushed live candles and disconnected websocket");
        }

        public RuntimeActionResult clearBrokerSession() {

                AngelOneSessionService.SessionClearResult result = angelOneSessionService.clearCachedSession();

                return new RuntimeActionResult(
                                "BROKER_SESSION_CLEAR",
                                angelOneWebSocketService.status().connected(),
                                0,
                                liveMarketCandleService.openCandles().size(),
                                result.message());
        }

        public RuntimeActionResult reconcileStartupState() {

                LocalDateTime now = timeProvider.nowDateTime();

                LocalTime currentTime = now.toLocalTime();

                String previousLifecycleState = runtimeSettingService.getString(
                                KEY_LIFECYCLE_STATE,
                                STATE_STOPPED);

                String previousShutdownAt = runtimeSettingService.getString(
                                KEY_LAST_SHUTDOWN_AT,
                                "");

                String previousShutdownGraceful = runtimeSettingService.getString(
                                KEY_LAST_SHUTDOWN_GRACEFUL,
                                "true");

                markLifecycleState(
                                STATE_STARTING);

                recordStartup(now);

                if (!STATE_STOPPED.equals(
                                previousLifecycleState)
                                || !"true".equalsIgnoreCase(
                                                previousShutdownGraceful)) {

                        startupRecoveryWarning = "Previous runtime ended uncleanly. previousLifecycleState="
                                        + previousLifecycleState
                                        + ", previousShutdownAt="
                                        + previousShutdownAt;

                        log.warn(startupRecoveryWarning);

                } else {
                        startupRecoveryWarning = null;
                }

                if (!runtimeReadinessService.isTradingDay(
                                now.toLocalDate())) {

                        markLifecycleState(
                                        STATE_RUNNING);

                        return new RuntimeActionResult(
                                        "STARTUP_RECONCILE",
                                        angelOneWebSocketService.status().connected(),
                                        0,
                                        liveMarketCandleService.openCandles().size(),
                                        "Startup reconcile completed. Non-trading day detected");
                }

                RuntimeActionResult blocked = liveReadinessBlocked();

                if (blocked != null) {

                        markLifecycleState(
                                        STATE_RUNNING);

                        return new RuntimeActionResult(
                                        "STARTUP_WAITING_FOR_BOOTSTRAP",
                                        false,
                                        0,
                                        liveMarketCandleService.openCandles().size(),
                                        blocked.message());
                }

                LocalTime loginTime = runtimeSettingService.loginTime();

                LocalTime websocketConnectTime = runtimeSettingService.websocketConnectTime();

                LocalTime websocketDisconnectTime = runtimeSettingService.websocketDisconnectTime();

                LocalTime brokerDisconnectTime = runtimeSettingService.angeloneDisconnectTime();

                boolean warmed = false;

                boolean connected = false;

                if (!currentTime.isBefore(loginTime)
                                && currentTime.isBefore(brokerDisconnectTime)) {

                        if (!angelOneSessionService
                                        .sessionStatus()
                                        .cachedSessionPresent()) {

                                warmUpBrokerSession();

                                warmed = true;
                        }
                }

                if (!currentTime.isBefore(websocketConnectTime)
                                && currentTime.isBefore(websocketDisconnectTime)) {

                        if (!angelOneWebSocketService.status().connected()) {

                                if (!angelOneSessionService
                                                .sessionStatus()
                                                .cachedSessionPresent()) {

                                        warmUpBrokerSession();

                                        warmed = true;
                                }

                                RuntimeActionResult result = connectAndSubscribe();

                                connected = result.websocketConnected();
                        }
                }

                markLifecycleState(
                                STATE_RUNNING);

                return new RuntimeActionResult(
                                "STARTUP_RECONCILE",
                                angelOneWebSocketService.status().connected(),
                                0,
                                liveMarketCandleService.openCandles().size(),
                                "Startup reconcile completed. warmedSession="
                                                + warmed
                                                + ", connectedWebsocket="
                                                + connected);
        }

        public RuntimeActionResult recoverLiveRuntimeIfNeeded() {

                LocalDateTime now = timeProvider.nowDateTime();

                if (isWatchdogSuspended(now)) {
                        return noAction(
                                        "Skipped live recovery because watchdog is temporarily suspended for workflow restart until "
                                                        + watchdogSuspendedUntil);
                }

                if (!runtimeAutomationProperties
                                .getLive()
                                .isAutoRun()) {

                        return noAction(
                                        "Skipped live recovery because auto-run is disabled");
                }

                if (!runtimeAutomationProperties
                                .getLive()
                                .isAutoRecover()) {

                        return noAction(
                                        "Skipped live recovery because auto-recover is disabled");
                }

                if (!runtimeReadinessService.isTradingDay(
                                now.toLocalDate())) {

                        return noAction(
                                        "Skipped live recovery because today is not a trading day");
                }

                RuntimeActionResult blocked = liveReadinessBlocked();

                if (blocked != null) {
                        return blocked;
                }

                LocalTime currentTime = now.toLocalTime();

                LocalTime websocketConnectTime = runtimeSettingService.websocketConnectTime();

                LocalTime websocketDisconnectTime = runtimeSettingService.websocketDisconnectTime();

                if (currentTime.isBefore(websocketConnectTime)
                                || !currentTime.isBefore(
                                                websocketDisconnectTime)) {

                        return noAction(
                                        "Skipped live recovery because current time is outside the recovery window");
                }

                if (lastRecoveryAttemptAt != null) {

                        long secondsSinceLastAttempt = Duration.between(
                                        lastRecoveryAttemptAt,
                                        now)
                                        .getSeconds();

                        if (secondsSinceLastAttempt < runtimeAutomationProperties
                                        .getLive()
                                        .getReconnectBackoffSeconds()) {

                                return noAction(
                                                "Skipped live recovery because reconnect backoff is active");
                        }
                }

                AngelOneWebSocketService.Status websocketStatus = angelOneWebSocketService.status();

                boolean websocketHealthy = false;

                if (websocketStatus.connected()
                                && websocketStatus.lastMessageReceivedAt() != null) {

                        long idleMinutes = Duration.between(
                                        websocketStatus.lastMessageReceivedAt(),
                                        now)
                                        .toMinutes();

                        websocketHealthy = idleMinutes < runtimeSettingService.staleTicksMinutes();
                }

                if (websocketHealthy) {

                        return new RuntimeActionResult(
                                        "NO_ACTION",
                                        true,
                                        0,
                                        liveMarketCandleService.openCandles().size(),
                                        "Skipped live recovery because websocket is healthy");
                }

                lastRecoveryAttemptAt = now;

                try {

                        if (websocketStatus.connected()) {
                                angelOneWebSocketService.disconnect();
                        }

                        if (!angelOneSessionService
                                        .sessionStatus()
                                        .cachedSessionPresent()) {

                                warmUpBrokerSession();
                        }

                        RuntimeActionResult result = connectAndSubscribe();

                        if (!result.websocketConnected()) {

                                lastRecoveryFailureAt = timeProvider.nowDateTime();

                                lastRecoveryMessage = "Live runtime recovery did not connect: "
                                                + result.message();

                                return new RuntimeActionResult(
                                                "LIVE_RUNTIME_RECOVERY_FAILED",
                                                false,
                                                result.processedSubscriptions(),
                                                result.openCandlesOrFlushedCandles(),
                                                lastRecoveryMessage);
                        }

                        lastRecoverySuccessAt = timeProvider.nowDateTime();

                        lastRecoveryMessage = "Recovered live runtime successfully";

                        // Disruption auto-recovery: sync 09:08 pre-market quotes if missing
                        try {
                                MarketQuoteSyncService quoteService = marketQuoteSyncServiceProvider.getIfAvailable();
                                if (quoteService != null) {
                                        quoteService.syncMarketQuotesIfMissing(now.toLocalDate());
                                }
                        } catch (Exception ex) {
                                log.warn("Market quote sync check after live recovery warning: {}", ex.getMessage());
                        }

                        return new RuntimeActionResult(
                                        "LIVE_RUNTIME_RECOVERY",
                                        result.websocketConnected(),
                                        result.processedSubscriptions(),
                                        result.openCandlesOrFlushedCandles(),
                                        lastRecoveryMessage);

                } catch (Exception ex) {

                        lastRecoveryFailureAt = timeProvider.nowDateTime();

                        lastRecoveryMessage = "Live runtime recovery failed: "
                                        + ex.getMessage();

                        throw ex;
                }
        }

        public RuntimeStatus runtimeStatus() {

                AngelOneWebSocketService.Status websocketStatus = angelOneWebSocketService.status();

                AngelOneSessionService.SessionStatus sessionStatus = angelOneSessionService.sessionStatus();

                return new RuntimeStatus(
                                runtimeAutomationProperties
                                                .getLive()
                                                .isAutoRun(),
                                runtimeAutomationProperties
                                                .getLive()
                                                .isAutoRecover(),
                                runtimeSettingService.subscriptionMode(),
                                websocketStatus.connected(),
                                websocketStatus.connecting(),
                                websocketStatus.lastConnectedAt(),
                                websocketStatus.lastDisconnectedAt(),
                                websocketStatus.lastMessageReceivedAt(),
                                websocketStatus.lastError(),
                                websocketStatus.messagesReceived(),
                                websocketStatus.messagesSent(),
                                websocketStatus.subscriptionsSent(),
                                websocketStatus.parsedTicksReceived(),
                                websocketStatus.parserFailures(),
                                sessionStatus.cachedSessionPresent(),
                                sessionStatus.lastLoginAt(),
                                liveMarketCandleService.openCandles().size(),
                                runtimeSettingService.getString(
                                                KEY_LIFECYCLE_STATE,
                                                STATE_STOPPED),
                                runtimeSettingService.getString(
                                                KEY_LAST_STARTUP_AT,
                                                null),
                                runtimeSettingService.getString(
                                                KEY_LAST_SHUTDOWN_AT,
                                                null),
                                parseBoolean(
                                                runtimeSettingService.getString(
                                                                KEY_LAST_SHUTDOWN_GRACEFUL,
                                                                "true")),
                                startupRecoveryWarning,
                                lastRecoveryAttemptAt,
                                lastRecoverySuccessAt,
                                lastRecoveryFailureAt,
                                lastRecoveryMessage);
        }

        @EventListener(ApplicationReadyEvent.class)
public void onApplicationReady() {
    RuntimeBootstrapService.BootstrapResult bootstrapResult =
            runtimeBootstrapService.bootstrapIfNeeded();

    log.info(
            "Runtime bootstrap completed: {}",
            bootstrapResult);

    if (!runtimeAutomationProperties
            .getLive()
            .isAutoRun()) {
        return;
    }

    try {
        RuntimeActionResult result =
                reconcileStartupState();

        log.info(
                "Runtime startup reconcile completed: {}",
                result);

    } catch (Exception ex) {
        log.error(
                "Runtime startup reconcile failed: {}",
                ex.getMessage(),
                ex);

        throw new IllegalStateException(
                "Runtime startup reconcile failed",
                ex);
    }
}

    public void scheduledBrokerSessionClear() {

        if (!runtimeAutomationProperties
                .getLive()
                .isAutoRun()) {
            return;
        }

        LocalDateTime nowDateTime = timeProvider.nowDateTime();

        if (!runtimeReadinessService
                .isTradingDay(
                        nowDateTime.toLocalDate())) {
            return;
        }

        LocalTime now = nowDateTime.toLocalTime();

        LocalTime brokerDisconnectTime = runtimeSettingService
                .angeloneDisconnectTime();

        if (now.isBefore(brokerDisconnectTime)) {
            return;
        }

        if (angelOneWebSocketService
                .status()
                .connected()) {
            return;
        }

        if (!angelOneSessionService
                .sessionStatus()
                .cachedSessionPresent()) {
            return;
        }

        try {

            RuntimeActionResult result = clearBrokerSession();

            log.info(
                    "Scheduled broker session clear completed: {}",
                    result);

        } catch (Exception ex) {

            log.warn(
                    "Scheduled broker session clear failed: {}",
                    ex.getMessage(),
                    ex);

            throw new IllegalStateException(
                    "Scheduled broker session clear failed",
                    ex);
        }
    }

    public void scheduledRecoverLiveRuntime() {

                if (!runtimeAutomationProperties
                                .getLive()
                                .isAutoRun()) {
                        return;
                }

                if (!runtimeAutomationProperties
                                .getLive()
                                .isAutoRecover()) {
                        return;
                }

                try {

                        RuntimeActionResult result = recoverLiveRuntimeIfNeeded();

                        if (!"NO_ACTION".equals(
                                        result.action())) {

                                log.info(
                                                "Scheduled live runtime recovery completed: {}",
                                                result);
                        }

                } catch (Exception ex) {

                        log.warn(
                                        "Scheduled live runtime recovery failed: {}",
                                        ex.getMessage(),
                                        ex);
                }
        }

        public void scheduledConditionalFlushAndDisconnect() {

                if (!runtimeAutomationProperties
                                .getLive()
                                .isAutoRun()) {
                        return;
                }

                LocalDateTime now = timeProvider.nowDateTime();

                if (!runtimeReadinessService
                                .isTradingDay(
                                                now.toLocalDate())) {
                        return;
                }

                LocalTime disconnectCheckTime = runtimeSettingService
                                .websocketDisconnectTime();

                if (now.toLocalTime()
                                .isBefore(disconnectCheckTime)) {
                        return;
                }

                if (nextWebsocketCloseCheckAt != null
                                && now.isBefore(
                                                nextWebsocketCloseCheckAt)) {
                        return;
                }

                AngelOneWebSocketService.Status status = angelOneWebSocketService.status();

                if (!status.connected()) {

                        nextWebsocketCloseCheckAt = null;

                        markMarketHoursCompletedIfApplicable(now.toLocalDate());

                        return;
                }

                LocalDateTime lastDataTime = status.lastMarketDataReceivedAt() != null
                                ? status.lastMarketDataReceivedAt()
                                : status.lastMessageReceivedAt();

                if (lastDataTime == null) {

                        try {

                                RuntimeActionResult result = flushAndDisconnect();

                                log.info(
                                                "Websocket disconnected because no message timestamp was available: {}",
                                                result);

                                markMarketHoursCompletedIfApplicable(now.toLocalDate());

                        } catch (Exception ex) {

                                log.warn(
                                                "Websocket disconnect after missing timestamp failed: {}",
                                                ex.getMessage(),
                                                ex);
                        }

                        return;
                }

                long idleForMinutes = Duration.between(
                                lastDataTime,
                                now)
                                .toMinutes();

                LocalTime hardCutoffTime = LocalTime.of(16, 30);
                boolean pastHardCutoff = !now.toLocalTime().isBefore(hardCutoffTime);

                if (idleForMinutes >= runtimeSettingService
                                .websocketIdleCloseMinutes() || pastHardCutoff) {

                        try {

                                RuntimeActionResult result = flushAndDisconnect();

                                if (pastHardCutoff && idleForMinutes < runtimeSettingService.websocketIdleCloseMinutes()) {
                                        log.info(
                                                        "Websocket disconnected via hard 16:30 cutoff rule: {}",
                                                        result);
                                } else {
                                        log.info(
                                                        "Websocket disconnected after {} idle market data minutes: {}",
                                                        idleForMinutes,
                                                        result);
                                }

                                markMarketHoursCompletedIfApplicable(now.toLocalDate());

                        } catch (Exception ex) {

                                log.warn(
                                                "Scheduled conditional websocket disconnect failed: {}",
                                                ex.getMessage(),
                                                ex);
                        }

                } else {

                        nextWebsocketCloseCheckAt = now.plusMinutes(
                                        runtimeSettingService
                                                        .websocketCloseRecheckMinutes());

                        log.info(
                                        "Websocket still active after close-check time. idleMarketDataMinutes={}, nextCheckAt={}",
                                        idleForMinutes,
                                        nextWebsocketCloseCheckAt);
                }
        }

        public void markMarketHoursRunningIfApplicable() {
                if (workflowStatusService == null) {
                        return;
                }
                try {
                        LocalDate today = timeProvider.today();
                        if (!runtimeReadinessService.isTradingDay(today)) {
                                return;
                        }

                        UUID dependsOnId = null;
                        try {
                                WorkflowStatus premarketLive = workflowStatusService.findOrCreateDailyWorkflow(
                                                WorkflowStatusService.PREMARKET_LIVE_START,
                                                WorkflowStatusService.PREMARKET_GROUP,
                                                today.toString(),
                                                null);
                                if (premarketLive != null && premarketLive.getStatus() == WorkflowStatus.Status.SUCCESS) {
                                        dependsOnId = premarketLive.getWorkflowId();
                                }
                        } catch (Exception ex) {
                                log.warn("[MARKET_HOURS] Could not read premarket-live-start workflow for {}: {}; "
                                                + "market-hours stage starts without a dependency",
                                                today, ex.getMessage());
                        }

                        WorkflowStatus marketHoursWorkflow = workflowStatusService.prepareForDaily(
                                        WorkflowStatusService.MARKET_HOURS,
                                        WorkflowStatusService.MARKET_HOURS_GROUP,
                                        today.toString(),
                                        dependsOnId);

                        if (marketHoursWorkflow.getStatus() != WorkflowStatus.Status.SUCCESS
                                        && marketHoursWorkflow.getStatus() != WorkflowStatus.Status.RUNNING) {
                                workflowStatusService.markRunning(marketHoursWorkflow.getWorkflowId());
                        }
                } catch (Exception ex) {
                        log.warn("Failed to update market-hours workflow status to RUNNING: {}", ex.getMessage());
                }
        }

        public void markMarketHoursCompletedIfApplicable(LocalDate date) {
                if (workflowStatusService == null || date == null) {
                        return;
                }
                try {
                        WorkflowStatus marketHours = workflowStatusService.findOrCreateDailyWorkflow(
                                        WorkflowStatusService.MARKET_HOURS,
                                        WorkflowStatusService.MARKET_HOURS_GROUP,
                                        date.toString(),
                                        null);

                        if (marketHours.getStatus() != WorkflowStatus.Status.SUCCESS) {
                                workflowStatusService.markSuccess(
                                                marketHours.getWorkflowId(),
                                                "Market hours ingestion ended and websocket disconnected after quiescence");
                                log.info("Market hours workflow stage marked SUCCESS for date: {}", date);
                        }
                } catch (Exception ex) {
                        log.warn("Failed to mark market-hours workflow as SUCCESS for date {}: {}", date, ex.getMessage());
                }
        }

        @PreDestroy
        public void onShutdown() {

                LocalDateTime now = timeProvider.nowDateTime();

                markLifecycleState(
                                STATE_STOPPING);

                recordShutdown(
                                now,
                                false,
                                "Shutdown started");

                try {

                        if (!liveMarketCandleService
                                        .openCandles()
                                        .isEmpty()) {

                                liveMarketCandleService
                                                .flushOpenCandles();
                        }

                        if (angelOneWebSocketService
                                        .status()
                                        .connected()) {

                                angelOneWebSocketService
                                                .disconnect();
                        }

                        if (angelOneSessionService
                                        .sessionStatus()
                                        .cachedSessionPresent()) {

                                angelOneSessionService
                                                .clearCachedSession();
                        }

                        recordShutdown(
                                        timeProvider.nowDateTime(),
                                        true,
                                        "Shutdown completed gracefully");

                        markLifecycleState(
                                        STATE_STOPPED);

                } catch (Exception ex) {

                        recordShutdown(
                                        timeProvider.nowDateTime(),
                                        false,
                                        "Shutdown error: "
                                                        + ex.getMessage());

                        log.warn(
                                        "Runtime shutdown hook failed: {}",
                                        ex.getMessage(),
                                        ex);
                }
        }

        private RuntimeActionResult liveReadinessBlocked() {

                RuntimeReadinessService.ReadinessStatus readiness = runtimeReadinessService.status();

                if (readiness == null) {

                        return new RuntimeActionResult(
                                        "NO_ACTION",
                                        false,
                                        0,
                                        liveMarketCandleService.openCandles().size(),
                                        "Live runtime blocked because readiness status is unavailable");
                }

                if (!readiness.bootstrapReady()
                                || !readiness.readyForLiveRuntime()) {

                        return new RuntimeActionResult(
                                        "NO_ACTION",
                                        false,
                                        0,
                                        liveMarketCandleService.openCandles().size(),
                                        "Live runtime blocked because bootstrap/readiness is incomplete. "
                                                        + "bootstrapStatus="
                                                        + readiness.bootstrapStatus()
                                                        + ", bootstrapReady="
                                                        + readiness.bootstrapReady()
                                                        + ", readyForLiveRuntime="
                                                        + readiness.readyForLiveRuntime());
                }

                return null;
        }

        private RuntimeActionResult noAction(
                        String message) {

                return new RuntimeActionResult(
                                "NO_ACTION",
                                false,
                                0,
                                liveMarketCandleService.openCandles().size(),
                                message);
        }

        private void markLifecycleState(
                        String state) {

                runtimeSettingService.upsert(
                                KEY_LIFECYCLE_STATE,
                                state,
                                "STRING",
                                "Runtime lifecycle state",
                                UPDATED_BY_SYSTEM);
        }

        private void recordStartup(
                        LocalDateTime startupAt) {

                runtimeSettingService.upsert(
                                KEY_LAST_STARTUP_AT,
                                startupAt.toString(),
                                "DATETIME",
                                "Last startup timestamp",
                                UPDATED_BY_SYSTEM);
        }

        private void recordShutdown(
                        LocalDateTime shutdownAt,
                        boolean graceful,
                        String message) {

                runtimeSettingService.upsert(
                                KEY_LAST_SHUTDOWN_AT,
                                shutdownAt.toString(),
                                "DATETIME",
                                "Last shutdown timestamp",
                                UPDATED_BY_SYSTEM);

                runtimeSettingService.upsert(
                                KEY_LAST_SHUTDOWN_GRACEFUL,
                                Boolean.toString(graceful),
                                "BOOLEAN",
                                "Whether previous shutdown was graceful",
                                UPDATED_BY_SYSTEM);

                runtimeSettingService.upsert(
                                KEY_LAST_SHUTDOWN_MESSAGE,
                                message,
                                "STRING",
                                "Last shutdown message",
                                UPDATED_BY_SYSTEM);
        }

        private boolean parseBoolean(
                        String value) {

                return value != null
                                && Boolean.parseBoolean(value);
        }

        public record RuntimeActionResult(
                        String action,
                        boolean websocketConnected,
                        int processedSubscriptions,
                        int openCandlesOrFlushedCandles,
                        String message) {
        }

        public record RuntimeStatus(
                        boolean autoRunEnabled,
                        boolean autoRecoverEnabled,
                        int subscriptionMode,
                        boolean websocketConnected,
                        boolean websocketConnecting,
                        LocalDateTime lastConnectedAt,
                        LocalDateTime lastDisconnectedAt,
                        LocalDateTime lastMessageReceivedAt,
                        String lastError,
                        long messagesReceived,
                        long messagesSent,
                        long subscriptionsSent,
                        long parsedTicksReceived,
                        long parserFailures,
                        boolean cachedBrokerSessionPresent,
                        LocalDateTime lastBrokerLoginAt,
                        int openLiveCandles,
                        String lifecycleState,
                        String lastStartupAt,
                        String lastShutdownAt,
                        boolean lastShutdownGraceful,
                        String startupRecoveryWarning,
                        LocalDateTime lastRecoveryAttemptAt,
                        LocalDateTime lastRecoverySuccessAt,
                        LocalDateTime lastRecoveryFailureAt,
                        String lastRecoveryMessage) {
        }
}
