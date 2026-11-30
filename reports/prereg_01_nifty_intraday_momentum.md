# Pre-registered rules: NIFTYBEES intraday momentum (written 2026-11-23 before any result was computed)

Idea (Gao, Han, Li, Zhou 2018): the return from the previous close to 30 minutes after the open predicts the return of the last half-hour.

Data: NIFTYBEES one-minute candles (and NIFTY index candles as a cross-check), 2026-06-15 to 2026-11-20 (110 full sessions). Read-only.

Signal: r_first = price at 09:45 (close of the 09:44 candle) divided by the previous session's last close (close of the 15:29 candle) minus 1.

Primary test (the only one that counts as the headline):
- Direction: long if r_first > 0, short if r_first < 0 (MIS short), skip if exactly 0.
- Entry: close of the 14:59 candle (price at 15:00). Exit: close of the 15:19 candle (price at 15:20), because broker MIS auto square-off starts around 15:15 to 15:20 and the app's own hard close is 14:55.
- Measure: gross and net return per trade in basis points of price, with round-trip charges 3.6 bps (1.8 bps per side, the same rate used for the FCHB replay) plus extra slippage per side of 0, 1 and 2 bps (NIFTYBEES is a very liquid ETF with a tight spread).
- Statistics: mean net bps, hit rate, t-statistic, bootstrap 95% interval, sign-flip p-value, and the same numbers for a "always long" baseline in the same window (market drift).

Pre-registered variants (the only three, to limit multiple testing; a variant is only interesting if it also holds in both halves of the sample):
- V1 long-only: trade only when r_first > 0 (matches the app's long-only design).
- V2 volatile days: trade only when |r_first| >= 0.30%.
- V3 full last half-hour: exit at the close of the 15:29 candle (reference for the literature; not executable under broker square-off).

Decision rule: call it promising only if the primary test has a positive mean net return at 1 bps extra slippage per side, a bootstrap interval whose lower bound is above zero or a p-value below 0.10, and a positive mean in both halves of the sample. With 110 trades, the smallest effect detectable at 80% power is about 0.27 times the standard deviation of the trade return; anything weaker cannot be told apart from noise, and the report must say so.

Not done: any parameter tuning (thresholds, entry/exit times) after seeing results.
