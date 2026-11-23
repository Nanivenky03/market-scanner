package com.trading.scanner.service.engine;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.model.CandleProcessingStatus;
import com.trading.scanner.model.CandleQualityStatus;
import com.trading.scanner.model.CandleTimeframe;
import com.trading.scanner.model.DailyStockContext;
import com.trading.scanner.model.MarketCandle;
import com.trading.scanner.model.StockPrice;
import com.trading.scanner.model.VolumeDailyBaseline;
import com.trading.scanner.model.VolumeTimeWindowBaseline;
import com.trading.scanner.repository.DailyStockContextRepository;
import com.trading.scanner.repository.MarketCandleRepository;
import com.trading.scanner.repository.StockPriceRepository;
import com.trading.scanner.repository.VolumeDailyBaselineRepository;
import com.trading.scanner.repository.VolumeTimeWindowBaselineRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** R11 + R12: carry-forward cumulative volume, median across sessions, special sessions left out. */
class VolumeBaselineMedianCarryForwardTest {

    private static final LocalDate COMPLETED = LocalDate.of(2026, 7, 14);
    private static final LocalDate EFFECTIVE = LocalDate.of(2026, 7, 15);

    private DailyStockContextRepository contexts;
    private StockPriceRepository prices;
    private MarketCandleRepository candles;
    private VolumeDailyBaselineRepository dailyRepo;
    private VolumeTimeWindowBaselineRepository windowRepo;
    private TradingCalendar calendar;
    private VolumeBaselineService service;

    @BeforeEach
    void setUp() {
        contexts = mock(DailyStockContextRepository.class);
        prices = mock(StockPriceRepository.class);
        candles = mock(MarketCandleRepository.class);
        dailyRepo = mock(VolumeDailyBaselineRepository.class);
        windowRepo = mock(VolumeTimeWindowBaselineRepository.class);
        calendar = mock(TradingCalendar.class);
        TimeProvider time = mock(TimeProvider.class);
        service = new VolumeBaselineService(contexts, prices, candles, dailyRepo, windowRepo, calendar, time);

        when(calendar.isTradingDay(any())).thenReturn(true);
        when(calendar.nextTradingDay(COMPLETED)).thenReturn(EFFECTIVE);
        when(time.nowDateTime()).thenReturn(COMPLETED.atTime(16, 5));
        when(contexts.findByTradingDateOrderBySymbolAsc(COMPLETED)).thenReturn(List.of(
                DailyStockContext.builder().symbol("ONGC").exchange("NSE").tradingDate(COMPLETED).build()));
        when(dailyRepo.findBySymbolAndExchangeAndTradingDate("ONGC", "NSE", EFFECTIVE)).thenReturn(Optional.empty());
        when(windowRepo.findBySymbolAndExchangeAndTradingDate("ONGC", "NSE", EFFECTIVE)).thenReturn(List.of());
    }

    private static List<LocalDate> dates(int count) {
        List<LocalDate> list = new ArrayList<>();
        for (int i = count - 1; i >= 0; i--) {
            list.add(COMPLETED.minusDays(i));
        }
        return list;
    }

    private void prices(List<LocalDate> dates) {
        List<StockPrice> list = new ArrayList<>();
        for (LocalDate d : dates) {
            list.add(StockPrice.builder().symbol("ONGC").date(d).volume(1000).build());
        }
        when(prices.findBySymbolAndDateLessThanEqualOrderByDateAsc("ONGC", COMPLETED)).thenReturn(list);
    }

    private static MarketCandle candle(LocalDate date, int minuteOfSession, long volume) {
        return MarketCandle.builder()
                .symbol("ONGC").exchange("NSE").timeframe(CandleTimeframe.ONE_MINUTE)
                .candleTime(date.atTime(9, 15).plusMinutes(minuteOfSession))
                .openPrice(100.0).highPrice(101.0).lowPrice(99.0).closePrice(100.0).volume(volume)
                .isFinalized(true).qualityStatus(CandleQualityStatus.LIVE)
                .processingStatus(CandleProcessingStatus.RELEASED).build();
    }

