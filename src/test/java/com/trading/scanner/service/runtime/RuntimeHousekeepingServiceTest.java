package com.trading.scanner.service.runtime;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.RuntimeAutomationProperties;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.model.CandleTimeframe;
import com.trading.scanner.repository.DailyCandleSummaryRepository;
import com.trading.scanner.repository.DailyDataStatusRepository;
import com.trading.scanner.repository.DailyStockContextRepository;
import com.trading.scanner.repository.MarketCandleRepository;
import com.trading.scanner.repository.VolumeDailyBaselineRepository;
import com.trading.scanner.repository.VolumeTimeWindowBaselineRepository;
import com.trading.scanner.service.provider.angelone.WebSocketFrameCaptureService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RuntimeHousekeepingServiceTest {

        @Mock
        private MarketCandleRepository marketCandleRepository;

        @Mock
        private DailyStockContextRepository dailyStockContextRepository;

        @Mock
        private DailyDataStatusRepository dailyDataStatusRepository;

        @Mock
        private DailyCandleSummaryRepository dailyCandleSummaryRepository;

        @Mock
        private VolumeDailyBaselineRepository volumeDailyBaselineRepository;

        @Mock
        private VolumeTimeWindowBaselineRepository volumeTimeWindowBaselineRepository;

        @Mock
        private WebSocketFrameCaptureService webSocketFrameCaptureService;

        @Mock
        private RuntimeSettingService runtimeSettingService;

        @Mock
        private RuntimeAutomationProperties runtimeAutomationProperties;

        @Mock
        private TimeProvider timeProvider;

        @Mock
        private TradingCalendar tradingCalendar;

        @InjectMocks
        private RuntimeHousekeepingService service;

        @Test
        void runHousekeeping_shouldPurgeConfiguredData() {
                LocalDate today = LocalDate.of(2026, 6, 24);
                LocalDate cutoff = LocalDate.of(2026, 5, 25);

                when(timeProvider.today()).thenReturn(today);
                when(timeProvider.nowDateTime())
                                .thenReturn(LocalDateTime.of(2026, 6, 24, 5, 30));
                when(runtimeSettingService.retentionCandlesSessions()).thenReturn(150);
                when(tradingCalendar.isTradingDay(today)).thenReturn(true);
                when(tradingCalendar.addTradingDays(today, -150)).thenReturn(cutoff);
                when(runtimeSettingService.retentionLiveSignalsDays()).thenReturn(30);

                when(runtimeSettingService.retentionSessionsFor(org.mockito.ArgumentMatchers.anyString())).thenReturn(150);
                when(marketCandleRepository.deleteChunkByTimeframeAndCandleTimeBefore(
                                "ONE_MINUTE", cutoff.atStartOfDay().toString(), 50_000)).thenReturn(100);
                when(marketCandleRepository.deleteChunkByTimeframeAndCandleTimeBefore(
                                "FIVE_MINUTE", cutoff.atStartOfDay().toString(), 50_000)).thenReturn(20);
                when(marketCandleRepository.deleteChunkByTimeframeAndCandleTimeBefore(
                                "FIFTEEN_MINUTE", cutoff.atStartOfDay().toString(), 50_000)).thenReturn(10);

                when(dailyStockContextRepository.deleteByTradingDateBefore(cutoff))
                                .thenReturn(15L);
                when(dailyDataStatusRepository.deleteByTradingDateBefore(cutoff))
                                .thenReturn(12L);
                when(dailyCandleSummaryRepository.deleteByTradingDateBefore(cutoff))
                                .thenReturn(11L);
                when(volumeDailyBaselineRepository.deleteByTradingDateBefore(cutoff))
                                .thenReturn(9L);
                when(volumeTimeWindowBaselineRepository.deleteByTradingDateBefore(cutoff))
                                .thenReturn(18L);

                when(webSocketFrameCaptureService.clear())
                                .thenReturn(new WebSocketFrameCaptureService.ClearResult(
                                                5,
                                                "Cleared captured websocket frames"));

                RuntimeHousekeepingService.HousekeepingResult result = service.runHousekeeping();

                assertEquals(150, result.candleRetentionSessions());
                assertEquals(30, result.liveSignalRetentionDays());
                assertEquals(100L, result.deletedOneMinuteCandles());
                assertEquals(20L, result.deletedFiveMinuteCandles());
                assertEquals(10L, result.deletedFifteenMinuteCandles());
                assertEquals(15L, result.deletedDailyStockContexts());
                assertEquals(12L, result.deletedDailyDataStatuses());
                assertEquals(11L, result.deletedDailyCandleSummaries());
                assertEquals(0L, result.deletedLiveSignals());
                assertEquals(9L, result.deletedVolumeDailyBaselines());
                assertEquals(18L, result.deletedVolumeTimeWindowBaselines());
                assertEquals(5, result.clearedFrameBufferEntries());
        }

        @Test
        void runHousekeeping_onANonTradingDayCountsSessionsBackFromThePreviousSession() {
                LocalDate saturday = LocalDate.of(2026, 11, 21);
                LocalDate friday = LocalDate.of(2026, 11, 20);
                LocalDate cutoff = LocalDate.of(2026, 4, 17);

                when(timeProvider.today()).thenReturn(saturday);
                when(timeProvider.nowDateTime()).thenReturn(saturday.atTime(7, 0));
                when(runtimeSettingService.retentionCandlesSessions()).thenReturn(150);
                when(runtimeSettingService.retentionSessionsFor(org.mockito.ArgumentMatchers.anyString())).thenReturn(150);
                when(runtimeSettingService.retentionLiveSignalsDays()).thenReturn(60);
                when(tradingCalendar.isTradingDay(saturday)).thenReturn(false);
                when(tradingCalendar.previousTradingDay(saturday)).thenReturn(friday);
                when(tradingCalendar.addTradingDays(friday, -150)).thenReturn(cutoff);
                when(webSocketFrameCaptureService.clear())
                                .thenReturn(new WebSocketFrameCaptureService.ClearResult(0, "cleared"));

                service.runHousekeeping();

                org.mockito.Mockito.verify(marketCandleRepository).deleteChunkByTimeframeAndCandleTimeBefore(
                                "ONE_MINUTE", cutoff.atStartOfDay().toString(), 50_000);
                org.mockito.Mockito.verify(volumeTimeWindowBaselineRepository).deleteByTradingDateBefore(cutoff);
        }

        @Test
        void runHousekeeping_purgesLargeBacklogsInChunksAndStopsOnAShortChunk() {
                LocalDate today = LocalDate.of(2026, 6, 24);
                LocalDate cutoff = LocalDate.of(2026, 5, 25);
                when(timeProvider.today()).thenReturn(today);
                when(timeProvider.nowDateTime()).thenReturn(today.atTime(7, 0));
                when(runtimeSettingService.retentionCandlesSessions()).thenReturn(150);
                when(runtimeSettingService.retentionSessionsFor(org.mockito.ArgumentMatchers.anyString())).thenReturn(150);
                when(runtimeSettingService.retentionLiveSignalsDays()).thenReturn(30);
                when(tradingCalendar.isTradingDay(today)).thenReturn(true);
                when(tradingCalendar.addTradingDays(today, -150)).thenReturn(cutoff);
                when(marketCandleRepository.deleteChunkByTimeframeAndCandleTimeBefore(
                                "ONE_MINUTE", cutoff.atStartOfDay().toString(), 50_000))
                                .thenReturn(50_000, 50_000, 1_234);
                when(webSocketFrameCaptureService.clear())
                                .thenReturn(new WebSocketFrameCaptureService.ClearResult(0, "cleared"));

                RuntimeHousekeepingService.HousekeepingResult result = service.runHousekeeping();

                assertEquals(101_234L, result.deletedOneMinuteCandles());
                org.mockito.Mockito.verify(marketCandleRepository, org.mockito.Mockito.times(3))
                                .deleteChunkByTimeframeAndCandleTimeBefore("ONE_MINUTE", cutoff.atStartOfDay().toString(), 50_000);
        }

        @Test
        void runHousekeeping_aNegativeRetentionKeepsThatDataForever() {
                LocalDate today = LocalDate.of(2026, 6, 24);
                LocalDate cutoff = LocalDate.of(2026, 5, 25);
                when(timeProvider.today()).thenReturn(today);
                when(timeProvider.nowDateTime()).thenReturn(today.atTime(7, 0));
                when(runtimeSettingService.retentionCandlesSessions()).thenReturn(150);
                when(runtimeSettingService.retentionSessionsFor("candles.1m")).thenReturn(-1);   // keep forever
                when(runtimeSettingService.retentionSessionsFor("candles.5m")).thenReturn(150);
                when(runtimeSettingService.retentionSessionsFor("candles.15m")).thenReturn(150);
                when(runtimeSettingService.retentionSessionsFor("contexts")).thenReturn(-1);
                when(runtimeSettingService.retentionSessionsFor("baselines")).thenReturn(150);
                when(runtimeSettingService.retentionLiveSignalsDays()).thenReturn(30);
                when(tradingCalendar.isTradingDay(today)).thenReturn(true);
                when(tradingCalendar.addTradingDays(today, -150)).thenReturn(cutoff);
                when(webSocketFrameCaptureService.clear())
                                .thenReturn(new WebSocketFrameCaptureService.ClearResult(0, "cleared"));

                service.runHousekeeping();

                org.mockito.Mockito.verify(marketCandleRepository, org.mockito.Mockito.never())
                                .deleteChunkByTimeframeAndCandleTimeBefore(
                                                org.mockito.ArgumentMatchers.eq("ONE_MINUTE"),
                                                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt());
                org.mockito.Mockito.verify(marketCandleRepository).deleteChunkByTimeframeAndCandleTimeBefore(
                                "FIVE_MINUTE", cutoff.atStartOfDay().toString(), 50_000);
                org.mockito.Mockito.verifyNoInteractions(dailyStockContextRepository, dailyDataStatusRepository,
                                dailyCandleSummaryRepository);
                org.mockito.Mockito.verify(volumeTimeWindowBaselineRepository).deleteByTradingDateBefore(cutoff);
        }
}
