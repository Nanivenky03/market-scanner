# Mithron: Replay Results, System Review and Pre-market Watch

Prepared overnight 2026-11-22 to 2026-11-23. Nothing in this report was committed or deployed to prod after release v2.6.4 (deployed 2026-11-22 18:00). All replay and analysis code is local and uncommitted (listed in section 11).

---

## 1. Executive summary

1. **The backfill is complete.** 110 sessions (2026-06-15 to 2026-11-20) of 1M candles for 499 stocks plus 30 index and benchmark series (including NIFTYBEES); daily bars for 121 dates x 529 symbols; derived 5M/15M candles, daily contexts and volume baselines through the production code. 90 sessions (Jul 14 to Nov 20) have a full 20-day volume baseline and are replayable. One symbol-day is missing: HEGAM 2026-09-07 (a malformed Angel One row).
2. **FCHB shows no detectable edge on this data.** Over 90 sessions the unchanged strategy took 88 trades: net **-Rs 1,346** after Rs 1,034 charges, average **-0.021R** (95% interval -0.13 to +0.09R), profit factor 0.91, win rate 46.6%. Gross before charges is -Rs 312. The sign-flip test gives p = 0.71.
3. **This sample cannot resolve realistic edges.** The strategy trades about once per session. With 88 trades the smallest edge detectable at 80% power is about +/-0.16R; detecting a true +0.10R edge needs about 230 trades, i.e. about 230 sessions of history. The question "does FCHB have an edge" cannot be answered from months of history at this trade frequency.
4. **No variant clearly fixes it.** Every scenario sits within a few hundred rupees of break-even and every confidence interval includes zero. The best (volume gate at 3.5x: +Rs 623, 28 trades; volume gate at 2.5x: +Rs 431, 72 trades) are small-sample hints, not findings.
5. **Rule 5A costs money on the full sample** (about Rs 1,200): 18 trades exit at an average -0.57R; the same trades without 5A would recover to the 14:45 wind-down in 12 of 18 cases. Rule 5B never fires. Tick order inside a bar and the wind-down rule do not matter here.
6. **The market regime decides the outcome.** Up days (Nifty +0.4% or more) +Rs 884; flat days -Rs 1,517; down days -Rs 713. The Nifty filter alone rejects 46% of all entry decisions.
7. **The most important bug found:** every backfilled session before 2026-09-30 had daily contexts with no previous-day facts, so the production logic flagged 100% of stocks "skip today" and the strategy could not trade at all. Root cause: `stock_universe.active_from` = 2026-09-29 for every stock, and the context code ignores daily bars older than that. The replay rebuilds those contexts in memory through the production service. This also means any future backfilled history is unusable until it is fixed in production.
8. **Production risks to fix soon:** unauthenticated admin API on 0.0.0.0 (a request for `/.env` was seen), uncapped JVM heap (2.6 GB after the backfill), a retention purge that will load hundreds of thousands of entities into memory once the 150-session limit is reached (about January 2027), and several smaller items (section 7).

---

## 2. What was done

| Item | Result |
|---|---|
| Releases | v2.6.0 (real volX, session retention, backfill, replay via live conductor) -> v2.6.1 (rate-limit retry, anchored range) -> v2.6.2 (1.1 s pacing) -> v2.6.3 (retry rounds) -> v2.6.4 (multi-day calls). All tested with `mvn clean test` (523 tests). |
| Backfill | 4,318 final-run calls; 13.1 M candles in the final run; total 1M rows now 21.8 M (15.3 M from the backfill); DB grew from 8 GB to 25 GB. |
| Daily bars | `stock_prices`: 2026-06-01 to 2026-11-20, 121 dates, 529 symbols each, none thin. |
| Derived data | 5M/15M candles, indicators, daily contexts and baselines through production code. 90 sessions with full baselines. |
| Failures | One: HEGAM 2026-09-07 (non-positive price in the first row). Left out as agreed, no parser change. |
| Midnight Angel One session | Expired once after midnight during the HEGAM re-pull; the backfill refreshed it automatically and continued. |

