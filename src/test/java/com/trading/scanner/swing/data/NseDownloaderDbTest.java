package com.trading.scanner.swing.data;

import com.sun.net.httpserver.HttpServer;
import com.trading.scanner.swing.SwingDbTestBase;
import com.trading.scanner.swing.data.NseDownloader.Source;
import com.trading.scanner.swing.ops.SwingProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** The downloader against a local HTTP server that behaves like NSE on its good and bad days. */
class NseDownloaderDbTest extends SwingDbTestBase {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 26);
    private HttpServer server;
    private Path archive, drop;
    private NseDownloader downloader;
    private final AtomicInteger alwaysFailing = new AtomicInteger(), flaky = new AtomicInteger();
    private final AtomicReference<String> cookieSeen = new AtomicReference<>();
    private volatile byte[] body = "PK-bhavcopy".getBytes(StandardCharsets.UTF_8);

    @BeforeEach
    void setUp() throws Exception {
        archive = Files.createTempDirectory("swing-archive");
        drop = archive.resolve("drop");
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/bhav/", ex -> {
            String name = ex.getRequestURI().getPath();
            int status = 200;
            byte[] out = body;
            if (name.endsWith("20261127.zip")) { status = 404; out = new byte[0]; }
            else if (name.endsWith("20261125.zip")) { alwaysFailing.incrementAndGet(); status = 500; out = new byte[0]; }
            else if (name.endsWith("20261124.zip") && flaky.incrementAndGet() == 1) { status = 503; out = new byte[0]; }
            else if (name.endsWith("20261123.zip")) out = new byte[0];
            ex.sendResponseHeaders(status, out.length == 0 ? -1 : out.length);
            if (out.length > 0) ex.getResponseBody().write(out);
            ex.close();
        });
        server.createContext("/home", ex -> { ex.getResponseHeaders().add("Set-Cookie", "nsit=abc123; Path=/"); ex.sendResponseHeaders(200, -1); ex.close(); });
        server.createContext("/corp", ex -> {
            cookieSeen.set(ex.getRequestHeaders().getFirst("Cookie"));
            byte[] json = "[]".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, json.length);
            ex.getResponseBody().write(json);
            ex.close();
        });
        server.start();
        String base = "http://localhost:" + server.getAddress().getPort();
        var props = new SwingProperties(true, archive.toString(), drop.toString(), base + "/bhav/BhavCopy_%1$tY%1$tm%1$td.zip", base + "/bhav/idx_%1$td%1$tm%1$tY.csv", base + "/bhav/mto_%1$td%1$tm%1$tY.dat",
                base + "/home", base + "/corp?from=%s&to=%s", 2, 0, List.of("EQ"), 0.10, 30, "18:30", "00:30", "07:30", "08:45", 10, 3);
        downloader = new NseDownloader(props, jdbc);
    }

    @AfterEach
    void stop() { server.stop(0); }

    @Test
    void aPublishedFileIsArchivedUnchangedAndRegisteredWithItsChecksum() throws Exception {
        var d = downloader.fetch(Source.BHAVCOPY, DAY).orElseThrow();
        assertFalse(d.alreadyKnown());
        assertEquals(archive.resolve("NSE_BHAVCOPY").resolve("2026").resolve("11").resolve("BhavCopy_20261126.zip"), d.path());
        assertArrayEquals(body, Files.readAllBytes(d.path()));
        var row = jdbc.queryForMap("SELECT source_code, business_date, file_size_bytes, sha256, load_status FROM swing.raw_file_registry WHERE source_file_id = ?", d.fileId());
        assertEquals("NSE_BHAVCOPY", row.get("source_code"));
        assertEquals(body.length, ((Number) row.get("file_size_bytes")).intValue());
        assertEquals(NseDownloader.sha256(body), row.get("sha256"));
        assertEquals("DOWNLOADED", row.get("load_status"));

        var again = downloader.fetch(Source.BHAVCOPY, DAY).orElseThrow();
        assertTrue(again.alreadyKnown());
        assertEquals(d.fileId(), again.fileId());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.raw_file_registry", Integer.class));
    }

    @Test
    void aFileNotPublishedYetIsEmptyAndNotAnError() throws Exception {
        assertTrue(downloader.fetch(Source.BHAVCOPY, LocalDate.of(2026, 11, 27)).isEmpty());
    }

    @Test
    void aServerThatKeepsFailingEndsInAnExceptionAfterTheConfiguredAttempts() {
        assertThrows(IOException.class, () -> downloader.fetch(Source.BHAVCOPY, LocalDate.of(2026, 11, 25)));
        assertEquals(2, alwaysFailing.get());
    }

    @Test
    void aTemporaryFailureIsRetried() throws Exception {
        assertTrue(downloader.fetch(Source.BHAVCOPY, LocalDate.of(2026, 11, 24)).isPresent());
        assertEquals(2, flaky.get());
    }

    @Test
    void anEmptyAnswerIsNeverTreatedAsAFile() {
        assertThrows(IOException.class, () -> downloader.fetch(Source.BHAVCOPY, LocalDate.of(2026, 11, 23)));
    }

    @Test
    void aFileDroppedByHandIsUsedInsteadOfTheDownload() throws Exception {
        Files.createDirectories(drop);
        Files.write(drop.resolve("BhavCopy_20261127.zip"), "PK-by-hand".getBytes(StandardCharsets.UTF_8));
        var d = downloader.fetch(Source.BHAVCOPY, LocalDate.of(2026, 11, 27)).orElseThrow();
        assertEquals("PK-by-hand", Files.readString(d.path()));
    }

    @Test
    void aCorrectedFileKeepsBothVersions() throws Exception {
        var first = downloader.fetch(Source.BHAVCOPY, DAY).orElseThrow();
        body = "PK-corrected".getBytes(StandardCharsets.UTF_8);
        var second = downloader.fetch(Source.BHAVCOPY, DAY).orElseThrow();
        assertNotEquals(first.fileId(), second.fileId());
        assertNotEquals(first.path(), second.path());
        assertTrue(Files.exists(first.path()) && Files.exists(second.path()));
        assertEquals("PK-bhavcopy", Files.readString(first.path()));
        assertEquals("PK-corrected", Files.readString(second.path()));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM swing.raw_file_registry", Integer.class));
    }

    @Test
    void corporateActionsAreFetchedWithTheCookieOfTheHomePage() throws Exception {
        var d = downloader.fetchCorporateActions(DAY.minusDays(1), DAY.plusDays(30), DAY);
        assertEquals("nsit=abc123", cookieSeen.get());
        assertTrue(d.path().getFileName().toString().startsWith("corporate_actions_2026-11-25_2026-12-26"));
        assertEquals("[]", Files.readString(d.path()));
        assertEquals("NSE_CORP_ACTION", jdbc.queryForObject("SELECT source_code FROM swing.raw_file_registry", String.class));
    }

    @Test
    void theCorporateActionSourceHasNoDatedFileUrl() {
        assertThrows(IllegalArgumentException.class, () -> downloader.url(Source.CORPORATE_ACTIONS, DAY));
        assertTrue(downloader.url(Source.INDEX, DAY).endsWith("idx_26112026.csv"));
        assertTrue(downloader.url(Source.DELIVERY, DAY).endsWith("mto_26112026.dat"));
    }

    @Test
    void purgeRemovesOnlyOldLoadedFilesWhoseChecksumStillMatches() throws Exception {
        LocalDate old = DAY.minusYears(4);
        var good = downloader.archive(Source.BHAVCOPY, old, "old-good.zip", "good".getBytes(StandardCharsets.UTF_8));
        var altered = downloader.archive(Source.BHAVCOPY, old, "old-altered.zip", "altered".getBytes(StandardCharsets.UTF_8));
        var notLoaded = downloader.archive(Source.BHAVCOPY, old, "old-notloaded.zip", "notloaded".getBytes(StandardCharsets.UTF_8));
        var recent = downloader.archive(Source.BHAVCOPY, DAY, "recent.zip", "recent".getBytes(StandardCharsets.UTF_8));
        jdbc.update("UPDATE swing.raw_file_registry SET load_status = 'LOADED' WHERE source_file_id IN (?,?,?)", good.fileId(), altered.fileId(), recent.fileId());
        Files.writeString(altered.path(), "tampered");
        assertEquals(1, downloader.purgeOldFiles(DAY));
        assertFalse(Files.exists(good.path()), "old, loaded and unchanged: removed");
        assertTrue(Files.exists(altered.path()), "changed since it was registered: kept for a person to look at");
        assertTrue(Files.exists(notLoaded.path()), "never loaded: kept");
        assertTrue(Files.exists(recent.path()), "inside the retention period: kept");
        assertEquals(0, downloader.purgeOldFiles(DAY), "a second purge finds nothing more");
    }

    private NseDownloader downloaderWith(String bhavUrl, String corpUrl) {
        var props = new SwingProperties(true, archive.toString(), drop.toString(), bhavUrl, "x", "x", "http://localhost:" + server.getAddress().getPort() + "/home", corpUrl, 2, 0, List.of("EQ"), 0.10, 30, "18:30", "00:30", "07:30", "08:45", 10, 3);
        return new NseDownloader(props, jdbc);
    }

    @Test
    void aCorporateActionEndpointThatAnswers404IsAnError() {
        var d = downloaderWith("x", "http://localhost:" + server.getAddress().getPort() + "/bhav/BhavCopy_20261127.zip?from=%s&to=%s");
        var e = assertThrows(IOException.class, () -> d.fetchCorporateActions(DAY, DAY.plusDays(1), DAY));
        assertTrue(e.getMessage().contains("404"), e.getMessage());
    }

    @Test
    void aServerThatCannotBeReachedEndsInAnExceptionAfterTheAttempts() {
        var d = downloaderWith("http://localhost:1/BhavCopy_%1$tY%1$tm%1$td.zip", "x");
        assertThrows(IOException.class, () -> d.fetch(Source.BHAVCOPY, DAY));
    }

    @Test
    void aFileThatCannotBeReadDuringThePurgeIsKeptAndTheWeeklyJobGoesOn() throws Exception {
        Path folder = Files.createDirectories(archive.resolve("not-a-file"));
        jdbc.update("INSERT INTO swing.raw_file_registry (source_code, business_date, file_path, file_size_bytes, sha256, load_status) VALUES ('NSE_BHAVCOPY', ?, ?, 1, 'x', 'LOADED')", DAY.minusYears(5), folder.toString());
        assertEquals(0, downloader.purgeOldFiles(DAY));
        assertTrue(Files.exists(folder));
    }
}
