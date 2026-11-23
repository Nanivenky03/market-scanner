package com.trading.scanner.service.provider.angelone;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AngelOneApiExecutorTest {

    private HttpServer server;
    private AngelOneApiExecutor executor;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        executor = new AngelOneApiExecutor(new ObjectMapper());

        set("baseBackoffMs", 0L);
        set("jitterMaxMs", 0L);
        set("historicalRateMs", 0L);
        set("historicalRequestsPerSecond", 100);
        set("historicalRequestsPerMinute", 100);
        set("historicalMaxAttempts", 2);
        set("rateLimitCooldownMs", 300L);
    }

    private String post(int port) {
        return executor.postJsonForBody(
                AngelOneApiExecutor.ApiEndpoint.HISTORICAL_CANDLE,
                "http://localhost:" + port + "/test",
                Map.of(),
                Map.of("request", "test"));
    }

    private void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws java.io.IOException {
        exchange.sendResponseHeaders(status, body.length());
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(body.getBytes());
        }
    }

    @Test
    void rateLimitedCall_waitsOneLongCooldownBeforeTheRetry() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/test", exchange -> {
            if (calls.incrementAndGet() == 1) {
                respond(exchange, 200, "{\"message\":\"AB1021 Access denied because of exceeding access rate\"}");
            } else {
                respond(exchange, 200, "{}");
            }
        });
        server.start();

        long start = System.nanoTime();
        String result = post(server.getAddress().getPort());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        assertEquals("{}", result);
        assertEquals(2, calls.get());
        org.junit.jupiter.api.Assertions.assertTrue(elapsedMs >= 280, "waited the cooldown, took " + elapsedMs);
    }

    @Test
    void cooldownIsSharedByEveryCallerOfTheEndpoint() throws Exception {
        server.createContext("/test", exchange -> respond(exchange, 200, "{}"));
        server.start();

        executor.startCooldown(AngelOneApiExecutor.ApiEndpoint.HISTORICAL_CANDLE, 300L);

        long start = System.nanoTime();
        post(server.getAddress().getPort());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        org.junit.jupiter.api.Assertions.assertTrue(elapsedMs >= 280, "an unrelated caller also waited, took " + elapsedMs);
    }

    @Test
    void cooldownOnOneEndpointDoesNotDelayAnother() throws Exception {
        server.createContext("/test", exchange -> respond(exchange, 200, "{}"));
        server.start();
        set("searchRateMs", 0L);
        set("searchRequestsPerSecond", 100);
        set("searchRequestsPerMinute", 100);

        executor.startCooldown(AngelOneApiExecutor.ApiEndpoint.HISTORICAL_CANDLE, 2000L);

        long start = System.nanoTime();
        executor.postJsonForBody(
                AngelOneApiExecutor.ApiEndpoint.SEARCH_SCRIP,
                "http://localhost:" + server.getAddress().getPort() + "/test",
                Map.of(),
                Map.of());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        org.junit.jupiter.api.Assertions.assertTrue(elapsedMs < 1000, "search was not delayed, took " + elapsedMs);
    }

    @Test
    void serverErrorIsRetriedWithoutStartingACooldown() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/test", exchange -> {
            if (calls.incrementAndGet() == 1) {
                respond(exchange, 503, "{}");
            } else {
                respond(exchange, 200, "{}");
            }
        });
        server.start();

        long start = System.nanoTime();
        String result = post(server.getAddress().getPort());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        assertEquals("{}", result);
        assertEquals(2, calls.get());
        org.junit.jupiter.api.Assertions.assertTrue(elapsedMs < 250, "5xx used the short backoff, took " + elapsedMs);
    }

    @Test
    void lowPriorityCallerYieldsToANormalCallerThatIsWaiting() throws Exception {
        server.createContext("/test", exchange -> respond(exchange, 200, "{}"));
        server.start();
        int port = server.getAddress().getPort();

        executor.startCooldown(AngelOneApiExecutor.ApiEndpoint.HISTORICAL_CANDLE, 400L);

        java.util.List<String> order = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        Thread normal = new Thread(() -> {
            post(port);
            order.add("normal");
        });
        Thread low = new Thread(() -> executor.runAtLowPriority(() -> {
            post(port);
            order.add("low");
            return null;
        }));

        normal.start();
        Thread.sleep(50);   // the normal caller is now waiting on the cooldown
        low.start();
        normal.join(5000);
        low.join(5000);

        assertEquals(java.util.List.of("normal", "low"), order);
    }

    @Test
    void lowPriorityCallerRunsFreelyWhenNobodyElseIsWaiting() throws Exception {
        server.createContext("/test", exchange -> respond(exchange, 200, "{}"));
        server.start();

        String result = executor.runAtLowPriority(() -> post(server.getAddress().getPort()));

        assertEquals("{}", result);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void postJsonForBody_shouldRetryRateLimitedRequest() throws Exception {
        AtomicInteger calls = new AtomicInteger();

        server.createContext("/test", exchange -> {
            int call = calls.incrementAndGet();
            int status = call == 1 ? 429 : 200;
            String body = call == 1
                    ? "{\"message\":\"exceeding access rate\"}"
                    : "{}";

            exchange.sendResponseHeaders(status, body.length());

            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body.getBytes());
            }
        });

        server.start();

        String result = executor.postJsonForBody(
                AngelOneApiExecutor.ApiEndpoint.HISTORICAL_CANDLE,
                "http://localhost:" + server.getAddress().getPort() + "/test",
                Map.of(),
                Map.of("request", "test"));

        assertEquals("{}", result);
        assertEquals(2, calls.get());
    }

    @Test
    void executeRawRequest_shouldExecuteGetAndPostDirectly() throws Exception {
        server.createContext("/api/proxy", exchange -> {
            String method = exchange.getRequestMethod();
            String response = "{\"method\":\"" + method + "\"}";
            exchange.sendResponseHeaders(200, response.length());
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(response.getBytes());
            }
        });

        server.start();

        String url = "http://localhost:" + server.getAddress().getPort() + "/api/proxy";

        var postRes = executor.executeRawRequest("POST", url, Map.of("X-Test", "123"), "{\"query\":\"test\"}");
        assertEquals(200, postRes.statusCode());
        assertEquals("{\"method\":\"POST\"}", postRes.body());

        var getRes = executor.executeRawRequest("GET", url, Map.of(), null);
        assertEquals(200, getRes.statusCode());
        assertEquals("{\"method\":\"GET\"}", getRes.body());
    }

    private void set(String name, Object value) throws Exception {
        Field field = AngelOneApiExecutor.class.getDeclaredField(name);
        field.setAccessible(true);

        if (field.getType() == long.class) {
            field.setLong(executor, (Long) value);
        } else if (field.getType() == int.class) {
            field.setInt(executor, (Integer) value);
        } else {
            field.set(executor, value);
        }
    }
}
