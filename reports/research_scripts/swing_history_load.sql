-- Swing history load (step 2 of 3): turns the staged research data into swing raw and reference tables.
-- Run by swing_history_load.sh after it copied the research tables into schema swing_stage of the TARGET database.
-- Safe to run on an empty swing schema only (it refuses otherwise). Prices, universe, indicators and regime are NOT loaded here:
-- they are rebuilt by the production MarketDataBuilder (step 3), which is what proves the production formulas against the research data.
\set ON_ERROR_STOP on
\timing on
BEGIN;

DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM swing.raw_nse_stock_prices LIMIT 1) OR EXISTS (SELECT 1 FROM swing.symbol_config LIMIT 1) THEN
        RAISE EXCEPTION 'swing tables are not empty: history load must run once on an empty schema';
    END IF;
END $$;

-- 1. raw prices as delivered, only the symbols of the research set (the 2,857 symbols that were ever in the top-1000 build)
INSERT INTO swing.raw_nse_stock_prices (trade_date, symbol, series, isin, open_price, high_price, low_price, close_price, last_price, prev_close_price, volume, traded_value, trades_count)
SELECT trade_date, symbol, series, NULLIF(isin, ''), open_price, high_price, low_price, close_price, last_price, prev_close, volume, traded_value, trades
  FROM swing_stage.bars;

-- 2. one security per canonical (renames chained by the research); the canonical symbol is the latest symbol
CREATE TEMP TABLE seg AS
SELECT COALESCE(m.canonical, b.symbol) AS canonical, b.symbol, min(b.trade_date) AS first_day, max(b.trade_date) AS last_day,
       (array_agg(b.isin ORDER BY b.trade_date DESC) FILTER (WHERE b.isin IS NOT NULL))[1] AS isin,
       (array_agg(b.series ORDER BY b.trade_date DESC))[1] AS series
  FROM swing_stage.bars b LEFT JOIN swing_stage.symbol_map m ON m.symbol = b.symbol
 GROUP BY 1, 2;

INSERT INTO swing.symbol_config (current_symbol, current_isin, security_type, current_series, listing_status, listed_on, last_traded_on, delisted_on)
SELECT canonical,
       (array_agg(isin ORDER BY last_day DESC) FILTER (WHERE isin IS NOT NULL))[1],
       CASE WHEN canonical ~ '(BEES|ETF)' THEN 'ETF' ELSE 'EQUITY' END,
       (array_agg(series ORDER BY last_day DESC))[1],
       CASE WHEN max(last_day) >= (SELECT max(trade_date) FROM swing_stage.bars) - 30 THEN 'ACTIVE' ELSE 'DELISTED' END,
       min(first_day), max(last_day),
       CASE WHEN max(last_day) < (SELECT max(trade_date) FROM swing_stage.bars) - 30 THEN max(last_day) END
  FROM seg GROUP BY canonical;

INSERT INTO swing.symbol_config_history (security_id, symbol, isin, valid_from, valid_to)
SELECT c.security_id, s.symbol, s.isin, s.first_day,
       CASE WHEN s.last_day >= (SELECT max(trade_date) FROM swing_stage.bars) - 30 AND s.symbol = c.current_symbol THEN NULL ELSE s.last_day END
  FROM seg s JOIN swing.symbol_config c ON c.current_symbol = s.canonical
ON CONFLICT DO NOTHING;

-- 3. adjustment factors from the research (ex-dates before the first loaded price change nothing and are skipped)
INSERT INTO swing.corporate_actions (security_id, ex_date, action_source, action_type, expected_factor, observed_factor, action_status, review_reason, reviewed_by, reviewed_at, review_note)
SELECT c.security_id, f.ex_date, 'HISTORY_LOAD', 'HISTORY_FACTOR', f.factor, f.factor, 'APPLIED', NULL, 'RESEARCH_LOAD', now(), 'research source ' || f.source
  FROM swing_stage.factors f JOIN swing.symbol_config c ON c.current_symbol = f.canonical;

INSERT INTO swing.price_adjustment_config (security_id, ex_date, corporate_action_id, adjustment_factor, created_by)
SELECT a.security_id, a.ex_date, min(a.corporate_action_id), exp(sum(ln(a.expected_factor))), 'RESEARCH_LOAD'
  FROM swing.corporate_actions a WHERE a.action_source = 'HISTORY_LOAD' GROUP BY a.security_id, a.ex_date;

-- 4. rights announcements of the research data: classified and settled by CorporateActionService (step 3), not loaded as factors
INSERT INTO swing.raw_nse_corporate_actions (symbol, isin, series, company_name, subject, face_value, ex_date, record_date, first_seen_on)
SELECT symbol, NULLIF(isin, ''), series, company, subject, face_value, ex_date, record_date, ex_date FROM swing_stage.rights ON CONFLICT DO NOTHING;

COMMIT;

SELECT 'raw rows' AS what, count(*) FROM swing.raw_nse_stock_prices
UNION ALL SELECT 'securities', count(*) FROM swing.symbol_config
UNION ALL SELECT 'symbol history rows', count(*) FROM swing.symbol_config_history
UNION ALL SELECT 'adjustment factors', count(*) FROM swing.price_adjustment_config;
