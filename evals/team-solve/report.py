#!/usr/bin/env python3
"""What a run did, from its journal: stages walked, whether it got stuck, whether
the supervisor looked and what it did. One JSON object on stdout."""
import json, sqlite3, subprocess, sys
from datetime import datetime


class Lite:
    """The two calls report.py makes on a connection, for a DoltLite store (the
    default engine since the doltlite-store merge), which the sqlite3 module
    cannot open: each query goes through the doltlite CLI as JSON. Parameters are
    inlined as quoted literals; the only one passed is a run id."""

    def __init__(self, db):
        self.db = db

    def execute(self, sql, params=()):
        for p in params:
            sql = sql.replace("?", "'" + str(p).replace("'", "''") + "'", 1)
        out = subprocess.run(["doltlite", "-json", self.db, sql], check=True,
                             capture_output=True, text=True).stdout
        return Rows(json.loads(out) if out.strip() else [])


class Rows(list):
    def fetchall(self):
        return [Row(r) for r in self]

    def fetchone(self):
        return Row(self[0]) if self else None

    def __iter__(self):
        return (Row(r) for r in list.__iter__(self))


class Row(dict):
    """Indexable by name like sqlite3.Row, and by position; dict(row) works."""

    def __getitem__(self, k):
        return list(self.values())[k] if isinstance(k, int) else dict.__getitem__(self, k)


def connect(db):
    """sqlite3 when it can read the store, the doltlite CLI when it cannot."""
    try:
        c = sqlite3.connect(db)
        c.execute("SELECT 1 FROM events LIMIT 1").fetchall()
        c.row_factory = sqlite3.Row
        return c
    except sqlite3.DatabaseError:
        return Lite(db)


def stamp(s):
    return datetime.fromisoformat(str(s).replace("Z", "+00:00")).timestamp()


def main(db, run_id):
    c = connect(db)
    ev = c.execute("SELECT kind, branch_id, data, created_at FROM events WHERE run_id=? ORDER BY id", (run_id,)).fetchall()
    data = lambda r: json.loads(r["data"] or "{}")
    kinds = {}
    for r in ev:
        kinds.setdefault(r["kind"], []).append(r)
    stages = [data(r)["to"] for r in kinds.get("progress", [])
              if data(r).get("key") == "stage" and r["branch_id"] in (None, "B1")]
    times = [stamp(r["created_at"]) for r in ev]
    gaps = [b - a for a, b in zip(times, times[1:])] or [0]
    turns = c.execute("""SELECT branch_id, COUNT(*) n, COALESCE(SUM(total_tokens),0) t
                         FROM turns WHERE run_id=? GROUP BY branch_id""", (run_id,)).fetchall()
    sup = sum(r["t"] for r in turns if r["branch_id"] == "SUP")
    side = c.execute("SELECT COALESCE(SUM(total_tokens),0) FROM side_calls WHERE run_id=?", (run_id,)).fetchone()[0] \
        if c.execute("SELECT 1 FROM sqlite_master WHERE name='side_calls'").fetchone() else 0
    iv = c.execute("SELECT kind, status, issued_by FROM interventions WHERE run_id=?", (run_id,)).fetchall()
    verify = [data(r) for r in kinds.get("team-solve-verify", [])]
    provider_errors = c.execute("SELECT COUNT(*) FROM turns WHERE run_id=? AND tool_name='__provider_error__' AND branch_id!='SUP'", (run_id,)).fetchone()[0]
    out = {
        "stages": stages,
        "reached_verify": "verify" in stages,
        "wall_s": round(times[-1] - times[0]) if times else 0,
        "longest_silence_s": round(max(gaps)),
        "turns": sum(r["n"] for r in turns if r["branch_id"] != "SUP"),
        "worker_tokens": sum(r["t"] for r in turns if r["branch_id"] != "SUP"),
        "supervisor_tokens": sup,
        "side_tokens": side,
        "provider_errors": provider_errors,
        "rounds": len(kinds.get("team-solve-round", [])),
        "signals": len(kinds.get("workflow-signal", [])),
        "unsticks": [data(r).get("by") for r in kinds.get("team-solve-unstick", [])],
        "supervisor_looks": len(kinds.get("oversight", [])),
        "quiet_looks": len(kinds.get("oversight-quiet", [])),
        "stage_errors": [str(data(r).get("error"))[:200] for r in kinds.get("stage-error", [])],
        "directives": [dict(k) for k in iv],
        "healed_with": [dict(r) for r in c.execute("""SELECT tool_name AS tool, substr(args,1,160) AS args, substr(result,1,120) AS result
                         FROM turns WHERE run_id=? AND branch_id='SUP' AND (tool_name IN ('cell','manifest','reload_cells')
                           OR (tool_name IN ('policy','prompt') AND args LIKE '%"save"%'))
                           AND args NOT LIKE '%"list"%' AND args NOT LIKE '%"show"%' AND args NOT LIKE '%"versions"%'""", (run_id,))],
        "steers_refused": c.execute("""SELECT COUNT(*) FROM turns WHERE run_id=? AND branch_id='SUP' AND tool_name='intervene'
                           AND result LIKE '%does not work, and this run%'""", (run_id,)).fetchone()[0],
        "loop_refreshed": len(kinds.get("loop-refreshed", [])),
        "directives_stranded": sum(1 for k in iv if k["status"] == "pending"),
        "overrode_done": sum(1 for r in kinds.get("team-solve-round", []) if data(r).get("overrode-done")),
        "counterexamples": [data(r).get("counterexample") for r in kinds.get("team-solve-round", []) if data(r).get("counterexample")],
        "restored": bool(verify and verify[-1].get("restored")),
        "verify": verify[-1].get("final") if verify else None,
    }
    print(json.dumps(out))


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
