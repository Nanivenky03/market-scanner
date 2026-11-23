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
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Service
@RequiredArgsConstructor
@Slf4j
public class VolumeBaselineService {

        private static final LocalTime MARKET_OPEN = LocalTime.of(9, 15);

        private static final int MARKET_SESSION_MINUTES = 375;

        private static final int LOOKBACK_DAYS = 20;

        /** A symbol needs at least this many sessions with candles before a minute-level baseline is trusted. */
        private static final int MIN_BASELINE_SESSIONS = 10;

        /** A session whose NIFTY one-minute candle count is below this (but above zero) is not a regular session. */
        private static final long REGULAR_SESSION_MIN_NIFTY_CANDLES = 300L;

        private final Map<LocalDate, Boolean> specialSessionCache = new HashMap<>();

        private final DailyStockContextRepository dailyStockContextRepository;

        private final StockPriceRepository stockPriceRepository;

        private final MarketCandleRepository marketCandleRepository;

        private final VolumeDailyBaselineRepository volumeDailyBaselineRepository;

        private final VolumeTimeWindowBaselineRepository volumeTimeWindowBaselineRepository;

        private final TradingCalendar tradingCalendar;
        private final TimeProvider timeProvider;

        @PersistenceContext
        private EntityManager entityManager;

        @Value("${runtime.volume.precalc.auto-run:true}")
        private boolean autoRun;

        @Value("${runtime.volume.precalc.hour:16}")
        private int scheduledHour;

        @Value("${runtime.volume.precalc.minute:5}")
        private int scheduledMinute;

        @Transactional
        public PreCalculationResult preCalculateForCompletedTradingDay(
                        LocalDate completedTradingDate) {

                if (completedTradingDate == null) {
                        return new PreCalculationResult(
                                        null,
                                        null,
                                        0,
                                        0,
                                        0,
                                        0,
                                        "Skipped volume baseline pre-calculation because completedTradingDate was null");
                }

                if (!tradingCalendar.isTradingDay(
                                completedTradingDate)) {
                        return new PreCalculationResult(
                                        completedTradingDate,
                                        null,
                                        0,
                                        0,
                                        0,
                                        0,
                                        "Skipped volume baseline pre-calculation because completedTradingDate was not a trading day");
                }

                LocalDate effectiveTradingDate = tradingCalendar.nextTradingDay(
                                completedTradingDate);

                LocalDateTime computedAt = timeProvider.nowDateTime();

                List<DailyStockContext> symbolContexts = dailyStockContextRepository
                                .findByTradingDateOrderBySymbolAsc(
                                                completedTradingDate);

                specialSessionCache.clear();
                long startedAt = System.currentTimeMillis();

                int processedSymbols = 0;
                int upsertedDailyBaselines = 0;
                int upsertedTimeWindowBaselines = 0;
                int skippedSymbols = 0;
                int skippedNoVolume = 0;
                int skippedShortHistory = 0;
                int skippedFewSessions = 0;

                for (DailyStockContext context : symbolContexts) {

                        if (context == null
                                        || context.getSymbol() == null
                                        || context.getExchange() == null) {
                                skippedSymbols++;
                                continue;
                        }

                        DailyBaselineWindow dailyWindow = computeDailyBaselineWindow(
                                        context.getSymbol(),
                                        completedTradingDate);

                        if (dailyWindow.sampleDays() < LOOKBACK_DAYS) {
                                skippedSymbols++;
                                if (dailyWindow.sampleDays() == 0) {
                                        skippedNoVolume++;           // indexes and symbols without any volume
                                } else {
                                        skippedShortHistory++;       // real stocks with fewer than 20 sessions
                                        log.warn("Volume baseline skipped for {}: only {} sessions with volume",
                                                        context.getSymbol(), dailyWindow.sampleDays());
                                }
                                continue;
                        }

                        upsertDailyBaseline(
                                        context.getSymbol(),
                                        context.getExchange(),
                                        effectiveTradingDate,
                                        dailyWindow.averageVolume(),
                                        dailyWindow.sampleDays(),
                                        computedAt);

                        upsertedDailyBaselines++;

                        int written = upsertTimeWindowBaselines(
                                        context.getSymbol(),
                                        context.getExchange(),
                                        completedTradingDate,
                                        effectiveTradingDate,
                                        dailyWindow.lookbackDates(),
                                        computedAt);
                        if (written == 0) {
                                skippedFewSessions++;
                                log.warn("Minute-level volume baseline not written for {}: fewer than {} sessions with candles",
                                                context.getSymbol(), MIN_BASELINE_SESSIONS);
                        }
                        upsertedTimeWindowBaselines += written;

                        processedSymbols++;

                        if (entityManager != null) {
                                entityManager.flush();
                                entityManager.clear();
                        }
                }

                PreCalculationResult result = new PreCalculationResult(
                                completedTradingDate,
                                effectiveTradingDate,
                                processedSymbols,
                                upsertedDailyBaselines,
                                upsertedTimeWindowBaselines,
                                skippedSymbols,
                                "Volume baseline pre-calculation completed");

                log.info(
                                "Volume baseline pre-calculation completed in {} ms: {} (skipped: {} without volume, "
                                                + "{} with short history, {} with too few candle sessions)",
                                System.currentTimeMillis() - startedAt,
                                result,
                                skippedNoVolume,
                                skippedShortHistory,
                                skippedFewSessions);

                return result;
        }