### Backfill timeline and root causes
- First two runs aborted at about 2,000 calls (55 minutes each). Angel One's historical endpoint tolerated only about 60 attempts per minute here (not the documented 180), and my retries of rejected calls consumed quota. Fixes: 1.1 s pacing, deferred retry queue with rounds and cool-downs, and multi-day calls.
- A restart without an explicit end date would have extended the range into the past (the default anchored on the earliest candle in the DB, which was by then a backfilled one). Fixed in v2.6.1.
- Multi-day calls (10 sessions per call) cut calls from about 41,000 to about 4,100 and were validated on the real API first (3,750 rows for 3 symbols x 10 sessions, 375 per session).
- Baselines were the slowest stage (3.8 to 15 minutes per session, serial), because the job reloads 20 sessions of candles per symbol.

---

## 3. How far the replay can be trusted

**Faithful to production:** the replay drives the real `LiveStrategyExecutionConductor`, `StockContextCache` (including volX from cumulative volume and the stored baseline), `MasterMarketFilterService`, `FchbStrategy`, the position handler, risk engine and order services. Only the clock, the candle source and persistence are replaced. Candles finalize in production order (1M, 5M, 15M per symbol; indices first).

**Not equal to what live saw:**
- Hindsight data: about 90% of the candles in the entry window on recent live days were rewritten by end-of-day reconciliation, and the backfilled data is the API's final data. Live decisions were taken on the websocket-built candles.
- Backfilled sessions have no 09:08 pre-open candle, so their gap uses the 09:15 open (live uses the 09:08 uncrossed price). Small effect on the 1.5% gap filter.
- The sessions before 2026-09-30 use contexts rebuilt in memory (see section 1, item 7), not the stored ones.
- Fills are signal-candle close plus a flat 1 tick of slippage; real slippage is unknown.
- The stock-to-sector mapping is today's, not point-in-time. The replay universe applies static selection filters (survivorship bias).
- Candidate order within a 5-minute boundary is alphabetical; intrabar tick order is an assumption (shown not to matter here).

---

## 4. Replay results (90 sessions, 2026-07-14 to 2026-11-20)

| Scenario | What changes | Trades | Win % | Net Rs | Charges Rs | Avg R | 95% interval | PF |
|---|---|---|---|---|---|---|---|---|
| **BASE** | unchanged strategy | 88 | 46.6 | -1,346 | 1,034 | -0.021 | -0.13 to +0.09 | 0.91 |
| FAV_FIRST | bar high before low | 88 | 46.6 | -1,346 | 1,034 | -0.021 | -0.13 to +0.09 | 0.91 |
| NO_5A | Rule 5A off | 88 | 50.0 | -127 | 1,035 | -0.003 | -0.12 to +0.11 | 0.99 |
| NO_5A_5B | Rules 5A and 5B off | 88 | 50.0 | -127 | 1,035 | -0.003 | -0.12 to +0.11 | 0.99 |
| COND_WINDDOWN | runners held to 14:55 (spec) | 88 | 46.6 | -1,354 | 1,034 | -0.021 | -0.13 to +0.09 | 0.91 |
| SECTOR_POS | sector index above its TWAP | 82 | 46.3 | -1,927 | 982 | -0.031 | -0.15 to +0.09 | 0.87 |
| SECTOR_0_15 | sector at least +0.15% above | 44 | 56.8 | -461 | 497 | -0.014 | -0.17 to +0.14 | 0.93 |
| SECTOR_BEATS_NIFTY | sector at least as strong as Nifty | 63 | 54.0 | +68 | 741 | +0.003 | -0.13 to +0.14 | 1.01 |
| SECTOR_POS_AND_BEATS | both | 63 | 54.0 | +68 | 741 | +0.003 | -0.13 to +0.14 | 1.01 |
| MIN_VOLX_2_5 | volX at least 2.5 | 72 | 47.2 | +431 | 794 | +0.007 | -0.10 to +0.12 | 1.04 |
| MIN_VOLX_3_5 | volX at least 3.5 | 28 | 53.6 | +623 | 304 | +0.030 | -0.17 to +0.22 | 1.14 |
| ENTRY_END_1000 | last entry candle starts 10:00 | 74 | 47.3 | -952 | 852 | -0.018 | -0.14 to +0.11 | 0.92 |
| MAX_2_OPEN | at most 2 open positions | 80 | 47.5 | -810 | 942 | -0.015 | -0.14 to +0.11 | 0.94 |
| GREEN_ONLY | no yellow gates | 0 | | | | | | every qualified setup has at least one yellow gate, so this filter admits nothing (structural, not a result) |

