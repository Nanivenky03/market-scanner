package com.trading.scanner.service.data;

import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.model.CandleDirection;
import com.trading.scanner.model.CandleProcessingStatus;
import com.trading.scanner.model.CandleQualityStatus;
import com.trading.scanner.model.CandleTimeframe;
import com.trading.scanner.model.LiveMinuteResolution;
import com.trading.scanner.model.MarketCandle;
import com.trading.scanner.model.MinuteResolutionStatus;
import com.trading.scanner.model.StockPrice;
import com.trading.scanner.repository.LiveMinuteResolutionRepository;
import com.trading.scanner.repository.MarketCandleRepository;
import com.trading.scanner.repository.StockPriceRepository;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import com.trading.scanner.service.engine.DailyDataStatusService;
import com.trading.scanner.service.engine.DailyStockContextService;
import com.trading.scanner.service.engine.IntradayIndicatorService;
import com.trading.scanner.service.instrument.MarketIndexRegistry;
import com.trading.scanner.strategy.cache.StockContextCache;
import com.trading.scanner.strategy.model.CandleFinalizedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
public class LiveMarketCandleService {

        private static final LocalTime PRE_MARKET_UNCROSS = LocalTime.of(9, 8);

        private static final LocalTime MARKET_OPEN = LocalTime.of(9, 15);

        private static final LocalTime MARKET_CLOSE = LocalTime.of(15, 29);

        private final MarketCandleRepository marketCandleRepository;

        private final TimeProvider timeProvider;

        private final DailyStockContextService dailyStockContextService;

        private final IntradayIndicatorService intradayIndicatorService;

        private final DailyDataStatusService dailyDataStatusService;

        private final ApplicationEventPublisher eventPublisher;

        private final LiveMinuteResolutionRepository liveMinuteResolutionRepository;

        private final StockPriceRepository stockPriceRepository;
        private final StockContextCache stockContextCache;
        private final MarketIndexRegistry marketIndexRegistry;

        @Autowired(required = false)
        private org.springframework.beans.factory.ObjectProvider<com.trading.scanner.execution.LiveStrategyExecutionConductor> conductorProvider;

        private final Map<String, OpenMinuteCandle> openCandles = new ConcurrentHashMap<>();

        private final Map<String, Boolean> blockedSymbols = new ConcurrentHashMap<>();

        private final TickSanityGuard tickGuard = new TickSanityGuard();
        private final java.util.Set<String> rejectedMinutes = ConcurrentHashMap.newKeySet();

        private final Map<String, Optional<Double>> previousDayCloseCache = new ConcurrentHashMap<>();
        private final Executor gapDetectionExecutor;
        private final Map<String, LocalDateTime> lastGapCheckedTime = new ConcurrentHashMap<>();

        @Autowired
        public LiveMarketCandleService(
                        MarketCandleRepository marketCandleRepository,
                        TimeProvider timeProvider,
                        DailyStockContextService dailyStockContextService,
                        IntradayIndicatorService intradayIndicatorService,
                        DailyDataStatusService dailyDataStatusService,
                        ApplicationEventPublisher eventPublisher,
                        LiveMinuteResolutionRepository liveMinuteResolutionRepository,
                        StockPriceRepository stockPriceRepository,
                        @Autowired(required = false) StockContextCache stockContextCache,
                        @Autowired(required = false) MarketIndexRegistry marketIndexRegistry) {

                this(
                                marketCandleRepository,
                                timeProvider,
                                dailyStockContextService,
                                intradayIndicatorService,
                                dailyDataStatusService,
                                eventPublisher,
                                liveMinuteResolutionRepository,
                                stockPriceRepository,
                                defaultGapDetectionExecutor(),
                                stockContextCache,
                                marketIndexRegistry);
        }

        /*
         * Compatibility constructor for existing tests.
         * Production Spring wiring uses the constructor above.
         */
        public LiveMarketCandleService(
                        MarketCandleRepository marketCandleRepository,
                        TimeProvider timeProvider,
                        DailyStockContextService dailyStockContextService,
                        IntradayIndicatorService intradayIndicatorService,
                        DailyDataStatusService dailyDataStatusService,
                        ApplicationEventPublisher eventPublisher,
                        LiveMinuteResolutionRepository liveMinuteResolutionRepository) {

                this(
                                marketCandleRepository,
                                timeProvider,
                                dailyStockContextService,
                                intradayIndicatorService,
                                dailyDataStatusService,
                                eventPublisher,
                                liveMinuteResolutionRepository,
                                null,
                                Runnable::run,
                                null,
                                null);
        }

        public LiveMarketCandleService(
                        MarketCandleRepository marketCandleRepository,
                        TimeProvider timeProvider,
                        DailyStockContextService dailyStockContextService,
                        IntradayIndicatorService intradayIndicatorService,
                        DailyDataStatusService dailyDataStatusService,
                        ApplicationEventPublisher eventPublisher,
                        LiveMinuteResolutionRepository liveMinuteResolutionRepository,
                        StockPriceRepository stockPriceRepository,
                        Executor gapDetectionExecutor) {

                this(
                                marketCandleRepository,
                                timeProvider,
                                dailyStockContextService,
                                intradayIndicatorService,
                                dailyDataStatusService,
                                eventPublisher,
                                liveMinuteResolutionRepository,
                                stockPriceRepository,
                                gapDetectionExecutor,
                                null,
                                null);
        }

        public LiveMarketCandleService(
                        MarketCandleRepository marketCandleRepository,
                        TimeProvider timeProvider,
                        DailyStockContextService dailyStockContextService,
                        IntradayIndicatorService intradayIndicatorService,
                        DailyDataStatusService dailyDataStatusService,
                        ApplicationEventPublisher eventPublisher,
                        LiveMinuteResolutionRepository liveMinuteResolutionRepository,
                        StockPriceRepository stockPriceRepository,
                        Executor gapDetectionExecutor,
                        StockContextCache stockContextCache,
                        MarketIndexRegistry marketIndexRegistry) {

                this.marketCandleRepository = marketCandleRepository;
                this.timeProvider = timeProvider;
                this.dailyStockContextService = dailyStockContextService;
                this.intradayIndicatorService = intradayIndicatorService;
                this.dailyDataStatusService = dailyDataStatusService;
                this.eventPublisher = eventPublisher;
                this.liveMinuteResolutionRepository = liveMinuteResolutionRepository;
                this.stockPriceRepository = stockPriceRepository;
                this.gapDetectionExecutor = gapDetectionExecutor != null ? gapDetectionExecutor : defaultGapDetectionExecutor();
                this.stockContextCache = stockContextCache;
                this.marketIndexRegistry = marketIndexRegistry;
        }

        private static ExecutorService defaultGapDetectionExecutor() {
                return Executors.newFixedThreadPool(2, r -> {
                        Thread thread = new Thread(r, "candle-gap-detector");
                        thread.setDaemon(true);
                        return thread;
                });
        }

        @PreDestroy
        public void cleanup() {
                if (gapDetectionExecutor instanceof ExecutorService es) {
                        es.shutdown();
                }
        }