        @Transactional(readOnly = true)
        public VolumeMetrics calculateCurrentVolumeMetrics(
                        String symbol,
                        String exchange,
                        LocalDate tradingDate,
                        LocalDateTime asOf,
                        Long cumulativeVolumeToday) {

                if (symbol == null
                                || exchange == null
                                || tradingDate == null
                                || asOf == null
                                || !tradingDate.equals(
                                                asOf.toLocalDate())
                                || cumulativeVolumeToday == null
                                || cumulativeVolumeToday < 0L) {

                        return new VolumeMetrics(
                                        cumulativeVolumeToday,
                                        null,
                                        null,
                                        null);
                }

                Integer currentSessionMinute = sessionMinute(asOf);

                if (currentSessionMinute == null) {
                        return new VolumeMetrics(
                                        cumulativeVolumeToday,
                                        null,
                                        null,
                                        null);
                }

                Optional<VolumeTimeWindowBaseline> baseline = volumeTimeWindowBaselineRepository
                                .findBySymbolAndExchangeAndTradingDateAndSessionMinute(
                                                symbol,
                                                exchange,
                                                tradingDate,
                                                currentSessionMinute);

                if (baseline.isEmpty()
                                || baseline.get()
                                                .getAvgCumulativeVolume20() == null
                                || baseline.get()
                                                .getAvgCumulativeVolume20() <= 0L) {

                        return new VolumeMetrics(
                                        cumulativeVolumeToday,
                                        currentSessionMinute,
                                        null,
                                        null);
                }

                long averageCumulativeVolume = baseline.get()
                                .getAvgCumulativeVolume20();

                double volX = cumulativeVolumeToday
                                / (double) averageCumulativeVolume;

                return new VolumeMetrics(
                                cumulativeVolumeToday,
                                currentSessionMinute,
                                averageCumulativeVolume,
                                volX);
        }

        public Integer sessionMinute(
                        LocalDateTime dateTime) {

                if (dateTime == null) {
                        return null;
                }

                long elapsed = Duration.between(
                                MARKET_OPEN,
                                dateTime.toLocalTime())
                                .toMinutes();

                if (elapsed < 0
                                || elapsed >= MARKET_SESSION_MINUTES) {
                        return null;
                }

                return Math.toIntExact(elapsed);
        }

        /*
         * Kept for compatibility with existing callers.
         * Baselines now exist for every session minute, not only
         * 30-minute endpoints.
         */
        public Integer windowEndpointSessionMinute(
                        LocalDateTime dateTime) {

                return sessionMinute(dateTime);
        }

        public void scheduledPreCalculateBaselines() {
                if (!autoRun) {
                        return;
                }

                LocalDateTime now = timeProvider.nowDateTime();

                if (!tradingCalendar.isTradingDay(
                                now.toLocalDate())) {
                        return;
                }

                if (now.getHour() != scheduledHour
                                || now.getMinute() != scheduledMinute) {
                        return;
                }

                try {
                        preCalculateForCompletedTradingDay(
                                        tradingCalendar.previousTradingDay(
                                                        now.toLocalDate()));

                } catch (Exception ex) {
                        log.warn(
                                        "Scheduled volume baseline pre-calculation failed: {}",
                                        ex.getMessage(),
                                        ex);
                }
        }