Not run for lack of time: ENTRY_END_0945 and MAX_1_OPEN.

### Reading the table
- **Rule 5A (exit when a 1M-sampled "5M" close is below the first-candle high with at least 0.5R drawdown)** is the largest single effect: its 18 exits lose Rs 7,566 (-0.57R average); the same 18 trades without it lose Rs 6,347 because 12 of 18 would have held to the 14:45 wind-down. Positive wind-down exits (+Rs 7,602 over 62 trades) offset almost exactly the 5A and stop losses. An earlier 28-trade slice suggested the opposite (5A helped by about Rs 270), which shows how unstable small samples are.
- **Rule 5B never changes an outcome** in this sample: switching it off as well as 5A gives exactly the same trades as switching off 5A alone, so it never fired. It reads the 1M candle VWAP and needs a drawdown of at least 0.5R; the reason it never triggers was not investigated.
- **Sector index filters:** requiring the sector to be above its own TWAP removes only 6 of 88 trades (almost all trades are already in strong sectors, because they require a bullish Nifty and a breakout). Requiring the sector to beat Nifty removes 25 trades and moves the result to break-even; the interval is -0.13 to +0.14R, so this is a hint to test on more data, not an edge.
- **Volume filters:** raising the volX threshold improves profit factor monotonically (0.91 to 1.04 to 1.14) while the trade count falls (88, 72, 28). Plausible, but the 28-trade result has an interval of -0.17 to +0.22R.
- **Concurrency:** BASE never holds more than 3 positions at once (16 sessions with one trade, 24 with two, 8 with three). Capping at 2 drops 8 trades and improves the net from -Rs 1,346 to -Rs 810, but that is the 8 dropped trades being net losers, not evidence that a cap is better; the interval still spans zero.
- **Tick order, conditional wind-down:** no practical effect.
- **Tick order check:** for all 13 trades that reached Target 1, the minute bar where it happened never touched the initial stop, so tick order inside a bar cannot change them.

---

## 5. Deep analysis of the BASE run

### Significance and power
- Mean R -0.021, standard deviation 0.54R, standard error 0.058R. Sign-flip permutation p = 0.71.
- Minimum detectable edge with 88 trades: about 0.16R. Trades needed to detect +0.20R: about 57; +0.10R: about 228; +0.05R: about 913 (at about one trade per session that is 58, 233 and 934 sessions).

### Costs and slippage
- Gross P&L -Rs 312; charges Rs 1,034 (Rs 11.8 per trade, 1.8 bps of notional per side). Average risk per trade Rs 740, average notional Rs 33,127.
- Extra slippage per side, applied to entry and exit: 0 bps -Rs 1,346; 2 bps -Rs 2,512; 5 bps -Rs 4,261; 10 bps -Rs 7,176; 20 bps -Rs 13,006. Any realistic slippage makes the strategy clearly negative, so paper results overstate live results.

### Concentration and drawdown
- Top trade +Rs 1,234; top three trades +Rs 3,211. Without the top three the net is -Rs 4,557. Top three days contribute +Rs 3,099; without the best day -Rs 2,789.
- Maximum drawdown Rs 3,772 (7.5% of Rs 50,000); longest losing streak 7 trades.

### Exits (BASE)
| Exit | Trades | Net Rs | Avg R |
|---|---|---|---|
| Rule 5A (FAILED_BREAKOUT_EXIT) | 18 | -7,566 | -0.57 |
| 14:45 wind-down | 62 | +7,602 | +0.16 |
| Stop loss (tick) | 6 | -241 | -0.05 |
| Stop loss (resting order) | 2 | -1,141 | -0.78 |
Only 13 of 88 trades (14.8%) reach Target 1. Average maximum favourable excursion is +0.46R and adverse excursion -0.39R: the 0.73R target is far for these trades.

### Where the strategy gets rejected (434,756 decisions, 134 qualified, 88 trades)
Nifty filter 46.5%; first candle not bullish 20.2%; skip-today 11.5%; close not above first-candle high 10.3%; volX 4.2%; candle shape 3.7%; gap over 1.5% 2.1%; extension 1.9%; opening turnover 1.7%. Nifty was above its TWAP at 09:35 on only 41 of 90 sessions; the Nifty filter blocked 90% or more of decisions on 14 sessions and none on 17.

