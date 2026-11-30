package com.trading.scanner.repository;

import com.trading.scanner.model.HistoricalDailyCandle;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;

@Repository
public interface HistoricalDailyCandleRepository extends JpaRepository<HistoricalDailyCandle, Integer> {

    @Query("select c.tradeDate from HistoricalDailyCandle c where c.symbol = :symbol and c.exchange = :exchange "
            + "and c.tradeDate between :from and :to")
    List<LocalDate> findTradeDates(@Param("symbol") String symbol, @Param("exchange") String exchange,
            @Param("from") LocalDate from, @Param("to") LocalDate to);

    @Query("select min(c.tradeDate) from HistoricalDailyCandle c where c.symbol = :symbol and c.exchange = :exchange")
    LocalDate findFirstTradeDate(@Param("symbol") String symbol, @Param("exchange") String exchange);

    @Query("select max(c.tradeDate) from HistoricalDailyCandle c where c.symbol = :symbol and c.exchange = :exchange")
    LocalDate findLastTradeDate(@Param("symbol") String symbol, @Param("exchange") String exchange);
}
