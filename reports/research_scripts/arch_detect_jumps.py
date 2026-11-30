"""Find splits and bonuses that the corporate-action text rules missed, from the raw prices themselves, and add them as factors.

A one-day RAW close drop of 45 percent or more is accepted as a split/bonus only when ALL of these hold (otherwise it is left alone or listed):
  - the stock is liquid (average traded value of the prior 90 days at least Rs 1 crore per day)
  - no factor is already applied for that symbol and date
  - the gap to the previous bar is at most 6 days (no long suspension)
  - traded value on the day is 0.3x to 3.5x of the prior-20-day average  (a split keeps value traded about the same; a crash makes it spike)
  - volume on the day is within 0.5x to 2.0x of (prior-20-day average volume / price ratio)  (shares multiplied by the inverse of the price drop)
The applied factor is the nearest clean ratio (1/2, 1/3, 1/4, 1/5, 1/6, 1/10, 1/20 ...) when within 8 percent of the observed drop, otherwise the
observed ratio. Everything else above the 45 percent threshold is stored as REVIEW_JUMP. Real crashes (Yes Bank 2020, Satyam 2009 ...) fail the
traded-value test and are never adjusted away.
Usage: python arch_detect_jumps.py   (run after arch_build_factors.py; then rerun arch_build_adjusted.py)
"""
import math

import arch_common as c

CLEAN = [1 / 2, 1 / 3, 1 / 4, 1 / 5, 1 / 6, 1 / 7, 1 / 8, 1 / 10, 1 / 15, 1 / 20, 1 / 25, 1 / 50, 2 / 5, 3 / 7, 4 / 9, 3 / 10]


def snap(r):
    best = min(CLEAN, key=lambda x: abs(math.log(r / x)))
    return best if abs(math.log(r / best)) <= math.log(1.08) else r


def main():
    conn = c.connect()
    with conn.cursor() as cur:
        cur.execute("""
with p as (select distinct on (symbol, trade_date) symbol, trade_date, close_price, volume, traded_value
           from arch.nse_daily_bars
           order by symbol, trade_date, case series when 'EQ' then 1 when 'BE' then 2 when 'BZ' then 3 when 'SM' then 4 else 5 end),
w as (select symbol, trade_date, close_price, volume, traded_value,
        lag(close_price) over s pc, lag(trade_date) over s pd,
        avg(volume) over (partition by symbol order by trade_date rows between 20 preceding and 1 preceding) av20,
        avg(traded_value) over (partition by symbol order by trade_date rows between 20 preceding and 1 preceding) atv20,
        avg(traded_value) over (partition by symbol order by trade_date rows between 90 preceding and 1 preceding) atv90
      from p window s as (partition by symbol order by trade_date))
select symbol, trade_date, close_price/pc ratio, volume, av20, traded_value, atv20, atv90
from w where pc > 0 and close_price/pc <= 0.55 and trade_date - pd <= 6""")
        cands = cur.fetchall()
        cur.execute("select symbol, ex_date from arch.adjustment_factors where method='APPLIED'")
        already = set(cur.fetchall())
    applied = review = 0
    for sym, d, ratio, vol, av20, tv, atv20, atv90 in cands:
        ratio, vol, av20, tv, atv20, atv90 = (None if x is None else float(x) for x in (ratio, vol, av20, tv, atv20, atv90))
        if (sym, d) in already:
            continue
        if not atv90 or atv90 < 1e7:
            continue                          # illiquid: ignored (not investable)
        ok_tv = atv20 and 0.3 <= tv / atv20 <= 3.5
        ok_vol = av20 and 0.5 <= (vol / av20) / (1 / ratio) <= 2.0
        with conn.cursor() as cur:
            if ok_tv and ok_vol:
                f = snap(ratio)
                cur.execute("insert into arch.adjustment_factors (symbol, ex_date, method, factor, note) values (%s,%s,'APPLIED',%s,%s) on conflict do nothing",
                            (sym, d, f, "volume-confirmed jump: price x%.4f, volume x%.1f, traded value x%.2f" % (ratio, vol / av20, tv / atv20)))
                applied += 1
            else:
                cur.execute("insert into arch.adjustment_factors (symbol, ex_date, method, factor, note) values (%s,%s,'REVIEW_JUMP',%s,%s) on conflict do nothing",
                            (sym, d, ratio, "not adjusted: price x%.4f, volume x%s, traded value x%s" % (
                                ratio, "%.1f" % (vol / av20) if av20 else "n/a", "%.2f" % (tv / atv20) if atv20 else "n/a")))
                review += 1
    conn.commit()
    c.log("candidates=%d applied=%d review=%d" % (len(cands), applied, review))


if __name__ == "__main__":
    main()
