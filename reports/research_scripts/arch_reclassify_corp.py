"""Re-run the classifier over every stored corporate-action subject (after a parser fix). Updates arch.corporate_actions only."""
import arch_common as c
from arch_load_corp_actions import classify

conn = c.connect()
changed = 0
with conn.cursor() as cur:
    cur.execute("select id, subject, action_type, ratio_num, ratio_den, amount, parse_ok from arch.corporate_actions")
    rows = cur.fetchall()
    for id_, subject, typ, num, den, amt, ok in rows:
        new = classify(subject)
        if new != (typ, num, den, amt, ok):
            cur.execute("update arch.corporate_actions set action_type=%s, ratio_num=%s, ratio_den=%s, amount=%s, parse_ok=%s where id=%s",
                        (*new, id_))
            changed += 1
conn.commit()
c.log("reclassified %d of %d rows" % (changed, len(rows)))
