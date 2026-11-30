"""Build arch.universe_monthly (point-in-time liquidity universe) and arch.symbol_history (ISIN -> symbol over time).

For every month start the trailing 6 months BEFORE that month (no look-ahead) give each stock's average daily traded value and trading days.
A stock is eligible when its liquidity rank is within the top 500 and it has at least 100 trading days in that window.
Usage: python arch_build_universe.py
"""
import arch_common as c

conn = c.connect()
with conn.cursor() as cur:
    cur.execute("truncate arch.universe_monthly")
    cur.execute("""
with m as (select symbol, date_trunc('month', trade_date)::date mth, sum(traded_value) tv, count(*) n
           from arch.adjusted_daily_bars where traded_value is not null group by 1, 2),
t as (select symbol, mth, sum(tv) over w tv6, sum(n) over w n6 from m window w as (partition by symbol order by mth rows between 6 preceding and 1 preceding)),
r as (select symbol, mth, tv6 / n6 avg_tv, n6, rank() over (partition by mth order by tv6 / n6 desc) rk from t where n6 is not null and n6 > 0)
insert into arch.universe_monthly (month_start, symbol, liquidity_rank, avg_traded_value, eligible, reason)
select mth, symbol, rk, avg_tv, (rk <= 500 and n6 >= 100),
       case when n6 < 100 then 'less than 100 trading days in the trailing 6 months' when rk > 500 then 'liquidity rank above 500' else null end
from r""")
    c.log("universe rows: %d" % cur.rowcount)
    cur.execute("truncate arch.symbol_history")
    cur.execute("""insert into arch.symbol_history (isin, symbol, first_seen, last_seen)
                   select isin, symbol, min(trade_date), max(trade_date) from arch.nse_daily_bars where isin is not null group by 1, 2""")
    c.log("symbol_history rows: %d" % cur.rowcount)
    cur.execute("select isin, count(*) from arch.symbol_history group by 1 having count(*) > 1")
    c.log("ISINs with more than one symbol (renames): %d" % len(cur.fetchall()))
conn.commit()