        private DailyBaselineWindow computeDailyBaselineWindow(
                        String symbol,
                        LocalDate completedTradingDate) {

                List<StockPrice> prices = stockPriceRepository
                                .findBySymbolAndDateLessThanEqualOrderByDateAsc(
                                                symbol,
                                                completedTradingDate);

                if (prices == null) {
                        prices = List.of();
                }

                List<StockPrice> usable = prices.stream()
                                .filter(price -> price != null
                                                && price.getDate() != null)
                                .filter(price -> !price.getDate()
                                                .isAfter(completedTradingDate))
                                .filter(price -> price.getVolume() != null
                                                && price.getVolume() > 0)
                                .filter(price -> !isSpecialSession(price.getDate()))
                                .toList();

                if (usable.isEmpty()) {
                        return new DailyBaselineWindow(
                                        0L,
                                        0,
                                        List.of());
                }

                int fromIndex = Math.max(
                                0,
                                usable.size() - LOOKBACK_DAYS);

                List<StockPrice> window = usable.subList(
                                fromIndex,
                                usable.size());

                long averageVolume = Math.round(
                                window.stream()
                                                .map(StockPrice::getVolume)
                                                .mapToLong(Integer::longValue)
                                                .average()
                                                .orElse(0.0));

                List<LocalDate> lookbackDates = window.stream()
                                .map(StockPrice::getDate)
                                .toList();

                return new DailyBaselineWindow(
                                averageVolume,
                                window.size(),
                                lookbackDates);
        }

        private void upsertDailyBaseline(
                        String symbol,
                        String exchange,
                        LocalDate effectiveTradingDate,
                        long averageVolume,
                        int sampleDays,
                        LocalDateTime computedAt) {

                VolumeDailyBaseline row = volumeDailyBaselineRepository
                                .findBySymbolAndExchangeAndTradingDate(
                                                symbol,
                                                exchange,
                                                effectiveTradingDate)
                                .orElseGet(() -> VolumeDailyBaseline.builder()
                                                .symbol(symbol)
                                                .exchange(exchange)
                                                .tradingDate(
                                                                effectiveTradingDate)
                                                .build());

                row.setAvgDailyVolume20(
                                averageVolume);

                row.setSampleDays(sampleDays);
                row.setComputedAt(computedAt);

                volumeDailyBaselineRepository.save(row);
        }

        private int upsertTimeWindowBaselines(
                        String symbol,
                        String exchange,
                        LocalDate completedTradingDate,
                        LocalDate effectiveTradingDate,
                        List<LocalDate> lookbackDates,
                        LocalDateTime computedAt) {

                if (lookbackDates == null
                                || lookbackDates.isEmpty()) {
                        return 0;
                }

                Set<LocalDate> eligibleDates = new LinkedHashSet<>(lookbackDates);

                LocalDate earliestDate = lookbackDates.get(0);

                List<MarketCandle> candles = marketCandleRepository
                                .findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                                                symbol,
                                                exchange,
                                                CandleTimeframe.ONE_MINUTE,
                                                earliestDate.atTime(
                                                                MARKET_OPEN),
                                                completedTradingDate
                                                                .plusDays(1)
                                                                .atStartOfDay()
                                                                .minusNanos(1));

                // Per session: volume per minute, then cumulative volume carried forward across no-trade minutes,
                // so every session counts at every minute. Sessions without a single usable candle are not counted.
                Map<LocalDate, long[]> volumeByDateMinute = new HashMap<>();

                for (MarketCandle candle : candles) {
                        if (!isUsableCandle(candle)
                                        || candle.getVolume() == null
                                        || candle.getVolume() < 0L) {
                                continue;
                        }

                        LocalDate candleDate = candle.getCandleTime()
                                        .toLocalDate();

                        if (!eligibleDates.contains(candleDate)) {
                                continue;
                        }

                        Integer sessionMinute = sessionMinute(
                                        candle.getCandleTime());

                        if (sessionMinute == null) {
                                continue;
                        }

                        volumeByDateMinute
                                        .computeIfAbsent(candleDate, ignored -> new long[MARKET_SESSION_MINUTES])[sessionMinute] += candle
                                                        .getVolume();
                }

                if (volumeByDateMinute.size() < MIN_BASELINE_SESSIONS) {
                        return 0;
                }

                long[][] cumulativeBySession = new long[volumeByDateMinute.size()][];
                int sessionIndex = 0;
                for (long[] perMinute : volumeByDateMinute.values()) {
                        long running = 0L;
                        long[] cumulative = new long[MARKET_SESSION_MINUTES];
                        for (int minute = 0; minute < MARKET_SESSION_MINUTES; minute++) {
                                running += perMinute[minute];
                                cumulative[minute] = running;
                        }
                        cumulativeBySession[sessionIndex++] = cumulative;
                }

