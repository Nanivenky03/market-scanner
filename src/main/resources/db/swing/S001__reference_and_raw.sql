-- S001: swing schema, description helper, reference tables and raw (as-delivered, append-only) market data.
CREATE SCHEMA IF NOT EXISTS swing;

-- Writes the table and column descriptions and FAILS if any column of the table is left undescribed (or a name is wrong),
-- so no swing table can exist without a complete data dictionary.
CREATE OR REPLACE FUNCTION swing.describe(p_table TEXT, p_desc TEXT, p_cols JSONB) RETURNS VOID AS $$
DECLARE c RECORD; missing TEXT;
BEGIN
    EXECUTE format('COMMENT ON TABLE swing.%I IS %L', p_table, p_desc);
    SELECT string_agg(column_name, ', ') INTO missing FROM information_schema.columns
     WHERE table_schema = 'swing' AND table_name = p_table AND NOT p_cols ? column_name;
    IF missing IS NOT NULL THEN RAISE EXCEPTION 'swing.% columns without description: %', p_table, missing; END IF;
    FOR c IN SELECT key, value FROM jsonb_each_text(p_cols) LOOP
        EXECUTE format('COMMENT ON COLUMN swing.%I.%I IS %L', p_table, c.key, c.value);
    END LOOP;
END $$ LANGUAGE plpgsql;

