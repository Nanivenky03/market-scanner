package com.trading.scanner.swing.strategy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Strategy 1 (S1 trend-up entry with the S9 exit), exactly as in STRATEGY_1_S1_S9.md.
 * Gates (new purchases only): Nifty 20-day volatility below 18% and the small-stock index above its 50-day average.
 * Entry: close above SMA200, SMA50 above SMA200, close above SMA50, close within 10% of the highest high of the prior 252 sessions, 126-day
 * momentum available; turnover ranks 101 to 750 (the 100 most traded stocks lost money in every test) with a 60-day average turnover of at least Rs 2 crore;
 * not a stock whose demerger, merger, capital reduction or rights issue goes ex within 10 days; no one-day move above 40% in the last 260
 * sessions; ranked by 126-day momentum.
 * Exit: close below SMA200 sells everything; once the best close has been +200% above the cost, a close below SMA100 sells everything, a close
 * below SMA50 sells half of what is left (once), and 10% is sold the first time the gain itself reaches +200%.
 * A stock with an open corporate-action review is neither bought nor sold: its prices cannot be trusted until a person decides.
 */
@Component
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class TrendMomentumStrategy implements SwingStrategy {

    public static final String KEY = "TREND_MOMENTUM";
    private final ObjectMapper json = new ObjectMapper();

    @Override
    public String key() { return KEY; }

    @Override
    public Decision decide(StrategyFacts facts, LocalDate date, long portfolioId, JsonNode rules) {
        Set<Long> underReview = facts.securitiesUnderReview();
        List<Signal> signals = new ArrayList<>();
        List<PositionState> states = new ArrayList<>();
        Set<Long> held = new HashSet<>();

        for (StrategyFacts.Held h : facts.positions(portfolioId, date)) {
            held.add(h.securityId());
            if (underReview.contains(h.securityId())) continue;
            exitDecision(h, rules, signals, states);
        }

        var regime = facts.regime(date);
        boolean volOk = regime.niftyVolatility20() != null && regime.niftyVolatility20() < rules.path("vol_gate").asDouble(0.18);
        boolean indexOk = regime.smallIndex() != null && regime.smallIndexSma50() != null && regime.smallIndex() > regime.smallIndexSma50();
        Map<String, Object> gates = new LinkedHashMap<>();
        gates.put("nifty_volatility_20", regime.niftyVolatility20());
        gates.put("volatility_gate_open", volOk);
        gates.put("small_index", regime.smallIndex());
        gates.put("small_index_sma_50", regime.smallIndexSma50());
        gates.put("small_index_gate_open", indexOk);
        gates.put("new_purchases_allowed", volOk && indexOk);
        if (volOk && indexOk) entries(facts, date, rules, held, underReview, signals);
        return new Decision(signals, states, gates);
    }

    private void entries(StrategyFacts facts, LocalDate date, JsonNode rules, Set<Long> held, Set<Long> underReview, List<Signal> signals) {
        double nearHigh = rules.path("near_high").asDouble(0.90), minTurnover = rules.path("min_avg_turnover").asDouble(2e7);
        List<StrategyFacts.Stock> passing = new ArrayList<>();
        Set<Long> comingUp = facts.securitiesWithActionsComingUp(date, rules.path("pending_action_days").asInt(10));
        for (StrategyFacts.Stock s : facts.universe(date, rules.path("min_universe_rank").asInt(1), rules.path("max_universe_rank").asInt(750))) {
            if (held.contains(s.securityId()) || underReview.contains(s.securityId()) || comingUp.contains(s.securityId())) continue;
            if (s.sma200() == null || s.sma50() == null || s.high252() == null || s.momentum126() == null || s.avgTurnover60() == null) continue;
            if (!(s.close() > s.sma200() && s.sma50() > s.sma200() && s.close() > s.sma50() && s.close() >= nearHigh * s.high252())) continue;
            if (s.avgTurnover60() < minTurnover) continue;
            passing.add(s);
        }
        passing.sort(Comparator.comparingDouble(StrategyFacts.Stock::momentum126).reversed());
        int rank = 0, max = rules.path("max_candidates").asInt(30);
        for (StrategyFacts.Stock s : passing) {
            if (rank >= max) break;
            if (facts.hadBigJump(s.securityId(), date, rules.path("jump_guard").asDouble(0.40), rules.path("jump_guard_days").asInt(260))) continue;
            signals.add(new Signal(s.securityId(), "ENTRY", "TREND_UP_RANKED_BY_MOMENTUM", ++rank, null, s.close(), null));
        }
    }

    private void exitDecision(StrategyFacts.Held h, JsonNode rules, List<Signal> signals, List<PositionState> states) {
        JsonNode state = parse(h.stageState());
        double trigger = rules.path("profit_trigger").asDouble(2.0);
        double highest = Math.max(state.path("highest_close").asDouble(h.closeRaw()), h.closeRaw());
        states.add(new PositionState(h.positionId(), "{\"highest_close\":" + highest + "}"));
        double gain = h.closeRaw() / h.averageCost() - 1, bestGain = highest / h.averageCost() - 1;
        boolean below200 = h.sma200() != null && h.close() < h.sma200();
        boolean trailBroken = bestGain >= trigger && h.sma100() != null && h.close() < h.sma100();
        if (below200 || trailBroken) {
            signals.add(new Signal(h.securityId(), "EXIT", below200 ? "CLOSE_BELOW_SMA200" : "CLOSE_BELOW_SMA100_AFTER_PROFIT", null, 1.0, h.close(), null));
            return;
        }
        if (!state.path("done_partial").asBoolean(false) && gain >= trigger) {
            signals.add(new Signal(h.securityId(), "PARTIAL_EXIT", "PROFIT_TARGET_REACHED", null, rules.path("partial_fraction").asDouble(0.10), h.close(), "{\"done_partial\":true}"));
        }
    }

    private JsonNode parse(String text) {
        try {
            return text == null ? json.createObjectNode() : json.readTree(text);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("position state is not valid JSON: " + text, e);
        }
    }

}
