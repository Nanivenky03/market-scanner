# Kotak MIS margin reference (single source for prod, paper, live and replay)

Built 2026-11-23. Data file: `reports/kotak_mis_margin_reference_2026-11-23.csv` (columns: symbol, exchange, multiple, margin_mis, margin_nrml, multiplier_factor, kotak_scrip, match).

## Source
- Kotak Neo public "margin requirement, MIS cash" tables: `https://www.kotakneo.com/margin-requirement/mis-cash/` (pages 1 to 55, about 30 scrips per page; no login needed; `kotaksecurities.com/margin-requirement/mis-cash` redirects there). Fetched politely (one page every 2 seconds). 1,624 scrip rows.
- NSE equity master `https://nsearchives.nseindia.com/content/equities/EQUITY_L.csv` (company name to symbol), because the Kotak tables show company names, not symbols.
- No login to the owner's Kotak account was used. The table gives instrument-level multipliers only; account-specific numbers (own margin, collateral) are not in it.

## What the table says
- Each scrip has "Margin reqd in MIS" (for example 20%) and the equivalent multiple (5x for 20%, 4x for 25%, 2x for 50%, 1x for 100%, meaning no leverage).
- Coverage of our 499 active stocks: 491 mapped (473 exact name match, 15 name match after removing the logo letters Kotak prints before the name, 3 by alias for renamed companies: LODHA, JINDALSTEL, MAPMYINDIA/ASTERDM style renames, to be eyeballed once).
- Multiples among the 491: 470 at 5x, 3x/4x/2x for a few, and 12 at 1x (no leverage). Stocks below 5x: ABDL 1, AEGISLOG 1, AEGISVOPAK 1, BAJAJHFL 1, EMCURE 1, EMMVEE 1, HEGAM 3, ICICIAMC 1, IGIL 1, ITI 4, KIRLOSENG 4, LGEINDIA 1, OLAELEC 2, PFOCUS 3, POLICYBZR 2, TATACAP 1, THELEELA 1, TRAVELFOOD 1, TTML 2, WHIRLPOOL 4, YESBANK 2.
- Not in Kotak's list (8): AFFLE, CEMPRO, CPPLUS, GALLANTT, ICICIPRULI, LTM, PCBL, PWL.

## Rule for every consumer (prod paper, live, replay)
1. Position size uses the stock's multiple from this reference instead of a fixed 5x (`RiskEngine.INTRADAY_LEVERAGE_FACTOR` becomes the fallback only).
2. A stock missing from the reference gets 1x (no leverage) until it is added; this is conservative and avoids orders the broker would reject. An alert is raised when an active stock is missing.
3. The same data feeds all four consumers; the replay reads the same file or table, so paper, live and replay cannot disagree.

## Storage plan (agreed direction, implemented later)
A table `broker_margin_reference` (symbol, exchange, mis_multiple, mis_margin_pct, source, as_of_date), loaded from the CSV by a refresh script. The owner suggested a column in the instrument master or stock universe; a separate table with an as-of date is preferred because margins change over time and the replay needs the value as of each date. Until the table exists, the CSV is the single reference.

## Maintenance and caveats
- Refresh weekly and whenever Kotak announces changes; keep dated copies so the replay can use the value in force on each date.
- These are published tables. Kotak can change margins intraday for volatility, and some scrips carry a maximum exposure; neither is captured here.
- The mapping is by company name, so a renamed company can be missed or mis-mapped; the 3 alias rows and the 8 uncovered stocks should be checked by hand.
- Kotak's Neo trade API may expose a margin check, but I found no documentation of it; if the owner confirms one exists, it can be used to cross-check this table.
