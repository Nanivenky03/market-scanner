package com.trading.scanner.swing.ops;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * The swing dead-man's switch: a ping to an outside monitor (a healthchecks-style URL) once a day, after the night is finished and the summary mail went out, and on days the
 * market is closed at the same hour. If the application, the laptop or the night is down, the ping does not come and the monitor raises the alarm. Without a URL it does nothing.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class SwingHeartbeat {

    private final String url;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public SwingHeartbeat(@Value("${monitoring.swing.heartbeat.url:}") String url) {
        this.url = url == null ? "" : url.trim();
    }

    public boolean configured() { return !url.isBlank(); }

    /** True when the monitor answered with a success status. No URL: true (nothing to do). */
    public boolean ping() {
        if (url.isBlank()) return true;
        try {
            var res = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.discarding());
            return res.statusCode() / 100 == 2;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            log.warn("Swing heartbeat ping failed: {}", e.getMessage());
            return false;
        }
    }
}
