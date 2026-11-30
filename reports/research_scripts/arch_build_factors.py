"""Build arch.adjustment_factors from arch.corporate_actions, verified against the real price move.

Why verification: NSE's PREVCLOSE in the daily file is the raw last close (NOT adjusted), so the only source for a split/bonus factor is the
corporate-action text. A factor is APPLIED only if the real close on the ex-date moved roughly by that factor; otherwise it is stored as REVIEW
with the reason and NOT applied.

Rules
- Actions on the same symbol and ex-date are evaluated together (a split and a bonus on one day multiply). If the full combination does not
  match the observed move, the subset that matches best is used; if no subset matches within tolerance the day is REVIEW_MISMATCH.
- Repeated identical entries (NSE publishes revisions) are counted once.
- NSE's action feed uses the CURRENT symbol for old events, while old price files use the old symbol. From 2012 on the daily files carry ISIN
  and the old symbol is found through it; before that, a renamed symbol cannot be bridged (REVIEW_NO_BAR).
- Demergers have no ratio in the text: the observed ex-date move is used when it is a drop of at least 8% (OBSERVED) and nothing else
  (split/bonus) happens that day.
- Rights issues, mergers, buybacks and dividends are NOT adjusted (price effect small or unknowable from the text); they are counted in the report.

arch.adjustment_factors rows: method APPLIED (the combined factor for symbol and ex-date, multiplied into every price BEFORE that date) or REVIEW_*.
Usage: python arch_build_factors.py
"""
import collections
import csv
import itertools
import math
import os

import re

import arch_common as c

BONUS_RE = re.compile(r"bonus[^0-9]{0,30}?(\d+(?:\.\d+)?)\s*:\s*(\d+(?:\.\d+)?)")
MONEY_RE = re.compile(r"(?:rs|re)\.?\s*(\d+(?:\.\d+)?)")
FROM_TO_RE = re.compile(r"from\s*(?:rs\.?|re\.?)?\s*(\d+(?:\.\d+)?).*?to\s*(?:face value)?\s*(?:rs\.?|re\.?)?\s*(\d+(?:\.\d+)?)")
SPLIT_WORDS = ("split", "splt", "sub-division", "subdivision", "sub division", "consolidation")


def subject_factors(subject):
    """All price factors in one subject text (a bonus and a split can share a subject). Returns [(type, factor)]."""
    s = subject.lower()
    out = []
    if "debenture" not in s and "dvr" not in s and " deb" not in s:
        m = BONUS_RE.search(s)
        if m:
            a, b = float(m.group(1)), float(m.group(2))
            if a > 0 and b > 0:
                out.append(("BONUS", b / (a + b)))
    pos = [s.find(w) for w in SPLIT_WORDS if w in s]
    if pos:
        tail = s[min(pos):]
        money = [float(x) for x in MONEY_RE.findall(tail)]
        if len(money) < 2:
            fb = FROM_TO_RE.search(tail)
            if fb:
                money = [float(fb.group(1)), float(fb.group(2))]
        if len(money) >= 2 and money[0] > 0 and money[1] > 0 and money[0] != money[1]:
            out.append(("SPLIT", money[1] / money[0]))
    return out


TOLERANCE = 0.40
DEMERGER_MIN_DROP = 0.08
REPORT = os.path.join(c.DATA_DIR, "factor_review.csv")


