package com.trading.scanner.service.provider.angelone;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.scanner.service.provider.ProviderException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

@Service
@RequiredArgsConstructor
public class AngelOneApiExecutor {

        public enum ApiEndpoint {
                AUTH_LOGIN,
                SEARCH_SCRIP,
                HISTORICAL_CANDLE,
                INSTRUMENT_MASTER,
                MARKET_DATA_QUOTE,
                RMS_LIMITS,
                TRADE_BOOK
        }

        private final ObjectMapper objectMapper;

        /** How long every caller of an endpoint pauses after Angel One answers "rate limit exceeded". */
        @Value("${provider.angelone.rate.cooldown-ms:20000}")
        private long rateLimitCooldownMs = 20000L;

        /** End of the shared cool-down per endpoint (guarded by throttleLock). */
        private final Map<ApiEndpoint, Long> cooldownUntil = new EnumMap<>(ApiEndpoint.class);

        /** Normal-priority callers currently waiting for a slot, per endpoint; low-priority callers yield to them. */
        private final Map<ApiEndpoint, java.util.concurrent.atomic.AtomicInteger> priorityWaiting = new java.util.concurrent.ConcurrentHashMap<>();

        private static final ThreadLocal<Boolean> LOW_PRIORITY = ThreadLocal.withInitial(() -> false);

        @Value("${provider.retry.baseBackoffMs:1000}")
        private long baseBackoffMs = 1000L;

        @Value("${provider.retry.jitterMaxMs:500}")
        private long jitterMaxMs = 500L;

        @Value("${provider.timeout:30000}")
        private long timeoutMs = 30000L;

        @Value("${provider.angelone.rate.auth.ms:1500}")
        private long authRateMs = 1500L;

        @Value("${provider.angelone.rate.search.ms:1000}")
        private long searchRateMs = 1000L;

        @Value("${provider.angelone.rate.historical.ms:1100}")
        private long historicalRateMs = 1100L;

        @Value("${provider.angelone.rate.instrument-master.ms:1000}")
        private long instrumentMasterRateMs = 1000L;

        @Value("${provider.angelone.rate.quote.ms:1000}")
        private long quoteRateMs = 1000L;

        @Value("${provider.angelone.limit.auth.requests-per-second:1}")
        private int authRequestsPerSecond = 1;

        @Value("${provider.angelone.limit.search.requests-per-second:1}")
        private int searchRequestsPerSecond = 1;

        @Value("${provider.angelone.limit.historical.requests-per-second:3}")
        private int historicalRequestsPerSecond = 3;

        @Value("${provider.angelone.limit.instrument-master.requests-per-second:1}")
        private int instrumentMasterRequestsPerSecond = 1;

        @Value("${provider.angelone.limit.quote.requests-per-second:1}")
        private int quoteRequestsPerSecond = 1;

        @Value("${provider.angelone.limit.auth.requests-per-minute:30}")
        private int authRequestsPerMinute = 30;

        @Value("${provider.angelone.limit.search.requests-per-minute:60}")
        private int searchRequestsPerMinute = 60;

        @Value("${provider.angelone.limit.historical.requests-per-minute:150}")
        private int historicalRequestsPerMinute = 150;

        @Value("${provider.angelone.limit.instrument-master.requests-per-minute:30}")
        private int instrumentMasterRequestsPerMinute = 30;

        @Value("${provider.angelone.limit.quote.requests-per-minute:60}")
        private int quoteRequestsPerMinute = 60;

        @Value("${provider.angelone.retry.auth.max-attempts:2}")
        private int authMaxAttempts = 2;

        @Value("${provider.angelone.retry.search.max-attempts:3}")
        private int searchMaxAttempts = 3;

        @Value("${provider.angelone.retry.historical.max-attempts:5}")
        private int historicalMaxAttempts = 5;

        @Value("${provider.angelone.retry.instrument-master.max-attempts:3}")
        private int instrumentMasterMaxAttempts = 3;

        @Value("${provider.angelone.retry.quote.max-attempts:3}")
        private int quoteMaxAttempts = 3;

