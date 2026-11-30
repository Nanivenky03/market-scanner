package com.trading.scanner.service.data;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.TimeProvider;
import com.trading.scanner.model.HistoricalDailyCandle;
import com.trading.scanner.repository.HistoricalDailyCandleRepository;
import com.trading.scanner.repository.StockPriceRepository;
import com.trading.scanner.repository.StockUniverseRepository;
import com.trading.scanner.service.provider.DailyBarDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Daily history pull: one call per symbol, insert-only, low-priority pause windows, failures narrowed by halving. */
class HistoricalDailyBackfillServiceTest {

    private static final LocalDate TO = LocalDate.of(2026, 11, 20);          // a Friday
    private static final LocalDate FROM = TO.minusDays(1825);

    private final List<HistoricalDailyCandle> stored = new ArrayList<>();
    private final List<String> calls = new ArrayList<>();
    private HistoricalDailyBackfillService service;
    private TimeProvider time;
    private TradingCalendar calendar;

    @BeforeEach
    void setUp() {
        HistoricalDailyCandleRepository repository = mock(HistoricalDailyCandleRepository.class);
        when(repository.findTradeDates(anyString(), anyString(), any(), any())).thenAnswer(inv -> stored.stream()
                .filter(c -> c.getSymbol().equals(inv.getArgument(0)))
                .map(HistoricalDailyCandle::getTradeDate).collect(Collectors.toList()));
        when(repository.findFirstTradeDate(anyString(), anyString())).thenAnswer(inv -> stored.stream()
                .filter(c -> c.getSymbol().equals(inv.getArgument(0)))
                .map(HistoricalDailyCandle::getTradeDate).min(LocalDate::compareTo).orElse(null));
        when(repository.findLastTradeDate(anyString(), anyString())).thenAnswer(inv -> stored.stream()
                .filter(c -> c.getSymbol().equals(inv.getArgument(0)))
                .map(HistoricalDailyCandle::getTradeDate).max(LocalDate::compareTo).orElse(null));
        when(repository.saveAll(any())).thenAnswer(inv -> {
            Iterable<HistoricalDailyCandle> rows = inv.getArgument(0);
            rows.forEach(stored::add);
            return List.of();
        });

        calendar = mock(TradingCalendar.class);
        when(calendar.isTradingDay(any())).thenReturn(true);
        when(calendar.previousTradingDay(TO)).thenReturn(TO.minusDays(1));
        time = mock(TimeProvider.class);
        when(time.today()).thenReturn(TO);
        when(time.nowDateTime()).thenReturn(TO.atTime(20, 0));      // outside the pause window

        service = new HistoricalDailyBackfillService(repository, mock(StockPriceRepository.class),
                mock(StockUniverseRepository.class), calendar, time);
        service.setSleeper(millis -> { });
    }

    private static DailyBarDto bar(String symbol, LocalDate date, double close) {
        return new DailyBarDto(symbol, date, close, close + 1, close - 1, close, null, 1000L, "TEST");
    }

