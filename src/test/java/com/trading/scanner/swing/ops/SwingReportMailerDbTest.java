package com.trading.scanner.swing.ops;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.RuntimeAutomationProperties;
import com.trading.scanner.swing.SwingDbTestBase;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.javamail.JavaMailSender;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SwingReportMailerDbTest extends SwingDbTestBase {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 30), DEPOSIT_DAY = LocalDate.of(2026, 1, 5);

    @TempDir Path dir;
    private SwingPipeline pipeline;
    private TradingCalendar calendar;
    private ObjectProvider<JavaMailSender> mail;
    private JavaMailSender sender;
    private RuntimeAutomationProperties properties;
    private SwingReportMailer mailer;
    private long portfolio;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        pipeline = mock(SwingPipeline.class);
        when(pipeline.staleHoldings()).thenReturn(List.of());
        calendar = mock(TradingCalendar.class);
        when(calendar.nextTradingDay(any())).thenAnswer(i -> ((LocalDate) i.getArgument(0)).plusDays(1));
        mail = mock(ObjectProvider.class);
        sender = mock(JavaMailSender.class);
        when(sender.createMimeMessage()).thenAnswer(i -> new MimeMessage(Session.getInstance(new Properties())));
        properties = new RuntimeAutomationProperties();
        var props = new SwingProperties(true, dir.toString(), dir.resolve("drop").toString(), "", "", "", "", "", 1, 0, List.of("EQ"), 0.10, 30, "18:30", "00:30", "07:30", "08:45", 10, 3);
        mailer = new SwingReportMailer(jdbc, pipeline, calendar, mail, properties, props);
        long strategy = jdbc.queryForObject("SELECT strategy_id FROM swing.strategy_config LIMIT 1", Long.class);
        secId("LIQUIDBEES");
        portfolio = jdbc.queryForObject("INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date, parking_security_id) VALUES (?, 'Paper-1', 'PAPER', 100000, ?, ?) RETURNING portfolio_id", Long.class, strategy, DEPOSIT_DAY, secId("LIQUIDBEES"));
        jdbc.update("INSERT INTO swing.sim_cash_ledger (portfolio_id, entry_date, entry_type, amount) VALUES (?,?,'DEPOSIT',100000)", portfolio, DEPOSIT_DAY);
        jdbc.update("INSERT INTO swing.raw_nse_index (index_date, index_name, close_value) VALUES (?, 'Nifty 50', 20000), (?, 'Nifty 50', 22000)", DEPOSIT_DAY, DAY);
    }

    private long position(String symbol, long qty, double cost, LocalDate opened) {
        long sec = secId(symbol);
        jdbc.update("INSERT INTO swing.sim_cash_ledger (portfolio_id, entry_date, entry_type, amount) VALUES (?,?,'BUY',?)", portfolio, opened, -qty * cost);
        return jdbc.queryForObject("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on) VALUES (?,?,'OPEN',?,?,?) RETURNING position_id", Long.class, portfolio, sec, qty, cost, opened);
    }

    // ---------------------------------------------------------------- numbers

    @Test
    void xirrIsTheAnnualisedReturnOfDatedCashFlows() {
        assertEquals(0.21, SwingReportMailer.xirr(List.of(LocalDate.of(2025, 1, 1), LocalDate.of(2026, 1, 1)), List.of(-100.0, 121.0)), 1e-6);
        assertEquals(-0.5, SwingReportMailer.xirr(List.of(LocalDate.of(2025, 1, 1), LocalDate.of(2026, 1, 1)), List.of(-100.0, 50.0)), 1e-6);
        double two = SwingReportMailer.xirr(List.of(LocalDate.of(2025, 1, 1), LocalDate.of(2025, 7, 2), LocalDate.of(2026, 1, 1)), List.of(-100.0, -100.0, 230.0));
        assertTrue(two > 0.2 && two < 0.4, "money added half way earns for half a year: " + two);
        assertTrue(Double.isNaN(SwingReportMailer.xirr(List.of(LocalDate.of(2025, 1, 1)), List.of(-100.0))));
        assertTrue(Double.isNaN(SwingReportMailer.xirr(List.of(LocalDate.of(2025, 1, 1), LocalDate.of(2026, 1, 1)), List.of(-100.0, -100.0))), "no money ever came back");
    }

    @Test
    void rupeesAreGroupedTheIndianWayAndNumbersAreFormatted() {
        assertEquals("&#8377;184,320".replace("184,320", "1,84,320"), SwingReportMailer.inr(184320));
        assertEquals("&#8377;999", SwingReportMailer.inr(999));
        assertEquals("&#8377;1,000", SwingReportMailer.inr(1000));
        assertEquals("&minus;&#8377;1,500", SwingReportMailer.inr(-1500));
        assertEquals("&#8377;1,23,45,678", SwingReportMailer.inr(12345678));
        assertEquals("+24.6%", SwingReportMailer.pct(0.246));
        assertEquals("-3.8%", SwingReportMailer.pct(-0.038));
        assertEquals("n/a", SwingReportMailer.pct(Double.NaN));
        assertEquals("1,052.50", SwingReportMailer.num2(1052.5));
        assertEquals("a &lt;b&gt; &amp; &quot;c&quot;", SwingReportMailer.esc("a <b> & \"c\""));
        assertEquals("", SwingReportMailer.esc(null));
    }

    // ---------------------------------------------------------------- the page

    @Test
    void theSummaryShowsPortfolioPositionsOrdersSignalsAndActionsWithTheReturnsAgainstTheIndex() {
        long near = position("NEARIT", 100, 100, LocalDate.of(2026, 3, 1));
        long good = position("GOODCO", 50, 200, LocalDate.of(2026, 9, 1));
        long park = position("LIQUIDBEES", 20, 1000, LocalDate.of(2026, 10, 1));
        for (int i = 0; i < 7; i++) {
            LocalDate d = DAY.minusDays(i);
            price("NEARIT", d, 102 - i * 0.5);
            price("GOODCO", d, 300 - i);
            price("LIQUIDBEES", d, 1000);
        }
        jdbc.update("INSERT INTO swing.daily_stock_indicators (security_id, trade_date, sma_200) VALUES (?,?,100), (?,?,150)", secId("NEARIT"), DAY, secId("GOODCO"), DAY);
        long run = jdbc.queryForObject("INSERT INTO swing.strategy_run (portfolio_id, rules_version, rules_snapshot, business_date, run_status, gate_snapshot) VALUES (?,1,'{}',?,'COMPLETED','{\"new_purchases_allowed\":true,\"nifty_volatility_20\":0.124,\"small_index\":375.7,\"small_index_sma_50\":385.1,\"small_index_gate_open\":false}'::jsonb) RETURNING run_id", Long.class, portfolio, DAY);
        jdbc.update("INSERT INTO swing.strategy_signal (run_id, security_id, signal_type, reason_code, rank_no, signal_close_price) VALUES (?,?,'ENTRY','TREND_UP_RANKED_BY_MOMENTUM',1,250), (?,?,'EXIT','CLOSE_BELOW_SMA200',NULL,90)", run, secId("NEWBUY"), run, secId("NEARIT"));
        jdbc.update("INSERT INTO swing.daily_stock_indicators (security_id, trade_date, sma_50, sma_200, high_252, momentum_126) VALUES (?,?,200,150,260,0.61)", secId("NEWBUY"), DAY);
        long order = jdbc.queryForObject("INSERT INTO swing.sim_trade_order (portfolio_id, security_id, side, order_purpose, planned_for_date, quantity, client_ref, order_status, filled_quantity) VALUES (?,?,'BUY','ENTRY',?,45,'REF1','PARTIAL',40) RETURNING order_id", Long.class, portfolio, secId("NEWBUY"), DAY);
        jdbc.update("INSERT INTO swing.sim_trade_execution (order_id, execution_date, quantity, reference_price, slippage_pct, fill_price, gross_value, charges_total) VALUES (?,?,40,250,0.1,250.25,10010,12.5)", order, DAY);
        long action = jdbc.queryForObject("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, action_status, review_reason, held_by_portfolio) VALUES (?,?,'MANUAL','DEMERGER','NEEDS_REVIEW','MISMATCH',true) RETURNING corporate_action_id", Long.class, secId("GOODCO"), DAY.plusDays(2));
        when(pipeline.staleHoldings()).thenReturn(List.of("GONECO (last price 2026-11-20)"));

        String html = mailer.build(portfolio, DAY);

        for (String must : new String[]{"MITHRON", "Monday 30 Nov 2026", "NEARIT", "GOODCO", "NEAR EXIT", "(parked cash)", "XIRR", "Nifty 50", "Today&rsquo;s orders", "NEWBUY", "partial: 40 of 45",
                "BUY #1", "above 50- and 200-day averages", "closed below its 200-day average", "Trading:", "ALLOWED", "12.4%", "375.7", "below", "385.1", "Corporate actions", "needs your decision: MISMATCH", "GONECO", "2 things need you".replace("2 things", "3 things")}) {
            assertTrue(html.contains(must), "the page should contain '" + must + "'");
        }
        assertFalse(html.contains("<script"), "a mail has no script");
        assertTrue(html.length() > 5000);
    }

    @Test
    void aPortfolioHoldingNothingStillGetsAPageAndTheGatesClosedMessage() {
        long run = jdbc.queryForObject("INSERT INTO swing.strategy_run (portfolio_id, rules_version, rules_snapshot, business_date, run_status, gate_snapshot) VALUES (?,1,'{}',?,'COMPLETED','{\"new_purchases_allowed\":false}'::jsonb) RETURNING run_id", Long.class, portfolio, DAY);
        assertTrue(run > 0);
        String html = mailer.build(portfolio, DAY);
        assertTrue(html.contains("Nothing held."));
        assertTrue(html.contains("No orders today."));
        assertTrue(html.contains("No signals.") || html.contains("Signals for tomorrow"));
        assertTrue(html.contains("NOT ALLOWED"));
        assertTrue(html.contains("None for the stocks held."));
        assertFalse(html.contains("need you"), "nothing needs the owner");
    }

    // ---------------------------------------------------------------- sending

    @Test
    void withoutMailConfigurationThePageIsOnlySavedToAFile() throws Exception {
        String result = mailer.sendDaily(DAY);
        assertTrue(result.contains("mail is not configured"), result);
        assertTrue(Files.exists(dir.resolve("reports").resolve("swing_summary_2026-11-30.html")));
        assertTrue(Files.readString(dir.resolve("reports").resolve("swing_summary_2026-11-30.html")).contains("MITHRON"));
        verifyNoInteractions(sender);
    }

    @Test
    void theMailGoesToTheConfiguredAddressAsHtml() throws Exception {
        when(mail.getIfAvailable()).thenReturn(sender);
        properties.getAlert().setEmailEnabled(true);
        properties.getAlert().setEmailTo("owner@example.com");
        properties.getAlert().setEmailFrom("mithron@example.com");
        String result = mailer.sendDaily(DAY);
        assertTrue(result.startsWith("mailed to owner@example.com"), result);
        var captor = org.mockito.ArgumentCaptor.forClass(MimeMessage.class);
        verify(sender).send(captor.capture());
        MimeMessage sent = captor.getValue();
        assertEquals("Mithron Newsletter - 30 Nov 2026", sent.getSubject());
        assertEquals("owner@example.com", sent.getAllRecipients()[0].toString());
        sent.saveChanges();
        var out = new java.io.ByteArrayOutputStream();
        sent.writeTo(out);
        String raw = out.toString(java.nio.charset.StandardCharsets.ISO_8859_1).toLowerCase();
        assertTrue(raw.contains("text/html") && raw.contains("image/png") && raw.contains("content-id: <mithronlogo>"), "an html mail with the logo as an inline part");
    }

    @Test
    void withoutIndexDataForTheDepositDayTheIndexComparisonIsNotAvailableInsteadOfMinusHundredPercent() {
        jdbc.update("DELETE FROM swing.raw_nse_index");
        String html = mailer.build(portfolio, DAY);
        assertTrue(html.contains("Nifty 50: n/a"), "no index data: no comparison");
        assertFalse(html.contains("-100.0%") || html.contains("&minus;100.0%"));
    }

    @Test
    void theNewsletterCanBeSwitchedOffAndThePageIsStillSaved() throws Exception {
        properties.getAlert().setEmailEnabled(true);
        properties.getAlert().setEmailTo("owner@example.com");
        org.springframework.test.util.ReflectionTestUtils.setField(mailer, "newsletterEnabled", false);
        String result = mailer.sendDaily(DAY);
        assertTrue(result.contains("switched off"), result);
        assertTrue(Files.exists(dir.resolve("reports").resolve("swing_summary_2026-11-30.html")));
        verifyNoInteractions(sender);
    }

    @Test
    void noActivePortfolioMeansNoMail() throws Exception {
        jdbc.update("UPDATE swing.portfolio SET portfolio_status = 'PAUSED'");
        assertEquals("no active portfolio", mailer.sendDaily(DAY));
        verifyNoInteractions(sender);
    }

    @Test
    void oldSavedSummariesAreRemovedAfterSixtyDaysAndRecentOnesStay() throws Exception {
        Path reports = Files.createDirectories(dir.resolve("reports"));
        Path old = Files.writeString(reports.resolve("swing_summary_2026-01-01.html"), "x");
        Path recent = Files.writeString(reports.resolve("swing_summary_2026-11-29.html"), "x");
        Path other = Files.writeString(reports.resolve("notes.txt"), "x");
        Files.setLastModifiedTime(old, java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2026-01-02T00:00:00Z")));
        Files.setLastModifiedTime(recent, java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2026-11-29T12:00:00Z")));
        Files.setLastModifiedTime(other, java.nio.file.attribute.FileTime.from(java.time.Instant.parse("2026-01-02T00:00:00Z")));
        assertEquals(1, mailer.cleanup(DAY));
        assertFalse(Files.exists(old));
        assertTrue(Files.exists(recent) && Files.exists(other));
        assertEquals(0, new SwingReportMailer(jdbc, pipeline, calendar, mail, properties, new SwingProperties(true, dir.resolve("none").toString(), "x", "", "", "", "", "", 1, 0, List.of("EQ"), 0.10, 30, "18:30", "00:30", "07:30", "08:45", 10, 3)).cleanup(DAY));
    }
}
