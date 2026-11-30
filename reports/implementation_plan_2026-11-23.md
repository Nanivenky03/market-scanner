# Implementation plan v2 (2026-11-23): ONE release

Status: plan agreed in principle; no code changed. Open: the multi-year history/backfill strategy (section 5), which may add items to the same release.

## 0. Rules for the whole release
- One release (proposed v2.7.0). Items are implemented one by one on a branch from the current state; every item gets its unit tests before the next one starts.
- Never touch `mithron-prod.env`; env changes are listed for the owner (R01 SERVER_ADDRESS, any new settings).
- No deploy, no prod data write, no dump-table change without explicit owner approval. Dump before deploy.
- Definition of done per item: tests for the normal case, the failure case and the boundary cases named in the register; `mvn clean test` green; md docs updated; register entry ticked.
- Final gates: full `mvn clean test`; replay of the 14 scenarios before vs after with every difference explained; a walk through every R-item to prove none is missed; owner review of the change summary; deploy through the restart script.

## 1. Work items (implementation order; each item's dependencies come first)

| # | Item | Change | Key tests |
|---|---|---|---|
| 1 | R29 swallowed exceptions | Log with context; decision-path catches fail closed and are counted; guard test fails on a new silent catch | each converted site; guard test |
| 2 | R02 corrupted candles | Parser validation vs previous close (about +-25% / circuit band, negative or decreasing volume); bad candle marked incomplete and repaired at once via `BackfillQueueService.enqueueIntradayGap`; repair also neutralises a garbage candle for a no-trade minute; `PositionManagerService.processTick` outlier guard moved before the conductor's stop/T1 checks; spike alert; trace the route by which huge values got in | the four known bad values (for example 5.6e12), tiny values, circuit-limit moves, negative volume; stop/T1 not fired by a bad tick |
| 3 | R31 Angel One rate limit | One long backoff on a rate-limit response; one shared limiter for the historical endpoint; priority for held / about-to-trade stocks | limiter under concurrency; retry accounting; priority order |
| 4 | R07 reconciliation fills only | EOD reconciliation changes from overwrite to fill-missing / flagged-incomplete only; live candles authoritative | existing candle never overwritten; missing and incomplete are filled |
| 5 | R27 + R13 derived candles in memory | 5M/15M built from the loaded 1M list (production repair path and replay) | equal to the old query-based result on stored sessions |
| 6 | R08 gap guard | Keep the 09:08 pre-open price as official open; at 09:16 compare with the exchange day-open field / first 09:15 candle; fail closed on disagreement; tolerance set from the six bad days (Oct 7, Nov 2, 4, 5, 6, 9) before coding | the six days replayed; normal days pass |
| 7 | R10 previous trading day bar | Require a daily bar for exactly the previous trading day (exchange calendar), else skip and alert | holiday and weekend boundaries; missing bar |
| 8 | R14 contexts for all + 09:17 thin-stock check | Context for every active stock at 09:16; after the 09:17 roll-over: check Angel One login and websocket; stocks silent for 2 minutes get an API call for the missing minutes; no trades -> confirmed no-trade; trades -> fill; context completed/updated; alert on any stock still without context | connectivity down = no inference; silent stock with empty API; silent stock with API data; busy stock unaffected |
| 9 | R17 bad row | Skip the bad row, log it, continue | bad row in the middle of a batch |
| 10 | R11 + R12 + R26 baselines | Carry-forward cumulative volume, median aggregation, special sessions excluded (calendar + NIFTY candle count), set-based job over the whole universe, alert on missing; rebuild routine (needed by item 17) | synthetic series; Muhurat day excluded; thin stock; equal to or explained against old job |
| 11 | R21 margin reference | Per-stock multiple from the Kotak reference (CSV first, later `broker_margin_reference` with as-of date); missing stock = 1x + alert; same source for prod, paper, live, replay; `RiskEngine.INTRADAY_LEVERAGE_FACTOR` becomes the fallback only | sizing at 1x/2x/4x/5x; missing symbol; replay reads the same data |
| 12 | R25 charges per mode | Charges model per paper/live, from settings | each mode computes its own charges |
| 13 | R23 + R24 execution log | Log signal price, fill price and delay; slippage in bps by tier (about 3 bps liquid, 6 bps others, configurable); TimeProvider timestamps | tier selection; configured values; timestamps via TimeProvider |
| 14 | R09 daily flags | In `runMorningMaintenance`, next to the holiday refresh: three independent refresh-if-due calls (F&O ban CSV, corporate actions, board meetings), each in its own try/catch and workflow stage, last-good fallback plus alert; feeds the context flags | each source fails independently; fallback; parsing of real sample files |
| 15 | R32 RSI/ATR + Nifty VWAP platform data | One shared rule for live and repair paths (RSI from prior days plus session, true running Wilder; ATR consistent); NIFTYBEES typical-price VWAP and distance exposed as platform data; RSI and ATR code kept | reference series; both paths identical; VWAP from known candles |
| 16 | R04 housekeeping | Bulk deletes in chunks; per-table retention configurable with "keep forever"; `stock_prices` never purged; purge set unchanged | chunking; protected table; retention config |
| 17 | R05 disk and dump | Free-space alert (below about 50 GB); dump duration logged and slow-dump alert; timeout configurable (default raised from 10 minutes); partial file deleted on failure; 10-file retention kept (already exists); nightly dump excludes volume baselines and derived 5M/15M and includes everything else; tested rebuild routine and restore procedure | retention; partial-file cleanup; exclude list; restore plus rebuild rehearsed on a scratch database, never prod |
| 18 | R01 admin API | Token check on the admin API; SERVER_ADDRESS change is for the owner (127.0.0.1 or Tailscale address) | request without token rejected |
| 19 | R33 + R34 hygiene and noise | Test logs to target/, distinct prod log names, dead code and unused settings removed; index skips logged separately; investigate the `market-hours` attempt count of 2 | startup smoke test |
| 20 | Replay side only | R30 point-in-time universe, no hard-coded symbols, survivorship note; R06 workaround | replay runs |

