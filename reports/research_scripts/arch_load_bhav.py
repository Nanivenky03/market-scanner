"""Download NSE daily equity files (cm bhavcopy) and load them, unadjusted, into arch.nse_daily_bars (mithron_dev).

Usage: python arch_load_bhav.py START END [--force-format legacy|udiff] [--include-weekends]   (dates as YYYY-MM-DD)
  --include-weekends also tries Saturdays and Sundays (NSE holds special sessions: budget days, Muhurat trading, etc.).

- Legacy file format up to 2024-07-05, UDiFF format after it (both exist 2024-06-28..2024-07-05; the overlap is used for a cross-check).
- Raw zip files are kept under D:\\projects\\research-data\\nse-bhav so a load can be redone without downloading again.
- Resumable: every date is recorded in arch.load_log (LOADED, NO_FILE for non-trading days, ERROR); finished dates are skipped.
- Only equity-type rows are kept (series EQ, BE, BZ, SM, ST); bonds, gold bonds, debt and other series are not loaded.
- Bad rows are counted and reported, never silently fixed.
"""
import csv
import datetime as dt
import io
import os
import sys
import time
import zipfile

import requests

import arch_common as c

HEADERS = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"}
LAST_LEGACY = dt.date(2024, 7, 5)
KEEP_SERIES = {"EQ", "BE", "BZ", "SM", "ST"}
PAUSE_SECONDS = 0.4
RAW_DIR = os.path.join(c.DATA_DIR, "nse-bhav")


def legacy_url(d):
    mon = d.strftime("%b").upper()
    return ("https://nsearchives.nseindia.com/content/historical/EQUITIES/%d/%s/cm%02d%s%dbhav.csv.zip"
            % (d.year, mon, d.day, mon, d.year))


def udiff_url(d):
    return "https://nsearchives.nseindia.com/content/cm/BhavCopy_NSE_CM_0_0_0_%s_F_0000.csv.zip" % d.strftime("%Y%m%d")


def fetch(session, url):
    """Returns (status, bytes). Retries on throttling and server errors; 404 is returned as is."""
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


def num(text):
    text = (text or "").strip()
    if text == "":
        return None
    return float(text)


def parse_rows(fmt, d, data):
    """Yields tuples (symbol, series, date, isin, o, h, l, c, last, prev, volume, traded_value, trades) and counts rejects."""
    z = zipfile.ZipFile(io.BytesIO(data))
    name = z.namelist()[0]
    rows = []
    rejected = 0
    for rec in csv.DictReader(io.TextIOWrapper(z.open(name), encoding="utf-8")):
        if fmt == "legacy":
            symbol, series = rec.get("SYMBOL"), rec.get("SERIES")
            if series not in KEEP_SERIES:
                continue
            isin = (rec.get("ISIN") or "").strip() or None
            vals = (rec.get("OPEN"), rec.get("HIGH"), rec.get("LOW"), rec.get("CLOSE"), rec.get("LAST"),
                    rec.get("PREVCLOSE"), rec.get("TOTTRDQTY"), rec.get("TOTTRDVAL"), rec.get("TOTALTRADES"))
        else:
            if rec.get("FinInstrmTp") != "STK":
                continue
            symbol, series = rec.get("TckrSymb"), rec.get("SctySrs")
            if series not in KEEP_SERIES:
                continue
            isin = (rec.get("ISIN") or "").strip() or None
            vals = (rec.get("OpnPric"), rec.get("HghPric"), rec.get("LwPric"), rec.get("ClsPric"), rec.get("LastPric"),
                    rec.get("PrvsClsgPric"), rec.get("TtlTradgVol"), rec.get("TtlTrfVal"), rec.get("TtlNbOfTxsExctd"))
        try:
            o, h, l, cl, last, prev, vol, val, trades = (num(v) for v in vals)
            if None in (o, h, l, cl, vol) or min(o, h, l, cl) <= 0 or h < l:
                raise ValueError("non-positive or inconsistent price")
        except (ValueError, TypeError):
            rejected += 1
            continue
        rows.append((symbol.strip(), series, d, isin, o, h, l, cl, last, prev, int(vol), val,
                     int(trades) if trades is not None else None))
    return rows, rejected


