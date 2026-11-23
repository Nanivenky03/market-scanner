package com.trading.scanner.service.runtime;

import com.trading.scanner.config.RuntimeAutomationProperties;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.model.RuntimeSetting;
import com.trading.scanner.risk.model.PortfolioMode;
import com.trading.scanner.repository.RuntimeSettingRepository;
import com.trading.scanner.risk.BrokerChargesCalculator.BrokerModel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

@Service
@RequiredArgsConstructor
@Slf4j
public class RuntimeSettingService {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm");

    private final RuntimeSettingRepository runtimeSettingRepository;
    private final RuntimeAutomationProperties runtimeAutomationProperties;
    private final TimeProvider timeProvider;

        public static final String PROCESS_DATE_KEY = "runtime.process.date";

    @Transactional(readOnly = true)
    public LocalDate processDate() {
        return runtimeSettingRepository.findByNameAndIsActiveTrue(PROCESS_DATE_KEY)
                .map(RuntimeSetting::getValue)
                .filter(val -> val != null && !val.isBlank())
                .map(LocalDate::parse)
                .orElse(null);
    }

    @Transactional
    public RuntimeSetting setProcessDate(LocalDate date) {
        String value = date != null ? date.toString() : timeProvider.today().toString();
        return upsert(
                PROCESS_DATE_KEY,
                value,
                "DATE",
                "Current trading business process date for the application",
                "system");
    }

        @Transactional(readOnly = true)
    public String morningMaintenanceCron() {
        String cron = getString("schedule.morning.maintenance.cron", "0 0 7 * * MON-FRI");
        return org.springframework.scheduling.support.CronExpression.isValidExpression(cron) ? cron : "0 0 7 * * MON-FRI";
    }

    @Transactional(readOnly = true)
    public String preMarketDataPipelineCron() {
        String cron = getString("schedule.premarket.data.cron", "0 0 8 * * MON-FRI");
        return org.springframework.scheduling.support.CronExpression.isValidExpression(cron) ? cron : "0 0 8 * * MON-FRI";
    }

    @Transactional(readOnly = true)
    public String preMarketCatchupCron() {
        String cron = getString("schedule.premarket.catchup.cron", "0 10,20,30,40,50 8 * * MON-FRI");
        return org.springframework.scheduling.support.CronExpression.isValidExpression(cron) ? cron : "0 10,20,30,40,50 8 * * MON-FRI";
    }

    @Transactional(readOnly = true)
    public String liveRuntimeStartCron() {
        String cron = getString("schedule.live.start.cron", "0 55 8 * * MON-FRI");
        return org.springframework.scheduling.support.CronExpression.isValidExpression(cron) ? cron : "0 55 8 * * MON-FRI";
    }

    @Transactional(readOnly = true)
    public String scheduleZone() {
        String zone = getString("schedule.zone", "Asia/Kolkata");
        try {
            java.time.ZoneId.of(zone);
            return zone;
        } catch (Exception ex) {
            return "Asia/Kolkata";
        }
    }

    @Transactional(readOnly = true)
    public String minuteRolloverCron() {
        String cron = getString("schedule.minute.rollover.cron", "5 * 9-15 * * MON-FRI");
        return org.springframework.scheduling.support.CronExpression.isValidExpression(cron) ? cron : "5 * 9-15 * * MON-FRI";
    }

    @Transactional(readOnly = true)
    public LocalTime getTime(String name, LocalTime fallback) {
        return runtimeSettingRepository.findByNameAndIsActiveTrue(name)
                .map(RuntimeSetting::getValue)
                .map(value -> LocalTime.parse(value, TIME_FORMAT))
                .orElse(fallback);
    }

    @Transactional(readOnly = true)
    public int getInt(String name, int fallback) {
        return runtimeSettingRepository.findByNameAndIsActiveTrue(name)
                .map(RuntimeSetting::getValue)
                .map(Integer::parseInt)
                .orElse(fallback);
    }

