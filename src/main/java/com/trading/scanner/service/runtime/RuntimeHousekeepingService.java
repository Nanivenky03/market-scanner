package com.trading.scanner.service.runtime;

import com.trading.scanner.config.RuntimeAutomationProperties;
import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.model.CandleTimeframe;
import com.trading.scanner.repository.DailyCandleSummaryRepository;
import com.trading.scanner.repository.DailyDataStatusRepository;
import com.trading.scanner.repository.DailyStockContextRepository;
import com.trading.scanner.repository.MarketCandleRepository;
import com.trading.scanner.repository.VolumeDailyBaselineRepository;
import com.trading.scanner.repository.VolumeTimeWindowBaselineRepository;
import com.trading.scanner.service.provider.angelone.WebSocketFrameCaptureService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

@Service
@RequiredArgsConstructor
@Slf4j
public class RuntimeHousekeepingService {

        private final MarketCandleRepository marketCandleRepository;
        private final DailyStockContextRepository dailyStockContextRepository;
        private final DailyDataStatusRepository dailyDataStatusRepository;
        private final VolumeDailyBaselineRepository volumeDailyBaselineRepository;
        private final VolumeTimeWindowBaselineRepository volumeTimeWindowBaselineRepository;
        private final WebSocketFrameCaptureService webSocketFrameCaptureService;
        private final RuntimeSettingService runtimeSettingService;
        private final RuntimeAutomationProperties runtimeAutomationProperties;
        private final TimeProvider timeProvider;
        private final DailyCandleSummaryRepository dailyCandleSummaryRepository;
        private final TradingCalendar tradingCalendar;

        private volatile HousekeepingResult lastResult;

        @Transactional
        public HousekeepingResult runHousekeeping() {
                LocalDate today = timeProvider.today();

                // Retention is counted in trading sessions, not calendar days, so a fixed
                // number of sessions of history always survives regardless of holidays.
                int retentionSessions = runtimeSettingService.retentionCandlesSessions();
                LocalDate anchor = tradingCalendar.isTradingDay(today)
                                ? today
                                : tradingCalendar.previousTradingDay(today);
                LocalDate contextCutoff = tradingCalendar.addTradingDays(anchor, -retentionSessions);

                // Per-table retention: a negative setting keeps that data forever (cutoff null).
                LocalDateTime cutoff1m = cutoffFor("candles.1m", anchor);
                LocalDateTime cutoff5m = cutoffFor("candles.5m", anchor);
                LocalDateTime cutoff15m = cutoffFor("candles.15m", anchor);
                LocalDate cutoffContexts = dateCutoffFor("contexts", anchor);
                LocalDate cutoffBaselines = dateCutoffFor("baselines", anchor);

                LocalDate liveSignalCutoff = today.minusDays(
                                runtimeSettingService
                                                .retentionLiveSignalsDays());

                long deletedOneMinute = purgeCandles(CandleTimeframe.ONE_MINUTE, cutoff1m);

                long deletedFiveMinute = purgeCandles(CandleTimeframe.FIVE_MINUTE, cutoff5m);

                long deletedFifteenMinute = purgeCandles(CandleTimeframe.FIFTEEN_MINUTE, cutoff15m);

                long deletedDailyContext = cutoffContexts == null ? 0L : dailyStockContextRepository
                                .deleteByTradingDateBefore(
                                                cutoffContexts);

                long deletedDailyDataStatus = cutoffContexts == null ? 0L : dailyDataStatusRepository
                                .deleteByTradingDateBefore(
                                                cutoffContexts);

                long deletedLiveSignals = 0L;

                long deletedVolumeDailyBaselines = cutoffBaselines == null ? 0L : volumeDailyBaselineRepository
                                .deleteByTradingDateBefore(
                                                cutoffBaselines);

                long deletedVolumeTimeWindowBaselines = cutoffBaselines == null ? 0L : volumeTimeWindowBaselineRepository
                                .deleteByTradingDateBefore(
                                                cutoffBaselines);

                long deletedDailyCandleSummaries = cutoffContexts == null ? 0L : dailyCandleSummaryRepository
                                .deleteByTradingDateBefore(
                                                cutoffContexts);

                WebSocketFrameCaptureService.ClearResult frameClear = webSocketFrameCaptureService.clear();

                HousekeepingResult result = new HousekeepingResult(
                                timeProvider.nowDateTime(),
                                retentionSessions,
                                runtimeSettingService
                                                .retentionLiveSignalsDays(),
                                deletedOneMinute,
                                deletedFiveMinute,
                                deletedFifteenMinute,
                                deletedDailyContext,
                                deletedDailyDataStatus,
                                deletedLiveSignals,
                                deletedVolumeDailyBaselines,
                                deletedVolumeTimeWindowBaselines,
                                deletedDailyCandleSummaries,
                                frameClear.removed(),
                                "Housekeeping completed");

                lastResult = result;

                log.info(
                                "Runtime housekeeping completed: {}",
                                result);

                return result;
        }

