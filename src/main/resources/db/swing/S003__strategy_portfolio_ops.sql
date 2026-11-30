-- S003: strategies, portfolios, orders, positions, cash, operations, data dictionary view; drops the migration helper.

CREATE TABLE swing.strategy_config (
    strategy_id    SMALLINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    strategy_code  TEXT NOT NULL UNIQUE,
    strategy_name  TEXT NOT NULL,
    implementation_key TEXT NOT NULL,
    current_version INTEGER NOT NULL DEFAULT 1,
    rules_json     JSONB NOT NULL,
    strategy_status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (strategy_status IN ('ACTIVE', 'PAUSED', 'RETIRED')),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
SELECT swing.describe('strategy_config', 'Registry of strategies and their current rules. Only ACTIVE strategies are run each night. Adding a strategy is one row here plus its decision class. Each run stores a copy of the rules it used, so old results stay traceable after a rule change.', '{
 "strategy_id":"Key of the strategy.",
 "strategy_code":"Short unique code, for example TREND_MOMENTUM.",
 "strategy_name":"Readable name.",
 "implementation_key":"Name of the decision class that implements the rules.",
 "current_version":"Version number of the rules now in force; raise it whenever rules_json changes.",
 "rules_json":"All tunable parameters (thresholds, gate levels, exit rules) as JSON.",
 "strategy_status":"ACTIVE, PAUSED or RETIRED.",
 "created_at":"Row creation time.",
 "updated_at":"Last change time."}');

CREATE TABLE swing.portfolio (
    portfolio_id   BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    strategy_id    SMALLINT NOT NULL REFERENCES swing.strategy_config,
    portfolio_name TEXT NOT NULL UNIQUE,
    trading_mode   TEXT NOT NULL CHECK (trading_mode IN ('PAPER', 'LIVE')),
    starting_capital NUMERIC(16,2) NOT NULL,
    start_date     DATE NOT NULL,
    parking_security_id BIGINT REFERENCES swing.symbol_config,
    portfolio_status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (portfolio_status IN ('ACTIVE', 'PAUSED', 'CLOSED')),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
SELECT swing.describe('portfolio', 'A pool of capital run by one strategy version in PAPER or LIVE mode. Several strategies run in parallel by having several portfolios.', '{
 "portfolio_id":"Key of the portfolio.",
 "strategy_id":"Strategy that trades this portfolio.",
 "portfolio_name":"Unique readable name.",
 "trading_mode":"PAPER (simulated) or LIVE (real orders); never changes silently.",
 "starting_capital":"Rupees deposited at the start.",
 "start_date":"First day the portfolio trades.",
 "parking_security_id":"Liquid ETF where idle cash is parked.",
 "portfolio_status":"ACTIVE, PAUSED or CLOSED.",
 "created_at":"Row creation time."}');

CREATE TABLE swing.strategy_run (
    run_id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    portfolio_id   BIGINT NOT NULL REFERENCES swing.portfolio,
    rules_version  INTEGER NOT NULL,
    rules_snapshot JSONB   NOT NULL,
    business_date  DATE   NOT NULL,
    run_status     TEXT   NOT NULL CHECK (run_status IN ('RUNNING', 'COMPLETED', 'FAILED')),
    input_hash     TEXT,
    gate_snapshot  JSONB,
    signals_summary JSONB,
    started_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at    TIMESTAMPTZ,
    error_message  TEXT,
    UNIQUE (portfolio_id, business_date)
);
SELECT swing.describe('strategy_run', 'One evening run of a strategy for a portfolio and business date. The unique key makes re-running a night safe.', '{
 "run_id":"Key of the run.",
 "portfolio_id":"Portfolio the run is for.",
 "rules_version":"Rule version number used.",
 "rules_snapshot":"Copy of the rules used, so the result can be explained after rules change.",
 "business_date":"Trading day whose close the decisions are based on.",
 "run_status":"RUNNING, COMPLETED or FAILED.",
 "input_hash":"Hash of the data the run read, to prove a re-run saw the same data.",
 "signals_summary":"The day in one record: which stocks were signalled to buy, sell or part-sell, and why.",
 "gate_snapshot":"Gate values on the day (volatility, small-stock index, breadth) and whether they were open.",
 "started_at":"Start time.",
 "finished_at":"End time.",
 "error_message":"Error text when the run failed."}');

CREATE TABLE swing.strategy_signal (
    signal_id      BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id         BIGINT NOT NULL REFERENCES swing.strategy_run,
    security_id    BIGINT NOT NULL REFERENCES swing.symbol_config,
    signal_type    TEXT   NOT NULL CHECK (signal_type IN ('ENTRY', 'EXIT', 'PARTIAL_EXIT')),
    reason_code    TEXT   NOT NULL,
    rank_no        INTEGER,
    signal_close_price DOUBLE PRECISION,
    exit_fraction  DOUBLE PRECISION,
    signal_status  TEXT   NOT NULL DEFAULT 'PLANNED' CHECK (signal_status IN ('PLANNED', 'EXECUTED', 'SKIPPED', 'CANCELLED')),
    status_reason  TEXT,
    stage_update   JSONB,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (run_id, security_id, signal_type, reason_code)
);
SELECT swing.describe('strategy_signal', 'Each decision of a run: stocks to buy (ranked) and stocks to sell with the reason. No quantity here; quantity is worked out when orders are placed, after exits settle.', '{
 "signal_id":"Key of the signal.",
 "run_id":"Run that produced it.",
 "security_id":"Security concerned.",
 "signal_type":"ENTRY, EXIT or PARTIAL_EXIT.",
 "reason_code":"Rule that fired (for example CLOSE_BELOW_SMA200, TRAIL_SMA50, RANKED_MOMENTUM).",
 "rank_no":"Rank among entry candidates (1 is first to buy).",
 "signal_close_price":"Adjusted close on the signal day.",
 "exit_fraction":"Share of the position to sell for a PARTIAL_EXIT (1 for a full exit).",
 "signal_status":"PLANNED, EXECUTED, SKIPPED (for example no cash) or CANCELLED.",
 "status_reason":"Why a signal was skipped or cancelled.",
 "stage_update":"Strategy state to merge into the position when the signal is executed, for example that the 200 percent partial sale is done.",
 "created_at":"Row creation time."}');

-- The tables whose names start with sim_ hold the PAPER (simulated) portfolios' orders, fills, positions, cash and blocks. Real money gets its own set later, created from the same
-- definitions without the prefix, so a paper and a live account never share a row, a number or a report.
CREATE TABLE swing.sim_trade_order (
    order_id       BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    portfolio_id   BIGINT NOT NULL REFERENCES swing.portfolio,
    signal_id      BIGINT REFERENCES swing.strategy_signal,
    security_id    BIGINT NOT NULL REFERENCES swing.symbol_config,
    side           TEXT   NOT NULL CHECK (side IN ('BUY', 'SELL')),
    order_purpose  TEXT   NOT NULL CHECK (order_purpose IN ('ENTRY', 'EXIT', 'PARTIAL_EXIT', 'MANUAL_EXIT', 'MANUAL_BUY', 'MANUAL_SELL', 'PARKING')),
    planned_for_date DATE NOT NULL,
    quantity       BIGINT NOT NULL CHECK (quantity > 0),
    exit_fraction  DOUBLE PRECISION,
    client_ref     TEXT   NOT NULL UNIQUE,
    order_status   TEXT   NOT NULL CHECK (order_status IN ('PLANNED', 'PLACED', 'PARTIAL', 'FILLED', 'CANCELLED', 'REJECTED')),
    broker_order_ref TEXT,
    limit_price    NUMERIC(14,4),
    filled_quantity BIGINT NOT NULL DEFAULT 0,
    attempts       INTEGER NOT NULL DEFAULT 0,
    reject_code    TEXT,
    order_note     TEXT,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
SELECT swing.describe('sim_trade_order', 'Orders created from signals on the morning of execution. client_ref is unique and deterministic, so the same order can never be created twice.', '{
 "order_id":"Key of the order.",
 "portfolio_id":"Portfolio placing the order.",
 "signal_id":"Signal behind the order (empty for cash-parking orders).",
 "security_id":"Security traded.",
 "side":"BUY or SELL.",
 "order_purpose":"ENTRY, EXIT, PARTIAL_EXIT, MANUAL_EXIT (the owner decided to sell, executed in the next exit stage), MANUAL_BUY or MANUAL_SELL (placed by the owner from the screen and executed at once through the API) or PARKING (liquid ETF for idle cash).",
 "planned_for_date":"Trading day the order is for.",
 "quantity":"Number of shares, worked out after exits settled (for a partial exit it is re-worked from the shares held when the order executes).",
 "exit_fraction":"Share of the shares held to sell for a partial exit.",
 "client_ref":"Deterministic reference: strategy, portfolio, date, security and side.",
 "order_status":"PLANNED (waiting for its stage), PLACED, PARTIAL (part of the quantity was filled, the rest was given up at the end of the window), FILLED, CANCELLED (nothing filled and no rejection) or REJECTED (the broker refused it and the retry rules gave up).",
 "broker_order_ref":"Reference of the last broker order sent for this order (a paper broker makes one up).",
 "limit_price":"Limit price of the last attempt (the quote plus the chase cap for a buy); empty for a market order.",
 "filled_quantity":"Shares filled so far, the sum of its executions.",
 "attempts":"How many times the order was sent to the broker (retries after a partial fill or a refusal count).",
 "reject_code":"Code or reason of the last refusal by the broker, if any.",
 "order_note":"Reason or comment, for example the owner''s reason for a manual exit.",
 "created_at":"Row creation time.",
 "updated_at":"Last status change."}');

CREATE TABLE swing.sim_trade_block (
    block_id       BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    portfolio_id   BIGINT NOT NULL REFERENCES swing.portfolio,
    security_id    BIGINT NOT NULL REFERENCES swing.symbol_config,
    blocked_until  DATE   NOT NULL,
    block_reason   TEXT   NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (portfolio_id, security_id)
);
SELECT swing.describe('sim_trade_block', 'Stocks a portfolio must not buy until a date. Added when the owner sells a position by hand (for example on news), so the strategy does not buy it straight back; can be cleared by the owner.', '{
 "block_id":"Key of the block.",
 "portfolio_id":"Portfolio the block applies to.",
 "security_id":"Stock that must not be bought.",
 "blocked_until":"Last date the block applies.",
 "block_reason":"Why the stock is blocked.",
 "created_at":"Row creation time."}');

CREATE TABLE swing.sim_trade_execution (
    execution_id   BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    order_id       BIGINT NOT NULL REFERENCES swing.sim_trade_order,
    execution_date DATE   NOT NULL,
    quantity       BIGINT NOT NULL CHECK (quantity > 0),
    reference_price NUMERIC(14,4) NOT NULL,
    slippage_pct   NUMERIC(8,4)  NOT NULL,
    fill_price     NUMERIC(14,4) NOT NULL,
    gross_value    NUMERIC(16,2) NOT NULL,
    charges_total  NUMERIC(14,2) NOT NULL,
    charges_detail JSONB,
    broker_trade_ref TEXT,
    executed_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
SELECT swing.describe('sim_trade_execution', 'A fill of an order: price, slippage and statutory and broker charges. In paper mode the fill uses the official NSE open plus modelled slippage.', '{
 "execution_id":"Key of the fill.",
 "order_id":"Order that was filled.",
 "execution_date":"Trading date of the fill.",
 "quantity":"Shares filled.",
 "reference_price":"Official open (paper) or quote (live) before slippage.",
 "slippage_pct":"Slippage applied in percent.",
 "fill_price":"Price after slippage.",
 "gross_value":"Quantity times fill price.",
 "charges_total":"Total brokerage, taxes and DP charges.",
 "charges_detail":"Each charge component as JSON.",
 "broker_trade_ref":"Trade number the broker gave this fill (empty in paper mode).",
 "executed_at":"Time the fill was recorded."}');

CREATE TABLE swing.sim_position (
    position_id    BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    portfolio_id   BIGINT NOT NULL REFERENCES swing.portfolio,
    security_id    BIGINT NOT NULL REFERENCES swing.symbol_config,
    position_status TEXT  NOT NULL CHECK (position_status IN ('OPEN', 'CLOSED')),
    quantity       BIGINT NOT NULL CHECK (quantity >= 0),
    average_cost   NUMERIC(14,4) NOT NULL,
    opened_on      DATE   NOT NULL,
    closed_on      DATE,
    entry_signal_id BIGINT REFERENCES swing.strategy_signal,
    stage_state    JSONB  NOT NULL DEFAULT '{}'
);
CREATE UNIQUE INDEX ux_position_open ON swing.sim_position (portfolio_id, security_id) WHERE position_status = 'OPEN';
SELECT swing.describe('sim_position', 'A holding of a security in a portfolio, from first buy to full exit. Only one OPEN position per portfolio and security.', '{
 "position_id":"Key of the position.",
 "portfolio_id":"Portfolio holding it.",
 "security_id":"Security held.",
 "position_status":"OPEN or CLOSED.",
 "quantity":"Shares currently held.",
 "average_cost":"Average buy price including slippage, on the current (adjusted) share basis.",
 "opened_on":"Date of the first buy.",
 "closed_on":"Date of the final sell.",
 "entry_signal_id":"Signal that opened the position.",
 "stage_state":"Strategy state needed between days, for example whether the 200 percent partial sale is done."}');

CREATE TABLE swing.sim_position_event (
    event_id       BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    position_id    BIGINT NOT NULL REFERENCES swing.sim_position,
    event_date     DATE   NOT NULL,
    event_type     TEXT   NOT NULL CHECK (event_type IN ('BUY', 'PARTIAL_SELL', 'SELL', 'CORPORATE_ACTION')),
    quantity_change BIGINT NOT NULL,
    quantity_after BIGINT NOT NULL,
    average_cost_after NUMERIC(14,4) NOT NULL,
    execution_id   BIGINT REFERENCES swing.sim_trade_execution,
    adjustment_security_id BIGINT,
    adjustment_ex_date DATE,
    note           TEXT,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
SELECT swing.describe('sim_position_event', 'Audit trail of every change to a position: buys, sells and share-count changes caused by corporate actions.', '{
 "event_id":"Key of the event.",
 "position_id":"Position changed.",
 "event_date":"Date of the change.",
 "event_type":"BUY, PARTIAL_SELL, SELL or CORPORATE_ACTION.",
 "quantity_change":"Shares added (positive) or removed (negative).",
 "quantity_after":"Shares held after the event.",
 "average_cost_after":"Average cost after the event.",
 "execution_id":"Fill behind the event, if any.",
 "adjustment_security_id":"Security of the applied factor for a CORPORATE_ACTION event.",
 "adjustment_ex_date":"Ex-date of the applied factor for a CORPORATE_ACTION event.",
 "note":"Comment.",
 "created_at":"Row creation time."}');

CREATE TABLE swing.sim_cash_ledger (
    ledger_id      BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    portfolio_id   BIGINT NOT NULL REFERENCES swing.portfolio,
    entry_date     DATE   NOT NULL,
    entry_type     TEXT   NOT NULL CHECK (entry_type IN ('DEPOSIT', 'WITHDRAWAL', 'BUY', 'SELL', 'CHARGES', 'RIGHTS_SALE')),
    amount         NUMERIC(16,2) NOT NULL,
    execution_id   BIGINT REFERENCES swing.sim_trade_execution,
    locked_amount  NUMERIC(16,2) NOT NULL DEFAULT 0,
    locked_until   DATE,
    note           TEXT,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ix_cash_ledger_portfolio ON swing.sim_cash_ledger (portfolio_id, entry_date);
SELECT swing.describe('sim_cash_ledger', 'Every rupee movement of a portfolio. Cash is the sum of its entries, so it can always be re-added and checked.', '{
 "ledger_id":"Key of the entry.",
 "portfolio_id":"Portfolio.",
 "entry_date":"Date of the movement.",
 "entry_type":"DEPOSIT, WITHDRAWAL, BUY, SELL, CHARGES or RIGHTS_SALE (sale of a rights entitlement).",
 "amount":"Signed rupees: positive adds cash, negative reduces it.",
 "execution_id":"Fill behind the entry, if any.",
 "locked_amount":"Part of a sale credit that cannot be used for new purchases until locked_until (the broker releases only a share of sale proceeds on the day of the sale).",
 "locked_until":"First date the locked amount can be used; it is usable on that date and after.",
 "note":"Comment.",
 "created_at":"Row creation time."}');

CREATE TABLE swing.sim_rights_entitlement (
    entitlement_id      BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    corporate_action_id BIGINT NOT NULL REFERENCES swing.corporate_actions,
    portfolio_id        BIGINT NOT NULL REFERENCES swing.portfolio,
    position_id         BIGINT NOT NULL REFERENCES swing.sim_position,
    shares_held         BIGINT NOT NULL,
    entitled_quantity   BIGINT NOT NULL,
    estimated_value     NUMERIC(16,2),
    entitlement_status  TEXT   NOT NULL DEFAULT 'OPEN' CHECK (entitlement_status IN ('OPEN', 'SOLD', 'LAPSED', 'NOT_VALUABLE')),
    sale_proceeds       NUMERIC(16,2),
    handled_on          DATE,
    last_reminded_on    DATE,
    note                TEXT,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (corporate_action_id, position_id)
);
SELECT swing.describe('sim_rights_entitlement', 'What a portfolio is entitled to when a stock it holds makes a rights issue. We never subscribe; the entitlement is sold by hand in its short trading window and the owner confirms the proceeds here. Until then a reminder alert is raised every day.', '{
 "entitlement_id":"Key of the entitlement.",
 "corporate_action_id":"The rights issue.",
 "portfolio_id":"Portfolio that holds the shares.",
 "position_id":"Position that held the shares on the record date.",
 "shares_held":"Shares held on the record date.",
 "entitled_quantity":"Rights entitlements credited: shares held times the ratio, fractions lapse.",
 "estimated_value":"Approximate value of the entitlement: shares held times the price fall the rights issue causes.",
 "entitlement_status":"OPEN (waiting for the owner), SOLD (proceeds booked in cash_ledger), LAPSED (window passed unsold) or NOT_VALUABLE (issue price at or above the market price).",
 "sale_proceeds":"Rupees received from selling the entitlement, entered by the owner.",
 "handled_on":"Date the owner confirmed the sale, or the date the entitlement lapsed.",
 "last_reminded_on":"Last date a reminder alert was raised.",
 "note":"Comment.",
 "created_at":"Row creation time."}');

CREATE TABLE swing.ops_job_run (
    job_run_id     BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    job_code       TEXT   NOT NULL,
    step_code      TEXT   NOT NULL,
    business_date  DATE   NOT NULL,
    job_status     TEXT   NOT NULL CHECK (job_status IN ('RUNNING', 'SUCCEEDED', 'FAILED', 'SKIPPED')),
    attempt_no     INTEGER NOT NULL DEFAULT 1,
    started_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at    TIMESTAMPTZ,
    message        TEXT,
    UNIQUE (job_code, step_code, business_date)
);
SELECT swing.describe('ops_job_run', 'Status of each pipeline step per business date. A re-run continues at the first step that has not SUCCEEDED, so finished work is never repeated.', '{
 "job_run_id":"Key of the row.",
 "job_code":"Pipeline name, for example NIGHTLY.",
 "step_code":"Step name, for example DOWNLOAD, VALIDATE, LOAD, CORP_ACTIONS, BUILD, STRATEGY, REPORT, SETTLE.",
 "business_date":"Trading day the step is for.",
 "job_status":"RUNNING, SUCCEEDED, FAILED or SKIPPED.",
 "attempt_no":"How many attempts the step has had.",
 "started_at":"Start of the latest attempt.",
 "finished_at":"End of the latest attempt.",
 "message":"Result or error text."}');

CREATE TABLE swing.ops_data_quality_check (
    check_id       BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    business_date  DATE   NOT NULL,
    check_code     TEXT   NOT NULL,
    check_result   TEXT   NOT NULL CHECK (check_result IN ('PASS', 'WARN', 'FAIL')),
    observed_value TEXT,
    expected_value TEXT,
    details        TEXT,
    checked_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (business_date, check_code)
);
SELECT swing.describe('ops_data_quality_check', 'Outcome of each data validation per day (row count, price sanity, date match, benchmark present). A FAIL stops the pipeline.', '{
 "check_id":"Key of the check result.",
 "business_date":"Trading day checked.",
 "check_code":"Name of the check.",
 "check_result":"PASS, WARN or FAIL.",
 "observed_value":"What was found.",
 "expected_value":"What was expected.",
 "details":"Further explanation.",
 "checked_at":"Time of the check."}');

CREATE VIEW swing.ops_data_dictionary AS
SELECT c.relname AS table_name,
       obj_description(c.oid, 'pg_class') AS table_description,
       a.attnum AS column_position,
       a.attname AS column_name,
       format_type(a.atttypid, a.atttypmod) AS data_type,
       NOT a.attnotnull AS is_nullable,
       col_description(c.oid, a.attnum) AS column_description
  FROM pg_class c
  JOIN pg_namespace n ON n.oid = c.relnamespace AND n.nspname = 'swing'
  JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
 WHERE c.relkind = 'r' AND c.relname <> 'schema_history';
COMMENT ON VIEW swing.ops_data_dictionary IS 'Data dictionary: every swing table and column with its type and description, read from the database comments.';

INSERT INTO swing.strategy_config (strategy_code, strategy_name, implementation_key, rules_json) VALUES
 ('TREND_MOMENTUM', 'Strategy 1: trend-up momentum with S9 exit', 'TREND_MOMENTUM',
  '{"position_fraction":0.10,"min_position_fraction":0.002,"min_order_value":2000,"park_buffer":0.002,"park_min":1000,"same_day_sale_usable":1.0,"block_calendar_days":45,
    "min_universe_rank":101,"max_universe_rank":750,"pending_action_days":10,"min_avg_turnover":20000000,"vol_gate":0.18,"near_high":0.90,"jump_guard":0.40,"jump_guard_days":260,
    "profit_trigger":2.0,"partial_fraction":0.10,"half_fraction":0.50,"max_candidates":30}');

DROP FUNCTION swing.describe(TEXT, TEXT, JSONB);
