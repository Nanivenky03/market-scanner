package com.trading.scanner.swing.portfolio;

import com.trading.scanner.swing.data.CorporateActionService.Applied;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Date;
import java.util.List;

/**
 * Carries a price factor over to the shares actually held. A split, bonus or consolidation changes the number of shares and the price
 * per share but not the money invested: shares become shares / factor (fractions lapse), the cost per share becomes total cost / new shares,
 * the highest close the strategy tracks is rescaled, and sale orders still waiting are resized so a split never turns "sell everything" into
 * "sell a fifth". Rights issues and price jumps change prices only; the share count stays. A demerger keeps the share count too, but the cost per
 * share and the tracked highest close are scaled by the price factor (the cost is split between the shares kept and the spun-off shares the owner
 * receives). A position is adjusted once per ex-date, and only if it was bought before the ex-date.
 * A merger in which the held company is acquired is converted by hand (convertMerger): the owner supplies the acquirer and the swap ratio.
 */
@Component
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class PositionAdjuster {

    static final List<String> SHARE_CHANGING = List.of("SPLIT", "BONUS", "CONSOLIDATION");

    private final JdbcTemplate jdbc;

    public PositionAdjuster(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Locks the portfolios holding the security, in id order (the order the settlement uses too, so the two can never wait for each other). */
    private void lockPortfolios(long securityId) {
        jdbc.queryForList("SELECT portfolio_id FROM swing.portfolio WHERE portfolio_id IN (SELECT portfolio_id FROM swing.sim_position WHERE security_id = ? AND position_status = 'OPEN') ORDER BY portfolio_id FOR UPDATE", Long.class, securityId);
    }

    /** Adjusts every open position in the security. Returns the number adjusted. */
    @Transactional
    public int apply(Applied a) {
        String type = jdbc.queryForObject("SELECT action_type FROM swing.corporate_actions WHERE corporate_action_id = ?", String.class, a.actionId());
        boolean demerger = "DEMERGER".equals(type);
        if (!(demerger || SHARE_CHANGING.contains(type)) || a.factor() <= 0) return 0;
        lockPortfolios(a.securityId());
        var positions = jdbc.queryForList("SELECT p.position_id, p.portfolio_id, p.quantity, p.average_cost::float8 AS avg, (SELECT trading_mode FROM swing.portfolio WHERE portfolio_id = p.portfolio_id) AS mode FROM swing.sim_position p WHERE p.security_id = ? AND p.position_status = 'OPEN' AND p.opened_on < ? "
                + "AND NOT EXISTS (SELECT 1 FROM swing.sim_position_event e WHERE e.position_id = p.position_id AND e.event_type = 'CORPORATE_ACTION' AND e.adjustment_security_id = p.security_id AND e.adjustment_ex_date = ?)",
                a.securityId(), Date.valueOf(a.exDate()), Date.valueOf(a.exDate()));
        for (var p : positions) {
            long id = ((Number) p.get("position_id")).longValue(), portfolio = ((Number) p.get("portfolio_id")).longValue(), qty = ((Number) p.get("quantity")).longValue();
            long newQty = demerger ? qty : Math.max(1, (long) Math.floor(qty / a.factor() + 1e-9));
            double newAvg = demerger ? ((Number) p.get("avg")).doubleValue() * a.factor() : qty * ((Number) p.get("avg")).doubleValue() / newQty;
            // Real money: the broker credits the new shares days after the ex-date. Until they show in the holdings the position keeps its old quantity (a sale can only be
            // for what is held) and the new quantity is remembered; the price basis (cost per share, tracked high) is moved at once so the profit and exit tests stay right.
            boolean credited = "LIVE".equals(p.get("mode")) && !demerger;
            jdbc.update("UPDATE swing.sim_position SET quantity = ?, average_cost = ?, stage_state = (CASE WHEN jsonb_exists(stage_state, 'highest_close') THEN jsonb_set(stage_state, '{highest_close}', to_jsonb(round(((stage_state->>'highest_close')::numeric) * ?::numeric, 4))) ELSE stage_state END) "
                    + "|| CASE WHEN ? THEN jsonb_build_object('credit_expected', ?) ELSE '{}'::jsonb END WHERE position_id = ?",
                    credited ? qty : newQty, newAvg, a.factor(), credited, newQty, id);
            jdbc.update("INSERT INTO swing.sim_position_event (position_id, event_date, event_type, quantity_change, quantity_after, average_cost_after, adjustment_security_id, adjustment_ex_date, note) VALUES (?,?,'CORPORATE_ACTION',?,?,?,?,?,?)",
                    id, Date.valueOf(a.exDate()), credited ? 0 : newQty - qty, credited ? qty : newQty, newAvg, a.securityId(), Date.valueOf(a.exDate()),
                    (demerger ? "demerger, price factor " + a.factor() + ": cost per share scaled, " + qty + " shares kept" : credited ? "price factor " + a.factor() + ": " + newQty + " shares expected, waiting for the broker to credit them (" + qty + " held)" : "price factor " + a.factor() + ": " + qty + " shares became " + newQty));
            if (!demerger && !credited) jdbc.update("UPDATE swing.sim_trade_order SET quantity = GREATEST(1, round(quantity / ?::numeric)) WHERE portfolio_id = ? AND security_id = ? AND side = 'SELL' AND order_status = 'PLANNED'", a.factor(), portfolio, a.securityId());
        }
        return positions.size();
    }

    /**
     * The held company was acquired: every open position in it becomes a position in the acquirer, newShares for every oldShares held (fractions lapse).
     * Cost and the tracked highest close move to the acquirer's per-share basis; an acquirer position already held is added to at the weighted average cost.
     * Sale orders still waiting for the old stock are cancelled. The merger action is marked applied. Returns the positions converted.
     */
    @Transactional
    public int convertMerger(long actionId, String acquirerSymbol, double newShares, double oldShares, String by) {
        if (newShares <= 0 || oldShares <= 0) throw new IllegalArgumentException("the swap ratio must be positive: newShares for every oldShares");
        var action = jdbc.queryForList("SELECT security_id, ex_date FROM swing.corporate_actions WHERE corporate_action_id = ? AND action_type = 'MERGER' AND action_status = 'NEEDS_REVIEW' FOR UPDATE", actionId);
        if (action.isEmpty()) throw new IllegalArgumentException("corporate action " + actionId + " is not a merger waiting for a decision");
        String symbol = acquirerSymbol == null ? "" : acquirerSymbol.trim().toUpperCase();
        var target = jdbc.queryForList("SELECT security_id FROM swing.symbol_config WHERE current_symbol = ?", Long.class, symbol);
        if (target.isEmpty()) throw new IllegalArgumentException("unknown acquirer symbol " + acquirerSymbol);
        long oldSec = ((Number) action.get(0).get("security_id")).longValue(), newSec = target.get(0);
        java.time.LocalDate ex = ((Date) action.get(0).get("ex_date")).toLocalDate();
        if (oldSec == newSec) throw new IllegalArgumentException("the acquirer is the same company");
        double scale = oldShares / newShares;                  // the price of one acquirer share equals the old price times this
        lockPortfolios(oldSec);
        var held = jdbc.queryForList("SELECT position_id, portfolio_id, quantity, average_cost::float8 AS avg, opened_on, auto_sell_locked AS locked, stage_state::text AS state FROM swing.sim_position WHERE security_id = ? AND position_status = 'OPEN' ORDER BY position_id", oldSec);
        for (var p : held) {
            long id = ((Number) p.get("position_id")).longValue(), portfolio = ((Number) p.get("portfolio_id")).longValue(), qty = ((Number) p.get("quantity")).longValue();
            double oldAvg = ((Number) p.get("avg")).doubleValue();
            long add = (long) Math.floor(qty * newShares / oldShares + 1e-9);
            if (add < 1) throw new IllegalArgumentException("position " + id + " would convert to no whole share");
            double cost = qty * oldAvg;
            var existing = jdbc.queryForList("SELECT position_id, quantity, average_cost::float8 AS avg FROM swing.sim_position WHERE portfolio_id = ? AND security_id = ? AND position_status = 'OPEN'", portfolio, newSec);
            long landed, totalQty;
            double totalAvg;
            if (existing.isEmpty()) {
                totalQty = add; totalAvg = cost / add;
                landed = jdbc.queryForObject("INSERT INTO swing.sim_position (portfolio_id, security_id, position_status, quantity, average_cost, opened_on, auto_sell_locked, stage_state) VALUES (?,?,'OPEN',?,?,?,?, "
                        + "CASE WHEN jsonb_exists(?::jsonb, 'highest_close') THEN jsonb_set(?::jsonb, '{highest_close}', to_jsonb(round(((?::jsonb->>'highest_close')::numeric) * ?::numeric, 4))) ELSE ?::jsonb END) RETURNING position_id",
                        Long.class, portfolio, newSec, add, totalAvg, p.get("opened_on"), p.get("locked"), p.get("state"), p.get("state"), p.get("state"), scale, p.get("state"));
            } else {
                landed = ((Number) existing.get(0).get("position_id")).longValue();
                long q0 = ((Number) existing.get(0).get("quantity")).longValue();
                totalQty = q0 + add;
                totalAvg = (q0 * ((Number) existing.get(0).get("avg")).doubleValue() + cost) / totalQty;
                jdbc.update("UPDATE swing.sim_position SET quantity = ?, average_cost = ?, auto_sell_locked = auto_sell_locked OR ? WHERE position_id = ?", totalQty, totalAvg, p.get("locked"), landed);   // a lock follows the holding into the acquirer
            }
            String note = "merger: " + qty + " shares converted at " + newShares + " for " + oldShares + " into " + add + " shares of " + symbol;
            jdbc.update("INSERT INTO swing.sim_position_event (position_id, event_date, event_type, quantity_change, quantity_after, average_cost_after, adjustment_security_id, adjustment_ex_date, note) VALUES (?,?,'CORPORATE_ACTION',?,?,?,?,?,?)",
                    landed, Date.valueOf(ex), add, totalQty, totalAvg, oldSec, Date.valueOf(ex), note);
            jdbc.update("INSERT INTO swing.sim_position_event (position_id, event_date, event_type, quantity_change, quantity_after, average_cost_after, adjustment_security_id, adjustment_ex_date, note) VALUES (?,?,'CORPORATE_ACTION',?,0,?,?,?,?)",
                    id, Date.valueOf(ex), -qty, oldAvg, oldSec, Date.valueOf(ex), note);
            jdbc.update("UPDATE swing.sim_position SET position_status = 'CLOSED', quantity = 0, closed_on = ? WHERE position_id = ?", Date.valueOf(ex), id);
            jdbc.update("UPDATE swing.sim_trade_order SET order_status = 'CANCELLED', order_note = 'the company was acquired' WHERE portfolio_id = ? AND security_id = ? AND order_status = 'PLANNED'", portfolio, oldSec);
        }
        jdbc.update("UPDATE swing.corporate_actions SET action_status = 'APPLIED', reviewed_by = ?, reviewed_at = now(), updated_at = now(), review_note = ? WHERE corporate_action_id = ?",
                by == null || by.isBlank() ? "OWNER" : by, held.size() + " positions converted into " + symbol + " at " + newShares + " for " + oldShares, actionId);
        return held.size();
    }
}
