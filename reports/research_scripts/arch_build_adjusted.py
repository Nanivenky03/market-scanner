"""Rebuild arch.adjusted_daily_bars from arch.nse_daily_bars and the APPLIED factors in arch.adjustment_factors.

For each symbol and day one bar is kept (series priority EQ, BE, BZ, SM, ST). Prices before an ex-date are multiplied by the cumulative
factor of all later ex-dates; volume is divided by it (a 1:5 split makes old volume 5x larger). Raw data is never touched, so this can be
rerun at any time after the factors change.
Usage: python arch_build_adjusted.py
"""
import collections
import math

import arch_common as c


def main():
    conn = c.connect()
    with conn.cursor() as cur:
        cur.execute("select symbol, ex_date, factor from arch.adjustment_factors where method='APPLIED' order by symbol, ex_date")
        events = collections.defaultdict(list)
        for sym, ex, f in cur.fetchall():
            events[sym].append((ex, f))
        cur.execute("drop table if exists arch_seg")
        cur.execute("create temp table arch_seg (symbol text, valid_from date, valid_to date, cum double precision)")
        rows = []
        for sym, evs in events.items():
            evs.sort()
            # segment k covers dates [ex_k, ex_k+1); segment -1 covers everything before ex_0
            suffix = [1.0] * (len(evs) + 1)
            for i in range(len(evs) - 1, -1, -1):
                suffix[i] = suffix[i + 1] * evs[i][1]
            rows.append((sym, "0001-01-01", evs[0][0].isoformat(), suffix[0]))
            for k in range(len(evs)):
                end = evs[k + 1][0].isoformat() if k + 1 < len(evs) else "9999-12-31"
                rows.append((sym, evs[k][0].isoformat(), end, suffix[k + 1]))
        cur.executemany("insert into arch_seg values (%s,%s::date,%s::date,%s)", rows)
        cur.execute("truncate arch.adjusted_daily_bars")
        cur.execute("""
insert into arch.adjusted_daily_bars (symbol, series, trade_date, adj_open, adj_high, adj_low, adj_close, volume, traded_value, cum_factor)
select b.symbol, b.series, b.trade_date,
       b.open_price*coalesce(s.cum,1), b.high_price*coalesce(s.cum,1), b.low_price*coalesce(s.cum,1), b.close_price*coalesce(s.cum,1),
       round(b.volume/coalesce(s.cum,1))::bigint, b.traded_value, coalesce(s.cum,1)
from (select distinct on (symbol, trade_date) *
      from arch.nse_daily_bars
      order by symbol, trade_date, case series when 'EQ' then 1 when 'BE' then 2 when 'BZ' then 3 when 'SM' then 4 else 5 end) b
left join arch_seg s on s.symbol=b.symbol and b.trade_date >= s.valid_from and b.trade_date < s.valid_to""")
        inserted = cur.rowcount
        cur.execute("select count(*), count(distinct symbol), min(trade_date), max(trade_date) from arch.adjusted_daily_bars")
        c.log("adjusted rows inserted: %d  summary: %s" % (inserted, cur.fetchone()))
    conn.commit()


if __name__ == "__main__":
    main()
