# Swing: deployment to production (paper mode)

Owner's rules for the agent (2026-11-29). Nothing below runs until the owner gives the green light.

## Hard rules
- NEVER open, read, print or edit the production environment file (`D:\projects\mithron-prod\config\mithron-prod.env`) or anything else outside the code base that holds production settings or secrets. If a setting must be added there, tell the owner which line to add; the owner edits the file.
- NEVER run `Restart-Mithron.bat` / `scripts\restart-mithron-prod.bat` in a synchronous agent subshell (Windows kills the child). Launch it detached with WMI (see GEMINI.md section 1) or ask the owner to run it.
- Do not commit, merge, push, apply migrations to `mithron_prod`, or restart until the owner says go. Swing runs in PAPER mode only in production for now.

## Order of work (when the owner says go)
1. Final checks: `mvn clean test` green (the default suite plus the swing database classes with the scratch database), replay result reviewed.
2. Bump the version in `pom.xml`; update `evidence_log.md` and the design md files in the same change (GEMINI.md section 2).
3. Commit (`git add *`, message = the business rule), push, merge the release branch into the main branch if needed, push. Report what the commit contains: the working tree also holds earlier intraday edits that are not swing work.
4. Back up first: `pg_dump -Fc` of `mithron_prod` to `D:\projects\mithron-prod\backups\db-backups\` (the rollback point).
5. Build: `mvn package -DskipTests` (tests were run in step 1).
6. Database. The swing SCHEMA is created by the application itself: `SwingMigration` (Flyway, its own history table `swing.schema_history`) runs at start when `swing.enabled=true`, applies only the versions not yet applied, so it does its work once and is a no-op on every later start (it never stops the application if it fails, it logs and the swing jobs stay off). The swing DATA (history of prices, factors, rights) is loaded once by hand BEFORE the first start with swing on: run the migration phase, then `reports/research_scripts/swing_history_load.sh mithron_prod`, then the build phase of `SwingHistoryBuildTest` against `mithron_prod`, then `swing_history_verify.sql` (the production prices must equal the research prices; the universe now ranks only tradable stocks, so ranks differ from the research universe by design).
6b. Go-live cleanup: `psql -d mithron_prod -f reports/research_scripts/swing_golive_cleanup.sql` (closes the old, unreadable history rights issues so they do not clutter the screen or block purchases; found in the 2026-11-30 rehearsal).
7. Create the paper portfolio with Rs 1,00,000 BEFORE the first start (so Friday's evening run produces Monday's signals): the two INSERTs in the section below.
8. The owner adds to the production env file: `SWING_ENABLED=true` (and optionally `MONITORING_SWING_HEARTBEAT_URL`, the mail settings if not set; `SWING_NEWSLETTER_ENABLED=false` later stops the daily newsletter mail, which otherwise goes to the alert address). The agent does not touch that file.
9. Restart through the restart file (detached). The jar is copied from `D:\projects\market-scanner\target` by `scripts\restart-mithron-prod.bat`.
10. Monitor: read `D:\projects\mithron-prod\logs`, the `/swing` Workflow tab, `swing.ops_job_run`, alerts. Fix minor problems that need no decision (and tell the owner); report anything that needs his confirmation.

## What happens after the first start
- The first pass catches up every night since the last loaded day (files from NSE; the announcements of the whole gap are fetched once), then the evening run of the last trading day creates the signals. Trading steps of the next trading day (PRE_MARKET 08:45, EXITS 09:17, ENTRIES 10:00, PARKING 11:00, CLOSE_DAY 12:00) then use them. Each night: DOWNLOAD, LOAD, CORP_ACTIONS, BUILD, STRATEGY, REPORT; mail and heartbeat as soon as the night is done.
- Trading on a day is blocked if the previous night is not complete (the owner's manual orders from /swing are not).
- Paper capital: Rs 1,00,000 at the start; afterwards the account value is cash + positions and moves with every trade and price, nothing to update by hand. Extra money: `POST /admin/swing/portfolios/{id}/deposit`. For real money the available capital is read from the broker before every order (built, waiting for the Kotak client).

## Paper portfolio (run while the application is down)
```
INSERT INTO swing.portfolio (strategy_id, portfolio_name, trading_mode, starting_capital, start_date, parking_security_id)
VALUES ((SELECT strategy_id FROM swing.strategy_config WHERE strategy_code='TREND_MOMENTUM'), 'Paper-1', 'PAPER', 100000, current_date,
        (SELECT security_id FROM swing.symbol_config WHERE current_symbol='LIQUIDBEES'));
INSERT INTO swing.sim_cash_ledger (portfolio_id, entry_date, entry_type, amount, note)
SELECT portfolio_id, current_date, 'DEPOSIT', 100000, 'starting capital' FROM swing.portfolio WHERE portfolio_name='Paper-1';
```
(`LIQUIDBEES` must be in `swing.symbol_config` as an ETF: the history load does that.)
