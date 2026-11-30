# Pre-registered rules: Stocks-in-Play opening breakout (written 2026-11-23 before any result was computed)

Idea (Zarattini, Barbon, Aziz 2024): trade only the stocks with unusually high opening volume, in the direction of the first 5-minute candle, with a tight stop and an end-of-day exit.

Data (read-only): one-minute candles for all active stocks, 2026-06-15 to 2026-11-20; daily bars from stock_prices. Candles with absurd values (high > 1,000,000, low < 0.5, volume < 0 or > 100,000,000) invalidate that stock-day.

Universe per day: previous close >= Rs 100 and 20-day average daily turnover (volume x close) >= Rs 10 crore.

Ranking: RelVol = volume of the first five minutes (09:15 to 09:19) divided by the average first-five-minute volume of the previous 14 sessions. Eligible if RelVol >= 1.0. Take the top N = 5 per day (fewer if fewer qualify).

Direction: first candle (09:15 open to 09:19 close) up -> long; down -> short (MIS); flat -> skip.

Entry: open of the 09:20 one-minute candle (price at 09:20), plus extra slippage per side of 0, 3 and 6 bps; round-trip charges 3.6 bps (the rate used for the FCHB replay).

Stop (primary): 10% of the 14-day average true range (daily bars, simple average) from the entry price, as in the paper. Checked on every one-minute candle after entry, adverse side first; if a candle opens beyond the stop the fill is at that open.

Exit: stop, otherwise the close of the 15:14 candle (price at 15:15, ahead of broker square-off).

Measures: mean net return per trade in basis points of notional, hit rate, share of trades stopped out, long and short separately. Because trades on the same day are correlated through the market, the main test is on daily portfolio returns (equal-weight average of that day's trades) with a day-level bootstrap and sign-flip test; the trade-level numbers are shown for reference.

Pre-registered variants (the only three): V1 long only; V2 top 10 instead of top 5; V3 stop at the opposite end of the first candle instead of 10% ATR.

Control: for each day, 10 random eligible stocks (RelVol >= 1.0) outside the top 10, same direction rule, same stop and exit, to check whether the ranking adds anything beyond the direction rule.

Decision rule: promising only if, at 3 bps extra slippage per side, the primary daily mean is positive with a bootstrap interval above zero or p < 0.10, both halves of the sample are positive, and the primary beats the control. Otherwise not promising.

Not done: any tuning of N, thresholds or times after seeing results.

Known limitations: hindsight (reconciled) candles; static current universe (survivorship); five months in one market phase; about 95 tradable sessions because the first 14 sessions are needed for the RelVol baseline.
