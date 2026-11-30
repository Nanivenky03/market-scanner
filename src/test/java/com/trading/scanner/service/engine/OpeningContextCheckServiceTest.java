package com.trading.scanner.service.engine;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.model.CandleTimeframe;
import com.trading.scanner.model.ContextStatus;
import com.trading.scanner.model.DailyStockContext;
import com.trading.scanner.model.Exchange;
import com.trading.scanner.model.MarketCandle;
import com.trading.scanner.model.StockUniverse;
import com.trading.scanner.repository.DailyStockContextRepository;
import com.trading.scanner.repository.MarketCandleRepository;
import com.trading.scanner.repository.StockUniverseRepository;
import com.trading.scanner.service.data.BackfillQueueService;
import com.trading.scanner.service.provider.angelone.AngelOneWebSocketService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OpeningContextCheckServiceTest {

    private static final LocalDate DATE = LocalDate.of(2026, 11, 24);

    private StockUniverseRepository universe;
    private DailyStockContextRepository contexts;
    private MarketCandleRepository candles;
    private DailyStockContextService contextService;
    private BackfillQueueService backfill;
    private AngelOneWebSocketService webSocket;
    private TradingCalendar calendar;
    private TimeProvider time;
    private OpeningContextCheckService service;

    @BeforeEach
    void setUp() {
        universe = mock(StockUniverseRepository.class);
        contexts = mock(DailyStockContextRepository.class);
        candles = mock(MarketCandleRepository.class);
        contextService = mock(DailyStockContextService.class);
        backfill = mock(BackfillQueueService.class);
        webSocket = mock(AngelOneWebSocketService.class);
        calendar = mock(TradingCalendar.class);
        time = mock(TimeProvider.class);
        service = new OpeningContextCheckService(
                universe, contexts, candles, contextService, backfill, webSocket, calendar, time);

        when(calendar.isTradingDay(DATE)).thenReturn(true);
        when(universe.findByIsActiveTrueOrderBySymbolAsc()).thenReturn(List.of(stock("AAA"), stock("BBB")));
    }

    private static StockUniverse stock(String symbol) {
        return StockUniverse.builder().symbol(symbol).exchange(Exchange.NSE).build();
    }

    private static MarketCandle candle(String symbol, int hour, int minute) {
        return MarketCandle.builder().symbol(symbol).exchange("NSE").timeframe(CandleTimeframe.ONE_MINUTE)
                .candleTime(DATE.atTime(hour, minute)).build();
    }

    private void feed(LocalDateTime now, boolean connected, LocalDateTime lastData) {
        when(time.nowDateTime()).thenReturn(now);
        when(webSocket.status()).thenReturn(new AngelOneWebSocketService.Status(
                connected, false, null, null, lastData, lastData, null, null, null, null, 0, 0, 0, 0, 0));
    }

    @Test
    @DisplayName("GIVEN 09:16 WHEN onMinute THEN a context is ensured for every active stock, once per day")
    void createsContextsForEveryActiveStockOncePerDay() {
        service.onMinute(DATE.atTime(9, 16, 10));
        service.onMinute(DATE.atTime(9, 16, 40));   // same stage again: ignored

        verify(contextService, times(1)).ensureContext("AAA", "NSE", DATE);
        verify(contextService, times(1)).ensureContext("BBB", "NSE", DATE);
    }

    @Test
    @DisplayName("GIVEN a non-trading day WHEN onMinute THEN nothing happens")
    void nothingOnAHoliday() {
        LocalDate holiday = DATE.plusDays(1);
        when(calendar.isTradingDay(holiday)).thenReturn(false);

        service.onMinute(holiday.atTime(9, 16, 10));

        verify(contextService, never()).ensureContext(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("GIVEN a healthy feed WHEN a stock has no candles at 09:17 THEN its missing minutes are queued for an API check")
    void silentStockIsQueuedWhenTheFeedIsHealthy() {
        LocalDateTime now = DATE.atTime(9, 17, 10);
        feed(now, true, now.minusSeconds(2));
        when(candles.findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                eq("AAA"), eq("NSE"), eq(CandleTimeframe.ONE_MINUTE), any(), any()))
                .thenReturn(List.of(candle("AAA", 9, 15), candle("AAA", 9, 16)));
        when(candles.findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                eq("BBB"), eq("NSE"), eq(CandleTimeframe.ONE_MINUTE), any(), any()))
                .thenReturn(List.of());
        when(backfill.enqueueIntradayGap(anyString(), anyString(), any(), any(), any(), anyInt())).thenReturn(1);

        service.onMinute(now);

        verify(backfill).enqueueIntradayGap("BBB", "NSE", DATE, DATE.atTime(9, 15), DATE.atTime(9, 16), -10);
        verify(backfill, never()).enqueueIntradayGap(eq("AAA"), anyString(), any(), any(), any(), anyInt());
    }

    @Test
    @DisplayName("GIVEN only the 09:16 candle is missing WHEN checked THEN the repair starts at 09:16")
    void repairStartsAtTheFirstMissingMinute() {
        LocalDateTime now = DATE.atTime(9, 17, 10);
        feed(now, true, now.minusSeconds(2));
        when(candles.findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                anyString(), anyString(), any(), any(), any()))
                .thenReturn(List.of(candle("AAA", 9, 15)));
        when(backfill.enqueueIntradayGap(anyString(), anyString(), any(), any(), any(), anyInt())).thenReturn(1);

        service.silentCheck(DATE, DATE.atTime(9, 15), DATE.atTime(9, 16));

        verify(backfill).enqueueIntradayGap("AAA", "NSE", DATE, DATE.atTime(9, 16), DATE.atTime(9, 16), -10);
    }

    @Test
    @DisplayName("GIVEN the websocket is down or data stopped WHEN checked THEN no inference is made and nothing is queued")
    void nothingIsInferredWhenTheFeedIsNotHealthy() {
        LocalDateTime now = DATE.atTime(9, 17, 10);

        feed(now, false, now.minusSeconds(2));
        assertThat(service.silentCheck(DATE, DATE.atTime(9, 15), DATE.atTime(9, 16))).isEqualTo(-1);

        feed(now, true, now.minusMinutes(5));          // connected but no data for 5 minutes
        assertThat(service.silentCheck(DATE, DATE.atTime(9, 15), DATE.atTime(9, 16))).isEqualTo(-1);

        feed(now, true, null);                          // connected, never received data
        assertThat(service.silentCheck(DATE, DATE.atTime(9, 15), DATE.atTime(9, 16))).isEqualTo(-1);

        verify(backfill, never()).enqueueIntradayGap(anyString(), anyString(), any(), any(), any(), anyInt());
    }

    @Test
    @DisplayName("GIVEN silent stocks were queued WHEN the refresh stage runs THEN exactly those contexts are rebuilt")
    void refreshRebuildsOnlyTheSilentStocks() {
        LocalDateTime now = DATE.atTime(9, 17, 10);
        feed(now, true, now.minusSeconds(2));
        when(candles.findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                eq("AAA"), anyString(), any(), any(), any())).thenReturn(List.of(candle("AAA", 9, 15), candle("AAA", 9, 16)));
        when(candles.findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                eq("BBB"), anyString(), any(), any(), any())).thenReturn(List.of());
        when(backfill.enqueueIntradayGap(anyString(), anyString(), any(), any(), any(), anyInt())).thenReturn(1);
        when(contextService.rebuildFromStoredCandles("BBB", "NSE", DATE)).thenReturn(true);

        service.silentCheck(DATE, DATE.atTime(9, 15), DATE.atTime(9, 16));
        int rebuilt = service.refreshSilentContexts(DATE);

        assertThat(rebuilt).isEqualTo(1);
        verify(contextService).rebuildFromStoredCandles("BBB", "NSE", DATE);
        verify(contextService, never()).rebuildFromStoredCandles(eq("AAA"), anyString(), any());
    }

    @Test
    @DisplayName("GIVEN one stock without a complete context WHEN the 09:30 alert runs THEN exactly that stock is reported")
    void incompleteContextsAreReported() {
        DailyStockContext complete = DailyStockContext.builder().symbol("AAA").exchange("NSE").tradingDate(DATE)
                .contextStatus(ContextStatus.COMPLETE).build();
        when(contexts.findBySymbolAndExchangeAndTradingDate("AAA", "NSE", DATE)).thenReturn(Optional.of(complete));
        when(contexts.findBySymbolAndExchangeAndTradingDate("BBB", "NSE", DATE)).thenReturn(Optional.empty());

        assertThat(service.alertIncompleteContexts(DATE)).containsExactly("BBB");
    }
}