        public IngestResult ingestTick(
                        TickInput input) {

                if (input == null
                                || input.symbol() == null
                                || input.exchange() == null
                                || input.tickTime() == null || input.lastPrice() == null) {

                        return new IngestResult(
                                        null,
                                        null,
                                        null,
                                        false,
                                        false,
                                        "Ignored invalid tick");
                }

                String symbol = normalize(input.symbol());

                String exchange = normalize(input.exchange());

                // Corrupt-tick gate: runs before the conductor (stop-loss / target checks) and before any candle.
                String guardKey = exchange + "|" + symbol;
                LocalDate guardDate = input.tickTime().toLocalDate();
                TickSanityGuard.Verdict verdict = tickGuard.check(
                                guardKey,
                                guardDate,
                                input.lastPrice(),
                                input.volumeTradedForDay(),
                                () -> input.previousClose() != null && input.previousClose() > 0.0
                                                ? input.previousClose()
                                                : previousTradingDayClose(symbol, guardDate));
                if (verdict != TickSanityGuard.Verdict.OK) {
                        return rejectTick(symbol, exchange, guardKey, guardDate, input, verdict);
                }

                // Real-time tick evaluation for active in-flight positions (SL triggers & Target 1)
                if (conductorProvider != null) {
                        try {
                                com.trading.scanner.execution.LiveStrategyExecutionConductor conductor = conductorProvider.getIfAvailable();
                                if (conductor != null) {
                                        conductor.processIncomingTick(symbol, exchange, input.lastPrice(), input.tickTime());
                                }
                        } catch (Exception ex) {
                                log.debug("Conductor tick processing warning for {}: {}", symbol, ex.getMessage());
                        }
                }

                LocalDateTime tickTime = truncateToMinute(input.tickTime());

                if (tickTime.toLocalTime().isBefore(PRE_MARKET_UNCROSS)) {
                        return new IngestResult(
                                        symbol,
                                        exchange,
                                        tickTime,
                                        false,
                                        false,
                                        "Ignored pre-market tick prior to 09:08 uncrossing");
                }

                String key = exchange + "|" + symbol;

                synchronized (key.intern()) {
                        OpenMinuteCandle existing = openCandles.get(key);

                        if (existing == null) {
                                if (!tickTime.toLocalTime().equals(MARKET_OPEN)) {
                                        gapDetectionExecutor.execute(() -> {
                                                try {
                                                        detectPersistedGap(symbol, exchange, tickTime);
                                                } catch (Exception ex) {
                                                        log.warn("Failed async gap detection for symbol={}: {}", symbol, ex.getMessage());
                                                }
                                        });
                                }

                                openCandles.put(
                                                key,
                                                OpenMinuteCandle.start(
                                                                symbol,
                                                                exchange,
                                                                tickTime,
                                                                input.lastPrice(),
                                                                input.lastTradedQuantity(),
                                                                input.volumeTradedForDay()));

                                return new IngestResult(
                                                symbol,
                                                exchange,
                                                tickTime,
                                                true,
                                                false,
                                                "Started new open 1-minute candle");
                        }

                        if (tickTime.isBefore(
                                        existing.candleTime())) {

                                return new IngestResult(
                                                symbol,
                                                exchange,
                                                existing.candleTime(),
                                                false,
                                                false,
                                                "Ignored out-of-order tick");
                        }

                        if (tickTime.equals(
                                        existing.candleTime())) {

                                existing.applyTick(
                                                input.lastPrice(),
                                                input.lastTradedQuantity(),
                                                input.volumeTradedForDay());

                                return new IngestResult(
                                                symbol,
                                                exchange,
                                                tickTime,
                                                true,
                                                false,
                                                "Updated open 1-minute candle");
                        }

                        boolean gap = tickTime.isAfter(
                                        existing.candleTime()
                                                        .plusMinutes(1));

                        if (gap) {
                                detectGap(
                                                symbol,
                                                exchange,
                                                tickTime.toLocalDate(),
                                                existing.candleTime()
                                                                .plusMinutes(1),
                                                tickTime.minusMinutes(1));
                        }

                        finalizeAndPersist(
                                        existing,
                                        blocked(key));

                        openCandles.put(
                                        key,
                                        OpenMinuteCandle.start(
                                                        symbol,
                                                        exchange,
                                                        tickTime,
                                                        input.lastPrice(),
                                                        input.lastTradedQuantity(),
                                                        input.volumeTradedForDay()));

                        return new IngestResult(
                                        symbol,
                                        exchange,
                                        tickTime,
                                        true,
                                        true,
                                        gap
                                                        ? "Gap detected; candle pipeline blocked"
                                                        : "Finalized previous 1-minute candle");
                }
        }

        private IngestResult rejectTick(
                        String symbol,
                        String exchange,
                        String guardKey,
                        LocalDate date,
                        TickInput input,
                        TickSanityGuard.Verdict verdict) {

                LocalDateTime minute = truncateToMinute(input.tickTime());

                int rejected = tickGuard.rejectedToday(guardKey, date);
                if (rejected <= 3 || rejected % 100 == 0) {
                        log.warn("[TICK_GUARD] Rejected tick {} {} at {}: price={} dayVolume={} reason={} (rejected today={})",
                                        exchange, symbol, input.tickTime(), input.lastPrice(),
                                        input.volumeTradedForDay(), verdict, rejected);
                }
                if (rejected == 10) {
                        log.error("[TICK_GUARD] ALERT {} {} has had 10 corrupt ticks today (last reason {}); "
                                        + "its affected minutes are queued for API repair", exchange, symbol, verdict);
                }
                // The minute may be missing or incomplete: block the symbol and queue an API repair
                // for that minute, once per minute.
                if (rejectedMinutes.size() > 50_000) {
                        rejectedMinutes.clear();
                }
                if (rejectedMinutes.add(guardKey + "|" + minute)) {
                        detectGap(symbol, exchange, date, minute, minute);
                }

                return new IngestResult(
                                symbol,
                                exchange,
                                minute,
                                false,
                                false,
                                "Rejected corrupt tick: " + verdict);
        }

        @Transactional
        public boolean releaseRepairedRange(
                        String symbol,
                        String exchange,
                        LocalDateTime fromTime,
                        LocalDateTime toTime) {

                if (symbol == null
                                || exchange == null
                                || fromTime == null
                                || toTime == null) {
                        return false;
                }

                String normalizedSymbol = normalize(symbol);

                String normalizedExchange = normalize(exchange);

                LocalDateTime from = truncateToMinute(fromTime);

                LocalDateTime to = truncateToMinute(toTime);

                if (from.isAfter(to)
                                || !from.toLocalDate().equals(
                                                to.toLocalDate())) {
                        return false;
                }

                LocalDateTime releaseFrom = from.toLocalTime().equals(MARKET_OPEN)
                                ? from
                                : from.minusMinutes(1);

                List<MarketCandle> candles = marketCandleRepository
                                .findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                                                normalizedSymbol,
                                                normalizedExchange,
                                                CandleTimeframe.ONE_MINUTE,
                                                releaseFrom,
                                                to);

                List<LiveMinuteResolution> resolutions = liveMinuteResolutionRepository
                                .findBySymbolAndExchangeAndMinuteTimeBetweenOrderByMinuteTimeAsc(
                                                normalizedSymbol,
                                                normalizedExchange,
                                                releaseFrom,
                                                to);

