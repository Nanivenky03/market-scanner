package com.trading.scanner.swing.data;

import com.trading.scanner.swing.SwingDbTestBase;
import com.trading.scanner.swing.data.NseDownloader.Download;
import com.trading.scanner.swing.data.NseDownloader.Source;
import com.trading.scanner.swing.ops.SwingProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** What happens to files that are broken, wrong or from another day: nothing reaches the raw tables and the reason is kept. */
class RawLoaderDbTest extends SwingDbTestBase {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 26);
    private RawLoader loader;
    private NseDownloader downloader;
    private Path dir;

    @BeforeEach
    void setUp() throws Exception {
        dir = Files.createTempDirectory("swing-loader");
        var props = new SwingProperties(true, dir.toString(), dir.resolve("drop").toString(), "", "", "", "", "", 1, 0, List.of("EQ", "BE", "BZ", "SM", "ST"), 0.10, 30, "18:30", "00:30", "07:30", "08:45", 10, 3);
        downloader = new NseDownloader(props, jdbc);
        loader = new RawLoader(jdbc, props);
    }

    private Download file(Source source, String name, byte[] content) throws IOException {
        return downloader.archive(source, DAY, name, content);
    }

    private static byte[] zip(String csv) throws IOException {
        var out = new java.io.ByteArrayOutputStream();
        try (var z = new ZipOutputStream(out)) { z.putNextEntry(new ZipEntry("x.csv")); z.write(csv.getBytes(StandardCharsets.UTF_8)); z.closeEntry(); }
        return out.toByteArray();
    }

    private String status(Download d) { return jdbc.queryForObject("SELECT load_status FROM swing.raw_file_registry WHERE source_file_id = ?", String.class, d.fileId()); }

    private String reason(Download d) { return jdbc.queryForObject("SELECT reject_reason FROM swing.raw_file_registry WHERE source_file_id = ?", String.class, d.fileId()); }

    @Test
    void anUnreadableBhavcopyIsRejectedAndNothingIsLoaded() throws Exception {
        var d = file(Source.BHAVCOPY, "bad.zip", "this is not a zip".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> loader.loadBhavcopy(d));
        assertEquals("REJECTED", status(d));
        assertTrue(reason(d).startsWith("unreadable"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.raw_nse_stock_prices", Integer.class));
    }

    @Test
    void aBhavcopyOfAnotherDayIsRejected() throws Exception {
        var d = file(Source.BHAVCOPY, "other-day.zip", zip("TradDt,TckrSymb,SctySrs,ISIN,OpnPric,HghPric,LwPric,ClsPric,TtlTradgVol,TtlTrfVal\n2026-11-25,AAA,EQ,INE1,1,1,1,1,1,1\n"));
        assertThrows(IOException.class, () -> loader.loadBhavcopy(d));
        assertEquals("REJECTED", status(d));
    }

    @Test
    void aBhavcopyThatFailsTheSanityChecksIsRejectedWithTheReasons() throws Exception {
        var d = file(Source.BHAVCOPY, "no-nifty.zip", zip("TradDt,TckrSymb,SctySrs,ISIN,FinInstrmId,FinInstrmNm,OpnPric,HghPric,LwPric,ClsPric,LastPric,PrvsClsgPric,TtlTradgVol,TtlTrfVal,TtlNbOfTxsExctd\n"
                + "2026-11-26,AAA,EQ,INE1,1,A,10,11,9,10,10,10,100,1000,5\n"));
        var e = assertThrows(IOException.class, () -> loader.loadBhavcopy(d));
        assertTrue(e.getMessage().contains("NIFTYBEES missing"), e.getMessage());
        assertEquals("REJECTED", status(d));
        assertTrue(reason(d).contains("NIFTYBEES missing"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.raw_nse_stock_prices", Integer.class));
    }

    @Test
    void aGoodBhavcopyIsLoadedOnceAndRegistersTheSecurities() throws Exception {
        byte[] content = zip("TradDt,TckrSymb,SctySrs,ISIN,FinInstrmId,FinInstrmNm,OpnPric,HghPric,LwPric,ClsPric,LastPric,PrvsClsgPric,TtlTradgVol,TtlTrfVal,TtlNbOfTxsExctd\n"
                + "2026-11-26,NIFTYBEES,EQ,INF1,7,Nifty BeES,270,271,269,270,270,269,1000,270000,50\n"
                + "2026-11-26,AAA,EQ,INE1,1,A Ltd,10,11,9,10,10,10,100,1000,5\n"
                + "2026-11-26,FUTX,FO,INE2,2,Not a stock series,10,11,9,10,10,10,100,1000,5\n");
        var d = file(Source.BHAVCOPY, "good.zip", content);
        assertEquals(2, loader.loadBhavcopy(d), "the series that are not configured are ignored");
        assertEquals("LOADED", status(d));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM swing.symbol_config", Integer.class));
        assertEquals("A Ltd", jdbc.queryForObject("SELECT security_name FROM swing.symbol_config WHERE current_symbol = 'AAA'", String.class));
        assertEquals(0, loader.previousRowCount(LocalDate.of(2026, 11, 20)), "no earlier day: nothing to compare with");
        assertEquals(2, loader.previousRowCount(LocalDate.of(2026, 11, 27)));
    }

    @Test
    void historyLoadedBeforeTheFirstNightIsNotUsedToJudgeTheFirstFile() throws Exception {
        for (int i = 1; i <= 3; i++) price("AAA", DAY.minusDays(i), 10, 11, 9, 10, 1000, 1_000_000);      // the history: a few rows, no registered file
        assertEquals(0, loader.previousRowCount(DAY), "nothing was loaded by the pipeline yet: nothing to compare with");
    }

    private static final String HEADER = "TradDt,TckrSymb,SctySrs,ISIN,FinInstrmId,FinInstrmNm,OpnPric,HghPric,LwPric,ClsPric,LastPric,PrvsClsgPric,TtlTradgVol,TtlTrfVal,TtlNbOfTxsExctd\n";

    @Test
    void aThinSpecialSessionIsSkippedNotRejectedAndNothingIsLoaded() throws Exception {
        for (int i = 1; i <= 6; i++) price("AAA", DAY.minusDays(i), 10, 11, 9, 10, 1000, 1_000_000);
        var d = file(Source.BHAVCOPY, "muhurat.zip", zip(HEADER + "2026-11-26,NIFTYBEES,EQ,INF1,7,Nifty BeES,270,271,269,270,270,269,10,2700,5\n"));
        assertEquals(0, loader.loadBhavcopy(d));
        assertEquals("SKIPPED", status(d));
        assertTrue(reason(d).contains("thin special session"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.raw_nse_stock_prices WHERE trade_date = ?", Integer.class, DAY));
    }

    @Test
    void aFullDayAfterQuietDaysIsNotMistakenForASpecialSession() throws Exception {
        for (int i = 1; i <= 6; i++) { price("AAA", DAY.minusDays(i), 10, 11, 9, 10, 1000, 500); price("NIFTYBEES", DAY.minusDays(i), 10, 11, 9, 10, 1000, 500); }
        var d = file(Source.BHAVCOPY, "normal.zip", zip(HEADER + "2026-11-26,NIFTYBEES,EQ,INF1,7,Nifty BeES,270,271,269,270,270,269,1000,300000,50\n"
                + "2026-11-26,AAA,EQ,INE1,1,A Ltd,10,11,9,10,10,10,100,1000,5\n"));
        assertEquals(2, loader.loadBhavcopy(d));
        assertEquals("LOADED", status(d));
    }

    @Test
    void aFundIsToldFromACompanyByTheIsinNotBySymbolText() {
        assertEquals("ETF", RawLoader.securityType("LIQUIDCASE", "INF0R8F01034"));
        assertEquals("ETF", RawLoader.securityType("XYZ", "INF999"));
        assertEquals("EQUITY", RawLoader.securityType("BEESLTD", "INE123A01010"), "a company whose ticker contains BEES is still a company");
        assertEquals("EQUITY", RawLoader.securityType("ETFCORP", "INE123A01010"));
        assertEquals("EQUITY", RawLoader.securityType("TATAMTRDVR", "IN9155A01020"));
        assertEquals("ETF", RawLoader.securityType("NIFTYBEES", null), "no ISIN: the symbol is all there is");
        assertEquals("EQUITY", RawLoader.securityType("INFY", null));
    }

    @Test
    void newSecuritiesAreTypedByIsinAndWrongTypesFromEarlierLoadsAreCorrectedUnlessHeld() {
        jdbc.update("INSERT INTO swing.raw_nse_stock_prices (trade_date, symbol, series, isin, open_price, high_price, low_price, close_price, volume) VALUES (?,'BEESLTD','EQ','INE0AA01011',1,1,1,1,1), (?,'GOLDFUND','EQ','INF0AA01011',1,1,1,1,1)", DAY, DAY);
        jdbc.update("INSERT INTO swing.symbol_config (current_symbol, current_isin, security_type, current_series) VALUES ('LIQUIDCASE','INF0R8F01034','EQUITY','EQ'), ('HELDFUND','INF0R8F01099','EQUITY','EQ'), ('WRONGETF','INE0AA01099','ETF','EQ')");
        long strategy = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config LIMIT 1", Long.class);
        long pf = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date) VALUES (?, 'T', 'PAPER', 1, '2026-01-01') RETURNING portfolio_id", Long.class, strategy);
        jdbc.update("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?, (SELECT security_id FROM swing.symbol_config WHERE current_symbol = 'HELDFUND'), 'OPEN', 1, 1, '2026-01-05')", pf);
        loader.registerSecurities(DAY);
        java.util.function.Function<String, String> type = s -> jdbc.queryForObject("SELECT security_type FROM swing.symbol_config WHERE current_symbol = ?", String.class, s);
        assertEquals("EQUITY", type.apply("BEESLTD"));
        assertEquals("ETF", type.apply("GOLDFUND"));
        assertEquals("ETF", type.apply("LIQUIDCASE"), "typed as a stock by an earlier load, corrected");
        assertEquals("EQUITY", type.apply("WRONGETF"));
        assertEquals("EQUITY", type.apply("HELDFUND"), "a security a portfolio holds is never retyped under it");
    }

    @Test
    void thinSessionRule() {
        assertFalse(RawLoader.isThinSession(1, List.of(100.0, 100.0, 100.0, 100.0)), "fewer than five earlier days: never skipped");
        assertTrue(RawLoader.isThinSession(24, List.of(100.0, 100.0, 100.0, 100.0, 100.0)));
        assertFalse(RawLoader.isThinSession(25, List.of(100.0, 100.0, 100.0, 100.0, 100.0)));
        assertTrue(RawLoader.isThinSession(10, List.of(100.0, 100.0, 100.0, 100.0, 100.0, 100.0)), "even count: median of the middle two");
        assertFalse(RawLoader.isThinSession(0, List.of(0.0, 0.0, 0.0, 0.0, 0.0)), "no earlier turnover to compare with");
        assertFalse(RawLoader.isThinSession(60, List.of(1.0, 1000.0, 100.0, 90.0, 110.0)), "the median, not the mean");
    }

    @Test
    void anIndexFileWithoutNiftyFiftyForTheDayIsRejected() throws Exception {
        var d = file(Source.INDEX, "idx.csv", ("Index Name,Index Date,Open Index Value,High Index Value,Low Index Value,Closing Index Value,Points Change,Change(%),Volume,Turnover (Rs. Cr.),P/E,P/B,Div Yield\n"
                + "Nifty Bank,26-11-2026,1,1,1,1,0,0,-,-,-,-,-\n").getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> loader.loadIndex(d));
        assertEquals("REJECTED", status(d));
        assertTrue(reason(d).contains("no Nifty 50 row"));
    }

    @Test
    void aGoodIndexFileLoadsAndDashesBecomeNulls() throws Exception {
        var d = file(Source.INDEX, "idx-good.csv", ("Index Name,Index Date,Open Index Value,High Index Value,Low Index Value,Closing Index Value,Points Change,Change(%),Volume,Turnover (Rs. Cr.),P/E,P/B,Div Yield\n"
                + "Nifty 50,26-11-2026,25800,25900,25700,25884.5,65.25,.25,385243235,36460.06,21.08,3.18,1.32\n"
                + "India VIX,26-11-2026,17.67,17.9,16.68,16.84,-0.84,-4.73,-,-,-,-,-\n").getBytes(StandardCharsets.UTF_8));
        assertEquals(2, loader.loadIndex(d));
        assertNull(jdbc.queryForList("SELECT volume FROM swing.raw_nse_index WHERE index_name = 'India VIX'", Long.class).get(0));
        assertEquals("LOADED", status(d));
    }

    @Test
    void aBrokenIndexFileIsRejectedAsUnreadable() throws Exception {
        var d = file(Source.INDEX, "idx-bad.csv", "Name,Date\nx,y\n".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> loader.loadIndex(d));
        assertTrue(reason(d).startsWith("unreadable"));
    }

    @Test
    void aDeliveryFileOfAnotherDayOrWithoutRowsIsRejected() throws Exception {
        var other = file(Source.DELIVERY, "mto-other.dat", ("Security Wise Delivery Position\n10,MTO,25112026,1,1\nTrade Date <25-NOV-2026>,Settlement Type <N>\nRecord Type,Sr No,Name,Qty,Del,Pct\n20,1,AAA,EQ,100,50,50.00\n").getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> loader.loadDelivery(other));
        assertEquals("REJECTED", status(other));
        var empty = file(Source.DELIVERY, "mto-empty.dat", "Security Wise Delivery Position\nTrade Date <26-NOV-2026>,Settlement Type <N>\n".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> loader.loadDelivery(empty));
        var undated = file(Source.DELIVERY, "mto-undated.dat", "20,1,AAA,EQ,100,50,50.00\n".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> loader.loadDelivery(undated));
        assertTrue(reason(undated).startsWith("unreadable"));
    }

    @Test
    void aGoodDeliveryFileLoads() throws Exception {
        var d = file(Source.DELIVERY, "mto-good.dat", ("Security Wise Delivery Position\n10,MTO,26112026,1,1\nTrade Date <26-NOV-2026>,Settlement Type <N>\nRecord Type,Sr No,Name,Qty,Del,Pct\n20,1,AAA,EQ,100,50,50.00\n20,2,BBB,BE,10,10,100.00\n").getBytes(StandardCharsets.UTF_8));
        assertEquals(2, loader.loadDelivery(d));
        assertEquals(50.0, jdbc.queryForObject("SELECT delivery_pct::float8 FROM swing.raw_nse_delivery WHERE symbol = 'AAA'", Double.class), 1e-9);
    }

    @Test
    void aCorporateActionResponseThatIsNotAListIsRejected() throws Exception {
        var d = file(Source.CORPORATE_ACTIONS, "ca-bad.json", "{\"error\":\"blocked\"}".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> loader.loadAnnouncements(d));
        assertEquals("REJECTED", status(d));
    }

    @Test
    void announcementsAreStoredOnceAndDatesThatAreMissingAreSkipped() throws Exception {
        var d = file(Source.CORPORATE_ACTIONS, "ca-good.json", ("[{\"symbol\":\"AAA\",\"isin\":\"INE1\",\"series\":\"EQ\",\"comp\":\"A Ltd\",\"subject\":\"Bonus 1:1\",\"faceVal\":\"10\",\"exDate\":\"30-Nov-2026\",\"recDate\":\"30-Nov-2026\"},"
                + "{\"symbol\":\"BBB\",\"subject\":\"Dividend\",\"exDate\":\"-\"}]").getBytes(StandardCharsets.UTF_8));
        assertEquals(1, loader.loadAnnouncements(d));
        assertEquals(1, loader.loadAnnouncements(d), "loading it again adds nothing");
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.raw_nse_corporate_actions", Integer.class));
    }

    @Test
    void aSymbolThatReturnsAfterALongBreakWithTheSameIsinIsTheSameSecurityRenamedBack() throws Exception {
        jdbc.update("INSERT INTO swing.raw_nse_stock_prices (trade_date, symbol, series, isin, open_price, high_price, low_price, close_price, volume) VALUES ('2026-01-05','OLD','EQ','INE9',1,1,1,1,1)");
        loader.registerSecurities(LocalDate.of(2026, 1, 5));
        jdbc.update("INSERT INTO swing.raw_nse_stock_prices (trade_date, symbol, series, isin, open_price, high_price, low_price, close_price, volume) VALUES ('2026-11-02','NEW','EQ','INE9',1,1,1,1,1)");
        loader.registerSecurities(LocalDate.of(2026, 11, 2));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.symbol_config", Integer.class));
        assertEquals("NEW", jdbc.queryForObject("SELECT current_symbol FROM swing.symbol_config", String.class));
    }

    @Test
    void blankLinesAreIgnoredAndASecurityWithoutAnIsinIsRegisteredOnce() throws Exception {
        var d = file(Source.BHAVCOPY, "blank.zip", zip("TradDt,TckrSymb,SctySrs,ISIN,OpnPric,HghPric,LwPric,ClsPric,TtlTradgVol,TtlTrfVal\n\n2026-11-26,NIFTYBEES,EQ,INF1,270,271,269,270,1000,270000\n2026-11-26,NOISIN,EQ,,10,11,9,10,100,1000\n"));
        assertEquals(2, loader.loadBhavcopy(d));
        assertNull(jdbc.queryForObject("SELECT current_isin FROM swing.symbol_config WHERE current_symbol = 'NOISIN'", String.class));
        loader.registerSecurities(DAY.plusDays(1));
        loader.registerSecurities(DAY);
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.symbol_config WHERE current_symbol = 'NOISIN'", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.symbol_config_history WHERE symbol = 'NOISIN'", Integer.class));
    }

    @Test
    void anAnnouncementWithoutARecordDateIsStored() throws Exception {
        var d = file(Source.CORPORATE_ACTIONS, "ca-norec.json", "[{\"symbol\":\"AAA\",\"subject\":\"Bonus 1:1\",\"exDate\":\"30-Nov-2026\",\"recDate\":\"-\"}]".getBytes(StandardCharsets.UTF_8));
        assertEquals(1, loader.loadAnnouncements(d));
        assertNull(jdbc.queryForObject("SELECT record_date FROM swing.raw_nse_corporate_actions", java.sql.Date.class));
    }

    @Test
    void anIndexFileWithBlankLinesLoads() throws Exception {
        var d = file(Source.INDEX, "idx-blank.csv", ("Index Name,Index Date,Open Index Value,High Index Value,Low Index Value,Closing Index Value,Points Change,Change(%),Volume,Turnover (Rs. Cr.),P/E,P/B,Div Yield\n\nNifty 50,26-11-2026,1,1,1,1,0,0,-,-,-,-,-\n\n").getBytes(StandardCharsets.UTF_8));
        assertEquals(1, loader.loadIndex(d));
    }
}
