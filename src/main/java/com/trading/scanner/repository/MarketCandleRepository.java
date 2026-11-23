package com.trading.scanner.repository;

import com.trading.scanner.model.CandleTimeframe;
import com.trading.scanner.model.MarketCandle;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface MarketCandleRepository
                extends JpaRepository<MarketCandle, Integer> {

        Optional<MarketCandle> findBySymbolAndExchangeAndTimeframeAndCandleTime(
                        String symbol,
                        String exchange,
                        CandleTimeframe timeframe,
                        LocalDateTime candleTime);

        Optional<MarketCandle> findTopBySymbolAndExchangeAndTimeframeOrderByCandleTimeDesc(
                        String symbol,
                        String exchange,
                        CandleTimeframe timeframe);

        List<MarketCandle> findBySymbolAndExchangeAndTimeframeAndCandleTimeBetweenOrderByCandleTimeAsc(
                        String symbol,
                        String exchange,
                        CandleTimeframe timeframe,
                        LocalDateTime from,
                        LocalDateTime to);

        List<MarketCandle> findTop100BySymbolAndExchangeAndTimeframeAndCandleTimeLessThanEqualOrderByCandleTimeDesc(
                        String symbol,
                        String exchange,
                        CandleTimeframe timeframe,
                        LocalDateTime candleTime);

        long countBySymbolAndExchangeAndTimeframeAndCandleTimeBetween(
                        String symbol,
                        String exchange,
                        CandleTimeframe timeframe,
                        LocalDateTime from,
                        LocalDateTime to);

        long countByTimeframe(CandleTimeframe timeframe);

        @Query("select min(c.candleTime) from MarketCandle c where c.symbol = :symbol "
                        + "and c.timeframe = :timeframe and c.source <> :excludedSource")
        LocalDateTime findEarliestCandleTimeExcludingSource(
                        @Param("symbol") String symbol,
                        @Param("timeframe") CandleTimeframe timeframe,
                        @Param("excludedSource") String excludedSource);

        @Query("select distinct c.symbol from MarketCandle c where c.timeframe = :timeframe "
                        + "and c.candleTime >= :from and c.candleTime < :to")
        List<String> findDistinctSymbolsByTimeframeAndCandleTimeRange(
                        @Param("timeframe") CandleTimeframe timeframe,
                        @Param("from") LocalDateTime from,
                        @Param("to") LocalDateTime to);

        long countByTimeframeAndSource(
                        CandleTimeframe timeframe,
                        String source);

        long countByTimeframeAndCandleTime(
                        CandleTimeframe timeframe,
                        LocalDateTime candleTime);

        long deleteByTimeframeAndCandleTimeBefore(
                        CandleTimeframe timeframe,
                        LocalDateTime candleTime);

        /**
         * Deletes at most {@code limit} candles of one timeframe older than the cutoff, in its own transaction, so a
         * large purge is a series of short deletes instead of one huge one. candle_time is stored as ISO text.
         */
        @org.springframework.data.jpa.repository.Modifying
        @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
        @Query(nativeQuery = true, value = "delete from market_candles where id in ("
                        + "select id from market_candles where timeframe = :timeframe and candle_time < :cutoff limit :limit)")
        int deleteChunkByTimeframeAndCandleTimeBefore(
                        @Param("timeframe") String timeframe,
                        @Param("cutoff") String cutoff,
                        @Param("limit") int limit);

        long deleteByCandleTimeBetween(
                        LocalDateTime from,
                        LocalDateTime to);
}
