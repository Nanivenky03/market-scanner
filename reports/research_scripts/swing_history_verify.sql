-- Swing history load, step 3 check: the production builder's numbers against the research data (needs swing_history_load.sh ... verify).
\set ON_ERROR_STOP on
\pset format aligned
\echo '== adjusted close: production builder vs research ext_adjusted_bars (matched by canonical symbol and date)'
WITH j AS (
  SELECT p.security_id, c.current_symbol, p.trade_date, p.close_price AS prod_close, a.adj_close AS research_close, p.volume AS prod_vol, a.volume AS research_vol
    FROM swing.daily_stock_prices p JOIN swing.symbol_config c USING (security_id)
    JOIN swing_stage.adjusted a ON a.symbol = c.current_symbol AND a.trade_date = p.trade_date)
SELECT count(*) AS matched_rows,
       count(*) FILTER (WHERE abs(prod_close / research_close - 1) > 1e-6) AS close_differs,
       count(*) FILTER (WHERE abs(prod_vol::float8 / NULLIF(research_vol, 0) - 1) > 1e-3) AS volume_differs,
       max(abs(prod_close / research_close - 1)) AS worst_close_ratio_error
  FROM j;
SELECT (SELECT count(*) FROM swing.daily_stock_prices) AS production_rows, (SELECT count(*) FROM swing_stage.adjusted) AS research_rows;
\echo '== worst 10 close differences'
SELECT c.current_symbol, p.trade_date, p.close_price AS prod, a.adj_close AS research
  FROM swing.daily_stock_prices p JOIN swing.symbol_config c USING (security_id)
  JOIN swing_stage.adjusted a ON a.symbol = c.current_symbol AND a.trade_date = p.trade_date
 ORDER BY abs(p.close_price / a.adj_close - 1) DESC LIMIT 10;

\echo '== universe: production vs research res_universe_v2 (from the first month with 6 months of history)'
WITH m0 AS (SELECT min(universe_month) + interval '7 months' AS m FROM swing.monthly_trade_universe),
 p AS (SELECT u.universe_month, c.current_symbol AS symbol, u.turnover_rank, u.is_eligible FROM swing.monthly_trade_universe u JOIN swing.symbol_config c USING (security_id), m0 WHERE u.is_eligible AND u.universe_month >= m0.m),
 r AS (SELECT month_start AS universe_month, symbol, liquidity_rank FROM swing_stage.universe, m0 WHERE eligible AND month_start >= m0.m)
SELECT (SELECT count(*) FROM p) AS production_eligible, (SELECT count(*) FROM r) AS research_eligible,
       (SELECT count(*) FROM p JOIN r USING (universe_month, symbol)) AS in_both,
       (SELECT count(*) FROM p JOIN r USING (universe_month, symbol) WHERE p.turnover_rank <> r.liquidity_rank) AS rank_differs;

\echo '== indicators: rows, and a few values'
SELECT count(*) AS indicator_rows, count(*) FILTER (WHERE sma_200 IS NOT NULL) AS with_sma200, count(DISTINCT security_id) AS securities FROM swing.daily_stock_indicators;
\echo '== regime: latest rows'
SELECT * FROM swing.daily_market_regime ORDER BY trade_date DESC LIMIT 3;
