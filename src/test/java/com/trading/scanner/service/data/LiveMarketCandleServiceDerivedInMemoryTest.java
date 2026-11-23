package com.trading.scanner.service.data;

import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.model.CandleProcessingStatus;
import com.trading.scanner.model.CandleTimeframe;
import com.trading.scanner.model.LiveMinuteResolution;
import com.trading.scanner.model.MarketCandle;
import com.trading.scanner.model.MinuteResolutionStatus;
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

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** R27: a recompute builds 5M/15M from the minute candles it already loaded instead of querying per bucket. */
class LiveMarketCandleServiceDerivedInMemoryTest {

    private static final LocalDate DATE = LocalDate.of(2026, 8, 17);

    private MarketCandleRepository candles;
    private LiveMinuteResolutionRepository resolutions;
    private LiveMarketCandleService service;

    @BeforeEach
    void setUp() {
        candles = mock(MarketCandleRepository.class);
        resolutions = mock(LiveMinuteResolutionRepository.class);
        TimeProvider time = mock(TimeProvider.class);
        when(time.nowDateTime()).thenReturn(DATE.atTime(16, 0));
        when(time.today()).thenReturn(DATE.plusDays(5));
        service = new LiveMarketCandleService(
                candles, time, mock(DailyStockContextService.class), new IntradayIndicatorService(),
                mock(DailyDataStatusService.class), mock(ApplicationEventPublisher.class), resolutions);
        when(candles.save(any(MarketCandle.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private static MarketCandle minute(int offset, double open, double high, double low, double close, long volume) {
        return MarketCandle.builder()
                .symbol("ONGC").exchange("NSE").timeframe(CandleTimeframe.ONE_MINUTE)
                .candleTime(DATE.atTime(9, 15).plusMinutes(offset))
                .openPrice(open).highPrice(high).lowPrice(low).closePrice(close).volume(volume)
                .isFinalized(true).processingStatus(CandleProcessingStatus.RELEASED).build();
    }

    private void stubDay(List<MarketCandle> day) {
        when(candles.findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                eq("ONGC"), eq("NSE"), eq(CandleTimeframe.ONE_MINUTE), eq(DATE.atTime(9, 15)), eq(DATE.atTime(15, 29))))
                .thenReturn(day);
    }

    private List<MarketCandle> savedDerived(CandleTimeframe timeframe) {
        ArgumentCaptor<MarketCandle> captor = ArgumentCaptor.forClass(MarketCandle.class);
        verify(candles, org.mockito.Mockito.atLeastOnce()).save(captor.capture());
        // a derived candle is saved twice (values, then indicators): keep one entry per bucket
        java.util.Map<LocalDateTime, MarketCandle> byBucket = new java.util.LinkedHashMap<>();
        for (MarketCandle c : captor.getAllValues()) {
            if (c.getTimeframe() == timeframe) {
                byBucket.put(c.getCandleTime(), c);
            }
        }
        return new ArrayList<>(byBucket.values());
    }

    @Test
    @DisplayName("GIVEN 30 complete minute candles WHEN recomputed THEN 6 five-minute and 2 fifteen-minute candles are built with the right OHLCV")
    void buildsDerivedCandlesFromTheLoadedMinutes() {
        List<MarketCandle> day = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            day.add(minute(i, 100 + i, 101 + i, 99 + i, 100.5 + i, 10L + i));
        }
        stubDay(day);

        service.recomputeDerivedData("ONGC", "NSE", DATE);

        List<MarketCandle> five = savedDerived(CandleTimeframe.FIVE_MINUTE);
        List<MarketCandle> fifteen = savedDerived(CandleTimeframe.FIFTEEN_MINUTE);
        assertThat(five).hasSize(6);
        assertThat(fifteen).hasSize(2);

        MarketCandle firstFive = five.get(0);
        assertThat(firstFive.getCandleTime()).isEqualTo(DATE.atTime(9, 15));
        assertThat(firstFive.getOpenPrice()).isEqualTo(100.0);
        assertThat(firstFive.getHighPrice()).isEqualTo(105.0);
        assertThat(firstFive.getLowPrice()).isEqualTo(99.0);
        assertThat(firstFive.getClosePrice()).isEqualTo(104.5);
        assertThat(firstFive.getVolume()).isEqualTo(10L + 11 + 12 + 13 + 14);

        MarketCandle secondFifteen = fifteen.get(1);
        assertThat(secondFifteen.getCandleTime()).isEqualTo(DATE.atTime(9, 30));
        assertThat(secondFifteen.getOpenPrice()).isEqualTo(115.0);
        assertThat(secondFifteen.getClosePrice()).isEqualTo(129.5);
        assertThat(secondFifteen.getHighPrice()).isEqualTo(130.0);
        assertThat(secondFifteen.getLowPrice()).isEqualTo(114.0);
    }

    @Test
    @DisplayName("GIVEN a day recompute WHEN buckets are built THEN the minute candles and resolutions are queried once, not per bucket")
    void doesNotQueryPerBucket() {
        List<MarketCandle> day = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            day.add(minute(i, 100, 101, 99, 100, 10L));
        }
        stubDay(day);

        service.recomputeDerivedData("ONGC", "NSE", DATE);

        verify(candles, times(1)).findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                any(), any(), eq(CandleTimeframe.ONE_MINUTE), any(), any());
        verify(candles, never()).findBySymbolAndExchangeAndTimeframeAndCandleTime(any(), any(), any(), any());
        verify(resolutions, times(1)).findBySymbolAndExchangeAndMinuteTimeBetweenOrderByMinuteTimeAsc(
                any(), any(), any(), any());
    }

