package com.trading.scanner.swing.broker;

import java.util.List;

/** The broker of the replay and of the end-of-day settlement on NSE files: everything fills at once at the reference price plus the modelled slippage. */
public final class HistoricalBroker implements Broker {

    public interface Slippage { double of(long securityId, boolean etf); }

    private final Slippage slippage;

    public HistoricalBroker(Slippage slippage) {
        this.slippage = slippage;
    }

    @Override
    public Result place(Request r) {
        double slip = slippage.of(r.securityId(), r.etf());
        double price = Math.round((r.buy() ? r.referencePrice() * (1 + slip) : r.referencePrice() * (1 - slip)) * 100) / 100.0;
        return Result.of("HIST-" + r.clientRef(), List.of(new Fill(r.quantity(), price, null)));
    }
}