                Map<LocalDateTime, MarketCandle> candlesByTime = new LinkedHashMap<>();

                for (MarketCandle candle : candles) {
                        candlesByTime.put(
                                        candle.getCandleTime(),
                                        candle);
                }

                Map<LocalDateTime, LiveMinuteResolution> resolutionsByTime = new LinkedHashMap<>();

                for (LiveMinuteResolution resolution : resolutions) {
                        resolutionsByTime.put(
                                        resolution.getMinuteTime(),
                                        resolution);
                }

                for (LocalDateTime minute = releaseFrom; !minute.isAfter(to); minute = minute.plusMinutes(1)) {

                        MarketCandle candle = candlesByTime.get(minute);

                        if (candle != null) {
                                if (!isRepairable(candle)) {
                                        return false;
                                }

                                continue;
                        }

                        LiveMinuteResolution resolution = resolutionsByTime.get(minute);

                        if (resolution == null
                                        || resolution.getStatus() != MinuteResolutionStatus.NO_TRADE_CONFIRMED) {
                                return false;
                        }
                }

                for (MarketCandle candle : candles) {
                        candle.setProcessingStatus(
                                        CandleProcessingStatus.RELEASED);

                        candle.setUpdatedAt(
                                        timeProvider.nowDateTime());

                        marketCandleRepository.save(candle);
                }

                recomputeDerivedData(
                                normalizedSymbol,
                                normalizedExchange,
                                from.toLocalDate());

                blockedSymbols.remove(
                                normalizedExchange
                                                + "|"
                                                + normalizedSymbol);