        public HousekeepingResult lastResult() {
                return lastResult;
        }

        static final int PURGE_CHUNK_ROWS = 50_000;

        /** Cutoff for one kind of data, or null when its retention setting is negative (keep forever). */
        private LocalDate dateCutoffFor(String name, LocalDate anchor) {
                int sessions = runtimeSettingService.retentionSessionsFor(name);
                return sessions < 0 ? null : tradingCalendar.addTradingDays(anchor, -sessions);
        }

        private LocalDateTime cutoffFor(String name, LocalDate anchor) {
                LocalDate date = dateCutoffFor(name, anchor);
                return date == null ? null : date.atStartOfDay();
        }

        /**
         * Deletes the candles of one timeframe older than the cutoff in chunks, each in its own transaction, so
         * a purge of millions of rows never holds one long transaction. Returns the number of rows deleted.
         */
        private long purgeCandles(CandleTimeframe timeframe, LocalDateTime cutoff) {
                if (cutoff == null) {
                        return 0L;
                }
                long total = 0L;
                for (int round = 0; round < 100_000; round++) {
                        int deleted = marketCandleRepository.deleteChunkByTimeframeAndCandleTimeBefore(
                                        timeframe.name(), cutoff.toString(), PURGE_CHUNK_ROWS);
                        total += deleted;
                        if (deleted < PURGE_CHUNK_ROWS) {
                                break;
                        }
                }
                if (total > 0L) {
                        log.info("Housekeeping purged {} {} candles older than {}", total, timeframe, cutoff);
                }
                return total;
        }

        public HousekeepingResult scheduledHousekeeping() {
                if (!runtimeAutomationProperties
                                .getHousekeeping()
                                .isAutoRun()) {
                        return null;
                }

                LocalTime now = timeProvider.nowDateTime()
                                .toLocalTime();

                LocalTime housekeepingTime = runtimeSettingService.housekeepingTime();

                if (now.getHour() != housekeepingTime.getHour()
                                || now.getMinute() != housekeepingTime.getMinute()) {
                        return null;
                }

                try {
                        return runHousekeeping();
                } catch (Exception ex) {
                        log.warn(
                                        "Scheduled housekeeping failed: {}",
                                        ex.getMessage(),
                                        ex);

                        throw new IllegalStateException(
                                        "Scheduled housekeeping failed",
                                        ex);
                }
        }

        public record HousekeepingResult(
                        LocalDateTime executedAt,
                        int candleRetentionSessions,
                        int liveSignalRetentionDays,
                        long deletedOneMinuteCandles,
                        long deletedFiveMinuteCandles,
                        long deletedFifteenMinuteCandles,
                        long deletedDailyStockContexts,
                        long deletedDailyDataStatuses,
                        long deletedLiveSignals,
                        long deletedVolumeDailyBaselines,
                        long deletedVolumeTimeWindowBaselines,
                        long deletedDailyCandleSummaries,
                        int clearedFrameBufferEntries,
                        String message) {
        }
}
