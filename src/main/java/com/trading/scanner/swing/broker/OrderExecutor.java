package com.trading.scanner.swing.broker;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Sends ONE order through a broker and keeps at it, synchronously, until it is done or the stage window ends. The same rules serve paper and real money:
 * <ul>
 * <li>a buy is a limit order at the planned price plus a chase cap (never worse than that for the whole order); a sale is a market order;</li>
 * <li>a partial fill: the rest is sent again, after a short pause, still inside the same cap;</li>
 * <li>nothing filled: wait and try again until the window ends or the attempts are used;</li>
 * <li>a refusal is read by {@link RejectPolicy}: transient is retried, no money reduces the quantity, a price problem is retried, a quantity or permission problem ends the order.</li>
 * </ul>
 * The next order of the stage is never started before this one is finished, so the broker sees one order at a time.
 */
public final class OrderExecutor {

    /** chase caps are fractions (0.01 = the limit is 1% above the plan); pause is the wait between two tries. */
    public record Policy(double buyChaseCap, double etfChaseCap, int maxAttempts, int maxRefusals, long pauseMillis) {
        public static Policy live() { return new Policy(0.01, 0.003, 40, 3, 15_000); }
        /** No limit chasing, one try: for the replay, where the broker fills everything at once. */
        public static Policy historical() { return new Policy(0, 0, 1, 1, 0); }
    }

    public interface Pause { void sleep(long millis); }

    /** status is FILLED, PARTIAL, REJECTED (refused and given up) or CANCELLED (nothing filled and no refusal). */
    public record Outcome(long filled, List<Broker.Fill> fills, String status, String brokerRef, Double lastLimit, int attempts, String rejectCode, String note) {
        public double gross() { return fills.stream().mapToDouble(f -> f.quantity() * f.price()).sum(); }
        public double averagePrice() { return filled == 0 ? 0 : gross() / filled; }
    }

    /** Every order of the whole application, a stage's or one placed from the screen, goes to the broker through this lock: the broker sees one order at a time. */
    private static final Object ONE_AT_A_TIME = new Object();

    private final Policy policy;
    private final Pause pause;

    public OrderExecutor(Policy policy, Pause pause) {
        this.policy = policy;
        this.pause = pause;
    }

    public static OrderExecutor historical() { return new OrderExecutor(Policy.historical(), ms -> { }); }

    public Policy policy() { return policy; }

    /** The cap a buy of this kind may chase, as a fraction of the planned price. */
    public double cap(boolean etf) { return etf ? policy.etfChaseCap() : policy.buyChaseCap(); }

    public Outcome run(Broker broker, Broker.Request first, QuoteSource quotes, BooleanSupplier expired) {
        List<Broker.Fill> fills = new ArrayList<>();
        long remaining = first.quantity();
        // an explicit limit (the owner's own order) is kept as it is; otherwise a buy is limited to the plan plus the chase cap and a sale is a market order
        double maxPrice = first.limitPrice() != null && first.buy() ? first.limitPrice() : first.referencePrice() * (1 + cap(first.etf()));
        Double limit = first.limitPrice() != null ? first.limitPrice() : first.buy() ? Math.round(maxPrice * 100) / 100.0 : null;
        String ref = null, rejectCode = null, note = null;
        int attempts = 0, refusals = 0;
        boolean unknownTried = false, lastRefused = false;
        while (remaining > 0 && attempts < policy.maxAttempts()) {
            if (expired.getAsBoolean()) { note = "the window ended"; break; }
            attempts++;
            Broker.Result r;
            synchronized (ONE_AT_A_TIME) { r = broker.place(first.with(remaining, limit)); }
            ref = r.brokerOrderRef() != null ? r.brokerOrderRef() : ref;
            lastRefused = r.rejected();
            if (!r.rejected()) {
                fills.addAll(r.fills());
                remaining -= r.filled();
                rejectCode = null;
                if (remaining > 0) pause.sleep(policy.pauseMillis());                    // part or nothing filled: look again after a pause
                continue;
            }
            rejectCode = r.rejectCode();
            note = r.rejectMessage();
            if (++refusals >= policy.maxRefusals()) { note = "refused " + refusals + " times: " + note; break; }
            switch (RejectPolicy.classify(r.rejectCode(), r.rejectMessage())) {
                case TRANSIENT -> pause.sleep(policy.pauseMillis());
                case FUNDS -> {
                    remaining = Math.max(0, (long) Math.floor(remaining * 0.9));
                    if (remaining == 0) note = "not enough money even for a smaller order";
                }
                case PRICE -> {
                    pause.sleep(policy.pauseMillis());
                    Double fresh = freshLimit(quotes, first, maxPrice);
                    if (fresh != null) limit = fresh;
                }
                case UNKNOWN -> {
                    if (unknownTried) { attempts = policy.maxAttempts(); }
                    unknownTried = true;
                    pause.sleep(policy.pauseMillis());
                }
                default -> attempts = policy.maxAttempts();                              // QUANTITY, BLOCKED: this order is given up
            }
        }
        long filled = fills.stream().mapToLong(Broker.Fill::quantity).sum();
        String status = filled >= first.quantity() || (filled > 0 && remaining == 0) ? "FILLED" : filled > 0 ? "PARTIAL" : lastRefused ? "REJECTED" : "CANCELLED";
        if (note == null && filled < first.quantity() && attempts >= policy.maxAttempts()) note = "attempts used up";
        return new Outcome(filled, fills, status, ref, limit, attempts, rejectCode, note);
    }

    /** A buy limit from a fresh quote, never above the cap of the whole order. */
    private Double freshLimit(QuoteSource quotes, Broker.Request first, double maxPrice) {
        if (quotes == null || !first.buy()) return null;
        var q = quotes.quotes(List.of(first.symbol())).get(first.symbol());
        if (q == null || q.ltp() <= 0) return null;
        return Math.round(Math.min(maxPrice, q.ltp() * (1 + cap(first.etf()))) * 100) / 100.0;
    }
}
