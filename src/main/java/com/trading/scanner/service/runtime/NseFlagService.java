package com.trading.scanner.service.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Daily NSE flags that keep a stock out of trading: F&O ban list, price-changing corporate actions on the
 * ex-date, and board meetings for financial results in the last three days. Fetched from NSE's public files
 * (unofficial JSON endpoints plus the ban-list CSV) once each morning, next to the holiday-calendar refresh.
 *
 * The three sources are independent: each is fetched in its own try/catch, a failure of one never blocks the
 * others or the day, and every successful fetch is saved as a "last good copy" under {@code nse.flags.dir}.
 * When a fetch fails the previous copy is used if it is fresh enough (ban list: for today; corporate actions
 * and board meetings: fetched within the last 5 days), otherwise that source is reported unavailable with an
 * error in the log and its flag stays false.
 */
@Slf4j
@Service
public class NseFlagService {

    static final DateTimeFormatter NSE_DATE = DateTimeFormatter.ofPattern("dd-MMM-yyyy", Locale.ENGLISH);
    static final DateTimeFormatter NSE_QUERY_DATE = DateTimeFormatter.ofPattern("dd-MM-yyyy");

    static final Pattern PRICE_CHANGING_ACTION = Pattern.compile(
            "(?i)split|sub-?division|bonus|rights|demerger|merger|amalgamation|arrangement|capital reduction"
                    + "|buy-?back|face value|consolidation");
    static final Pattern RESULTS_MEETING = Pattern.compile("(?i)financial result|results");

    @Value("${nse.flags.base-url:https://www.nseindia.in}")
    private String baseUrl = "https://www.nseindia.in";

    @Value("${nse.flags.ban-url:https://nsearchives.nseindia.com/content/fo/fo_secban.csv}")
    private String banUrl = "https://nsearchives.nseindia.com/content/fo/fo_secban.csv";

    @Value("${nse.flags.dir:data/nse-flags}")
    private String directory = "data/nse-flags";

    private final ObjectMapper objectMapper = new ObjectMapper();

    private final HttpClient httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    /** Replaceable in tests. */
    private Function<String, String> fetcher = this::httpGet;

    private volatile LocalDate flagsDate;
    private volatile Set<String> foBan = Set.of();
    private volatile Set<String> corporateActions = Set.of();
    private volatile Set<String> recentResults = Set.of();
    private volatile boolean banAvailable;
    private volatile boolean corporateActionsAvailable;
    private volatile boolean boardMeetingsAvailable;

    void setFetcher(Function<String, String> fetcher) {
        this.fetcher = fetcher;
    }

    public record Status(LocalDate date, boolean banAvailable, boolean corporateActionsAvailable,
            boolean boardMeetingsAvailable, int banned, int corporateActions, int recentResults) {
    }

    public Status status() {
        return new Status(flagsDate, banAvailable, corporateActionsAvailable, boardMeetingsAvailable,
                foBan.size(), corporateActions.size(), recentResults.size());
    }

    /** True when the stock is in the F&O ban list of {@code date} (false when the list is unavailable). */
    public boolean isInFoBan(String symbol, LocalDate date) {
        return date.equals(flagsDate) && foBan.contains(norm(symbol));
    }

    public boolean hasCorporateAction(String symbol, LocalDate date) {
        return date.equals(flagsDate) && corporateActions.contains(norm(symbol));
    }

    public boolean hadResultsRecently(String symbol, LocalDate date) {
        return date.equals(flagsDate) && recentResults.contains(norm(symbol));
    }

