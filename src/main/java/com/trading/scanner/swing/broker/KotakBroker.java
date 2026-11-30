package com.trading.scanner.swing.broker;

import java.util.List;

/**
 * Real money at Kotak Neo. The flow is complete; only {@link KotakApi}, the three calls that touch the wire, is missing (see {@link NotConnected}):
 * place the order, poll the order book until the order is complete, rejected or cancelled, and if the wait ends with the order still open cancel it and
 * read what was filled. The result carries the quantity and the AVERAGE price the broker reports, which the engine books. Orders are sent one at a time.
 */
public final class KotakBroker implements Broker {

    /** One row of the Kotak order book. state: OPEN, COMPLETE, REJECTED or CANCELLED; filledQuantity and averagePrice are cumulative. */
    public record OrderStatus(String state, long filledQuantity, double averagePrice, String rejectionCode, String rejectionReason, String tradeRef) {}

    public static class KotakApiException extends RuntimeException {
        public KotakApiException(String message) { super(message); }
    }

    /** The calls to Kotak. A delivery (CNC) order on NSE; limitPrice null is a market order, which Kotak converts to a limit order itself. */
    public interface KotakApi {
        String place(String symbol, String side, long quantity, Double limitPrice);
        /** The cash available for new delivery purchases (the broker's limits/funds view). */
        double availableCash();
        /** The shares of the symbol in the demat holdings (T1 and settled), as the broker shows them. */
        long holdingQuantity(String symbol);
        /** Symbols that have an order in the order book that is not complete yet. */
        java.util.Set<String> openOrderSymbols();
        OrderStatus status(String orderNumber);
        void cancel(String orderNumber);
    }

    /** Until the account and its API keys exist: every call says so, which the executor treats as a transient refusal (and the stage alerts). */
    public static final class NotConnected implements KotakApi {
        private static final String MESSAGE = "Kotak API is not connected";
        @Override public String place(String symbol, String side, long quantity, Double limitPrice) { throw new KotakApiException(MESSAGE); }
        @Override public double availableCash() { throw new KotakApiException(MESSAGE); }
        @Override public long holdingQuantity(String symbol) { throw new KotakApiException(MESSAGE); }
        @Override public java.util.Set<String> openOrderSymbols() { throw new KotakApiException(MESSAGE); }
        @Override public OrderStatus status(String orderNumber) { throw new KotakApiException(MESSAGE); }
        @Override public void cancel(String orderNumber) { throw new KotakApiException(MESSAGE); }
    }

    private final KotakApi api;
    private final long waitMillis, pollMillis;
    private final OrderExecutor.Pause pause;

    public KotakBroker(KotakApi api, long waitMillis, long pollMillis, OrderExecutor.Pause pause) {
        this.api = api;
        this.waitMillis = waitMillis;
        this.pollMillis = pollMillis;
        this.pause = pause;
    }

    @Override
    public java.util.OptionalDouble availableFunds() {
        try {
            return java.util.OptionalDouble.of(api.availableCash());
        } catch (RuntimeException e) {
            return java.util.OptionalDouble.empty();
        }
    }

    @Override
    public java.util.OptionalLong holdings(String symbol) {
        try {
            return java.util.OptionalLong.of(api.holdingQuantity(symbol));
        } catch (RuntimeException e) {
            return java.util.OptionalLong.empty();
        }
    }

    @Override
    public boolean requiresFunds() { return true; }

    @Override
    public boolean hasOpenOrder(String symbol) {
        try {
            return api.openOrderSymbols().contains(symbol);
        } catch (RuntimeException e) {
            return true;                       // cannot look: do not risk a duplicate
        }
    }

    @Override
    public Result place(Request r) {
        String number;
        try {
            number = api.place(r.symbol(), r.side(), r.quantity(), r.limitPrice());
        } catch (RuntimeException e) {
            return Result.rejected(null, "API_ERROR", "placing the order failed: " + e.getMessage());
        }
        try {
            OrderStatus s = api.status(number);
            for (long waited = 0; "OPEN".equals(s.state()) && waited < waitMillis; waited += pollMillis) {
                pause.sleep(pollMillis);
                s = api.status(number);
            }
            if ("OPEN".equals(s.state())) {                       // still open at the end of the wait: take back what is not filled and read the final state
                api.cancel(number);
                s = api.status(number);
            }
            if ("REJECTED".equals(s.state())) return Result.rejected(number, s.rejectionCode() == null ? "REJECTED" : s.rejectionCode(), s.rejectionReason());
            List<Fill> fills = s.filledQuantity() > 0 ? List.of(new Fill(s.filledQuantity(), s.averagePrice(), s.tradeRef())) : List.of();
            return Result.of(number, fills);
        } catch (RuntimeException e) {
            // the order was sent but its state could not be read: never guess a fill; the order is reported refused so a person checks the broker order book
            return Result.rejected(number, "STATUS_UNKNOWN", "the state of order " + number + " could not be read: " + e.getMessage());
        }
    }
}
