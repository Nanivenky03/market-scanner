package com.trading.scanner.swing.broker;

import com.trading.scanner.service.provider.angelone.AngelOneMarketDataProvider;
import com.trading.scanner.service.provider.angelone.dto.AngelOneMarketDtos;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Live quotes with the order book from the Angel One market-data API the intraday application already uses (FULL mode: last price, day range, five bids and
 * five asks, circuit limits). Only the quotes of the few symbols the swing stages need are asked for. Any failure gives an empty map, which the stages treat
 * as "no price now" (nothing is traded on a guess).
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class AngelOneQuoteSource implements QuoteSource {

    private final ObjectProvider<AngelOneMarketDataProvider> provider;

    public AngelOneQuoteSource(ObjectProvider<AngelOneMarketDataProvider> provider) {
        this.provider = provider;
    }

    @Override
    public Map<String, Quote> quotes(Collection<String> symbols) {
        AngelOneMarketDataProvider p = provider.getIfAvailable();
        if (p == null || symbols == null || symbols.isEmpty()) return Map.of();
        Map<String, Quote> out = new HashMap<>();
        try {
            for (var e : p.fetchMarketQuotes(new ArrayList<>(symbols), "NSE").entrySet()) {
                Quote q = convert(e.getValue());
                if (q != null) out.put(e.getKey(), q);
            }
        } catch (Exception ex) {
            log.warn("Live quotes for {} could not be read: {}", symbols, ex.getMessage());
        }
        return out;
    }

    static Quote convert(AngelOneMarketDtos.AngelOneMarketQuoteItem i) {
        if (i == null || i.ltp() == null || i.ltp() <= 0) return null;
        return new Quote(i.ltp(), nz(i.open()), nz(i.high()), nz(i.low()), nz(i.close()), levels(i.depth() == null ? null : i.depth().buy(), false), levels(i.depth() == null ? null : i.depth().sell(), true),
                i.upperCircuit() != null && i.upperCircuit() > 0 ? i.upperCircuit() : null, i.lowerCircuit() != null && i.lowerCircuit() > 0 ? i.lowerCircuit() : null);
    }

    private static double nz(Double v) { return v == null ? 0 : v; }

    private static List<Level> levels(List<AngelOneMarketDtos.AngelOneDepthLevel> raw, boolean ascending) {
        List<Level> out = new ArrayList<>();
        if (raw != null) for (var l : raw) if (l != null && l.price() != null && l.price() > 0 && l.quantity() != null && l.quantity() > 0) out.add(new Level(l.price(), l.quantity()));
        out.sort(ascending ? Comparator.comparingDouble(Level::price) : Comparator.comparingDouble(Level::price).reversed());
        return out;
    }
}
