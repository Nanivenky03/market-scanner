"""Fetch NSE corporate actions (all equities) per quarter and load them into arch.corporate_actions (mithron_dev).

Usage: python arch_load_corp_actions.py START END   (YYYY-MM-DD)

Each row is stored exactly as published (subject text kept) and classified. Anything price-changing that cannot be parsed is stored
with parse_ok = false and listed at the end, never guessed. Resumable through arch.load_log (source CORP_ACTIONS, key = window).
"""
import datetime as dt
import re
import sys
import time

import requests

import arch_common as c

HEADERS = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64)", "Accept": "application/json,text/plain,*/*",
           "Referer": "https://www.nseindia.in/"}
BASE = "https://www.nseindia.in/api/corporates-corporateActions"
MONEY = re.compile(r"(?:rs|re)\.?\s*(\d+(?:\.\d+)?)", re.I)
RATIO = re.compile(r"(\d+(?:\.\d+)?)\s*:\s*(\d+(?:\.\d+)?)")


def parse_date(text):
    text = (text or "").strip()
    if not text or text == "-":
        return None
    return dt.datetime.strptime(text.title(), "%d-%b-%Y").date()


def classify(subject):
    """Returns (action_type, ratio_num, ratio_den, amount, parse_ok).
    For SPLIT and BONUS ratio_num/ratio_den is the SHARE multiplier (price factor = ratio_den/ratio_num)."""
    s = subject.lower()
    if "bonus" in s and "debenture" in s:
        return "OTHER", None, None, None, True
    if "bonus" in s:
        m = RATIO.search(s)
        if m:
            a, b = float(m.group(1)), float(m.group(2))
            if a > 0 and b > 0:
                return "BONUS", a + b, b, None, True
        return "BONUS", None, None, None, False
    if any(k in s for k in ("split", "splt", "sub-division", "subdivision", "sub division", "consolidation", "face value reduc")):
        money = [float(x) for x in MONEY.findall(s)]
        if len(money) >= 2 and money[0] > 0 and money[1] > 0:
            return "SPLIT", money[0], money[1], None, True
        return "SPLIT", None, None, None, False
    if "rights" in s:
        m = RATIO.search(s)
        return "RIGHTS", (float(m.group(1)) if m else None), (float(m.group(2)) if m else None), None, bool(m)
    if any(k in s for k in ("demerger", "de-merger", "spin", "scheme of arrangement", "amalgamation", "merger", "reconstruction")):
        return ("DEMERGER" if ("demerger" in s or "de-merger" in s or "spin" in s) else "MERGER"), None, None, None, True
    if "buy back" in s or "buyback" in s or "buy-back" in s:
        return "BUYBACK", None, None, None, True
    if "div" in s:
        money = [float(x) for x in MONEY.findall(s)]
        return "DIVIDEND", None, None, (money[0] if money else None), bool(money) or "%" in s
    return "OTHER", None, None, None, True


def quarters(start, end):
    d = dt.date(start.year, ((start.month - 1) // 3) * 3 + 1, 1)
    while d <= end:
        nxt = dt.date(d.year + (d.month + 2) // 12, (d.month + 2) % 12 + 1, 1)
        yield max(d, start), min(nxt - dt.timedelta(days=1), end)
        d = nxt


def main():
    start, end = dt.date.fromisoformat(sys.argv[1]), dt.date.fromisoformat(sys.argv[2])
    conn = c.connect()
    session = requests.Session()
    session.get("https://www.nseindia.in/", headers=HEADERS, timeout=40)
    with conn.cursor() as cur:
        cur.execute("select item_key from arch.load_log where source='CORP_ACTIONS' and status='LOADED'")
        done = {r[0] for r in cur.fetchall()}
    conn.commit()
    total = unparsed = skipped_dates = 0
    for a, b in quarters(start, end):
        key = "%s..%s" % (a, b)
        if key in done:
            continue
        url = "%s?index=equities&from_date=%s&to_date=%s" % (BASE, a.strftime("%d-%m-%Y"), b.strftime("%d-%m-%Y"))
        data = None
        for attempt in range(5):
            try:
                r = session.get(url, headers=HEADERS, timeout=90)
                if r.status_code == 200:
                    data = r.json()
                    break
                time.sleep(5 * (attempt + 1))
                session.get("https://www.nseindia.in/", headers=HEADERS, timeout=40)
            except (requests.RequestException, ValueError):
                time.sleep(5 * (attempt + 1))
        if not isinstance(data, list):
            with conn.cursor() as cur:
                cur.execute("insert into arch.load_log (source,item_key,status,message) values ('CORP_ACTIONS',%s,'ERROR','no valid response') "
                            "on conflict (source,item_key) do update set status='ERROR', logged_at=now()", (key,))
            conn.commit()
            c.log("ERROR window %s" % key)
            continue
        rows = []
        for rec in data:
            try:
                ex = parse_date(rec.get("exDate"))
            except ValueError:
                ex = None
            if ex is None or not rec.get("symbol") or not rec.get("subject"):
                skipped_dates += 1
                continue
            subject = rec["subject"].strip()
            typ, num, den, amt, ok = classify(subject)
            try:
                rec_date = parse_date(rec.get("recDate"))
            except ValueError:
                rec_date = None
            rows.append((rec["symbol"].strip(), rec.get("series"), rec.get("isin"), rec.get("comp"), subject, ex,
                         rec_date, rec.get("faceVal"), typ, num, den, amt, ok))
        with conn.cursor() as cur:
            cur.executemany(
                "insert into arch.corporate_actions (symbol, series, isin, company, subject, ex_date, record_date, face_value, "
                "action_type, ratio_num, ratio_den, amount, parse_ok) values (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s) "
                "on conflict (symbol, ex_date, subject) do nothing", rows)
            cur.execute("insert into arch.load_log (source,item_key,status,row_count,message) values ('CORP_ACTIONS',%s,'LOADED',%s,%s) "
                        "on conflict (source,item_key) do update set status='LOADED', row_count=excluded.row_count, logged_at=now()",
                        (key, len(rows), "api_rows=%d" % len(data)))
        conn.commit()
        total += len(rows)
        unparsed += sum(1 for r in rows if not r[12])
        c.log("window %s api=%d stored=%d" % (key, len(data), len(rows)))
        time.sleep(1.5)
    c.log("DONE rows=%d unparsed=%d rows_without_valid_ex_date=%d" % (total, unparsed, skipped_dates))


if __name__ == "__main__":
    main()