    /** Fetches the three sources independently and publishes whatever is available for {@code today}. */
    public synchronized Status refresh(LocalDate today) {
        Set<String> ban = null;
        Set<String> actions = null;
        Set<String> results = null;

        try {
            ban = fetchBan(today);
        } catch (Exception ex) {
            log.error("[NSE_FLAGS] F&O ban list fetch failed: {}", ex.getMessage());
            ban = lastGood("fo-ban", today, 0, NseFlagService::parseBanSymbols);
        }
        try {
            actions = fetchCorporateActions(today);
        } catch (Exception ex) {
            log.error("[NSE_FLAGS] corporate actions fetch failed: {}", ex.getMessage());
            actions = lastGood("corporate-actions", today, 5, body -> parseCorporateActionSymbols(body, today));
        }
        try {
            results = fetchBoardMeetings(today);
        } catch (Exception ex) {
            log.error("[NSE_FLAGS] board meetings fetch failed: {}", ex.getMessage());
            results = lastGood("board-meetings", today, 5, body -> parseResultsSymbols(body, today));
        }

        banAvailable = ban != null;
        corporateActionsAvailable = actions != null;
        boardMeetingsAvailable = results != null;
        foBan = ban != null ? ban : Set.of();
        corporateActions = actions != null ? actions : Set.of();
        recentResults = results != null ? results : Set.of();
        flagsDate = today;

        if (!banAvailable || !corporateActionsAvailable || !boardMeetingsAvailable) {
            log.error("[NSE_FLAGS] ALERT unavailable for {}: foBan={} corporateActions={} boardMeetings={}; "
                    + "those flags stay false today", today, banAvailable, corporateActionsAvailable, boardMeetingsAvailable);
        }
        log.info("[NSE_FLAGS] {} flags loaded: foBan={} corporateActions={} recentResults={}",
                today, foBan.size(), corporateActions.size(), recentResults.size());
        return status();
    }

    // ---------------------------------------------------------------- sources

    private Set<String> fetchBan(LocalDate today) {
        String body = fetcher.apply(banUrl);
        LocalDate bannedFor = parseBanDate(body);
        if (bannedFor == null || !bannedFor.equals(today)) {
            throw new IllegalStateException("ban list is for " + bannedFor + ", not " + today);
        }
        save("fo-ban", today, body);
        return parseBanSymbols(body);
    }

    private Set<String> fetchCorporateActions(LocalDate today) {
        // a week ahead, so a copy saved a few days ago still covers today's ex-dates if a later fetch fails
        String body = fetcher.apply(baseUrl + "/api/corporates-corporateActions?index=equities&from_date="
                + NSE_QUERY_DATE.format(today) + "&to_date=" + NSE_QUERY_DATE.format(today.plusDays(7)));
        Set<String> symbols = parseCorporateActionSymbols(body, today);
        save("corporate-actions", today, body);
        return symbols;
    }

    private Set<String> fetchBoardMeetings(LocalDate today) {
        String body = fetcher.apply(baseUrl + "/api/corporate-board-meetings?index=equities&from_date="
                + NSE_QUERY_DATE.format(today.minusDays(10)) + "&to_date=" + NSE_QUERY_DATE.format(today.plusDays(7)));
        Set<String> symbols = parseResultsSymbols(body, today);
        save("board-meetings", today, body);
        return symbols;
    }

    // ---------------------------------------------------------------- parsing (static, unit-tested)

    /** "Securities in Ban For Trade Date 25-NOV-2026:" -> 2026-11-25, or null. */
    static LocalDate parseBanDate(String csv) {
        if (csv == null) {
            return null;
        }
        java.util.regex.Matcher m = Pattern.compile("(\\d{2}-[A-Za-z]{3}-\\d{4})").matcher(csv);
        if (!m.find()) {
            return null;
        }
        try {
            String text = m.group(1);
            return LocalDate.parse(text.substring(0, 3) + text.substring(3, 4).toUpperCase(Locale.ROOT)
                    + text.substring(4).toLowerCase(Locale.ROOT), NSE_DATE);
        } catch (Exception ex) {
            return null;
        }
    }

