#!/usr/bin/env bash
# Swing history load, step 1 and 2 of 3.   Usage: swing_history_load.sh TARGET_DB [VERIFY]
#   Source: the research tables in mithron_dev (schema arch). Target: the database whose swing schema is empty
#   (a scratch database first; mithron_prod only when the owner says so). VERIFY=verify also stages the research adjusted bars and
#   universe, so swing_history_verify.sql can compare them with what the production builder computes (step 3 runs in Java).
# Password comes from PGPASSWORD (never written into this file).
set -euo pipefail
TARGET=${1:?target database}
VERIFY=${2:-}
FROM=2016-01-01
PSQL="/c/Program Files/PostgreSQL/17/bin/psql.exe"
SRC=(-U postgres -h localhost -d mithron_dev -q)
DST=(-U postgres -h localhost -d "$TARGET" -q -v ON_ERROR_STOP=1)
SERIES="'EQ','BE','BZ','SM','ST'"

"$PSQL" "${DST[@]}" -c "DROP SCHEMA IF EXISTS swing_stage CASCADE; CREATE SCHEMA swing_stage;
 CREATE TABLE swing_stage.bars (symbol text, series text, trade_date date, isin text, open_price numeric, high_price numeric, low_price numeric, close_price numeric, last_price numeric, prev_close numeric, volume bigint, traded_value numeric, trades bigint);
 CREATE TABLE swing_stage.symbol_map (symbol text, canonical text);
 CREATE TABLE swing_stage.factors (canonical text, ex_date date, factor double precision, source text);
 CREATE TABLE swing_stage.adjusted (symbol text, trade_date date, adj_close double precision, volume bigint);
 CREATE TABLE swing_stage.rights (symbol text, isin text, series text, company text, subject text, face_value text, ex_date date, record_date date);
 CREATE TABLE swing_stage.universe (month_start date, symbol text, liquidity_rank int, avg_traded_value double precision, eligible boolean);"

copy() { "$PSQL" "${SRC[@]}" -c "\\copy ($1) to stdout" | "$PSQL" "${DST[@]}" -c "\\copy $2 from stdin"; }

copy "select symbol, canonical from arch.ext_symbol_map" "swing_stage.symbol_map"
copy "select canonical, ex_date, factor, source from arch.ext_factors where ex_date >= '$FROM'" "swing_stage.factors"
copy "select b.symbol, b.series, b.trade_date, b.isin, b.open_price, b.high_price, b.low_price, b.close_price, b.last_price, b.prev_close, b.volume, b.traded_value, b.trades
      from arch.nse_daily_bars b where b.trade_date >= '$FROM' and b.series in ($SERIES) and b.symbol in (select symbol from arch.ext_symbol_map)" "swing_stage.bars"
copy "select symbol, isin, series, company, subject, face_value, ex_date, record_date from arch.corporate_actions where action_type = 'RIGHTS' and ex_date >= '$FROM'" "swing_stage.rights"
if [ "$VERIFY" = "verify" ]; then
  copy "select symbol, trade_date, adj_close, volume from arch.ext_adjusted_bars where trade_date >= '$FROM'" "swing_stage.adjusted"
  copy "select month_start, symbol, liquidity_rank, avg_traded_value, eligible from arch.res_universe_v2 where month_start >= '$FROM'" "swing_stage.universe"
fi
"$PSQL" "${DST[@]}" -f "$(dirname "$0")/swing_history_load.sql"
echo "Loaded. Step 3: run the production builder (SwingHistoryBuildTest or the admin rebuild), then swing_history_verify.sql."
