package com.trading.scanner.swing.broker;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Paper trading with the real flow: the order is matched against the LIVE order book of the moment. A buy walks the asks from the best price up to its limit, a
 * sale walks the bids down, each level gives only the quantity shown there, so a big order fills in part (the rest is sent again by the executor after a pause,
 * against a fresh book), exactly as it would with a real broker. A stock sitting at its circuit limit gives nothing. Without depth the last price is used with the
 * modelled slippage. No money moves here; the engine books the fills.
 */
public final class PaperBroker implements Broker {

    private final QuoteSource quotes;
    private final HistoricalBroker.Slippage slippage;

    public PaperBroker(QuoteSource quotes, HistoricalBroker.Slippage slippage) {
        this.quotes = quotes;
        this.slippage = slippage;
    }

    @Override
    public Result place(Request r) {
        QuoteSource.Quote q = quotes.quotes(List.of(r.symbol())).get(r.symbol());
        String ref = "PAPER-" + r.clientRef();
        if (q == null || q.ltp() <= 0) return Result.rejected(ref, "NO_QUOTE", "no live quote for " + r.symbol());
        if (r.buy() && q.upperCircuit() != null && q.ltp() >= q.upperCircuit()) return Result.of(ref, List.of());       // locked up: no seller
        if (!r.buy() && q.lowerCircuit() != null && q.ltp() <= q.lowerCircuit()) return Result.of(ref, List.of());      // locked down: no buyer
        List<QuoteSource.Level> book = new ArrayList<>(r.buy() ? q.asks() : q.bids());
        List<Fill> fills = new ArrayList<>();
        if (book.isEmpty()) {
            double slip = slippage.of(r.securityId(), r.etf());
            double price = round(r.buy() ? q.ltp() * (1 + slip) : q.ltp() * (1 - slip));
            if (r.limitPrice() == null || (r.buy() ? price <= r.limitPrice() : price >= r.limitPrice())) fills.add(new Fill(r.quantity(), price, null));
            return Result.of(ref, fills);
        }
        book.sort(r.buy() ? Comparator.comparingDouble(QuoteSource.Level::price) : Comparator.comparingDouble(QuoteSource.Level::price).reversed());
        long left = r.quantity();
        for (QuoteSource.Level level : book) {
            if (left <= 0) break;
            if (r.limitPrice() != null && (r.buy() ? level.price() > r.limitPrice() : level.price() < r.limitPrice())) break;
            long take = Math.min(left, level.quantity());
            if (take > 0) { fills.add(new Fill(take, round(level.price()), null)); left -= take; }
        }
        return Result.of(ref, fills);
    }

    private static double round(double v) { return Math.round(v * 100) / 100.0; }
}
