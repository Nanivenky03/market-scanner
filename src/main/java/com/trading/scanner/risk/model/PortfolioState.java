package com.trading.scanner.risk.model;

import com.trading.scanner.strategy.model.PositionSnapshot;

import java.time.LocalDate;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks intraday state and risk utilization for a specific portfolio mode
 * (PAPER or LIVE).
 */
public class PortfolioState {

    private final PortfolioMode mode;
    private LocalDate tradingDate;
    private double initialCapital;
    private double currentCapital;
    private double realizedPnl;
    private double accumulatedIncurredFriction;
    private int dailyTradeCount;

    private final Map<String, PositionSnapshot> openPositions = new ConcurrentHashMap<>();
    private final Set<String> tradedSymbolsToday = ConcurrentHashMap.newKeySet();
    private final Map<Integer, Integer> tradesCountByStrategy = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> lossCountByStrategy = new ConcurrentHashMap<>();

    public PortfolioState(PortfolioMode mode, double initialCapital, LocalDate tradingDate) {
        this.mode = mode;
        this.initialCapital = initialCapital;
        this.currentCapital = initialCapital;
        this.tradingDate = tradingDate;
        this.realizedPnl = 0.0;
        this.accumulatedIncurredFriction = 0.0;
        this.dailyTradeCount = 0;
    }

    /**
     * Calculates the total open downside risk across all currently open positions.
     * Side-aware:
     * - LONG: Sum(CurrentQuantity * max(0.0, EntryPrice - LiveTrailingStop))
     * - SHORT: Sum(CurrentQuantity * max(0.0, LiveTrailingStop - EntryPrice))
     * When trailing stop is moved to Entry (or locked into profit), risk drops to Rs. 0.0,
     * freeing up risk capacity.
     */
    public double calculateTotalOpenDownsideRisk() {
        return openPositions.values().stream()
                .mapToDouble(pos -> {
                    if (pos == null || pos.entryPrice() == null || pos.currentStopLoss() == null
                            || pos.currentQuantity() == null) {
                        return 0.0;
                    }
                    double entry = pos.entryPrice();
                    double sl = pos.currentStopLoss();
                    boolean isShort = isShortSide(pos.positionSide());
                    double downsidePerShare = isShort
                            ? Math.max(0.0, sl - entry)
                            : Math.max(0.0, entry - sl);
                    return pos.currentQuantity() * downsidePerShare;
                })
                .sum();
    }

    private static boolean isShortSide(String side) {
        return side != null && ("SHORT".equalsIgnoreCase(side) || "SELL".equalsIgnoreCase(side));
    }

    /**
     * Calculates total margin already committed by all active positions.
     * Formula: Sum((CurrentQuantity * EntryPrice) / LeverageFactor)
     */
    public double calculateTotalCommittedMargin(double leverageFactor) {
        double leverage = leverageFactor > 0.0 ? leverageFactor : 5.0;
        return calculateTotalCommittedMargin(symbol -> leverage);
    }

    /** Same, with each open position's own MIS multiple (they differ per stock). */
    public double calculateTotalCommittedMargin(java.util.function.ToDoubleFunction<String> leverageBySymbol) {
        return openPositions.entrySet().stream()
                .mapToDouble(entry -> {
                    PositionSnapshot pos = entry.getValue();
                    if (pos == null || pos.currentQuantity() == null || pos.entryPrice() == null) {
                        return 0.0;
                    }
                    double leverage = leverageBySymbol.applyAsDouble(entry.getKey());
                    return (pos.currentQuantity() * pos.entryPrice()) / (leverage > 0.0 ? leverage : 1.0);
                })
                .sum();
    }

    /**
     * Calculates total estimated exit friction (brokerage + statutory taxes)
     * reserved across all currently open positions.
     */
    public double calculateTotalReservedExitFriction() {
        return openPositions.values().stream()
                .mapToDouble(pos -> {
                    if (pos == null || pos.currentQuantity() == null || pos.entryPrice() == null) {
                        return 0.0;
                    }
                    return com.trading.scanner.risk.BrokerChargesCalculator.estimateExitCharges(
                            pos.currentQuantity(), pos.entryPrice(),
                            com.trading.scanner.risk.BrokerChargesCalculator.modelFor(mode));
                })
                .sum();
    }

    /**
     * Calculates remaining available margin for new positions.
     * Formula: max(0.0, CurrentCapital - CommittedMargin - ReservedExitFriction)
     */
    public double calculateAvailableMargin(double leverageFactor) {
        double committed = calculateTotalCommittedMargin(leverageFactor);
        double reservedExit = calculateTotalReservedExitFriction();
        return Math.max(0.0, this.currentCapital - committed - reservedExit);
    }

    public double calculateAvailableMargin(java.util.function.ToDoubleFunction<String> leverageBySymbol) {
        double committed = calculateTotalCommittedMargin(leverageBySymbol);
        double reservedExit = calculateTotalReservedExitFriction();
        return Math.max(0.0, this.currentCapital - committed - reservedExit);
    }

    public synchronized void recordPartialExit(double pnl) {
        this.realizedPnl += pnl;
        this.currentCapital = this.initialCapital + this.realizedPnl - this.accumulatedIncurredFriction;
    }

    public synchronized void recordFrictionIncurred(double friction) {
        if (friction > 0.0) {
            this.accumulatedIncurredFriction += friction;
            this.currentCapital = this.initialCapital + this.realizedPnl - this.accumulatedIncurredFriction;
        }
    }