### Regime
| Nifty open-to-close | Sessions | Trades | Net Rs | Win % |
|---|---|---|---|---|
| Up (> +0.4%) | 21 | 34 | +884 | 53 |
| Flat | 51 | 42 | -1,517 | 45 |
| Down (< -0.4%) | 18 | 12 | -713 | 33 |

### By month
Jul -Rs 2,104 (11 trades); Aug +1,251 (15); Sep -1,443 (17); Oct +342 (23); Nov +608 (22).

### Bucketed hints (small buckets, treat as noise unless confirmed)
- Entries before 10:00 are weaker than entries at 10:00 (-0.07R and -0.01R vs +0.10R; 10:15 entries -0.07R).
- Stop distance 1.0% to 1.5%: -0.39R (7 trades); 2% or more: +0.04R (62 trades).
- volX up to 2.0: -0.30R (10 trades); 2.5 to 3.5: +0.03R (45).
- One yellow gate: -0.18R (20); two yellow gates: +0.02R (68).

---

## 6. What the system review found

Severity: H fix soon, M should fix, L hygiene. All verified in code or data unless marked inferred.

| # | Sev | Finding | Suggested fix |
|---|---|---|---|
| F18 | H | `stock_universe.active_from` = 2026-09-29 for all stocks; the context builder drops all daily bars before it, so contexts of earlier sessions have no previous-day facts and every stock is "skip today". | Set `active_from` to the earliest history date (it is used only by this filter) or stop applying it to history lookups; rebuild contexts for Jun 15 to Sep 29. |
| F8 | H | Admin API unauthenticated on 0.0.0.0 (includes the SmartAPI proxy and the backfill controller). A `/.env` request hit prod on 2026-11-22 08:15. | Bind to 127.0.0.1 or firewall port 8090; add authentication. |
| F5 | H | Rules 5A/5B fire on the first 1M bar of each 5-minute block, not a completed 5M close; 5B reads the 1M VWAP; 5C never runs. Docs say 5M close. | Decide intended semantics, implement once, then replay both. The replay shows 5A currently costs about Rs 1,200. |
| F7 | H | Gate 8 never runs live (empty parameter map); Gate 7 uses an index TWAP presented as VWAP. | Feed real circuit limits or drop Gate 8; evaluate NIFTYBEES VWAP (now stored) for Gate 7. |
| F6 | H | Live wind-down at 14:45 is unconditional, spec holds protected runners to 14:55. Replay shows almost no effect. | Pick one, make the code and docs agree. |
| F1 | H (latent) | Retention purge uses derived deletes that load every row as an entity. Invisible today (nothing to delete); from about January 2027 each 07:00 purge loads roughly 200k to 300k candles into memory. | Replace with bulk `@Modifying @Query` deletes. |
| F9 | M | Prod JVM has no heap cap: 2.6 GB after the backfill (300 MB before) on a 15.7 GB machine shared with the IDE and Postgres. | Set -Xmx (about 1.5 GB) in `start-mithron-prod.ps1`. |
| F2 | M | Baseline job reloads 20 sessions of candles per symbol (158 s alone; 4 to 15 minutes per session during the backfill). | Set-based SQL or an incremental update (add the new day, drop the oldest). |
| F3 | M | `rebuildDerivedBuckets` runs about 200 queries per symbol-day although candles are in memory (caps derived data at about 160 symbol-days/minute). | Build buckets in memory. |
| F4 | M | Paper slippage is a flat 1 tick at every price (0.001% on Rs 4,900, 0.33% on Rs 15); order timestamps use the wall clock. | Price- and liquidity-aware slippage; use `TimeProvider`. |
| F10 | M | About 20 `catch (Exception ignored)` sites, several in trading-critical code. | Log and fail closed. |
| F11 | M | Charges calculator keeps one process-wide broker model although paper and live are separate settings. | Per-mode model. |
| F14 | M | Replay universe uses current `is_tradable`, a price band and a hard-coded symbol exclusion (survivorship bias). | Point-in-time liquidity rules. |
| F15 | M | Angel One historical endpoint tolerates about 60 attempts/minute, retries consume quota. | Single longer backoff for rate-limit responses; keep 1.1 s pacing. |
| F16 | M | DB 25 GB (market_candles 19 GB, baselines 3.8 GB); nightly dump grows (0.8 GB to 3+ GB). | Watch disk and dump time; consider a retention review. |
| F17 | M | Day volume vs the sum of 1M volume differs (median 0.999, mean 1.09, 40% of symbols over 2%). Cause unknown. | Investigate with API samples. |
| F19 | M | Backfilled sessions lack the 09:08 candle, so gap uses the 09:15 open. | Document or pull pre-open data. |
| F20 | M | The 1M parser rejects a whole response for one bad row (HEGAM). | Skip the row, log it. |
| F12, F13 | L | Log files and tests share names; dead scheduler/settings and a dead snapshot feed. | Clean up. |