    @Test
    @DisplayName("GIVEN a minute with no candle and no no-trade confirmation WHEN recomputed THEN that bucket is not built (still fail-closed)")
    void missingMinuteBlocksItsBucket() {
        List<MarketCandle> day = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            if (i != 7) {
                day.add(minute(i, 100, 101, 99, 100, 10L));
            }
        }
        stubDay(day);

        service.recomputeDerivedData("ONGC", "NSE", DATE);

        List<MarketCandle> five = savedDerived(CandleTimeframe.FIVE_MINUTE);
        assertThat(five).extracting(MarketCandle::getCandleTime).containsExactly(DATE.atTime(9, 15));
        assertThat(savedDerived(CandleTimeframe.FIFTEEN_MINUTE)).isEmpty();
    }

    @Test
    @DisplayName("GIVEN a missing minute confirmed as no-trade WHEN recomputed THEN the bucket is built from the traded minutes")
    void confirmedNoTradeMinuteDoesNotBlockTheBucket() {
        List<MarketCandle> day = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            if (i != 2) {
                day.add(minute(i, 100 + i, 101 + i, 99, 100, 10L));
            }
        }
        stubDay(day);
        LiveMinuteResolution noTrade = new LiveMinuteResolution();
        noTrade.setSymbol("ONGC");
        noTrade.setExchange("NSE");
        noTrade.setMinuteTime(DATE.atTime(9, 17));
        noTrade.setStatus(MinuteResolutionStatus.NO_TRADE_CONFIRMED);
        when(resolutions.findBySymbolAndExchangeAndMinuteTimeBetweenOrderByMinuteTimeAsc(
                eq("ONGC"), eq("NSE"), eq(DATE.atTime(9, 15)), eq(DATE.atTime(15, 29))))
                .thenReturn(List.of(noTrade));

        service.recomputeDerivedData("ONGC", "NSE", DATE);

        List<MarketCandle> five = savedDerived(CandleTimeframe.FIVE_MINUTE);
        assertThat(five).hasSize(1);
        assertThat(five.get(0).getVolume()).isEqualTo(40L);
        assertThat(five.get(0).getHighPrice()).isEqualTo(105.0);
    }

    @Test
    @DisplayName("GIVEN an existing derived candle WHEN recomputed THEN it is updated in place, not duplicated")
    void existingDerivedCandleIsUpdated() {
        List<MarketCandle> day = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            day.add(minute(i, 100, 101, 99, 100, 10L));
        }
        stubDay(day);
        MarketCandle stale = MarketCandle.builder()
                .symbol("ONGC").exchange("NSE").timeframe(CandleTimeframe.FIVE_MINUTE)
                .candleTime(DATE.atTime(9, 15)).openPrice(1.0).highPrice(1.0).lowPrice(1.0).closePrice(1.0).volume(1L)
                .isFinalized(true).build();
        when(candles.findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                eq("ONGC"), eq("NSE"), eq(CandleTimeframe.FIVE_MINUTE), any(), any()))
                .thenReturn(List.of(stale));

        service.recomputeDerivedData("ONGC", "NSE", DATE);

        assertThat(savedDerived(CandleTimeframe.FIVE_MINUTE)).containsExactly(stale);
        assertThat(stale.getOpenPrice()).isEqualTo(100.0);
        assertThat(stale.getVolume()).isEqualTo(50L);
        Optional<MarketCandle> none = Optional.empty();
        assertThat(none).isEmpty();
    }

    @Test
    @DisplayName("R32: GIVEN a previous-day tail WHEN recomputed THEN the first candles get the same RSI the live path gives (window spans the session start)")
    void recomputeRsiUsesThePreSessionTailLikeTheLivePath() {
        // previous session: 60 candles with a wiggling close, then today's 5 candles
        LocalDate previous = DATE.minusDays(1);
        List<MarketCandle> tailAscending = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            double close = 100.0 + (i % 2 == 0 ? 0.4 : -0.3) + i * 0.01;
            tailAscending.add(MarketCandle.builder()
                    .symbol("ONGC").exchange("NSE").timeframe(CandleTimeframe.ONE_MINUTE)
                    .candleTime(previous.atTime(14, 30).plusMinutes(i))
                    .openPrice(close).highPrice(close + 0.2).lowPrice(close - 0.2).closePrice(close).volume(10L)
                    .isFinalized(true).processingStatus(CandleProcessingStatus.RELEASED).build());
        }
        List<MarketCandle> day = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            day.add(minute(i, 100.5 + i * 0.1, 101 + i * 0.1, 100.2, 100.8 + i * 0.1, 10L));
        }
        stubDay(day);
        List<MarketCandle> descending = new ArrayList<>(tailAscending);
        java.util.Collections.reverse(descending);
        when(candles.findTop100BySymbolAndExchangeAndTimeframeAndCandleTimeLessThanEqualOrderByCandleTimeDesc(
                eq("ONGC"), eq("NSE"), eq(CandleTimeframe.ONE_MINUTE), any())).thenReturn(descending);

        service.recomputeDerivedData("ONGC", "NSE", DATE);

        // live rule for the very first session candle: the last 100 candles up to and including it
        List<MarketCandle> liveWindow = new ArrayList<>(tailAscending);
        liveWindow.add(day.get(0));
        Double expected = new IntradayIndicatorService().calculateRsi14Wilder(liveWindow);
        assertThat(expected).isNotNull();
        assertThat(day.get(0).getRsi14()).isEqualTo(expected);

        List<MarketCandle> liveWindowLast = new ArrayList<>(tailAscending);
        liveWindowLast.addAll(day);
        assertThat(day.get(4).getRsi14()).isEqualTo(new IntradayIndicatorService().calculateRsi14Wilder(liveWindowLast));
    }
}