    /** Lines "1,SYMBOL" after the header line. */
    static Set<String> parseBanSymbols(String csv) {
        Set<String> symbols = new HashSet<>();
        if (csv == null) {
            return symbols;
        }
        for (String line : csv.split("\\R")) {
            String[] parts = line.trim().split(",");
            if (parts.length >= 2 && parts[0].trim().matches("\\d+") && !parts[1].isBlank()) {
                symbols.add(norm(parts[1]));
            }
        }
        return symbols;
    }

    /** Stocks with a price-changing corporate action whose ex-date is {@code today}. */
    Set<String> parseCorporateActionSymbols(String json, LocalDate today) {
        return symbolsFrom(json, node -> {
            String ex = node.path("exDate").asText("");
            String subject = node.path("subject").asText("");
            return ex.equalsIgnoreCase(NSE_DATE.format(today)) && PRICE_CHANGING_ACTION.matcher(subject).find();
        }, "symbol");
    }

    /** Stocks with a results board meeting dated from three days ago up to {@code today}. */
    Set<String> parseResultsSymbols(String json, LocalDate today) {
        return symbolsFrom(json, node -> {
            LocalDate meeting = parseNseDate(node.path("bm_date").asText(""));
            String text = node.path("bm_purpose").asText("") + " " + node.path("bm_desc").asText("");
            return meeting != null && !meeting.isBefore(today.minusDays(3)) && !meeting.isAfter(today)
                    && RESULTS_MEETING.matcher(text).find();
        }, "bm_symbol");
    }

    private Set<String> symbolsFrom(String json, java.util.function.Predicate<JsonNode> keep, String symbolField) {
        try {
            JsonNode root = objectMapper.readTree(json);
            if (root == null || !root.isArray()) {
                throw new IllegalStateException("response is not a JSON array");
            }
            Set<String> symbols = new HashSet<>();
            for (JsonNode node : root) {
                String symbol = node.path(symbolField).asText("");
                if (!symbol.isBlank() && keep.test(node)) {
                    symbols.add(norm(symbol));
                }
            }
            return symbols;
        } catch (IOException ex) {
            throw new IllegalStateException("response is not valid JSON: " + ex.getMessage(), ex);
        }
    }

    private static LocalDate parseNseDate(String text) {
        try {
            return LocalDate.parse(text, NSE_DATE);
        } catch (Exception ex) {
            return null;
        }
    }

    private static String norm(String symbol) {
        return symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT);
    }

    // ---------------------------------------------------------------- last good copy

    private void save(String name, LocalDate date, String body) {
        try {
            Path dir = Paths.get(directory);
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(name + "-" + date + ".txt"), body, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            log.error("[NSE_FLAGS] could not save the {} copy: {}", name, ex.getMessage());
        }
    }

    /**
     * Most recent saved copy no older than {@code maxAgeDays} (0 = only today's), parsed with {@code parser};
     * null when none exists or it cannot be parsed.
     */
    private Set<String> lastGood(String name, LocalDate today, int maxAgeDays, Function<String, Set<String>> parser) {
        for (int age = 0; age <= maxAgeDays; age++) {
            Path file = Paths.get(directory).resolve(name + "-" + today.minusDays(age) + ".txt");
            try {
                if (Files.exists(file)) {
                    Set<String> symbols = parser.apply(Files.readString(file, StandardCharsets.UTF_8));
                    log.warn("[NSE_FLAGS] using the last good {} copy from {}", name, today.minusDays(age));
                    return symbols;
                }
            } catch (Exception ex) {
                log.error("[NSE_FLAGS] last good {} copy {} is unusable: {}", name, file, ex.getMessage());
            }
        }
        return null;
    }

    private String httpGet(String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(40))
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                    .header("Accept", "application/json,text/csv,*/*")
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("HTTP " + response.statusCode() + " from " + url);
            }
            return response.body();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted fetching " + url, ex);
        } catch (IOException ex) {
            throw new IllegalStateException("could not fetch " + url + ": " + ex.getMessage(), ex);
        }
    }
}
