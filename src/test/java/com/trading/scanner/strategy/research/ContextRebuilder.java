package com.trading.scanner.strategy.research;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.model.CandleTimeframe;
import com.trading.scanner.model.DailyStockContext;
import com.trading.scanner.model.MarketCandle;
import com.trading.scanner.model.StockPrice;
import com.trading.scanner.repository.DailyStockContextRepository;
import com.trading.scanner.repository.MarketCandleRepository;
import com.trading.scanner.repository.StockPriceRepository;
import com.trading.scanner.repository.StockUniverseRepository;
import com.trading.scanner.repository.VolumeTimeWindowBaselineRepository;
import com.trading.scanner.service.engine.DailyStockContextService;
import com.trading.scanner.service.engine.MarketStateService;
import com.trading.scanner.strategy.replay.HistoricalMarketDay;
import org.mockito.Mockito;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

/**
 * Rebuilds daily contexts for a replay day by running the PRODUCTION DailyStockContextService against in-memory
 * repositories (stored daily bars and the day's stored 1M candles). Nothing is written to the database.
 *
 * Why this exists: the stored contexts of sessions before 2026-09-30 have no previous-day facts, because the
 * production lookup ignores stock_prices rows older than stock_universe.active_from (2026-09-29, the seed date).
 * Here the universe lookup returns nothing, so the full stored history is used.
 */
final class ContextRebuilder {

    private static final LocalTime OPENING_RANGE_LAST = LocalTime.of(9, 29, 59);

    private final DailyStockContextService service;
    private final Map<String, List<MarketCandle>> candlesBySymbol = new HashMap<>();
    private final Map<String, DailyStockContext> saved = new HashMap<>();
    private volatile LocalDate today;

    ContextRebuilder(Map<String, List<StockPrice>> pricesBySymbol, List<LocalDate> tradingDates) {
        List<LocalDate> sortedDates = new ArrayList<>(tradingDates);
        Collections.sort(sortedDates);

        DailyStockContextRepository contextRepo = Mockito.mock(DailyStockContextRepository.class);
        when(contextRepo.findBySymbolAndExchangeAndTradingDate(anyString(), anyString(), any()))
                .thenAnswer(inv -> Optional.ofNullable(saved.get((String) inv.getArgument(0))));
        when(contextRepo.save(any(DailyStockContext.class))).thenAnswer(inv -> {
            DailyStockContext c = inv.getArgument(0);
            saved.put(c.getSymbol(), c);
            return c;
        });

        MarketCandleRepository candleRepo = Mockito.mock(MarketCandleRepository.class);
        when(candleRepo.findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                anyString(), anyString(), any(CandleTimeframe.class), any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenAnswer(inv -> {
                    String symbol = inv.getArgument(0);
                    CandleTimeframe tf = inv.getArgument(2);
                    LocalDateTime from = inv.getArgument(3);
                    LocalDateTime to = inv.getArgument(4);
                    if (tf != CandleTimeframe.ONE_MINUTE) {
                        return List.of();
                    }
                    List<MarketCandle> out = new ArrayList<>();
                    for (MarketCandle c : candlesBySymbol.getOrDefault(symbol, List.of())) {
                        if (!c.getCandleTime().isBefore(from) && !c.getCandleTime().isAfter(to)) {
                            out.add(c);
                        }
                    }
                    return out;
                });

        StockPriceRepository priceRepo = Mockito.mock(StockPriceRepository.class);
        when(priceRepo.findBySymbolAndDateLessThanEqualOrderByDateAsc(anyString(), any(LocalDate.class)))
                .thenAnswer(inv -> {
                    String symbol = inv.getArgument(0);
                    LocalDate upTo = inv.getArgument(1);
                    List<StockPrice> out = new ArrayList<>();
                    for (StockPrice p : pricesBySymbol.getOrDefault(symbol, List.of())) {
                        if (!p.getDate().isAfter(upTo)) {
                            out.add(p);
                        }
                    }
                    return out;
                });

        VolumeTimeWindowBaselineRepository baselineRepo = Mockito.mock(VolumeTimeWindowBaselineRepository.class);
        StockUniverseRepository universeRepo = Mockito.mock(StockUniverseRepository.class);
        MarketStateService marketStateService = Mockito.mock(MarketStateService.class);

        TradingCalendar calendar = Mockito.mock(TradingCalendar.class);
        when(calendar.isTradingDay(any())).thenAnswer(inv -> sortedDates.contains((LocalDate) inv.getArgument(0)));
        when(calendar.previousTradingDay(any())).thenAnswer(inv -> {
            LocalDate d = inv.getArgument(0);
            LocalDate prev = null;
            for (LocalDate t : sortedDates) {
                if (t.isBefore(d)) {
                    prev = t;
                } else {
                    break;
                }
            }
            if (prev == null) {
                throw new IllegalStateException("no previous trading day before " + d);
            }
            return prev;
        });

        TimeProvider clock = new TimeProvider() {
            @Override
            public LocalDate today() {
                return today;
            }

            @Override
            public LocalDateTime nowDateTime() {
                return today.atTime(10, 0);
            }
        };

        this.service = new DailyStockContextService(
                contextRepo, candleRepo, priceRepo, baselineRepo, universeRepo, marketStateService, calendar, clock);
    }

    /** Builds one context per stock that has opening-range candles on the day. */
    Map<String, DailyStockContext> rebuild(HistoricalMarketDay day, Collection<String> stockSymbols) {
        this.today = LocalDate.parse(day.getTradingDate());
        candlesBySymbol.clear();
        saved.clear();
        Set<String> wanted = new HashSet<>(stockSymbols);
        for (MarketCandle c : day.getCandles1m()) {
            if (wanted.contains(c.getSymbol())) {
                candlesBySymbol.computeIfAbsent(c.getSymbol(), k -> new ArrayList<>()).add(c);
            }
        }
        for (Map.Entry<String, List<MarketCandle>> e : candlesBySymbol.entrySet()) {
            e.getValue().sort(Comparator.comparing(MarketCandle::getCandleTime));
            MarketCandle last = null;
            for (MarketCandle c : e.getValue()) {
                LocalTime t = c.getCandleTime().toLocalTime();
                if (!t.isBefore(LocalTime.of(9, 15)) && !t.isAfter(OPENING_RANGE_LAST)) {
                    last = c;
                }
            }
            if (last != null) {
                service.processFinalizedOneMinuteCandle(last);
            }
        }
        return new HashMap<>(saved);
    }
}