def main():
    conn = c.connect()
    with conn.cursor() as cur:
        cur.execute("select symbol, ex_date, action_type, ratio_num, ratio_den, parse_ok, subject, isin from arch.corporate_actions "
                    "where action_type in ('SPLIT','BONUS','DEMERGER') order by symbol, ex_date, id")
        actions = cur.fetchall()
        syms = sorted({a[0] for a in actions})
        isins = sorted({a[7] for a in actions if a[7] and a[7] != "-"})
        cur.execute("""
with p as (select distinct on (symbol, trade_date) symbol, trade_date, close_price, isin
           from arch.nse_daily_bars where symbol = any(%s) or isin = any(%s)
           order by symbol, trade_date, case series when 'EQ' then 1 when 'BE' then 2 when 'BZ' then 3 when 'SM' then 4 else 5 end)
select symbol, trade_date, close_price, isin from p order by trade_date""", (syms, isins))
        by_symbol = collections.defaultdict(list)
        by_isin = collections.defaultdict(list)
        for sym, d, cl, isin in cur.fetchall():
            by_symbol[sym].append((d, cl))
            if isin:
                by_isin[isin].append((d, cl, sym))

    def candidates(symbol, isin, ex):
        """Price series (date, close) for this security around ex-date and the bar symbols that carry it."""
        series = {d: cl for d, cl in by_symbol.get(symbol, [])}
        bar_symbols = {symbol} if symbol in by_symbol else set()
        if isin and isin in by_isin:
            for d, cl, sym in by_isin[isin]:
                if abs((d - ex).days) <= 400:
                    series.setdefault(d, cl)
                    bar_symbols.add(sym)
        return sorted(series.items()), bar_symbols

    def observed(series, ex):
        before = [x for x in series if x[0] < ex]
        after = [x for x in series if ex <= x[0] and (x[0] - ex).days <= 7]
        if not before or not after:
            return None
        return after[0][1] / before[-1][1]

    groups = collections.OrderedDict()
    for symbol, ex, typ, num, den, ok, subject, isin in actions:
        groups.setdefault((symbol, ex), []).append((typ, num, den, ok, subject, isin))

    review = []                 # (symbol, ex_date, method, factor, note)
    applied = {}                # (bar_symbol, ex_date) -> factor
    counts = collections.Counter()
    for (symbol, ex), items in groups.items():
        isin = next((i[5] for i in items if i[5] and i[5] != "-"), None)
        series, bar_symbols = candidates(symbol, isin, ex)
        obs = observed(series, ex)
        subjects = "; ".join(i[4][:60] for i in items)[:200]
        sb = {}
        for typ, num, den, ok, subject, _ in items:
            if typ in ("SPLIT", "BONUS"):
                for t2, f2 in subject_factors(subject):
                    sb[(t2, round(f2, 9))] = f2
        demerger = any(i[0] == "DEMERGER" for i in items)
        unparsed = any(i[0] in ("SPLIT", "BONUS") for i in items) and not sb
        if unparsed:
            review.append((symbol, ex, "REVIEW_UNPARSED", 1.0, subjects))
            counts["REVIEW_UNPARSED"] += 1
            continue
        if obs is None:
            review.append((symbol, ex, "REVIEW_NO_BAR", math.prod(sb.values()) if sb else 1.0, "no price bar around ex-date: " + subjects))
            counts["REVIEW_NO_BAR"] += 1
            continue
        if sb:
            keys = list(sb)
            best = None
            for r in range(len(keys), 0, -1):
                for subset in itertools.combinations(keys, r):
                    f = math.prod(sb[k] for k in subset)
                    err = abs(math.log(obs / f))
                    if err <= math.log(1 + TOLERANCE) and (best is None or err < best[0] - 1e-12):
                        best = (err, f, subset)
                if best:
                    break          # prefer the largest matching combination
            if best is None:
                full = math.prod(sb.values())
                review.append((symbol, ex, "REVIEW_MISMATCH", full, "text factor %.4f but price moved x%.4f: %s" % (full, obs, subjects)))
                counts["REVIEW_MISMATCH"] += 1
                continue
            f = best[1]
            for b in bar_symbols or {symbol}:
                applied[(b, ex)] = f
            counts["APPLIED_TEXT"] += 1
            continue
        if demerger:
            if obs <= 1 - DEMERGER_MIN_DROP:
                for b in bar_symbols or {symbol}:
                    applied[(b, ex)] = obs
                counts["APPLIED_OBSERVED"] += 1
            else:
                review.append((symbol, ex, "REVIEW_DEMERGER_SMALL", obs, "no clear drop (x%.4f): %s" % (obs, subjects)))
                counts["REVIEW_DEMERGER_SMALL"] += 1

    with conn.cursor() as cur:
        cur.execute("delete from arch.adjustment_factors")
        for (b, ex), f in applied.items():
            cur.execute("insert into arch.adjustment_factors (symbol, ex_date, method, factor, note) values (%s,%s,'APPLIED',%s,'verified against price move')",
                        (b, ex, f))
        for symbol, ex, method, f, note in review:
            cur.execute("insert into arch.adjustment_factors (symbol, ex_date, method, factor, note) values (%s,%s,%s,%s,%s) on conflict do nothing",
                        (symbol, ex, method, f, note))
    conn.commit()
    c.log("symbol-days evaluated: %d  %s" % (len(groups), dict(counts)))
    c.log("applied (bar symbol, date) factors: %d" % len(applied))
    os.makedirs(c.DATA_DIR, exist_ok=True)
    with open(REPORT, "w", newline="", encoding="utf-8") as fh:
        w = csv.writer(fh)
        w.writerow(["symbol", "ex_date", "method", "factor", "note"])
        w.writerows(review)
    c.log("review list written to " + REPORT)


if __name__ == "__main__":
    main()