-- ---------------------------------------------------------------- reference
CREATE TABLE swing.symbol_config (
    security_id    BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    current_symbol TEXT        NOT NULL,
    current_isin   TEXT,
    security_name  TEXT,
    security_type  TEXT        NOT NULL CHECK (security_type IN ('EQUITY', 'ETF')),
    current_series TEXT        NOT NULL,
    listing_status TEXT        NOT NULL DEFAULT 'ACTIVE' CHECK (listing_status IN ('ACTIVE', 'SUSPENDED', 'DELISTED')),
    listed_on      DATE,
    last_traded_on DATE,
    delisted_on    DATE,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ix_symbol_config_isin ON swing.symbol_config (current_isin);
CREATE INDEX ix_symbol_config_symbol ON swing.symbol_config (current_symbol);
SELECT swing.describe('symbol_config', 'One row per security, followed through renames and ISIN changes (NSE often gives a new ISIN at a split, and a rename keeps the ISIN, so neither alone is a stable identity). Every other swing table points here by security_id.', '{
 "security_id":"Internal surrogate key used by all swing tables.",
 "current_symbol":"NSE trading symbol today (earlier symbols are in symbol_config_history).",
 "current_isin":"ISIN today (earlier ISINs are in symbol_config_history).",
 "security_name":"Company or fund name as published by NSE.",
 "security_type":"EQUITY for a stock, ETF for an exchange-traded fund (symbol contains BEES or ETF, as in the research; correctable by hand). ETFs are never bought as stocks; the liquid ETF is used for parking cash.",
 "current_series":"NSE series on the last trading day (EQ, BE, ...). A series change is not a new security.",
 "listing_status":"ACTIVE, SUSPENDED or DELISTED.",
 "listed_on":"First date seen trading, when known.",
 "last_traded_on":"Last date a price was loaded; used to tell a reused ticker from a continuing one.",
 "delisted_on":"Last date seen trading once delisted.",
 "created_at":"Row creation time.",
 "updated_at":"Last change time."}');

CREATE TABLE swing.symbol_config_history (
    security_id BIGINT NOT NULL REFERENCES swing.symbol_config,
    symbol      TEXT   NOT NULL,
    isin        TEXT,
    valid_from  DATE   NOT NULL,
    valid_to    DATE,
    PRIMARY KEY (security_id, valid_from)
);
CREATE INDEX ix_symbol_config_history_symbol ON swing.symbol_config_history (symbol, valid_from);
CREATE INDEX ix_symbol_config_history_isin ON swing.symbol_config_history (isin);
SELECT swing.describe('symbol_config_history', 'Effective-dated record of the symbol and ISIN a security traded under. A rename or ISIN change adds a row; rows are only closed, never rewritten. It links raw prices (which carry the symbol of their day) to the security.', '{
 "security_id":"Security this symbol and ISIN belonged to.",
 "symbol":"NSE trading symbol during the period.",
 "isin":"ISIN during the period.",
 "valid_from":"First trading date under this symbol and ISIN.",
 "valid_to":"Last trading date under this symbol and ISIN; empty while it is the current one."}');

CREATE TABLE swing.symbol_broker_config (
    broker_code             TEXT   NOT NULL,
    security_id             BIGINT NOT NULL REFERENCES swing.symbol_config,
    exchange_segment        TEXT   NOT NULL,
    broker_trading_symbol   TEXT   NOT NULL,
    broker_instrument_token TEXT   NOT NULL,
    broker_isin             TEXT,
    valid_from              DATE   NOT NULL,
    valid_to                DATE,
    loaded_at               TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (broker_code, security_id, exchange_segment, valid_from)
);
SELECT swing.describe('symbol_broker_config', 'Link between our security and the broker''s own symbol and token (placeholder for the Kotak Neo scrip master; nothing is loaded until a broker is connected).', '{
 "broker_code":"Broker name, for example KOTAK_NEO.",
 "security_id":"Our security.",
 "exchange_segment":"Broker segment name, for example nse_cm.",
 "broker_trading_symbol":"Symbol string the broker wants on an order.",
 "broker_instrument_token":"Numeric token the broker uses for quotes and feeds.",
 "broker_isin":"ISIN as listed in the broker file, used to cross-check the link.",
 "valid_from":"First date this link is valid.",
 "valid_to":"Last date this link is valid; empty while current.",
 "loaded_at":"When this link was loaded from the broker file."}');

-- ---------------------------------------------------------------- raw (as delivered, never edited)
CREATE TABLE swing.raw_file_registry (
    source_file_id  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    source_code     TEXT        NOT NULL,
    business_date   DATE        NOT NULL,
    file_path       TEXT        NOT NULL,
    file_size_bytes BIGINT      NOT NULL,
    sha256          TEXT        NOT NULL,
    row_count       INTEGER,
    downloaded_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    load_status     TEXT        NOT NULL DEFAULT 'DOWNLOADED' CHECK (load_status IN ('DOWNLOADED', 'LOADED', 'REJECTED', 'SKIPPED')),
    reject_reason   TEXT,
    UNIQUE (source_code, business_date, sha256)
);
SELECT swing.describe('raw_file_registry', 'Register of every file or API response downloaded from a data source, with its checksum, so the archive can be verified and purged safely.', '{
 "source_file_id":"Key of the downloaded file.",
 "source_code":"NSE_BHAVCOPY, NSE_INDEX_CLOSE, NSE_DELIVERY or NSE_CORP_ACTION.",
 "business_date":"Trading date the file belongs to.",
 "file_path":"Where the unchanged copy is archived on disk.",
 "file_size_bytes":"Size of the archived file.",
 "sha256":"SHA-256 of the file; the same file is never loaded twice.",
 "row_count":"Number of data rows found in the file.",
 "downloaded_at":"Download time.",
 "load_status":"DOWNLOADED, LOADED into the raw tables, REJECTED by validation, or SKIPPED because it was a thin special session whose prices would distort the averages.",
 "reject_reason":"Why validation rejected the file."}');

CREATE TABLE swing.raw_nse_stock_prices (
    trade_date         DATE   NOT NULL,
    symbol             TEXT   NOT NULL,
    series             TEXT   NOT NULL,
    isin               TEXT,
    nse_instrument_id  BIGINT,
    instrument_name    TEXT,
    open_price         NUMERIC(14,4) NOT NULL,
    high_price         NUMERIC(14,4) NOT NULL,
    low_price          NUMERIC(14,4) NOT NULL,
    close_price        NUMERIC(14,4) NOT NULL,
    last_price         NUMERIC(14,4),
    prev_close_price   NUMERIC(14,4),
    volume             BIGINT NOT NULL,
    traded_value       NUMERIC(20,2),
    trades_count       BIGINT,
    source_file_id     BIGINT REFERENCES swing.raw_file_registry,
    PRIMARY KEY (trade_date, symbol, series)
);
CREATE INDEX ix_raw_nse_stock_prices_isin ON swing.raw_nse_stock_prices (isin, trade_date);
CREATE INDEX ix_raw_nse_stock_prices_symbol ON swing.raw_nse_stock_prices (symbol, trade_date);
SELECT swing.describe('raw_nse_stock_prices', 'NSE cash-market end-of-day file exactly as delivered, one row per symbol, series and day. Prices are NOT adjusted for splits or bonuses. Append-only.', '{
 "trade_date":"Trading date.",
 "symbol":"NSE symbol on that date.",
 "series":"NSE series (EQ, BE, SM, ...).",
 "isin":"ISIN as published (missing in very old data).",
 "nse_instrument_id":"NSE numeric instrument id (FinInstrmId).",
 "instrument_name":"Instrument or company name as published (empty in loaded history).",
 "open_price":"Day open, unadjusted.",
 "high_price":"Day high, unadjusted.",
 "low_price":"Day low, unadjusted.",
 "close_price":"Day close, unadjusted.",
 "last_price":"Last traded price, unadjusted.",
 "prev_close_price":"Previous close as published by NSE (not adjusted for corporate actions).",
 "volume":"Shares traded.",
 "traded_value":"Rupee value traded.",
 "trades_count":"Number of trades.",
 "source_file_id":"File this row came from."}');

CREATE TABLE swing.raw_nse_index (
    index_date     DATE NOT NULL,
    index_name     TEXT NOT NULL,
    open_value     NUMERIC(14,4),
    high_value     NUMERIC(14,4),
    low_value      NUMERIC(14,4),
    close_value    NUMERIC(14,4) NOT NULL,
    points_change  NUMERIC(14,4),
    change_pct     NUMERIC(10,4),
    volume         BIGINT,
    turnover_cr    NUMERIC(20,2),
    pe_ratio       NUMERIC(10,2),
    pb_ratio       NUMERIC(10,2),
    dividend_yield NUMERIC(10,2),
    source_file_id BIGINT REFERENCES swing.raw_file_registry,
    PRIMARY KEY (index_date, index_name)
);
SELECT swing.describe('raw_nse_index', 'NSE end-of-day values of all indices (Nifty 50, small-cap indices, India VIX) as delivered. Stored for future research; the tested gates use NIFTYBEES prices instead.', '{
 "index_date":"Date of the index values.",
 "index_name":"Index name as published.",
 "open_value":"Index open.",
 "high_value":"Index high.",
 "low_value":"Index low.",
 "close_value":"Index close.",
 "points_change":"Change in points versus previous close.",
 "change_pct":"Percent change versus previous close.",
 "volume":"Index constituent volume as published.",
 "turnover_cr":"Turnover in Rs crore.",
 "pe_ratio":"Index price/earnings ratio.",
 "pb_ratio":"Index price/book ratio.",
 "dividend_yield":"Index dividend yield percent.",
 "source_file_id":"File this row came from."}');

CREATE TABLE swing.raw_nse_delivery (
    trade_date     DATE   NOT NULL,
    symbol         TEXT   NOT NULL,
    series         TEXT   NOT NULL,
    traded_qty     BIGINT,
    delivered_qty  BIGINT,
    delivery_pct   NUMERIC(8,2),
    source_file_id BIGINT REFERENCES swing.raw_file_registry,
    PRIMARY KEY (trade_date, symbol, series)
);
SELECT swing.describe('raw_nse_delivery', 'NSE delivery-position file (share of traded quantity actually delivered). Not used by Strategy 1; collected for future research.', '{
 "trade_date":"Trading date.",
 "symbol":"NSE symbol.",
 "series":"NSE series.",
 "traded_qty":"Total quantity traded.",
 "delivered_qty":"Quantity delivered.",
 "delivery_pct":"Delivered quantity as percent of traded quantity.",
 "source_file_id":"File this row came from."}');

CREATE TABLE swing.raw_nse_corporate_actions (
    raw_action_id  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    symbol         TEXT NOT NULL,
    isin           TEXT,
    series         TEXT,
    company_name   TEXT,
    subject        TEXT NOT NULL,
    face_value     TEXT,
    ex_date        DATE NOT NULL,
    record_date    DATE,
    first_seen_on  DATE NOT NULL,
    source_file_id BIGINT REFERENCES swing.raw_file_registry,
    UNIQUE (symbol, ex_date, subject)
);
CREATE INDEX ix_raw_nse_corporate_actions_ex ON swing.raw_nse_corporate_actions (ex_date);
SELECT swing.describe('raw_nse_corporate_actions', 'Every corporate-action announcement as NSE publishes it. If NSE changes an ex-date or subject, a new row is added; old rows stay. Append-only.', '{
 "raw_action_id":"Key of the announcement row.",
 "symbol":"NSE symbol the action applies to.",
 "isin":"ISIN as published.",
 "series":"NSE series as published.",
 "company_name":"Company name as published.",
 "subject":"Free-text description of the action (split, bonus, dividend, ...).",
 "face_value":"Face value as published (text).",
 "ex_date":"First date the stock trades without the benefit.",
 "record_date":"Record date.",
 "first_seen_on":"Date our download first saw this row.",
 "source_file_id":"Response this row came from."}');
