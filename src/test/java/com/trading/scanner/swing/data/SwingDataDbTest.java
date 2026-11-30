package com.trading.scanner.swing.data;

import com.trading.scanner.swing.ops.SwingMigration;
import com.trading.scanner.swing.ops.SwingProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Needs a scratch Postgres database (never prod): -Dswing.test.url / user / password and -Dtest.excluded.groups=none.
 * Loads the real NSE files of 2026-11-26 through the production loader and checks the corporate-action flow on synthetic prices.
 */
@Tag("replay")
class SwingDataDbTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 26);
    private JdbcTemplate jdbc;
    private RawLoader loader;
    private NseDownloader downloader;
    private CorporateActionService actions;
    private Path archive;
    private org.springframework.transaction.support.TransactionTemplate tx;

    @BeforeEach
    void setUp() throws Exception {
        var ds = new DriverManagerDataSource(System.getProperty("swing.test.url"), System.getProperty("swing.test.user"), System.getProperty("swing.test.password"));
        jdbc = new JdbcTemplate(ds);
        tx = new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        jdbc.execute("DROP SCHEMA IF EXISTS swing CASCADE");
        new SwingMigration(ds).run(new DefaultApplicationArguments());
        archive = Files.createTempDirectory("swing-archive");
        var props = new SwingProperties(true, archive.toString(), archive.resolve("drop").toString(), "", "", "", "", "", 1, 0, List.of("EQ", "BE", "BZ", "SM", "ST"), 0.10, 30, "18:30", "00:30", "07:30", "08:45", 10, 3);
        downloader = new NseDownloader(props, jdbc);
        loader = new RawLoader(jdbc, props);
        actions = new CorporateActionService(jdbc);
    }

    private NseDownloader.Download register(NseDownloader.Source src, LocalDate date, String resource) throws Exception {
        try (var in = getClass().getResourceAsStream("/swing/" + resource)) {
            return downloader.archive(src, date, resource, in.readAllBytes());
        }
    }

    @Test
    void realFilesLoadOnceAndLoadingAgainChangesNothing() throws Exception {
        var bhav = register(NseDownloader.Source.BHAVCOPY, DAY, "BhavCopy_NSE_CM_0_0_0_20261126_F_0000.csv.zip");
        int rows = tx.execute(t -> { try { return loader.loadBhavcopy(bhav); } catch (java.io.IOException e) { throw new IllegalStateException(e); } });
        assertTrue(rows > 3000);
        assertEquals(rows, jdbc.queryForObject("SELECT count(*) FROM swing.raw_nse_stock_prices", Integer.class));
        assertTrue(loader.loadIndex(register(NseDownloader.Source.INDEX, DAY, "ind_close_all_26112026.csv")) > 100);
        assertTrue(loader.loadDelivery(register(NseDownloader.Source.DELIVERY, DAY, "MTO_26112026.DAT")) > 3000);
        assertEquals(5, loader.loadAnnouncements(register(NseDownloader.Source.CORPORATE_ACTIONS, DAY, "corporate_actions_sample.json")));
        assertEquals("LOADED", jdbc.queryForObject("SELECT load_status FROM swing.raw_file_registry WHERE source_file_id=?", String.class, bhav.fileId()));

        // same file again: registered once, rows not duplicated
        var again = register(NseDownloader.Source.BHAVCOPY, DAY, "BhavCopy_NSE_CM_0_0_0_20261126_F_0000.csv.zip");
        assertTrue(again.alreadyKnown());
        assertEquals(bhav.fileId(), again.fileId());
        tx.execute(t -> { try { return loader.loadBhavcopy(again); } catch (java.io.IOException e) { throw new IllegalStateException(e); } });
        assertEquals(rows, jdbc.queryForObject("SELECT count(*) FROM swing.raw_nse_stock_prices", Integer.class));

        // securities were registered, ETFs recognised, history has one open row per security
        assertEquals("ETF", jdbc.queryForObject("SELECT security_type FROM swing.symbol_config WHERE current_symbol='NIFTYBEES'", String.class));
        assertEquals("EQUITY", jdbc.queryForObject("SELECT security_type FROM swing.symbol_config WHERE current_symbol='RELIANCE'", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM swing.symbol_config c WHERE (SELECT count(*) FROM swing.symbol_config_history h WHERE h.security_id=c.security_id AND h.valid_to IS NULL) <> 1", Integer.class));
    }

    @Test
    void aRenamedSymbolKeepsItsSecurityAndClosesTheOldHistoryRow() throws Exception {
        insertBar(LocalDate.of(2026, 11, 2), "OLDNAME", "EQ", "INE000000001", 100);
        reg(LocalDate.of(2026, 11, 2));
        insertBar(LocalDate.of(2026, 11, 3), "NEWNAME", "EQ", "INE000000001", 101);
        reg(LocalDate.of(2026, 11, 3));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.symbol_config WHERE current_isin='INE000000001'", Integer.class));
        assertEquals("NEWNAME", jdbc.queryForObject("SELECT current_symbol FROM swing.symbol_config WHERE current_isin='INE000000001'", String.class));
        var hist = jdbc.queryForList("SELECT symbol, valid_from, valid_to FROM swing.symbol_config_history ORDER BY valid_from");
        assertEquals(2, hist.size());
        assertEquals(LocalDate.of(2026, 11, 2), ((java.sql.Date) hist.get(0).get("valid_to")).toLocalDate());
        assertNull(hist.get(1).get("valid_to"));
    }

    @Test
    void aNewIsinOnTheSameSymbolIsTheSameSecurityButAReusedTickerIsNot() throws Exception {
        insertBar(LocalDate.of(2026, 1, 5), "SPLITCO", "EQ", "INE0000SPL01", 100);
        reg(LocalDate.of(2026, 1, 5));
        insertBar(LocalDate.of(2026, 1, 6), "SPLITCO", "EQ", "INE0000SPL02", 20);
        reg(LocalDate.of(2026, 1, 6));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.symbol_config WHERE current_symbol='SPLITCO'", Integer.class), "ISIN change at a split keeps the security");
        assertEquals("INE0000SPL02", jdbc.queryForObject("SELECT current_isin FROM swing.symbol_config WHERE current_symbol='SPLITCO'", String.class));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM swing.symbol_config_history", Integer.class));
        // both days' prices belong to the one security
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM swing.v_security_raw_price", Integer.class));

        insertBar(LocalDate.of(2026, 9, 1), "SPLITCO", "EQ", "INE0000NEW99", 50);   // same ticker, other company, long after the last trade
        reg(LocalDate.of(2026, 9, 1));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM swing.symbol_config WHERE current_symbol='SPLITCO'", Integer.class), "reused ticker is a new security");
    }

    @Test
    void splitIsAppliedOnlyWhenThePriceAgrees() throws Exception {
        // AAA: announced 1:5 split, price fell from 1000 to 205: applied. BBB: announced split, price did not move: review.
        // CCC: no announcement, price halved: jump review. DDD: dividend only: ignored.
        var d1 = LocalDate.of(2026, 11, 9);
        var d2 = LocalDate.of(2026, 11, 10);
        for (String[] s : new String[][]{{"AAA", "INE00000000A"}, {"BBB", "INE00000000B"}, {"CCC", "INE00000000C"}, {"DDD", "INE00000000D"}}) insertBar(d1, s[0], "EQ", s[1], 1000);
        insertBar(d2, "AAA", "EQ", "INE00000000A", 205);
        insertBar(d2, "BBB", "EQ", "INE00000000B", 1000);
        insertBar(d2, "CCC", "EQ", "INE00000000C", 480);
        insertBar(d2, "DDD", "EQ", "INE00000000D", 990);
        reg(d1);
        announce("AAA", "INE00000000A", "Face Value Split (Sub-Division) - From Rs 10/- Per Share To Rs 2/- Per Share", d2);
        announce("BBB", "INE00000000B", "Face Value Split (Sub-Division) - From Rs 10/- Per Share To Rs 2/- Per Share", d2);
        announce("DDD", "INE00000000D", "Dividend - Rs 5 Per Share", d2);

        assertEquals(3, actions.classifyNew());
        assertEquals(0, actions.classifyNew(), "second call finds nothing new");
        var applied = actions.settle(d2);
        assertEquals(1, applied.size());
        assertEquals(0.2, applied.get(0).factor(), 1e-12);
        assertEquals(1, actions.detectJumps(d2));
        assertEquals(0, actions.detectJumps(d2), "same jump is not flagged twice");

        assertEquals("APPLIED", status("AAA"));
        assertEquals("IGNORED", status("DDD"));
        assertEquals("NEEDS_REVIEW", status("BBB"));
        assertEquals("NO_PRICE_MOVE", jdbc.queryForObject("SELECT review_reason FROM swing.corporate_actions a JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol='BBB'", String.class));
        assertEquals("JUMP_WITHOUT_ACTION", jdbc.queryForObject("SELECT review_reason FROM swing.corporate_actions a JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol='CCC'", String.class));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM swing.price_adjustment_config WHERE adjustment_factor = 0.2 AND is_active", Integer.class));
        assertEquals(2, actions.openReviews().size());

        // a person decides BBB: apply a factor by hand
        long bbb = actions.openReviews().stream().filter(r -> r.symbol().equals("BBB")).findFirst().orElseThrow().actionId();
        assertEquals(0.2, actions.resolve(bbb, 0.2, "venky", "checked on NSE").orElseThrow().factor(), 1e-12);
        assertEquals(1, actions.openReviews().size());
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM swing.price_adjustment_config", Integer.class));
    }

    @Test
    void pendingActionWaitsForThePriceOfTheExDate() throws Exception {
        var d1 = LocalDate.of(2026, 11, 9);
        insertBar(d1, "EEE", "EQ", "INE00000000E", 1000);
        reg(d1);
        announce("EEE", "INE00000000E", "Bonus 1:1", LocalDate.of(2026, 11, 12));
        actions.classifyNew();
        assertTrue(actions.settle(LocalDate.of(2026, 11, 12)).isEmpty(), "no bar yet on or after the ex-date");
        assertEquals("PENDING", status("EEE"));
        assertTrue(actions.settle(LocalDate.of(2026, 11, 25)).isEmpty());
        assertEquals("NEEDS_REVIEW", status("EEE"), "a week after the ex-date with no price it needs a person");
        assertEquals("NO_PRICE_DATA", jdbc.queryForObject("SELECT review_reason FROM swing.corporate_actions", String.class));
    }

    private void reg(LocalDate d) {
        tx.executeWithoutResult(t -> loader.registerSecurities(d));
    }

    @Test
    void rightsAreAdjustedByTheExRightsPriceAndTheEntitlementIsRemindedUntilSold() throws Exception {
        var d1 = LocalDate.of(2026, 11, 9);
        var ex = LocalDate.of(2026, 11, 10);
        insertBar(d1, "RRR", "EQ", "INE00000000R", 1000);
        insertBar(ex, "RRR", "EQ", "INE00000000R", 935);     // formula says 927.9 for Rights 1:10 @ Rs 207: close enough
        insertBar(d1, "SSS", "EQ", "INE00000000S", 1000);
        insertBar(ex, "SSS", "EQ", "INE00000000S", 700);     // formula 927.9 but price fell 30%: mismatch, a person must look
        insertBar(d1, "TTT", "EQ", "INE00000000T", 100);
        insertBar(ex, "TTT", "EQ", "INE00000000T", 100);     // issue price above the market: no value
        insertBar(d1, "UUU", "EQ", "INE00000000U", 1000);
        insertBar(ex, "UUU", "EQ", "INE00000000U", 950);     // partly paid: always a person
        reg(d1);
        rightsAnnouncement("RRR", "INE00000000R", "Rights 1:10 @ Premium Rs 197/- Per Share", "10", ex);
        rightsAnnouncement("SSS", "INE00000000S", "Rights 1:10 @ Premium Rs 197/- Per Share", "10", ex);
        rightsAnnouncement("TTT", "INE00000000T", "Rights 1:1 @ Premium Rs 190/- Per Share", "10", ex);
        rightsAnnouncement("UUU", "INE00000000U", "Rights 9:77 Partly Paid @ Premium Rs 100/-", "10", ex);

        // a portfolio holds RRR and TTT (bought before the ex-date: 105 shares of RRR, 40 of TTT)
        long sid = jdbc.queryForObject("INSERT INTO swing.strategy_config (strategy_code, strategy_name, implementation_key, rules_json) VALUES ('T','T','T','{}') RETURNING strategy_id", Long.class);
        long pf = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date) VALUES (?, 'P', 'PAPER', 100000, '2026-01-01') RETURNING portfolio_id", Long.class, sid);
        long rrr = hold(pf, "RRR", 105, d1), ttt = hold(pf, "TTT", 40, d1);

        assertEquals(4, actions.classifyNew());
        assertEquals("PENDING", status("RRR"));
        assertEquals("RIGHTS_SPECIAL_TERMS", reason("UUU"));
        var applied = actions.settle(ex);
        assertEquals(1, applied.size());
        assertEquals(0.9279, applied.get(0).factor(), 1e-4);
        assertEquals("APPLIED", status("RRR"));
        assertEquals("NEEDS_REVIEW", status("SSS"));
        assertEquals("MISMATCH", reason("SSS"));
        assertEquals("IGNORED", status("TTT"));
        assertEquals("ISSUE_ABOVE_MARKET", reason("TTT"));

        assertEquals(2, actions.createEntitlements(ex));
        assertEquals(0, actions.createEntitlements(ex), "created once");
        var e = jdbc.queryForMap("SELECT entitled_quantity, estimated_value, entitlement_status FROM swing.sim_rights_entitlement WHERE position_id = ?", rrr);
        assertEquals(10L, ((Number) e.get("entitled_quantity")).longValue(), "105 shares at 1 for 10 is 10 rights, the fraction lapses");
        assertEquals("OPEN", e.get("entitlement_status"));
        assertEquals(105 * 1000 * (1 - 0.9279), ((Number) e.get("estimated_value")).doubleValue(), 105 * 1000 * 0.0005);
        assertEquals("NOT_VALUABLE", jdbc.queryForObject("SELECT entitlement_status FROM swing.sim_rights_entitlement WHERE position_id = ?", String.class, ttt));

        var day1 = actions.rightsReminders(ex.plusDays(1));
        assertEquals(1, day1.size());
        assertTrue(day1.get(0).contains("RRR") && day1.get(0).contains("SELL"), day1.get(0));
        assertEquals(0, actions.rightsReminders(ex.plusDays(1)).size(), "one reminder per day");
        assertEquals(1, actions.rightsReminders(ex.plusDays(2)).size(), "and again the next day");

        long id = jdbc.queryForObject("SELECT entitlement_id FROM swing.sim_rights_entitlement WHERE position_id = ?", Long.class, rrr);
        actions.confirmEntitlementSold(id, new java.math.BigDecimal("6900.50"), ex.plusDays(3));
        assertEquals("SOLD", jdbc.queryForObject("SELECT entitlement_status FROM swing.sim_rights_entitlement WHERE entitlement_id = ?", String.class, id));
        assertEquals(0, new java.math.BigDecimal("6900.50").compareTo(jdbc.queryForObject("SELECT amount FROM swing.sim_cash_ledger WHERE entry_type = 'RIGHTS_SALE'", java.math.BigDecimal.class)));
        assertEquals(0, actions.rightsReminders(ex.plusDays(4)).size(), "no more reminders once sold");
    }

    @Test
    void anEntitlementNotSoldWithinTheWindowIsWrittenOffWithOneFinalMessage() throws Exception {
        var d1 = LocalDate.of(2026, 11, 9);
        var ex = LocalDate.of(2026, 11, 10);
        insertBar(d1, "LLL", "EQ", "INE00000000L", 1000);
        insertBar(ex, "LLL", "EQ", "INE00000000L", 930);
        reg(d1);
        rightsAnnouncement("LLL", "INE00000000L", "Rights 1:10 @ Premium Rs 197/- Per Share", "10", ex);
        long sid = jdbc.queryForObject("INSERT INTO swing.strategy_config (strategy_code, strategy_name, implementation_key, rules_json) VALUES ('T','T','T','{}') RETURNING strategy_id", Long.class);
        long pf = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date) VALUES (?, 'P', 'PAPER', 100000, '2026-01-01') RETURNING portfolio_id", Long.class, sid);
        hold(pf, "LLL", 100, d1);
        actions.classifyNew();
        actions.settle(ex);
        actions.createEntitlements(ex);
        var late = actions.rightsReminders(ex.plusDays(CorporateActionService.RIGHTS_WINDOW_DAYS + 1));
        assertEquals(1, late.size());
        assertTrue(late.get(0).startsWith("RIGHTS LAPSED"), late.get(0));
        assertEquals(0, actions.rightsReminders(ex.plusDays(CorporateActionService.RIGHTS_WINDOW_DAYS + 2)).size());
    }

    private long hold(long portfolio, String symbol, long qty, LocalDate boughtOn) {
        long sec = jdbc.queryForObject("SELECT security_id FROM swing.symbol_config WHERE current_symbol = ?", Long.class, symbol);
        long pos = jdbc.queryForObject("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',?,100,?) RETURNING position_id", Long.class, portfolio, sec, qty, boughtOn);
        jdbc.update("INSERT INTO swing.sim_position_event (position_id, event_date, event_type, quantity_change, quantity_after, average_cost_after) VALUES (?,?,'BUY',?,?,100)", pos, boughtOn, qty, qty);
        return pos;
    }

    private String reason(String symbol) {
        return jdbc.queryForObject("SELECT review_reason FROM swing.corporate_actions a JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol=?", String.class, symbol);
    }

    private void rightsAnnouncement(String symbol, String isin, String subject, String faceValue, LocalDate ex) {
        jdbc.update("INSERT INTO swing.raw_nse_corporate_actions (symbol, isin, series, subject, face_value, ex_date, first_seen_on) VALUES (?,?,'EQ',?,?,?,?)", symbol, isin, subject, faceValue, ex, ex.minusDays(20));
    }

    private String status(String symbol) {
        return jdbc.queryForObject("SELECT action_status FROM swing.corporate_actions a JOIN swing.symbol_config c USING (security_id) WHERE c.current_symbol=?", String.class, symbol);
    }

    private void insertBar(LocalDate d, String symbol, String series, String isin, double close) {
        jdbc.update("INSERT INTO swing.raw_nse_stock_prices (trade_date, symbol, series, isin, open_price, high_price, low_price, close_price, volume) VALUES (?,?,?,?,?,?,?,?,1000)",
                d, symbol, series, isin, close, close, close, close);
    }

    private void announce(String symbol, String isin, String subject, LocalDate ex) {
        jdbc.update("INSERT INTO swing.raw_nse_corporate_actions (symbol, isin, series, subject, ex_date, first_seen_on) VALUES (?,?,'EQ',?,?,?)", symbol, isin, subject, ex, ex.minusDays(5));
    }
}
