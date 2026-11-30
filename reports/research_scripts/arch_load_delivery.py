"""Download NSE security-wise delivery files (MTO_DDMMYYYY.DAT) and load them into arch.delivery_daily (mithron_dev).

One file per trading day, same dates as arch.nse_daily_bars. Columns kept: symbol, series, traded quantity, deliverable quantity
(gross across client level), delivery percent. Raw files are kept under D:\projects\research-data\nse-mto. Resumable via arch.load_log
(source MTO). Usage: python arch_load_delivery.py [START END]  (YYYY-MM-DD; default = every date in arch.nse_daily_bars)
"""
import datetime as dt
import os
import sys
import time

import requests

import arch_common as c

HEADERS = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"}
RAW_DIR = os.path.join(c.DATA_DIR, "nse-mto")
PAUSE = 0.35

DDL = """
create table if not exists arch.delivery_daily (
  symbol text not null, series text not null, trade_date date not null,
  traded_qty bigint, deliv_qty bigint, deliv_pct numeric(7,2),
  primary key (symbol, series, trade_date));
"""


def fetch(session, d):
    url = "https://nsearchives.nseindia.com/archives/equities/mto/MTO_%s.DAT" % d.strftime("%d%m%Y")
    last = None
    for attempt in range(5):
        try:
            r = session.get(url, headers=HEADERS, timeout=60)
        except requests.RequestException as ex:
            last = (-1, str(ex).encode())
            time.sleep(3 * (attempt + 1))
            continue
        if r.status_code in (200, 404):
            return r.status_code, r.content
        last = (r.status_code, r.content[:200])
        time.sleep(5 * (attempt + 1))
    return last


def parse(d, data):
    rows, rejected = [], 0
    for line in data.decode("utf-8", "replace").splitlines():
        p = line.strip().split(",")
        if len(p) != 7 or p[0] != "20":
            continue
        try:
            rows.append((p[2].strip(), p[3].strip(), d, int(p[4]), int(p[5]), float(p[6])))
        except ValueError:
            rejected += 1
    return rows, rejected


def main():
    conn = c.connect()
    with conn.cursor() as cur:
        cur.execute(DDL)
        if len(sys.argv) >= 3:
            cur.execute("select distinct trade_date from arch.nse_daily_bars where trade_date between %s and %s order by 1", (sys.argv[1], sys.argv[2]))
        else:
            cur.execute("select distinct trade_date from arch.nse_daily_bars order by 1")
        dates = [r[0] for r in cur.fetchall()]
        cur.execute("select item_key from arch.load_log where source='MTO' and status in ('LOADED','NO_FILE')")
        done = {r[0] for r in cur.fetchall()}
    conn.commit()
    c.log("dates to consider: %d, already done: %d" % (len(dates), len(done)))
    session = requests.Session()
    loaded = nofile = errors = rejected_total = 0
    for k, d in enumerate(dates):
        key = d.isoformat()
        if key in done:
            continue
        status, data = fetch(session, d)
        with conn.cursor() as cur:
            if status == 404:
                cur.execute("insert into arch.load_log (source,item_key,status,row_count) values ('MTO',%s,'NO_FILE',0) on conflict (source,item_key) do update set status='NO_FILE', logged_at=now()", (key,))
                nofile += 1
            elif status == 200:
                os.makedirs(os.path.join(RAW_DIR, str(d.year)), exist_ok=True)
                with open(os.path.join(RAW_DIR, str(d.year), "MTO_%s.DAT" % d.strftime("%d%m%Y")), "wb") as fh:
                    fh.write(data)
                rows, rej = parse(d, data)
                rejected_total += rej
                cur.execute("create temp table if not exists stage_mto (like arch.delivery_daily) on commit delete rows")
                with cur.copy("copy stage_mto (symbol, series, trade_date, traded_qty, deliv_qty, deliv_pct) from stdin") as cp:
                    for row in rows:
                        cp.write_row(row)
                cur.execute("insert into arch.delivery_daily select * from stage_mto on conflict do nothing")
                cur.execute("insert into arch.load_log (source,item_key,status,row_count,message) values ('MTO',%s,'LOADED',%s,%s) on conflict (source,item_key) do update set status='LOADED', row_count=excluded.row_count, message=excluded.message, logged_at=now()", (key, len(rows), "rejected=%d" % rej if rej else None))
                loaded += 1
            else:
                cur.execute("insert into arch.load_log (source,item_key,status,message) values ('MTO',%s,'ERROR',%s) on conflict (source,item_key) do update set status='ERROR', message=excluded.message, logged_at=now()", (key, str(data)[:200]))
                errors += 1
        conn.commit()
        if (loaded + nofile + errors) % 200 == 0:
            c.log("progress %s loaded=%d nofile=%d errors=%d" % (key, loaded, nofile, errors))
        time.sleep(PAUSE)
    c.log("DONE loaded=%d nofile=%d errors=%d rejected_rows=%d" % (loaded, nofile, errors, rejected_total))


if __name__ == "__main__":
    main()
