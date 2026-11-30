package com.trading.scanner.swing.broker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class OrderExecutorTest {

    /** A broker that answers from a script, one answer per placed order, and remembers what it was asked. */
    static final class Scripted implements Broker {
        final Deque<Result> answers = new ArrayDeque<>();
        final List<Request> asked = new ArrayList<>();
        Scripted then(Result r) { answers.add(r); return this; }
        @Override public Result place(Request r) { asked.add(r); return answers.isEmpty() ? Result.of("X", List.of()) : answers.poll(); }
    }

    private final List<Long> pauses = new ArrayList<>();
    private OrderExecutor executor;

    @BeforeEach
    void setUp() {
        executor = new OrderExecutor(new OrderExecutor.Policy(0.01, 0.003, 6, 3, 10), pauses::add);
    }

    private static Broker.Request buy(long qty) { return new Broker.Request("R", 1, "ABC", "BUY", qty, null, 100.0, false); }
    private static Broker.Request sell(long qty) { return new Broker.Request("R", 1, "ABC", "SELL", qty, null, 100.0, false); }
    private static Broker.Result fill(long qty, double price) { return Broker.Result.of("B1", List.of(new Broker.Fill(qty, price, "T1"))); }

    @Test
    void aFullFillIsDoneInOneAttemptAndABuyIsALimitOrderInsideTheCap() {
        var broker = new Scripted().then(fill(10, 100.4));
        var out = executor.run(broker, buy(10), null, () -> false);
        assertEquals("FILLED", out.status());
        assertEquals(10, out.filled());
        assertEquals(1, out.attempts());
        assertEquals(101.0, broker.asked.get(0).limitPrice(), 1e-9, "100 plus the 1% chase cap");
        assertTrue(pauses.isEmpty());
        assertEquals(100.4, out.averagePrice(), 1e-9);
    }

    @Test
    void anExplicitLimitOfTheOwnerIsKeptForABuyAndForASale() {
        var broker = new Scripted().then(fill(10, 99.9));
        executor.run(broker, new Broker.Request("R", 1, "ABC", "BUY", 10, 99.5, 100.0, false), null, () -> false);
        assertEquals(99.5, broker.asked.get(0).limitPrice(), 1e-9, "not the plan plus the cap: the owner said 99.5");
        var sale = new Scripted().then(fill(10, 101.0));
        executor.run(sale, new Broker.Request("R", 1, "ABC", "SELL", 10, 101.0, 100.0, false), null, () -> false);
        assertEquals(101.0, sale.asked.get(0).limitPrice(), 1e-9, "a sale with a limit is not a market order");
    }

    @Test
    void aSaleIsAMarketOrder() {
        var broker = new Scripted().then(fill(5, 99.0));
        executor.run(broker, sell(5), null, () -> false);
        assertNull(broker.asked.get(0).limitPrice());
    }

    @Test
    void aPartialFillIsCompletedWithTheRestInsideTheSameCapAndTheAveragePriceIsTheWeightedOne() {
        var broker = new Scripted().then(fill(4, 100.0)).then(fill(6, 100.5));
        var out = executor.run(broker, buy(10), null, () -> false);
        assertEquals("FILLED", out.status());
        assertEquals(2, out.attempts());
        assertEquals(1, pauses.size());
        assertEquals(6, broker.asked.get(1).quantity(), "only the rest is sent again");
        assertEquals(101.0, broker.asked.get(1).limitPrice(), 1e-9, "the cap of the whole order does not move");
        assertEquals((4 * 100.0 + 6 * 100.5) / 10, out.averagePrice(), 1e-9);
        assertEquals(2, out.fills().size());
    }

    @Test
    void anOrderThatDoesNotFillByTheEndOfTheWindowIsGivenUpAndNothingIsClaimed() {
        int[] checks = {0};
        var broker = new Scripted();
        var out = executor.run(broker, buy(10), null, () -> ++checks[0] > 3);
        assertEquals("CANCELLED", out.status());
        assertEquals(0, out.filled());
        assertEquals(3, out.attempts());
        assertEquals("the window ended", out.note());
    }

    @Test
    void aPartiallyFilledOrderWhoseWindowEndsIsPartial() {
        int[] checks = {0};
        var broker = new Scripted().then(fill(3, 100.0));
        var out = executor.run(broker, buy(10), null, () -> ++checks[0] > 1);
        assertEquals("PARTIAL", out.status());
        assertEquals(3, out.filled());
    }

    @Test
    void theAttemptsAreLimited() {
        var broker = new Scripted();
        var out = executor.run(broker, buy(10), null, () -> false);
        assertEquals(6, out.attempts());
        assertEquals("CANCELLED", out.status());
        assertEquals("attempts used up", out.note());
    }

    @Test
    void aTransientRefusalIsRetriedAndTheSameOrderGoesAgain() {
        var broker = new Scripted().then(Broker.Result.rejected(null, "NOT_CONNECTED", "Kotak API is not connected")).then(fill(10, 100.0));
        var out = executor.run(broker, buy(10), null, () -> false);
        assertEquals("FILLED", out.status());
        assertEquals(10, broker.asked.get(1).quantity());
        assertNull(out.rejectCode(), "the refusal was overcome");
    }

    @Test
    void threeRefusalsGiveUpAndTheOrderIsRejected() {
        var broker = new Scripted().then(Broker.Result.rejected(null, "X1", "timeout")).then(Broker.Result.rejected(null, "X1", "timeout")).then(Broker.Result.rejected(null, "X1", "timeout"));
        var out = executor.run(broker, buy(10), null, () -> false);
        assertEquals("REJECTED", out.status());
        assertEquals("X1", out.rejectCode());
        assertTrue(out.note().startsWith("refused 3 times"));
    }

    @Test
    void notEnoughMoneyReducesTheQuantityByATenthAndTriesAgain() {
        var broker = new Scripted().then(Broker.Result.rejected(null, "RMS", "Insufficient funds")).then(fill(90, 100.0));
        var out = executor.run(broker, buy(100), null, () -> false);
        assertEquals("FILLED", out.status());
        assertEquals(90, broker.asked.get(1).quantity());
        assertEquals(90, out.filled());
    }

    @Test
    void aQuantityOrPermissionRefusalEndsTheOrderAtOnce() {
        var broker = new Scripted().then(Broker.Result.rejected(null, "Q1", "quantity exceeds freeze limit"));
        var out = executor.run(broker, buy(100), null, () -> false);
        assertEquals("REJECTED", out.status());
        assertEquals(1, broker.asked.size());
        var blocked = new Scripted().then(Broker.Result.rejected(null, "B1", "security is suspended"));
        assertEquals("REJECTED", executor.run(blocked, buy(10), null, () -> false).status());
        assertEquals(1, blocked.asked.size());
    }

    @Test
    void anOrderWhoseStateIsUnknownIsNeverSentAgain() {
        var broker = new Scripted().then(Broker.Result.rejected("K9", "STATUS_UNKNOWN", "the state of order K9 could not be read"));
        var out = executor.run(broker, buy(10), null, () -> false);
        assertEquals("REJECTED", out.status());
        assertEquals(1, broker.asked.size(), "a second order could double the position");
    }

    @Test
    void aRefusalNobodyRecognisesGetsOneMoreTry() {
        var broker = new Scripted().then(Broker.Result.rejected(null, "ZZ", "weird")).then(Broker.Result.rejected(null, "ZZ", "weird"));
        var out = executor.run(broker, buy(10), null, () -> false);
        assertEquals("REJECTED", out.status());
        assertEquals(2, broker.asked.size());
    }

    @Test
    void aPriceRefusalWorksTheLimitOutAgainFromAFreshQuoteButNeverAboveTheCap() {
        QuoteSource quotes = new QuoteSource() {
            @Override public Map<String, Quote> quotes(Collection<String> symbols) { return Map.of("ABC", new Quote(100.2, 100, 101, 99, 100, List.of(), List.of(), null, null)); }
        };
        var broker = new Scripted().then(Broker.Result.rejected(null, "P1", "price outside the band")).then(fill(10, 100.3));
        var out = executor.run(broker, buy(10), quotes, () -> false);
        assertEquals("FILLED", out.status());
        assertEquals(101.0, broker.asked.get(1).limitPrice(), 1e-9, "a fresh quote of 100.2 plus 1% is 101.2, but the cap of the whole order is 101.0");
    }

    @Test
    void anEtfBuyUsesTheSmallerCap() {
        var broker = new Scripted().then(fill(5, 1000.0));
        executor.run(broker, new Broker.Request("E", 2, "LIQUIDBEES", "BUY", 5, null, 1000.0, true), null, () -> false);
        assertEquals(1003.0, broker.asked.get(0).limitPrice(), 1e-9);
        assertEquals(0.003, executor.cap(true));
        assertEquals(0.01, executor.cap(false));
        assertEquals(6, executor.policy().maxAttempts());
    }

    @Test
    void theHistoricalExecutorTriesOnceWithNoCap() {
        var broker = new Scripted().then(fill(10, 100.0));
        var out = OrderExecutor.historical().run(broker, buy(10), null, () -> false);
        assertEquals(100.0, broker.asked.get(0).limitPrice(), 1e-9);
        assertEquals("FILLED", out.status());
        var again = OrderExecutor.historical().run(new Scripted(), buy(10), null, () -> false);
        assertEquals("CANCELLED", again.status());
        assertEquals(1, again.attempts());
    }
}