### Operational lessons
- The earlier volX fallback hid that the live volume feed died around Oct 1; v2.6.0 removed the fallback (fail closed).
- A pre-market stage that processes zero symbols must not fail the pipeline (it blocks the websocket); v2.6.0 makes it log and alert instead.
- Backfilled history is only as good as the production derivation code; the `active_from` issue went undetected because the contexts looked complete.

---

## 7. Recommendations, in order

**Before relying on any new paper results**
1. Secure the admin API (F8) and cap the JVM heap (F9).
2. Fix `active_from` / context history (F18) so any future history is usable; rebuild Jun 15 to Sep 29.
3. Add a forward capture of the decision inputs live saw at each 5-minute decision (candles, volX inputs, Nifty and sector state) so live-seen vs API data can finally be measured.

**To learn whether FCHB has an edge**
4. Accept that the current sample cannot decide (about +/-0.16R minimum detectable edge). Either add more history (each extra month adds only about 20 trades) or widen the trade count (looser gates, more symbols, other strategies) before judging.
5. Test the leads found here on more data, with decision rules written before looking: volX threshold, sector strength versus Nifty, entry time, stop distance.
6. Fix the Rule 5A semantics before further tuning; today it is the largest single driver.
7. Replace the flat 1-tick slippage with a realistic model; any extra slippage of 2 to 5 bps per side erases the result.

**Efficiency and hygiene (in order of payoff)**
8. Bulk deletes for retention (F1), set-based baselines (F2), in-memory derived candles (F3), tolerant parser (F20).
9. Remove swallowed exceptions in trading paths (F10); per-mode charges model (F11); Gate 7/8 decisions (F7).

---

## 8. Prod pre-market watch (Monday 2026-11-23)

Checks ran every 10 to 30 minutes from 07:00. Prod (v2.6.4, PID 26528, unchanged since the Nov 22 18:03 deploy) was up throughout and I made no changes.

| Time | Observation |
|---|---|
| 07:01:34 | `trading-day-init` and `premarket-housekeeping` SUCCESS; housekeeping deleted 0 rows (retention not yet reached) |
| 08:00:08 | `premarket-catalog-sync` (2,858 records) and `premarket-universe-sync` (499 active, 499 tradable) SUCCESS; log line "Corrected required NIFTY instrument-master row" (the catalog row for NIFTY is rewritten every morning) |
| 08:06:31 | `premarket-morning-reference` SUCCESS: baselines for 498 symbols, 186,750 time-window rows (375 per symbol) |
| 08:56:32 | websocket connected, active universe subscribed (`premarket-live-start` SUCCESS, attempt 1) |
| 09:08 | first live candles stored (09:08 pre-open minute); contexts not yet built, as on previous days |
| 09:18 | 3,868 live 1M candles for 530 series; NIFTY, NIFTY BANK and NIFTYBEES (volume present) all ingesting; 530 daily contexts, 107 of 499 stocks skip-today (21%, vs 18% on Nov 20) |

Memory: free RAM 5.8 to 7.2 GB all morning; prod JVM 450 to 1,630 MB (it releases heap after GC, so the uncapped heap is not a problem today).

