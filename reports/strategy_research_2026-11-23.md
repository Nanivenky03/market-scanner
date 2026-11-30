# Intraday strategy research: results (2026-11-23)

Rules were written before any result was computed: `prereg_01_nifty_intraday_momentum.md`, `prereg_02_stocks_in_play.md`. Scripts: `research_scripts/` (they read the prod DB read-only; paths inside point at the scratch folder used during the run). Data: one-minute candles 2026-06-15 to 2026-11-20 (reconciled, hindsight data), static current universe. Nothing was committed or deployed.

## 1. NIFTYBEES intraday momentum (first half-hour predicts the last 20 minutes)

109 usable sessions. Signal: previous close to 09:45. Trade: 15:00 to 15:20, long or short in the signal direction.

| Item | Result |
|---|---|
| Correlation of signal with the last-20-minute return | -0.13 (slight reversal, not significant alone) |
| Direction agreement | 46% |
| Gross mean per trade (no costs) | -1.3 bps (p = 0.24) |
| Net, round-trip cost 3.6 bps | -4.9 bps (p < 0.001) |
| Net with 1 / 2 bps extra slippage per side | -6.9 / -8.9 bps |
| V1 long-only, net at 3.6 bps | -1.7 bps (n = 55) |
| V2 |signal| >= 0.30%, net | -5.4 bps (n = 60) |
| V3 15:00 to 15:29, net | -5.8 bps |
| NIFTY index cross-check (64 usable sessions) | gross -3.6 bps, net -7.2 bps; same conclusion |

Why it cannot work for a retail account: the last-20-minute move has a standard deviation of only 11.5 bps. Even if the published effect (correlation about 0.14) held in India, the expected gross edge would be about 1.3 bps per trade, below the 3.6 bps round-trip cost of an intraday ETF trade (STT alone is 2.5 bps). Our correlation differs from the published one by about 2.8 standard errors, so this sample is also inconsistent with a US-sized effect, but the cost argument does not depend on the sample. Verdict: not promising, and unlikely to become so.

## 2. Stocks-in-Play opening breakout

96 tradable sessions (Jul 3 to Nov 20; the first 14 sessions are needed for the relative-volume baseline), 13,133 eligible stock-days. Top 5 per day by relative opening volume, direction of the first 5-minute candle, entry at 09:20, stop 10% of ATR14, exit 15:15 or stop. Tested at the daily-portfolio level because trades on one day are correlated.

| Item | Result |
|---|---|
| Primary gross, before costs and slippage | +8.2 bps per trade (day mean) |
| Primary net, cost 3.6 bps, no extra slippage | +4.6 bps, interval -7.4 to +18.3, p = 0.50 |
| Primary net, 3 bps extra slippage per side | -1.4 bps, interval -13.4 to +12.2, p = 0.84 (half 1 -5.5, half 2 +2.8) |
| Primary net, 6 bps extra slippage per side | -7.4 bps |
| Hit rate / stopped out | 11 to 12% win, 88% stopped out |
| V1 long only (3 bps) | -12.8 bps, p = 0.058 (both halves negative) |
| Short only (3 bps) | +11.9 bps, interval -8.5 to +34.7, p = 0.30 |
| V2 top 10 (3 bps) | +0.1 bps |
| V3 stop at the opposite end of the first candle (3 bps) | -11.7 bps |
| Control (random eligible stocks outside the top 10, 3 bps) | -6.0 bps, p = 0.057 |
| Primary minus control, per day | +4.6 bps, interval -8.9 to +19.3 |

Verdict: not promising. At realistic slippage the primary is negative, no interval excludes zero, the ranking does not add a detectable edge over the control, and the long side loses in both halves. The short side is positive but not significant, and the window (Jun to Nov) includes a falling market, so I would not read it as an edge.

Caveats that matter: (1) a stop only 10% of ATR away (about 0.1 to 0.3% of price) is hit on 88% of trades, usually within minutes; one-minute candles cannot resolve fills that close, and real stop slippage would be larger than modelled, so the realistic result is worse than shown; (2) day-level power is low (the interval half-width is about 12 bps), so effects below roughly 15 to 20 bps per day cannot be detected; (3) hindsight data, survivorship, five months in one market phase.

## 3. Combined reading

Neither tested intraday strategy shows an edge that survives realistic costs and slippage in this data. Together with the FCHB result (88 trades, -Rs 1,346 net) this points at the same thing: at this account size and cost structure, simple candle-based intraday directional strategies on Indian equities do not clear the cost hurdle, at least in these five months. The data is too short to prove an edge is absent, but there is also no evidence of one.

## 4. Suggested next steps (not started)

1. Gap study with the same pre-registered process (cheap; same data).
2. Extend the intraday history before testing anything else: at least 1 to 2 years of one-minute data for NIFTYBEES and the 100 most liquid stocks (needs the Angel One historical pull; it writes to the prod DB or a copy, so it needs your approval). Every intraday test is currently limited to about 100 sessions.
3. Build the daily/weekly momentum research (years of daily bars; fast to test; the strongest published evidence).
