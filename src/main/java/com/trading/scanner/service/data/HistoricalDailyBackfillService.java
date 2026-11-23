package com.trading.scanner.service.data;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.model.HistoricalDailyCandle;
import com.trading.scanner.model.StockUniverse;
import com.trading.scanner.repository.HistoricalDailyCandleRepository;
import com.trading.scanner.repository.StockPriceRepository;
import com.trading.scanner.repository.StockUniverseRepository;
import com.trading.scanner.service.provider.DailyBarDto;
import com.trading.scanner.service.provider.angelone.AngelOneApiExecutor;
import com.trading.scanner.service.provider.angelone.AngelOneMarketDataProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Pulls up to five years of daily candles for every stock, index and ETF into {@code historical_daily_candles}
 * (backtesting only). Started by hand (never automatically) through the admin API.
 *
 * <ul>
 * <li>One Angel One call per symbol covers the whole range (the endpoint allows 2,000 days per call).</li>
 * <li>All calls run at LOW priority on the shared Angel One limiter, so EOD reconciliation, live repairs and
 * execution always go first, and the run pauses itself through the morning, market and EOD hours.</li>
 * <li>Insert-only: rows that already exist are never changed, so a run can be repeated or resumed safely.</li>
 * <li>A symbol whose call fails goes to the END of the queue and is retried in 500-day slices; a failing slice
 * is halved again and again until the failing day (or the failing part) is isolated, while every slice that works
 * is stored.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class HistoricalDailyBackfillService {

    public static final String SOURCE = "ANGEL_ONE_DAILY_HISTORY";
    static final int DEFAULT_DAYS = 1825;
    static final int MAX_DAYS = 2000;
    static final int RETRY_SLICE_DAYS = 500;
    private static final int MAX_FAILURES_KEPT = 200;

    private final HistoricalDailyCandleRepository repository;
    private final StockPriceRepository stockPriceRepository;
    private final StockUniverseRepository stockUniverseRepository;
    private final TradingCalendar tradingCalendar;
    private final TimeProvider timeProvider;

    @Autowired(required = false)
    private AngelOneMarketDataProvider provider;

    @Autowired(required = false)
    private AngelOneApiExecutor executor;

    /** The run pauses between these times on trading days (morning pipeline, market hours, EOD reconciliation). */
    @Value("${history.daily.pause-from:08:30}")
    private String pauseFrom = "08:30";

    @Value("${history.daily.pause-to:17:30}")
    private String pauseTo = "17:30";

    /** Test hook: where daily bars come from. */
    interface BarSource {
        List<DailyBarDto> fetch(String symbol, LocalDate from, LocalDate to);
    }

    private BarSource barSource;
    private Consumer<Long> sleeper = millis -> {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    };

    void setBarSource(BarSource source) {
        this.barSource = source;
    }

    void setSleeper(Consumer<Long> sleeper) {
        this.sleeper = sleeper;
    }

    public enum State { IDLE, RUNNING, PAUSED, DONE, STOPPED }

    public record Failure(String symbol, LocalDate from, LocalDate to, String reason) {
    }

    public record RunStatus(
            State state,
            LocalDate from,
            LocalDate to,
            int symbolsTotal,
            int symbolsDone,
            int symbolsSkippedComplete,
            int symbolsRetriedInSlices,
            long rowsInserted,
            List<Failure> failures,
            String message) {
    }

    private volatile State state = State.IDLE;
    private volatile Thread worker;
    private volatile boolean stopRequested;
    private volatile LocalDate runFrom;
    private volatile LocalDate runTo;
    private volatile int symbolsTotal;
    private volatile int symbolsDone;
    private volatile int symbolsSkipped;
    private volatile int symbolsSliced;
    private volatile long rowsInserted;
    private volatile String message = "never run";
    private final List<Failure> failures = Collections.synchronizedList(new ArrayList<>());

    public RunStatus status() {
        synchronized (failures) {
            return new RunStatus(state, runFrom, runTo, symbolsTotal, symbolsDone, symbolsSkipped, symbolsSliced,
                    rowsInserted, new ArrayList<>(failures), message);
        }
    }

    /** Starts a run in the background. {@code days} defaults to 1,825 (five years) and is capped at 2,000. */
    public synchronized RunStatus start(Integer days) {
        if (state == State.RUNNING || state == State.PAUSED) {
            throw new IllegalStateException("A daily history run is already " + state);
        }
        int span = days == null ? DEFAULT_DAYS : Math.max(1, Math.min(days, MAX_DAYS));
        LocalDate to = timeProvider.today();
        LocalDate from = to.minusDays(span);

        List<String> symbols = stockPriceRepository.findDistinctSymbols();
        Set<String> stocks = new HashSet<>();
        for (StockUniverse stock : stockUniverseRepository.findByIsActiveTrueOrderBySymbolAsc()) {
            stocks.add(stock.getSymbol());
        }

        resetCounters(from, to, symbols.size());
        stopRequested = false;
        state = State.RUNNING;
        message = "running";

        worker = new Thread(() -> runSafely(symbols, stocks, from, to), "historical-daily-backfill");
        worker.setDaemon(true);
        worker.start();
        return status();
    }

    public RunStatus stop() {
        stopRequested = true;
        return status();
    }

    private void resetCounters(LocalDate from, LocalDate to, int total) {
        runFrom = from;
        runTo = to;
        symbolsTotal = total;
        symbolsDone = 0;
        symbolsSkipped = 0;
        symbolsSliced = 0;
        rowsInserted = 0L;
        failures.clear();
    }

    private void runSafely(List<String> symbols, Set<String> stocks, LocalDate from, LocalDate to) {
        try {
            run(symbols, stocks, from, to);
        } catch (Exception ex) {
            log.error("[HISTORY_DAILY] run aborted: {}", ex.getMessage(), ex);
            message = "aborted: " + ex.getMessage();
            state = State.STOPPED;
        }
    }

    /** The whole run, synchronously (also called directly by tests). */
    void run(List<String> symbols, Set<String> stocks, LocalDate from, LocalDate to) {
        if (runFrom == null) {
            resetCounters(from, to, symbols.size());
        }
        state = State.RUNNING;
        Deque<String> queue = new ArrayDeque<>();
        Set<String> retried = new HashSet<>();
        for (String symbol : symbols) {
            if (isComplete(symbol, from, to)) {
                symbolsSkipped++;
                symbolsDone++;
            } else {
                queue.addLast(symbol);
            }
        }
        log.info("[HISTORY_DAILY] {} symbols to pull ({} already complete), {} to {}",
                queue.size(), symbolsSkipped, from, to);

        while (!queue.isEmpty()) {
            if (stopRequested) {
                state = State.STOPPED;
                message = "stopped by request with " + queue.size() + " symbols left";
                return;
            }
            waitWhilePaused();

            String symbol = queue.pollFirst();
            boolean isIndex = !stocks.contains(symbol);

            if (retried.contains(symbol)) {
                // second turn after a failure: never the whole range again, only 500-day slices
                symbolsSliced++;
                rowsInserted += pullSliced(symbol, isIndex, from, to);
                symbolsDone++;
                continue;
            }

            try {
                rowsInserted += pullAndStore(symbol, isIndex, from, to);
                symbolsDone++;
            } catch (Exception ex) {
                retried.add(symbol);
                log.warn("[HISTORY_DAILY] {} failed ({}); queued again at the end, to be retried in {}-day slices",
                        symbol, ex.getMessage(), RETRY_SLICE_DAYS);
                queue.addLast(symbol);
            }
        }
        state = State.DONE;
        message = failures.isEmpty() ? "done" : "done with " + failures.size() + " failed ranges (see failures)";
        log.info("[HISTORY_DAILY] finished: {} symbols, {} rows inserted, {} failed ranges",
                symbolsDone, rowsInserted, failures.size());
    }

    /** A symbol is complete when it already has rows from near the start to near the end of the range. */
    private boolean isComplete(String symbol, LocalDate from, LocalDate to) {
        LocalDate first = repository.findFirstTradeDate(symbol, "NSE");
        LocalDate last = repository.findLastTradeDate(symbol, "NSE");
        return first != null && last != null
                && !first.isAfter(from.plusDays(10))
                && !last.isBefore(tradingCalendar.previousTradingDay(to));
    }

    private void waitWhilePaused() {
        while (!stopRequested && isPaused()) {
            if (state != State.PAUSED) {
                log.info("[HISTORY_DAILY] pausing until {} (EOD and market hours come first)", pauseTo);
            }
            state = State.PAUSED;
            sleeper.accept(60_000L);
        }
        if (state == State.PAUSED) {
            state = State.RUNNING;
            log.info("[HISTORY_DAILY] resumed");
        }
    }

    boolean isPaused() {
        LocalDate today = timeProvider.today();
        if (!tradingCalendar.isTradingDay(today)) {
            return false;
        }
        LocalTime now = timeProvider.nowDateTime().toLocalTime();
        return !now.isBefore(LocalTime.parse(pauseFrom)) && now.isBefore(LocalTime.parse(pauseTo));
    }

    /** One call for the whole range; stores the valid bars that are not stored yet. Throws when the call fails. */
    long pullAndStore(String symbol, boolean isIndex, LocalDate from, LocalDate to) {
        List<DailyBarDto> bars = fetch(symbol, from, to);
        return store(symbol, isIndex, from, to, bars);
    }

    private long pullSliced(String symbol, boolean isIndex, LocalDate from, LocalDate to) {
        long inserted = 0L;
        for (LocalDate start = from; !start.isAfter(to); start = start.plusDays(RETRY_SLICE_DAYS)) {
            LocalDate end = start.plusDays(RETRY_SLICE_DAYS - 1L);
            inserted += narrow(symbol, isIndex, start, end.isAfter(to) ? to : end);
        }
        return inserted;
    }

    /** Fetches a slice; when it fails, halves it until the failing days are isolated. Good slices are stored. */
    private long narrow(String symbol, boolean isIndex, LocalDate from, LocalDate to) {
        try {
            return pullAndStore(symbol, isIndex, from, to);
        } catch (Exception ex) {
            if (!from.isBefore(to)) {
                recordFailure(symbol, from, to, ex.getMessage());
                return 0L;
            }
            long days = java.time.temporal.ChronoUnit.DAYS.between(from, to);
            LocalDate middle = from.plusDays(days / 2);
            return narrow(symbol, isIndex, from, middle) + narrow(symbol, isIndex, middle.plusDays(1), to);
        }
    }

    private void recordFailure(String symbol, LocalDate from, LocalDate to, String reason) {
        log.error("[HISTORY_DAILY] {} {}..{} could not be pulled: {}", symbol, from, to, reason);
        synchronized (failures) {
            if (failures.size() < MAX_FAILURES_KEPT) {
                failures.add(new Failure(symbol, from, to, reason));
            }
        }
    }

    private List<DailyBarDto> fetch(String symbol, LocalDate from, LocalDate to) {
        if (barSource != null) {
            return barSource.fetch(symbol, from, to);
        }
        if (provider == null) {
            throw new IllegalStateException("Angel One provider is not available");
        }
        return executor != null
                ? executor.runAtLowPriority(() -> provider.fetchHistoricalBars(symbol, from, to))
                : provider.fetchHistoricalBars(symbol, from, to);
    }

    private long store(String symbol, boolean isIndex, LocalDate from, LocalDate to, List<DailyBarDto> bars) {
        if (bars == null || bars.isEmpty()) {
            return 0L;
        }
        Set<LocalDate> existing = new HashSet<>(repository.findTradeDates(symbol, "NSE", from, to));
        String pulledAt = timeProvider.nowDateTime().toString();
        List<HistoricalDailyCandle> rows = new ArrayList<>();
        for (DailyBarDto bar : bars) {
            if (!usable(bar, from, to) || !existing.add(bar.tradingDate())) {
                continue;
            }
            rows.add(HistoricalDailyCandle.builder()
                    .symbol(symbol)
                    .exchange("NSE")
                    .tradeDate(bar.tradingDate())
                    .openPrice(bar.open())
                    .highPrice(Math.max(bar.high(), Math.max(bar.open(), bar.close())))
                    .lowPrice(Math.min(bar.low(), Math.min(bar.open(), bar.close())))
                    .closePrice(bar.close())
                    .volume(bar.volume() == null || bar.volume() < 0L ? 0L : bar.volume())
                    .isIndex(isIndex)
                    .source(SOURCE)
                    .pulledAt(pulledAt)
                    .build());
        }
        if (!rows.isEmpty()) {
            repository.saveAll(rows);
        }
        return rows.size();
    }

    private static boolean usable(DailyBarDto bar, LocalDate from, LocalDate to) {
        if (bar == null || bar.tradingDate() == null || bar.tradingDate().isBefore(from) || bar.tradingDate().isAfter(to)) {
            return false;
        }
        return positive(bar.open()) && positive(bar.high()) && positive(bar.low()) && positive(bar.close());
    }

    private static boolean positive(Double value) {
        return value != null && !value.isNaN() && !value.isInfinite() && value > 0.0;
    }
}