Entry window outcome (09:30 to 10:20): no signals and no paper positions. Nifty opened 25,937 and was about 1.2% lower by 10:28, so the Nifty filter would block nearly everything (it rejected 46% of all decisions in the replay). Live ingestion stayed current (41,417 one-minute candles for 530 series by 10:28); the gap detector queued and completed a few repairs for thin stocks (21STCENMGM, 3MINDIA, GODIGIT, SAPPHIRE), one job is in the dead-letter queue. No WARN or ERROR lines and no alerts all morning.

Issues seen (not fixed, per instruction):
1. **ICICIPRULI has no volume baseline and no daily context today** (the only active stock affected). It is also missing contexts on about 17 of 110 backfilled sessions. The baseline job loops over `daily_stock_context` rows, so a missing context means no baseline, so Gate 2 shows `VOL_X_MISSING` for that stock (fail closed). Root cause of the missing context row is not yet identified; its daily bars (121 usable days) and opening candles are normal. Impact: one symbol of 499 never trades; worth fixing because it hides silently.
2. `market-hours` stage shows attempt_count 2 while running. Not explained yet (may just be how the engine counts a re-entered stage).
3. The baseline job logs `skippedSymbols=30` (the index and benchmark series, which have contexts but no volume). Harmless but looks alarming in the log.

---

## 9. Memory and system health during the night
- Machine: 15.7 GB, free RAM between 2.7 and 4.4 GB while replays ran (peaks of about 3 GB of Java for a capped replay JVM).
- Prod app: working set 2.6 GB right after the backfill, easing to about 1.2 GB.
- IDE Java language server: 2 GB earlier in the evening, about 0.6 GB later.
- D: free about 256 GB before the backfill (DB grew by about 17 GB).

---

## 10. Limits of this analysis
- Sample: 88 trades over 90 sessions in one market phase (a falling market through the summer, recovering in October and November).
- Data: hindsight candles, not what live saw; a flat slippage model; today's sector mapping.
- Statistical power is low (section 5); bucket results are exploratory.
- The two lowest-priority scenarios (ENTRY_END_0945 and MAX_1_OPEN) were not run.

---

## 11. Files and how to reproduce

