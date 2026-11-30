package com.trading.scanner.swing.ops;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SwingHeartbeatTest {

    @Test
    void withoutAnUrlThereIsNothingToDoAndThatIsFine() {
        var h = new SwingHeartbeat("  ");
        assertFalse(h.configured());
        assertTrue(h.ping());
        assertTrue(new SwingHeartbeat(null).ping());
    }

    @Test
    void aSuccessAnswerIsAPingAnErrorOrAnUnreachableMonitorIsNot() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", ex -> { hits.incrementAndGet(); ex.sendResponseHeaders(200, -1); ex.close(); });
        server.createContext("/bad", ex -> { ex.sendResponseHeaders(500, -1); ex.close(); });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            assertTrue(new SwingHeartbeat(base + "/ok").configured());
            assertTrue(new SwingHeartbeat(base + "/ok").ping());
            assertEquals(1, hits.get());
            assertFalse(new SwingHeartbeat(base + "/bad").ping());
        } finally {
            server.stop(0);
        }
        assertFalse(new SwingHeartbeat("http://127.0.0.1:1/never").ping());
        assertFalse(new SwingHeartbeat("not a url").ping());
    }
}
