package com.trading.scanner.swing.ops;

import com.trading.scanner.calendar.TradingCalendar;
import com.trading.scanner.config.RuntimeAutomationProperties;
import jakarta.mail.internet.MimeMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The daily summary mail, built from the database after the night is done: portfolio value and returns against the Nifty 50 (XIRR with every deposit and
 * withdrawal), open positions with the exit level (200-day average) and the week's move, today's orders, tomorrow's signals with the data behind them, and the
 * corporate actions of the next three trading days. The HTML is also written to a file, so it exists even when mail is not configured.
 * It is one self-contained HTML (tables and inline styles only, as mail programs need).
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class SwingReportMailer {

    static final String GREEN = "#16A34A", RED = "#DC2626", AMBER = "#374151", GREY = "#6B7280";
    /** The logo of the header, sent inline with the mail (mail programs do not show inline SVG). */
    static final String LOGO_CID = "mithronlogo";
    private static final DateTimeFormatter LONG_DATE = DateTimeFormatter.ofPattern("EEEE d MMM yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter SHORT_DATE = DateTimeFormatter.ofPattern("dd MMM", Locale.ENGLISH);

    private final JdbcTemplate jdbc;
    private final SwingPipeline pipeline;
    private final TradingCalendar calendar;
    private final ObjectProvider<JavaMailSender> mail;
    private final RuntimeAutomationProperties properties;
    private final SwingProperties swing;
    /** SWING_NEWSLETTER_ENABLED: false keeps saving the page but sends no mail (the swing alerts are a separate thing and stay on). */
    @org.springframework.beans.factory.annotation.Value("${swing.newsletter-enabled:true}")
    private boolean newsletterEnabled = true;

    public SwingReportMailer(JdbcTemplate jdbc, SwingPipeline pipeline, TradingCalendar calendar, ObjectProvider<JavaMailSender> mail, RuntimeAutomationProperties properties, SwingProperties swing) {
        this.jdbc = jdbc;
        this.pipeline = pipeline;
        this.calendar = calendar;
        this.mail = mail;
        this.properties = properties;
        this.swing = swing;
    }

    /** Builds the HTML of every active portfolio for the day, saves it, and mails it. Returns a short description of what happened. */
    public String sendDaily(LocalDate day) throws Exception {
        List<Long> portfolios = jdbc.queryForList("SELECT portfolio_id FROM swing.portfolio WHERE portfolio_status = 'ACTIVE' ORDER BY portfolio_id", Long.class);
        if (portfolios.isEmpty()) return "no active portfolio";
        StringBuilder html = new StringBuilder();
        for (long p : portfolios) html.append(build(p, day));
        Path dir = Path.of(swing.archiveDir()).resolve("reports");
        Files.createDirectories(dir);
        Path file = dir.resolve("swing_summary_" + day + ".html");
        Files.writeString(file, html.toString().replace("cid:" + LOGO_CID, logoDataUri()), StandardCharsets.UTF_8);        // the saved page shows the logo without the mail's inline part
        if (!newsletterEnabled) return "saved " + file + "; the newsletter mail is switched off (swing.newsletter-enabled=false)";
        var alert = properties.getAlert();
        JavaMailSender sender = mail.getIfAvailable();
        if (sender == null || !alert.isEmailEnabled() || alert.getEmailTo() == null || alert.getEmailTo().isBlank()) return "saved " + file + "; mail is not configured";
        MimeMessage message = sender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
        if (alert.getEmailFrom() != null && !alert.getEmailFrom().isBlank()) helper.setFrom(alert.getEmailFrom());
        helper.setTo(alert.getEmailTo().split("\\s*,\\s*"));
        helper.setSubject("Mithron Newsletter - " + day.format(DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH)));
        helper.setText(html.toString(), true);
        helper.addInline(LOGO_CID, new org.springframework.core.io.ClassPathResource("swing/mithron-logo.png"), "image/png");
        sender.send(message);
        return "mailed to " + alert.getEmailTo() + " and saved " + file;
    }

    private static String logoDataUri() throws java.io.IOException {
        try (var in = new org.springframework.core.io.ClassPathResource("swing/mithron-logo.png").getInputStream()) {
            return "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(in.readAllBytes());
        }
    }

    /** Removes saved summaries older than the retention (60 days). */
    public int cleanup(LocalDate today) throws Exception {
        Path dir = Path.of(swing.archiveDir()).resolve("reports");
        if (!Files.isDirectory(dir)) return 0;
        int removed = 0;
        try (var files = Files.list(dir)) {
            for (Path f : (Iterable<Path>) files::iterator) {
                if (f.getFileName().toString().startsWith("swing_summary_") && Files.getLastModifiedTime(f).toInstant().isBefore(today.minusDays(60).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant())) { Files.delete(f); removed++; }
            }
        }
        return removed;
    }

    // ------------------------------------------------------------------ numbers

    /** Annualised return of dated cash flows (negative = money put in, positive = money out or the final value). NaN if it cannot be worked out. */
    static double xirr(List<LocalDate> dates, List<Double> flows) {
        if (dates.size() < 2 || flows.stream().noneMatch(f -> f > 0) || flows.stream().noneMatch(f -> f < 0)) return Double.NaN;
        LocalDate t0 = dates.get(0);
        double lo = -0.99, hi = 100;
        if (npv(lo, dates, flows, t0) * npv(hi, dates, flows, t0) > 0) return Double.NaN;
        for (int i = 0; i < 200; i++) {
            double mid = (lo + hi) / 2, v = npv(mid, dates, flows, t0);
            if (Math.abs(v) < 1e-7) return mid;
            if (npv(lo, dates, flows, t0) * v < 0) hi = mid; else lo = mid;
        }
        return (lo + hi) / 2;
    }

    private static double npv(double rate, List<LocalDate> dates, List<Double> flows, LocalDate t0) {
        double sum = 0;
        for (int i = 0; i < flows.size(); i++) sum += flows.get(i) / Math.pow(1 + rate, ChronoUnit.DAYS.between(t0, dates.get(i)) / 365.0);
        return sum;
    }

    /** The first value of an aggregate query, or null when it is empty (an aggregate over no rows gives one row holding null). */
    private String first(String sql, Object... args) {
        var rows = jdbc.queryForList(sql, String.class, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private double indexClose(LocalDate day) {
        return jdbc.queryForList("SELECT close_value::float8 FROM swing.raw_nse_index WHERE index_name = 'Nifty 50' AND index_date <= ? ORDER BY index_date DESC LIMIT 1", Double.class, Date.valueOf(day)).stream().findFirst().orElse(0.0);
    }

    // ------------------------------------------------------------------ the page

    String build(long portfolio, LocalDate day) {
        double cash = jdbc.queryForObject("SELECT COALESCE(sum(amount), 0)::float8 FROM swing.sim_cash_ledger WHERE portfolio_id = ?", Double.class, portfolio);
        var positions = jdbc.queryForList("SELECT c.current_symbol sym, c.security_type typ, p.quantity qty, p.average_cost::float8 avg, p.opened_on, "
                + "(SELECT x.close_price::float8 FROM swing.daily_stock_prices x WHERE x.security_id = p.security_id AND x.trade_date <= ? ORDER BY x.trade_date DESC LIMIT 1) px, "
                + "(SELECT x.close_price::float8 FROM swing.daily_stock_prices x WHERE x.security_id = p.security_id AND x.trade_date <= ? ORDER BY x.trade_date DESC OFFSET 1 LIMIT 1) prev, "
                + "(SELECT x.close_price::float8 FROM swing.daily_stock_prices x WHERE x.security_id = p.security_id AND x.trade_date <= ? ORDER BY x.trade_date DESC OFFSET 5 LIMIT 1) week_ago, "
                + "(SELECT i.sma_200::float8 FROM swing.daily_stock_indicators i WHERE i.security_id = p.security_id AND i.trade_date <= ? ORDER BY i.trade_date DESC LIMIT 1) sma200 "
                + "FROM swing.sim_position p JOIN swing.symbol_config c USING (security_id) WHERE p.portfolio_id = ? AND p.position_status = 'OPEN' ORDER BY c.security_type, p.quantity * p.average_cost DESC",
                Date.valueOf(day), Date.valueOf(day), Date.valueOf(day), Date.valueOf(day), portfolio);
        double invested = 0, parked = 0, dayChange = 0;
        for (var p : positions) {
            double value = num(p, "qty") * num(p, "px");
            invested += value;
            if ("ETF".equals(p.get("typ"))) parked += value;
            if (p.get("prev") != null) dayChange += num(p, "qty") * (num(p, "px") - num(p, "prev"));
        }
        double total = cash + invested;
        List<LocalDate> dates = new ArrayList<>();
        List<Double> flows = new ArrayList<>(), bench = new ArrayList<>();
        double units = 0, net = 0;
        boolean benchKnown = true;                  // the index is not known for a deposit day before its first loaded close: then there is no honest comparison
        for (var f : jdbc.queryForList("SELECT entry_date, amount::float8 AS amount FROM swing.sim_cash_ledger WHERE portfolio_id = ? AND entry_type IN ('DEPOSIT', 'WITHDRAWAL') AND entry_date <= ? ORDER BY entry_date, ledger_id", portfolio, Date.valueOf(day))) {
            LocalDate d = ((Date) f.get("entry_date")).toLocalDate();
            double amount = ((Number) f.get("amount")).doubleValue(), idx = indexClose(d);
            dates.add(d); flows.add(-amount); bench.add(-amount);
            net += amount;
            if (idx > 0) units += amount / idx; else benchKnown = false;
        }
        double nowIdx = indexClose(day), benchValue = benchKnown && nowIdx > 0 ? units * nowIdx : Double.NaN;
        dates.add(day); flows.add(total); bench.add(benchValue);
        boolean oldEnough = ChronoUnit.DAYS.between(dates.get(0), day) >= SwingViewService.XIRR_MIN_DAYS;      // an annualised return of a few days is meaningless
        double xirr = oldEnough ? xirr(dates, flows) : Double.NaN, benchXirr = oldEnough && !Double.isNaN(benchValue) ? xirr(dates, bench) : Double.NaN;
        double totalReturn = net > 0 ? total / net - 1 : Double.NaN, benchReturn = net > 0 && !Double.isNaN(benchValue) ? benchValue / net - 1 : Double.NaN;

        StringBuilder h = new StringBuilder(32_000);
        h.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"background:#F4F6F8;margin-bottom:24px;\"><tr><td align=\"center\" style=\"padding:18px 8px;\">")
                .append("<table role=\"presentation\" width=\"680\" cellpadding=\"0\" cellspacing=\"0\" style=\"width:680px;max-width:100%;background:#ffffff;border:1px solid #E5E7EB;border-radius:10px;overflow:hidden;font-family:Inter,Segoe UI,Arial,Helvetica,sans-serif;color:#111827;\">");
        h.append("<tr><td style=\"background:#111827;padding:14px 24px;\"><table role=\"presentation\" width=\"100%\"><tr><td style=\"color:#ffffff;\">")
                .append("<img src=\"cid:").append(LOGO_CID).append("\" height=\"46\" alt=\"MITHRON\" style=\"display:block;height:46px;border:0;\">")
                .append("</td><td align=\"right\" style=\"color:#9CA3AF;font-size:12px;\">").append(day.format(LONG_DATE)).append("<br><span style=\"font-size:9px;letter-spacing:.14em;text-transform:uppercase;\">Swing newsletter</span></td></tr></table></td></tr>");

        attention(h, portfolio, day);

        h.append("<tr><td style=\"padding:16px 24px 4px 24px;\"><table role=\"presentation\" width=\"100%\"><tr>");
        tile(h, "PORTFOLIO VALUE", inr(total), "today " + signed(dayChange, true) + " (open positions)", dayChange >= 0 ? GREEN : RED);
        tile(h, "CAPITAL INVESTED", inr(net), "cash in account " + inr(cash) + " &middot; in liquid fund " + inr(parked), GREY);
        tile(h, "XIRR", pct(xirr), "Nifty 50: " + pct(benchXirr), Double.isNaN(xirr) ? GREY : xirr >= 0 ? GREEN : RED);
        tile(h, "TOTAL RETURN", pct(totalReturn), "Nifty 50: " + pct(benchReturn), Double.isNaN(totalReturn) ? GREY : totalReturn >= 0 ? GREEN : RED);
        h.append("</tr></table></td></tr>");

        gates(h, portfolio, day);
        positions(h, positions, total);
        orders(h, portfolio, day);
        signals(h, portfolio, day);
        corporateActions(h, day);

        String night = first("SELECT to_char(max(finished_at) AT TIME ZONE 'Asia/Kolkata', 'HH24:MI') FROM swing.ops_job_run WHERE job_code = 'NIGHTLY' AND business_date = ? AND job_status = 'SUCCEEDED'", Date.valueOf(day));
        String feed = first("SELECT to_char(max(finished_at) AT TIME ZONE 'Asia/Kolkata', 'DD Mon HH24:MI') FROM swing.ops_job_run WHERE step_code = 'CA_SYNC' AND job_status = 'SUCCEEDED'");
        h.append("<tr><td style=\"padding:20px 24px;\"><div style=\"border-top:1px solid #E5E7EB;padding-top:12px;font-size:11px;color:#9CA3AF;\">")
                .append("Night run finished ").append(esc(night == null ? "?" : night)).append(" &middot; announcement feed last loaded ").append(esc(feed == null ? "never" : feed)).append(" &middot; prices of ").append(day)
                .append("<br>Orders are sent one at a time, in the same windows and steps for paper and real money. XIRR counts every deposit and withdrawal; the Nifty 50 line buys index units with the same money on the same days.</div></td></tr>");
        h.append("</table></td></tr></table>");
        return h.toString();
    }

    private void attention(StringBuilder h, long portfolio, LocalDate day) {
        List<String> items = new ArrayList<>();
        for (String s : pipeline.staleHoldings()) items.add("<b>" + esc(s) + "</b>: no price for 3 or more trading days (held): suspended or delisted? check the news.");
        for (var r : jdbc.queryForList("SELECT c.current_symbol sym, a.action_type typ, a.ex_date, a.review_reason, a.held_by_portfolio FROM swing.corporate_actions a JOIN swing.symbol_config c USING (security_id) WHERE a.action_status = 'NEEDS_REVIEW' ORDER BY a.ex_date"))
            items.add("Corporate action to decide: <b>" + esc(String.valueOf(r.get("sym"))) + "</b> " + esc(String.valueOf(r.get("typ"))) + ", ex " + r.get("ex_date") + " (" + esc(String.valueOf(r.get("review_reason"))) + ")" + (Boolean.TRUE.equals(r.get("held_by_portfolio")) ? ", HELD: it is not traded until you decide" : ""));
        for (var r : jdbc.queryForList("SELECT c.current_symbol sym, e.entitled_quantity qty, e.estimated_value::float8 val FROM swing.sim_rights_entitlement e JOIN swing.corporate_actions a USING (corporate_action_id) JOIN swing.symbol_config c ON c.security_id = a.security_id WHERE e.portfolio_id = ? AND e.entitlement_status = 'OPEN'", portfolio))
            items.add("Rights to sell: <b>" + esc(String.valueOf(r.get("sym"))) + "</b>, " + r.get("qty") + " rights worth about " + inr(((Number) r.get("val")).doubleValue()) + ".");
        for (var r : jdbc.queryForList("SELECT c.current_symbol sym, o.order_status st, o.reject_code, o.order_note, o.order_purpose FROM swing.sim_trade_order o JOIN swing.symbol_config c USING (security_id) WHERE o.portfolio_id = ? AND o.planned_for_date = ? AND o.order_status IN ('REJECTED', 'PARTIAL') ORDER BY o.order_id", portfolio, Date.valueOf(day)))
            items.add("Order " + esc(String.valueOf(r.get("order_purpose"))) + " <b>" + esc(String.valueOf(r.get("sym"))) + "</b> " + esc(String.valueOf(r.get("st")).toLowerCase(Locale.ENGLISH)) + (r.get("reject_code") == null ? "" : " (" + esc(String.valueOf(r.get("reject_code"))) + ")") + (r.get("order_note") == null ? "" : ": " + esc(String.valueOf(r.get("order_note")))));
        if (items.isEmpty()) return;
        h.append("<tr><td style=\"padding:16px 24px 0 24px;\"><table role=\"presentation\" width=\"100%\" style=\"background:#ffffff;border:1px solid #E5E7EB;border-left:3px solid #DC2626;border-radius:6px;\"><tr><td style=\"padding:10px 14px;font-size:13px;color:#374151;\"><b>")
                .append(items.size()).append(items.size() == 1 ? " thing needs you" : " things need you").append("</b><br>");
        for (String i : items) h.append("&bull; ").append(i).append("<br>");
        h.append("</td></tr></table></td></tr>");
    }

    private void gates(StringBuilder h, long portfolio, LocalDate day) {
        var g = jdbc.queryForList("SELECT gate_snapshot->>'new_purchases_allowed' allowed, gate_snapshot->>'nifty_volatility_20' vol, gate_snapshot->>'small_index' idx, gate_snapshot->>'small_index_sma_50' sma, gate_snapshot->>'small_index_gate_open' idx_ok "
                + "FROM swing.strategy_run WHERE portfolio_id = ? AND business_date = ? AND run_status = 'COMPLETED'", portfolio, Date.valueOf(day));
        if (g.isEmpty()) return;
        var r = g.get(0);
        boolean allowed = "true".equals(r.get("allowed")), idxOk = "true".equals(r.get("idx_ok"));
        String vol = r.get("vol") == null ? "n/a" : String.format(Locale.ENGLISH, "%.1f%%", Double.parseDouble((String) r.get("vol")) * 100);
        String index = r.get("idx") == null || r.get("sma") == null ? "n/a" : String.format(Locale.ENGLISH, "%,.1f", Double.parseDouble((String) r.get("idx")));
        String avg = r.get("sma") == null ? "n/a" : String.format(Locale.ENGLISH, "%,.1f", Double.parseDouble((String) r.get("sma")));
        h.append("<tr><td style=\"padding:8px 24px 0 24px;font-size:12px;color:#374151;\">Trading: <b style=\"color:").append(allowed ? GREEN : RED).append(";\">").append(allowed ? "ALLOWED" : "NOT ALLOWED (no new buys, exits still run)")
                .append("</b> &nbsp;&middot;&nbsp; Nifty 50 20-day volatility ").append(vol).append(" (limit 18%)")
                .append(" &nbsp;&middot;&nbsp; Small-stock index ").append(index).append(" is <b style=\"color:").append(idxOk ? GREEN : RED).append(";\">").append(idxOk ? "above" : "below").append("</b> its 50-day average ").append(avg).append("</td></tr>");
    }

    private void positions(StringBuilder h, List<Map<String, Object>> positions, double total) {
        h.append("<tr><td style=\"padding:20px 24px 0 24px;\"><div style=\"font-size:13px;font-weight:600;margin-bottom:8px;\">Open positions <span style=\"font-weight:400;color:").append(GREY).append(";font-size:12px;\">(")
                .append(positions.stream().filter(p -> "EQUITY".equals(p.get("typ"))).count()).append(" stocks)</span></div>");
        if (positions.isEmpty()) { h.append("<div style=\"font-size:12px;color:").append(GREY).append(";\">Nothing held.</div></td></tr>"); return; }
        h.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"font-size:12px;border-collapse:collapse;\">")
                .append("<tr style=\"background:#FAFAFA;color:#9CA3AF;font-size:10px;text-transform:uppercase;letter-spacing:.09em;text-align:right;\"><td align=\"left\" style=\"padding:7px 6px;\">Stock</td><td style=\"padding:7px 6px;\">Held</td><td style=\"padding:7px 6px;\">Entry</td><td style=\"padding:7px 6px;\">Price</td><td style=\"padding:7px 6px;\">P/L</td><td style=\"padding:7px 6px;\">200-day avg (exit)</td><td style=\"padding:7px 6px;\">Cushion</td><td style=\"padding:7px 6px;\">Week</td></tr>");
        for (var p : positions) {
            boolean etf = "ETF".equals(p.get("typ"));
            double qty = num(p, "qty"), px = num(p, "px"), avg = num(p, "avg"), value = qty * px;
            double pl = avg > 0 ? px / avg - 1 : Double.NaN;
            Double sma = p.get("sma200") == null ? null : num(p, "sma200");
            double cushion = sma == null || sma == 0 ? Double.NaN : px / sma - 1;
            double week = p.get("week_ago") == null ? Double.NaN : px / num(p, "week_ago") - 1;
            double months = ChronoUnit.DAYS.between(((Date) p.get("opened_on")).toLocalDate(), LocalDate.now()) / 30.44;
            boolean near = !etf && !Double.isNaN(cushion) && cushion < 0.03;
            h.append("<tr style=\"text-align:right;border-bottom:1px solid #F3F4F6;").append(near ? "background:#FAFAFA;" : etf ? "background:#FAFAFA;" : "").append("\"><td align=\"left\" style=\"padding:7px 6px;\"><b>").append(esc(String.valueOf(p.get("sym")))).append("</b>")
                    .append(near ? " <span style=\"background:#FEE2E2;color:#B91C1C;border-radius:4px;padding:1px 5px;font-size:9px;letter-spacing:.1em;\">NEAR EXIT</span>" : "").append(etf ? " <span style=\"color:" + GREY + ";\">(parked cash)</span>" : "")
                    .append("<br><span style=\"color:").append(GREY).append(";\">").append(inr(value)).append(" &middot; ").append(String.format(Locale.ENGLISH, "%.1f%%", total > 0 ? value / total * 100 : 0)).append("</span></td>")
                    .append("<td style=\"padding:7px 6px;\">").append(etf ? "" : String.format(Locale.ENGLISH, "%.1f mo", months)).append("</td><td style=\"padding:7px 6px;\">").append(num2(avg)).append("</td><td style=\"padding:7px 6px;\">").append(num2(px)).append("</td>")
                    .append("<td style=\"padding:7px 6px;color:").append(color(pl)).append(";\"><b>").append(pct(pl)).append("</b></td><td style=\"padding:7px 6px;\">").append(etf || sma == null ? "" : num2(sma)).append("</td>")
                    .append("<td style=\"padding:7px 6px;color:").append(near ? RED : "inherit").append(";\">").append(etf ? "" : pct(cushion)).append("</td><td style=\"padding:7px 6px;color:").append(color(week)).append(";\">").append(etf ? "" : pct(week)).append("</td></tr>");
        }
        h.append("</table><div style=\"font-size:11px;color:").append(GREY).append(";margin-top:6px;\">Cushion = how far the price is above the 200-day average; a close below it sells the stock. Week = move over the last 5 trading days: the big movers are the ones to read the news for.</div></td></tr>");
    }

    private void orders(StringBuilder h, long portfolio, LocalDate day) {
        var rows = jdbc.queryForList("SELECT o.order_id, o.side, o.order_purpose purpose, c.current_symbol sym, o.quantity qty, o.filled_quantity filled, o.order_status st, o.order_note note, o.reject_code, o.attempts, o.limit_price::float8 lim, "
                + "to_char(min(e.executed_at) AT TIME ZONE 'Asia/Kolkata', 'HH24:MI') at, sum(e.gross_value)::float8 gross, sum(e.charges_total)::float8 fees FROM swing.sim_trade_order o JOIN swing.symbol_config c USING (security_id) "
                + "LEFT JOIN swing.sim_trade_execution e ON e.order_id = o.order_id WHERE o.portfolio_id = ? AND o.planned_for_date = ? AND o.order_status <> 'PLANNED' GROUP BY o.order_id, c.current_symbol ORDER BY o.order_id", portfolio, Date.valueOf(day));
        h.append("<tr><td style=\"padding:20px 24px 0 24px;\"><div style=\"font-size:13px;font-weight:600;margin-bottom:8px;\">Today&rsquo;s orders</div>");
        if (rows.isEmpty()) { h.append("<div style=\"font-size:12px;color:").append(GREY).append(";\">No orders today.</div></td></tr>"); return; }
        h.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"font-size:12px;border-collapse:collapse;\"><tr style=\"background:#FAFAFA;color:#9CA3AF;font-size:10px;text-transform:uppercase;letter-spacing:.09em;text-align:right;\"><td align=\"left\" style=\"padding:7px 6px;\">Time</td><td align=\"left\" style=\"padding:7px 6px;\">Order</td><td style=\"padding:7px 6px;\">Qty</td><td style=\"padding:7px 6px;\">Avg price</td><td style=\"padding:7px 6px;\">Value</td><td style=\"padding:7px 6px;\">Charges</td><td align=\"left\" style=\"padding:7px 6px;\">Result</td></tr>");
        for (var r : rows) {
            long filled = ((Number) r.get("filled")).longValue(), qty = ((Number) r.get("qty")).longValue();
            double gross = r.get("gross") == null ? 0 : ((Number) r.get("gross")).doubleValue(), fees = r.get("fees") == null ? 0 : ((Number) r.get("fees")).doubleValue();
            String st = String.valueOf(r.get("st"));
            String result = switch (st) { case "FILLED" -> "filled"; case "PARTIAL" -> "partial: " + filled + " of " + qty; case "REJECTED" -> "refused" + (r.get("reject_code") == null ? "" : " (" + r.get("reject_code") + ")"); default -> "not filled"; };
            String col = st.equals("FILLED") ? GREEN : st.equals("PARTIAL") ? AMBER : RED;
            boolean buy = "BUY".equals(r.get("side"));
            h.append("<tr style=\"text-align:right;border-bottom:1px solid #F3F4F6;\"><td align=\"left\" style=\"padding:7px 6px;\">").append(r.get("at") == null ? "" : r.get("at")).append("</td><td align=\"left\" style=\"padding:7px 6px;\"><span style=\"color:").append(buy ? GREEN : RED).append(";\"><b>")
                    .append("PARKING".equals(r.get("purpose")) ? "PARK" : r.get("side")).append("</b></span> ").append(esc(String.valueOf(r.get("sym")))).append("</td><td style=\"padding:7px 6px;\">").append(filled > 0 ? filled : qty).append("</td><td style=\"padding:7px 6px;\">")
                    .append(filled > 0 ? num2(gross / filled) : "").append("</td><td style=\"padding:7px 6px;\">").append(filled > 0 ? inr(gross) : "").append("</td><td style=\"padding:7px 6px;\">").append(filled > 0 ? num2(fees) : "")
                    .append("</td><td align=\"left\" style=\"padding:7px 6px;color:").append(col).append(";\">").append(esc(result)).append(r.get("note") == null ? "" : " &middot; " + esc(String.valueOf(r.get("note")))).append("</td></tr>");
        }
        h.append("</table></td></tr>");
    }

    private static String why(String reason, Object rank) {
        return switch (String.valueOf(reason)) {
            case "TREND_UP_RANKED_BY_MOMENTUM" -> "above 50- and 200-day averages, within 10% of the 1-year high, #" + rank + " by 6-month momentum";
            case "CLOSE_BELOW_SMA200" -> "closed below its 200-day average";
            case "CLOSE_BELOW_SMA100_AFTER_PROFIT" -> "after a big profit, closed below its 100-day average";
            case "PROFIT_TARGET_REACHED" -> "profit target reached: sell a tenth";
            default -> String.valueOf(reason);
        };
    }

    private void signals(StringBuilder h, long portfolio, LocalDate day) {
        var rows = jdbc.queryForList("SELECT s.signal_type typ, s.reason_code reason, s.rank_no, c.current_symbol sym, s.signal_close_price::float8 close, i.sma_50::float8 sma50, i.sma_200::float8 sma200, i.high_252::float8 high252, i.momentum_126::float8 mom "
                + "FROM swing.strategy_signal s JOIN swing.strategy_run r USING (run_id) JOIN swing.symbol_config c USING (security_id) LEFT JOIN swing.daily_stock_indicators i ON i.security_id = s.security_id AND i.trade_date = r.business_date "
                + "WHERE r.portfolio_id = ? AND r.business_date = ? AND r.run_status = 'COMPLETED' ORDER BY (s.signal_type = 'ENTRY'), s.rank_no, c.current_symbol", portfolio, Date.valueOf(day));
        h.append("<tr><td style=\"padding:20px 24px 0 24px;\"><div style=\"font-size:13px;font-weight:600;margin-bottom:8px;\">Signals for tomorrow <span style=\"font-weight:400;color:").append(GREY).append(";font-size:12px;\">(from tonight&rsquo;s close)</span></div>");
        if (rows.isEmpty()) { h.append("<div style=\"font-size:12px;color:").append(GREY).append(";\">No signals.</div></td></tr>"); return; }
        h.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"font-size:12px;border-collapse:collapse;\"><tr style=\"background:#FAFAFA;color:#9CA3AF;font-size:10px;text-transform:uppercase;letter-spacing:.09em;text-align:right;\"><td align=\"left\" style=\"padding:7px 6px;\">Signal</td><td align=\"left\" style=\"padding:7px 6px;\">Why</td><td style=\"padding:7px 6px;\">Close</td><td style=\"padding:7px 6px;\">50d</td><td style=\"padding:7px 6px;\">200d</td><td style=\"padding:7px 6px;\">252d high</td><td style=\"padding:7px 6px;\">6-mo mom.</td></tr>");
        int shown = 0;
        for (var r : rows) {
            if (++shown > 25) break;
            boolean entry = "ENTRY".equals(r.get("typ"));
            h.append("<tr style=\"text-align:right;border-bottom:1px solid #F3F4F6;\"><td align=\"left\" style=\"padding:7px 6px;\"><span style=\"color:").append(entry ? GREEN : RED).append(";\"><b>").append(entry ? "BUY #" + r.get("rank_no") : "PARTIAL_EXIT".equals(r.get("typ")) ? "SELL PART" : "SELL").append("</b></span> ").append(esc(String.valueOf(r.get("sym"))))
                    .append("</td><td align=\"left\" style=\"padding:7px 6px;\">").append(esc(why(String.valueOf(r.get("reason")), r.get("rank_no")))).append("</td><td style=\"padding:7px 6px;\">").append(r.get("close") == null ? "" : num2(num(r, "close")))
                    .append("</td><td style=\"padding:7px 6px;\">").append(r.get("sma50") == null ? "" : num2(num(r, "sma50"))).append("</td><td style=\"padding:7px 6px;\">").append(r.get("sma200") == null ? "" : num2(num(r, "sma200")))
                    .append("</td><td style=\"padding:7px 6px;\">").append(r.get("high252") == null ? "" : num2(num(r, "high252"))).append("</td><td style=\"padding:7px 6px;\">").append(r.get("mom") == null ? "" : pct(num(r, "mom"))).append("</td></tr>");
        }
        h.append("</table><div style=\"font-size:11px;color:").append(GREY).append(";margin-top:6px;\">Buys are sized at up to 10% of the account each; the plan is executed from 09:17 tomorrow, one order at a time.</div></td></tr>");
    }

    private void corporateActions(StringBuilder h, LocalDate day) {
        LocalDate end = day;
        for (int i = 0; i < 3; i++) end = calendar.nextTradingDay(end);
        var rows = jdbc.queryForList("SELECT a.ex_date, c.current_symbol sym, a.action_type typ, a.action_status st, a.review_reason, a.review_note, a.held_by_portfolio held, a.observed_factor::float8 obs, r.subject "
                + "FROM swing.corporate_actions a JOIN swing.symbol_config c USING (security_id) LEFT JOIN swing.raw_nse_corporate_actions r USING (raw_action_id) "
                + "WHERE a.ex_date BETWEEN ? AND ? AND (a.action_status = 'NEEDS_REVIEW' OR EXISTS (SELECT 1 FROM swing.sim_position p WHERE p.security_id = a.security_id AND p.position_status = 'OPEN')) ORDER BY a.ex_date, c.current_symbol LIMIT 30", Date.valueOf(day), Date.valueOf(end));
        h.append("<tr><td style=\"padding:20px 24px 0 24px;\"><div style=\"font-size:13px;font-weight:600;margin-bottom:8px;\">Corporate actions <span style=\"font-weight:400;color:").append(GREY).append(";font-size:12px;\">(held stocks, today to ").append(end.format(SHORT_DATE)).append(")</span></div>");
        if (rows.isEmpty()) { h.append("<div style=\"font-size:12px;color:").append(GREY).append(";\">None for the stocks held.</div></td></tr>"); return; }
        h.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"font-size:12px;border-collapse:collapse;\"><tr style=\"background:#FAFAFA;color:#9CA3AF;font-size:10px;text-transform:uppercase;letter-spacing:.09em;text-align:left;\"><td style=\"padding:7px 6px;\">Ex-date</td><td style=\"padding:7px 6px;\">Stock</td><td style=\"padding:7px 6px;\">Action</td><td style=\"padding:7px 6px;\">Handling</td></tr>");
        for (var r : rows) {
            String st = String.valueOf(r.get("st")), typ = String.valueOf(r.get("typ"));
            String handling = switch (st) {
                case "APPLIED" -> "applied automatically" + (r.get("review_note") == null ? "" : " (" + r.get("review_note") + ")");
                case "PENDING" -> "decided on the ex-date price";
                case "NEEDS_REVIEW" -> "needs your decision: " + r.get("review_reason");
                case "IGNORED" -> typ.equals("PRICE_JUMP") ? "real market move x" + String.format(Locale.ENGLISH, "%.2f", r.get("obs")) + " (no announcement)" : "nothing to adjust";
                default -> st.toLowerCase(Locale.ENGLISH);
            };
            String col = st.equals("NEEDS_REVIEW") ? RED : st.equals("PENDING") ? AMBER : st.equals("APPLIED") ? GREEN : GREY;
            LocalDate ex = ((Date) r.get("ex_date")).toLocalDate();
            h.append("<tr style=\"border-bottom:1px solid #F3F4F6;\"><td style=\"padding:7px 6px;\">").append(ex.equals(day) ? "today" : ex.format(SHORT_DATE)).append("</td><td style=\"padding:7px 6px;\"><b>").append(esc(String.valueOf(r.get("sym")))).append("</b></td><td style=\"padding:7px 6px;\">")
                    .append(esc(r.get("subject") != null ? String.valueOf(r.get("subject")) : typ)).append("</td><td style=\"padding:7px 6px;color:").append(col).append(";\">").append(esc(handling)).append("</td></tr>");
        }
        h.append("</table></td></tr>");
    }

    // ------------------------------------------------------------------ formatting

    private static void tile(StringBuilder h, String label, String value, String sub, String subColor) {
        h.append("<td width=\"25%\" style=\"padding:4px;vertical-align:top;\"><table role=\"presentation\" width=\"100%\" style=\"background:#ffffff;border:1px solid #E5E7EB;border-radius:8px;\"><tr><td style=\"padding:12px 14px;\"><div style=\"font-size:10px;font-weight:500;letter-spacing:.09em;text-transform:uppercase;color:#9CA3AF;\">").append(label)
                .append("</div><div style=\"font-size:22px;font-weight:600;letter-spacing:-.025em;color:#111827;\">").append(value).append("</div><div style=\"font-size:12px;color:").append(subColor).append(";\">").append(sub).append("</div></td></tr></table></td>");
    }

    private static double num(Map<String, Object> row, String key) {
        Object v = row.get(key);
        return v == null ? 0 : ((Number) v).doubleValue();
    }

    static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    static String num2(double v) { return String.format(Locale.ENGLISH, "%,.2f", v); }

    static String pct(double v) { return Double.isNaN(v) || Double.isInfinite(v) ? "n/a" : String.format(Locale.ENGLISH, "%+.1f%%", v * 100); }

    private static String color(double v) { return Double.isNaN(v) ? "inherit" : v >= 0 ? GREEN : RED; }

    private static String signed(double v, boolean rupees) { return (v >= 0 ? "+" : "&minus;") + inr(Math.abs(v)); }

    /** Rupees with Indian digit grouping (12,34,567). */
    static String inr(double v) {
        long n = Math.round(Math.abs(v));
        String s = Long.toString(n), out;
        if (s.length() <= 3) out = s;
        else {
            String head = s.substring(0, s.length() - 3), tail = s.substring(s.length() - 3);
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < head.length(); i++) {
                if (i > 0 && (head.length() - i) % 2 == 0) b.append(',');
                b.append(head.charAt(i));
            }
            out = b + "," + tail;
        }
        return (v < 0 ? "&minus;" : "") + "&#8377;" + out;
    }
}