    @Transactional(readOnly = true)
    public double getDouble(String name, double fallback) {
        return runtimeSettingRepository.findByNameAndIsActiveTrue(name)
                .map(RuntimeSetting::getValue)
                .map(Double::parseDouble)
                .orElse(fallback);
    }

    @Transactional(readOnly = true)
    public String getString(String name, String fallback) {
        return runtimeSettingRepository.findByNameAndIsActiveTrue(name)
                .map(RuntimeSetting::getValue)
                .orElse(fallback);
    }

    @Transactional(readOnly = true)
    public LocalTime loginTime() {
        return getTime(
                "angelone.login.time",
                LocalTime.parse(runtimeAutomationProperties.getDefaults().getAngeloneLoginTime(), TIME_FORMAT));
    }

    @Transactional(readOnly = true)
    public LocalTime websocketConnectTime() {
        return getTime(
                "websocket.connect.time",
                LocalTime.parse(runtimeAutomationProperties.getDefaults().getWebsocketConnectTime(), TIME_FORMAT));
    }

    @Transactional(readOnly = true)
    public LocalTime websocketDisconnectTime() {
        return getTime(
                "websocket.disconnect.time",
                LocalTime.parse(runtimeAutomationProperties.getDefaults().getWebsocketDisconnectTime(), TIME_FORMAT));
    }

    @Transactional(readOnly = true)
    public LocalTime angeloneDisconnectTime() {
        return getTime(
                "angelone.disconnect.time",
                LocalTime.parse(runtimeAutomationProperties.getDefaults().getAngeloneDisconnectTime(), TIME_FORMAT));
    }

    @Transactional(readOnly = true)
    public LocalTime housekeepingTime() {
        return getTime(
                "housekeeping.time",
                LocalTime.parse(runtimeAutomationProperties.getDefaults().getHousekeepingTime(), TIME_FORMAT));
    }

    @Transactional(readOnly = true)
    public int subscriptionMode() {
        return getInt(
                "websocket.subscribe.mode",
                runtimeAutomationProperties.getLive().getSubscriptionMode());
    }

    @Transactional(readOnly = true)
    public int websocketIdleCloseMinutes() {
        return getInt(
                "websocket.idle.close.minutes",
                runtimeAutomationProperties.getDefaults().getWebsocketIdleCloseMinutes());
    }

    @Transactional(readOnly = true)
    public int websocketCloseRecheckMinutes() {
        return getInt(
                "websocket.close.recheck.minutes",
                runtimeAutomationProperties.getDefaults().getWebsocketCloseRecheckMinutes());
    }

    @Transactional(readOnly = true)
    public int retentionCandlesSessions() {
        return getInt(
                "retention.candles.sessions",
                runtimeAutomationProperties.getDefaults().getRetentionCandlesSessions());
    }

    /**
     * Retention in sessions for one kind of data (for example "candles.1m", "candles.5m", "candles.15m",
     * "contexts", "baselines"). Setting {@code retention.<name>.sessions} overrides the common value; a negative
     * value means keep forever.
     */
    @Transactional(readOnly = true)
    public int retentionSessionsFor(String name) {
        return getInt("retention." + name + ".sessions", retentionCandlesSessions());
    }

    @Transactional(readOnly = true)
    public int retentionLiveSignalsDays() {
        return getInt(
                "retention.live.signals.days",
                runtimeAutomationProperties.getDefaults().getRetentionLiveSignalsDays());
    }

    @Transactional(readOnly = true)
    public int staleTicksMinutes() {
        return getInt(
                "alert.stale.ticks.minutes",
                runtimeAutomationProperties.getAlert().getStaleTicksMinutes());
    }

    @Transactional(readOnly = true)
    public int parserFailuresThreshold() {
        return getInt(
                "alert.parser.failures.threshold",
                runtimeAutomationProperties.getAlert().getParserFailuresThreshold());
    }

