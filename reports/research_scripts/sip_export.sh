#!/bin/bash
# Read-only exports for the Stocks-in-Play test. Output CSVs go to the scratchpad sip/ folder.
OUT="C:/Users/venka/AppData/Local/Temp/claude/85955c99d2347513/eacbebf7-d28e-4d23-a35d-657200d18cec/scratchpad/sip"
mkdir -p "$OUT"
cd /d/projects/market-scanner
get(){ grep -E "^$1=" .env | head -1 | cut -d= -f2- | tr -d '\r"'; }
export PGPASSWORD="$(get DB_PASSWORD)"
export PGOPTIONS='-c default_transaction_read_only=on'
PSQL="/c/Program Files/PostgreSQL/17/bin/psql.exe"
run(){ "$PSQL" -h localhost -U "$(get DB_USERNAME)" -d mithron_prod -X -At -F ',' -c "$1" > "$2"; }

# 1) per stock-day: first-5-minute aggregates and the 09:20 open
run "select m.symbol, substr(m.candle_time,1,10) d,
  (array_agg(m.open_price order by m.candle_time) filter (where substr(m.candle_time,12,5) between '09:15' and '09:19'))[1] o5,
  (array_agg(m.close_price order by m.candle_time desc) filter (where substr(m.candle_time,12,5) between '09:15' and '09:19'))[1] c5,
  max(m.high_price) filter (where substr(m.candle_time,12,5) between '09:15' and '09:19') h5,
  min(m.low_price) filter (where substr(m.candle_time,12,5) between '09:15' and '09:19') l5,
  sum(m.volume) filter (where substr(m.candle_time,12,5) between '09:15' and '09:19') v5,
  count(*) filter (where substr(m.candle_time,12,5) between '09:15' and '09:19') n5,
  (array_agg(m.open_price order by m.candle_time) filter (where substr(m.candle_time,12,5) = '09:20'))[1] o920
 from market_candles m
 where m.timeframe='ONE_MINUTE' and m.candle_time >= '2026-06-15' and m.candle_time < '2026-11-21'
   and substr(m.candle_time,12,5) between '09:15' and '09:20'
   and m.high_price < 1000000 and m.low_price > 0.5 and m.volume >= 0 and m.volume < 100000000
   and m.symbol in (select symbol from stock_universe where is_active and symbol not in ('NIFTY','NIFTY BANK','NIFTYBEES'))
 group by 1,2" "$OUT/first5.csv"

# 2) daily bars
run "select symbol, date, high_price, low_price, close_price, volume from stock_prices where date >= '2026-06-01' and date <= '2026-11-20' order by symbol, date" "$OUT/daily.csv"
wc -l "$OUT/first5.csv" "$OUT/daily.csv"