def load_day(conn, d, fmt, rows):
    with conn.cursor() as cur:
        cur.execute("create temp table if not exists stage_bars (like arch.nse_daily_bars) on commit delete rows")
        with cur.copy("copy stage_bars (symbol, series, trade_date, isin, open_price, high_price, low_price, "
                      "close_price, last_price, prev_close, volume, traded_value, trades) from stdin") as cp:
            for row in rows:
                cp.write_row(row)
        cur.execute("insert into arch.nse_daily_bars select * from stage_bars on conflict (symbol, series, trade_date) do nothing")
        inserted = cur.rowcount
    return inserted


def record(conn, source, key, status, count, message=None):
    with conn.cursor() as cur:
        cur.execute("insert into arch.load_log (source, item_key, status, row_count, message) values (%s,%s,%s,%s,%s) "
                    "on conflict (source, item_key) do update set status=excluded.status, row_count=excluded.row_count, "
                    "message=excluded.message, logged_at=now()", (source, key, status, count, message))


def main():
    start = dt.date.fromisoformat(sys.argv[1])
    end = dt.date.fromisoformat(sys.argv[2])
    forced = None
    if "--force-format" in sys.argv:
        forced = sys.argv[sys.argv.index("--force-format") + 1]
    conn = c.connect()
    session = requests.Session()
    done = {}
    with conn.cursor() as cur:
        cur.execute("select source, item_key, status from arch.load_log where source in ('BHAV_LEGACY','BHAV_UDIFF')")
        for src, key, status in cur.fetchall():
            done[(src, key)] = status
    conn.commit()
    days = (end - start).days + 1
    totals = {"LOADED": 0, "NO_FILE": 0, "ERROR": 0, "SKIPPED": 0}
    rows_total = rejected_total = 0
    t0 = time.time()
    for i in range(days):
        d = start + dt.timedelta(days=i)
        if d.weekday() >= 5 and "--include-weekends" not in sys.argv:
            continue
        fmt = forced or ("legacy" if d <= LAST_LEGACY else "udiff")
        source = "BHAV_LEGACY" if fmt == "legacy" else "BHAV_UDIFF"
        key = d.isoformat()
        if done.get((source, key)) in ("LOADED", "NO_FILE"):
            totals["SKIPPED"] += 1
            continue
        url = legacy_url(d) if fmt == "legacy" else udiff_url(d)
        folder = c.ensure_dir(os.path.join(RAW_DIR, str(d.year)))
        path = os.path.join(folder, os.path.basename(url))
        if os.path.exists(path):
            status, data = 200, open(path, "rb").read()
        else:
            status, data = fetch(session, url)
            time.sleep(PAUSE_SECONDS)
        if status == 404:
            record(conn, source, key, "NO_FILE", 0, "404 (holiday or file missing)")
            conn.commit()
            totals["NO_FILE"] += 1
            continue
        if status != 200:
            record(conn, source, key, "ERROR", 0, "http %s" % status)
            conn.commit()
            totals["ERROR"] += 1
            c.log("ERROR %s http %s" % (key, status))
            continue
        try:
            if not os.path.exists(path):
                with open(path, "wb") as fh:
                    fh.write(data)
            rows, rejected = parse_rows(fmt, d, data)
            if not rows:
                raise ValueError("file parsed to zero equity rows")
            inserted = load_day(conn, d, fmt, rows)
            record(conn, source, key, "LOADED", inserted, "parsed=%d rejected=%d" % (len(rows), rejected))
            conn.commit()
            totals["LOADED"] += 1
            rows_total += inserted
            rejected_total += rejected
        except Exception as ex:  # one bad day must not stop the run; it is recorded and reported
            conn.rollback()
            record(conn, source, key, "ERROR", 0, str(ex)[:300])
            conn.commit()
            totals["ERROR"] += 1
            c.log("ERROR %s %s" % (key, ex))
        if (totals["LOADED"] + totals["NO_FILE"]) % 100 == 0:
            c.log("progress %s loaded=%d nofile=%d error=%d rows=%d elapsed=%ds" % (
                key, totals["LOADED"], totals["NO_FILE"], totals["ERROR"], rows_total, time.time() - t0))
    c.log("DONE %s..%s %s rows_inserted=%d rejected_rows=%d" % (start, end, totals, rows_total, rejected_total))


if __name__ == "__main__":
    main()
