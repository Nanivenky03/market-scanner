package com.trading.scanner.swing.strategy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.scanner.swing.strategy.SwingStrategy.Decision;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The evening run: for every ACTIVE strategy and every ACTIVE portfolio it asks the strategy what to do at the next trading day and records
 * it (strategy_run one row per portfolio and day, strategy_signal one row per signal). A day that COMPLETED is never run again; a run that
 * failed or was interrupted is wiped and run again from scratch, so repeating a night is always safe. A failing strategy marks its run FAILED
 * and does not stop the others.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "swing.enabled", havingValue = "true")
public class StrategyRunner {

    public record RunResult(long portfolioId, long runId, String status, int entries, int exits, int partialExits, boolean purchasesAllowed, String error) {}

    private final JdbcTemplate jdbc;
    private final StrategyFacts facts;
    private final TransactionTemplate tx;
    private final Map<String, SwingStrategy> strategies = new HashMap<>();
    private final ObjectMapper json = new ObjectMapper();

    public StrategyRunner(JdbcTemplate jdbc, StrategyFacts facts, TransactionTemplate tx, List<SwingStrategy> all) {
        this.jdbc = jdbc;
        this.facts = facts;
        this.tx = tx;
        all.forEach(s -> strategies.put(s.key(), s));
    }

    /** Runs every active portfolio of every active strategy for the business date. */
    public List<RunResult> runAll(LocalDate date) {
        List<RunResult> out = new ArrayList<>();
        for (long portfolioId : jdbc.queryForList("SELECT p.portfolio_id FROM swing.portfolio p JOIN swing.strategy_config s USING (strategy_id) WHERE p.portfolio_status = 'ACTIVE' AND s.strategy_status = 'ACTIVE' ORDER BY p.portfolio_id", Long.class)) {
            out.add(run(portfolioId, date));
        }
        return out;
    }

    public RunResult run(long portfolioId, LocalDate date) {
        var done = jdbc.queryForList("SELECT run_id, signals_summary::text AS summary FROM swing.strategy_run WHERE portfolio_id = ? AND business_date = ? AND run_status = 'COMPLETED'", portfolioId, Date.valueOf(date));
        if (!done.isEmpty()) return existing(portfolioId, ((Number) done.get(0).get("run_id")).longValue());

        var cfg = jdbc.queryForMap("SELECT s.strategy_id, s.implementation_key, s.current_version, s.rules_json::text AS rules FROM swing.portfolio p JOIN swing.strategy_config s USING (strategy_id) WHERE p.portfolio_id = ?", portfolioId);
        String key = (String) cfg.get("implementation_key"), rulesText = (String) cfg.get("rules");
        jdbc.update("DELETE FROM swing.strategy_signal WHERE run_id IN (SELECT run_id FROM swing.strategy_run WHERE portfolio_id = ? AND business_date = ? AND run_status <> 'COMPLETED')", portfolioId, Date.valueOf(date));
        jdbc.update("DELETE FROM swing.strategy_run WHERE portfolio_id = ? AND business_date = ? AND run_status <> 'COMPLETED'", portfolioId, Date.valueOf(date));
        long runId = jdbc.queryForObject("INSERT INTO swing.strategy_run (portfolio_id, rules_version, rules_snapshot, business_date, run_status) VALUES (?,?,?::jsonb,?,'RUNNING') RETURNING run_id",
                Long.class, portfolioId, cfg.get("current_version"), rulesText, Date.valueOf(date));
        try {
            SwingStrategy strategy = strategies.get(key);
            if (strategy == null) throw new IllegalStateException("no strategy class with key " + key);
            JsonNode rules = json.readTree(rulesText);
            Decision decision = strategy.decide(facts, date, portfolioId, rules);
            return tx.execute(status -> record(portfolioId, runId, decision));
        } catch (Exception e) {
            log.error("Strategy run failed for portfolio {} on {}: {}", portfolioId, date, e.getMessage(), e);
            jdbc.update("UPDATE swing.strategy_run SET run_status = 'FAILED', finished_at = now(), error_message = ? WHERE run_id = ?", String.valueOf(e), runId);
            return new RunResult(portfolioId, runId, "FAILED", 0, 0, 0, false, String.valueOf(e));
        }
    }

    private RunResult record(long portfolioId, long runId, Decision d) {
        int entries = 0, exits = 0, partials = 0;
        Map<String, List<String>> summary = new LinkedHashMap<>();
        for (SwingStrategy.Signal s : d.signals()) {
            jdbc.update("INSERT INTO swing.strategy_signal (run_id, security_id, signal_type, reason_code, rank_no, signal_close_price, exit_fraction, stage_update) VALUES (?,?,?,?,?,?,?,?::jsonb)",
                    runId, s.securityId(), s.type(), s.reason(), s.rank(), s.closePrice(), s.exitFraction(), s.stageUpdate());
            String symbol = jdbc.queryForObject("SELECT current_symbol FROM swing.symbol_config WHERE security_id = ?", String.class, s.securityId());
            summary.computeIfAbsent(s.type(), k -> new ArrayList<>()).add(symbol + " (" + s.reason() + ")");
            switch (s.type()) {
                case "ENTRY" -> entries++;
                case "EXIT" -> exits++;
                default -> partials++;
            }
        }
        for (SwingStrategy.PositionState p : d.positionStates()) {
            jdbc.update("UPDATE swing.sim_position SET stage_state = stage_state || ?::jsonb WHERE position_id = ?", p.state(), p.positionId());
        }
        String gates = toJson(d.gates()), summaryJson = toJson(summary);
        jdbc.update("UPDATE swing.strategy_run SET run_status = 'COMPLETED', finished_at = now(), gate_snapshot = ?::jsonb, signals_summary = ?::jsonb WHERE run_id = ?", gates, summaryJson, runId);
        return new RunResult(portfolioId, runId, "COMPLETED", entries, exits, partials, Boolean.TRUE.equals(d.gates().get("new_purchases_allowed")), null);
    }

    private RunResult existing(long portfolioId, long runId) {
        var counts = jdbc.queryForList("SELECT signal_type, count(*) AS n FROM swing.strategy_signal WHERE run_id = ? GROUP BY 1", runId);
        int e = 0, x = 0, p = 0;
        for (var c : counts) {
            int n = ((Number) c.get("n")).intValue();
            switch ((String) c.get("signal_type")) { case "ENTRY" -> e = n; case "EXIT" -> x = n; default -> p = n; }
        }
        Boolean allowed = jdbc.queryForObject("SELECT COALESCE((gate_snapshot->>'new_purchases_allowed')::boolean, false) FROM swing.strategy_run WHERE run_id = ?", Boolean.class, runId);
        return new RunResult(portfolioId, runId, "COMPLETED", e, x, p, Boolean.TRUE.equals(allowed), null);
    }

    private String toJson(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