Uncommitted local files created for this work (none deployed):
- `src/test/java/com/trading/scanner/strategy/research/ReplayResearchTest.java` (scenario harness)
- `src/test/java/com/trading/scanner/strategy/research/ContextRebuilder.java` (in-memory context rebuild through the production service)
- Modified (uncommitted): `StrategyPerformanceReplayRunner.java` (conductor hook, sector mapping, index ordering), `DatabaseMarketReplayLoader.java` (stock price loader).
- Result files, scripts and the scenario CSVs: scratchpad folder `C:\Users\venka\AppData\Local\Temp\claude\85955c99d2347513\eacbebf7-d28e-4d23-a35d-657200d18cec\scratchpad` (`research\full\*.csv`, `analyze.py`, `deep.py`, `scenario_summary.csv`, `findings_code.md`, `premarket_check.py`).
- Run a scenario: `mvn -o -Preplay clean test -Dtest=ReplayResearchTest -Dscenario=BASE -Dstart=2026-07-14 -Dend=2026-11-20 -DrebuildContextsBefore=2026-09-30 -Dout=<dir> -DargLine=-Xmx2g`
- Raw Angel One responses for every symbol-day: `D:\projects\mithron-prod\backups\historical-raw\`.
- Docs updated in release v2.6.0 and later: `evidence_log.md` and the other md files.

---

## 12. FCHB implementation audit (added 2026-11-23, afternoon)

Read: FchbStrategy, FchbPositionHandler, MasterMarketFilterService, LiveStrategyExecutionConductor, RiskEngine/PortfolioState, DailyStockContextService, VolumeBaselineService, VWAP calculation. Checked against the prod DB and the BASE trades.

**Correction to F5.** Rules 5A/5B do fire on the first 1M bar of a 5-minute block, not on a completed 5M close. I tested whether that created false exits: for all 18 Rule 5A exits the true 5M bar that had just closed was also below the first candle high. So the semantics mismatch did not change any outcome in this sample. The rule still costs about Rs 1,200 because it is effectively a -0.5R cut applied only at 5-minute boundaries, and 12 of the 18 trades would have recovered to the wind-down. Downgrade F5 from "bug" to "doc/spec mismatch plus a rule that loses money".

**New findings (silent issues)**

| # | Sev | Finding | Evidence |
|---|---|---|---|
| S1 | H | The F&O-ban, results-in-last-3-days and corporate-action flags are never set anywhere: 0 of 55,722 contexts have any of them true. The protections exist only in the skip-today formula. Skip-today is driven almost entirely by "previous day range over 4%" (4,407 of 4,503 skips since Oct 1) plus missing previous-day data (96). The strategy has no earnings-day or F&O-ban protection. | DB counts; DailyStockContextService.refreshSkipToday |
| S2 | M | If the previous trading day's daily bar is missing, the context silently uses the last older bar (stale previous close, range and gap) with no flag. | ensurePreviousDayFactsAndGap (orElseGet) |
| S3 | M | Volume baseline: cumulative volume is summed over candles that exist, and each session minute is averaged only over days that have a candle at that minute. Thin stocks with no-trade minutes get a baseline averaged over fewer days (down to 12), not carried forward. Mean, not median, with no cap on one-day spikes. | VolumeBaselineService.upsertTimeWindowBaselines; sample_days distribution |
| S4 | L | The "20-day" baseline is really 19 days: the lookback includes Sun 8 Nov (Muhurat session, about 0.9 M average volume vs about 5 M normal) which has no regular 1M candles. Max sample_days across all 186,750 rows is 19. Harmless now, normalizes after Dec 5. | stock_prices; baseline sample_days |
| S5 | M | Gate 7 / the Nifty filter use a TWAP (index volume is zero), described as VWAP. NIFTYBEES, now stored, has real volume. | MasterMarketFilterService |
| S6 | L | Session VWAP is null for the rest of the day if any single 1M candle has invalid prices, which silently turns gates 5 and 6 RED (fails closed). | IntradayIndicatorService.calculateSessionVwap |
| S7 | L | First candle needs all five 1M candles 09:15 to 09:19; a no-trade minute makes the stock FIRST_CANDLE_MISSING. Mild bias towards liquid stocks (0.5% of decisions). | hasExactMinuteRange |
| S8 | M | Risk engine assumes 5x intraday leverage for every stock. Real broker margin multiples differ by stock, so live orders can be rejected where the paper engine accepted them. Not verifiable without Kotak margin data. | RiskEngine.INTRADAY_LEVERAGE_FACTOR |
| S9 | L | Doc drift: FchbPositionHandler header says T1 at +0.87R and milestone floors (+1.87R, +2.87R) that are not implemented; code uses 0.73R and a continuous trail. | FchbPositionHandler |
| S10 | M (unverified) | A stock's 5M candle only finalizes when its next tick arrives, so thin stocks' signals fire late. Not measured. | LiveMarketCandleService (inferred) |

**Entry fill realism (checked).** For the 88 BASE trades, the next 1-minute candle open (where a market order sent right after the signal would first print) averaged 8 bps below the replay fill (median -2.8 bps, 59% lower, range -115 to +77 bps). The replay fill is therefore not optimistic on average; real fills add spread and latency noise of roughly +/-20 bps per trade, which at the observed sensitivity (-Rs 1,300 per 2 bps per side) is large relative to any edge.

### 12b. Audit of the derived and context calculations against raw data (added 2026-11-23, afternoon)

Checked by recomputing from the stored 1M candles and daily bars, on live days (Nov 20, Nov 13, Nov 4, Oct 14) and a backfilled day (Aug 12).

**Verified correct**
- 5M candles are exact aggregates of the 1M candles: 0 open/high/low/close/volume mismatches over 37,424 buckets on Nov 20 and on Nov 4.
- Stored session VWAP equals an independent recomputation (0 of about 990 samples off by more than 5 bps, on each of three days, including the backfilled one).
- Previous-day close/high/low and previous-day range in the context equal the previous trading day's daily bar (0 mismatches on 3 days).
- First-candle fields on rebuilt (backfilled) days equal the 1M candles exactly; stocks with a missing minute in 09:15 to 09:19 get null (5 stocks on Aug 12).
- The gap equals (opening price minus previous close) / previous close on Nov 20, Nov 13 and Oct 14. The 09:08 pre-open candle's close equals the 09:15 open (NSE opens at the pre-open equilibrium price), so the earlier concern that backfilled days use a different gap (F19) is withdrawn: the two are the same.

**Problems found**

| # | Sev | Finding | Evidence |
|---|---|---|---|
| A | H | **Corrupted live candles.** Since Oct 6, about 3,100 live one-minute candles hold garbage prices (powers of two divided by 100, e.g. a high of 5,629,499,534,213 for AARTIIND on Nov 4) and 260 hold absurd or negative volumes. 50 to 240 per day on 7 to 36 symbols between Oct 6 and Nov 9; 1 to 3 per day since Nov 12; one today (21STCENMGM 09:59, volume -1.9e18). They stay in the DB with source LIVE_WEBSOCKET (end-of-day reconciliation does not repair them), flow into 5M (1,487) and 15M (702) candles, into 20 daily contexts (absurd first-candle high), and into volume baselines (15,528 baseline rows above 1e9; 1 symbol affected today, so its volX is about 0 and it cannot trade until the bad day leaves the 20-session window). I found sanity filtering only in the historical parser, none in the websocket path. Mostly fails closed, but a corrupt tick on an open position would fake a Target 1 or a trailing stop. None of the 7 live paper trades or 88 replay trades is affected. | market_candles by source and date; daily_stock_context |
| B | H | **Live-built first-candle data differs from what reconciliation later stores.** First-candle volume as stored in the context is lower than the reconciled value by a median 3% on Nov 20 (p10 11%), 15% on Nov 4 and 29% on Oct 14. The first-candle high differs by 12.5 bps on average (p90 35 bps) against a breakout-margin gate of 15 bps, so gates operate at the same scale as the data noise. The volume baselines are built from reconciled data, while live volX uses live volume, so live volX is biased low. | daily_stock_context vs 1M candles |
| C | H | **Stored gap is wrong on six live days** (Oct 7, Nov 2, 4, 5, 6, 9): for about 95% of stocks the stored gap differs from (opening price - stored previous close) / stored previous close by 0.6 to 0.85 percentage points on average (max 5.6). The 1.5% gap gate ran on those numbers. Cause not found; all six days sit inside the corrupted-feed period. | gap recomputation |
| D | M | **5M and 15M candles are missing on backfilled sessions** (Jul 14 to about Oct 6) whenever a bucket has a no-trade minute, because the derivation needs a "no trade confirmed" record that only the live path writes. In the entry window 5.1 to 6.0% of 5M buckets (71 to 95 stocks per day) have no 5M candle, against 0% on live days. The replay loads these stored 5M rows, so thin stocks drop out on those bars in Jul to Sep. | 5M vs 1M comparison per day |
| E | M | **Mixed provenance in the replay.** Sessions before Sep 30 use contexts rebuilt from reconciled data; sessions from Sep 30 use the stored live contexts (with defects A to C) together with reconciled candles. A sensitivity run with all contexts rebuilt is reported below. | runner configuration |
| F | M | Context rebuild runs on every 1M candle from 09:15 to 09:29 for all stocks (about 7,500 runs, each loading the symbol's full daily price history and the universe row, re-deriving static previous-day facts). Currently 5 to 8 seconds per minute for all stocks, but the history load grows without bound. | DailyStockContextService; created_at/updated_at timestamps |
| G | L | RSI(14) is seeded from the first 14 changes of whatever window it is given (100 candles), so it is not a true running Wilder RSI; RSI and ATR are unused by FCHB. | IntradayIndicatorService |

**Sensitivity to defects A to C (all 90 sessions rebuilt from reconciled data, unchanged strategy):** 87 trades, net -Rs 1,470 (stored-context run: 88 trades, -Rs 1,346), average R -0.022 (-0.021), profit factor 0.89 (0.91). 80 of the trades are identical; 8 appear only with stored contexts and 7 only with rebuilt ones. Monthly trade counts match except Oct (23 vs 21) and Nov (22 vs 23). The context defects therefore do not explain the result; they matter for the live system, not for the replay verdict.

**Verified OK:** time-normalized volX (cumulative through the bar end, no fallback), first-candle high/low/close, Gates 1 to 3, 5, 6, gap from the 09:08 pre-open price, tick-size rounding, stop and T1 construction, risk sizing (1.5% risk, margin x5, minimum quantity 2, 4% daily loss shield), one-trade-per-symbol-per-day lock.
