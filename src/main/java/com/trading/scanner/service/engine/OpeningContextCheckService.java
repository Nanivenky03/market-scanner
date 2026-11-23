package com.trading.scanner.service.engine;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.model.CandleTimeframe;
import com.trading.scanner.model.ContextStatus;
import com.trading.scanner.model.MarketCandle;
import com.trading.scanner.model.StockUniverse;
import com.trading.scanner.repository.DailyStockContextRepository;
import com.trading.scanner.repository.MarketCandleRepository;
import com.trading.scanner.repository.StockUniverseRepository;
import com.trading.scanner.service.data.BackfillQueueService;
import com.trading.scanner.service.provider.angelone.AngelOneWebSocketService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Opening-minutes safety net (R14). Every active stock must end up with a context row, and a stock that is
 * silent in the first minutes must be told apart from a feed problem:
 *
 * <ul>
 * <li>09:16: create a context for every active stock that has none (previous-day facts and gap).</li>
 * <li>09:17 and 09:20: if the Angel One session and websocket are healthy, any stock with no candle for the
 * minutes so far is queued for an API check of exactly those minutes. The repair either fills the minutes or
 * confirms them as no-trade. If the feed is not healthy, nothing is inferred.</li>
 * <li>09:21, 09:25, 09:30: rebuild the contexts of those stocks from the candles now stored; at 09:30 raise
 * an alert listing stocks whose context is still not complete.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OpeningContextCheckService {

        private static final LocalTime MARKET_OPEN = LocalTime.of(9, 15);
        private static final int REPAIR_PRIORITY = -10;
        private static final Duration MAX_FEED_SILENCE = Duration.ofSeconds(90);

        private final StockUniverseRepository stockUniverseRepository;
        private final DailyStockContextRepository dailyStockContextRepository;
        private final MarketCandleRepository marketCandleRepository;
        private final DailyStockContextService dailyStockContextService;
        private final BackfillQueueService backfillQueueService;
        private final AngelOneWebSocketService webSocketService;
        private final TradingCalendar tradingCalendar;
        private final TimeProvider timeProvider;

        private final Map<String, LocalDate> stagesDone = new ConcurrentHashMap<>();
        private final Set<String> silentToday = ConcurrentHashMap.newKeySet();
        private volatile LocalDate silentDate;

        /** Called every minute from the scheduler; acts only in the opening window and runs each stage once a day. */
        public void onMinute(LocalDateTime now) {
                LocalDate date = now.toLocalDate();
                if (!tradingCalendar.isTradingDay(date)) {
                        return;
                }

                LocalTime time = now.toLocalTime().withSecond(0).withNano(0);
                String stage = switch (time.toString()) {
                        case "09:16" -> "ENSURE_CONTEXTS";
                        case "09:17" -> "SILENT_CHECK_2";
                        case "09:20" -> "SILENT_CHECK_5";
                        case "09:21", "09:25" -> "REFRESH_" + time;
                        case "09:30" -> "FINAL_" + time;
                        default -> null;
                };
                if (stage == null || date.equals(stagesDone.get(stage))) {
                        return;
                }
                stagesDone.put(stage, date);

                try {
                        switch (stage) {
                                case "ENSURE_CONTEXTS" -> ensureContexts(date);
                                case "SILENT_CHECK_2" -> silentCheck(date, date.atTime(MARKET_OPEN), date.atTime(9, 16));
                                case "SILENT_CHECK_5" -> silentCheck(date, date.atTime(MARKET_OPEN), date.atTime(9, 19));
                                case "REFRESH_09:21", "REFRESH_09:25" -> refreshSilentContexts(date);
                                default -> {
                                        refreshSilentContexts(date);
                                        alertIncompleteContexts(date);
                                }
                        }
                } catch (Exception ex) {
                        log.error("[OPENING_CHECK] stage {} failed for {}: {}", stage, date, ex.getMessage(), ex);
                }
        }

        /** Creates the context of every active stock that has none. Returns how many were created. */
        public int ensureContexts(LocalDate date) {
                int created = 0;
                int failed = 0;
                for (StockUniverse stock : stockUniverseRepository.findByIsActiveTrueOrderBySymbolAsc()) {
                        try {
                                if (dailyStockContextService.ensureContext(stock.getSymbol(), stock.getExchange().name(), date)) {
                                        created++;
                                }
                        } catch (Exception ex) {
                                failed++;
                                log.error("[OPENING_CHECK] could not create the context of {} for {}: {}",
                                                stock.getSymbol(), date, ex.getMessage());
                        }
                }
                log.info("[OPENING_CHECK] contexts created at 09:16 for {}: created={}, failed={}", date, created, failed);
                return created;
        }

        /**
         * Queues an API check for every stock that has no candle for some minute in [from, to]. Skipped entirely
         * when the broker session or the websocket is not healthy, because silence then proves nothing.
         * Returns the number of stocks queued, or -1 when the feed was not healthy.
         */
        public int silentCheck(LocalDate date, LocalDateTime from, LocalDateTime to) {
                if (!feedHealthy(timeProvider.nowDateTime())) {
                        log.error("[OPENING_CHECK] feed not healthy at {}; silent-stock check for {}-{} skipped "
                                        + "(no inference from missing candles)", timeProvider.nowDateTime(), from, to);
                        return -1;
                }

                if (!date.equals(silentDate)) {
                        silentToday.clear();
                        silentDate = date;
                }

                int expected = (int) Duration.between(from, to).toMinutes() + 1;
                int queued = 0;
                for (StockUniverse stock : stockUniverseRepository.findByIsActiveTrueOrderBySymbolAsc()) {
                        String symbol = stock.getSymbol();
                        String exchange = stock.getExchange().name();

                        List<MarketCandle> present = marketCandleRepository
                                        .findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                                                        symbol, exchange, CandleTimeframe.ONE_MINUTE, from, to);
                        int have = present == null ? 0 : present.size();
                        if (have >= expected) {
                                continue;
                        }

                        LocalDateTime firstMissing = firstMissingMinute(present, from, to);
                        queued += backfillQueueService.enqueueIntradayGap(
                                        symbol, exchange, date, firstMissing, to, REPAIR_PRIORITY) > 0 ? 1 : 0;
                        silentToday.add(symbol + "|" + exchange);
                }
                log.info("[OPENING_CHECK] silent-stock check {}-{}: {} stocks queued for an API check of their missing minutes",
                                from.toLocalTime(), to.toLocalTime(), queued);
                return queued;
        }

        /** Rebuilds the contexts of the silent stocks from the candles now stored. Returns how many were rebuilt. */
        public int refreshSilentContexts(LocalDate date) {
                int rebuilt = 0;
                for (String key : new ArrayList<>(silentToday)) {
                        String[] parts = key.split("\\|");
                        try {
                                if (dailyStockContextService.rebuildFromStoredCandles(parts[0], parts[1], date)) {
                                        rebuilt++;
                                }
                        } catch (Exception ex) {
                                log.error("[OPENING_CHECK] could not rebuild the context of {} for {}: {}",
                                                parts[0], date, ex.getMessage());
                        }
                }
                log.info("[OPENING_CHECK] rebuilt {} of {} silent-stock contexts", rebuilt, silentToday.size());
                return rebuilt;
        }

        /** Logs an error listing the active stocks whose context is missing or not complete. */
        public List<String> alertIncompleteContexts(LocalDate date) {
                List<String> incomplete = new ArrayList<>();
                for (StockUniverse stock : stockUniverseRepository.findByIsActiveTrueOrderBySymbolAsc()) {
                        boolean complete = dailyStockContextRepository
                                        .findBySymbolAndExchangeAndTradingDate(stock.getSymbol(), stock.getExchange().name(), date)
                                        .map(context -> context.getContextStatus() == ContextStatus.COMPLETE)
                                        .orElse(false);
                        if (!complete) {
                                incomplete.add(stock.getSymbol());
                        }
                }
                if (!incomplete.isEmpty()) {
                        log.error("[OPENING_CHECK] {} active stocks have no complete context at 09:30 on {} "
                                        + "(they cannot trade today): {}", incomplete.size(), date,
                                        incomplete.size() > 40 ? incomplete.subList(0, 40) + " ..." : incomplete);
                }
                return incomplete;
        }

        private boolean feedHealthy(LocalDateTime now) {
                AngelOneWebSocketService.Status status = webSocketService.status();
                return status != null
                                && status.connected()
                                && status.lastMarketDataReceivedAt() != null
                                && !status.lastMarketDataReceivedAt().isBefore(now.minus(MAX_FEED_SILENCE));
        }

        private static LocalDateTime firstMissingMinute(List<MarketCandle> present, LocalDateTime from, LocalDateTime to) {
                Set<LocalDateTime> times = new java.util.HashSet<>();
                if (present != null) {
                        for (MarketCandle candle : present) {
                                times.add(candle.getCandleTime());
                        }
                }
                for (LocalDateTime minute = from; !minute.isAfter(to); minute = minute.plusMinutes(1)) {
                        if (!times.contains(minute)) {
                                return minute;
                        }
                }
                return from;
        }
}