Parked, not in this release: R18 (Rule 5A, FCHB), R19 (14:45 wind-down), R20 gate semantics, R22 doc drift, R03 JVM memory cap, daily/weekly momentum research.

## 2. Dump contents (item 17), for owner review
Excluded because regenerable: volume daily baselines, volume time-window baselines, derived 5M and 15M candles. Included: 1-minute candles, daily bars, trades, orders, positions, risk state, signals, workflow status, settings, calendar, universe, margin reference, and every table not on the exclusion list. The exclusion is switched on only after the rebuild routine has been tested against a restored scratch database.

## 3. One-time data cleanup (after release, with approval, dump first)
Remove the ~3,100 corrupted candles since Oct 6, rebuild 5M/15M, contexts and baselines for the affected days and symbols, then verify counts and spot-check against the known bad-value list.

## 4. Release procedure
Branch, implement items, tests per item, full suite, replay before/after, owner review, version bump and md updates, commit (only when asked), dump, deploy via restart script (only with approval), post-deploy checks of the first pre-market and the first session, then the one-time cleanup, then (if agreed) the history backfill.

## 5. Multi-year history and backfill: discussion agenda (nothing decided, nothing pulled)
Goal stated by the owner: up to 5 years of 1-minute and daily candles so strategies can be tested on far more than 110 sessions. Questions to settle before any change:
1. Scope: all ~499 stocks or only the most liquid (for example 100) for 1-minute data; daily bars for everyone; NIFTYBEES and the index included.
2. Availability: how far back Angel One serves 1-minute data per symbol (to be verified, not assumed), the maximum days per call and row cap per call for each interval, and the maximum span for daily bars.
3. Time: with the current pacing (1.1 s per call) estimate calls and hours per scope; run off-hours, resumable and checkpointed (v2.6.1 to v2.6.4 already give resume, retry queue and daysPerCall splitting).
4. Storage: a rough estimate puts 5 years x 499 stocks of 1-minute data at about 230 million rows, many times today's 25 GB database, which would not fit in the 256 GB free; 100 stocks is about a fifth of that. A measured rows-per-GB figure from the current table is needed before choosing scope. Options: a separate history table or database, partitioning, and excluding history from the nightly dump.
5. Daily bars: need split/bonus adjustment (the corporate-actions feed from R09 can help) and survivorship handling (delisted stocks are not in today's universe).
6. Data quality: apply the R02 validation to backfilled data too; keep the source tag (HISTORICAL_API_BACKFILL); never overwrite live candles (R07); housekeeping must not purge history (R04 "keep forever").
7. Backfill changes this implies (history-only table, longer ranges, date-range planning, per-symbol priorities); these would be added as items to this same release after discussion.
8. Isolation: replay research reads only; any write to prod needs approval. One option is to backfill into a scratch or second database first.

## 5a. CORRECTION (owner, 2026-11-23): history is DAILY candles only
The earlier 1-minute estimate in section 5 is withdrawn. Scope: about 5 years of 1-day candles for all ~499 active stocks plus the indexes (NIFTY, NIFTY BANK, NIFTYBEES and any other we register), for backtesting only (daily/weekly momentum).
- New table, for example `historical_daily_candles`, same shape as `stock_prices` (symbol, date, open, high, low, close, volume) plus whatever the Angel One daily API returns beyond that (to be listed from a real response before the schema is fixed) and a source tag. Separate from `stock_prices` so live logic and the nightly job are never affected; protected from housekeeping (keep forever).
- Size, measured from `stock_prices` (64,093 rows = 15 MB including three indexes = about 253 bytes per row): about 1,240 sessions x about 510 symbols = about 630,000 rows = about 160 MB with indexes; plan for 0.3 GB with headroom, against 256 GB free. Raw API responses, if kept, add roughly 0.1 GB. Negligible next to the 25 GB database; nightly dump grows by well under 0.1 GB.
- API effort: daily bars allow a long range per call (to be verified, 5 years is about 1,825 calendar days), so about 1 call per symbol, about 510 calls at the 1.1 s pacing = about 10 to 15 minutes.
- Open items: what the daily response contains; whether prices are split/bonus adjusted (if not, adjust using corporate actions or detect jumps); delisted stocks missing (survivorship); how far back Angel One serves daily data per symbol.

## 5b. Daily history decisions (owner, 2026-11-23, round 6)
- Scope: 5 years (1,825 days) of ONE_DAY candles, all 499 stocks plus the 30 index/ETF symbols (529 in stock_prices), new table (like stock_prices plus source tag, is_index, adjusted marker), backtest only. Pulled from Angel One (documented cap 2000 days per call, to be confirmed by a test call).
- Split/bonus: adjust using the NSE corporate-actions API (tested 2026-11-23: 14,081 records from 2021-01-01, 289 splits, 287 bonuses, exact ex-dates). Raw prices kept; adjusted prices stored separately; jump detection as cross-check.
- Priority rule: the history job must never delay the daily EOD reconciliation or any live/repair call. Design: history calls go through the shared Angel One historical limiter at the LOWEST priority (EOD and repair calls first), the job pauses itself during the EOD window and market hours, resumes automatically, and uses only spare capacity below the 3/s, 180/min, 5000/h limits.
- Failure handling: a failed symbol goes to the END of the queue; its retry uses 500-day slices (not 1,825); a failing slice is halved repeatedly to find the bad date range; good slices are stored, so partial data is kept; the exact failing dates are logged.
- Read-only test call: approved. Script reports/research_scripts/angel_daily_probe.py (reads credentials itself from the env file path the owner passes; Claude does not open that file; no DB write; run after market hours). Checks 1,825 / 2,000 / 2,500-day ranges, row format, a split stock (TATASTEEL), a recent listing (LICI), NIFTY index.
- Implementation of all earlier fixes plus the history table/job proceeds as one release after the probe result.

## 5c. Probe RESULT (2026-11-23 evening, via the existing admin proxy POST /admin/runtime/broker/smartapi/proxy, cached session, no new login, read-only, no DB write; the standalone script was deleted)
- Row format: [timestamp "YYYY-MM-DDT00:00:00+05:30", open, high, low, close, volume]; nothing else. Index volume is 0.
- Range: 1,825 days returned 1,242 rows in ONE call (RELIANCE, TATASTEEL, NIFTY, NIFTYBEES); 2,000 days returned 1,359 rows (from 2021-06-03); asking for 2,500 days returned the same 1,359 rows, so the cap is 2,000 calendar days per call and there is no 500-row cap. One call per symbol is enough.
- Recent listing: LICI (listed 2022-05-17) returned 1,123 rows starting at its listing date.
- Adjustment: prices ARE adjusted for splits and bonuses. TATASTEEL (10:1 split Jul 2022) shows 119 in Nov 2021 with no jump (it traded around 1,100 then); RELIANCE (1:1 bonus Oct 2024) shows 1,083 in Nov 2021 (it traded around 2,400 then). Consequence: no jump repair needed, NSE corporate actions become a cross-check and a trigger for re-pulls, not the main adjuster. Adjustment is applied at pull time, so every symbol should be pulled in the same run, the pull date stored, and a symbol re-pulled after a new split or bonus. Dividends are not adjusted (not verified). Volume adjustment not verified.
- Note: prod app listens on 0.0.0.0:8090, so the admin API is reachable from the network (R01).
