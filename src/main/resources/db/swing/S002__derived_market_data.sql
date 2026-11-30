-- S002: corporate actions, price adjustments and derived market data. Prices, indicators, regime and universe can be rebuilt from raw tables plus the active adjustment factors.

CREATE TABLE swing.corporate_actions (
    corporate_action_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    raw_action_id       BIGINT UNIQUE REFERENCES swing.raw_nse_corporate_actions,
    security_id         BIGINT NOT NULL REFERENCES swing.symbol_config,
    ex_date             DATE   NOT NULL,
    action_source       TEXT   NOT NULL CHECK (action_source IN ('NSE_ANNOUNCEMENT', 'PRICE_JUMP_DETECTOR', 'MANUAL', 'HISTORY_LOAD')),
    action_type         TEXT   NOT NULL CHECK (action_type IN ('SPLIT', 'BONUS', 'CONSOLIDATION', 'RIGHTS', 'DEMERGER', 'MERGER', 'CAPITAL_REDUCTION', 'PRICE_JUMP', 'HISTORY_FACTOR', 'IGNORED')),
    ratio_numerator     DOUBLE PRECISION,
    ratio_denominator   DOUBLE PRECISION,
    expected_factor     DOUBLE PRECISION,
    observed_factor     DOUBLE PRECISION,
    issue_price         DOUBLE PRECISION,
    action_status       TEXT   NOT NULL CHECK (action_status IN ('IGNORED', 'PENDING', 'NEEDS_REVIEW', 'APPLIED', 'REJECTED')),
    review_reason       TEXT,
    held_by_portfolio   BOOLEAN NOT NULL DEFAULT FALSE,
    reviewed_by         TEXT,
    reviewed_at         TIMESTAMPTZ,
    review_note         TEXT,
    classified_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ix_corporate_actions_ex ON swing.corporate_actions (ex_date);
CREATE INDEX ix_corporate_actions_open ON swing.corporate_actions (security_id) WHERE action_status IN ('PENDING', 'NEEDS_REVIEW');
SELECT swing.describe('corporate_actions', 'Our reading of every corporate action that can move a price, with its decision status. The raw NSE announcement is never changed; this table holds what we made of it (type, ratio, expected and observed factor) and the review outcome. While a row is NEEDS_REVIEW the stock is not bought and its automatic exits are paused.', '{
 "corporate_action_id":"Key of the action.",
 "raw_action_id":"NSE announcement this was read from (empty for jumps found by the detector or entered by hand).",
 "security_id":"Security the action applies to.",
 "ex_date":"First date trading at the new price level.",
 "action_source":"NSE_ANNOUNCEMENT, PRICE_JUMP_DETECTOR (jump seen in prices with no announcement), MANUAL, or HISTORY_LOAD (factor loaded from the research data).",
 "action_type":"SPLIT, BONUS, CONSOLIDATION, RIGHTS, DEMERGER, MERGER, CAPITAL_REDUCTION, PRICE_JUMP, HISTORY_FACTOR (a factor loaded from the research data without its type) or IGNORED (dividends and other non-price actions).",
 "ratio_numerator":"First number of the ratio found in the text.",
 "ratio_denominator":"Second number of the ratio found in the text.",
 "expected_factor":"Price factor the announcement implies (prices before ex-date are multiplied by it).",
 "observed_factor":"Price factor implied by the real price move on the ex-date.",
 "issue_price":"Rights issues only: price of a new share (face value plus premium).",
 "action_status":"IGNORED, PENDING (waiting for the ex-date price), NEEDS_REVIEW (a person must decide), APPLIED (factor in use) or REJECTED.",
 "review_reason":"Why a person is needed (UNPARSED_TEXT, NO_PRICE_MOVE, JUMP_WITHOUT_ACTION, MISMATCH, DEMERGER, MERGER, ...).",
 "held_by_portfolio":"True if a portfolio holds the stock, which makes the alert critical.",
 "reviewed_by":"Person who decided; AUTO when applied without review.",
 "reviewed_at":"Time of the decision.",
 "review_note":"What was decided and why.",
 "classified_at":"Time the action was first classified.",
 "updated_at":"Last status change."}');

CREATE TABLE swing.price_adjustment_config (
    security_id         BIGINT NOT NULL REFERENCES swing.symbol_config,
    ex_date             DATE   NOT NULL,
    corporate_action_id BIGINT NOT NULL REFERENCES swing.corporate_actions,
    adjustment_factor   DOUBLE PRECISION NOT NULL CHECK (adjustment_factor > 0),
    is_active           BOOLEAN NOT NULL DEFAULT TRUE,
    created_by          TEXT   NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (security_id, ex_date)
);
SELECT swing.describe('price_adjustment_config', 'The factors currently used to adjust price history, one per security and ex-date. Changes rarely. Adjusted prices are rebuilt from the raw prices and the active rows here.', '{
 "security_id":"Security the factor applies to.",
 "ex_date":"First date trading at the new price level.",
 "corporate_action_id":"Action that justifies the factor.",
 "adjustment_factor":"Every price before the ex-date is multiplied by this.",
 "is_active":"False when a factor was switched off; the row stays for the record.",
 "created_by":"AUTO or the person who set the factor.",
 "created_at":"Time the factor was set."}');

CREATE TABLE swing.price_adjustment_history (
    history_id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    security_id         BIGINT NOT NULL REFERENCES swing.symbol_config,
    ex_date             DATE   NOT NULL,
    corporate_action_id BIGINT REFERENCES swing.corporate_actions,
    change_type         TEXT   NOT NULL CHECK (change_type IN ('APPLIED', 'REVERSED', 'REBUILT')),
    adjustment_factor   DOUBLE PRECISION NOT NULL,
    rows_changed        INTEGER NOT NULL,
    first_date_changed  DATE,
    last_date_changed   DATE,
    close_before        DOUBLE PRECISION,
    close_after         DOUBLE PRECISION,
    performed_by        TEXT   NOT NULL,
    performed_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    note                TEXT
);
CREATE INDEX ix_price_adjustment_history_security ON swing.price_adjustment_history (security_id, ex_date);
SELECT swing.describe('price_adjustment_history', 'Diary of every time prices were adjusted or an adjustment was undone: which factor, how many rows, which dates and a before and after close. Append-only, for debugging years later.', '{
 "history_id":"Key of the entry.",
 "security_id":"Security whose prices were changed.",
 "ex_date":"Ex-date of the factor involved.",
 "corporate_action_id":"Action behind the change, if any.",
 "change_type":"APPLIED (factor started to be used), REVERSED (factor switched off) or REBUILT (series recalculated).",
 "adjustment_factor":"Factor involved.",
 "rows_changed":"Number of daily price rows rewritten.",
 "first_date_changed":"Earliest price date rewritten.",
 "last_date_changed":"Latest price date rewritten.",
 "close_before":"Adjusted close on the day before the ex-date, before the change.",
 "close_after":"Same close after the change.",
 "performed_by":"AUTO or the person.",
 "performed_at":"Time of the change.",
 "note":"Comment."}');

CREATE TABLE swing.daily_stock_prices (
    security_id       BIGINT NOT NULL REFERENCES swing.symbol_config,
    trade_date        DATE   NOT NULL,
    open_price        DOUBLE PRECISION NOT NULL,
    high_price        DOUBLE PRECISION NOT NULL,
    low_price         DOUBLE PRECISION NOT NULL,
    close_price       DOUBLE PRECISION NOT NULL,
    volume            BIGINT NOT NULL,
    traded_value      DOUBLE PRECISION,
    cumulative_factor DOUBLE PRECISION NOT NULL DEFAULT 1,
    PRIMARY KEY (security_id, trade_date)
);
CREATE INDEX ix_daily_stock_prices_date ON swing.daily_stock_prices (trade_date);
SELECT swing.describe('daily_stock_prices', 'Daily prices adjusted for splits, bonuses and similar actions (dividends are not adjusted). This is the price history every strategy reads.', '{
 "security_id":"Security.",
 "trade_date":"Trading date.",
 "open_price":"Adjusted open.",
 "high_price":"Adjusted high.",
 "low_price":"Adjusted low.",
 "close_price":"Adjusted close.",
 "volume":"Share volume on the same adjusted basis (raw volume divided by the cumulative factor).",
 "traded_value":"Rupee value traded as delivered (needs no adjustment).",
 "cumulative_factor":"Product of all later applied factors; raw price times this equals the adjusted price."}');

CREATE TABLE swing.daily_stock_indicators (
    security_id      BIGINT NOT NULL REFERENCES swing.symbol_config,
    trade_date       DATE   NOT NULL,
    sma_20           REAL,
    sma_50           REAL,
    sma_100          REAL,
    sma_200          REAL,
    high_55          REAL,
    high_252         REAL,
    atr_14           REAL,
    avg_volume_20    REAL,
    avg_turnover_60  REAL,
    momentum_126     REAL,
    momentum_252     REAL,
    volatility_60    REAL,
    PRIMARY KEY (security_id, trade_date)
);
SELECT swing.describe('daily_stock_indicators', 'Technical facts computed once per security and day from adjusted prices, shared by all strategies. Strategies read these and never recalculate them. Definitions and precision (4-byte real numbers) are identical to the research engine so live results can be compared with the backtest. Rows exist only for stocks in the eligible universe of that month, for ETFs and for stocks held in a portfolio.', '{
 "security_id":"Security.",
 "trade_date":"Trading date the values are as of (data up to and including this day, unless a column says prior days).",
 "sma_20":"20-day simple average of close.",
 "sma_50":"50-day simple average of close.",
 "sma_100":"100-day simple average of close.",
 "sma_200":"200-day simple average of close.",
 "high_55":"Highest high of the prior 55 days (excludes this day).",
 "high_252":"Highest high of the prior 252 days (excludes this day).",
 "atr_14":"14-day average true range.",
 "avg_volume_20":"Average share volume of the prior 20 days (excludes this day).",
 "avg_turnover_60":"Average rupee turnover of the prior 60 days (excludes this day).",
 "momentum_126":"Return from 126 days ago to 21 days ago (skips the latest month).",
 "momentum_252":"Return from 252 days ago to 21 days ago (skips the latest month).",
 "volatility_60":"Standard deviation of the last 60 daily log returns."}');

CREATE TABLE swing.daily_market_regime (
    trade_date          DATE PRIMARY KEY,
    nifty_volatility_20 DOUBLE PRECISION,
    small_index_value   DOUBLE PRECISION,
    small_index_sma_50  DOUBLE PRECISION,
    breadth_above_200   DOUBLE PRECISION
);
SELECT swing.describe('daily_market_regime', 'Market-wide facts per day used by gates: Nifty volatility, the equal-weight small-stock index with its 50-day average, and market breadth.', '{
 "trade_date":"Trading date.",
 "nifty_volatility_20":"20-day annualised volatility of NIFTYBEES (same input as the backtest).",
 "small_index_value":"Level of the equal-weight index built from the eligible small stocks.",
 "small_index_sma_50":"50-day average of that index.",
 "breadth_above_200":"Share of eligible stocks closing above their 200-day average."}');

CREATE TABLE swing.monthly_trade_universe (
    universe_month   DATE   NOT NULL,
    security_id      BIGINT NOT NULL REFERENCES swing.symbol_config,
    turnover_rank    INTEGER NOT NULL,
    avg_turnover_6m  DOUBLE PRECISION NOT NULL,
    is_eligible      BOOLEAN NOT NULL,
    exclusion_reason TEXT,
    PRIMARY KEY (universe_month, security_id)
);
CREATE INDEX ix_monthly_trade_universe_security ON swing.monthly_trade_universe (security_id);
SELECT swing.describe('monthly_trade_universe', 'Point-in-time tradable universe: each month the stocks ranked by trailing 6-month turnover, using only data known before that month.', '{
 "universe_month":"First day of the month the list applies to.",
 "security_id":"Security.",
 "turnover_rank":"Rank by 6-month average turnover (1 is highest).",
 "avg_turnover_6m":"6-month average daily rupee turnover.",
 "is_eligible":"True if within the top 750 and above the minimum turnover.",
 "exclusion_reason":"Why a stock is not eligible."}');

CREATE VIEW swing.v_security_raw_price AS
SELECT DISTINCT ON (h.security_id, r.trade_date)
       h.security_id, r.trade_date, r.symbol, r.series, r.open_price, r.high_price, r.low_price, r.close_price, r.volume, r.traded_value
  FROM swing.raw_nse_stock_prices r
  JOIN swing.symbol_config_history h ON h.symbol = r.symbol AND r.trade_date BETWEEN h.valid_from AND COALESCE(h.valid_to, DATE '9999-12-31')
 ORDER BY h.security_id, r.trade_date, CASE r.series WHEN 'EQ' THEN 1 WHEN 'BE' THEN 2 WHEN 'BZ' THEN 3 WHEN 'SM' THEN 4 ELSE 5 END;
COMMENT ON VIEW swing.v_security_raw_price IS 'Raw (unadjusted) NSE prices attached to the security that owned the symbol on that day: one row per security and date, EQ preferred over BE, BZ, SM, ST.';
