package com.trading.scanner.swing.strategy;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * A swing strategy is decision logic only: it reads the shared facts (prices, indicators, market regime, universe, positions) for a business
 * date and returns what to do at the next trading day. It fetches nothing itself, writes nothing and sizes nothing (the order engine does).
 * A new strategy is one more class with its own key plus a row in strategy_config.
 */
public interface SwingStrategy {

    /** Matches strategy_config.implementation_key. */
    String key();

    /** What to do: signals for tomorrow, state to keep on positions now, and the market gates as they stood. */
    record Decision(List<Signal> signals, List<PositionState> positionStates, Map<String, Object> gates) {}

    /** type is ENTRY, EXIT or PARTIAL_EXIT. rank orders entries (1 first). stageUpdate is JSON merged into the position when the signal executes. */
    record Signal(long securityId, String type, String reason, Integer rank, Double exitFraction, Double closePrice, String stageUpdate) {}

    /** JSON merged into the position's state straight away (for example the highest close seen so far). */
    record PositionState(long positionId, String state) {}

    Decision decide(StrategyFacts facts, LocalDate date, long portfolioId, JsonNode rules);
}
