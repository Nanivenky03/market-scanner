package com.trading.scanner.swing.data;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.scanner.swing.ops.SwingProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipInputStream;

/**
 * Parses the downloaded NSE files and inserts them unchanged into the raw tables (insert-only, ON CONFLICT DO NOTHING, so loading a
 * file twice is harmless). Parsing is done by static methods that touch neither the database nor the network.
 */
@Component
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class RawLoader {

    public record StockPrice(LocalDate date, String symbol, String series, String isin, Long instrumentId, String name,
                             BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close, BigDecimal last, BigDecimal prevClose,
                             long volume, BigDecimal tradedValue, Long trades) {}
    public record IndexValue(LocalDate date, String name, BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close, BigDecimal change,
                             BigDecimal changePct, Long volume, BigDecimal turnoverCr, BigDecimal pe, BigDecimal pb, BigDecimal dividendYield) {}
    public record Delivery(LocalDate date, String symbol, String series, Long tradedQty, Long deliveredQty, BigDecimal pct) {}
    public record Announcement(String symbol, String isin, String series, String company, String subject, String faceValue, LocalDate exDate, LocalDate recordDate) {}

    private static final DateTimeFormatter DMY = DateTimeFormatter.ofPattern("dd-MM-yyyy");
    private static final DateTimeFormatter D_MON_Y = new java.time.format.DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("dd-MMM-yyyy").toFormatter(Locale.ENGLISH);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final SwingProperties props;

    public RawLoader(JdbcTemplate jdbc, SwingProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    // ------------------------------------------------------------------ parsing (pure)

    static List<String> csvLine(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        for (char ch : line.toCharArray()) {
            if (ch == '"') quoted = !quoted;
            else if (ch == ',' && !quoted) { out.add(cur.toString().trim()); cur.setLength(0); }
            else cur.append(ch);
        }
        out.add(cur.toString().trim());
        return out;
    }

    private static BigDecimal dec(String s) {
        return s == null || s.isBlank() || s.equals("-") ? null : new BigDecimal(s);
    }

    private static Long lng(String s) {
        return s == null || s.isBlank() || s.equals("-") ? null : new BigDecimal(s).longValue();
    }

    private static LocalDate dateOrNull(String s, DateTimeFormatter f) {
        return s == null || s.isBlank() || s.equals("-") ? null : LocalDate.parse(s, f);
    }

    private static BufferedReader reader(InputStream in) {
        return new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
    }

    /** Reads the UDiFF cash bhavcopy zip. Only the configured series are kept. Throws if a row belongs to another date or a column is missing. */
    static List<StockPrice> parseBhavcopy(InputStream zip, LocalDate businessDate, Set<String> series) throws IOException {
        try (ZipInputStream z = new ZipInputStream(zip)) {
            if (z.getNextEntry() == null) throw new IOException("bhavcopy zip is empty");
            BufferedReader r = reader(z);
            Map<String, Integer> col = new HashMap<>();
            List<String> head = csvLine(r.readLine());
            for (int i = 0; i < head.size(); i++) col.put(head.get(i), i);
            for (String need : new String[]{"TradDt", "TckrSymb", "SctySrs", "ISIN", "OpnPric", "HghPric", "LwPric", "ClsPric", "TtlTradgVol", "TtlTrfVal"}) {
                if (!col.containsKey(need)) throw new IOException("bhavcopy column missing: " + need + " (NSE changed the format?)");
            }
            List<StockPrice> rows = new ArrayList<>();
            for (String line; (line = r.readLine()) != null; ) {
                if (line.isBlank()) continue;
                List<String> f = csvLine(line);
                java.util.function.Function<String, String> cell = name -> col.containsKey(name) && col.get(name) < f.size() ? f.get(col.get(name)) : null;   // optional columns may be absent
                LocalDate d = LocalDate.parse(cell.apply("TradDt"));
                if (!d.equals(businessDate)) throw new IOException("bhavcopy row dated " + d + " in the file of " + businessDate);
                String ser = cell.apply("SctySrs");
                if (!series.contains(ser)) continue;
                String isin = cell.apply("ISIN");
                rows.add(new StockPrice(d, cell.apply("TckrSymb"), ser, isin == null || isin.isBlank() ? null : isin, lng(cell.apply("FinInstrmId")), cell.apply("FinInstrmNm"),
                        dec(cell.apply("OpnPric")), dec(cell.apply("HghPric")), dec(cell.apply("LwPric")), dec(cell.apply("ClsPric")), dec(cell.apply("LastPric")), dec(cell.apply("PrvsClsgPric")),
                        lng(cell.apply("TtlTradgVol")), dec(cell.apply("TtlTrfVal")), lng(cell.apply("TtlNbOfTxsExctd"))));
            }
            return rows;
        }
    }

    static List<IndexValue> parseIndex(InputStream in) throws IOException {
        BufferedReader r = reader(in);
        List<String> head = csvLine(r.readLine());
        if (!head.get(0).equals("Index Name") || !head.get(1).equals("Index Date")) throw new IOException("index file header changed: " + head);
        List<IndexValue> rows = new ArrayList<>();
        for (String line; (line = r.readLine()) != null; ) {
            if (line.isBlank()) continue;
            List<String> f = csvLine(line);
            rows.add(new IndexValue(LocalDate.parse(f.get(1), DMY), f.get(0), dec(f.get(2)), dec(f.get(3)), dec(f.get(4)), dec(f.get(5)), dec(f.get(6)), dec(f.get(7)),
                    lng(f.get(8)), dec(f.get(9)), dec(f.get(10)), dec(f.get(11)), dec(f.get(12))));
        }
        return rows;
    }

    /** Delivery file: data lines start with "20,"; the date is in the "Trade Date <01-JAN-2026>" header line. */
    static List<Delivery> parseDelivery(InputStream in) throws IOException {
        BufferedReader r = reader(in);
        LocalDate date = null;
        List<Delivery> rows = new ArrayList<>();
        for (String line; (line = r.readLine()) != null; ) {
            if (line.startsWith("Trade Date <")) date = dateOrNull(line.substring(12, 23), D_MON_Y);
            else if (line.startsWith("20,")) {
                if (date == null) throw new IOException("delivery file has data before its date line");
                List<String> f = csvLine(line);
                rows.add(new Delivery(date, f.get(2), f.get(3), lng(f.get(4)), lng(f.get(5)), dec(f.get(6))));
            }
        }
        return rows;
    }

    static List<Announcement> parseAnnouncements(InputStream in) throws IOException {
        JsonNode root = JSON.readTree(in);
        if (!root.isArray()) throw new IOException("corporate actions response is not a list: " + root.toString().substring(0, Math.min(200, root.toString().length())));
        List<Announcement> rows = new ArrayList<>();
        for (JsonNode n : root) {
            LocalDate ex = dateOrNull(n.path("exDate").asText(""), D_MON_Y);
            if (ex == null) continue;
            rows.add(new Announcement(n.path("symbol").asText(), n.path("isin").asText(null), n.path("series").asText(null), n.path("comp").asText(null),
                    n.path("subject").asText(), n.path("faceVal").asText(null), ex, dateOrNull(n.path("recDate").asText(""), D_MON_Y)));
        }
        return rows;
    }

    /** Problems that make a bhavcopy unusable. previousCount is the row count of the previous trading day (0 if none). */
    static List<String> bhavcopyProblems(List<StockPrice> rows, long previousCount, double tolerance) {
        List<String> bad = new ArrayList<>();
        if (rows.isEmpty()) return List.of("no rows");
        if (previousCount > 0 && Math.abs(rows.size() - previousCount) > tolerance * previousCount) bad.add("row count " + rows.size() + " versus " + previousCount + " the day before");
        if (rows.stream().noneMatch(x -> x.symbol().equals("NIFTYBEES"))) bad.add("NIFTYBEES missing");
        long zero = rows.stream().filter(x -> x.close() == null || x.close().signum() <= 0 || x.open() == null || x.high() == null || x.low() == null).count();
        if (zero > 0) bad.add(zero + " rows without a positive price");
        long inconsistent = rows.stream().filter(x -> x.close() != null && x.high() != null && x.low() != null && (x.high().compareTo(x.low()) < 0 || x.close().compareTo(x.high()) > 0 || x.close().compareTo(x.low()) < 0)).count();
        if (inconsistent > 0) bad.add(inconsistent + " rows with close outside the high-low range");
        return bad;
    }

    // ------------------------------------------------------------------ loading

    /**
     * The number of rows the previous bhavcopy LOADED by this pipeline had (0 if there is none). It is taken from the file registry, not counted in the raw table:
     * the history loaded before the first night comes from the research tables, which keep far fewer rows per day than NSE's file (about 1,900 against 3,450 with the SME series),
     * so counting them would reject the very first real file.
     */
    public long previousRowCount(LocalDate date) {
        return jdbc.queryForList("SELECT row_count FROM swing.raw_file_registry WHERE source_code = ? AND load_status = 'LOADED' AND business_date < ? AND row_count IS NOT NULL ORDER BY business_date DESC LIMIT 1",
                Long.class, NseDownloader.Source.BHAVCOPY.code, Date.valueOf(date)).stream().findFirst().orElse(0L);
    }

    /** A day whose total traded value is under this share of the median of the previous days is a special session (Muhurat, test session): it is not used. */
    static final double THIN_SESSION_FRACTION = 0.25;
    static final int THIN_SESSION_DAYS = 20;
    static final int THIN_SESSION_MIN_HISTORY = 5;

    /** True if the day's total traded value is under a quarter of the median of the earlier days (needs at least 5 earlier days; otherwise never). */
    static boolean isThinSession(double total, List<Double> previousTotals) {
        if (previousTotals.size() < THIN_SESSION_MIN_HISTORY) return false;
        var sorted = previousTotals.stream().sorted().toList();
        int n = sorted.size();
        double median = n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
        return median > 0 && total < THIN_SESSION_FRACTION * median;
    }

    List<Double> previousDailyTotals(LocalDate date) {
        return jdbc.queryForList("SELECT sum(traded_value)::float8 FROM swing.raw_nse_stock_prices WHERE trade_date IN (SELECT DISTINCT trade_date FROM swing.raw_nse_stock_prices WHERE trade_date < ? ORDER BY trade_date DESC LIMIT " + THIN_SESSION_DAYS + ") GROUP BY trade_date", Double.class, Date.valueOf(date)).stream().filter(java.util.Objects::nonNull).toList();
    }

    /** Validates and loads a bhavcopy. A thin special session is marked SKIPPED and 0 is returned. A file that fails validation is marked REJECTED and an IOException explains why. Returns rows loaded. */
    @Transactional
    public int loadBhavcopy(NseDownloader.Download d) throws IOException {
        List<StockPrice> rows;
        try (InputStream in = java.nio.file.Files.newInputStream(d.path())) {
            rows = parseBhavcopy(in, d.businessDate(), Set.copyOf(props.series()));
        } catch (IOException | RuntimeException e) {
            reject(d, "unreadable: " + e.getMessage());
            throw new IOException("bhavcopy " + d.businessDate() + " rejected: " + e.getMessage(), e);
        }
        double total = rows.stream().filter(r -> r.tradedValue() != null).mapToDouble(r -> r.tradedValue().doubleValue()).sum();
        if (isThinSession(total, previousDailyTotals(d.businessDate()))) {
            jdbc.update("UPDATE swing.raw_file_registry SET load_status='SKIPPED', reject_reason=? WHERE source_file_id=?",
                    "thin special session: traded value " + Math.round(total) + " is below " + (int) (THIN_SESSION_FRACTION * 100) + "% of the recent median; the day is not used", d.fileId());
            return 0;
        }
        List<String> problems = bhavcopyProblems(rows, previousRowCount(d.businessDate()), props.rowCountTolerance());
        if (!problems.isEmpty()) {
            jdbc.update("UPDATE swing.raw_file_registry SET load_status='REJECTED', reject_reason=? WHERE source_file_id=?", String.join("; ", problems), d.fileId());
            throw new IOException("bhavcopy " + d.businessDate() + " rejected: " + problems);
        }
        jdbc.batchUpdate("INSERT INTO swing.raw_nse_stock_prices (trade_date, symbol, series, isin, nse_instrument_id, instrument_name, open_price, high_price, low_price, close_price, last_price, prev_close_price, volume, traded_value, trades_count, source_file_id) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING", rows, 2000, (ps, x) -> {
            ps.setDate(1, Date.valueOf(x.date())); ps.setString(2, x.symbol()); ps.setString(3, x.series()); ps.setString(4, x.isin());
            ps.setObject(5, x.instrumentId()); ps.setString(6, x.name()); ps.setBigDecimal(7, x.open()); ps.setBigDecimal(8, x.high()); ps.setBigDecimal(9, x.low());
            ps.setBigDecimal(10, x.close()); ps.setBigDecimal(11, x.last()); ps.setBigDecimal(12, x.prevClose()); ps.setLong(13, x.volume()); ps.setBigDecimal(14, x.tradedValue());
            ps.setObject(15, x.trades()); ps.setLong(16, d.fileId());
        });
        markLoaded(d, rows.size());
        registerSecurities(d.businessDate());
        return rows.size();
    }

    @Transactional
    public int loadIndex(NseDownloader.Download d) throws IOException {
        List<IndexValue> rows;
        try (InputStream in = java.nio.file.Files.newInputStream(d.path())) { rows = parseIndex(in); }
        catch (IOException | RuntimeException e) { reject(d, "unreadable: " + e.getMessage()); throw new IOException("index file " + d.businessDate() + " rejected: " + e.getMessage(), e); }
        if (rows.isEmpty() || rows.stream().noneMatch(x -> x.name().equals("Nifty 50") && x.date().equals(d.businessDate()))) {
            jdbc.update("UPDATE swing.raw_file_registry SET load_status='REJECTED', reject_reason='no Nifty 50 row for the date' WHERE source_file_id=?", d.fileId());
            throw new IOException("index file " + d.businessDate() + " rejected: no Nifty 50 row for the date");
        }
        jdbc.batchUpdate("INSERT INTO swing.raw_nse_index (index_date, index_name, open_value, high_value, low_value, close_value, points_change, change_pct, volume, turnover_cr, pe_ratio, pb_ratio, dividend_yield, source_file_id) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING", rows, 500, (ps, x) -> {
            ps.setDate(1, Date.valueOf(x.date())); ps.setString(2, x.name()); ps.setBigDecimal(3, x.open()); ps.setBigDecimal(4, x.high()); ps.setBigDecimal(5, x.low());
            ps.setBigDecimal(6, x.close()); ps.setBigDecimal(7, x.change()); ps.setBigDecimal(8, x.changePct()); ps.setObject(9, x.volume()); ps.setBigDecimal(10, x.turnoverCr());
            ps.setBigDecimal(11, x.pe()); ps.setBigDecimal(12, x.pb()); ps.setBigDecimal(13, x.dividendYield()); ps.setLong(14, d.fileId());
        });
        markLoaded(d, rows.size());
        return rows.size();
    }

    @Transactional
    public int loadDelivery(NseDownloader.Download d) throws IOException {
        List<Delivery> rows;
        try (InputStream in = java.nio.file.Files.newInputStream(d.path())) { rows = parseDelivery(in); }
        catch (IOException | RuntimeException e) { reject(d, "unreadable: " + e.getMessage()); throw new IOException("delivery file " + d.businessDate() + " rejected: " + e.getMessage(), e); }
        if (rows.isEmpty() || !rows.get(0).date().equals(d.businessDate())) {
            jdbc.update("UPDATE swing.raw_file_registry SET load_status='REJECTED', reject_reason='empty or wrong date' WHERE source_file_id=?", d.fileId());
            throw new IOException("delivery file " + d.businessDate() + " rejected");
        }
        jdbc.batchUpdate("INSERT INTO swing.raw_nse_delivery (trade_date, symbol, series, traded_qty, delivered_qty, delivery_pct, source_file_id) VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING",
                rows, 2000, (ps, x) -> {
            ps.setDate(1, Date.valueOf(x.date())); ps.setString(2, x.symbol()); ps.setString(3, x.series()); ps.setObject(4, x.tradedQty()); ps.setObject(5, x.deliveredQty());
            ps.setBigDecimal(6, x.pct()); ps.setLong(7, d.fileId());
        });
        markLoaded(d, rows.size());
        return rows.size();
    }

    @Transactional
    public int loadAnnouncements(NseDownloader.Download d) throws IOException {
        List<Announcement> rows;
        try (InputStream in = java.nio.file.Files.newInputStream(d.path())) { rows = parseAnnouncements(in); }
        catch (IOException | RuntimeException e) { reject(d, "unreadable: " + e.getMessage()); throw new IOException("corporate actions " + d.businessDate() + " rejected: " + e.getMessage(), e); }
        jdbc.batchUpdate("INSERT INTO swing.raw_nse_corporate_actions (symbol, isin, series, company_name, subject, face_value, ex_date, record_date, first_seen_on, source_file_id) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING", rows, 1000, (ps, x) -> {
            ps.setString(1, x.symbol()); ps.setString(2, x.isin()); ps.setString(3, x.series()); ps.setString(4, x.company()); ps.setString(5, x.subject()); ps.setString(6, x.faceValue());
            ps.setDate(7, Date.valueOf(x.exDate())); ps.setDate(8, x.recordDate() == null ? null : Date.valueOf(x.recordDate())); ps.setDate(9, Date.valueOf(d.businessDate())); ps.setLong(10, d.fileId());
        });
        markLoaded(d, rows.size());
        return rows.size();
    }

    private void reject(NseDownloader.Download d, String reason) {
        jdbc.update("UPDATE swing.raw_file_registry SET load_status = 'REJECTED', reject_reason = ? WHERE source_file_id = ?", reason, d.fileId());
    }

    private void markLoaded(NseDownloader.Download d, int rows) {
        jdbc.update("UPDATE swing.raw_file_registry SET load_status='LOADED', row_count=? WHERE source_file_id=?", rows, d.fileId());
    }

    private static final String TODAY = "SELECT DISTINCT ON (symbol) symbol, isin, series, instrument_name FROM swing.raw_nse_stock_prices WHERE trade_date = ? "
            + "ORDER BY symbol, CASE series WHEN 'EQ' THEN 1 WHEN 'BE' THEN 2 WHEN 'BZ' THEN 3 WHEN 'SM' THEN 4 ELSE 5 END";
    /** A ticker that has not traded for this many days is treated as gone: if the symbol shows up again with another ISIN it is a different security. */
    static final int TICKER_REUSE_DAYS = 90;

    /**
     * Funds are told from companies by the ISIN: the third character is the issuer type, "F" for a mutual fund or ETF (INF...) and "E" for a company (INE...,
     * and IN9... for differential-voting shares). A symbol such as BEESLTD or XYZETF cannot make a company an ETF. Only a security without an ISIN falls back to the symbol.
     */
    static String securityType(String symbol, String isin) {
        if (isin != null && isin.length() >= 3) return isin.startsWith("INF") ? "ETF" : "EQUITY";
        return symbol.matches(".*(BEES|ETF).*") ? "ETF" : "EQUITY";
    }

    /**
     * Keeps symbol_config and symbol_config_history in step with the day's prices. A security is followed through
     * (1) the same symbol with a new ISIN (NSE changes the ISIN at many splits) and (2) a new symbol with a known ISIN (rename).
     * Anything else is a new security; ETFs are recognised by the ISIN (see securityType).
     */
    @Transactional
    public void registerSecurities(LocalDate date) {
        var unmatched = jdbc.queryForList("SELECT t.* FROM (" + TODAY + ") t WHERE NOT EXISTS (SELECT 1 FROM swing.symbol_config_history h WHERE h.symbol = t.symbol AND h.isin IS NOT DISTINCT FROM t.isin AND h.valid_to IS NULL)", date);
        for (var u : unmatched) {
            String symbol = (String) u.get("symbol"), isin = (String) u.get("isin");
            var sameSymbol = jdbc.queryForList("SELECT h.security_id FROM swing.symbol_config_history h JOIN swing.symbol_config c USING (security_id) WHERE h.symbol = ? AND h.valid_to IS NULL AND c.last_traded_on >= ?::date - " + TICKER_REUSE_DAYS, Long.class, symbol, date);
            var sameIsin = isin == null ? List.<Long>of() : jdbc.queryForList("SELECT h.security_id FROM swing.symbol_config_history h JOIN swing.symbol_config c USING (security_id) WHERE h.isin = ? AND c.last_traded_on < ?::date ORDER BY h.valid_from DESC LIMIT 1", Long.class, isin, date);
            Long id = !sameSymbol.isEmpty() ? sameSymbol.get(0) : !sameIsin.isEmpty() ? sameIsin.get(0) : null;
            if (id == null) {
                id = jdbc.queryForObject("INSERT INTO swing.symbol_config (current_symbol, current_isin, security_name, security_type, current_series, listed_on, last_traded_on) VALUES (?,?,?,?,?,?,?) RETURNING security_id",
                        Long.class, symbol, isin, u.get("instrument_name"), securityType(symbol, isin), u.get("series"), date, date);
            } else {
                jdbc.update("UPDATE swing.symbol_config_history SET valid_to = ?::date - 1 WHERE security_id = ? AND valid_to IS NULL", date, id);
                jdbc.update("UPDATE swing.symbol_config SET current_symbol = ?, current_isin = ?, updated_at = now() WHERE security_id = ?", symbol, isin, id);
            }
            jdbc.update("INSERT INTO swing.symbol_config_history (security_id, symbol, isin, valid_from) VALUES (?,?,?,?)", id, symbol, isin, date);
        }
        // securities typed before the ISIN rule existed (or loaded from history): the ISIN decides, except for a security a portfolio holds
        jdbc.update("UPDATE swing.symbol_config c SET security_type = CASE WHEN c.current_isin LIKE 'INF%' THEN 'ETF' ELSE 'EQUITY' END, updated_at = now() WHERE c.current_isin IS NOT NULL "
                + "AND c.security_type <> CASE WHEN c.current_isin LIKE 'INF%' THEN 'ETF' ELSE 'EQUITY' END AND NOT EXISTS (SELECT 1 FROM swing.sim_position p WHERE p.security_id = c.security_id AND p.position_status = 'OPEN')");
        jdbc.update("UPDATE swing.symbol_config c SET last_traded_on = ?, current_series = t.series, listing_status = 'ACTIVE', updated_at = now(), security_name = COALESCE(t.instrument_name, c.security_name) "
                + "FROM (" + TODAY + ") t JOIN swing.symbol_config_history h ON h.symbol = t.symbol AND h.valid_to IS NULL WHERE h.security_id = c.security_id", date, date);
    }
}
