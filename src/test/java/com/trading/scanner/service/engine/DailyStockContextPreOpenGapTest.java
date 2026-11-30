package com.trading.scanner.service.engine;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.model.CandleProcessingStatus;
import com.trading.scanner.model.CandleQualityStatus;
import com.trading.scanner.model.CandleTimeframe;
import com.trading.scanner.model.DailyStockContext;
import com.trading.scanner.model.Exchange;
import com.trading.scanner.model.MarketCandle;
import com.trading.scanner.model.StockPrice;
import com.trading.scanner.repository.DailyStockContextRepository;
import com.trading.scanner.repository.MarketCandleRepository;
import com.trading.scanner.repository.StockPriceRepository;
import com.trading.scanner.repository.StockUniverseRepository;
import com.trading.scanner.repository.VolumeTimeWindowBaselineRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** R08: the gap uses the 09:08 pre-open price, and is withheld (fail closed) when it disagrees with the first candle. */
class DailyStockContextPreOpenGapTest {

    private static final LocalDate DATE = LocalDate.of(2026, 6, 24);

    private DailyStockContextRepository contexts;
    private MarketCandleRepository candles;
    private StockPriceRepository prices;
    private DailyStockContextService service;
    private TimeProvider time;

    @BeforeEach
    void setUp() {
        contexts = mock(DailyStockContextRepository.class);
        candles = mock(MarketCandleRepository.class);
        prices = mock(StockPriceRepository.class);
        TradingCalendar calendar = mock(TradingCalendar.class);
        TimeProvider time = mock(TimeProvider.class);
        this.time = time;
        service = new DailyStockContextService(
                contexts, candles, prices, mock(VolumeTimeWindowBaselineRepository.class),
                mock(StockUniverseRepository.class), mock(MarketStateService.class), calendar, time);

        when(calendar.previousTradingDay(DATE)).thenReturn(LocalDate.of(2026, 6, 23));
        when(time.nowDateTime()).thenReturn(DATE.atTime(9, 15, 30));
        when(contexts.findBySymbolAndExchangeAndTradingDate("TCS", "NSE", DATE)).thenReturn(Optional.empty());
        when(prices.findBySymbolAndDateLessThanEqualOrderByDateAsc("TCS", DATE)).thenReturn(List.of(
                StockPrice.builder().symbol("TCS").date(LocalDate.of(2026, 6, 23))
                        .openPrice(3200.0).highPrice(3250.0).lowPrice(3180.0).closePrice(3200.0).volume(1000).build()));
        when(contexts.save(any(DailyStockContext.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private static MarketCandle candle(LocalDateTime time, double open, double close) {
        return MarketCandle.builder()
                .symbol("TCS").exchange("NSE").timeframe(CandleTimeframe.ONE_MINUTE).candleTime(time)
                .openPrice(open).highPrice(Math.max(open, close) + 1).lowPrice(Math.min(open, close) - 1)
                .closePrice(close).volume(1000L).source("TEST").isFinalized(true)
                .qualityStatus(CandleQualityStatus.LIVE).processingStatus(CandleProcessingStatus.RELEASED).build();
    }

    private DailyStockContext run(Double preOpenClose, double firstCandleOpen) {
        if (preOpenClose != null) {
            when(candles.findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                    "TCS", "NSE", CandleTimeframe.ONE_MINUTE, DATE.atTime(9, 8), DATE.atTime(9, 14)))
                    .thenReturn(List.of(candle(DATE.atTime(9, 8), preOpenClose, preOpenClose)));
        }
        service.processFinalizedOneMinuteCandle(candle(DATE.atTime(9, 15), firstCandleOpen, firstCandleOpen + 1));
        ArgumentCaptor<DailyStockContext> captor = ArgumentCaptor.forClass(DailyStockContext.class);
        verify(contexts).save(captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("GIVEN a pre-open price that matches the first candle open WHEN built THEN the gap is computed from the pre-open price")
    void gapUsesThePreOpenPriceWhenItAgrees() {
        DailyStockContext context = run(3264.0, 3265.0);   // +2.0% vs previous close 3200, open differs by 0.03%

        assertThat(context.getGapPct()).isCloseTo(2.0, org.assertj.core.data.Offset.offset(0.0001));
    }

    @Test
    @DisplayName("GIVEN a pre-open price far from the first candle open WHEN built THEN the gap is withheld and the context is not COMPLETE (no trade)")
    void gapIsWithheldWhenThePreOpenPriceDisagrees() {
        DailyStockContext context = run(3264.0, 3500.0);   // 6.7% apart

        assertThat(context.getGapPct()).isNull();
        assertThat(context.getContextStatus()).isNotEqualTo(com.trading.scanner.model.ContextStatus.COMPLETE);
    }

    @Test
    @DisplayName("GIVEN no pre-open candle WHEN built THEN the gap falls back to the first candle open (unchanged behaviour)")
    void gapFallsBackToFirstCandleOpenWithoutPreOpen() {
        DailyStockContext context = run(null, 3264.0);

        assertThat(context.getGapPct()).isCloseTo(2.0, org.assertj.core.data.Offset.offset(0.0001));
    }

    @Test
    @DisplayName("R10: GIVEN the newest daily bar is older than the previous trading day WHEN built THEN no stale close is used and the stock is skipped")
    void staleDailyBarIsNotUsedAsThePreviousDay() {
        when(prices.findBySymbolAndDateLessThanEqualOrderByDateAsc("TCS", DATE)).thenReturn(List.of(
                StockPrice.builder().symbol("TCS").date(LocalDate.of(2026, 6, 19))   // 23rd is missing
                        .openPrice(3000.0).highPrice(3050.0).lowPrice(2980.0).closePrice(3010.0).volume(1000).build()));

        DailyStockContext context = run(null, 3264.0);

        assertThat(context.getPrevDayClose()).isNull();
        assertThat(context.getPrevDayHigh()).isNull();
        assertThat(context.getGapPct()).isNull();
        assertThat(context.getSkipToday()).isTrue();
    }

    @Test
    @DisplayName("R10: GIVEN both older bars and the previous trading day's bar WHEN built THEN the previous trading day's bar is the one used")
    void exactPreviousTradingDayBarIsUsed() {
        when(prices.findBySymbolAndDateLessThanEqualOrderByDateAsc("TCS", DATE)).thenReturn(List.of(
                StockPrice.builder().symbol("TCS").date(LocalDate.of(2026, 6, 19))
                        .openPrice(3000.0).highPrice(3050.0).lowPrice(2980.0).closePrice(3010.0).volume(1000).build(),
                StockPrice.builder().symbol("TCS").date(LocalDate.of(2026, 6, 23))
                        .openPrice(3200.0).highPrice(3250.0).lowPrice(3180.0).closePrice(3200.0).volume(1000).build()));

        DailyStockContext context = run(null, 3264.0);

        assertThat(context.getPrevDayClose()).isEqualTo(3200.0);
        assertThat(context.getSkipToday()).isFalse();
    }

    private List<MarketCandle> firstWindowWithout(int missingMinute) {
        java.util.ArrayList<MarketCandle> list = new java.util.ArrayList<>();
        for (int m = 15; m <= 19; m++) {
            if (m != missingMinute) {
                list.add(candle(DATE.atTime(9, m), 3265.0 + m - 15, 3266.0 + m - 15));
            }
        }
        return list;
    }

    private DailyStockContext runFirstWindow(List<MarketCandle> window,
            com.trading.scanner.repository.LiveMinuteResolutionRepository resolutionRepository) {
        service.setLiveMinuteResolutionRepository(resolutionRepository);
        when(candles.findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                "TCS", "NSE", CandleTimeframe.ONE_MINUTE, DATE.atTime(9, 15), window.get(window.size() - 1).getCandleTime()))
                .thenReturn(window);
        service.processFinalizedOneMinuteCandle(window.get(window.size() - 1));
        ArgumentCaptor<DailyStockContext> captor = ArgumentCaptor.forClass(DailyStockContext.class);
        verify(contexts).save(captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("R14: GIVEN one first-window minute with no candle that is CONFIRMED no-trade WHEN built THEN the first candle is built from the traded minutes")
    void firstCandleUsesTradedMinutesWhenTheMissingOneIsConfirmedNoTrade() {
        com.trading.scanner.model.LiveMinuteResolution noTrade = new com.trading.scanner.model.LiveMinuteResolution();
        noTrade.setMinuteTime(DATE.atTime(9, 17));
        noTrade.setStatus(com.trading.scanner.model.MinuteResolutionStatus.NO_TRADE_CONFIRMED);
        com.trading.scanner.repository.LiveMinuteResolutionRepository resolutions =
                mock(com.trading.scanner.repository.LiveMinuteResolutionRepository.class);
        when(resolutions.findBySymbolAndExchangeAndMinuteTimeBetweenOrderByMinuteTimeAsc(
                "TCS", "NSE", DATE.atTime(9, 15), DATE.atTime(9, 19))).thenReturn(List.of(noTrade));

        DailyStockContext context = runFirstWindow(firstWindowWithout(17), resolutions);

        assertThat(context.getFirstCandleReady()).isTrue();
        assertThat(context.getFirstCandleOpen()).isEqualTo(3265.0);
    }

    @Test
    @DisplayName("R14: GIVEN a missing first-window minute that is NOT confirmed no-trade WHEN built THEN the first candle is not ready (fail closed)")
    void firstCandleIsNotReadyWhenAMissingMinuteIsUnconfirmed() {
        com.trading.scanner.repository.LiveMinuteResolutionRepository resolutions =
                mock(com.trading.scanner.repository.LiveMinuteResolutionRepository.class);
        when(resolutions.findBySymbolAndExchangeAndMinuteTimeBetweenOrderByMinuteTimeAsc(
                "TCS", "NSE", DATE.atTime(9, 15), DATE.atTime(9, 19))).thenReturn(List.of());

        DailyStockContext context = runFirstWindow(firstWindowWithout(17), resolutions);

        assertThat(context.getFirstCandleReady()).isFalse();
    }

    @Test
    @DisplayName("R14: ensureContext creates a previous-day-facts context for a stock that never traded, once")
    void ensureContextCreatesAContextForASilentStock() {
        boolean first = service.ensureContext("TCS", "NSE", DATE);

        ArgumentCaptor<DailyStockContext> captor = ArgumentCaptor.forClass(DailyStockContext.class);
        verify(contexts).save(captor.capture());
        assertThat(first).isTrue();
        assertThat(captor.getValue().getPrevDayClose()).isEqualTo(3200.0);
        assertThat(captor.getValue().getFirstCandleReady()).isFalse();

        when(contexts.findBySymbolAndExchangeAndTradingDate("TCS", "NSE", DATE))
                .thenReturn(Optional.of(captor.getValue()));
        assertThat(service.ensureContext("TCS", "NSE", DATE)).isFalse();
    }

    @Test
    @DisplayName("openAgreesWithPreOpen: within 3% agrees, beyond disagrees, missing or non-positive values are not a disagreement")
    void toleranceBoundaries() {
        assertThat(DailyStockContextService.openAgreesWithPreOpen(100.0, 102.9)).isTrue();
        assertThat(DailyStockContextService.openAgreesWithPreOpen(100.0, 97.1)).isTrue();
        assertThat(DailyStockContextService.openAgreesWithPreOpen(100.0, 103.5)).isFalse();
        assertThat(DailyStockContextService.openAgreesWithPreOpen(100.0, 96.0)).isFalse();
        assertThat(DailyStockContextService.openAgreesWithPreOpen(null, 100.0)).isTrue();
        assertThat(DailyStockContextService.openAgreesWithPreOpen(100.0, null)).isTrue();
        assertThat(DailyStockContextService.openAgreesWithPreOpen(0.0, 100.0)).isTrue();
        assertThat(Exchange.NSE).isNotNull();
    }

    @Test
    @DisplayName("R09: GIVEN today's NSE flags WHEN the context is built THEN the ban, corporate-action and results flags are set and the stock is skipped")
    void nseFlagsAreAppliedToTodaysContext() {
        com.trading.scanner.service.runtime.NseFlagService flags = mock(com.trading.scanner.service.runtime.NseFlagService.class);
        when(time.today()).thenReturn(DATE);
        when(flags.isInFoBan("TCS", DATE)).thenReturn(true);
        when(flags.hasCorporateAction("TCS", DATE)).thenReturn(true);
        when(flags.hadResultsRecently("TCS", DATE)).thenReturn(false);
        service.setNseFlagService(flags);

        DailyStockContext context = run(null, 3264.0);

        assertThat(context.getFoBanFlag()).isTrue();
        assertThat(context.getCorporateActionFlag()).isTrue();
        assertThat(context.getResultsLast3dFlag()).isFalse();
        assertThat(context.getSkipToday()).isTrue();
    }

    @Test
    @DisplayName("R09: GIVEN a context for a past date WHEN built THEN today's flags are not applied")
    void nseFlagsAreNotAppliedToPastDates() {
        com.trading.scanner.service.runtime.NseFlagService flags = mock(com.trading.scanner.service.runtime.NseFlagService.class);
        when(time.today()).thenReturn(DATE.plusDays(30));
        when(flags.isInFoBan("TCS", DATE)).thenReturn(true);
        service.setNseFlagService(flags);

        DailyStockContext context = run(null, 3264.0);

        assertThat(context.getFoBanFlag()).isFalse();
        assertThat(context.getSkipToday()).isFalse();
    }
}
