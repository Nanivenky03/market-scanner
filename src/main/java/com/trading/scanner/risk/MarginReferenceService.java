package com.trading.scanner.risk;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-stock MIS leverage taken from Kotak Neo's published margin table, the single reference for paper, live and
 * replay sizing. A stock that is not in the table gets 1x (no leverage) and an error is logged once, because an
 * order sized with leverage the broker does not give would be rejected.
 *
 * The table is bundled as {@code margin/kotak_mis_margin_reference.csv}; {@code risk.margin-reference.path}
 * points to an external file that replaces it, so the weekly refresh needs no release.
 */
@Slf4j
@Service
public class MarginReferenceService {

    public static final String BUNDLED_RESOURCE = "/margin/kotak_mis_margin_reference.csv";

    @Value("${risk.margin-reference.path:}")
    private String externalPath = "";

    private final Map<String, Double> multiples = new ConcurrentHashMap<>();
    private final Set<String> reportedMissing = ConcurrentHashMap.newKeySet();
    private volatile String sourceDescription = "not loaded";

    @PostConstruct
    public void load() {
        try {
            if (externalPath != null && !externalPath.isBlank()) {
                Path path = Paths.get(externalPath.trim());
                try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                    parse(reader);
                }
                sourceDescription = path.toString();
            } else {
                try (InputStream stream = MarginReferenceService.class.getResourceAsStream(BUNDLED_RESOURCE)) {
                    if (stream == null) {
                        throw new IOException("bundled margin reference " + BUNDLED_RESOURCE + " not found");
                    }
                    parse(new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8)));
                }
                sourceDescription = "bundled " + BUNDLED_RESOURCE;
            }
            log.info("[MARGIN_REF] loaded {} stocks from {}", multiples.size(), sourceDescription);
        } catch (Exception ex) {
            multiples.clear();
            log.error("[MARGIN_REF] could not load the margin reference ({}): every stock will be sized at 1x "
                    + "until it is fixed", ex.getMessage(), ex);
        }
    }

    /** Parses lines of "symbol,exchange,multiple"; blank lines, '#' comments and the header are skipped. */
    void parse(BufferedReader reader) throws IOException {
        Map<String, Double> parsed = new ConcurrentHashMap<>();
        String line;
        while ((line = reader.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#") || line.toLowerCase().startsWith("symbol,")) {
                continue;
            }
            String[] parts = line.split(",");
            if (parts.length < 3) {
                throw new IOException("bad margin reference line: " + line);
            }
            double multiple = Double.parseDouble(parts[2].trim());
            if (!(multiple >= 1.0 && multiple <= 10.0)) {
                throw new IOException("margin multiple out of range for " + parts[0] + ": " + parts[2]);
            }
            parsed.put(key(parts[0], parts[1]), multiple);
        }
        multiples.clear();
        multiples.putAll(parsed);
    }

    /** The stock's MIS multiple, or 1.0 (with a one-time error) when it is not in the reference. */
    public double multipleFor(String symbol, String exchange) {
        Double multiple = multiples.get(key(symbol, exchange));
        if (multiple != null) {
            return multiple;
        }
        if (reportedMissing.add(key(symbol, exchange))) {
            log.error("[MARGIN_REF] {} {} is not in the margin reference ({}); sized at 1x (no leverage)",
                    exchange, symbol, sourceDescription);
        }
        return 1.0;
    }

    public int size() {
        return multiples.size();
    }

    private static String key(String symbol, String exchange) {
        String ex = exchange == null || exchange.isBlank() ? "NSE" : exchange.trim().toUpperCase();
        return ex + "|" + (symbol == null ? "" : symbol.trim().toUpperCase());
    }
}
