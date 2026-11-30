package com.trading.scanner.swing.data;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Turns NSE announcements into price factors, and only trusts a factor when the real price move on the ex-date agrees with it.
 * The rules are the ones that built the research data (verified on 2008-2026): bonus a:b gives b/(a+b), a face-value split or
 * consolidation gives to/from, a factor is applied only if the observed close ratio is within a factor of 1.4 of it.
 * Anything that is not clearly one of those (demerger, merger, capital reduction, unreadable text, mismatch, a big price jump with
 * no announcement) becomes NEEDS_REVIEW: the stock is not bought and its automatic exits pause until a person decides.
 * Rights issues are adjusted with the theoretical ex-rights price (see rightsFactor) when the terms are plain and the real price move
 * agrees within 15 percent. We never subscribe: the entitlement of a held stock is tracked in rights_entitlement and the owner sells it
 * by hand, prompted by a daily reminder until the sale is confirmed.
 */
@Component
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class CorporateActionService {

    /** What one announcement text means. factors are the price factors it implies (empty if none). */
    public record Parsed(String type, List<Double> factors, Double ratioNumerator, Double ratioDenominator, String status, String reason) {}
    public record Applied(long securityId, LocalDate exDate, long actionId, double factor) {}
    public record Review(long actionId, String symbol, LocalDate exDate, String actionType, String reason, boolean held) {}

    static final double TOLERANCE_LOG = Math.log(1.40);
    static final double JUMP_DOWN = 0.55;
    static final double JUMP_UP = 1.80;
    static final int NO_PRICE_DAYS = 7;
    static final double RIGHTS_TOLERANCE_LOG = Math.log(1.15);
    static final double RIGHTS_MIN_FACTOR = 0.5;
    /** Days after the ex-date after which an unsold entitlement is written off (the real window is shorter; the owner confirms the dates on the offer letter). */
    static final int RIGHTS_WINDOW_DAYS = 21;
    static final int RIGHTS_HEADS_UP_DAYS = 10;

    /** Terms of a plain rights issue: newShares for every oldShares held, at issuePrice (face value plus premium). */
    public record Rights(double newShares, double oldShares, double issuePrice) {}
    private static final Pattern RIGHTS_TERMS = Pattern.compile("rights\\s*(?:issue)?\\s*-?\\s*:?\\s*(\\d+)\\s*:\\s*(\\d+)\\s*(?:@|at)?\\s*(?:premium|prem|prm)\\s*(?:of\\s*)?(?:rs|re)?\\.?\\s*([0-9.]+)");
    private static final Pattern ANY_RATIO = Pattern.compile("\\d+\\s*:\\s*\\d+");
    private static final String[] RIGHTS_SPECIAL = {"partly", "warrant", "debenture", "ccps", "ccd", "convertible", "compulsor", "preference"};

    private static final Pattern BONUS = Pattern.compile("bonus[^0-9]{0,30}?(\\d+(?:\\.\\d+)?)\\s*:\\s*(\\d+(?:\\.\\d+)?)");
    private static final Pattern MONEY = Pattern.compile("(?:rs|re)\\.?\\s*(\\d+(?:\\.\\d+)?)");
    private static final Pattern FROM_TO = Pattern.compile("from\\s*(?:rs\\.?|re\\.?)?\\s*(\\d+(?:\\.\\d+)?).*?to\\s*(?:face value)?\\s*(?:rs\\.?|re\\.?)?\\s*(\\d+(?:\\.\\d+)?)");
    private static final String[] SPLIT_WORDS = {"split", "splt", "sub-division", "subdivision", "sub division", "consolidation"};
    private static final String[] NOT_EQUITY_BONUS = {"debenture", "dvr", " deb", "ncrps", "preference", "ccps"};

    private final JdbcTemplate jdbc;

    public CorporateActionService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------ reading the text (pure)

    public static Parsed classify(String subject) {
        String s = subject.toLowerCase();
        boolean equityBonus = true;
        for (String w : NOT_EQUITY_BONUS) if (s.contains(w)) equityBonus = false;
        List<Double> factors = new ArrayList<>();
        Double num = null, den = null;
        boolean hasSplit = false;
        var bm = BONUS.matcher(s);
        if (equityBonus && bm.find()) {
            double a = Double.parseDouble(bm.group(1)), b = Double.parseDouble(bm.group(2));
            if (a > 0 && b > 0) { factors.add(b / (a + b)); num = a; den = b; }
        }
        int pos = Integer.MAX_VALUE;
        for (String w : SPLIT_WORDS) { int i = s.indexOf(w); if (i >= 0) pos = Math.min(pos, i); }
        if (pos != Integer.MAX_VALUE) {
            String tail = s.substring(pos);
            List<Double> money = new ArrayList<>();
            var mm = MONEY.matcher(tail);
            while (mm.find()) money.add(Double.parseDouble(mm.group(1)));
            if (money.size() < 2) {
                var fm = FROM_TO.matcher(tail);
                if (fm.find()) { money = List.of(Double.parseDouble(fm.group(1)), Double.parseDouble(fm.group(2))); }
            }
            if (money.size() >= 2 && money.get(0) > 0 && money.get(1) > 0 && !money.get(0).equals(money.get(1))) {
                factors.add(money.get(1) / money.get(0)); hasSplit = true; num = money.get(0); den = money.get(1);
            }
        }
        if (!factors.isEmpty()) {
            String type = hasSplit ? (factors.get(factors.size() - 1) > 1 ? "CONSOLIDATION" : "SPLIT") : "BONUS";
            return new Parsed(type, factors, num, den, "PENDING", null);
        }
        if (equityBonus && s.contains("bonus")) return new Parsed("BONUS", List.of(), null, null, "NEEDS_REVIEW", "UNPARSED_TEXT");
        if (pos != Integer.MAX_VALUE && !s.contains("capital reduction")) return new Parsed("SPLIT", List.of(), null, null, "NEEDS_REVIEW", "UNPARSED_TEXT");
        if (s.contains("demerger") || s.contains("de-merger") || s.contains("spin")) return new Parsed("DEMERGER", List.of(), null, null, "PENDING", null);
        if (s.contains("amalgamation") || s.contains("merger") || s.contains("scheme of arrangement") || s.contains("reconstruction")) return new Parsed("MERGER", List.of(), null, null, "PENDING", null);
        if (s.contains("capital reduction")) return new Parsed("CAPITAL_REDUCTION", List.of(), null, null, "NEEDS_REVIEW", "CAPITAL_REDUCTION");
        if (s.contains("rights")) return new Parsed("RIGHTS", List.of(), null, null, "PENDING", null);
        return new Parsed("IGNORED", List.of(), null, null, "IGNORED", null);
    }

    /** Why a rights announcement cannot be adjusted automatically, or null when its terms are plain. */
    static String rightsProblem(String subject, String faceValue) {
        String s = subject.toLowerCase();
        for (String w : RIGHTS_SPECIAL) if (s.contains(w)) return "RIGHTS_SPECIAL_TERMS";
        var ratios = ANY_RATIO.matcher(s);
        int count = 0;
        while (ratios.find()) count++;
        if (count > 1) return "RIGHTS_SPECIAL_TERMS";
        if (!RIGHTS_TERMS.matcher(s).find()) return s.contains("prem") || s.contains("prm") ? "RIGHTS_UNPARSED_TEXT" : "RIGHTS_NO_PREMIUM";
        return rightsFaceValue(faceValue) == null ? "RIGHTS_NO_FACE_VALUE" : null;
    }

    private static Double rightsFaceValue(String faceValue) {
        try {
            double fv = Double.parseDouble(faceValue == null ? "" : faceValue.replaceAll("[^0-9.]", ""));
            return fv > 0 ? fv : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Terms of a plain rights issue, or null if rightsProblem would object. */
    public static Rights parseRights(String subject, String faceValue) {
        if (rightsProblem(subject, faceValue) != null) return null;
        var m = RIGHTS_TERMS.matcher(subject.toLowerCase());
        m.find();
        return new Rights(Double.parseDouble(m.group(1)), Double.parseDouble(m.group(2)), rightsFaceValue(faceValue) + Double.parseDouble(m.group(3)));
    }

    /** Theoretical ex-rights price divided by the price before: (old * price + new * issue) / ((old + new) * price). Below 1 when the issue price is under the market price. */
    public static double rightsFactor(Rights r, double priceBefore) {
        return (r.oldShares() * priceBefore + r.newShares() * r.issuePrice()) / ((r.oldShares() + r.newShares()) * priceBefore);
    }

    /** Best product of a subset of the expected factors that explains the observed ratio, or null. The largest matching subset wins; ties go to the closest. */
    static double[] bestMatch(double[] factors, double observed) {
        double[] best = null;
        int bestSize = 0;
        for (int mask = 1; mask < (1 << factors.length); mask++) {
            double prod = 1;
            int size = Integer.bitCount(mask);
            for (int i = 0; i < factors.length; i++) if ((mask & (1 << i)) != 0) prod *= factors[i];
            double err = Math.abs(Math.log(observed / prod));
            if (err <= TOLERANCE_LOG && (best == null || size > bestSize || (size == bestSize && err < best[1]))) { best = new double[]{prod, err, mask}; bestSize = size; }
        }
        return best;
    }

    // ------------------------------------------------------------------ database steps

    /** Classifies announcements that have not been looked at yet and have a security we know. Returns the number of new actions. */
    @Transactional
    public int classifyNew() {
        var rows = jdbc.queryForList("SELECT r.raw_action_id, c.security_id, r.ex_date, r.subject, r.face_value FROM swing.raw_nse_corporate_actions r "
                + "JOIN LATERAL (SELECT h.security_id FROM swing.symbol_config_history h WHERE (h.symbol = r.symbol OR h.isin = r.isin) AND h.valid_from <= r.ex_date + 7 ORDER BY h.valid_from DESC LIMIT 1) c ON TRUE WHERE NOT EXISTS (SELECT 1 FROM swing.corporate_actions a WHERE a.raw_action_id = r.raw_action_id)");
        for (var row : rows) {
            String subject = (String) row.get("subject");
            Parsed p = classify(subject);
            double expected = p.factors().stream().reduce(1.0, (a, b) -> a * b);
            Double issue = null;
            Double ratioNum = p.ratioNumerator(), ratioDen = p.ratioDenominator();
            String status = p.status(), reason = p.reason();
            if (p.type().equals("RIGHTS")) {
                String problem = rightsProblem(subject, (String) row.get("face_value"));
                if (problem != null) { status = "NEEDS_REVIEW"; reason = problem; }
                else {
                    Rights r = parseRights(subject, (String) row.get("face_value"));
                    issue = r.issuePrice(); ratioNum = r.newShares(); ratioDen = r.oldShares();
                }
            }
            jdbc.update("INSERT INTO swing.corporate_actions (raw_action_id, security_id, ex_date, action_source, action_type, ratio_numerator, ratio_denominator, expected_factor, issue_price, action_status, review_reason, held_by_portfolio) "
                            + "VALUES (?,?,?,'NSE_ANNOUNCEMENT',?,?,?,?,?,?,?, EXISTS (SELECT 1 FROM swing.sim_position p WHERE p.security_id = ? AND p.position_status = 'OPEN'))",
                    row.get("raw_action_id"), row.get("security_id"), row.get("ex_date"), p.type(), ratioNum, ratioDen,
                    p.factors().isEmpty() ? null : expected, issue, status, reason, row.get("security_id"));
        }
        return rows.size();
    }

    /** Close of the security on the first trading day on or after the ex-date, divided by the close of the last day before it (raw prices, so renames and ISIN changes do not matter). Null if either is missing. */
    Double observedRatio(long securityId, LocalDate exDate) {
        var after = jdbc.queryForList("SELECT close_price FROM swing.v_security_raw_price WHERE security_id = ? AND trade_date >= ? AND trade_date <= ?::date + " + NO_PRICE_DAYS + " ORDER BY trade_date LIMIT 1",
                Double.class, securityId, Date.valueOf(exDate), Date.valueOf(exDate));
        var before = jdbc.queryForList("SELECT close_price FROM swing.v_security_raw_price WHERE security_id = ? AND trade_date < ? ORDER BY trade_date DESC LIMIT 1", Double.class, securityId, Date.valueOf(exDate));
        return after.isEmpty() || before.isEmpty() ? null : after.get(0) / before.get(0);
    }

    /** Decides every PENDING action whose ex-date has a price: applies it if the price agrees, otherwise sends it to review. Returns the factors that started to be used. */
    @Transactional
    public List<Applied> settle(LocalDate asOf) {
        var groups = jdbc.queryForList("SELECT a.security_id, a.ex_date FROM swing.corporate_actions a "
                + "WHERE a.action_status = 'PENDING' AND a.action_type NOT IN ('RIGHTS', 'DEMERGER', 'MERGER') AND a.ex_date <= ? GROUP BY 1, 2 ORDER BY 2, 1", Date.valueOf(asOf));
        List<Applied> applied = new ArrayList<>();
        for (var g : groups) {
            long sec = ((Number) g.get("security_id")).longValue();
            LocalDate ex = ((Date) g.get("ex_date")).toLocalDate();
            var actions = jdbc.queryForList("SELECT corporate_action_id, subject FROM swing.corporate_actions a JOIN swing.raw_nse_corporate_actions r USING (raw_action_id) "
                    + "WHERE a.security_id = ? AND a.ex_date = ? AND a.action_status = 'PENDING' AND a.action_type NOT IN ('RIGHTS', 'DEMERGER', 'MERGER') ORDER BY corporate_action_id", sec, Date.valueOf(ex));
            Double obs = observedRatio(sec, ex);
            if (obs == null) {
                if (asOf.isAfter(ex.plusDays(NO_PRICE_DAYS))) review(sec, ex, "NO_PRICE_DATA", null);
                continue;
            }
            List<Long> ids = new ArrayList<>();
            List<Double> items = new ArrayList<>();
            for (var a : actions) {
                for (double f : classify((String) a.get("subject")).factors()) { ids.add(((Number) a.get("corporate_action_id")).longValue()); items.add(f); }
            }
            double[] m = bestMatch(items.stream().mapToDouble(Double::doubleValue).toArray(), obs);
            if (m == null) {
                review(sec, ex, Math.abs(Math.log(obs)) < 0.05 ? "NO_PRICE_MOVE" : "MISMATCH", obs);
                continue;
            }
            int mask = (int) m[2];
            long first = -1;
            for (int i = 0; i < ids.size(); i++) {
                boolean used = (mask & (1 << i)) != 0;
                if (used && first < 0) first = ids.get(i);
            }
            jdbc.update("INSERT INTO swing.price_adjustment_config (security_id, ex_date, corporate_action_id, adjustment_factor, created_by) VALUES (?,?,?,?,'AUTO') "
                    + "ON CONFLICT (security_id, ex_date) DO UPDATE SET adjustment_factor = excluded.adjustment_factor, corporate_action_id = excluded.corporate_action_id, is_active = TRUE", sec, Date.valueOf(ex), first, m[0]);
            for (var a : actions) {
                long id = ((Number) a.get("corporate_action_id")).longValue();
                boolean used = false;
                for (int i = 0; i < ids.size(); i++) if (ids.get(i) == id && (mask & (1 << i)) != 0) used = true;
                jdbc.update("UPDATE swing.corporate_actions SET action_status = ?, observed_factor = ?, reviewed_by = 'AUTO', reviewed_at = now(), updated_at = now(), "
                                + "review_note = ? WHERE corporate_action_id = ?", used ? "APPLIED" : "REJECTED", obs,
                        used ? "price moved x" + String.format("%.4f", obs) + ", used factor " + String.format("%.6f", m[0]) : "not part of the price move on the ex-date", id);
            }
            applied.add(new Applied(sec, ex, first, m[0]));
        }
        settleRights(asOf, applied);
        settleSpinOffs(asOf, applied);
        return applied;
    }

    static final double DEMERGER_MIN_FACTOR = 0.40;
    static final double DEMERGER_NO_EFFECT = 0.98;
    static final double MERGER_NO_EFFECT_LOW = 0.85;
    static final double NO_EFFECT_HIGH = 1.18;

    /**
     * Demergers and mergers, decided by the real price move on the ex-date. A demerger that cuts the price to between 40 and 98 percent is applied with the
     * observed ratio as its factor (the spun-off business leaves the price; the share count stays). A demerger move of 98 to 118 percent has nothing to adjust.
     * A merger where our stock is the acquirer moves little (85 to 118 percent: nothing to adjust); where it is the acquired company it stops trading, and then
     * the owner converts the position (PositionAdjuster.convertMerger). Anything else, or another action on the same date, goes to review.
     */
    private void settleSpinOffs(LocalDate asOf, List<Applied> applied) {
        var rows = jdbc.queryForList("SELECT corporate_action_id, security_id, ex_date, action_type FROM swing.corporate_actions "
                + "WHERE action_type IN ('DEMERGER', 'MERGER') AND action_status = 'PENDING' AND ex_date <= ? ORDER BY ex_date, corporate_action_id", Date.valueOf(asOf));
        for (var a : rows) {
            long id = ((Number) a.get("corporate_action_id")).longValue(), sec = ((Number) a.get("security_id")).longValue();
            LocalDate ex = ((Date) a.get("ex_date")).toLocalDate();
            boolean demerger = "DEMERGER".equals(a.get("action_type"));
            Double obs = observedRatio(sec, ex);
            if (obs == null) {
                if (asOf.isAfter(ex.plusDays(NO_PRICE_DAYS))) decide(id, "NEEDS_REVIEW", demerger ? "NO_PRICE_DATA" : "MERGER_STOPPED_TRADING", null, null,
                        demerger ? null : "no price after the ex-date: if the company was acquired, convert the position into the acquirer's shares");
                continue;
            }
            String moved = "price moved x" + String.format("%.4f", obs);
            if (obs >= (demerger ? DEMERGER_NO_EFFECT : MERGER_NO_EFFECT_LOW) && obs <= NO_EFFECT_HIGH) decide(id, "IGNORED", "NO_PRICE_EFFECT", null, obs, moved + ": nothing to adjust");
            else if (!demerger || obs < DEMERGER_MIN_FACTOR || obs > NO_EFFECT_HIGH) decide(id, "NEEDS_REVIEW", "MISMATCH", null, obs, moved);
            else if (jdbc.queryForObject("SELECT count(*) FROM swing.price_adjustment_config WHERE security_id = ? AND ex_date = ?", Integer.class, sec, Date.valueOf(ex)) > 0) decide(id, "NEEDS_REVIEW", "DEMERGER_WITH_OTHER_ACTION", null, obs, moved);
            else {
                jdbc.update("INSERT INTO swing.price_adjustment_config (security_id, ex_date, corporate_action_id, adjustment_factor, created_by) VALUES (?,?,?,?,'AUTO')", sec, Date.valueOf(ex), id, obs);
                decide(id, "APPLIED", null, obs, obs, "demerger: " + moved + " and the history is scaled by the same factor");
                applied.add(new Applied(sec, ex, id, obs));
            }
        }
    }

    /** Rights issues: factor from the theoretical ex-rights price, applied only if the real move agrees within 15 percent and the factor is between 0.5 and 1. */
    private void settleRights(LocalDate asOf, List<Applied> applied) {
        var rows = jdbc.queryForList("SELECT corporate_action_id, security_id, ex_date, ratio_numerator, ratio_denominator, issue_price FROM swing.corporate_actions "
                + "WHERE action_type = 'RIGHTS' AND action_status = 'PENDING' AND ex_date <= ? ORDER BY ex_date, corporate_action_id", Date.valueOf(asOf));
        for (var a : rows) {
            long id = ((Number) a.get("corporate_action_id")).longValue(), sec = ((Number) a.get("security_id")).longValue();
            LocalDate ex = ((Date) a.get("ex_date")).toLocalDate();
            Double obs = observedRatio(sec, ex);
            var before = jdbc.queryForList("SELECT close_price FROM swing.v_security_raw_price WHERE security_id = ? AND trade_date < ? ORDER BY trade_date DESC LIMIT 1", Double.class, sec, Date.valueOf(ex));
            if (obs == null || before.isEmpty()) {
                if (asOf.isAfter(ex.plusDays(NO_PRICE_DAYS))) decide(id, "NEEDS_REVIEW", "NO_PRICE_DATA", null, null, null);
                continue;
            }
            Rights r = new Rights(((Number) a.get("ratio_numerator")).doubleValue(), ((Number) a.get("ratio_denominator")).doubleValue(), ((Number) a.get("issue_price")).doubleValue());
            double f = rightsFactor(r, before.get(0));
            if (f >= 1) decide(id, "IGNORED", "ISSUE_ABOVE_MARKET", f, obs, "issue price " + r.issuePrice() + " is not below the market price " + before.get(0));
            else if (f < RIGHTS_MIN_FACTOR) decide(id, "NEEDS_REVIEW", "RIGHTS_FACTOR_TOO_LOW", f, obs, null);
            else if (Math.abs(Math.log(obs / f)) > RIGHTS_TOLERANCE_LOG) decide(id, "NEEDS_REVIEW", "MISMATCH", f, obs, "formula x" + String.format("%.4f", f) + " but price moved x" + String.format("%.4f", obs));
            else if (jdbc.queryForObject("SELECT count(*) FROM swing.price_adjustment_config WHERE security_id = ? AND ex_date = ?", Integer.class, sec, Date.valueOf(ex)) > 0) decide(id, "NEEDS_REVIEW", "RIGHTS_WITH_OTHER_ACTION", f, obs, null);
            else {
                jdbc.update("INSERT INTO swing.price_adjustment_config (security_id, ex_date, corporate_action_id, adjustment_factor, created_by) VALUES (?,?,?,?,'AUTO')", sec, Date.valueOf(ex), id, f);
                decide(id, "APPLIED", null, f, obs, "theoretical ex-rights factor " + String.format("%.6f", f) + ", price moved x" + String.format("%.4f", obs));
                applied.add(new Applied(sec, ex, id, f));
            }
        }
    }

    private void decide(long actionId, String status, String reason, Double expected, Double observed, String note) {
        jdbc.update("UPDATE swing.corporate_actions SET action_status = ?, review_reason = ?, expected_factor = COALESCE(?, expected_factor), observed_factor = ?, review_note = ?, "
                + "reviewed_by = CASE WHEN ? IN ('APPLIED', 'IGNORED') THEN 'AUTO' END, reviewed_at = CASE WHEN ? IN ('APPLIED', 'IGNORED') THEN now() END, updated_at = now(), "
                + "held_by_portfolio = EXISTS (SELECT 1 FROM swing.sim_position p WHERE p.security_id = corporate_actions.security_id AND p.position_status = 'OPEN') WHERE corporate_action_id = ?",
                status, reason, expected, observed, note, status, status, actionId);
    }

    // ------------------------------------------------------------------ rights entitlements (we never subscribe; the owner sells the entitlement by hand)

    /** Creates the entitlement of every position that held the stock before the ex-date of a rights issue. Returns the number created. */
    @Transactional
    public int createEntitlements(LocalDate asOf) {
        var rows = jdbc.queryForList("SELECT a.corporate_action_id, a.security_id, a.ex_date, a.ratio_numerator, a.ratio_denominator, a.issue_price, a.action_status, p.position_id, p.portfolio_id, "
                + "(SELECT e.quantity_after FROM swing.sim_position_event e WHERE e.position_id = p.position_id AND e.event_date < a.ex_date ORDER BY e.event_date DESC, e.event_id DESC LIMIT 1) AS shares "
                + "FROM swing.corporate_actions a JOIN swing.sim_position p ON p.security_id = a.security_id AND p.opened_on < a.ex_date AND (p.closed_on IS NULL OR p.closed_on >= a.ex_date) "
                + "WHERE a.action_type = 'RIGHTS' AND a.issue_price IS NOT NULL AND a.ex_date <= ? AND a.action_status <> 'REJECTED' "
                + "AND NOT EXISTS (SELECT 1 FROM swing.sim_rights_entitlement r WHERE r.corporate_action_id = a.corporate_action_id AND r.position_id = p.position_id)", Date.valueOf(asOf));
        int created = 0;
        for (var r : rows) {
            if (r.get("shares") == null) continue;
            long shares = ((Number) r.get("shares")).longValue();
            double nNew = ((Number) r.get("ratio_numerator")).doubleValue(), nOld = ((Number) r.get("ratio_denominator")).doubleValue(), issue = ((Number) r.get("issue_price")).doubleValue();
            long entitled = (long) Math.floor(shares * nNew / nOld);
            var cum = jdbc.queryForList("SELECT close_price FROM swing.v_security_raw_price WHERE security_id = ? AND trade_date < ? ORDER BY trade_date DESC LIMIT 1", Double.class, r.get("security_id"), r.get("ex_date"));
            double f = cum.isEmpty() ? 1 : rightsFactor(new Rights(nNew, nOld, issue), cum.get(0));
            boolean valuable = entitled > 0 && f < 1;
            jdbc.update("INSERT INTO swing.sim_rights_entitlement (corporate_action_id, portfolio_id, position_id, shares_held, entitled_quantity, estimated_value, entitlement_status, handled_on, note) VALUES (?,?,?,?,?,?,?,?,?)",
                    r.get("corporate_action_id"), r.get("portfolio_id"), r.get("position_id"), shares, entitled, valuable ? Math.round(shares * cum.get(0) * (1 - f) * 100) / 100.0 : 0, valuable ? "OPEN" : "NOT_VALUABLE",
                    valuable ? null : Date.valueOf(asOf), valuable ? null : entitled == 0 ? "entitlement is a fraction and lapses" : "issue price is not below the market price");
            created++;
        }
        return created;
    }

    /**
     * Messages for the owner. A heads-up for held stocks whose rights ex-date is near, a daily reminder for every OPEN entitlement until the sale is
     * confirmed, and one final message when an entitlement is written off after the window days. The caller raises the alerts.
     */
    @Transactional
    public List<String> rightsReminders(LocalDate asOf) {
        List<String> out = new ArrayList<>();
        var lapsed = jdbc.queryForList("SELECT r.entitlement_id, c.current_symbol, r.entitled_quantity, r.estimated_value FROM swing.sim_rights_entitlement r JOIN swing.corporate_actions a USING (corporate_action_id) "
                + "JOIN swing.symbol_config c ON c.security_id = a.security_id WHERE r.entitlement_status = 'OPEN' AND a.ex_date + " + RIGHTS_WINDOW_DAYS + " < ?", Date.valueOf(asOf));
        for (var l : lapsed) {
            jdbc.update("UPDATE swing.sim_rights_entitlement SET entitlement_status = 'LAPSED', handled_on = ?, note = 'not sold within ' || ? || ' days of the ex-date' WHERE entitlement_id = ?", Date.valueOf(asOf), RIGHTS_WINDOW_DAYS, l.get("entitlement_id"));
            out.add(String.format("RIGHTS LAPSED: %s entitlement of %s rights was not sold within %d days of the ex-date; estimated value lost Rs %s", l.get("current_symbol"), l.get("entitled_quantity"), RIGHTS_WINDOW_DAYS, l.get("estimated_value")));
        }
        var open = jdbc.queryForList("SELECT r.entitlement_id, c.current_symbol, a.ex_date, r.entitled_quantity, r.estimated_value, a.ratio_numerator, a.ratio_denominator, a.issue_price FROM swing.sim_rights_entitlement r "
                + "JOIN swing.corporate_actions a USING (corporate_action_id) JOIN swing.symbol_config c ON c.security_id = a.security_id WHERE r.entitlement_status = 'OPEN' AND (r.last_reminded_on IS NULL OR r.last_reminded_on < ?)", Date.valueOf(asOf));
        for (var o : open) {
            out.add(String.format("RIGHTS ISSUE OPEN: SELL the entitlement of %s. You are entitled to %s rights (ex-date %s, %s new for every %s held at Rs %s); estimated value about Rs %s. "
                            + "Sell it on the exchange in the entitlement window (check the dates in the company's offer letter), do not subscribe, then confirm the proceeds. This reminder repeats daily.",
                    o.get("current_symbol"), o.get("entitled_quantity"), o.get("ex_date"), o.get("ratio_numerator"), o.get("ratio_denominator"), o.get("issue_price"), o.get("estimated_value")));
            jdbc.update("UPDATE swing.sim_rights_entitlement SET last_reminded_on = ? WHERE entitlement_id = ?", Date.valueOf(asOf), o.get("entitlement_id"));
        }
        var ahead = jdbc.queryForList("SELECT DISTINCT c.current_symbol, a.ex_date FROM swing.corporate_actions a JOIN swing.symbol_config c ON c.security_id = a.security_id "
                + "JOIN swing.sim_position p ON p.security_id = a.security_id AND p.position_status = 'OPEN' WHERE a.action_type = 'RIGHTS' AND a.action_status <> 'REJECTED' AND a.ex_date > ? AND a.ex_date <= ?::date + " + RIGHTS_HEADS_UP_DAYS,
                Date.valueOf(asOf), Date.valueOf(asOf));
        for (var a : ahead) out.add(String.format("RIGHTS ISSUE COMING: you hold %s and its rights issue goes ex on %s. Hold through it: you will receive a rights entitlement to sell.", a.get("current_symbol"), a.get("ex_date")));
        return out;
    }

    /** The owner sold the entitlement: records the proceeds and books them to the portfolio's cash. */
    @Transactional
    public void confirmEntitlementSold(long entitlementId, java.math.BigDecimal proceeds, LocalDate soldOn) {
        if (proceeds == null || proceeds.signum() < 0) throw new IllegalArgumentException("the proceeds of the sale are required (zero or more)");
        // one statement decides, so two confirmations (or a confirmation and the lapse of the window) can never both book the money
        var open = jdbc.queryForList("UPDATE swing.sim_rights_entitlement SET entitlement_status = 'SOLD', sale_proceeds = ?, handled_on = ? WHERE entitlement_id = ? AND entitlement_status = 'OPEN' RETURNING portfolio_id", proceeds, Date.valueOf(soldOn), entitlementId);
        if (open.isEmpty()) throw new IllegalArgumentException("entitlement " + entitlementId + " is not open (unknown, already sold or written off)");
        var e = open.get(0);
        jdbc.update("INSERT INTO swing.sim_cash_ledger (portfolio_id, entry_date, entry_type, amount, note) VALUES (?,?,'RIGHTS_SALE',?,?)", e.get("portfolio_id"), Date.valueOf(soldOn), proceeds, "rights entitlement " + entitlementId);
    }

    private void review(long securityId, LocalDate ex, String reason, Double observed) {
        jdbc.update("UPDATE swing.corporate_actions SET action_status = 'NEEDS_REVIEW', review_reason = ?, observed_factor = ?, updated_at = now(), "
                        + "held_by_portfolio = EXISTS (SELECT 1 FROM swing.sim_position p WHERE p.security_id = ? AND p.position_status = 'OPEN') "
                        + "WHERE security_id = ? AND ex_date = ? AND action_status = 'PENDING'", reason, observed, securityId, securityId, Date.valueOf(ex));
    }

    /** The safe reading: the announcement feed is not known to be current, so every jump is held for review. */
    public int detectJumps(LocalDate date) {
        return detectJumps(date, false);
    }

    /**
     * Records a close that fell below 55% or rose above 180% of the previous trading day's close with no announcement for that date. Companies must announce
     * a split, bonus, rights issue or demerger before its ex-date (SEBI), so when the announcement feed is current (feedCurrent) a jump with no announcement is
     * a real market move: it is recorded as IGNORED (REAL_MOVE) and nothing is held, the strategy's own exits deal with it. When the feed is not current the
     * jump cannot be told from a missed announcement and goes to the owner (NEEDS_REVIEW: the stock is neither bought nor sold). Returns the number recorded.
     */
    @Transactional
    public int detectJumps(LocalDate date, boolean feedCurrent) {
        return jdbc.update("INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, observed_factor, action_status, review_reason, held_by_portfolio) "
                + "SELECT cur.security_id, ?::date, 'PRICE_JUMP_DETECTOR', 'PRICE_JUMP', cur.close_price / prev.close_price, " + (feedCurrent ? "'IGNORED', 'REAL_MOVE'" : "'NEEDS_REVIEW', 'JUMP_WITHOUT_ACTION'") + ", "
                + "EXISTS (SELECT 1 FROM swing.sim_position p WHERE p.security_id = cur.security_id AND p.position_status = 'OPEN') "
                + "FROM swing.v_security_raw_price cur JOIN swing.v_security_raw_price prev ON prev.security_id = cur.security_id "
                + "AND prev.trade_date = (SELECT max(trade_date) FROM swing.raw_nse_stock_prices WHERE trade_date < ?::date) "
                + "WHERE cur.trade_date = ?::date AND prev.close_price > 0 AND (cur.close_price / prev.close_price <= ? OR cur.close_price / prev.close_price >= ?) "
                + "AND NOT EXISTS (SELECT 1 FROM swing.corporate_actions a WHERE a.security_id = cur.security_id AND a.ex_date = ?::date AND (a.action_status <> 'IGNORED' OR a.action_source = 'PRICE_JUMP_DETECTOR'))",
                Date.valueOf(date), Date.valueOf(date), Date.valueOf(date), JUMP_DOWN, JUMP_UP, Date.valueOf(date));
    }

    /** Every action waiting for a person, oldest first. */
    public List<Review> openReviews() {
        return jdbc.query("SELECT a.corporate_action_id, c.current_symbol, a.ex_date, a.action_type, a.review_reason, a.held_by_portfolio FROM swing.corporate_actions a JOIN swing.symbol_config c USING (security_id) "
                        + "WHERE a.action_status = 'NEEDS_REVIEW' ORDER BY a.ex_date, a.corporate_action_id",
                (rs, i) -> new Review(rs.getLong(1), rs.getString(2), rs.getDate(3).toLocalDate(), rs.getString(4), rs.getString(5), rs.getBoolean(6)));
    }

    /**
     * A person's decision on a NEEDS_REVIEW action: factor > 0 applies that factor from the ex-date, factor null or 0 rejects the action.
     * Returns the applied factor or empty when rejected.
     */
    @Transactional
    public java.util.Optional<Applied> resolve(long actionId, Double factor, String by, String note) {
        boolean apply = factor != null && factor > 0;
        // the decision is one statement on a row that must still be waiting: the nightly settlement and the owner can never both decide it
        var waiting = jdbc.queryForList("UPDATE swing.corporate_actions SET action_status = ?, reviewed_by = ?, reviewed_at = now(), review_note = ?, updated_at = now() WHERE corporate_action_id = ? AND action_status = 'NEEDS_REVIEW' RETURNING security_id, ex_date",
                apply ? "APPLIED" : "REJECTED", by, note, actionId);
        if (waiting.isEmpty()) throw new IllegalArgumentException("corporate action " + actionId + " is not waiting for a decision (unknown or already decided)");
        var a = waiting.get(0);
        long sec = ((Number) a.get("security_id")).longValue();
        LocalDate ex = ((Date) a.get("ex_date")).toLocalDate();
        if (!apply) return java.util.Optional.empty();
        jdbc.update("INSERT INTO swing.price_adjustment_config (security_id, ex_date, corporate_action_id, adjustment_factor, created_by) VALUES (?,?,?,?,?) "
                + "ON CONFLICT (security_id, ex_date) DO UPDATE SET adjustment_factor = excluded.adjustment_factor, corporate_action_id = excluded.corporate_action_id, is_active = TRUE, created_by = excluded.created_by",
                sec, Date.valueOf(ex), actionId, factor, by);
        return java.util.Optional.of(new Applied(sec, ex, actionId, factor));
    }
}
