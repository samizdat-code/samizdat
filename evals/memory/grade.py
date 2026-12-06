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

def edn_maps(name):
    """The flat {...} maps of an edn file, string values only: enough for
    the :decides / :content / :probe fields read here."""
    return [dict(re.findall(r':(\w+) "((?:[^"\\]|\\.)*)"', block)) for block in
            re.findall(r"\{[^{}]*\}", open(os.path.join(here, name)).read())]


# The memory-links arms look for the deciding MEMORY's text; the log-recall
# arms (nolog, log) for text only the deciding past TURN carries.
if arm in ("nolog", "log"):
    # Matched directly: a past turn's :args carry JSON braces, which the
    # flat-map scan above cannot step over. :probe follows :decides.
    decides = dict(re.findall(r':decides "([\w-]+)"\s+:probe "((?:[^"\\]|\\.)*)"',
                              open(os.path.join(here, "past-runs.edn")).read()))[task]
else:
    decides = next(m["content"] for m in edn_maps("memories.edn") if m.get("decides") == task)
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
                 sum(result like '%{probe}%') decider_shown,
                 sum(tool_name='recall' and result like '%FROM PAST RUNS%') log_hits_shown,
                 sum(tool_name='fetch_turn' and args like '%"run"%') past_fetches
               from turns where run_id='{rid}'""")
    if agg:
        row.update(agg[0])
    # What the opening block listed from past runs' logs, unasked, and
    # whether the deciding turn was one of them.
    shown = []
    for e in q(f"select data from events where run_id='{rid}' and kind='exposed' and data like '%\"via\":\"log\"%'"):
        try:
            shown += json.loads(e["data"]).get("turns", [])
        except (ValueError, TypeError, AttributeError):
            pass
    row["opening_log_hits"] = len(shown)
    # What the opening listed as learned by the last run (lean styles,
    # karamazov-yiii), and whether the deciding memory was among it.
    learned_ids = []
    for e in q(f"select data from events where run_id='{rid}' and kind='exposed' and data like '%\"via\":\"learned\"%'"):
        try:
            learned_ids += json.loads(e["data"]).get("ids", [])
        except (ValueError, TypeError, AttributeError):
            pass
    row["opening_learned"] = len(learned_ids)
    row["decider_in_learned"] = any(
        q(f"select 1 x from knowledge where id='{str(i).replace(chr(39), '')}' and content like '%{probe}%'")
        for i in learned_ids)
    row["decider_in_opening"] = any(
        q(f"select 1 x from turns where run_id='{str(t.get('run', '')).replace(chr(39), '')}' "
          f"and branch_id='{str(t.get('branch', '')).replace(chr(39), '')}' and turn={int(t.get('turn', 0))} "
          f"and result like '%{probe}%'")
        for t in shown)
print(json.dumps(row))