                return true;
        }

        @Transactional
        public void confirmNoTradeForUnresolvedRange(
                        String symbol,
                        String exchange,
                        LocalDateTime fromTime,
                        LocalDateTime toTime) {

                if (symbol == null
                                || exchange == null
                                || fromTime == null
                                || toTime == null) {
                        return;
                }

                String normalizedSymbol = normalize(symbol);
                String normalizedExchange = normalize(exchange);
                LocalDateTime from = truncateToMinute(fromTime);
                LocalDateTime to = truncateToMinute(toTime);

                if (from.isAfter(to) || !from.toLocalDate().equals(to.toLocalDate())) {
                        return;
                }

                LocalDateTime releaseFrom = from.toLocalTime().equals(MARKET_OPEN)
                                ? from
                                : from.minusMinutes(1);

                List<MarketCandle> candles = marketCandleRepository
                                .findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                                                normalizedSymbol,
                                                normalizedExchange,
                                                CandleTimeframe.ONE_MINUTE,
                                                releaseFrom,
                                                to);

                java.util.Set<LocalDateTime> candleTimes = new java.util.HashSet<>();
                for (MarketCandle candle : candles) {
                        if (candle != null && candle.getCandleTime() != null) {
                                candleTimes.add(candle.getCandleTime());
                        }
                }

                LocalDateTime now = timeProvider.nowDateTime();
                for (LocalDateTime minute = releaseFrom; !minute.isAfter(to); minute = minute.plusMinutes(1)) {
                        if (!candleTimes.contains(minute)) {
                                final LocalDateTime targetMinute = minute;
                                LiveMinuteResolution resolution = liveMinuteResolutionRepository
                                                .findBySymbolAndExchangeAndMinuteTime(normalizedSymbol,
                                                                normalizedExchange, targetMinute)
                                                .orElseGet(() -> LiveMinuteResolution.builder()
                                                                .symbol(normalizedSymbol)
                                                                .exchange(normalizedExchange)
                                                                .tradingDate(targetMinute.toLocalDate())
                                                                .minuteTime(targetMinute)
                                                                .createdAt(now)
                                                                .build());

                                if (resolution.getStatus() != MinuteResolutionStatus.REPAIRED) {
                                        resolution.setStatus(MinuteResolutionStatus.NO_TRADE_CONFIRMED);
                                        resolution.setReason(
                                                        "SmartAPI returned no candle after retries; confirmed zero-trade minute");
                                        resolution.setResolvedAt(now);
                                        resolution.setUpdatedAt(now);
                                        liveMinuteResolutionRepository.save(resolution);
                                }
                        }
                }
        }

        @Transactional
        public void recomputeDerivedData(
                        String symbol,
                        String exchange,
                        LocalDate tradingDate) {

                if (symbol == null
                                || symbol.isBlank()
                                || exchange == null
                                || exchange.isBlank()
                                || tradingDate == null) {
                        return;
                }

                recomputeFrom(
                                normalize(symbol),
                                normalize(exchange),
                                tradingDate.atTime(MARKET_OPEN));
        }

        @Transactional(readOnly = true)
        public List<OpenCandleView> openCandles() {
                return openCandles.values()
                                .stream()
                                .map(candle -> new OpenCandleView(
                                                candle.symbol(),
                                                candle.exchange(),
                                                candle.candleTime(),
                                                candle.openPrice(),
                                                candle.highPrice(),
                                                candle.lowPrice(),
                                                candle.closePrice(),
                                                candle.volume()))
                                .toList();
        }

        public FlushResult flushOpenCandles() {
                int flushed = 0;

                for (OpenMinuteCandle candle : new ArrayList<>(
                                openCandles.values())) {

                        try {
                                finalizeAndPersist(
                                                candle,
                                                blocked(
                                                                candle.exchange()
                                                                                + "|"
                                                                                + candle.symbol()));
                        } catch (Exception ex) {
                                log.debug("Flush open candle collision for {}: {}", candle.symbol(), ex.getMessage());
                        }

                        flushed++;
                }

                openCandles.clear();

                return new FlushResult(
                                flushed,
                                "Flushed open candles");
        }

        public synchronized void clearOpenCandlesWithoutPersisting() {
                int count = openCandles.size();
                openCandles.clear();
                previousDayCloseCache.clear();
                lastGapCheckedTime.clear();
                blockedSymbols.clear();
                log.info("Cleared {} in-memory open candles without persisting to DB", count);
        }

        public RolloverResult rolloverCompletedMinutes() {
                LocalDateTime now = timeProvider.nowDateTime();
                LocalDateTime currentMinute = truncateToMinute(now);
                int rolledOver = 0;

                for (Map.Entry<String, OpenMinuteCandle> entry : new ArrayList<>(openCandles.entrySet())) {
                        OpenMinuteCandle candle = entry.getValue();
                        if (candle != null && candle.candleTime().isBefore(currentMinute)) {
                                String key = entry.getKey();
                                synchronized (key.intern()) {
                                        OpenMinuteCandle current = openCandles.get(key);
                                        if (current != null && current.candleTime().isBefore(currentMinute)) {
                                                try {
                                                        finalizeAndPersist(current, blocked(key));
                                                } catch (Exception ex) {
                                                        log.debug("Minute rollover persist collision for {}: {}", key,
                                                                        ex.getMessage());
                                                }
                                                openCandles.remove(key, current);
                                                rolledOver++;
                                        }
                                }
                        }
                }

                return new RolloverResult(rolledOver, "Rolled over completed minute candles");
        }

        @Transactional
        public void taintRangeAsProvisional(
                        String symbol,
                        String exchange,
                        LocalDateTime fromTime,
                        LocalDateTime toTime) {

                if (symbol == null
                                || exchange == null
                                || fromTime == null
                                || toTime == null) {
                        return;
                }

                String normalizedSymbol = normalize(symbol);
                String normalizedExchange = normalize(exchange);
                String key = normalizedExchange + "|" + normalizedSymbol;
                blockedSymbols.put(key, true);

                LocalDateTime from = truncateToMinute(fromTime);
                LocalDateTime to = truncateToMinute(toTime);

                List<MarketCandle> candles = marketCandleRepository
                                .findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                                                normalizedSymbol,
                                                normalizedExchange,
                                                CandleTimeframe.ONE_MINUTE,
                                                from,
                                                to);

                for (MarketCandle candle : candles) {
                        if (candle.getProcessingStatus() != CandleProcessingStatus.PROVISIONAL) {
                                candle.setProcessingStatus(CandleProcessingStatus.PROVISIONAL);
                                candle.setUpdatedAt(timeProvider.nowDateTime());
                                marketCandleRepository.save(candle);
                        }
                }
        }

        private boolean isIndexSymbol(String symbol) {
                if (symbol == null) {
                        return false;
                }
                String upper = normalize(symbol);
                if ("NIFTY".equals(upper) || "NIFTY 50".equals(upper)) {
                        return true;
                }
                if (marketIndexRegistry != null && marketIndexRegistry.isRegisteredIndex(upper)) {
                        return true;
                }
                return upper.startsWith("NIFTY") || "MIDCPNIFTY".equals(upper) || "BANKNIFTY".equals(upper)
                                || "FINNIFTY".equals(upper);
        }

        private void finalizeAndPersist(
                        OpenMinuteCandle candle,
                        boolean blocked) {

                MarketCandle oneMinute = upsertOneMinuteCandle(
                                candle,
                                blocked);

                boolean isIdx = isIndexSymbol(oneMinute != null ? oneMinute.getSymbol() : (candle != null ? candle.symbol() : null));

                if (blocked && !isIdx) {
                        return;
                }

                oneMinute = applyCommonIndicators(oneMinute);

                if (stockContextCache != null && oneMinute != null) {
                        stockContextCache.onCandleFinalized(oneMinute);
                }

                if (eventPublisher != null && oneMinute != null) {
                        eventPublisher.publishEvent(new CandleFinalizedEvent(
                                        oneMinute.getSymbol(),
                                        oneMinute.getExchange(),
                                        CandleTimeframe.ONE_MINUTE,
                                        oneMinute.getCandleTime(),
                                        oneMinute,
                                        isIdx));
                }

                dailyDataStatusService.markLive(
                                oneMinute.getSymbol(),
                                oneMinute.getExchange(),
                                oneMinute.getCandleTime()
                                                .toLocalDate());

                dailyStockContextService
                                .processFinalizedOneMinuteCandle(
                                                oneMinute);

                rebuildDerived(
                                oneMinute,
                                CandleTimeframe.FIVE_MINUTE,
                                5,
                                true);

                rebuildDerived(
                                oneMinute,
                                CandleTimeframe.FIFTEEN_MINUTE,
                                15,
                                true);
        }

        private MarketCandle upsertOneMinuteCandle(
                        OpenMinuteCandle candle,
                        boolean blocked) {

                Optional<MarketCandle> existing = marketCandleRepository
                                .findBySymbolAndExchangeAndTimeframeAndCandleTime(
                                                candle.symbol(),
                                                candle.exchange(),
                                                CandleTimeframe.ONE_MINUTE,
                                                candle.candleTime());

                MarketCandle result = existing.orElseGet(() -> MarketCandle.builder()
                                .symbol(candle.symbol())
                                .exchange(candle.exchange())
                                .timeframe(
                                                CandleTimeframe.ONE_MINUTE)
                                .candleTime(
                                                candle.candleTime())
                                .createdAt(
                                                timeProvider.nowDateTime())
                                .build());

                Double openPrice = candle.openPrice();
                Double highPrice = candle.highPrice();
                Double lowPrice = candle.lowPrice();
                Double closePrice = candle.closePrice();

                // For pre-market 09:08 uncrossed candle, all OHLC equal the final equilibrium
                // uncrossed price (closePrice)
                if (candle.candleTime().toLocalTime().equals(PRE_MARKET_UNCROSS)
                                || candle.candleTime().toLocalTime().isBefore(MARKET_OPEN)) {
                        Double uncrossedPrice = candle.closePrice();
                        openPrice = uncrossedPrice;
                        highPrice = uncrossedPrice;
                        lowPrice = uncrossedPrice;
                        closePrice = uncrossedPrice;
                }

                result.setOpenPrice(openPrice);
                result.setHighPrice(highPrice);
                result.setLowPrice(lowPrice);
                result.setClosePrice(closePrice);

                result.setVolume(
                                candle.volume());

                result.setSource(
                                "LIVE_WEBSOCKET");

                result.setIsFinalized(true);

                result.setQualityStatus(
                                CandleQualityStatus.LIVE);

                result.setProcessingStatus(
                                blocked
                                                ? CandleProcessingStatus.PROVISIONAL
                                                : CandleProcessingStatus.RELEASED);

                result.setUpdatedAt(
                                timeProvider.nowDateTime());

                try {
                        return marketCandleRepository.save(result);
                } catch (Exception ex) {
                        log.debug("Concurrent candle collision for symbol={} minute={}: {}", candle.symbol(),
                                        candle.candleTime(), ex.getMessage());
                        return marketCandleRepository
                                        .findBySymbolAndExchangeAndTimeframeAndCandleTime(
                                                        candle.symbol(),
                                                        candle.exchange(),
                                                        CandleTimeframe.ONE_MINUTE,
                                                        candle.candleTime())
                                        .orElse(result);
                }
        }

        private void recomputeFrom(
                        String symbol,
                        String exchange,
                        LocalDateTime affectedFrom) {

                LocalDate tradingDate = affectedFrom.toLocalDate();

                LocalDateTime from = tradingDate.atTime(MARKET_OPEN);

                LocalDateTime to = tradingDate.atTime(MARKET_CLOSE);

                // Raw day list: also feeds the 5M/15M builders in memory (no per-bucket queries).
                List<MarketCandle> dayAll = marketCandleRepository
                                .findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                                                symbol,
                                                exchange,
                                                CandleTimeframe.ONE_MINUTE,
                                                from,
                                                to);

                List<MarketCandle> candles = dayAll
                                .stream()
                                .filter(this::isUsable)
                                .toList();

                if (candles.isEmpty()) {
                        return;
                }

                Double previousDayClose = previousTradingDayClose(
                                symbol,
                                tradingDate);

                // RSI window = the last 100 candles up to the current one, including the ones before the session
                // (previous day tail and today's pre-open), exactly as the live path computes it, so a recompute
                // gives the same RSI the live candle got.
                List<MarketCandle> beforeSession = new ArrayList<>(Optional.ofNullable(
                                marketCandleRepository
                                                .findTop100BySymbolAndExchangeAndTimeframeAndCandleTimeLessThanEqualOrderByCandleTimeDesc(
                                                                symbol,
                                                                exchange,
                                                                CandleTimeframe.ONE_MINUTE,
                                                                from.minusNanos(1)))
                                .orElseGet(List::of)
                                .stream()
                                .filter(this::isUsable)
                                .sorted((left, right) -> left.getCandleTime().compareTo(right.getCandleTime()))
                                .toList());
                int tailSize = beforeSession.size();
                List<MarketCandle> withTail = new ArrayList<>(beforeSession);
                withTail.addAll(candles);

                for (int i = 0; i < candles.size(); i++) {
                        MarketCandle candle = candles.get(i);
                        applyCandleStructure(candle);

                        List<MarketCandle> sublist = candles.subList(0, i + 1);
                        candle.setVwap(intradayIndicatorService.calculateSessionVwap(sublist));

                        int rsiEnd = tailSize + i + 1;
                        List<MarketCandle> rsiHistory = withTail.subList(Math.max(0, rsiEnd - 100), rsiEnd);
                        candle.setRsi14(intradayIndicatorService.calculateRsi14Wilder(rsiHistory));

                        candle.setAtr14(intradayIndicatorService.calculateAtr14Wilder(sublist, previousDayClose));
                        candle.setUpdatedAt(timeProvider.nowDateTime());
                }

                marketCandleRepository.saveAll(candles);

                LocalDateTime firstCandleTime = candles.get(0).getCandleTime();

                LocalDateTime lastCandleTime = candles.get(candles.size() - 1)
                                .getCandleTime();

                List<LiveMinuteResolution> dayResolutions = liveMinuteResolutionRepository
                                .findBySymbolAndExchangeAndMinuteTimeBetweenOrderByMinuteTimeAsc(
                                                symbol,
                                                exchange,
                                                from,
                                                to);

                rebuildDerivedBuckets(
                                symbol,
                                exchange,
                                firstCandleTime,
                                lastCandleTime,
                                CandleTimeframe.FIVE_MINUTE,
                                5,
                                dayAll,
                                dayResolutions,
                                existingDerivedByTime(symbol, exchange, CandleTimeframe.FIVE_MINUTE, from, to));

                rebuildDerivedBuckets(
                                symbol,
                                exchange,
                                firstCandleTime,
                                lastCandleTime,
                                CandleTimeframe.FIFTEEN_MINUTE,
                                15,
                                dayAll,
                                dayResolutions,
                                existingDerivedByTime(symbol, exchange, CandleTimeframe.FIFTEEN_MINUTE, from, to));

                // Only today's recompute may touch the live cache; a historical date would clear it.
                if (stockContextCache != null && tradingDate.equals(timeProvider.today())) {
                        for (MarketCandle c : candles) {
                                stockContextCache.onCandleFinalized(c);
                        }
                }
        }

        private void rebuildDerivedBuckets(
                        String symbol,
                        String exchange,
                        LocalDateTime firstCandleTime,
                        LocalDateTime lastCandleTime,
                        CandleTimeframe timeframe,
                        int bucketMinutes,
                        List<MarketCandle> dayAll,
                        List<LiveMinuteResolution> dayResolutions,
                        Map<LocalDateTime, MarketCandle> existingDerived) {

                LocalDateTime bucket = bucketStart(
                                firstCandleTime,
                                bucketMinutes);

                LocalDateTime lastBucket = bucketStart(
                                lastCandleTime,
                                bucketMinutes);

                while (!bucket.isAfter(lastBucket)) {
                        final LocalDateTime currentBucket = bucket;

                        LocalDateTime bucketLast = currentBucket
                                        .plusMinutes(bucketMinutes - 1L)
                                        .withSecond(59)
                                        .withNano(999_999_999);

                        MarketCandle representative = dayAll.stream()
                                        .filter(c -> !c.getCandleTime().isBefore(currentBucket)
                                                        && !c.getCandleTime().isAfter(bucketLast))
                                        .filter(this::isUsable)
                                        .findFirst()
                                        .orElse(null);

                        if (representative != null) {
                                rebuildDerived(
                                                representative,
                                                timeframe,
                                                bucketMinutes,
                                                false,
                                                dayAll,
                                                dayResolutions,
                                                existingDerived);
                        }

                        bucket = bucket.plusMinutes(
                                        bucketMinutes);
                }
        }

        private void rebuildDerived(
                        MarketCandle oneMinute,
                        CandleTimeframe timeframe,
                        int bucketMinutes,
                        boolean emitSignal) {
                rebuildDerived(oneMinute, timeframe, bucketMinutes, emitSignal, null, null, null);
        }

        /** dayAll / dayResolutions / existingDerived are the in-memory day data of a recompute, or null to query. */
        private void rebuildDerived(
                        MarketCandle oneMinute,
                        CandleTimeframe timeframe,
                        int bucketMinutes,
                        boolean emitSignal,
                        List<MarketCandle> dayAll,
                        List<LiveMinuteResolution> dayResolutions,
                        Map<LocalDateTime, MarketCandle> existingDerived) {

                MarketCandle derived = upsertDerivedCandle(
                                oneMinute,
                                timeframe,
                                bucketMinutes,
                                dayAll,
                                dayResolutions,
                                existingDerived);

                if (derived == null
                                || !Boolean.TRUE.equals(
                                                derived.getIsFinalized())
                                || !isReleased(derived)) {
                        return;
                }

                MarketCandle calculated = applyCommonIndicators(derived);

                // A recompute/repair of already-closed candles must never feed the live cache or fire live
                // strategy events; only the live finalize path (emitSignal=true) does.
                if (!emitSignal) {
                        return;
                }

                if (stockContextCache != null && calculated != null) {
                        stockContextCache.onCandleFinalized(calculated);
                }

                if (eventPublisher != null && calculated != null) {
                        boolean isIdx = marketIndexRegistry != null && marketIndexRegistry.isRegisteredIndex(calculated.getSymbol());
                        eventPublisher.publishEvent(new CandleFinalizedEvent(
                                        calculated.getSymbol(),
                                        calculated.getExchange(),
                                        timeframe,
                                        calculated.getCandleTime(),
                                        calculated,
                                        isIdx));
                }
        }

        private Map<LocalDateTime, MarketCandle> existingDerivedByTime(
                        String symbol,
                        String exchange,
                        CandleTimeframe timeframe,
                        LocalDateTime from,
                        LocalDateTime to) {

                Map<LocalDateTime, MarketCandle> byTime = new LinkedHashMap<>();
                for (MarketCandle derived : marketCandleRepository
                                .findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                                                symbol,
                                                exchange,
                                                timeframe,
                                                from,
                                                to)) {
                        byTime.put(derived.getCandleTime(), derived);
                }
                return byTime;
        }

        private MarketCandle upsertDerivedCandle(
                        MarketCandle oneMinute,
                        CandleTimeframe timeframe,
                        int bucketMinutes,
                        List<MarketCandle> dayAll,
                        List<LiveMinuteResolution> dayResolutions,
                        Map<LocalDateTime, MarketCandle> existingDerived) {

                LocalDateTime bucket = bucketStart(
                                oneMinute.getCandleTime(),
                                bucketMinutes);

                LocalDateTime bucketEnd = bucket.plusMinutes(
                                bucketMinutes - 1L);

                LocalDateTime bucketLast = bucketEnd
                                .withSecond(59)
                                .withNano(999_999_999);

                List<MarketCandle> allCandles = dayAll != null
                                ? dayAll.stream()
                                                .filter(c -> !c.getCandleTime().isBefore(bucket)
                                                                && !c.getCandleTime().isAfter(bucketLast))
                                                .toList()
                                : marketCandleRepository
                                                .findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                                                                oneMinute.getSymbol(),
                                                                oneMinute.getExchange(),
                                                                CandleTimeframe.ONE_MINUTE,
                                                                bucket,
                                                                bucketLast);

                List<LiveMinuteResolution> resolutions = dayResolutions != null
                                ? dayResolutions.stream()
                                                .filter(r -> !r.getMinuteTime().isBefore(bucket)
                                                                && !r.getMinuteTime().isAfter(bucketEnd))
                                                .toList()
                                : liveMinuteResolutionRepository
                                                .findBySymbolAndExchangeAndMinuteTimeBetweenOrderByMinuteTimeAsc(
                                                                oneMinute.getSymbol(),
                                                                oneMinute.getExchange(),
                                                                bucket,
                                                                bucketEnd);

                Map<LocalDateTime, MarketCandle> candlesByTime = new LinkedHashMap<>();

                for (MarketCandle candle : allCandles) {
                        candlesByTime.put(
                                        candle.getCandleTime(),
                                        candle);
                }

                Map<LocalDateTime, LiveMinuteResolution> resolutionsByTime = new LinkedHashMap<>();

                for (LiveMinuteResolution resolution : resolutions) {
                        resolutionsByTime.put(
                                        resolution.getMinuteTime(),
                                        resolution);
                }

                boolean isIdx = isIndexSymbol(oneMinute.getSymbol());

                for (LocalDateTime minute = bucket; !minute.isAfter(bucketEnd); minute = minute.plusMinutes(1)) {

                        MarketCandle candle = candlesByTime.get(minute);

                        if (candle != null) {
                                if (!isIdx && !isUsable(candle)) {
                                        return null;
                                }

                                continue;
                        }

                        LiveMinuteResolution resolution = resolutionsByTime.get(minute);

                        if (resolution == null
                                        || resolution.getStatus() != MinuteResolutionStatus.NO_TRADE_CONFIRMED) {
                                if (!isIdx) {
                                        return null;
                                }
                        }
                }

                List<MarketCandle> sourceCandles = allCandles.stream()
                                .filter(c -> isIdx || isUsable(c))
                                .filter(candle -> !candle.getCandleTime()
                                                .isBefore(bucket))
                                .filter(candle -> !candle.getCandleTime()
                                                .isAfter(bucketEnd))
                                .toList();

                if (sourceCandles.isEmpty()) {
                        return null;
                }

                MarketCandle first = sourceCandles.get(0);

                MarketCandle last = sourceCandles.get(
                                sourceCandles.size() - 1);

                double high = sourceCandles.stream()
                                .mapToDouble(
                                                MarketCandle::getHighPrice)
                                .max()
                                .orElse(
                                                first.getHighPrice());

                double low = sourceCandles.stream()
                                .mapToDouble(
                                                MarketCandle::getLowPrice)
                                .min()
                                .orElse(
                                                first.getLowPrice());

                long volume = sourceCandles.stream()
                                .map(MarketCandle::getVolume)
                                .filter(Objects::nonNull)
                                .mapToLong(Long::longValue)
                                .sum();

                Optional<MarketCandle> existing = existingDerived != null
                                ? Optional.ofNullable(existingDerived.get(bucket))
                                : marketCandleRepository
                                                .findBySymbolAndExchangeAndTimeframeAndCandleTime(
                                                                oneMinute.getSymbol(),
                                                                oneMinute.getExchange(),
                                                                timeframe,
                                                                bucket);

                MarketCandle result = existing.orElseGet(() -> MarketCandle.builder()
                                .symbol(
                                                oneMinute.getSymbol())
                                .exchange(
                                                oneMinute.getExchange())
                                .timeframe(timeframe)
                                .candleTime(bucket)
                                .createdAt(
                                                timeProvider.nowDateTime())
                                .build());

                result.setOpenPrice(
                                first.getOpenPrice());

                result.setHighPrice(high);
                result.setLowPrice(low);

                result.setClosePrice(
                                last.getClosePrice());

                result.setVolume(volume);
                result.setVwap(last.getVwap());

                result.setSource(
                                "DERIVED_FROM_ONE_MINUTE");

                result.setIsFinalized(true);

                result.setQualityStatus(
                                derivedQuality(sourceCandles));

                result.setProcessingStatus(
                                CandleProcessingStatus.RELEASED);

                result.setUpdatedAt(
                                timeProvider.nowDateTime());

                try {
                        return marketCandleRepository.save(result);
                } catch (Exception ex) {
                        log.debug("Derived candle save collision for {} {}: {}", result.getSymbol(), timeframe,
                                        ex.getMessage());
                        return marketCandleRepository
                                        .findBySymbolAndExchangeAndTimeframeAndCandleTime(
                                                        oneMinute.getSymbol(),
                                                        oneMinute.getExchange(),
                                                        timeframe,
                                                        bucket)
                                        .orElse(result);
                }
        }

        private MarketCandle applyCommonIndicators(
                        MarketCandle candle) {

                if (!isUsable(candle)) {
                        return candle;
                }

                applyCandleStructure(candle);

                LocalDate tradingDate = candle.getCandleTime().toLocalDate();

                if (candle.getTimeframe() == CandleTimeframe.ONE_MINUTE) {

                        List<MarketCandle> session = marketCandleRepository
                                        .findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                                                        candle.getSymbol(),
                                                        candle.getExchange(),
                                                        CandleTimeframe.ONE_MINUTE,
                                                        tradingDate.atTime(
                                                                        MARKET_OPEN),
                                                        candle.getCandleTime())
                                        .stream()
                                        .filter(this::isUsable)
                                        .toList();

                        if (!session.isEmpty()) {
                                candle.setVwap(
                                                intradayIndicatorService
                                                                .calculateSessionVwap(session));
                        }
                }

                boolean indicatorTimeframe = candle.getTimeframe() == CandleTimeframe.ONE_MINUTE
                                || candle.getTimeframe() == CandleTimeframe.FIVE_MINUTE
                                || candle.getTimeframe() == CandleTimeframe.FIFTEEN_MINUTE;

                if (!indicatorTimeframe) {
                        candle.setUpdatedAt(
                                        timeProvider.nowDateTime());

                        try {
                                return marketCandleRepository.save(candle);
                        } catch (Exception ex) {
                                log.debug("Indicator save collision for {} {}: {}", candle.getSymbol(),
                                                candle.getTimeframe(), ex.getMessage());
                                return candle;
                        }
                }

                /*
                 * RSI uses the recent timeframe history. The helper
                 * requires at least 42 candles and applies Wilder
                 * smoothing from the supplied chronological series.
                 */
                List<MarketCandle> rsiHistory = marketCandleRepository
                                .findTop100BySymbolAndExchangeAndTimeframeAndCandleTimeLessThanEqualOrderByCandleTimeDesc(
                                                candle.getSymbol(),
                                                candle.getExchange(),
                                                candle.getTimeframe(),
                                                candle.getCandleTime())
                                .stream()
                                .filter(this::isUsable)
                                .sorted((left, right) -> left.getCandleTime()
                                                .compareTo(
                                                                right.getCandleTime()))
                                .toList();

                candle.setRsi14(
                                intradayIndicatorService
                                                .calculateRsi14Wilder(
                                                                rsiHistory));

                /*
                 * ATR must use the complete current-day timeframe
                 * history. This is important for 1M candles because
                 * one trading day contains 375 candles and exceeds
                 * the RSI/old-history query limit.
                 */
                LocalDateTime dayStart = tradingDate.atTime(MARKET_OPEN);

                List<MarketCandle> atrHistory = marketCandleRepository
                                .findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                                                candle.getSymbol(),
                                                candle.getExchange(),
                                                candle.getTimeframe(),
                                                dayStart,
                                                candle.getCandleTime())
                                .stream()
                                .filter(this::isUsable)
                                .toList();

                Double previousDayClose = previousTradingDayClose(
                                candle.getSymbol(),
                                tradingDate);

                candle.setAtr14(
                                intradayIndicatorService
                                                .calculateAtr14Wilder(
                                                                atrHistory,
                                                                previousDayClose));

                candle.setUpdatedAt(
                                timeProvider.nowDateTime());

                try {
                        return marketCandleRepository.save(candle);
                } catch (Exception ex) {
                        log.debug("Indicator save collision for {} {}: {}", candle.getSymbol(), candle.getTimeframe(),
                                        ex.getMessage());
                        return candle;
                }
        }

        private Double previousTradingDayClose(
                        String symbol,
                        LocalDate tradingDate) {

                if (stockPriceRepository == null
                                || symbol == null
                                || tradingDate == null) {
                        return null;
                }

                String key = symbol
                                + "|"
                                + tradingDate;

                Optional<Double> cached = previousDayCloseCache.get(key);

                if (cached != null) {
                        return cached.orElse(null);
                }

                List<StockPrice> prices = stockPriceRepository
                                .findBySymbolAndDateLessThanEqualOrderByDateAsc(
                                                symbol,
                                                tradingDate);

                Double close = prices == null
                                ? null
                                : prices.stream()
                                                .filter(Objects::nonNull)
                                                .filter(price -> price.getDate() != null
                                                                && price.getDate()
                                                                                .isBefore(
                                                                                                tradingDate))
                                                .max((left, right) -> left.getDate()
                                                                .compareTo(
                                                                                right.getDate()))
                                                .map(StockPrice::getClosePrice)
                                                .filter(this::isFinite)
                                                .orElse(null);

                previousDayCloseCache.put(
                                key,
                                Optional.ofNullable(close));

                return close;
        }

        private boolean isFinite(Double value) {
                return value != null
                                && !value.isNaN()
                                && !value.isInfinite();
        }

        private void detectPersistedGap(
                        String symbol,
                        String exchange,
                        LocalDateTime tickTime) {

                String key = normalize(exchange) + "|" + normalize(symbol);
                LocalDateTime lastChecked = lastGapCheckedTime.get(key);
                if (lastChecked != null && !tickTime.isAfter(lastChecked)) {
                        return;
                }
                lastGapCheckedTime.put(key, tickTime);

                marketCandleRepository
                                .findTopBySymbolAndExchangeAndTimeframeOrderByCandleTimeDesc(
                                                symbol,
                                                exchange,
                                                CandleTimeframe.ONE_MINUTE)
                                .map(MarketCandle::getCandleTime)
                                .filter(previous -> previous.toLocalDate()
                                                .equals(
                                                                tickTime.toLocalDate()))
                                .filter(previous -> tickTime.isAfter(
                                                previous.plusMinutes(1)))
                                .ifPresent(previous -> detectGap(
                                                symbol,
                                                exchange,
                                                tickTime.toLocalDate(),
                                                previous.plusMinutes(1),
                                                tickTime.minusMinutes(1)));
        }

        private void detectGap(
                        String symbol,
                        String exchange,
                        LocalDate date,
                        LocalDateTime from,
                        LocalDateTime to) {

                LocalDateTime marketOpen = date.atTime(MARKET_OPEN);
                LocalDateTime marketClose = date.atTime(MARKET_CLOSE);

                LocalDateTime clampedFrom = from.isBefore(marketOpen) ? marketOpen : from;
                LocalDateTime clampedTo = to.isAfter(marketClose) ? marketClose : to;

                if (clampedFrom.isAfter(clampedTo)) {
                        return;
                }

                String key = normalize(exchange)
                                + "|"
                                + normalize(symbol);

                blockedSymbols.put(key, true);

                gapDetectionExecutor.execute(() -> {
                        try {
                                eventPublisher.publishEvent(
                                                new IntradayGapDetectedEvent(
                                                                normalize(symbol),
                                                                normalize(exchange),
                                                                date,
                                                                clampedFrom,
                                                                clampedTo));
                        } catch (Exception ex) {
                                log.warn("Failed to publish intraday gap event for symbol={}: {}", symbol, ex.getMessage());
                        }
                });
        }

        private boolean blocked(String key) {
                return Boolean.TRUE.equals(
                                blockedSymbols.get(key));
        }

        private boolean isRepairable(
                        MarketCandle candle) {

                return candle != null
                                && Boolean.TRUE.equals(
                                                candle.getIsFinalized())
                                && candle.getQualityStatus() != CandleQualityStatus.SUSPECT
                                && (candle.getProcessingStatus() == null
                                                || candle.getProcessingStatus() == CandleProcessingStatus.PROVISIONAL
                                                || candle.getProcessingStatus() == CandleProcessingStatus.RELEASED);
        }

        private boolean isUsable(
                        MarketCandle candle) {

                return candle != null
                                && Boolean.TRUE.equals(
                                                candle.getIsFinalized())
                                && candle.getQualityStatus() != CandleQualityStatus.SUSPECT
                                && isReleased(candle);
        }

        private boolean isReleased(
                        MarketCandle candle) {

                return candle.getProcessingStatus() == null
                                || candle.getProcessingStatus() == CandleProcessingStatus.RELEASED;
        }

        private CandleQualityStatus derivedQuality(
                        List<MarketCandle> candles) {

                if (candles.stream().anyMatch(
                                candle -> candle.getQualityStatus() == CandleQualityStatus.SUSPECT)) {
                        return CandleQualityStatus.SUSPECT;
                }

                if (candles.stream().anyMatch(
                                candle -> candle.getQualityStatus() == CandleQualityStatus.REPAIRED)) {
                        return CandleQualityStatus.REPAIRED;
                }

                if (!candles.isEmpty()
                                && candles.stream().allMatch(
                                                candle -> candle.getQualityStatus() == CandleQualityStatus.RECONCILED)) {
                        return CandleQualityStatus.RECONCILED;
                }

                return CandleQualityStatus.LIVE;
        }

        public static void applyCandleStructure(
                        MarketCandle candle) {

                if (candle == null
                                || candle.getOpenPrice() == null
                                || candle.getHighPrice() == null
                                || candle.getLowPrice() == null
                                || candle.getClosePrice() == null) {
                        return;
                }

                double open = candle.getOpenPrice();

                double high = candle.getHighPrice();

                double low = candle.getLowPrice();

                double close = candle.getClosePrice();

                CandleDirection direction = close > open
                                ? CandleDirection.BULLISH
                                : close < open
                                                ? CandleDirection.BEARISH
                                                : CandleDirection.NEUTRAL;

                candle.setDirection(direction);

                double range = high - low;

                if (range <= 0.0 || low <= 0.0 || open <= 0.0 || high <= 0.0 || close <= 0.0) {
                        candle.setBodyRatio(null);
                        candle.setUpperWickRatio(null);
                        candle.setLowerWickRatio(null);
                        candle.setRangePct(null);
                        candle.setStrongBullish(false);
                        candle.setStrongBearish(false);
                        return;
                }

                double bodyRatio = Math.abs(close - open)
                                / range;

                double upperWickRatio = (high - Math.max(open, close))
                                / range;

                double lowerWickRatio = (Math.min(open, close) - low)
                                / range;

                Double rangePct = close == 0.0
                                ? null
                                : range / close * 100.0;

                candle.setBodyRatio(bodyRatio);
                candle.setUpperWickRatio(upperWickRatio);
                candle.setLowerWickRatio(lowerWickRatio);
                candle.setRangePct(rangePct);

                candle.setStrongBullish(
                                direction == CandleDirection.BULLISH
                                                && bodyRatio >= 0.60
                                                && upperWickRatio <= 0.25
                                                && rangePct != null
                                                && rangePct >= 0.15);

                candle.setStrongBearish(
                                direction == CandleDirection.BEARISH
                                                && bodyRatio >= 0.60
                                                && lowerWickRatio <= 0.25
                                                && rangePct != null
                                                && rangePct >= 0.15);
        }

        private LocalDateTime truncateToMinute(
                        LocalDateTime value) {

                return value
                                .withSecond(0)
                                .withNano(0);
        }

        private LocalDateTime bucketStart(
                        LocalDateTime value,
                        int minutes) {

                return value
                                .withMinute(
                                                (value.getMinute() / minutes)
                                                                * minutes)
                                .withSecond(0)
                                .withNano(0);
        }

        private String normalize(String value) {
                return value == null
                                ? null
                                : value.trim()
                                                .toUpperCase(Locale.ROOT);
        }

        public record TickInput(
                        String symbol,
                        String exchange,
                        LocalDateTime tickTime,
                        Double lastPrice,
                        Long lastTradedQuantity,
                        Long volumeTradedForDay,
                        Double previousClose) {

                public TickInput(
                                String symbol,
                                String exchange,
                                LocalDateTime tickTime,
                                Double lastPrice,
                                Long lastTradedQuantity,
                                Long volumeTradedForDay) {
                        this(symbol, exchange, tickTime, lastPrice, lastTradedQuantity, volumeTradedForDay, null);
                }

                public TickInput(
                                String symbol,
                                String exchange,
                                LocalDateTime tickTime,
                                Double lastPrice,
                                Long lastTradedQuantity) {
                        this(symbol, exchange, tickTime, lastPrice, lastTradedQuantity, null, null);
                }
        }

        public record IngestResult(
                        String symbol,
                        String exchange,
                        LocalDateTime candleTime,
                        boolean accepted,
                        boolean finalizedPreviousCandle,
                        String message) {
        }

        public record OpenCandleView(
                        String symbol,
                        String exchange,
                        LocalDateTime candleTime,
                        Double openPrice,
                        Double highPrice,
                        Double lowPrice,
                        Double closePrice,
                        Long volume) {
        }

        public record FlushResult(
                        int flushed,
                        String message) {
        }

        public record RolloverResult(
                        int rolledOver,
                        String message) {
        }

        private static final class OpenMinuteCandle {

                private final String symbol;
                private final String exchange;
                private final LocalDateTime candleTime;
                private final Double openPrice;

                private Double highPrice;
                private Double lowPrice;
                private Double closePrice;
                private Long incrementalVolume;
                private Long startDayVolume;
                private Long latestDayVolume;

                private OpenMinuteCandle(
                                String symbol,
                                String exchange,
                                LocalDateTime candleTime,
                                Double openPrice,
                                Double highPrice,
                                Double lowPrice,
                                Double closePrice,
                                Long incrementalVolume,
                                Long startDayVolume,
                                Long latestDayVolume) {

                        this.symbol = symbol;
                        this.exchange = exchange;
                        this.candleTime = candleTime;
                        this.openPrice = openPrice;
                        this.highPrice = highPrice;
                        this.lowPrice = lowPrice;
                        this.closePrice = closePrice;
                        this.incrementalVolume = incrementalVolume;
                        this.startDayVolume = startDayVolume;
                        this.latestDayVolume = latestDayVolume;
                }

                static OpenMinuteCandle start(
                                String symbol,
                                String exchange,
                                LocalDateTime time,
                                Double price,
                                Long tickVolume,
                                Long volumeTradedForDay) {

                        return new OpenMinuteCandle(
                                        symbol,
                                        exchange,
                                        time,
                                        price,
                                        price,
                                        price,
                                        price,
                                        tickVolume == null ? 0L : tickVolume,
                                        volumeTradedForDay,
                                        volumeTradedForDay);
                }

                static OpenMinuteCandle start(
                                String symbol,
                                String exchange,
                                LocalDateTime time,
                                Double price,
                                Long volume) {
                        return start(symbol, exchange, time, price, volume, null);
                }

                void applyTick(
                                Double price,
                                Long tickVolume,
                                Long volumeTradedForDay) {

                        if (price != null) {
                                highPrice = Math.max(
                                                highPrice,
                                                price);

                                lowPrice = Math.min(
                                                lowPrice,
                                                price);

                                closePrice = price;
                        }

                        incrementalVolume = (incrementalVolume == null
                                        ? 0L
                                        : incrementalVolume)
                                        + (tickVolume == null
                                                        ? 0L
                                                        : tickVolume);

                        if (volumeTradedForDay != null && volumeTradedForDay >= 0L) {
                                if (startDayVolume == null) {
                                        startDayVolume = volumeTradedForDay;
                                }
                                latestDayVolume = volumeTradedForDay;
                        }
                }

                void applyTick(
                                Double price,
                                Long tickVolume) {
                        applyTick(price, tickVolume, null);
                }

                String symbol() {
                        return symbol;
                }

                String exchange() {
                        return exchange;
                }

                LocalDateTime candleTime() {
                        return candleTime;
                }

                Double openPrice() {
                        return openPrice;
                }

                Double highPrice() {
                        return highPrice;
                }

                Double lowPrice() {
                        return lowPrice;
                }

                Double closePrice() {
                        return closePrice;
                }

                Long volume() {
                        if (latestDayVolume != null && startDayVolume != null && latestDayVolume >= startDayVolume) {
                                return latestDayVolume - startDayVolume;
                        }
                        return incrementalVolume == null ? 0L : incrementalVolume;
                }
        }
}
