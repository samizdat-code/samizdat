#!/usr/bin/env python3
"""Grade one memory-links run and print its result row as JSON.

Usage: grade.py <arm> <task> <pass> <workdir> <run-id> <status>
The hidden test is copied in only now, so the run never saw it. Whether the
deciding memory reached the model is read off the run's turns: shown after a
read (the linked arm), or recalled.
"""
import json, os, re, shutil, subprocess, sys

here = os.path.dirname(os.path.abspath(__file__))
arm, task, pas, work, run_id, status = sys.argv[1:7]
row = {"arm": arm, "task": task, "pass": pas, "run_id": run_id or None, "status": status}


def unittest(module, cwd):
    try:
        r = subprocess.run([sys.executable, "-m", "unittest", module], cwd=cwd,
                           capture_output=True, text=True, timeout=120)
        return r.returncode == 0, (r.stderr or r.stdout)[-600:]
    except subprocess.TimeoutExpired:
        return False, "timeout"


shutil.copy(os.path.join(here, "tasks", task, "hidden", "test_hidden.py"), os.path.join(work, "hidden_test.py"))
row["solved"], row["hidden_tail"] = unittest("hidden_test", work)
visible_ok, _ = unittest("discover", work)
row["visible_ok"] = visible_ok

decides = next(m["content"] for m in
               [dict(re.findall(r':(\w+) "((?:[^"\\]|\\.)*)"', block)) for block in
                re.findall(r"\{[^{}]*\}", open(os.path.join(here, "memories.edn")).read())]
               if m.get("decides") == task)
probe = decides[:60].replace("'", "''")
db = os.path.join(work, ".samizdat", "samizdat.sqlite3")


def q(sql):
    try:
        out = subprocess.run(["doltlite", "-json", db, sql], capture_output=True, text=True, timeout=60).stdout
        return json.loads(out or "[]")
    except Exception:  # noqa: BLE001
        return []


if run_id:
    rid = run_id.replace("'", "''")
    agg = q(f"""select count(*) turns, coalesce(sum(total_tokens),0) tokens,
                 sum(tool_name='recall') recalls, sum(tool_name='remember') remembers,
                 sum(tool_name='read_file' and result like '%Memories linked to%') linked_reads,
                 sum(result like '%{probe}%') decider_shown
               from turns where run_id='{rid}'""")
    if agg:
        row.update(agg[0])
print(json.dumps(row))
