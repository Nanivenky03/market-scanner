package com.trading.scanner.swing.strategy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.scanner.swing.strategy.StrategyFacts.Held;
import com.trading.scanner.swing.strategy.StrategyFacts.Regime;
import com.trading.scanner.swing.strategy.StrategyFacts.Stock;
import com.trading.scanner.swing.strategy.SwingStrategy.Decision;
import com.trading.scanner.swing.strategy.SwingStrategy.Signal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Pure decision tests: no database, the facts are supplied by hand. */
class TrendMomentumStrategyTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 27);
    private final TrendMomentumStrategy strategy = new TrendMomentumStrategy();
    private JsonNode rules;
    private Regime regime;
    private final List<Stock> stocks = new ArrayList<>();
    private final List<Held> held = new ArrayList<>();
    private final Set<Long> review = new HashSet<>(), jumpers = new HashSet<>(), comingUp = new HashSet<>();
    private int[] rankAsked;
    private StrategyFacts facts;

    @BeforeEach
    void setUp() throws Exception {
        rules = new ObjectMapper().readTree("{\"vol_gate\":0.18,\"near_high\":0.90,\"min_avg_turnover\":20000000,\"max_universe_rank\":750,\"jump_guard\":0.40,\"jump_guard_days\":260,\"profit_trigger\":2.0,\"partial_fraction\":0.10,\"half_fraction\":0.50,\"max_candidates\":30}");
        regime = new Regime(0.14, 110.0, 100.0);
        facts = new StrategyFacts(null) {
            @Override public Regime regime(LocalDate date) { return regime; }
            @Override public List<Stock> universe(LocalDate date, int minRank, int maxRank) { rankAsked = new int[]{minRank, maxRank}; return stocks; }
            @Override public Set<Long> securitiesWithActionsComingUp(LocalDate date, int days) { return comingUp; }
            @Override public boolean hadBigJump(long securityId, LocalDate date, double threshold, int tradingDays) { return jumpers.contains(securityId); }
            @Override public List<Held> positions(long portfolioId, LocalDate date) { return held; }
            @Override public Set<Long> securitiesUnderReview() { return review; }
        };
    }

    /** A stock that passes everything: close 100 above sma50 90 above sma200 70, near its high. */
    private static Stock good(long id, double momentum) {
        return new Stock(id, "S" + id, 100, 90.0, 85.0, 70.0, 105.0, momentum, 5e7, 10);
    }

    private Decision decide() { return strategy.decide(facts, DAY, 1, rules); }

    private List<Long> entryIds(Decision d) { return d.signals().stream().filter(s -> s.type().equals("ENTRY")).map(Signal::securityId).toList(); }

    private static Held held(long id, double avg, double close, double raw, Double sma50, Double sma100, Double sma200, String state) {
        return new Held(id * 10, id, "H" + id, 100, avg, state, close, raw, sma50, sma100, sma200);
    }

    // ---------------------------------------------------------------- entries

    @Test
    void theUniverseAskedForIsRanks101To750AsTheRulesSayAndAllRanksWhenTheyAreSilent() throws Exception {
        rules = new ObjectMapper().readTree("{\"min_universe_rank\":101,\"max_universe_rank\":750,\"vol_gate\":0.18,\"near_high\":0.90,\"min_avg_turnover\":20000000,\"jump_guard\":0.40,\"jump_guard_days\":260,\"profit_trigger\":2.0,\"partial_fraction\":0.10,\"half_fraction\":0.50,\"max_candidates\":30,\"pending_action_days\":10}");
        decide();
        assertArrayEquals(new int[]{101, 750}, rankAsked);
        rules = new ObjectMapper().readTree("{\"vol_gate\":0.18}");
        decide();
        assertArrayEquals(new int[]{1, 750}, rankAsked);
    }

    @Test
    void aStockWithADemergerMergerOrRightsIssueComingUpIsNotBoughtButAHeldOneIsStillJudgedForExit() {
        stocks.add(good(1, 0.5)); stocks.add(good(2, 0.4));
        comingUp.add(1L);
        assertEquals(List.of(2L), entryIds(decide()));
        held.add(held(1, 100, 60, 60, 90.0, 85.0, 70.0, null));      // the held stock is below its 200-day average
        assertTrue(decide().signals().stream().anyMatch(s -> s.type().equals("EXIT") && s.securityId() == 1), "the exit is not held back by the coming event");
    }

    @Test
    void passingStocksAreRankedByMomentumBestFirst() {
        stocks.add(good(1, 0.30)); stocks.add(good(2, 0.80)); stocks.add(good(3, 0.50));
        var d = decide();
        assertEquals(List.of(2L, 3L, 1L), entryIds(d));
        assertEquals(List.of(1, 2, 3), d.signals().stream().map(Signal::rank).toList());
        assertEquals(true, d.gates().get("new_purchases_allowed"));
        assertEquals("TREND_UP_RANKED_BY_MOMENTUM", d.signals().get(0).reason());
        assertEquals(100.0, d.signals().get(0).closePrice());
    }

    @Test
    void everyEntryConditionMustHold() {
        stocks.add(new Stock(1, "BELOW200", 60, 90.0, 85.0, 70.0, 105.0, 0.5, 5e7, 10));       // close under SMA200
        stocks.add(new Stock(2, "WEAKTREND", 100, 65.0, 60.0, 70.0, 105.0, 0.5, 5e7, 10));     // SMA50 under SMA200
        stocks.add(new Stock(3, "UNDER50", 85, 90.0, 85.0, 70.0, 105.0, 0.5, 5e7, 10));        // close under SMA50
        stocks.add(new Stock(4, "FARFROMHIGH", 100, 90.0, 85.0, 70.0, 120.0, 0.5, 5e7, 10));   // more than 10% below the high
        stocks.add(new Stock(5, "NOMOMENTUM", 100, 90.0, 85.0, 70.0, 105.0, null, 5e7, 10));
        stocks.add(new Stock(6, "NOSMA200", 100, 90.0, 85.0, null, 105.0, 0.5, 5e7, 10));
        stocks.add(new Stock(7, "NOSMA50", 100, null, 85.0, 70.0, 105.0, 0.5, 5e7, 10));
        stocks.add(new Stock(8, "NOHIGH", 100, 90.0, 85.0, 70.0, null, 0.5, 5e7, 10));
        stocks.add(new Stock(9, "NOTURNOVER", 100, 90.0, 85.0, 70.0, 105.0, 0.5, null, 10));
        stocks.add(new Stock(10, "THIN", 100, 90.0, 85.0, 70.0, 105.0, 0.5, 1.9e7, 10));       // below Rs 2 crore
        stocks.add(good(11, 0.1));
        assertEquals(List.of(11L), entryIds(decide()));
    }

    @Test
    void exactlyNinetyPercentOfTheHighStillQualifies() {
        stocks.add(new Stock(1, "EDGE", 99, 90.0, 85.0, 70.0, 110.0, 0.4, 5e7, 10));
        assertEquals(List.of(1L), entryIds(decide()));
    }

    @Test
    void heldStocksStocksUnderReviewAndRecentJumpersAreNotBought() {
        stocks.add(good(1, 0.9)); stocks.add(good(2, 0.8)); stocks.add(good(3, 0.7)); stocks.add(good(4, 0.6));
        held.add(held(1, 50, 100, 100, 90.0, 85.0, 70.0, "{}"));
        review.add(2L);
        jumpers.add(3L);
        assertEquals(List.of(4L), entryIds(decide()));
    }

    @Test
    void candidatesAreCappedAtTheConfiguredNumber() throws Exception {
        rules = new ObjectMapper().readTree("{\"max_candidates\":2}");
        for (long i = 1; i <= 5; i++) stocks.add(good(i, i / 10.0));
        assertEquals(List.of(5L, 4L), entryIds(decide()));
    }

    @Test
    void aClosedGateStopsNewPurchasesButNotExits() {
        stocks.add(good(1, 0.5));
        held.add(held(7, 100, 60, 60, 90.0, 85.0, 70.0, "{}"));                // below its SMA200: must still be sold
        for (Regime closed : new Regime[]{new Regime(0.20, 110.0, 100.0), new Regime(0.14, 95.0, 100.0), new Regime(null, 110.0, 100.0), new Regime(0.14, null, 100.0), new Regime(0.14, 110.0, null), new Regime(0.18, 110.0, 100.0)}) {
            regime = closed;
            var d = decide();
            assertTrue(entryIds(d).isEmpty(), closed.toString());
            assertEquals(false, d.gates().get("new_purchases_allowed"));
            assertEquals(1, d.signals().stream().filter(s -> s.type().equals("EXIT")).count());
        }
    }

    // ---------------------------------------------------------------- exits (S9)

    @Test
    void aCloseBelowTheTwoHundredDayAverageSellsEverything() {
        held.add(held(1, 100, 69, 69, 90.0, 85.0, 70.0, "{}"));
        var s = decide().signals();
        assertEquals(1, s.size());
        assertEquals("EXIT", s.get(0).type());
        assertEquals("CLOSE_BELOW_SMA200", s.get(0).reason());
        assertEquals(1.0, s.get(0).exitFraction());
    }

    @Test
    void aHealthyPositionProducesNoSignalButItsHighestCloseIsRemembered() {
        held.add(held(1, 100, 150, 150, 90.0, 85.0, 70.0, "{\"highest_close\":180}"));
        var d = decide();
        assertTrue(d.signals().isEmpty());
        assertEquals("{\"highest_close\":180.0}", d.positionStates().get(0).state(), "the old highest close stays when it is higher");
        held.clear();
        held.add(held(1, 100, 150, 150, 90.0, 85.0, 70.0, "{\"highest_close\":120}"));
        assertEquals("{\"highest_close\":150.0}", decide().positionStates().get(0).state());
        held.clear();
        held.add(held(1, 100, 150, 150, 90.0, 85.0, 70.0, null));
        assertEquals("{\"highest_close\":150.0}", decide().positionStates().get(0).state(), "a new position starts from today's close");
    }

    @Test
    void afterTheBigProfitACloseBelowTheHundredDayAverageSellsEverything() {
        held.add(held(1, 100, 290, 290, 310.0, 300.0, 200.0, "{\"highest_close\":420}"));     // best close +320%, now under SMA100
        var s = decide().signals();
        assertEquals("EXIT", s.get(0).type());
        assertEquals("CLOSE_BELOW_SMA100_AFTER_PROFIT", s.get(0).reason());
    }

    @Test
    void theHundredDayExitDoesNotApplyBeforeTheBigProfit() {
        held.add(held(1, 100, 290, 290, 310.0, 300.0, 200.0, "{\"highest_close\":250}"));     // best close only +150%
        assertTrue(decide().signals().stream().noneMatch(s -> s.type().equals("EXIT")));
    }

    @Test
    void tenPercentIsSoldTheFirstTimeTheGainReachesThreeTimes() {
        held.add(held(1, 100, 305, 305, 250.0, 240.0, 150.0, "{}"));
        var s = decide().signals();
        assertEquals(1, s.size());
        assertEquals("PARTIAL_EXIT", s.get(0).type());
        assertEquals("PROFIT_TARGET_REACHED", s.get(0).reason());
        assertEquals(0.10, s.get(0).exitFraction());
        assertEquals("{\"done_partial\":true}", s.get(0).stageUpdate());
        held.clear();
        held.add(held(1, 100, 305, 305, 250.0, 240.0, 150.0, "{\"done_partial\":true}"));
        assertTrue(decide().signals().isEmpty(), "only once");
    }

    @Test
    void thereIsNoSecondPartialSaleAfterTheBigProfitOnlyTheTenPercentAndTheFullExits() {
        // the best close was 400 (gain 300%); the close fell under the 50-day average but is above the 100-day and 200-day averages
        held.add(held(1, 100, 280, 280, 290.0, 250.0, 150.0, "{\"highest_close\":400,\"done_partial\":true}"));
        assertTrue(decide().signals().isEmpty(), "no half sale any more: the holding runs on until a full exit");
        held.clear();
        held.add(held(1, 100, 305, 305, 310.0, 250.0, 150.0, "{}"));       // gain +205% and under SMA50: only the 10% sale
        var s = decide().signals();
        assertEquals(1, s.size());
        assertEquals(0.10, s.get(0).exitFraction());
        held.clear();
        held.add(held(1, 100, 240, 240, 290.0, 250.0, 150.0, "{\"highest_close\":400,\"done_partial\":true}"));   // under the 100-day average after the big profit: full exit
        var full = decide().signals();
        assertEquals(1, full.size());
        assertEquals("EXIT", full.get(0).type());
        assertEquals("CLOSE_BELOW_SMA100_AFTER_PROFIT", full.get(0).reason());
    }

    @Test
    void aFullExitReplacesTheTenPercentSaleOnTheSameDay() {
        held.add(held(1, 100, 100, 100, 310.0, 250.0, 150.0, "{\"highest_close\":400}"));   // under the 200-day average (150)
        var full = decide().signals();
        assertEquals(1, full.size());
        assertEquals("EXIT", full.get(0).type());
    }

    @Test
    void missingAveragesNeverCreateExitSignals() {
        held.add(held(1, 100, 10, 10, null, null, null, "{}"));
        assertTrue(decide().signals().isEmpty());
    }

    @Test
    void aStockWithAnOpenReviewIsNeitherSoldNorTracked() {
        held.add(held(1, 100, 10, 10, 90.0, 85.0, 70.0, "{}"));
        review.add(1L);
        var d = decide();
        assertTrue(d.signals().isEmpty());
        assertTrue(d.positionStates().isEmpty());
    }

    @Test
    void badStateJsonStopsTheRunLoudly() {
        held.add(held(1, 100, 100, 100, 90.0, 85.0, 70.0, "{not json"));
        assertThrows(IllegalStateException.class, this::decide);
    }

    @Test
    void theKeyMatchesTheSeededStrategy() {
        assertEquals("TREND_MOMENTUM", strategy.key());
    }
}
