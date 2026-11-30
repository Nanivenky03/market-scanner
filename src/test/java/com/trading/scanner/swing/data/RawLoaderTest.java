package com.trading.scanner.swing.data;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Parsers run against real NSE files of 2026-11-26 saved under src/test/resources/swing. */
class RawLoaderTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 26);
    private static final Set<String> SERIES = Set.of("EQ", "BE", "BZ", "SM", "ST");

    private static InputStream res(String name) {
        return RawLoaderTest.class.getResourceAsStream("/swing/" + name);
    }

    @Test
    void bhavcopyKeepsOnlyConfiguredSeriesAndReadsPrices() throws IOException {
        var rows = RawLoader.parseBhavcopy(res("BhavCopy_NSE_CM_0_0_0_20261126_F_0000.csv.zip"), DAY, SERIES);
        assertTrue(rows.size() > 3000 && rows.size() < 3700, "rows " + rows.size());
        assertTrue(rows.stream().allMatch(r -> SERIES.contains(r.series()) && r.date().equals(DAY)));
        var nifty = rows.stream().filter(r -> r.symbol().equals("NIFTYBEES")).findFirst().orElseThrow();
        assertEquals("EQ", nifty.series());
        assertTrue(nifty.close().signum() > 0 && nifty.volume() > 0 && nifty.isin().startsWith("INF"));
        assertTrue(RawLoader.bhavcopyProblems(rows, 0, 0.10).isEmpty());
    }

    @Test
    void bhavcopyOfAnotherDateIsRejected() {
        assertThrows(IOException.class, () -> RawLoader.parseBhavcopy(res("BhavCopy_NSE_CM_0_0_0_20261126_F_0000.csv.zip"), DAY.plusDays(1), SERIES));
    }

    @Test
    void bhavcopyWithChangedColumnsIsRejected() throws IOException {
        var out = new java.io.ByteArrayOutputStream();
        try (var z = new java.util.zip.ZipOutputStream(out)) {
            z.putNextEntry(new java.util.zip.ZipEntry("x.csv"));
            z.write("Date,Sym,Px\n2026-11-26,A,1\n".getBytes());
            z.closeEntry();
        }
        assertThrows(IOException.class, () -> RawLoader.parseBhavcopy(new ByteArrayInputStream(out.toByteArray()), DAY, SERIES));
    }

    @Test
    void validationFlagsRowCountDropMissingBenchmarkAndBadPrices() throws IOException {
        var rows = RawLoader.parseBhavcopy(res("BhavCopy_NSE_CM_0_0_0_20261126_F_0000.csv.zip"), DAY, SERIES);
        assertFalse(RawLoader.bhavcopyProblems(rows, rows.size() * 2L, 0.10).isEmpty(), "half the usual rows must fail");
        assertTrue(RawLoader.bhavcopyProblems(rows, rows.size() + 100L, 0.10).isEmpty(), "small change is fine");
        assertFalse(RawLoader.bhavcopyProblems(rows.stream().filter(r -> !r.symbol().equals("NIFTYBEES")).toList(), 0, 0.10).isEmpty());
        var r0 = rows.get(0);
        var bad = new RawLoader.StockPrice(r0.date(), "BAD", "EQ", null, null, null, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.TEN, null, null, 1, null, null);
        assertTrue(RawLoader.bhavcopyProblems(List.of(r0, bad), 0, 0.10).stream().anyMatch(p -> p.contains("close outside")));
        assertEquals(List.of("no rows"), RawLoader.bhavcopyProblems(List.of(), 0, 0.10));
    }

    @Test
    void indexFileHasNifty50AndAllIndexes() throws IOException {
        var rows = RawLoader.parseIndex(res("ind_close_all_26112026.csv"));
        assertTrue(rows.size() > 100);
        var nifty = rows.stream().filter(r -> r.name().equals("Nifty 50")).findFirst().orElseThrow();
        assertEquals(DAY, nifty.date());
        assertEquals(0, new BigDecimal("25884.5").compareTo(nifty.close()));
        assertTrue(rows.stream().anyMatch(r -> r.name().equals("India VIX")));
    }

    @Test
    void indexHeaderChangeIsRejected() {
        assertThrows(IOException.class, () -> RawLoader.parseIndex(new ByteArrayInputStream("Name,Date\nx,y\n".getBytes())));
    }

    @Test
    void deliveryFileReadsDateAndQuantities() throws IOException {
        var rows = RawLoader.parseDelivery(res("MTO_26112026.DAT"));
        assertTrue(rows.size() > 3000);
        assertTrue(rows.stream().allMatch(r -> r.date().equals(DAY)));
        assertTrue(rows.stream().anyMatch(r -> r.symbol().equals("RELIANCE") && r.series().equals("EQ") && r.deliveredQty() > 0));
    }

    @Test
    void announcementsReadSplitBonusAndDividendRows() throws IOException {
        var rows = RawLoader.parseAnnouncements(res("corporate_actions_sample.json"));
        assertEquals(5, rows.size());
        var techm = rows.stream().filter(r -> r.symbol().equals("TECHM")).findFirst().orElseThrow();
        assertEquals("Bonus 1:1", techm.subject());
        assertEquals(LocalDate.of(2026, 11, 30), techm.exDate());
        assertEquals("INE669C01028", techm.isin());
    }

    @Test
    void announcementsThatAreNotAListAreRejected() {
        assertThrows(IOException.class, () -> RawLoader.parseAnnouncements(new ByteArrayInputStream("{\"error\":\"blocked\"}".getBytes())));
    }

    @Test
    void csvSplitterKeepsQuotedCommas() {
        assertEquals(List.of("a", "b,c", "d"), RawLoader.csvLine("a,\"b,c\",d"));
    }

    private static byte[] zip(String csv) throws IOException {
        var out = new java.io.ByteArrayOutputStream();
        try (var z = new java.util.zip.ZipOutputStream(out)) { z.putNextEntry(new java.util.zip.ZipEntry("x.csv")); z.write(csv.getBytes(java.nio.charset.StandardCharsets.UTF_8)); z.closeEntry(); }
        return out.toByteArray();
    }

    @Test
    void optionalBhavcopyColumnsMayBeAbsentAndBlankLinesAreSkipped() throws IOException {
        var rows = RawLoader.parseBhavcopy(new ByteArrayInputStream(zip("TradDt,TckrSymb,SctySrs,ISIN,OpnPric,HghPric,LwPric,ClsPric,TtlTradgVol,TtlTrfVal\n\n2026-11-26,AAA,EQ,,10,11,9,10,100,1000\n")), DAY, SERIES);
        assertEquals(1, rows.size());
        var r = rows.get(0);
        assertNull(r.isin());
        assertNull(r.instrumentId());
        assertNull(r.name());
        assertNull(r.last());
        assertNull(r.prevClose());
        assertNull(r.trades());
        assertEquals(100, r.volume());
    }

    @Test
    void rowsWithoutAPositivePriceAreReported() {
        var zero = new RawLoader.StockPrice(DAY, "ZERO", "EQ", null, null, null, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, null, null, 1, null, null);
        var noOpen = new RawLoader.StockPrice(DAY, "NOOPEN", "EQ", null, null, null, null, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, null, null, 1, null, null);
        var problems = RawLoader.bhavcopyProblems(List.of(zero, noOpen), 0, 0.10);
        assertTrue(problems.stream().anyMatch(p -> p.equals("2 rows without a positive price")), problems.toString());
    }

    @Test
    void anIndexFileMayHaveBlankLinesAndAnnouncementsMayLackARecordDate() throws IOException {
        var rows = RawLoader.parseIndex(new ByteArrayInputStream(("Index Name,Index Date,Open Index Value,High Index Value,Low Index Value,Closing Index Value,Points Change,Change(%),Volume,Turnover (Rs. Cr.),P/E,P/B,Div Yield\n\nNifty 50,26-11-2026,1,1,1,1,0,0,-,-,-,-,-\n").getBytes()));
        assertEquals(1, rows.size());
        var ann = RawLoader.parseAnnouncements(new ByteArrayInputStream("[{\"symbol\":\"A\",\"subject\":\"Bonus 1:1\",\"exDate\":\"30-nov-2026\",\"recDate\":\"-\"}]".getBytes()));
        assertNull(ann.get(0).recordDate());
        assertEquals(LocalDate.of(2026, 11, 30), ann.get(0).exDate());
    }
}
