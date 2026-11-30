"""Compare our adjusted close (arch.adjusted_daily_bars) with Angel One's adjusted close (arch.angel_daily_bars).

Both series end at today's price scale, so the ratio ours/Angel should be 1.000 on every day. A step in the ratio marks a missing, wrong or
extra adjustment; the date of the step is the suspect ex-date. Writes D:\\projects\\research-data\\angel_compare.csv and prints a summary.
"""
import csv
import os

import arch_common as c

TOL = 0.005       # 0.5 percent: price rounding and the rare close definition difference
STEP = 0.03       # a jump of 3 percent in the ratio between consecutive days is treated as an adjustment step


def main():
    conn = c.connect()
    with conn.cursor() as cur:
        cur.execute("""
select a.symbol, a.trade_date, o.adj_close / a.close_price as ratio
from arch.angel_daily_bars a join arch.adjusted_daily_bars o on o.symbol=a.symbol and o.trade_date=a.trade_date
where a.close_price > 0 order by a.symbol, a.trade_date""")
        by = {}
        for sym, d, r in cur.fetchall():
            by.setdefault(sym, []).append((d, r))
        cur.execute("select symbol, count(*) from arch.angel_daily_bars group by 1")
        angel_n = dict(cur.fetchall())
    out = []
    ok = bad = 0
    for sym, pts in by.items():
        n = len(pts)
        off = [(d, r) for d, r in pts if abs(r - 1) > TOL]
        steps = []
        for (d0, r0), (d1, r1) in zip(pts, pts[1:]):
            if r0 > 0 and abs(r1 / r0 - 1) > STEP:
                steps.append((d1, round(r0, 3), round(r1, 3)))
        share = len(off) / n
        status = "OK" if share <= 0.01 else "DIFF"
        if status == "OK":
            ok += 1
        else:
            bad += 1
        out.append((sym, n, angel_n.get(sym), round(share * 100, 2), status, "; ".join("%s %s->%s" % s for s in steps[:6])))
    out.sort(key=lambda r: -r[3])
    path = os.path.join(c.DATA_DIR, "angel_compare.csv")
    with open(path, "w", newline="", encoding="utf-8") as fh:
        w = csv.writer(fh)
        w.writerow(["symbol", "overlap_days", "angel_days", "pct_days_off", "status", "ratio_steps"])
        w.writerows(out)
    c.log("compared %d symbols: OK=%d DIFF=%d (OK = at most 1%% of days off by more than 0.5%%)" % (len(by), ok, bad))
    for r in out[:15]:
        c.log("  %s days=%s off=%s%% %s" % (r[0], r[1], r[3], r[5][:150]))
    c.log("full list: " + path)


if __name__ == "__main__":
    main()