                // Batch fetch all existing baseline records for this (symbol, exchange, effectiveTradingDate) in ONE query
                List<VolumeTimeWindowBaseline> existingList = volumeTimeWindowBaselineRepository
                                .findBySymbolAndExchangeAndTradingDate(
                                                symbol,
                                                exchange,
                                                effectiveTradingDate);

                Map<Integer, VolumeTimeWindowBaseline> existingByMinute = new HashMap<>();
                if (existingList != null) {
                        for (VolumeTimeWindowBaseline b : existingList) {
                                if (b.getSessionMinute() != null) {
                                        existingByMinute.put(b.getSessionMinute(), b);
                                }
                        }
                }

                List<VolumeTimeWindowBaseline> rowsToSave = new ArrayList<>();

                for (int minute = 0; minute < MARKET_SESSION_MINUTES; minute++) {

                        final int baselineSessionMinute = minute;

                        long[] values = new long[cumulativeBySession.length];
                        for (int day = 0; day < cumulativeBySession.length; day++) {
                                values[day] = cumulativeBySession[day][minute];
                        }

                        long averageCumulativeVolume = median(values);

                        VolumeTimeWindowBaseline row = existingByMinute.get(baselineSessionMinute);
                        if (row == null) {
                                row = VolumeTimeWindowBaseline.builder()
                                                .symbol(symbol)
                                                .exchange(exchange)
                                                .tradingDate(effectiveTradingDate)
                                                .sessionMinute(baselineSessionMinute)
                                                .build();
                        }

                        row.setAvgCumulativeVolume20(
                                        averageCumulativeVolume);

                        row.setSampleDays(
                                        cumulativeBySession.length);

                        row.setComputedAt(computedAt);

                        rowsToSave.add(row);
                }

                if (!rowsToSave.isEmpty()) {
                        volumeTimeWindowBaselineRepository.saveAll(rowsToSave);
                }

                return rowsToSave.size();
        }

        private boolean isUsableCandle(
                        MarketCandle candle) {

                return candle != null
                                && candle.getCandleTime() != null
                                && Boolean.TRUE.equals(
                                                candle.getIsFinalized())
                                && candle.getQualityStatus() != CandleQualityStatus.SUSPECT
                                && (candle.getProcessingStatus() == null
                                                || candle.getProcessingStatus() == CandleProcessingStatus.RELEASED);
        }

        private record DailyBaselineWindow(
                        long averageVolume,
                        int sampleDays,
                        List<LocalDate> lookbackDates) {
        }

        /** Median of the values (the mean of the two middle values for an even count, rounded). */
        static long median(long[] values) {
                long[] sorted = values.clone();
                java.util.Arrays.sort(sorted);
                int n = sorted.length;
                return n % 2 == 1
                                ? sorted[n / 2]
                                : Math.round((sorted[n / 2 - 1] + sorted[n / 2]) / 2.0);
        }

        /**
         * A date that is not a regular full session: not a trading day on the exchange calendar (for example the
         * Sunday Muhurat session), or a day on which NIFTY has some one-minute candles but far fewer than a full day.
         */
        private boolean isSpecialSession(LocalDate date) {
                return specialSessionCache.computeIfAbsent(date, d -> {
                        if (!tradingCalendar.isTradingDay(d)) {
                                return true;
                        }
                        long niftyCandles = marketCandleRepository
                                        .countBySymbolAndExchangeAndTimeframeAndCandleTimeBetween(
                                                        "NIFTY",
                                                        "NSE",
                                                        CandleTimeframe.ONE_MINUTE,
                                                        d.atTime(MARKET_OPEN),
                                                        d.atTime(15, 29, 59));
                        return niftyCandles > 0L && niftyCandles < REGULAR_SESSION_MIN_NIFTY_CANDLES;
                });
        }

        public record VolumeMetrics(
                        Long cumulativeVolumeToday,
                        Integer sessionMinute,
                        Long averageCumulativeVolumeAtCurrentTime,
                        Double volX) {
        }

        public record PreCalculationResult(
                        LocalDate completedTradingDate,
                        LocalDate effectiveTradingDate,
                        int processedSymbols,
                        int upsertedDailyBaselines,
                        int upsertedTimeWindowBaselines,
                        int skippedSymbols,
                        String message) {
        }
}
