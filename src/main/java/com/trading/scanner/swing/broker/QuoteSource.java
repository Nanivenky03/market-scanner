package com.trading.scanner.swing.broker;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/** Live quotes with the order book (best bids and asks) and the day's circuit limits. A symbol without a usable quote is simply missing from the map. */
public interface QuoteSource {

    record Level(double price, long quantity) {}

    /** bids best (highest) first, asks best (lowest) first; either list may be empty when the feed has no depth; the circuits are null when unknown. */
    record Quote(double ltp, double open, double high, double low, double previousClose, List<Level> bids, List<Level> asks, Double upperCircuit, Double lowerCircuit) {}

    Map<String, Quote> quotes(Collection<String> symbols);
}