    private static List<DailyBarDto> days(String symbol, LocalDate from, LocalDate to) {
        List<DailyBarDto> list = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            list.add(bar(symbol, d, 100.0));
        }
        return list;
    }

    @Test
    @DisplayName("GIVEN 3 symbols WHEN run THEN each is pulled in ONE call for the whole range and indices are flagged")
    void oneCallPerSymbolAndIndexFlag() {
        service.setBarSource((symbol, from, to) -> {
            calls.add(symbol + ":" + from + ".." + to);
            return days(symbol, to.minusDays(2), to);
        });

        service.run(List.of("RELIANCE", "NIFTY", "TCS"), Set.of("RELIANCE", "TCS"), FROM, TO);

        assertThat(calls).containsExactly(
                "RELIANCE:" + FROM + ".." + TO, "NIFTY:" + FROM + ".." + TO, "TCS:" + FROM + ".." + TO);
        assertThat(stored).hasSize(9);
        assertThat(stored).filteredOn(c -> c.getSymbol().equals("NIFTY")).allMatch(HistoricalDailyCandle::getIsIndex);
        assertThat(stored).filteredOn(c -> c.getSymbol().equals("TCS")).noneMatch(HistoricalDailyCandle::getIsIndex);
        assertThat(service.status().state()).isEqualTo(HistoricalDailyBackfillService.State.DONE);
        assertThat(stored).allMatch(c -> HistoricalDailyBackfillService.SOURCE.equals(c.getSource()) && c.getPulledAt() != null);
    }

    @Test
    @DisplayName("GIVEN rows already stored WHEN run again THEN existing dates are not duplicated or changed (insert-only)")
    void insertOnly() {
        service.setBarSource((symbol, from, to) -> days(symbol, TO.minusDays(3), TO.minusDays(1)));
        service.run(List.of("TCS"), Set.of("TCS"), FROM, TO);
        assertThat(stored).hasSize(3);
        stored.forEach(c -> c.setClosePrice(5.0));   // marker

        stored.clear();
        stored.add(HistoricalDailyCandle.builder().symbol("TCS").exchange("NSE").tradeDate(TO.minusDays(2))
                .openPrice(7.0).highPrice(8.0).lowPrice(6.0).closePrice(7.0).volume(1L).isIndex(false)
                .source("OLD").pulledAt("x").build());
        service.run(List.of("TCS"), Set.of("TCS"), FROM, TO);

        assertThat(stored).hasSize(3);
        assertThat(stored).filteredOn(c -> c.getTradeDate().equals(TO.minusDays(2)))
                .singleElement().extracting(HistoricalDailyCandle::getSource).isEqualTo("OLD");
    }

    @Test
    @DisplayName("GIVEN a symbol that already covers the range WHEN run THEN it is skipped without an API call")
    void completeSymbolsAreSkipped() {
        stored.add(HistoricalDailyCandle.builder().symbol("TCS").exchange("NSE").tradeDate(FROM.plusDays(2))
                .openPrice(1.0).highPrice(2.0).lowPrice(1.0).closePrice(1.0).volume(1L).isIndex(false).source("S").pulledAt("x").build());
        stored.add(HistoricalDailyCandle.builder().symbol("TCS").exchange("NSE").tradeDate(TO.minusDays(1))
                .openPrice(1.0).highPrice(2.0).lowPrice(1.0).closePrice(1.0).volume(1L).isIndex(false).source("S").pulledAt("x").build());
        service.setBarSource((symbol, from, to) -> {
            calls.add(symbol);
            return List.of();
        });

        service.run(List.of("TCS"), Set.of("TCS"), FROM, TO);

        assertThat(calls).isEmpty();
        assertThat(service.status().symbolsSkippedComplete()).isEqualTo(1);
    }

    @Test
    @DisplayName("GIVEN a symbol whose full-range call fails WHEN run THEN it goes to the END of the queue and is retried in 500-day slices")
    void failedSymbolGoesToTheEndAndIsRetriedInSlices() {
        service.setBarSource((symbol, from, to) -> {
            calls.add(symbol + ":" + from.until(to, java.time.temporal.ChronoUnit.DAYS));
            if (symbol.equals("BAD") && from.equals(FROM) && to.equals(TO)) {
                throw new IllegalStateException("simulated failure of the big call");
            }
            return days(symbol, to.minusDays(1), to);
        });

        service.run(List.of("BAD", "GOOD1", "GOOD2"), Set.of("BAD", "GOOD1", "GOOD2"), FROM, TO);

        // BAD fails first, GOOD1 and GOOD2 are done before BAD gets its second turn
        assertThat(calls.subList(0, 3)).containsExactly("BAD:1825", "GOOD1:1825", "GOOD2:1825");
        // second turn: 500-day slices (499 days between first and last day), 1825 days -> 4 slices
        assertThat(calls.subList(3, calls.size())).allMatch(c -> c.startsWith("BAD:")).hasSize(4);
        assertThat(calls.get(3)).isEqualTo("BAD:499");   // first slice: 500 days (499 between first and last day)
        assertThat(service.status().symbolsRetriedInSlices()).isEqualTo(1);
        assertThat(service.status().failures()).isEmpty();
        assertThat(stored).filteredOn(c -> c.getSymbol().equals("BAD")).hasSize(8);   // 2 days from each of 4 slices
    }

    @Test
    @DisplayName("GIVEN one bad day inside a slice WHEN retried THEN the slice is halved until that day is isolated and every other day is stored")
    void failingSliceIsNarrowedToTheBadDay() {
        LocalDate badDay = FROM.plusDays(700);
        service.setBarSource((symbol, from, to) -> {
            if (from.equals(FROM) && to.equals(TO)) {
                throw new IllegalStateException("big call fails");
            }
            if (!badDay.isBefore(from) && !badDay.isAfter(to)) {
                throw new IllegalStateException("range containing " + badDay + " fails");
            }
            return days(symbol, from, to);
        });

        service.run(List.of("X"), Set.of("X"), FROM, TO);

        List<HistoricalDailyBackfillService.Failure> failures = service.status().failures();
        assertThat(failures).hasSize(1);
        assertThat(failures.get(0).from()).isEqualTo(badDay);
        assertThat(failures.get(0).to()).isEqualTo(badDay);
        long expected = java.time.temporal.ChronoUnit.DAYS.between(FROM, TO) + 1 - 1;   // every day except the bad one
        assertThat(stored).hasSize((int) expected);
        assertThat(stored).noneMatch(c -> c.getTradeDate().equals(badDay));
    }

    @Test
    @DisplayName("GIVEN bars with a non-positive price, an out-of-range date or a missing date WHEN stored THEN only the valid ones are kept")
    void invalidBarsAreDropped() {
        service.setBarSource((symbol, from, to) -> List.of(
                bar(symbol, TO.minusDays(1), 100.0),
                bar(symbol, TO.minusDays(2), -3.0),
                bar(symbol, TO.plusDays(5), 100.0),
                bar(symbol, FROM.minusDays(1), 100.0),
                new DailyBarDto(symbol, null, 1.0, 2.0, 1.0, 1.0, null, 1L, "T"),
                new DailyBarDto(symbol, TO.minusDays(3), 100.0, 101.0, 99.0, 100.0, null, null, "T")));

        service.run(List.of("TCS"), Set.of("TCS"), FROM, TO);

        assertThat(stored).extracting(HistoricalDailyCandle::getTradeDate)
                .containsExactlyInAnyOrder(TO.minusDays(1), TO.minusDays(3));
        assertThat(stored).filteredOn(c -> c.getTradeDate().equals(TO.minusDays(3)))
                .singleElement().extracting(HistoricalDailyCandle::getVolume).isEqualTo(0L);
    }

    @Test
    @DisplayName("GIVEN a trading day WHEN the clock is inside 08:30-17:30 THEN the run pauses, resuming when the window ends")
    void pausesDuringMorningMarketAndEodHours() {
        LocalDateTime[] clock = { TO.atTime(10, 0) };
        when(time.nowDateTime()).thenAnswer(inv -> clock[0]);
        int[] sleeps = { 0 };
        service.setSleeper(millis -> {
            sleeps[0]++;
            if (sleeps[0] == 3) {
                clock[0] = TO.atTime(17, 31);
            }
        });
        service.setBarSource((symbol, from, to) -> {
            calls.add(symbol);
            return days(symbol, to.minusDays(1), to);
        });

        service.run(List.of("TCS"), Set.of("TCS"), FROM, TO);

        assertThat(sleeps[0]).isEqualTo(3);
        assertThat(calls).containsExactly("TCS");
        assertThat(service.isPaused()).isFalse();
    }

    @Test
    @DisplayName("GIVEN a weekend or holiday WHEN the clock is mid-day THEN the run is not paused")
    void notPausedOnANonTradingDay() {
        when(calendar.isTradingDay(any())).thenReturn(false);
        when(time.nowDateTime()).thenReturn(TO.atTime(11, 0));

        assertThat(service.isPaused()).isFalse();
    }

    @Test
    @DisplayName("GIVEN a stop request WHEN the run is working THEN it stops before the next symbol and keeps what is stored")
    void stopKeepsStoredRows() {
        service.setBarSource((symbol, from, to) -> {
            calls.add(symbol);
            if (symbol.equals("A")) {
                service.stop();
            }
            return days(symbol, to.minusDays(1), to);
        });

        service.run(List.of("A", "B", "C"), Set.of("A", "B", "C"), FROM, TO);

        assertThat(calls).containsExactly("A");
        assertThat(stored).hasSize(2);
        assertThat(service.status().state()).isEqualTo(HistoricalDailyBackfillService.State.STOPPED);
    }
}
