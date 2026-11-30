package com.trading.scanner.swing.broker;

import java.util.List;

/**
 * The only thing that differs between paper and real money: where an order goes. One call sends one order and returns when the broker has nothing more to do with it:
 * filled, filled in part (the rest was cancelled at the end of the broker's wait), unfilled, or refused. The retry rules (re-quote, send the rest, reduce, give up) are
 * the same for every broker and live in {@link OrderExecutor}; the bookkeeping is the same too and lives in the order engine.
 */
public interface Broker {

    /** side is BUY or SELL; limitPrice null means a market order; referencePrice is the price the plan was made with (the quote), used for sizing and for the slippage record. */
    record Request(String clientRef, long securityId, String symbol, String side, long quantity, Double limitPrice, double referencePrice, boolean etf) {
        public boolean buy() { return "BUY".equals(side); }
        public Request with(long newQuantity, Double newLimit) { return new Request(clientRef, securityId, symbol, side, newQuantity, newLimit, referencePrice, etf); }
    }

    /** One execution as the broker reports it (price per share). */
    record Fill(long quantity, double price, String tradeRef) {}

    /** rejectCode is null unless the broker refused the order; fills may be empty (nothing traded) or hold several executions. */
    record Result(String brokerOrderRef, List<Fill> fills, String rejectCode, String rejectMessage) {
        public long filled() { return fills.stream().mapToLong(Fill::quantity).sum(); }
        public boolean rejected() { return rejectCode != null; }
        public static Result rejected(String ref, String code, String message) { return new Result(ref, List.of(), code, message); }
        public static Result of(String ref, List<Fill> fills) { return new Result(ref, fills, null, null); }
    }

    Result place(Request request);

    /** The cash the broker itself says is available for new purchases right now. Empty when the broker has no opinion (paper: our own ledger is the account) or could not be read. */
    default java.util.OptionalDouble availableFunds() { return java.util.OptionalDouble.empty(); }

    /** True when real money must not trade without knowing the broker's real funds: an unreadable balance then stops the order instead of guessing. */
    default boolean requiresFunds() { return false; }

    /** The shares of the symbol the broker shows in the demat holdings right now (bonus and split shares appear here only when they are credited). Empty when unknown or not asked. */
    default java.util.OptionalLong holdings(String symbol) { return java.util.OptionalLong.empty(); }

    /** True when the broker already has an open (not yet complete) order for the symbol, so a second one must not be sent. A broker that cannot be asked says true. */
    default boolean hasOpenOrder(String symbol) { return false; }
}
