#!/usr/bin/env python3
"""One row per trial in a Harbor job, and the totals. Usage: summarize.py jobs/<name>
A trial that hit the task's time limit counts as strict-fail even if the files it
left pass: the published boards score an overrun as zero."""
import glob, json, os, sqlite3, subprocess, sys


def scalar(db, sql):
    """The first column of the first row. A stock SQLite file goes through the
    sqlite3 module; a DoltLite store (the default engine) through the doltlite
    CLI, since the module cannot open it."""
    with open(db, "rb") as f:
        stock = f.read(16) == b"SQLite format 3\x00"
    if stock:
        c = sqlite3.connect(db)
        try:
            return c.execute(sql).fetchone()[0]
        finally:
            c.close()
    out = subprocess.run(["doltlite", "-json", db, sql], check=True,
                         capture_output=True, text=True).stdout
    rows = json.loads(out) if out.strip() else []
    return next(iter(rows[0].values())) if rows else None


rows = []
for f in sorted(glob.glob(os.path.join(sys.argv[1], "*", "result.json"))):
    r = json.load(open(f))
    d = os.path.dirname(f)
    reward = ((r.get("verifier_result") or {}).get("rewards") or {}).get("reward")
    exc = (r.get("exception_info") or {}).get("exception_type")
    ag = r.get("agent_execution") or {}
    meta = {}
    p = os.path.join(d, "agent", "samizdat.json")
    if os.path.exists(p):
        meta = json.load(open(p))
    tok = sup = 0
    db = os.path.join(d, "agent", "samizdat.sqlite3")
    if os.path.exists(db):
        try:
            tok = scalar(db, "SELECT COALESCE(SUM(total_tokens),0) FROM turns") + \
                  scalar(db, "SELECT COALESCE(SUM(total_tokens),0) FROM side_calls")
            sup = scalar(db, "SELECT COUNT(*) FROM turns WHERE branch_id='SUP'")
        except (sqlite3.Error, OSError, subprocess.CalledProcessError) as e:
            print(f"{db}: {e}", file=sys.stderr)
    rows.append(dict(task=r["task_name"].split("/")[-1], reward=reward, exc=exc,
                     status=meta.get("status"), tokens=tok, sup_turns=sup))
for x in rows:
    print(f"{x['task'][:34]:34} reward={x['reward']} status={x['status']} exc={x['exc']} tok={x['tokens']} sup={x['sup_turns']}")
n = len(rows)
if n:
    loose = sum(1 for x in rows if x["reward"] == 1)
    strict = sum(1 for x in rows if x["reward"] == 1 and x["exc"] is None)
    print(f"n={n} pass={loose} ({100*loose/n:.1f}%) strict={strict} ({100*strict/n:.1f}%) tokens={sum(x['tokens'] for x in rows)}")
