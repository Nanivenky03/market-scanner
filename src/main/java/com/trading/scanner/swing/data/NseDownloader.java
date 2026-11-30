package com.trading.scanner.swing.data;

import com.trading.scanner.swing.ops.SwingProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Downloads NSE files, keeps an unchanged copy in the archive folder and registers it (with SHA-256) in raw_file_registry.
 * A 404 means "not published yet" and returns empty. Anything else that fails after the configured attempts throws.
 * If a file is put by hand into the manual-drop folder under its NSE file name it is used instead of the download.
 */
@Slf4j
@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class NseDownloader {

    public enum Source {
        BHAVCOPY("NSE_BHAVCOPY"), INDEX("NSE_INDEX_CLOSE"), DELIVERY("NSE_DELIVERY"), CORPORATE_ACTIONS("NSE_CORP_ACTION");
        public final String code;
        Source(String code) { this.code = code; }
    }

    /** A registered archive file. */
    public record Download(Source source, LocalDate businessDate, Path path, long fileId, boolean alreadyKnown) {}

    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64)";

    private final SwingProperties props;
    private final JdbcTemplate jdbc;
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
            .cookieHandler(new CookieManager()).connectTimeout(Duration.ofSeconds(20)).build();

    public NseDownloader(SwingProperties props, JdbcTemplate jdbc) {
        this.props = props;
        this.jdbc = jdbc;
    }

    String url(Source source, LocalDate date) {
        return String.format(switch (source) {
            case BHAVCOPY -> props.bhavcopyUrl();
            case INDEX -> props.indexUrl();
            case DELIVERY -> props.deliveryUrl();
            default -> throw new IllegalArgumentException("not a dated file: " + source);
        }, date);
    }

    /** Fetches the file of a trading day; empty when NSE has not published it (yet). */
    public Optional<Download> fetch(Source source, LocalDate date) throws IOException, InterruptedException {
        String url = url(source, date);
        String name = url.substring(url.lastIndexOf('/') + 1);
        Path dropped = Path.of(props.manualDropDir()).resolve(name);
        byte[] body = Files.exists(dropped) ? Files.readAllBytes(dropped) : get(url, null);
        return body == null ? Optional.empty() : Optional.of(archive(source, date, name, body));
    }

    /** Corporate actions announced for an ex-date window; the response is archived as JSON under the fetch date. */
    public Download fetchCorporateActions(LocalDate from, LocalDate to, LocalDate fetchDate) throws IOException, InterruptedException {
        var f = java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy");
        byte[] body = get(String.format(props.corporateActionUrl(), from.format(f), to.format(f)), props.nseHomeUrl());
        if (body == null) throw new IOException("NSE corporate actions endpoint returned 404");
        return archive(Source.CORPORATE_ACTIONS, fetchDate, "corporate_actions_" + from + "_" + to + ".json", body);
    }

    /** Returns the body, or null on 404. With a cookie page the home page is opened first (NSE's API refuses calls without its cookies). */
    private byte[] get(String url, String cookiePage) throws IOException, InterruptedException {
        IOException last = null;
        for (int attempt = 1; attempt <= props.httpAttempts(); attempt++) {
            try {
                if (cookiePage != null) send(cookiePage);
                var res = send(url);
                if (res.statusCode() == 404) return null;
                if (res.statusCode() == 200 && res.body().length > 0) return res.body();
                last = new IOException("HTTP " + res.statusCode() + " (" + res.body().length + " bytes) from " + url);
            } catch (IOException e) {
                last = e;
            }
            log.warn("NSE download attempt {}/{} failed: {}", attempt, props.httpAttempts(), last.getMessage());
            if (attempt < props.httpAttempts()) Thread.sleep(Duration.ofSeconds(props.httpBackoffSeconds()).toMillis());
        }
        throw last;
    }

    private HttpResponse<byte[]> send(String url) throws IOException, InterruptedException {
        return http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(90))
                .header("User-Agent", USER_AGENT).header("Referer", props.nseHomeUrl())
                // NSE's announcement API answers 403 to a request without an Accept header (found in the deployment rehearsal 2026-11-30)
                .header("Accept", "application/json, text/plain, */*").header("Accept-Language", "en-US,en;q=0.9").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    Download archive(Source source, LocalDate date, String name, byte[] body) throws IOException {
        String sha = sha256(body);
        Path dir = Path.of(props.archiveDir(), source.code, String.valueOf(date.getYear()), String.format("%02d", date.getMonthValue()));
        Files.createDirectories(dir);
        Path file = dir.resolve(name);
        if (Files.exists(file) && !sha256(Files.readAllBytes(file)).equals(sha)) {
            file = dir.resolve(name + "." + sha.substring(0, 8));   // NSE corrected a published file: keep both versions
        }
        if (!Files.exists(file)) {
            Path tmp = Files.createTempFile(dir, "dl", ".tmp");
            Files.write(tmp, body);
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
        }
        var existing = jdbc.queryForList("SELECT source_file_id FROM swing.raw_file_registry WHERE source_code=? AND business_date=? AND sha256=?", Long.class, source.code, date, sha);
        if (!existing.isEmpty()) return new Download(source, date, file, existing.get(0), true);
        long id = jdbc.queryForObject("INSERT INTO swing.raw_file_registry (source_code, business_date, file_path, file_size_bytes, sha256) VALUES (?,?,?,?,?) RETURNING source_file_id",
                Long.class, source.code, date, file.toString(), (long) body.length, sha);
        return new Download(source, date, file, id, false);
    }

    /**
     * Deletes archive files older than the retention period. A file is removed only if the registry says it was LOADED and the copy on disk still
     * has the recorded checksum (so a file that was never loaded, or was altered, is kept for a person to look at). Returns the number removed.
     */
    public int purgeOldFiles(LocalDate today) {
        int removed = 0;
        for (var f : jdbc.queryForList("SELECT file_path, sha256 FROM swing.raw_file_registry WHERE load_status = 'LOADED' AND business_date < ?", java.sql.Date.valueOf(today.minusYears(props.rawFileRetentionYears())))) {
            Path file = Path.of((String) f.get("file_path"));
            try {
                if (Files.exists(file) && sha256(Files.readAllBytes(file)).equals(f.get("sha256"))) { Files.delete(file); removed++; }
            } catch (IOException e) {
                log.warn("Could not purge {}: {}", file, e.getMessage());
            }
        }
        return removed;
    }

    static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
