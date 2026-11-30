"""Run the pre-registered NIFTYBEES intraday-momentum test (reports/prereg_01_nifty_intraday_momentum.md)."""
import subprocess, io, sys
import numpy as np, pandas as pd

def load(symbol):
    sql = (f"select candle_time, close_price from market_candles where symbol='{symbol}' and timeframe='ONE_MINUTE' "
           f"and candle_time >= '2026-06-15' and candle_time < '2026-11-21' and candle_time not like '%T09:0%' order by candle_time")
    # use COPY-like output via -A -t -F, for parsing
    out = subprocess.run(["bash", "/tmp/q.sh", sql], capture_output=True, text=True).stdout.splitlines()
    rows = [l.split("|") for l in out if "|" in l and l.split("|")[0].strip()[:2] == "20"]
    df = pd.DataFrame(rows, columns=["t", "c"]).assign(t=lambda d: d.t.str.strip(), c=lambda d: d.c.astype(float))
    df["date"] = df.t.str[:10]; df["hm"] = df.t.str[11:16]
    return df

def daily_table(symbol):
    df = load(symbol)
    g = df.groupby("date")
    cl = g.apply(lambda x: pd.Series({
        "prev_close_src": x.loc[x.hm == "15:29", "c"].iloc[0] if (x.hm == "15:29").any() else np.nan,
        "p0945": x.loc[x.hm == "09:44", "c"].iloc[0] if (x.hm == "09:44").any() else np.nan,
        "p1500": x.loc[x.hm == "14:59", "c"].iloc[0] if (x.hm == "14:59").any() else np.nan,
        "p1520": x.loc[x.hm == "15:19", "c"].iloc[0] if (x.hm == "15:19").any() else np.nan,
        "p1530": x.loc[x.hm == "15:29", "c"].iloc[0] if (x.hm == "15:29").any() else np.nan,
    }), include_groups=False).reset_index()
    cl["prev_close"] = cl["prev_close_src"].shift(1)
    cl = cl.dropna(subset=["prev_close", "p0945", "p1500", "p1520", "p1530"]).reset_index(drop=True)
    cl["r_first"] = cl.p0945 / cl.prev_close - 1
    cl["last20"] = cl.p1520 / cl.p1500 - 1
    cl["last30"] = cl.p1530 / cl.p1500 - 1
    return cl

rng = np.random.default_rng(7)

def stats(x, label):
    x = np.asarray(x, float); n = len(x)
    if n < 3:
        return f"{label}: n={n}"
    m = x.mean(); sd = x.std(ddof=1); t = m / (sd / np.sqrt(n))
    boots = rng.choice(x, size=(20000, n), replace=True).mean(axis=1)
    lo, hi = np.percentile(boots, [2.5, 97.5])
    flips = rng.choice([-1, 1], size=(20000, n)); p = float((np.abs((flips * x).mean(axis=1)) >= abs(m)).mean())
    return f"{label}: n={n} mean={m:+.2f}bps hit={100*(x>0).mean():.0f}% t={t:+.2f} CI95=[{lo:+.2f},{hi:+.2f}] p={p:.3f}"

def run(symbol):
    d = daily_table(symbol)
    print("=" * 100); print(symbol, "sessions usable:", len(d), d.date.min(), "->", d.date.max())
    d["dir"] = np.sign(d.r_first)
    print("corr(r_first, last-20min return):", round(d.r_first.corr(d.last20), 3), "| corr with last-30min:", round(d.r_first.corr(d.last30), 3))
    print("direction agreement (sign r_first == sign last20): %.0f%%" % (100 * ((np.sign(d.last20) == d.dir)[d.last20 != 0]).mean()))
    base_cost = 3.6
    for slip in (0.0, 1.0, 2.0):
        cost = base_cost + 2 * slip
        print(f"\n-- extra slippage {slip} bps per side (total round-trip cost {cost:.1f} bps)")
        prim = d[d.dir != 0]
        ret = (prim.dir * prim.last20 * 1e4) - cost
        print(stats(ret, "PRIMARY long/short 15:00-15:20 net"))
        print(stats(prim.dir * prim.last20 * 1e4, "PRIMARY gross (no costs)") if slip == 0 else "", end="" if slip == 0 else "")
        if slip == 0: print()
        h = len(prim) // 2
        print("   first half mean net %+.2f | second half mean net %+.2f" % (ret.iloc[:h].mean(), ret.iloc[h:].mean()))
        base = d.last20 * 1e4 - cost
        print(stats(base, "BASELINE always-long 15:00-15:20 net"))
        v1 = d[d.dir > 0]; print(stats(v1.last20 * 1e4 - cost, "V1 long-only (r_first>0) net"))
        v2 = d[d.r_first.abs() >= 0.003]; print(stats(v2.dir * v2.last20 * 1e4 - cost, "V2 |r_first|>=0.30% net"))
        v3 = d[d.dir != 0]; print(stats(v3.dir * v3.last30 * 1e4 - cost, "V3 full last half-hour 15:00-15:29 net"))
    return d

if __name__ == "__main__":
    for s in ("NIFTYBEES", "NIFTY"):
        run(s)
