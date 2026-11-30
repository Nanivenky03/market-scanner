"""Stocks-in-Play test, rules in reports/prereg_02_stocks_in_play.md. Read-only on the prod DB."""
import os, subprocess, sys
import numpy as np, pandas as pd

SP = r"C:\Users\venka\AppData\Local\Temp\claude\85955c99d2347513\eacbebf7-d28e-4d23-a35d-657200d18cec\scratchpad"
D = os.path.join(SP, "sip")
rng = np.random.default_rng(2026)

first5 = pd.read_csv(os.path.join(D, "first5.csv"), header=None,
                     names=["symbol", "date", "o5", "c5", "h5", "l5", "v5", "n5", "o920"])
daily = pd.read_csv(os.path.join(D, "daily.csv"), header=None, names=["symbol", "date", "h", "l", "c", "v"])

# ---- daily features (all known before the open) ----
daily = daily.sort_values(["symbol", "date"]).reset_index(drop=True)
g = daily.groupby("symbol", group_keys=False)
daily["prev_c"] = g["c"].shift(1)
tr = np.maximum(daily.h - daily.l, np.maximum((daily.h - daily.prev_c).abs(), (daily.l - daily.prev_c).abs()))
daily["tr"] = tr
daily["atr14"] = daily.groupby("symbol")["tr"].transform(lambda s: s.shift(1).rolling(14, min_periods=14).mean())
daily["turn"] = daily.v * daily.c
daily["turn20"] = daily.groupby("symbol")["turn"].transform(lambda s: s.shift(1).rolling(20, min_periods=15).mean())
feat = daily[["symbol", "date", "prev_c", "atr14", "turn20"]]

f5 = first5[first5.n5 == 5].copy().sort_values(["symbol", "date"])
f5["v5_avg14"] = f5.groupby("symbol")["v5"].transform(lambda s: s.shift(1).rolling(14, min_periods=14).mean())
f5["relvol"] = f5.v5 / f5.v5_avg14
x = f5.merge(feat, on=["symbol", "date"], how="inner")
x = x[(x.prev_c >= 100) & (x.turn20 >= 1e8) & (x.relvol >= 1.0) & x.atr14.notna() & x.o920.notna()].copy()
x["dir"] = np.sign(x.c5 - x.o5)
x = x[x.dir != 0].copy()
x["rank"] = x.groupby("date")["relvol"].rank(ascending=False, method="first")
print("tradable days:", x.date.nunique(), "| eligible stock-days:", len(x))

top10 = x[x["rank"] <= 10].copy()
rest = x[x["rank"] > 10]
ctrl = pd.concat([d.sample(n=min(10, len(d)), random_state=int(rng.integers(1e9))) for _, d in rest.groupby("date")]) if len(rest) else rest
top10["grp"] = "top"; ctrl = ctrl.copy(); ctrl["grp"] = "ctrl"
sel = pd.concat([top10, ctrl], ignore_index=True)
print("pairs to simulate:", len(sel), "(top10", len(top10), "| control", len(ctrl), ")")

# ---- fetch one-minute paths 09:20..15:14 for the selected stock-days ----
vals = ",".join(f"('{r.symbol}','{r.date}')" for r in sel.itertuples())
sql = ("select m.symbol, m.candle_time, m.open_price, m.high_price, m.low_price, m.close_price from market_candles m "
       "where m.timeframe='ONE_MINUTE' and (m.symbol, substr(m.candle_time,1,10)) in (" + vals + ") "
       "and substr(m.candle_time,12,5) between '09:20' and '15:14' order by m.symbol, m.candle_time;")
sqlf = os.path.join(D, "paths.sql"); open(sqlf, "w").write(sql)
outf = os.path.join(D, "paths.csv")
subprocess.run(["bash", os.path.join(SP, "run_csv.sh"), sqlf.replace("\\", "/"), outf.replace("\\", "/")], check=True)
paths = pd.read_csv(outf, header=None, names=["symbol", "t", "o", "h", "l", "c"])
paths["date"] = paths.t.str[:10]
bad = paths[(paths.h > 1e6) | (paths.l < 0.5)]
print("path candles:", len(paths), "| corrupt candles in paths:", len(bad))
pg = {k: v.sort_values("t") for k, v in paths.groupby(["symbol", "date"])}

COST_BASE = 3.6

