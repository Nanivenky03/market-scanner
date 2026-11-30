package com.trading.scanner.service.data;

import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.repository.LiveMinuteResolutionRepository;
import com.trading.scanner.repository.MarketCandleRepository;
import com.trading.scanner.service.engine.DailyDataStatusService;
import com.trading.scanner.service.engine.DailyStockContextService;
import com.trading.scanner.service.engine.IntradayIndicatorService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** A corrupt tick must never reach a candle, and the affected minute must be queued for API repair. */
class LiveMarketCandleServiceTickGuardTest {

    private ApplicationEventPublisher eventPublisher;
    private LiveMarketCandleService service;

    @BeforeEach
    void setUp() {
        eventPublisher = mock(ApplicationEventPublisher.class);
        service = new LiveMarketCandleService(
                mock(MarketCandleRepository.class),
                mock(TimeProvider.class),
                mock(DailyStockContextService.class),
                mock(IntradayIndicatorService.class),
                mock(DailyDataStatusService.class),
                eventPublisher,
                mock(LiveMinuteResolutionRepository.class));
    }

    private LiveMarketCandleService.IngestResult tick(LocalDateTime time, double price, Long dayVolume) {
        return service.ingestTick(new LiveMarketCandleService.TickInput(
                "ONGC", "NSE", time, price, 10L, dayVolume));
    }

    @Test
    @DisplayName("GIVEN an accepted price WHEN a corrupt tick (5.6e12, 0.01, 10x) arrives THEN it is rejected and the open candle is untouched")
    void corruptTicksNeverTouchTheOpenCandle() {
        LocalDateTime t = LocalDateTime.of(2026, 11, 23, 10, 15, 5);
        assertThat(tick(t, 250.0, 100L).accepted()).isTrue();

        for (double bad : new double[] { 5.629499534213e12, 0.01, 2500.0, -1.0 }) {
            LocalDateTime when = t.plusSeconds(10);
            LiveMarketCandleService.IngestResult result = tick(when, bad, 110L);
            assertThat(result.accepted()).as("price %s", bad).isFalse();
            assertThat(result.message()).startsWith("Rejected corrupt tick");
        }

        List<LiveMarketCandleService.OpenCandleView> open = service.openCandles();
        assertThat(open).hasSize(1);
        assertThat(open.get(0).highPrice()).isEqualTo(250.0);
        assertThat(open.get(0).lowPrice()).isEqualTo(250.0);
        assertThat(open.get(0).closePrice()).isEqualTo(250.0);
    }

    @Test
    @DisplayName("GIVEN a corrupt tick inside market hours WHEN rejected THEN exactly one gap event is published for that minute, however many bad ticks follow")
    void rejectedMinuteIsQueuedForRepairOnce() {
        LocalDateTime t = LocalDateTime.of(2026, 11, 23, 10, 15, 5);
        tick(t, 250.0, 100L);

        tick(t.plusSeconds(10), 0.01, 101L);
        tick(t.plusSeconds(20), 9_999_999.0, 102L);
        tick(t.plusSeconds(30), 0.02, 103L);

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, times(1)).publishEvent(captor.capture());
        IntradayGapDetectedEvent event = (IntradayGapDetectedEvent) captor.getValue();
        assertThat(event.symbol()).isEqualTo("ONGC");
        assertThat(event.fromTime()).isEqualTo(LocalDateTime.of(2026, 11, 23, 10, 15));
        assertThat(event.toTime()).isEqualTo(LocalDateTime.of(2026, 11, 23, 10, 15));
    }

    @Test
    @DisplayName("GIVEN a corrupt tick before the open WHEN rejected THEN no repair is queued (outside market hours)")
    void preOpenRejectionQueuesNoRepair() {
        tick(LocalDateTime.of(2026, 11, 23, 9, 5, 0), 250.0, 100L);
        tick(LocalDateTime.of(2026, 11, 23, 9, 5, 10), 0.01, 101L);

        verifyNoInteractions(eventPublisher);
    }

    @Test
    @DisplayName("GIVEN cumulative volume going backwards WHEN a tick arrives THEN it is rejected like a corrupt price")
    void decreasingVolumeIsRejected() {
        LocalDateTime t = LocalDateTime.of(2026, 11, 23, 10, 15, 5);
        tick(t, 250.0, 1_000L);

        LiveMarketCandleService.IngestResult result = tick(t.plusSeconds(10), 250.5, 400L);

        assertThat(result.accepted()).isFalse();
        assertThat(service.openCandles().get(0).closePrice()).isEqualTo(250.0);
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher, times(1)).publishEvent(captor.capture());
        assertThat(captor.getValue()).isInstanceOf(IntradayGapDetectedEvent.class);
    }
}
