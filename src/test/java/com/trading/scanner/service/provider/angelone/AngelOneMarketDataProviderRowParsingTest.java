package com.trading.scanner.service.provider.angelone;

import com.trading.scanner.model.InstrumentMaster;
import com.trading.scanner.model.MarketCandle;
import com.trading.scanner.service.provider.ProviderException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** R17: one bad minute must not reject the rest of a historical response. */
class AngelOneMarketDataProviderRowParsingTest {

    private static final LocalDate DAY = LocalDate.of(2026, 9, 7);

    private final AngelOneMarketDataProvider provider = new AngelOneMarketDataProvider(null, null, null, null);
    private final InstrumentMaster instrument = mock(InstrumentMaster.class);

    private static List<Object> row(String time, Object open, Object high, Object low, Object close, Object volume) {
        List<Object> row = new ArrayList<>();
        row.add(time);
        row.add(open);
        row.add(high);
        row.add(low);
        row.add(close);
        row.add(volume);
        return row;
    }

    private List<MarketCandle> parse(List<List<Object>> rows) {
        when(instrument.getExchange()).thenReturn("NSE");
        return provider.parseOneMinuteRows(rows, instrument, "HEGAM", DAY, DAY);
    }

    @Test
    @DisplayName("GIVEN good rows with one negative-volume row, one missing-field row and one short row WHEN parsed THEN only the good rows are kept")
    void badRowsAreSkippedAndTheRestKept() {
        List<List<Object>> rows = new ArrayList<>();
        rows.add(row("2026-09-07T09:15:00+05:30", 100.0, 101.0, 99.0, 100.5, 1000));
        rows.add(row("2026-09-07T09:16:00+05:30", 100.5, 101.0, 100.0, 100.8, -5));          // negative volume
        rows.add(row("2026-09-07T09:17:00+05:30", 100.8, 101.5, 100.5, 101.0, 700));
        rows.add(row("2026-09-07T09:18:00+05:30", null, 101.5, 100.5, 101.0, 700));          // missing open
        rows.add(new ArrayList<>(List.of("2026-09-07T09:19:00+05:30", 1.0)));                // short row
        rows.add(row("2026-09-07T09:20:00+05:30", 101.0, 102.0, 100.9, 101.9, 900));

        List<MarketCandle> candles = parse(rows);

        assertThat(candles).extracting(MarketCandle::getCandleTime).containsExactly(
                LocalDateTime.of(2026, 9, 7, 9, 15),
                LocalDateTime.of(2026, 9, 7, 9, 17),
                LocalDateTime.of(2026, 9, 7, 9, 20));
    }

    @Test
    @DisplayName("GIVEN a row outside the requested date and a duplicate minute WHEN parsed THEN both are skipped, the first copy of the duplicate is kept")
    void outOfRangeAndDuplicateRowsAreSkipped() {
        List<List<Object>> rows = new ArrayList<>();
        rows.add(row("2026-09-07T09:15:00+05:30", 100.0, 101.0, 99.0, 100.5, 1000));
        rows.add(row("2026-09-07T09:15:00+05:30", 200.0, 201.0, 199.0, 200.5, 2000));        // duplicate
        rows.add(row("2026-09-08T09:15:00+05:30", 100.0, 101.0, 99.0, 100.5, 1000));         // other day
        rows.add(row("2026-09-07T09:16:00+05:30", 100.5, 101.0, 100.0, 100.8, 500));

        List<MarketCandle> candles = parse(rows);

        assertThat(candles).hasSize(2);
        assertThat(candles.get(0).getOpenPrice()).isEqualTo(100.0);
    }

    @Test
    @DisplayName("GIVEN every row is bad WHEN parsed THEN it still fails (no valid candles; no-trade is never inferred)")
    void allBadRowsStillFail() {
        List<List<Object>> rows = new ArrayList<>();
        rows.add(row("2026-09-07T09:15:00+05:30", -1.0, 101.0, 99.0, 100.5, 1000));
        rows.add(row("2026-09-07T09:16:00+05:30", 100.0, 101.0, 99.0, 100.5, -9));

        assertThatThrownBy(() -> parse(rows))
                .isInstanceOf(ProviderException.class)
                .hasMessageContaining("no valid candles");
    }

    @Test
    @DisplayName("GIVEN a clean response WHEN parsed THEN every row is kept in time order")
    void cleanResponseIsUnchanged() {
        List<List<Object>> rows = new ArrayList<>();
        rows.add(row("2026-09-07T09:16:00+05:30", 100.5, 101.0, 100.0, 100.8, 500));
        rows.add(row("2026-09-07T09:15:00+05:30", 100.0, 101.0, 99.0, 100.5, 1000));

        List<MarketCandle> candles = parse(rows);

        assertThat(candles).extracting(MarketCandle::getCandleTime).containsExactly(
                LocalDateTime.of(2026, 9, 7, 9, 15), LocalDateTime.of(2026, 9, 7, 9, 16));
    }
}