def simulate(row, stop_mode):
    p = pg.get((row.symbol, row.date))
    if p is None or len(p) < 300:
        return None
    d = row.dir; entry = row.o920
    if stop_mode == "atr":
        stop = entry - d * 0.1 * row.atr14
    else:  # opposite end of first candle
        stop = row.l5 if d > 0 else row.h5
    if (d > 0 and stop >= entry) or (d < 0 and stop <= entry):
        return None
    o, h, l, c = p.o.values, p.h.values, p.l.values, p.c.values
    for i in range(len(p)):
        if d > 0:
            if o[i] <= stop and i > 0:
                return d * (o[i] / entry - 1) * 1e4, True
            if l[i] <= stop:
                return d * (stop / entry - 1) * 1e4, True
        else:
            if o[i] >= stop and i > 0:
                return d * (o[i] / entry - 1) * 1e4, True
            if h[i] >= stop:
                return d * (stop / entry - 1) * 1e4, True
    return d * (c[-1] / entry - 1) * 1e4, False

def build(sub, stop_mode):
    rows = []
    for r in sub.itertuples():
        res = simulate(r, stop_mode)
        if res is not None:
            rows.append(dict(symbol=r.symbol, date=r.date, dir=r.dir, rank=r.rank, grp=r.grp, gross=res[0], stopped=res[1]))
    return pd.DataFrame(rows)

def day_stats(df, col, label):
    dd = df.groupby("date")[col].mean()
    n = len(dd); m = dd.mean(); sd = dd.std(ddof=1)
    boots = rng.choice(dd.values, size=(20000, n), replace=True).mean(axis=1)
    lo, hi = np.percentile(boots, [2.5, 97.5])
    flips = rng.choice([-1, 1], size=(20000, n)); p = float((np.abs((flips * dd.values).mean(axis=1)) >= abs(m)).mean())
    h = n // 2
    return (f"{label}: days={n} trades={len(df)} dayMean={m:+.1f}bps CI95=[{lo:+.1f},{hi:+.1f}] p={p:.3f} "
            f"| trade mean={df[col].mean():+.1f} hit={100*(df[col]>0).mean():.0f}% stopped={100*df.stopped.mean():.0f}% "
            f"| half1={dd.iloc[:h].mean():+.1f} half2={dd.iloc[h:].mean():+.1f}")

def report(name, base_df):
    print("\n" + "=" * 110); print(name)
    for slip in (0.0, 3.0, 6.0):
        cost = COST_BASE + 2 * slip
        df = base_df.copy(); df["net"] = df.gross - cost
        print(f"-- extra slippage {slip} bps/side (round trip cost {cost:.1f})")
        top5 = df[(df.grp == "top") & (df["rank"] <= 5)]
        print("  " + day_stats(top5, "net", "PRIMARY top5 both dirs"))
        if slip == 3.0:
            print("  " + day_stats(top5[top5.dir > 0], "net", "   long only (V1)"))
            print("  " + day_stats(top5[top5.dir < 0], "net", "   short only"))
            top10 = df[df.grp == "top"]
            print("  " + day_stats(top10, "net", "V2 top10"))
            ctrl = df[df.grp == "ctrl"]
            print("  " + day_stats(ctrl, "net", "CONTROL random eligible outside top10"))
            a = top5.groupby("date").net.mean(); b = ctrl.groupby("date").net.mean()
            both = pd.concat([a, b], axis=1, keys=["a", "b"]).dropna(); diff = (both.a - both.b)
            boots = rng.choice(diff.values, size=(20000, len(diff)), replace=True).mean(axis=1)
            print(f"   primary minus control (per day): mean={diff.mean():+.1f}bps CI95=[{np.percentile(boots,2.5):+.1f},{np.percentile(boots,97.5):+.1f}] days={len(diff)}")
        if slip == 0.0:
            print("  gross (no costs, no slippage) primary top5: day mean %+.1f bps" % top5.groupby("date").gross.mean().mean())

atr_df = build(sel, "atr")
report("PRIMARY: stop = 10% of ATR14", atr_df)
fc_df = build(sel, "fc")
print("\n(V3) stop at the opposite end of the first candle:")
for slip in (3.0,):
    cost = COST_BASE + 2 * slip
    df = fc_df.copy(); df["net"] = df.gross - cost
    top5 = df[(df.grp == "top") & (df["rank"] <= 5)]
    print("  " + day_stats(top5, "net", "V3 top5 both dirs @3bps"))
atr_df.to_csv(os.path.join(D, "sip_trades_atr.csv"), index=False)