    @Transactional(readOnly = true)
    public BrokerModel activeBrokerModel(PortfolioMode mode) {
        String key = (mode == PortfolioMode.LIVE)
                ? "trading.broker.live"
                : "trading.broker.paper";
        String modelStr = getString(key, "KOTAK_NEO");
        try {
            return BrokerModel.valueOf(modelStr.trim().toUpperCase(Locale.ROOT));
        } catch (Exception ex) {
            return BrokerModel.KOTAK_NEO;
        }
    }

    /**
     * The statutory-charges calculator holds one process-wide broker model. Without this wiring the
     * trading.broker.paper setting was never read and paper P&L silently used a different broker's fees.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void applyConfiguredChargesBroker() {
        BrokerModel model = activeBrokerModel(PortfolioMode.PAPER);
        BrokerModel liveModel = activeBrokerModel(PortfolioMode.LIVE);
        com.trading.scanner.risk.BrokerChargesCalculator.setActiveBroker(model);
        com.trading.scanner.risk.BrokerChargesCalculator.setModelForMode(PortfolioMode.PAPER, model);
        com.trading.scanner.risk.BrokerChargesCalculator.setModelForMode(PortfolioMode.LIVE, liveModel);
        log.info("[BROKER_MODEL] Statutory charges model: PAPER={} (trading.broker.paper), LIVE={} (trading.broker.live)",
                model, liveModel);
    }

    @Transactional(readOnly = true)
    public double simulationInitialCapital() {
        return getDouble("simulation.initial.capital", 50000.00);
    }

    @Transactional(readOnly = true)
    public List<RuntimeSetting> activeSettings() {
        return runtimeSettingRepository.findByIsActiveTrueOrderByNameAsc();
    }

        @Transactional
    public RuntimeSetting upsert(String name, String value, String valueType, String description) {
        return upsert(name, value, valueType, description, "system");
    }

    @Transactional
    public RuntimeSetting upsert(String name, String value, String valueType, String description, String updatedBy) {
        if (name != null && (name.endsWith(".cron") || "CRON".equalsIgnoreCase(valueType))) {
            if (!org.springframework.scheduling.support.CronExpression.isValidExpression(value)) {
                throw new IllegalArgumentException("Invalid cron expression for setting '" + name + "': " + value);
            }
        }

        RuntimeSetting setting = runtimeSettingRepository.findByName(name)
                .orElseGet(() -> RuntimeSetting.builder()
                        .name(name)
                        .isActive(true)
                        .build());

        setting.setValue(value);
        setting.setValueType(valueType);
        setting.setDescription(description);
        setting.setIsActive(true);
        setting.setUpdatedAt(timeProvider.nowDateTime().toString());

        return runtimeSettingRepository.save(setting);
    }

    @Transactional
    public int ensureRequiredSettingsExist() {
        int createdCount = 0;

        createdCount += seedIfMissing("angelone.login.time",
                runtimeAutomationProperties.getDefaults().getAngeloneLoginTime(),
                "TIME", "Daily broker authentication trigger time");

        createdCount += seedIfMissing("websocket.connect.time",
                runtimeAutomationProperties.getDefaults().getWebsocketConnectTime(),
                "TIME", "Daily market data websocket connection time");

        createdCount += seedIfMissing("websocket.disconnect.time",
                runtimeAutomationProperties.getDefaults().getWebsocketDisconnectTime(),
                "TIME", "Daily market data websocket disconnect time");

        createdCount += seedIfMissing("angelone.disconnect.time",
                runtimeAutomationProperties.getDefaults().getAngeloneDisconnectTime(),
                "TIME", "Daily broker session termination time");

        createdCount += seedIfMissing("housekeeping.time",
                runtimeAutomationProperties.getDefaults().getHousekeepingTime(),
                "TIME", "Daily system maintenance and data cleanup time");

        createdCount += seedIfMissing("websocket.subscribe.mode",
                String.valueOf(runtimeAutomationProperties.getLive().getSubscriptionMode()),
                "INTEGER", "Angel One websocket subscription mode (1=LTP, 2=Quote, 3=SnapQuote)");

        createdCount += seedIfMissing("websocket.idle.close.minutes",
                String.valueOf(runtimeAutomationProperties.getDefaults().getWebsocketIdleCloseMinutes()),
                "INTEGER", "Inactivity timeout in minutes before idling websocket closes");

        createdCount += seedIfMissing("websocket.close.recheck.minutes",
                String.valueOf(runtimeAutomationProperties.getDefaults().getWebsocketCloseRecheckMinutes()),
                "INTEGER", "Interval in minutes to recheck websocket closure");

        createdCount += seedIfMissing("retention.candles.sessions",
                String.valueOf(runtimeAutomationProperties.getDefaults().getRetentionCandlesSessions()),
                "INTEGER", "Historical retention for candles, contexts and baselines, in trading sessions");

        createdCount += seedIfMissing("retention.live.signals.days",
                String.valueOf(runtimeAutomationProperties.getDefaults().getRetentionLiveSignalsDays()),
                "INTEGER", "Historical retention period for simulation signals in days");

        createdCount += seedIfMissing("alert.stale.ticks.minutes",
                String.valueOf(runtimeAutomationProperties.getAlert().getStaleTicksMinutes()),
                "INTEGER", "Alert threshold for tick arrival staleness in minutes");

        createdCount += seedIfMissing("alert.parser.failures.threshold",
                String.valueOf(runtimeAutomationProperties.getAlert().getParserFailuresThreshold()),
                "INTEGER", "Alert threshold for consecutive websocket parse errors");

        createdCount += seedIfMissing("schedule.morning.maintenance.cron",
                "0 0 7 * * MON-FRI",
                "CRON", "Daily morning maintenance trigger cron expression (07:00 AM)");

        createdCount += seedIfMissing("schedule.premarket.data.cron",
                "0 0 8 * * MON-FRI",
                "CRON", "Daily pre-market data preparation pipeline trigger cron expression (08:00 AM)");

        createdCount += seedIfMissing("schedule.premarket.catchup.cron",
                "0 10,20,30,40,50 8 * * MON-FRI",
                "CRON", "Daily pre-market workflow auto-catchup trigger cron expression (every 10m from 08:10 to 08:50 AM)");

        createdCount += seedIfMissing("schedule.live.start.cron",
                "0 55 8 * * MON-FRI",
                "CRON", "Daily live market data start trigger cron expression (08:55 AM)");

        createdCount += seedIfMissing("schedule.minute.rollover.cron",
                "5 * 9-15 * * MON-FRI",
                "CRON", "Clock-based minute candle rollover trigger cron expression (5s grace period)");

        createdCount += seedIfMissing("schedule.zone",
                "Asia/Kolkata",
                "STRING", "Timezone identifier for scheduler triggers");

        createdCount += seedIfMissing("trading.broker.live",
                "KOTAK_NEO",
                "STRING", "Active broker model for live real-money execution (KOTAK_NEO, ANGEL_ONE)");

        createdCount += seedIfMissing("trading.broker.paper",
                "KOTAK_NEO",
                "STRING", "Active broker model for simulation and paper trading (KOTAK_NEO, ANGEL_ONE)");

        createdCount += seedIfMissing("simulation.initial.capital",
                "50000.00",
                "DOUBLE", "Default starting baseline capital for paper trading simulation");

        return createdCount;
    }

    private int seedIfMissing(String name, String defaultValue, String valueType, String description) {
        if (runtimeSettingRepository.findByName(name).isEmpty()) {
            upsert(name, defaultValue, valueType, description, "system");
            return 1;
        }
        return 0;
    }
}