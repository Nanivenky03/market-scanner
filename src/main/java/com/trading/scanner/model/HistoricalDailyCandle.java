package com.trading.scanner.model;

import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;

/** One daily candle of the five-year backtest history (see migration V039). Volume is 0 for indices. */
@Entity
@Table(name = "historical_daily_candles",
        uniqueConstraints = @UniqueConstraint(columnNames = { "symbol", "exchange", "trade_date" }))
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class HistoricalDailyCandle {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Integer id;

    @Column(nullable = false)
    private String symbol;

    @Column(nullable = false)
    private String exchange;

    // The project-wide LocalDate converter stores text; this table uses a real DATE column.
    @Convert(disableConversion = true)
    @Column(name = "trade_date", nullable = false)
    private LocalDate tradeDate;

    @Column(name = "open_price", nullable = false)
    private Double openPrice;

    @Column(name = "high_price", nullable = false)
    private Double highPrice;

    @Column(name = "low_price", nullable = false)
    private Double lowPrice;

    @Column(name = "close_price", nullable = false)
    private Double closePrice;

    @Column(nullable = false)
    private Long volume;

    @Column(name = "is_index", nullable = false)
    private Boolean isIndex;

    @Column(nullable = false)
    private String source;

    @Column(name = "pulled_at", nullable = false)
    private String pulledAt;
}