    public synchronized void recordTradeExecuted(String symbol, PositionSnapshot position) {
        tradedSymbolsToday.add(symbol);
        dailyTradeCount++;
        openPositions.put(symbol, position);
        if (position != null && position.strategyId() != null) {
            tradesCountByStrategy.merge(position.strategyId(), 1, Integer::sum);
        }
    }

    /**
     * Unlocks a symbol if an order was rejected or cancelled before execution.
     */
    public synchronized void unlockSymbol(String symbol) {
        if (symbol != null) {
            tradedSymbolsToday.remove(symbol);
            PositionSnapshot pos = openPositions.get(symbol);
            if (pos != null && pos.strategyId() != null) {
                tradesCountByStrategy.computeIfPresent(pos.strategyId(), (k, v) -> v > 1 ? v - 1 : null);
            }
            if (!openPositions.containsKey(symbol) && dailyTradeCount > 0) {
                dailyTradeCount--;
            }
        }
    }

    public synchronized void updatePosition(PositionSnapshot updatedPosition) {
        if (openPositions.containsKey(updatedPosition.symbol())) {
            openPositions.put(updatedPosition.symbol(), updatedPosition);
        }
    }

    public synchronized void recordPositionClosed(String symbol, double pnl) {
        PositionSnapshot pos = openPositions.remove(symbol);
        if (pos != null && pos.strategyId() != null && pnl < 0.0) {
            lossCountByStrategy.merge(pos.strategyId(), 1, Integer::sum);
        }
        this.realizedPnl += pnl;
        this.currentCapital = this.initialCapital + this.realizedPnl - this.accumulatedIncurredFriction;
    }

    public int getTradeCountForStrategy(int strategyId) {
        return tradesCountByStrategy.getOrDefault(strategyId, 0);
    }

    public int getLossCountForStrategy(int strategyId) {
        return lossCountByStrategy.getOrDefault(strategyId, 0);
    }

    public synchronized void recordStrategyTradeCount(int strategyId, int count) {
        tradesCountByStrategy.put(strategyId, count);
    }

    public synchronized void recordStrategyLossCount(int strategyId, int count) {
        lossCountByStrategy.put(strategyId, count);
    }

    public boolean hasTradedSymbolToday(String symbol) {
        return tradedSymbolsToday.contains(symbol);
    }

    /**
     * Syncs capital with live broker RMS cash/net balance.
     */
    public synchronized void syncBrokerCapital(double liveBrokerCapital) {
        if (liveBrokerCapital > 0.0) {
            this.currentCapital = liveBrokerCapital;
            if (this.initialCapital <= 0.0) {
                this.initialCapital = liveBrokerCapital;
            }
        }
    }

    /**
     * Rehydrates state upon application restart or mid-day crash recovery.
     */
    public synchronized void rehydrate(java.util.List<PositionSnapshot> positions, Integer tradeCount, java.util.Set<String> symbols, Double liveCapital) {
        if (liveCapital != null && liveCapital > 0.0) {
            this.currentCapital = liveCapital;
            if (this.initialCapital <= 0.0) {
                this.initialCapital = liveCapital;
            }
        }
        if (tradeCount != null && tradeCount >= 0) {
            this.dailyTradeCount = tradeCount;
        }
        if (symbols != null) {
            this.tradedSymbolsToday.addAll(symbols);
        }
        if (positions != null) {
            for (PositionSnapshot pos : positions) {
                if (pos != null && pos.symbol() != null) {
                    this.openPositions.put(pos.symbol(), pos);
                    this.tradedSymbolsToday.add(pos.symbol());
                }
            }
        }
    }

    public synchronized void resetForNewDay(LocalDate newDate, double startingCapital) {
        this.tradingDate = newDate;
        this.initialCapital = startingCapital;
        this.currentCapital = startingCapital;
        this.realizedPnl = 0.0;
        this.accumulatedIncurredFriction = 0.0;
        this.dailyTradeCount = 0;
        this.openPositions.clear();
        this.tradedSymbolsToday.clear();
    }

    public PortfolioMode getMode() {
        return mode;
    }

    public LocalDate getTradingDate() {
        return tradingDate;
    }

    public double getInitialCapital() {
        return initialCapital;
    }

    public double getCurrentCapital() {
        return currentCapital;
    }

    public double getRealizedPnl() {
        return realizedPnl;
    }

    public double getAccumulatedIncurredFriction() {
        return accumulatedIncurredFriction;
    }

    public double getNetRealizedPnl() {
        return realizedPnl - accumulatedIncurredFriction;
    }

    public int getDailyTradeCount() {
        return dailyTradeCount;
    }

    public Map<String, PositionSnapshot> getOpenPositions() {
        return Collections.unmodifiableMap(openPositions);
    }

    public Set<String> getTradedSymbolsToday() {
        return Collections.unmodifiableSet(tradedSymbolsToday);
    }

    public synchronized PortfolioSnapshot getSnapshot(double leverageFactor) {
        double committed = calculateTotalCommittedMargin(leverageFactor);
        double openRisk = calculateTotalOpenDownsideRisk();
        double reservedExit = calculateTotalReservedExitFriction();
        double available = calculateAvailableMargin(leverageFactor);
        return new PortfolioSnapshot(
                this.mode,
                this.tradingDate,
                this.initialCapital,
                this.currentCapital,
                this.realizedPnl,
                this.accumulatedIncurredFriction,
                getNetRealizedPnl(),
                committed,
                openRisk,
                reservedExit,
                available,
                this.dailyTradeCount,
                Map.copyOf(this.openPositions),
                Set.copyOf(this.tradedSymbolsToday)
        );
    }
}
