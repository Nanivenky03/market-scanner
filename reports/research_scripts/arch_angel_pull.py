"""Pull Angel One daily bars (they come adjusted for splits and bonuses) for a sample of symbols into arch.angel_daily_bars,
to cross-check our own adjusted series. Read-only calls through the running app's admin proxy (its cached Angel One session); paced
at 1.2 s per call so the shared rate limit is respected. Run outside market hours.

Usage: python arch_angel_pull.py [N_WITH_EVENTS] [N_WITHOUT_EVENTS]
"""
import datetime as dt
import json
import random
import sys
import time

import requests

import arch_common as c

PROXY = "http://127.0.0.1:8090/admin/runtime/broker/smartapi/proxy"
SCRIP_URL = "https://margincalculator.angelbroking.com/OpenAPI_File/files/OpenAPIScripMaster.json"
PACE = 2.0
FROM = dt.date(2011, 1, 1)
TO = dt.date(2026, 11, 23)
WINDOW_DAYS = 1900


def scrip_tokens():
    data = requests.get(SCRIP_URL, timeout=180).json()
    return {x["name"]: x["token"] for x in data if x.get("exch_seg") == "NSE" and x.get("symbol", "").endswith("-EQ")}


def windows():
    start = FROM
    while start <= TO:
        end = min(start + dt.timedelta(days=WINDOW_DAYS), TO)
        yield start, end
        start = end + dt.timedelta(days=1)


def call(token, a, b):
    body = {"httpMethod": "POST", "endpoint": "/rest/secure/angelbroking/historical/v1/getCandleData",
            "payload": {"exchange": "NSE", "symboltoken": token, "interval": "ONE_DAY",
                        "fromdate": a.strftime("%Y-%m-%d 09:15"), "todate": b.strftime("%Y-%m-%d 15:30")}}
    for attempt in range(6):
        try:
            r = requests.post(PROXY, json=body, timeout=90)
            j = r.json()
            payload = j.get("body") or j.get("data")
            if isinstance(payload, str):
                payload = json.loads(payload)
            if r.status_code == 200 and isinstance(payload, dict) and payload.get("status"):
                return payload.get("data") or []
        except (ValueError, requests.RequestException):
            pass                      # empty or non-JSON answer (rate limit cool-down): wait and try again
        time.sleep(15 * (attempt + 1))
    raise RuntimeError("no valid response for token %s %s..%s" % (token, a, b))


def main():
    n_ev = int(sys.argv[1]) if len(sys.argv) > 1 else 80
    n_no = int(sys.argv[2]) if len(sys.argv) > 2 else 20
    tokens = scrip_tokens()
    conn = c.connect()
    with conn.cursor() as cur:
        cur.execute("select distinct symbol from arch.adjustment_factors where method='APPLIED' and ex_date >= '2012-01-01'")
        with_events = sorted(s for (s,) in cur.fetchall() if s in tokens)
        cur.execute("""select symbol from arch.adjusted_daily_bars where trade_date >= '2012-01-01' group by 1
                       having count(*) > 3000 order by sum(traded_value) desc limit 300""")
        liquid = [s for (s,) in cur.fetchall() if s in tokens]
        cur.execute("select distinct symbol from arch.adjustment_factors where method='APPLIED'")
        evset = {s for (s,) in cur.fetchall()}
    random.seed(7)
    pick = random.sample(with_events, min(n_ev, len(with_events)))
    pick += [s for s in liquid if s not in evset][:n_no]
    c.log("pulling %d symbols (%d with events)" % (len(pick), min(n_ev, len(with_events))))
    done = 0
    for sym in pick:
        with conn.cursor() as cur:
            cur.execute("select 1 from arch.load_log where source='ANGEL_DAILY' and item_key=%s and status='LOADED'", (sym,))
            if cur.fetchone():
                continue
        rows = []
        try:
            for a, b in windows():
                for rec in call(tokens[sym], a, b):
                    rows.append((sym, rec[0][:10], rec[1], rec[2], rec[3], rec[4], int(rec[5])))
                time.sleep(PACE)
        except Exception as ex:
            with conn.cursor() as cur:
                cur.execute("insert into arch.load_log (source,item_key,status,message) values ('ANGEL_DAILY',%s,'ERROR',%s) "
                            "on conflict (source,item_key) do update set status='ERROR', message=excluded.message, logged_at=now()", (sym, str(ex)[:300]))
            conn.commit()
            c.log("ERROR %s %s" % (sym, ex))
            continue
        with conn.cursor() as cur:
            cur.executemany("insert into arch.angel_daily_bars (symbol, trade_date, open_price, high_price, low_price, close_price, volume) "
                            "values (%s,%s::date,%s,%s,%s,%s,%s) on conflict (symbol, trade_date) do nothing", rows)
            cur.execute("insert into arch.load_log (source,item_key,status,row_count) values ('ANGEL_DAILY',%s,'LOADED',%s) "
                        "on conflict (source,item_key) do update set status='LOADED', row_count=excluded.row_count, logged_at=now()", (sym, len(rows)))
        conn.commit()
        done += 1
        if done % 10 == 0:
            c.log("progress %d/%d" % (done, len(pick)))
    c.log("DONE pulled=%d" % done)


if __name__ == "__main__":
    main()
