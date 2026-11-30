package com.trading.scanner.swing.ops;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Date;
import java.time.LocalDate;

/**
 * The step log of every swing workflow (ops_job_run: one row per job, step and business date). A step is CLAIMED in one statement, so two instances can
 * never run the same step: the claim fails if the step SUCCEEDED (or was SKIPPED), or is RUNNING for less than STALE_CLAIM_MINUTES (a longer RUNNING step
 * belongs to a crashed instance and is taken over). A step that SUCCEEDED is never repeated.
 */
final class JobLog {

    static final int STALE_CLAIM_MINUTES = 30;

    private JobLog() {}

    static String status(JdbcTemplate jdbc, String job, String step, LocalDate day) {
        var s = jdbc.queryForList("SELECT job_status FROM swing.ops_job_run WHERE job_code = ? AND step_code = ? AND business_date = ?", String.class, job, step, Date.valueOf(day));
        return s.isEmpty() ? "NONE" : s.get(0);
    }

    /** Returns the attempt number of the claim, or -1 if the step cannot be claimed now. */
    static int claim(JdbcTemplate jdbc, String job, String step, LocalDate day) {
        return claim(jdbc, job, step, day, STALE_CLAIM_MINUTES);
    }

    /** The same with the time after which a step still marked RUNNING is taken to belong to a crashed instance (a trading window can legitimately run for most of an hour). */
    static int claim(JdbcTemplate jdbc, String job, String step, LocalDate day, int staleMinutes) {
        var claimed = jdbc.queryForList("INSERT INTO swing.ops_job_run (job_code, step_code, business_date, job_status) VALUES (?,?,?,'RUNNING') "
                + "ON CONFLICT (job_code, step_code, business_date) DO UPDATE SET job_status = 'RUNNING', attempt_no = ops_job_run.attempt_no + 1, started_at = now(), finished_at = NULL "
                + "WHERE ops_job_run.job_status = 'FAILED' OR (ops_job_run.job_status = 'RUNNING' AND ops_job_run.started_at < now() - interval '" + staleMinutes + " minutes') RETURNING attempt_no",
                Integer.class, job, step, Date.valueOf(day));
        return claimed.isEmpty() ? -1 : claimed.get(0);
    }

    static void finish(JdbcTemplate jdbc, String job, String step, LocalDate day, String status, String message) {
        jdbc.update("UPDATE swing.ops_job_run SET job_status = ?, finished_at = now(), message = ? WHERE job_code = ? AND step_code = ? AND business_date = ?", status, message, job, step, Date.valueOf(day));
    }

    static String message(JdbcTemplate jdbc, String job, String step, LocalDate day) {
        return jdbc.queryForList("SELECT message FROM swing.ops_job_run WHERE job_code = ? AND step_code = ? AND business_date = ?", String.class, job, step, Date.valueOf(day)).stream().findFirst().orElse("");
    }
}
