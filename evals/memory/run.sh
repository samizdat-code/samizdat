#!/usr/bin/env bash
# One ARM on one TASK for one PASS of the memory A/Bs: copy the ledger
# fixture, seed its store, serve it, POST the task, wait, run the task's
# hidden test, append one row to results.
#
# Usage: PORT=4400 ./run.sh <arm> <task> [pass] [model]
#   memory-links A/B (karamazov-81fp), memories.edn seeded whole:
#   arm   flat    gates.edn :memory-links off: memory as it was
#         linked  :memory-links on: a read carries the memories about the file
#                 and the files it imports
#   log-recall A/B (karamazov-96i0): the deciding facts are NOT memories;
#   each is in one turn of the past runs in past-runs.edn, seeded into the
#   journal. memories.edn is seeded without them, :memory-links on.
#         nolog   gates.edn :log-recall off: past turns unreachable
#         log     :log-recall on: recall lists matching past turns
set -u
here=$(cd "$(dirname "$0")" && pwd)
repo=${SAMIZDAT_REPO:-$(cd "$here/../.." && pwd)}
arm=$1; task=$2; pass=${3:-1}; model=${4:-glm}
port=${PORT:-4400}
limit=${RUN_LIMIT_S:-2400}
results=${RESULTS:-$here/results.jsonl}
scratch=${EVAL_SCRATCH:-/tmp/samizdat-memory-eval}/$arm/$model/$task-p$pass

rm -rf "$scratch"; mkdir -p "$scratch"
cp -Rf "$here/fixture/." "$scratch/"
mkdir -p "$scratch/.samizdat"
printf '.samizdat/\n__pycache__/\n' > "$scratch/.gitignore"
git -C "$scratch" init -q
git -C "$scratch" add -A
git -C "$scratch" -c user.email=eval@example.invalid -c user.name=eval commit -qm fixture

printf '{:roles {:default :%s}\n :run {:loop "loop"}}\n' "$model" > "$scratch/.samizdat/config.edn"
# Each arm sets the switch itself, so the result does not depend on the
# shipped default (on since this A/B).
case "$arm" in
  flat) links=false; log=false; past=no ;;
  linked) links=true; log=false; past=no ;;
  nolog) links=true; log=false; past=yes ;;
  log) links=true; log=true; past=yes ;;
  *) echo "unknown arm $arm" >&2; exit 2 ;;
esac
python3 - "$repo/resources/gates.edn" "$scratch/.samizdat/gates.edn" "$links" "$log" <<'PY'
import re, sys
s = open(sys.argv[1]).read()
for key, on in ((":memory-links", sys.argv[3]), (":log-recall", sys.argv[4])):
    pat = r"(" + key + r"\n \{:value \{:enabled\? )(true|false)"
    assert len(re.findall(pat, s)) == 1, f"gates.edn {key} block not found"
    s = re.sub(pat, r"\g<1>" + on, s)
open(sys.argv[2], "w").write(s)
PY

cd "$repo"
# Memories first, then the past runs: what was remembered before them is not
# "learned since the last run", so the opening block shows only the log.
jolt run "$here/seed.clj" "$scratch/.samizdat/samizdat.sqlite3" "$here/memories.edn" \
  "$([ "$past" = yes ] && echo --without-deciders)" > "$scratch/.samizdat/seed.log" 2>&1 \
  || { echo "seeding failed: $(tail -3 "$scratch/.samizdat/seed.log")" >&2; exit 1; }
if [ "$past" = yes ]; then
  jolt run "$here/seed-log.clj" "$scratch/.samizdat/samizdat.sqlite3" "$here/past-runs.edn" >> "$scratch/.samizdat/seed.log" 2>&1 \
    || { echo "seeding the log failed: $(tail -3 "$scratch/.samizdat/seed.log")" >&2; exit 1; }
fi

HARNESS_ROOT=$scratch HARNESS_PORT=$port HARNESS_NREPL_PORT=$((port + 4000)) \
  jolt -m samizdat.core > "$scratch/.samizdat/serve.log" 2>&1 &
serve_pid=$!
trap 'kill $serve_pid 2>/dev/null' EXIT
for _ in $(seq 1 120); do
  curl -sf -m 2 "http://127.0.0.1:$port/health" >/dev/null 2>&1 && break
  sleep 2
done
token=$(cat "$scratch/.samizdat/http/$port.token")
api() { curl -sf -m 300 -H "Authorization: Bearer $token" -H 'Content-Type: application/json' "$@"; }

body=$(python3 -c 'import json,sys; print(json.dumps({"problem": open(sys.argv[1]).read().strip() + "\n\nRun the tests with `python3 -m unittest`.", "beam_width": 1, "max_turns": 150}))' "$here/tasks/$task/task.md")
run_id=$(api -X POST "http://127.0.0.1:$port/v1/runs" -d "$body" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("run_id",""))')
status=no-start
if [ -n "$run_id" ]; then
  echo "$arm/$task/p$pass run $run_id on :$port"
  api -X POST "http://127.0.0.1:$port/v1/runs/$run_id/interventions" \
    -d '{"kind":"grant","payload":{"pattern":"python3 **"}}' >/dev/null
  status=timeout
  start=$(date +%s)
  while [ $(($(date +%s) - start)) -lt "$limit" ]; do
    s=$(api "http://127.0.0.1:$port/v1/runs/$run_id" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("run",{}).get("status",""))' 2>/dev/null)
    case "$s" in
      completed|failed|exhausted|aborted|abandoned|cancelled|parked) status=$s; break ;;
    esac
    sleep 5
  done
  [ "$status" = timeout ] && api -X POST "http://127.0.0.1:$port/v1/runs/$run_id/abort" -d '{}' >/dev/null
fi
sleep 2
kill $serve_pid 2>/dev/null; wait $serve_pid 2>/dev/null; trap - EXIT

python3 "$here/grade.py" "$arm" "$task" "$pass" "$scratch" "$run_id" "$status" >> "$results"
tail -1 "$results"