    private void candles(List<MarketCandle> list) {
        when(candles.findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                eq("ONGC"), eq("NSE"), eq(CandleTimeframe.ONE_MINUTE), any(), any())).thenReturn(list);
    }

    @SuppressWarnings("unchecked")
    private List<VolumeTimeWindowBaseline> savedWindows() {
        ArgumentCaptor<List<VolumeTimeWindowBaseline>> captor = ArgumentCaptor.forClass(List.class);
        verify(windowRepo).saveAll(captor.capture());
        return captor.getValue();
    }

    private static VolumeTimeWindowBaseline at(List<VolumeTimeWindowBaseline> rows, int minute) {
        return rows.stream().filter(r -> r.getSessionMinute() == minute).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("GIVEN thin sessions with no candle at some minutes WHEN baselined THEN the cumulative volume is carried forward and the MEDIAN is stored for every minute")
    void carriesForwardAndTakesTheMedian() {
        List<LocalDate> days = dates(20);
        prices(days);
        List<MarketCandle> list = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            if (i < 15) {
                list.add(candle(days.get(i), 0, 100));      // 15 sessions: 100 shares at minute 0
            } else {
                list.add(candle(days.get(i), 2, 1000));     // 5 sessions: first trade only at minute 2, 1000 shares
            }
        }
        candles(list);

        service.preCalculateForCompletedTradingDay(COMPLETED);

        List<VolumeTimeWindowBaseline> rows = savedWindows();
        assertThat(rows).hasSize(375);                                  // every minute, not only traded ones
        assertThat(at(rows, 0).getAvgCumulativeVolume20()).isEqualTo(100L);   // 15x100 and 5x0 -> median 100
        assertThat(at(rows, 2).getAvgCumulativeVolume20()).isEqualTo(100L);   // 15x100 and 5x1000 -> median 100
        assertThat(at(rows, 374).getAvgCumulativeVolume20()).isEqualTo(100L); // carried to the end of the day
        assertThat(at(rows, 5).getSampleDays()).isEqualTo(20);
    }

    @Test
    @DisplayName("GIVEN one huge results-day session WHEN baselined THEN the median ignores it (a mean would not)")
    void medianIgnoresASpikeSession() {
        List<LocalDate> days = dates(20);
        prices(days);
        List<MarketCandle> list = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            list.add(candle(days.get(i), 0, i == 19 ? 1_000_000 : 100));
        }
        candles(list);

        service.preCalculateForCompletedTradingDay(COMPLETED);

        assertThat(at(savedWindows(), 10).getAvgCumulativeVolume20()).isEqualTo(100L);
    }

    @Test
    @DisplayName("GIVEN a date that is not a regular trading day (Sunday Muhurat) in the price history WHEN baselined THEN it is excluded and 20 regular sessions are used")
    void nonTradingDayIsExcludedFromTheLookback() {
        List<LocalDate> days = dates(21);
        LocalDate muhurat = days.get(10);
        prices(days);
        when(calendar.isTradingDay(muhurat)).thenReturn(false);
        List<MarketCandle> list = new ArrayList<>();
        for (LocalDate d : days) {
            list.add(candle(d, 0, d.equals(muhurat) ? 9_999_999 : 100));
        }
        candles(list);

        service.preCalculateForCompletedTradingDay(COMPLETED);

        ArgumentCaptor<VolumeDailyBaseline> daily = ArgumentCaptor.forClass(VolumeDailyBaseline.class);
        verify(dailyRepo).save(daily.capture());
        assertThat(daily.getValue().getSampleDays()).isEqualTo(20);
        VolumeTimeWindowBaseline row = at(savedWindows(), 0);
        assertThat(row.getSampleDays()).isEqualTo(20);
        assertThat(row.getAvgCumulativeVolume20()).isEqualTo(100L);
    }

    @Test
    @DisplayName("GIVEN a trading day on which NIFTY has far fewer than 375 candles (short session) WHEN baselined THEN that session is excluded")
    void shortNiftySessionIsExcluded() {
        List<LocalDate> days = dates(21);
        LocalDate shortDay = days.get(5);
        prices(days);
        when(candles.countBySymbolAndExchangeAndTimeframeAndCandleTimeBetween(
                eq("NIFTY"), eq("NSE"), eq(CandleTimeframe.ONE_MINUTE), any(), any())).thenReturn(375L);
        when(candles.countBySymbolAndExchangeAndTimeframeAndCandleTimeBetween(
                eq("NIFTY"), eq("NSE"), eq(CandleTimeframe.ONE_MINUTE),
                eq(shortDay.atTime(9, 15)), any())).thenReturn(60L);
        List<MarketCandle> list = new ArrayList<>();
        for (LocalDate d : days) {
            list.add(candle(d, 0, 100));
        }
        candles(list);

        service.preCalculateForCompletedTradingDay(COMPLETED);

        assertThat(at(savedWindows(), 0).getSampleDays()).isEqualTo(20);
    }

    @Test
    @DisplayName("GIVEN only 12 of the 20 sessions have any candle WHEN baselined THEN 12 sessions are counted, not 20 with false zeros")
    void sessionsWithoutCandlesAreNotCounted() {
        List<LocalDate> days = dates(20);
        prices(days);
        List<MarketCandle> list = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            list.add(candle(days.get(i), 0, 500));
        }
        candles(list);

        service.preCalculateForCompletedTradingDay(COMPLETED);

        VolumeTimeWindowBaseline row = at(savedWindows(), 100);
        assertThat(row.getSampleDays()).isEqualTo(12);
        assertThat(row.getAvgCumulativeVolume20()).isEqualTo(500L);
    }

    @Test
    @DisplayName("GIVEN fewer than 10 sessions with candles WHEN baselined THEN no minute-level baseline is written (fail closed), the daily one still is")
    void tooFewCandleSessionsWritesNoMinuteBaseline() {
        List<LocalDate> days = dates(20);
        prices(days);
        List<MarketCandle> list = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            list.add(candle(days.get(i), 0, 500));
        }
        candles(list);

        VolumeBaselineService.PreCalculationResult result = service.preCalculateForCompletedTradingDay(COMPLETED);

        assertThat(result.upsertedDailyBaselines()).isEqualTo(1);
        assertThat(result.upsertedTimeWindowBaselines()).isZero();
        verify(windowRepo, never()).saveAll(any());
    }

    @Test
    @DisplayName("median: odd count takes the middle, even count the rounded mean of the two middle values, input is not modified")
    void medianHelper() {
        long[] odd = { 5, 1, 9 };
        assertThat(VolumeBaselineService.median(odd)).isEqualTo(5L);
        assertThat(odd).containsExactly(5, 1, 9);
        assertThat(VolumeBaselineService.median(new long[] { 4, 1, 3, 2 })).isEqualTo(3L);   // (2+3)/2 = 2.5 -> 3
        assertThat(VolumeBaselineService.median(new long[] { 7 })).isEqualTo(7L);
        assertThat(VolumeBaselineService.median(new long[] { 0, 0, 100 })).isZero();
    }
}
