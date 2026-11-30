-- Schema "arch" (archive): long-history market data for strategy research and replay.
-- Lives in the mithron_dev database only. The app (public schema) and Flyway never read or write it.
-- Raw data and derived data are kept apart: raw NSE files are stored as delivered, adjusted prices are rebuilt from them.
CREATE SCHEMA IF NOT EXISTS arch;

-- Raw NSE end-of-day file (cm bhavcopy), one row per symbol, series and day. Prices are NOT adjusted.
CREATE TABLE IF NOT EXISTS arch.nse_daily_bars (
    symbol       TEXT             NOT NULL,
    series       TEXT             NOT NULL,
    trade_date   DATE             NOT NULL,
    isin         TEXT,
    open_price   DOUBLE PRECISION NOT NULL,
    high_price   DOUBLE PRECISION NOT NULL,
    low_price    DOUBLE PRECISION NOT NULL,
    close_price  DOUBLE PRECISION NOT NULL,
    last_price   DOUBLE PRECISION,
    prev_close   DOUBLE PRECISION,
    volume       BIGINT           NOT NULL,
    traded_value DOUBLE PRECISION,
    trades       BIGINT,
    PRIMARY KEY (symbol, series, trade_date)
);
CREATE INDEX IF NOT EXISTS idx_nse_daily_bars_date ON arch.nse_daily_bars (trade_date);
CREATE INDEX IF NOT EXISTS idx_nse_daily_bars_isin ON arch.nse_daily_bars (isin, trade_date);

-- Every NSE corporate-action row exactly as published, plus our parse of it.
CREATE TABLE IF NOT EXISTS arch.corporate_actions (
    id           SERIAL PRIMARY KEY,
    symbol       TEXT NOT NULL,
    series       TEXT,
    isin         TEXT,
    company      TEXT,
    subject      TEXT NOT NULL,
    ex_date      DATE NOT NULL,
    record_date  DATE,
    face_value   TEXT,
    action_type  TEXT NOT NULL,          -- SPLIT, BONUS, RIGHTS, DIVIDEND, DEMERGER, MERGER, BUYBACK, OTHER
    ratio_num    DOUBLE PRECISION,
    ratio_den    DOUBLE PRECISION,
    amount       DOUBLE PRECISION,
    parse_ok     BOOLEAN NOT NULL,
    UNIQUE (symbol, ex_date, subject)
);
CREATE INDEX IF NOT EXISTS idx_corp_actions_symbol ON arch.corporate_actions (symbol, ex_date);

-- One price factor per symbol and ex-date and method. factor multiplies every price BEFORE the ex-date.
CREATE TABLE IF NOT EXISTS arch.adjustment_factors (
    symbol       TEXT             NOT NULL,
    ex_date      DATE             NOT NULL,
    method       TEXT             NOT NULL,   -- ACTION_TEXT, PREV_CLOSE, MANUAL
    factor       DOUBLE PRECISION NOT NULL,
    note         TEXT,
    PRIMARY KEY (symbol, ex_date, method)
);

-- Adjusted prices that the backtest reads (rebuilt from nse_daily_bars + adjustment_factors).
CREATE TABLE IF NOT EXISTS arch.adjusted_daily_bars (
    symbol       TEXT             NOT NULL,
    series       TEXT             NOT NULL,
    trade_date   DATE             NOT NULL,
    adj_open     DOUBLE PRECISION NOT NULL,
    adj_high     DOUBLE PRECISION NOT NULL,
    adj_low      DOUBLE PRECISION NOT NULL,
    adj_close    DOUBLE PRECISION NOT NULL,
    volume       BIGINT           NOT NULL,
    traded_value DOUBLE PRECISION,
    cum_factor   DOUBLE PRECISION NOT NULL,
    PRIMARY KEY (symbol, series, trade_date)
);

-- Which symbol meant which company when (ISIN is the stable key across renames).
CREATE TABLE IF NOT EXISTS arch.symbol_history (
    isin         TEXT NOT NULL,
    symbol       TEXT NOT NULL,
    first_seen   DATE NOT NULL,
    last_seen    DATE NOT NULL,
    PRIMARY KEY (isin, symbol)
);

-- Point-in-time universe: for each month, the trailing liquidity rank of every stock.
CREATE TABLE IF NOT EXISTS arch.universe_monthly (
    month_start  DATE             NOT NULL,
    symbol       TEXT             NOT NULL,
    liquidity_rank INT            NOT NULL,
    avg_traded_value DOUBLE PRECISION NOT NULL,
    eligible     BOOLEAN          NOT NULL,
    reason       TEXT,
    PRIMARY KEY (month_start, symbol)
);

-- Angel One daily bars (adjusted by Angel at pull time), kept only to cross-check our own adjusted series.
CREATE TABLE IF NOT EXISTS arch.angel_daily_bars (
    symbol       TEXT             NOT NULL,
    trade_date   DATE             NOT NULL,
    open_price   DOUBLE PRECISION NOT NULL,
    high_price   DOUBLE PRECISION NOT NULL,
    low_price    DOUBLE PRECISION NOT NULL,
    close_price  DOUBLE PRECISION NOT NULL,
    volume       BIGINT           NOT NULL,
    pulled_at    TIMESTAMP        NOT NULL DEFAULT now(),
    PRIMARY KEY (symbol, trade_date)
);

-- Checkpoint log so every download/load can resume and nothing is silently skipped.
CREATE TABLE IF NOT EXISTS arch.load_log (
    source       TEXT NOT NULL,           -- BHAV_LEGACY, BHAV_UDIFF, CORP_ACTIONS, ANGEL_DAILY
    item_key     TEXT NOT NULL,           -- date or symbol or window
    status       TEXT NOT NULL,           -- LOADED, NO_FILE (holiday), ERROR
    row_count    INT,
    message      TEXT,
    logged_at    TIMESTAMP NOT NULL DEFAULT now(),
    PRIMARY KEY (source, item_key)
);
