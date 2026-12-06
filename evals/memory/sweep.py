#!/usr/bin/env python3
"""Every (arm, task, pass) through run.sh, PARALLEL at once, skipping rows
already in the results file so a stopped sweep resumes.

Usage: sweep.py --arms flat,linked --passes 3 --parallel 2 --model glm --results results-glm.jsonl
Do not edit src/ or resources/ while this runs: each run serves this checkout.
"""
import argparse, json, os, queue, subprocess, threading

here = os.path.dirname(os.path.abspath(__file__))
a = argparse.ArgumentParser()
a.add_argument("--arms", default="flat,linked")
a.add_argument("--tasks", default="")
a.add_argument("--passes", type=int, default=3)
a.add_argument("--parallel", type=int, default=2)
a.add_argument("--model", default="glm")
a.add_argument("--results", default="results.jsonl")
a.add_argument("--base-port", type=int, default=4400)
a.add_argument("--scratch", default="/tmp/samizdat-memory-eval")
o = a.parse_args()
tasks = o.tasks.split(",") if o.tasks else sorted(os.listdir(os.path.join(here, "tasks")))
results = os.path.abspath(o.results)
done = set()
if os.path.exists(results):
    for line in open(results):
        r = json.loads(line); done.add((r["arm"], r["task"], str(r["pass"])))
q = queue.Queue()
for p in range(1, o.passes + 1):
    for t in tasks:
        for arm in o.arms.split(","):
            if (arm, t, str(p)) not in done:
                q.put((arm, t, p))
print(q.qsize(), "runs", flush=True)


def worker(port):
    while True:
        try:
            arm, t, p = q.get_nowait()
        except queue.Empty:
            return
        env = dict(os.environ, PORT=str(port), RESULTS=results, EVAL_SCRATCH=o.scratch)
        out = subprocess.run([os.path.join(here, "run.sh"), arm, t, str(p), o.model],
                             env=env, capture_output=True, text=True)
        last = (out.stdout.strip().splitlines() or ["?"])[-1]
        try:
            r = json.loads(last)
            last = f"{'SOLVED' if r.get('solved') else 'failed'} status={r.get('status')} linked_reads={r.get('linked_reads')} decider_shown={r.get('decider_shown')} recalls={r.get('recalls')} log_hits={r.get('log_hits_shown')} past_fetches={r.get('past_fetches')} opening_log={r.get('opening_log_hits')} decider_in_opening={r.get('decider_in_opening')} learned={r.get('opening_learned')} decider_in_learned={r.get('decider_in_learned')} turns={r.get('turns')}"
        except (json.JSONDecodeError, TypeError):
            last = last + " " + out.stderr.strip()[-200:]
        print(arm, t, p, last, flush=True)


ts = [threading.Thread(target=worker, args=(o.base_port + i * 10,)) for i in range(o.parallel)]
[t.start() for t in ts]
[t.join() for t in ts]