        private final HttpClient httpClient = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(20))
                        .build();

        private final Object throttleLock = new Object();

        private final Map<ApiEndpoint, Deque<Long>> requestTimes = new EnumMap<>(ApiEndpoint.class);

        private final Map<ApiEndpoint, Long> lastRequestAt = new EnumMap<>(ApiEndpoint.class);

        public <T> T postJson(
                        ApiEndpoint endpoint,
                        String url,
                        Map<String, String> headers,
                        Object requestBody,
                        Class<T> responseType) {

                String body = postJsonForBody(
                                endpoint,
                                url,
                                headers,
                                requestBody);

                String trimmed = body == null ? "" : body.trim();

                if (trimmed.isBlank()) {
                        throw new ProviderException(
                                        "Angel One API returned empty response");
                }

                if (!trimmed.startsWith("{")) {
                        throw new ProviderException(
                                        "Unexpected non-JSON response: "
                                                        + abbreviate(trimmed, 200));
                }

                try {
                        return objectMapper.readValue(
                                        trimmed,
                                        responseType);
                } catch (Exception ex) {
                        throw new ProviderException(
                                        "Failed to parse Angel One API JSON response",
                                        ex);
                }
        }

        public <T> T getJson(
                        ApiEndpoint endpoint,
                        String url,
                        Map<String, String> headers,
                        Class<T> responseType) {
                RawApiResponse raw = executeRawRequest("GET", url, headers, null);
                if (raw == null || raw.body() == null || raw.body().isBlank()) {
                        throw new ProviderException("Angel One API returned empty response for GET " + url);
                }
                try {
                        return objectMapper.readValue(raw.body().trim(), responseType);
                } catch (Exception ex) {
                        throw new ProviderException("Failed to parse Angel One GET response: " + ex.getMessage(), ex);
                }
        }

        public String postJsonForBody(
                        ApiEndpoint endpoint,
                        String url,
                        Map<String, String> headers,
                        Object requestBody) {

                Exception lastException = null;

                int attempts = Math.max(
                                1,
                                maxAttemptsFor(endpoint));

                for (int attempt = 1; attempt <= attempts; attempt++) {

                        try {
                                throttleBeforeRequest(endpoint);

                                return executePostOnce(
                                                url,
                                                headers,
                                                requestBody);

                        } catch (RetryableProviderException ex) {
                                lastException = ex;

                                if (ex.rateLimited()) {
                                        // One long, shared cool-down instead of quick retries that burn the quota:
                                        // every caller of this endpoint waits it out inside throttleBeforeRequest.
                                        startCooldown(endpoint, Math.max(rateLimitCooldownMs, ex.retryAfterMs()));
                                } else if (attempt < attempts) {
                                        sleepQuietly(
                                                        Math.max(
                                                                        Math.max(
                                                                                        rateMsFor(endpoint),
                                                                                        backoffForAttempt(attempt)),
                                                                        ex.retryAfterMs()));
                                }

                        } catch (ProviderException ex) {
                                throw ex;

                        } catch (Exception ex) {
                                lastException = ex;

                                if (attempt < attempts) {
                                        sleepQuietly(
                                                        Math.max(
                                                                        rateMsFor(endpoint),
                                                                        backoffForAttempt(attempt)));
                                }
                        }
                }

                throw new ProviderException(
                                "Angel One API request failed after retries for endpoint="
                                                + endpoint
                                                + (lastException != null ? " (" + lastException.getMessage() + ")"
                                                                : ""),
                                lastException);
        }

        public String getJsonForBody(
                        ApiEndpoint endpoint,
                        String url,
                        Map<String, String> headers) {

                Exception lastException = null;

                int attempts = Math.max(
                                1,
                                maxAttemptsFor(endpoint));

                for (int attempt = 1; attempt <= attempts; attempt++) {

                        try {
                                throttleBeforeRequest(endpoint);

                                return executeGetOnce(
                                                url,
                                                headers);

                        } catch (RetryableProviderException ex) {
                                lastException = ex;

                                if (ex.rateLimited()) {
                                        // One long, shared cool-down instead of quick retries that burn the quota:
                                        // every caller of this endpoint waits it out inside throttleBeforeRequest.
                                        startCooldown(endpoint, Math.max(rateLimitCooldownMs, ex.retryAfterMs()));
                                } else if (attempt < attempts) {
                                        sleepQuietly(
                                                        Math.max(
                                                                        Math.max(
                                                                                        rateMsFor(endpoint),
                                                                                        backoffForAttempt(attempt)),
                                                                        ex.retryAfterMs()));
                                }

                        } catch (ProviderException ex) {
                                throw ex;

                        } catch (Exception ex) {
                                lastException = ex;

                                if (attempt < attempts) {
                                        sleepQuietly(
                                                        Math.max(
                                                                        rateMsFor(endpoint),
                                                                        backoffForAttempt(attempt)));
                                }
                        }
                }

                throw new ProviderException(
                                "Angel One API request failed after retries for endpoint="
                                                + endpoint
                                                + (lastException != null ? " (" + lastException.getMessage() + ")"
                                                                : ""),
                                lastException);
        }

        public record RawApiResponse(
                        int statusCode,
                        String body,
                        Map<String, java.util.List<String>> headers) {
        }

        public RawApiResponse executeRawRequest(
                        String httpMethod,
                        String url,
                        Map<String, String> headers,
                        String requestBody) {

                try {
                        HttpRequest.Builder builder = HttpRequest.newBuilder()
                                        .uri(URI.create(url))
                                        .timeout(Duration.ofMillis(timeoutMs));

                        String method = (httpMethod != null && !httpMethod.isBlank())
                                        ? httpMethod.trim().toUpperCase(Locale.ROOT)
                                        : "POST";

                        if ("GET".equalsIgnoreCase(method)) {
                                builder.GET();
                        } else if ("DELETE".equalsIgnoreCase(method)) {
                                builder.DELETE();
                        } else {
                                HttpRequest.BodyPublisher publisher = (requestBody != null && !requestBody.isBlank())
                                                ? HttpRequest.BodyPublishers.ofString(requestBody)
                                                : HttpRequest.BodyPublishers.noBody();
                                builder.method(method, publisher);
                        }

                        if (headers != null) {
                                headers.forEach(builder::header);
                        }

                        HttpResponse<String> response = httpClient.send(
                                        builder.build(),
                                        HttpResponse.BodyHandlers.ofString());

                        return new RawApiResponse(
                                        response.statusCode(),
                                        response.body() != null ? response.body() : "",
                                        response.headers().map());
                } catch (Exception ex) {
                        throw new ProviderException("HTTP request execution failed: " + ex.getMessage(), ex);
                }
        }

        private String executePostOnce(
                        String url,
                        Map<String, String> headers,
                        Object requestBody) throws Exception {

                HttpRequest.Builder request = HttpRequest.newBuilder()
                                .uri(URI.create(url))
                                .timeout(
                                                Duration.ofMillis(timeoutMs))
                                .POST(
                                                HttpRequest.BodyPublishers
                                                                .ofString(
                                                                                objectMapper
                                                                                                .writeValueAsString(
                                                                                                                requestBody)));

                if (headers != null) {
                        headers.forEach(request::header);
                }

                return executeRequest(request);
        }

        private String executeGetOnce(
                        String url,
                        Map<String, String> headers) throws Exception {

                HttpRequest.Builder request = HttpRequest.newBuilder()
                                .uri(URI.create(url))
                                .timeout(
                                                Duration.ofMillis(timeoutMs))
                                .GET();

                if (headers != null) {
                        headers.forEach(request::header);
                }

                return executeRequest(request);
        }

        private String executeRequest(
                        HttpRequest.Builder requestBuilder)
                        throws Exception {

                HttpResponse<String> response = httpClient.send(
                                requestBuilder.build(),
                                HttpResponse.BodyHandlers.ofString());

                int status = response.statusCode();

                String body = response.body() == null
                                ? ""
                                : response.body().trim();

                String lowerBody = body.toLowerCase(Locale.ROOT);

                long retryAfterMs = retryAfterMillis(
                                response.headers());

                if (status == 429
                                || lowerBody.contains(
                                                "exceeding access rate")
                                || lowerBody.contains(
                                                "too many requests")
                                || lowerBody.contains(
                                                "ab1021")) {

                        throw new RetryableProviderException(
                                        "Angel One rate limit exceeded",
                                        retryAfterMs,
                                        true);
                }

                if (status >= 500) {
                        throw new RetryableProviderException(
                                        "Angel One server error: HTTP "
                                                        + status,
                                        retryAfterMs,
                                        false);
                }

                if (status >= 400) {
                        throw new ProviderException(
                                        "Angel One API request failed. status="
                                                        + status
                                                        + ", body="
                                                        + abbreviate(body, 200));
                }

                return body;
        }

        /**
         * Runs a bulk job's Angel One calls at low priority: while any normal-priority caller (EOD
         * reconciliation, live repair, execution) is waiting for the same endpoint, this thread yields.
         */
        public <T> T runAtLowPriority(java.util.function.Supplier<T> call) {
                boolean previous = LOW_PRIORITY.get();
                LOW_PRIORITY.set(true);
                try {
                        return call.get();
                } finally {
                        LOW_PRIORITY.set(previous);
                }
        }

        void startCooldown(ApiEndpoint endpoint, long millis) {
                synchronized (throttleLock) {
                        long until = System.currentTimeMillis() + Math.max(0L, millis);
                        cooldownUntil.merge(endpoint, until, Math::max);
                }
        }

        private void throttleBeforeRequest(
                        ApiEndpoint endpoint) {

                boolean low = LOW_PRIORITY.get();
                java.util.concurrent.atomic.AtomicInteger waiting = priorityWaiting.computeIfAbsent(
                                endpoint, ignored -> new java.util.concurrent.atomic.AtomicInteger());
                if (!low) {
                        waiting.incrementAndGet();
                }
                try {
                        acquireSlot(endpoint, low, waiting);
                } finally {
                        if (!low) {
                                waiting.decrementAndGet();
                        }
                }
        }

        private void acquireSlot(
                        ApiEndpoint endpoint,
                        boolean low,
                        java.util.concurrent.atomic.AtomicInteger waiting) {

                while (true) {
                        long waitMs;

                        if (low && waiting.get() > 0) {
                                sleepQuietly(250L);
                                continue;
                        }

                        synchronized (throttleLock) {
                                long now = System.currentTimeMillis();

                                Deque<Long> times = requestTimes.computeIfAbsent(
                                                endpoint,
                                                ignored -> new ArrayDeque<>());

                                while (!times.isEmpty()
                                                && times.peekFirst() <= now - 60_000L) {
                                        times.removeFirst();
                                }

                                long intervalWait = Math.max(
                                                0L,
                                                rateMsFor(endpoint)
                                                                - (now
                                                                                - lastRequestAt
                                                                                                .getOrDefault(
                                                                                                                endpoint,
                                                                                                                0L)));

                                long secondWait = windowWait(
                                                times,
                                                now,
                                                1_000L,
                                                requestsPerSecondFor(
                                                                endpoint));

                                long minuteWait = windowWait(
                                                times,
                                                now,
                                                60_000L,
                                                requestsPerMinuteFor(
                                                                endpoint));

                                long cooldownWait = Math.max(
                                                0L,
                                                cooldownUntil.getOrDefault(endpoint, 0L) - now);

                                waitMs = Math.max(
                                                cooldownWait,
                                                Math.max(
                                                                intervalWait,
                                                                Math.max(
                                                                                secondWait,
                                                                                minuteWait)));

                                if (waitMs <= 0L) {
                                        times.addLast(now);
                                        lastRequestAt.put(
                                                        endpoint,
                                                        now);
                                        return;
                                }
                        }

                        sleepQuietly(waitMs);
                }
        }

        private long windowWait(
                        Deque<Long> times,
                        long now,
                        long windowMs,
                        int limit) {

                if (limit <= 0) {
                        return windowMs;
                }

                long cutoff = now - windowMs;

                int count = 0;
                long first = Long.MAX_VALUE;

                for (Long time : times) {
                        if (time > cutoff) {
                                count++;
                                first = Math.min(
                                                first,
                                                time);
                        }
                }

                return count >= limit
                                ? Math.max(
                                                1L,
                                                first + windowMs - now)
                                : 0L;
        }

        private long retryAfterMillis(
                        HttpHeaders headers) {

                String value = headers.firstValue("Retry-After")
                                .orElse(null);

                if (value == null
                                || value.isBlank()) {
                        return 0L;
                }

                try {
                        return Math.max(
                                        0L,
                                        Long.parseLong(
                                                        value.trim())
                                                        * 1000L);
                } catch (NumberFormatException ignored) {
                        // intentional: the header is not seconds; the HTTP-date format is tried next
                }

                try {
                        long target = ZonedDateTime.parse(
                                        value,
                                        DateTimeFormatter.RFC_1123_DATE_TIME)
                                        .toInstant()
                                        .toEpochMilli();

                        return Math.max(
                                        0L,
                                        target
                                                        - System.currentTimeMillis());

                } catch (Exception ignored) {
                        return 0L;
                }
        }

        private long rateMsFor(
                        ApiEndpoint endpoint) {

                return switch (endpoint) {
                        case AUTH_LOGIN -> authRateMs;
                        case SEARCH_SCRIP -> searchRateMs;
                        case HISTORICAL_CANDLE -> historicalRateMs;
                        case INSTRUMENT_MASTER ->
                                instrumentMasterRateMs;
                        case MARKET_DATA_QUOTE -> quoteRateMs;
                        case RMS_LIMITS, TRADE_BOOK -> authRateMs;
                };
        }

        private int requestsPerSecondFor(
                        ApiEndpoint endpoint) {

                return switch (endpoint) {
                        case AUTH_LOGIN ->
                                authRequestsPerSecond;
                        case SEARCH_SCRIP ->
                                searchRequestsPerSecond;
                        case HISTORICAL_CANDLE ->
                                historicalRequestsPerSecond;
                        case INSTRUMENT_MASTER ->
                                instrumentMasterRequestsPerSecond;
                        case MARKET_DATA_QUOTE ->
                                quoteRequestsPerSecond;
                        case RMS_LIMITS, TRADE_BOOK -> 1;
                };
        }

        private int requestsPerMinuteFor(
                        ApiEndpoint endpoint) {

                return switch (endpoint) {
                        case AUTH_LOGIN ->
                                authRequestsPerMinute;
                        case SEARCH_SCRIP ->
                                searchRequestsPerMinute;
                        case HISTORICAL_CANDLE ->
                                historicalRequestsPerMinute;
                        case INSTRUMENT_MASTER ->
                                instrumentMasterRequestsPerMinute;
                        case MARKET_DATA_QUOTE ->
                                quoteRequestsPerMinute;
                        case RMS_LIMITS, TRADE_BOOK -> 30;
                };
        }

        private int maxAttemptsFor(
                        ApiEndpoint endpoint) {

                return switch (endpoint) {
                        case AUTH_LOGIN ->
                                authMaxAttempts;
                        case SEARCH_SCRIP ->
                                searchMaxAttempts;
                        case HISTORICAL_CANDLE ->
                                historicalMaxAttempts;
                        case INSTRUMENT_MASTER ->
                                instrumentMasterMaxAttempts;
                        case MARKET_DATA_QUOTE ->
                                quoteMaxAttempts;
                        case RMS_LIMITS, TRADE_BOOK -> 2;
                };
        }

        private long backoffForAttempt(
                        int attempt) {

                long jitter = jitterMaxMs <= 0L
                                ? 0L
                                : ThreadLocalRandom.current()
                                                .nextLong(
                                                                jitterMaxMs + 1L);

                long multiplier = 1L << Math.max(0, Math.min(attempt - 1, 10));
                return (baseBackoffMs * multiplier) + jitter;
        }

        private void sleepQuietly(
                        long millis) {

                try {
                        Thread.sleep(
                                        Math.max(
                                                        1L,
                                                        millis));
                } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();

                        throw new ProviderException(
                                        "Interrupted during Angel One API throttling/retry",
                                        ex);
                }
        }

        private String abbreviate(
                        String value,
                        int maxLength) {

                return value == null
                                || value.length() <= maxLength
                                                ? value
                                                : value.substring(
                                                                0,
                                                                maxLength);
        }

        private static final class RetryableProviderException
                        extends RuntimeException {

                private final long retryAfterMs;
                private final boolean rateLimited;

                private RetryableProviderException(
                                String message,
                                long retryAfterMs,
                                boolean rateLimited) {
                        super(message);
                        this.retryAfterMs = retryAfterMs;
                        this.rateLimited = rateLimited;
                }

                private boolean rateLimited() {
                        return rateLimited;
                }

                private long retryAfterMs() {
                        return retryAfterMs;
                }
        }
}
