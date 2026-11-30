"""Two checks on the BASE trades:
 (c) entry realism: where would a market order placed right after the signal 5M candle closes have filled
     (open / high / low of the next 1M candle) versus the replay's fill (signal close)?
 (d) Rule 5A: for each 5A exit, was the TRUE 5M close (the bar that just finished) above the first candle high?
"""
import subprocess, datetime as dt
import numpy as np, pandas as pd
import analyze

def q(sql):
    out = subprocess.run(["bash", "/tmp/q.sh", sql], capture_output=True, text=True).stdout.splitlines()
    rows = []
    for l in out:
        if "|" in l:
            rows.append([x.strip() for x in l.split("|")])
    return rows[1:] if rows and not rows[0][0][:2].isdigit() else rows

def candle(symbol, ts, tf="ONE_MINUTE"):
    r = q(f"select open_price, high_price, low_price, close_price from market_candles where symbol='{symbol}' and timeframe='{tf}' and candle_time='{ts}'")
    return [float(x) for x in r[0]] if r else None

b = analyze.load("BASE", segs=("full",))
b["entry"] = pd.to_datetime(b["entryTime"])
rows = []
for r in b.itertuples():
    nxt = (r.entry + dt.timedelta(minutes=5)).strftime("%Y-%m-%dT%H:%M")
    c = candle(r.symbol, nxt)
    if not c:
        continue
    o, h, l, cl = c
    rows.append(dict(symbol=r.symbol, date=str(r.date)[:10], entry=r.entryPrice, nextOpen=o, nextHigh=h, nextLow=l,
                     risk=r.riskPerShare, qty=r.qty))
e = pd.DataFrame(rows)
e["openSlipBps"] = (e.nextOpen / e.entry - 1) * 1e4
e["highSlipBps"] = (e.nextHigh / e.entry - 1) * 1e4
e["slipRs"] = (e.nextOpen - e.entry) * e.qty
e["slipR"] = (e.nextOpen - e.entry) / e.risk
print("trades checked:", len(e))
print("next-minute OPEN vs replay fill (bps): mean %.1f  median %.1f  p25 %.1f  p75 %.1f  worst %.1f  best %.1f" % (
    e.openSlipBps.mean(), e.openSlipBps.median(), e.openSlipBps.quantile(.25), e.openSlipBps.quantile(.75), e.openSlipBps.max(), e.openSlipBps.min()))
print("share where the next open is ABOVE the replay fill (worse for a buyer): %.0f%%" % (100 * (e.nextOpen > e.entry).mean()))
print("total Rs cost if filled at the next-minute open instead: %.0f  (avg %.2f R per trade)" % (-e.slipRs.sum(), -e.slipR.mean()))
print("next-minute HIGH vs fill (bps), mean %.1f" % e.highSlipBps.mean())

# (d) rule 5A audit
a = b[b.exitReason == "FAILED_BREAKOUT_EXIT"].copy()
print("\n5A exits:", len(a))
res = []
for r in a.itertuples():
    ex = pd.to_datetime(r.exitTime)               # minute where it fired (:00/:05 boundary minute)
    prev5_start = (ex - dt.timedelta(minutes=6)).strftime("%Y-%m-%dT%H:%M")
    c5 = candle(r.symbol, prev5_start, "FIVE_MINUTE")
    c1 = candle(r.symbol, (ex - dt.timedelta(minutes=1)).strftime("%Y-%m-%dT%H:%M"))
    if c5 and c1:
        res.append(dict(symbol=r.symbol, date=str(r.date)[:10], exit=r.exitTime, fch=r.firstCandleHigh,
                        prev5Close=c5[3], oneMinClose=c1[3], exitPrice=r.exitPrice, net=r.net))
x = pd.DataFrame(res)
x["prev5_above_fch"] = x.prev5Close > x.fch
print(x.to_string(index=False))
print("\n5A fired although the 5M bar that just closed was ABOVE the first candle high: %d of %d" % (x.prev5_above_fch.sum(), len(x)))
