;; samizdat - a claim-first verification harness
;; Copyright (C) 2026 Dmitri Sotnikov
;;
;; This program is free software: you can redistribute it and/or modify
;; it under the terms of the GNU General Public License as published by
;; the Free Software Foundation, either version 3 of the License, or
;; (at your option) any later version.
;;
;; This program is distributed in the hope that it will be useful,
;; but WITHOUT ANY WARRANTY; without even the implied warranty of
;; MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
;; GNU General Public License for more details.
;;
;; You should have received a copy of the GNU General Public License
;; along with this program.  If not, see <https://www.gnu.org/licenses/>.
;;
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.store.journal
  "Append-only writes for a run, and the queries that read them back.

  Everything is written when it happens rather than assembled at the end. Two
  things depend on that. A run killed mid-flight stays fully inspectable, which
  is what makes SQLite worth having over an in-memory result. And the read API
  serves a live run and a finished one with the same query, so a UI needs no
  cooperation from the loop.

  Every append also emits an event carrying a monotonic cursor, which is what
  `GET /v1/runs/:id/journal?since=N` reads. The loop calls these; nothing calls
  the loop."
  (:require ;; The java.time.* host shim, before data.json: it builds a
            ;; DateTimeFormatter at namespace load, and under jolt 0.8.1 that
            ;; class exists only once jolt.time has installed it — 0.8.0 had it
            ;; implicitly. Required where the library that needs it enters, the
            ;; same as selmer in samizdat.prompt and db.jdbc before jdbc.core.
            [jolt.time]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            ;; db.jdbc registers the java.sql shim clojure.jdbc compiles against and
            ;; points connection construction at the native driver; it has to load
            ;; before jdbc.core.
            [db.jdbc]
            [jdbc.core :as jdbc]
            [samizdat.agent.gates :as gates]
            [samizdat.events :as events]
            [samizdat.security.flow :as flow]
            [samizdat.session :as session]
            [samizdat.store.db :as db]))

(defn- js
  "A value as JSON text for a journal column.

  Falls back to pr-str when the value holds something data.json cannot write.
  The journal is a RECORD of the run; it must not be able to destroy the work
  it is recording. gen-31 lost two branches — both on the run's actual target —
  to a Don't-know-how-to-write-JSON-of-class-java.lang.Character thrown from
  here: a tool's args held a String where a collection was expected, it seq'd
  into Characters, and the exception propagated out of the turn writer to the
  beam, which abandoned the branch. That specific cause is fixed in the XML
  parameter parser; this is so the NEXT unserialisable value nobody predicted
  costs a readable args column instead of a line of mathematics.

  Degrading rather than dropping, because an args column that silently went
  empty would be the same class of lie as a false cull reason: the record would
  look like a turn that passed no arguments."
  [v]
  (if (string? v)
    v
    (try (json/write-str v)
         (catch Throwable e
           (log/warn "journal: falling back to pr-str for a value data.json"
                     "could not write:" (ex-message e))
           (pr-str v)))))

(defn- emit!
  "Record an event and publish it. The row is the durable copy the tail
  endpoint reads; the publish is for anything watching live."
  [conn run-id kind {:keys [branch-id turn data]}]
  (let [now (db/now)]
    (db/with-writer
      (db/execute! conn
                     ["INSERT INTO events (run_id, branch_id, turn, kind, data, created_at)
                       VALUES (?, ?, ?, ?, ?, ?)"
                      run-id branch-id turn (name kind) (js (or data {})) now])
      (let [id (db/last-insert-id conn)]
        (events/publish! {:id id :run-id run-id :branch-id branch-id
                          :turn turn :kind kind :data data :created-at now})
        id))))

;; --- turns ------------------------------------------------------------------

(defn- total-of
  "The `usage` map's total, derived from its parts when the provider reported
  none. `nil` when there was no usage at all — a provider error costs nothing,
  and a zero there would read as a measurement rather than as an absence.

  Some OpenAI-compatible servers omit `total_tokens` while reporting the two
  halves. Storing the 0 the adapter defaults to would make the row sum to
  nothing, which is the same invisible-spend bug one level down."
  [{:keys [prompt-tokens completion-tokens total-tokens] :as usage}]
  (when usage
    (if (and total-tokens (pos? total-tokens))
      total-tokens
      (+ (or prompt-tokens 0) (or completion-tokens 0)))))

(defn record-turn!
  "One model turn: what it called, with what, and what came back.

  `category` is :success, :failure, :neutral or :mechanics — the last for a
  turn that produced no usable tool call, kept distinct so the record can tell
  a branch that was wrong from one that could not format a fence. It is what
  the cull and
  progress guards read. It is recorded rather than derived later because the
  tool that produced it knows, and a reconstruction would be guessing."
  [conn run-id {:keys [branch-id turn tool-name args result category
                       parse-error auto-repaired assistant-text reasoning-text
                       usage policy-refusal? prefix forced-tool forced-via
                       elapsed-ms first-content-ms attempts model-change task-id full-result
                       batched? timeout?]}]
  (db/with-writer
    (db/execute! conn
                   ["INSERT INTO turns (run_id, branch_id, turn, tool_name, args, result,
                                        category, parse_error, auto_repaired,
                                        assistant_text, reasoning_text, created_at,
                                        prompt_tokens, completion_tokens, total_tokens,
                                        cache_hit_tokens, cache_miss_tokens,
                                        policy_refusal,
                                        prefix_stable_chars, prefix_chars, prefix_change,
                                        forced_tool, forced_via, elapsed_ms, request_hash,
                                        task_id, full_result, first_content_ms, call_attempts,
                                        batched, timed_out)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                    run-id branch-id turn (str tool-name) (js (or args {}))
                    (str result) (some-> category name) parse-error
                    (if auto-repaired 1 0)
                    assistant-text reasoning-text (db/now)
                    ;; nil, not 0, when the turn had no response to cost —
                    ;; see migration v4. `usage` is absent on the
                    ;; provider-error path by construction.
                    (:prompt-tokens usage) (:completion-tokens usage)
                    ;; Derived when the provider reported no total: the
                    ;; adapter defaults that field to 0, and a 0 here is a row
                    ;; the budget cannot see. See `total-of`.
                    (total-of usage)
                    (:cache-hit-tokens usage) (:cache-miss-tokens usage)
                    (if policy-refusal? 1 0)
                    ;; What the cache was asked (migration v30): nil, not 0,
                    ;; when the call carried no fingerprint — a stub or a
                    ;; replay was never measured, and a 0 would claim the
                    ;; whole prefix was new.
                    (:stable-chars prefix) (:chars prefix)
                    (some-> (:change prefix) name)
                    (some-> forced-tool str not-empty)
                    ;; native | grammar (migration v32): which force, since
                    ;; only one of them moves the prefix.
                    (some-> forced-via name)
                    ;; Wall clock of the call (migration v33): nil, not 0,
                    ;; when there was no call to time — a provider error, a
                    ;; replay — since a 0 reads as an instant reply.
                    (some-> elapsed-ms long)
                    ;; WHICH request this turn answered (migration v34):
                    ;; nil when the call carried no fingerprint.
                    (:request-hash prefix)
                    ;; The task it served (migration v35): nil when none
                    ;; was held.
                    (some-> task-id str not-empty)
                    ;; The result before its clip (migration v45): nil when
                    ;; nothing was clipped.
                    (some-> full-result str not-empty)
                    ;; How the call went (migration v61): nil when there
                    ;; was no call, or it was not streamed.
                    (some-> first-content-ms long)
                    (some-> attempts long)
                    ;; A call the reply batched before its last (migration
                    ;; v65).
                    (if batched? 1 0)
                    ;; Whether THIS call timed out (migration v65): nil when
                    ;; the row records no call's outcome.
                    (when (some? timeout?) (if timeout? 1 0))]))
  ;; WHAT THE BRANCH IS RUNNING ON, on the turn it learned it
  ;; (karamazov-a28w). The loop marks the branch when the provider-reported
  ;; model is first seen or changes, so this is once per agent rather than a
  ;; column on every row; requested != reported is a provider substituting
  ;; behind a 200, which is otherwise invisible.
  (when model-change
    (emit! conn run-id :model
           {:branch-id branch-id :turn turn :data model-change}))
  ;; WHERE history changed, beside the row that says it did
  ;; (karamazov-pdes): the message index, its role, its size before and
  ;; after. Only for a rewrite — the tail moving is the normal turn.
  (when (= :rewritten (:change prefix))
    (emit! conn run-id :prefix-rewrite
           {:branch-id branch-id :turn turn
            :data {:at (:stable-msgs prefix) :role (:changed-role prefix)
                   :was (:was-chars prefix) :now (:now-chars prefix)}}))
  (emit! conn run-id :turn {:branch-id branch-id :turn turn
                            :data {:tool tool-name :category category}}))

(defn record-side-call!
  "A provider call the run paid for that is not a turn: the reader behind
  read_digest, the critic, the end-of-task reflection, the trajectory scorer.

  THE POINT IS THE SUM (karamazov-2rqb.1). These calls used to discard their
  usage at the call site, so a run's budget bounded the committed turn and
  nothing else — and the harder the digest shunt worked, the more of the bill
  it moved out of view. `kind` says which caller; `role` and `model` say what
  it ran on, which is how a cheap-role assignment can be shown to have paid
  for itself.

  `branch-id` and `turn` are optional: a call made on behalf of the run rather
  than a branch is still the run's money."
  [conn run-id {:keys [branch-id turn kind role model usage trace-id]}]
  (db/with-writer
    (db/execute! conn
                 ["INSERT INTO side_calls (run_id, branch_id, turn, kind, role, model, trace_id,
                                           prompt_tokens, completion_tokens, total_tokens,
                                           cache_hit_tokens, cache_miss_tokens, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                  run-id branch-id turn (some-> kind name) (some-> role name)
                  (some-> model str) trace-id
                  (:prompt-tokens usage) (:completion-tokens usage)
                  (total-of usage)
                  (:cache-hit-tokens usage) (:cache-miss-tokens usage)
                  (db/now)])))

(defn run-usage-by-model
  "`run-usage`'s tokens split by who served them, for pricing: one row per
  {:provider :model} with :calls :prompt-tokens :completion-tokens
  :cache-hit-tokens :cache-miss-tokens (each nil when no row reported it).

  A turn is served by the run's provider and model — turns carry neither. A
  side call names its model; one that names none is the run's, and one that
  names another model has no provider on record (nil), since side_calls keeps
  the model and not the endpoint."
  [conn run-id]
  (let [rows (concat
              (db/fetch conn ["SELECT r.provider AS provider, r.model AS model,
                                      count(*) AS calls,
                                      coalesce(sum(t.prompt_tokens), 0) AS prompt_tokens,
                                      coalesce(sum(t.completion_tokens), 0) AS completion_tokens,
                                      sum(t.cache_hit_tokens) AS cache_hit_tokens,
                                      sum(t.cache_miss_tokens) AS cache_miss_tokens
                                 FROM turns t JOIN runs r ON r.id = t.run_id
                                WHERE t.run_id = ? GROUP BY r.provider, r.model"
                              run-id])
              (db/fetch conn ["SELECT CASE WHEN t.model IS NULL OR t.model = '' OR t.model = r.model
                                           THEN r.provider END AS provider,
                                      coalesce(nullif(t.model, ''), r.model) AS model,
                                      count(*) AS calls,
                                      coalesce(sum(t.prompt_tokens), 0) AS prompt_tokens,
                                      coalesce(sum(t.completion_tokens), 0) AS completion_tokens,
                                      sum(t.cache_hit_tokens) AS cache_hit_tokens,
                                      sum(t.cache_miss_tokens) AS cache_miss_tokens
                                 FROM side_calls t JOIN runs r ON r.id = t.run_id
                                WHERE t.run_id = ?
                                GROUP BY 1, 2"
                              run-id]))
        add (fn [a b] (if (or a b) (+ (or a 0) (or b 0)) nil))]
    (->> rows
         (map (fn [r] {:provider (not-empty (str (:provider r))) :model (str (:model r))
                       :calls (:calls r)
                       :prompt-tokens (:prompt_tokens r)
                       :completion-tokens (:completion_tokens r)
                       :cache-hit-tokens (:cache_hit_tokens r)
                       :cache-miss-tokens (:cache_miss_tokens r)}))
         (group-by (juxt :provider :model))
         vals
         (mapv (fn [rs] (reduce (fn [a b]
                                  (merge-with add a (dissoc b :provider :model)))
                                rs))))))

(defn run-usage
  "What a run has spent so far: {:turns :side-calls :prompt-tokens
  :completion-tokens :total-tokens :cache-hit-tokens :cache-miss-tokens
  :cache-hit-rate}. A row with no usage — a provider error — counts as a call
  and costs nothing. This is what the beam holds a run's token budget against
  (karamazov-aqsr.3).

  BOTH TABLES, because both are the run's money (karamazov-2rqb.1). `:turns`
  still counts turns and nothing else — the progress guards read that number
  — while the token columns are the whole bill, turns and side calls
  together.

  THE HIT RATE IS OVER THE CALLS THAT REPORTED ONE (karamazov-2rqb.2). The
  denominator is the prompt tokens of rows carrying a cache lane, not of every
  row: a run whose branch talks to a caching provider and whose reader talks to
  a local llama.cpp would otherwise read as half as well-cached as it is, since
  the reader's prompt tokens have no hit lane to match them. nil when nothing
  reported a lane — unknown, not zero, the same rule the adapter follows when
  it declines to write a 0 it did not measure.

  With `branch-id`, the same bill for that one branch: what a delegated child
  spent, reported back to its parent beside the answer (karamazov-k7gl.9). The
  run's own total already includes it, since the child is a branch of the run."
  ([conn run-id] (run-usage conn run-id nil))
  ([conn run-id branch-id]
  (let [q (fn [table]
            (first (db/fetch conn (cond-> [(str "SELECT count(*) AS calls,
                                                coalesce(sum(prompt_tokens), 0) AS prompt_tokens,
                                                coalesce(sum(completion_tokens), 0) AS completion_tokens,
                                                coalesce(sum(total_tokens), 0) AS total_tokens,
                                                coalesce(sum(cache_hit_tokens), 0) AS cache_hit_tokens,
                                                coalesce(sum(cache_miss_tokens), 0) AS cache_miss_tokens,
                                                coalesce(sum(CASE WHEN cache_hit_tokens IS NOT NULL
                                                                    OR cache_miss_tokens IS NOT NULL
                                                                  THEN prompt_tokens END), 0)
                                                  AS cached_prompt_tokens
                                           FROM " table " WHERE run_id = ?"
                                        (when branch-id " AND branch_id = ?"))
                                   run-id]
                                    branch-id (conj branch-id)))))
        t (q "turns")
        s (q "side_calls")
        both (fn [k] (+ (get t k) (get s k)))
        reported (both :cached_prompt_tokens)]
    {:turns (:calls t)
     :side-calls (:calls s)
     :prompt-tokens (both :prompt_tokens)
     :completion-tokens (both :completion_tokens)
     :total-tokens (both :total_tokens)
     :cache-hit-tokens (both :cache_hit_tokens)
     :cache-miss-tokens (both :cache_miss_tokens)
     :cache-hit-rate (when (pos? reported)
                       (double (/ (both :cache_hit_tokens) reported)))})))

(defn record-dispatch!
  "What a branch is about to run, on record BEFORE it runs
  (karamazov-o4wm.2): the tool, its (clipped) args, and what the branch
  said when it made the call. The turn row is written after the tool, so a
  turn cancelled or crashed inside the tool left no trace of what it had
  called; this is what forfeit and resume read back."
  [conn run-id {:keys [branch-id turn tool args said]}]
  (emit! conn run-id :dispatch {:branch-id branch-id :turn turn
                                :data {:tool (str tool) :args args :said said}}))

(defn record-forfeit!
  "A turn the beam cancelled at its deadline, as a note: which turn, and —
  when a dispatch was in flight — the tool and its side-effect state. The
  count was a branch counter nobody persisted, so how often a deadline
  cost a turn was unmeasurable (karamazov-o4wm.2)."
  [conn run-id {:keys [branch-id turn data]}]
  (emit! conn run-id :forfeit {:branch-id branch-id :turn turn :data data}))

(defn- parse-note [row]
  (try (json/read-str (str (:data row)) :key-fn keyword)
       (catch Throwable _ nil)))

(defn turn-row
  "One branch's row for `turn`, whole, or nil when the turn never reached
  the journal — which is what a turn cancelled inside its tool looks like."
  [conn run-id branch-id turn]
  (first (db/fetch conn ["SELECT * FROM turns
                           WHERE run_id = ? AND branch_id = ? AND turn = ?
                           ORDER BY id DESC LIMIT 1"
                         run-id branch-id turn])))

(defn dispatch-at
  "The dispatch note for `turn` of `branch-id` — `{:turn :tool :args :said}`
  — or nil."
  [conn run-id branch-id turn]
  (when-let [row (first (db/fetch conn ["SELECT turn, data FROM events
                                          WHERE run_id = ? AND branch_id = ?
                                            AND kind = 'dispatch' AND turn = ?
                                          ORDER BY id DESC LIMIT 1"
                                        run-id branch-id turn]))]
    (some-> (parse-note row) (assoc :turn (:turn row)))))

(defn in-flight-dispatch
  "The call `branch-id` had in flight when its last turn did not finish: the
  latest dispatch note no turn row settled, as `{:turn :tool :args :said
  :forfeited?}` plus `:seconds` when the beam forfeited it at a deadline, or
  nil when every dispatch on record was followed by its row.

  A row at or after the dispatch's turn settles it: the tool ran and was
  recorded, whatever happened next. `:forfeited?` lets a resume tell a
  turn the beam cancelled — the branch was told at the time — from the one
  the crash it is recovering from cut short."
  [conn run-id branch-id]
  (when-let [row (first (db/fetch conn ["SELECT e.turn, e.data FROM events e
                                          WHERE e.run_id = ? AND e.branch_id = ?
                                            AND e.kind = 'dispatch'
                                            AND e.turn > coalesce((SELECT max(t.turn)
                                                                     FROM turns t
                                                                    WHERE t.run_id = ?
                                                                      AND t.branch_id = ?),
                                                                  -1)
                                          ORDER BY e.id DESC LIMIT 1"
                                        run-id branch-id run-id branch-id]))]
    (when-let [d (parse-note row)]
      (let [forfeit (some-> (first (db/fetch conn ["SELECT data FROM events
                                                     WHERE run_id = ? AND branch_id = ?
                                                       AND kind = 'forfeit' AND turn = ?
                                                     ORDER BY id DESC LIMIT 1"
                                                   run-id branch-id (:turn row)]))
                            parse-note)]
        (cond-> (assoc d :turn (:turn row) :forfeited? (some? forfeit))
          (:seconds forfeit) (assoc :seconds (:seconds forfeit)))))))

(defn cache-misses
  "The run's low-hit turns, grouped by what the request did
  (karamazov-o4wm.1): `{:low n :by-cause {cause n}}`.

  A hit rate says how much the cache served and nothing about why it did
  not. The cause comes off the turn row's prefix identity (migration v30):

    :forced      a native tool_choice named a tool — the prefix was
                 byte-stable and the provider missed anyway; outranks the
                 prefix shape because it explains the miss on its own
    :first       the branch's first call, or its first after a resume
    :tail        only the previous render's last message changed — the
                 provider dropped the prefix on its own (eviction, load)
    :rewritten   history behind the tail was rewritten — a fold, a cap, a
                 prune, a withheld digest; the one cause a policy retune
                 can move, and the compaction notes for the same branch
                 and turn say which rung
    :unknown     no fingerprint — a replay, a stub, a pre-v30 row
    :idle        a :tail miss that came more than `:idle-ms` after the
                 branch's previous call ended — the cache's lifetime ran out,
                 which is expected, not the provider dropping a live prefix
                 (karamazov-05z0.11); only when :idle-ms is given

  `policy` is gates.edn :cache-miss: the hit ratio a turn counts under, the
  prompt size it must reach to count at all, and the idle gap."
  [conn run-id {:keys [min-prompt-tokens hit-below idle-ms]}]
  (let [rows (db/fetch conn ["SELECT t.prefix_change, t.forced_tool, t.forced_via,
                                     t.created_at, t.elapsed_ms,
                                     (SELECT max(p.created_at) FROM turns p
                                       WHERE p.run_id = t.run_id AND p.branch_id = t.branch_id
                                         AND p.id < t.id) AS prev_at,
                                     1 AS n
                                FROM turns t
                               WHERE t.run_id = ?
                                 AND t.prompt_tokens >= ?
                                 AND t.cache_hit_tokens IS NOT NULL
                                 AND t.cache_hit_tokens * 1.0 / t.prompt_tokens < ?"
                              run-id min-prompt-tokens hit-below])
        ;; The gap between the previous call's end and this one's start: the
        ;; row is written when a call ends, so its start is created_at less
        ;; elapsed_ms.
        gap-ms (fn [{:keys [created_at elapsed_ms prev_at]}]
                 (try (- (.toEpochMilli (java.time.Instant/parse (str created_at)))
                         (or elapsed_ms 0)
                         (.toEpochMilli (java.time.Instant/parse (str prev_at))))
                      (catch Throwable _ nil)))
        idle? (fn [r] (and idle-ms (:prev_at r)
                           (when-let [g (gap-ms r)] (> g idle-ms))))
        ;; A NATIVE force explains a miss on its own; a grammar force
        ;; (forced_via "grammar", v32) leaves the prefix alone, so a miss on
        ;; such a turn is whatever its prefix shape says. A pre-v32 row with
        ;; a forced tool and no via is native, the only force there was.
        cause (fn [{:keys [prefix_change forced_tool forced_via] :as r}]
                (cond (and (seq forced_tool) (not= "grammar" forced_via)) :forced
                      (and (= "tail" prefix_change) (idle? r)) :idle
                      (seq prefix_change) (keyword prefix_change)
                      :else :unknown))
        by (reduce (fn [m r] (update m (cause r) (fnil + 0) (:n r))) {} rows)]
    {:low (reduce + 0 (vals by))
     :by-cause by}))

(defn context-block-stats
  "What the per-turn context block cost over the run, from the :context-block
  notes steer-step writes (karamazov-o4wm.6): `{:turns n :avg-total chars
  :parts {part avg-chars}}`, each part averaged over the turns it rendered
  in. nil when the run has no notes — unknown, not zero."
  [conn run-id]
  (let [notes (keep (fn [row]
                      (try (json/read-str (str (:data row)) :key-fn keyword)
                           (catch Throwable _ nil)))
                    (db/fetch conn ["SELECT data FROM events
                                      WHERE run_id = ? AND kind = 'context-block'"
                                    run-id]))
        n (count notes)]
    (when (pos? n)
      (let [parts (reduce (fn [m [part chars]]
                            (update m (str part) (fnil conj []) (long chars)))
                          {}
                          (mapcat :sizes notes))
            avg (fn [xs] (long (Math/round (/ (double (reduce + 0 xs)) (count xs)))))]
        {:turns n
         :avg-total (avg (map #(long (or (:total %) 0)) notes))
         :parts (into {} (map (fn [[k xs]] [k (avg xs)])) parts)}))))

(defn recent-assistant-texts
  "The model's own text of a run's last `n` turns, oldest first — one
  branch's when `branch-id` is given. What a complaint about the model's
  behaviour is drafted from (karamazov-05z0.4)."
  [conn run-id branch-id n]
  (->> (db/fetch conn (if branch-id
                        ["SELECT assistant_text FROM turns WHERE run_id = ? AND branch_id = ?
                            AND assistant_text IS NOT NULL ORDER BY id DESC LIMIT ?"
                         run-id branch-id n]
                        ["SELECT assistant_text FROM turns WHERE run_id = ?
                            AND assistant_text IS NOT NULL ORDER BY id DESC LIMIT ?"
                         run-id n]))
       (map :assistant_text)
       (remove str/blank?)
       reverse
       vec))

(defn turns
  "Every turn of a run, whole rows. `assistant_text` comes back with them, so
  this is what resume replays from — and it is why nothing that merely
  DISPLAYS turns should call it. See `branch-turns`."
  [conn run-id]
  (db/fetch conn ["SELECT * FROM turns WHERE run_id = ? ORDER BY id" run-id]))

(defn branch-turns
  "One branch's turns, carrying only what a reader renders.

  Both halves matter. Filtering by branch in SQL uses the
  (run_id, branch_id, turn) index instead of dragging the whole run into
  memory to throw most of it away; dropping assistant_text and
  reasoning_text drops the bulk, which on one real run was 5.5MB against
  62KB of results. The branch panel used to fetch all of it, spend over two
  minutes doing so, and exceed the client's socket timeout — so the branch
  never rendered at all. The token columns and the prefix identity ride
  along (karamazov-pdes): a few integers and two short strings a row are not
  the bulk, and they are how a reader sees the cache serve, or stop
  serving, at the turn it happened. completion_tokens and elapsed_ms are the
  two that make a generation rate (karamazov-a28w)."
  ([conn run-id branch-id] (branch-turns conn run-id branch-id nil))
  ([conn run-id branch-id since-id]
   ;; `since-id`: only the rows after it — what a reader holding the rest
   ;; needs. A turn row is never updated once written, so nothing at or
   ;; before the cursor can have changed (karamazov-rf7d).
   (db/fetch conn
             ["SELECT id, run_id, branch_id, turn, tool_name, args, result,
                      category, parse_error, auto_repaired, created_at,
                      prompt_tokens, cache_hit_tokens, completion_tokens, elapsed_ms,
                      first_content_ms, call_attempts,
                      prefix_change, forced_tool, forced_via, batched, timed_out
                 FROM turns
                WHERE run_id = ? AND branch_id = ? AND id > ?
                ORDER BY turn, id"
              run-id branch-id (or since-id 0)])))

(defn branch-context
  "Each branch's newest MEASURED request (karamazov-pdes): `{branch-id
  {:turn :prompt-tokens :cache-hit-tokens :hit :prefix-change :forced-tool}}`.

  `run-usage` sums what the run spent; this is how full each branch's
  context is NOW, which is what a fill gauge measures — the prompt tokens of
  its last request, not the total of all of them. The newest turn that
  carried usage: a turn a provider error left without a count must not hide
  the last one that had it. `:hit` is the share of that request the cache
  served, nil when the provider reported no cache lane — unknown, not zero,
  run-usage's rule. Empty when nothing on the run was measured."
  [conn run-id]
  (into {}
        (map (fn [{:keys [branch_id turn prompt_tokens cache_hit_tokens
                          prefix_change forced_tool]}]
               [branch_id
                {:turn turn
                 :prompt-tokens prompt_tokens
                 :cache-hit-tokens cache_hit_tokens
                 :hit (when (and cache_hit_tokens (pos? prompt_tokens))
                        (double (/ cache_hit_tokens prompt_tokens)))
                 :prefix-change (some-> prefix_change not-empty keyword)
                 :forced-tool (not-empty forced_tool)}]))
        (db/fetch conn ["SELECT t.branch_id, t.turn, t.prompt_tokens, t.cache_hit_tokens,
                                t.prefix_change, t.forced_tool
                           FROM turns t
                           JOIN (SELECT branch_id, max(id) AS id
                                   FROM turns
                                  WHERE run_id = ? AND prompt_tokens IS NOT NULL
                                  GROUP BY branch_id) newest ON newest.id = t.id"
                        run-id])))

;; --- artifacts --------------------------------------------------------------

(defn- path-of
  "The `path` argument of a recorded turn, or nil. Args are stored as the JSON
  the model sent, so this reads them back the same way."
  [row]
  (try (some-> (json/read-str (str (:args row)) :key-fn keyword) :path str not-empty)
       (catch Throwable _ nil)))

(defn- seen-paths
  "The paths a recorded turn looked at: its `path` argument, or for a shell
  turn the files its command printed (policy/read-paths)."
  [row]
  (if (= "shell" (:tool_name row))
    (try ((requiring-resolve 'samizdat.security.policy/read-paths)
          (:command (json/read-str (str (:args row)) :key-fn keyword)))
         (catch Throwable _ []))
    (keep identity [(path-of row)])))

(defn- writing-tools
  "The tools that change a file, from gates.edn's `:file-write` vocabulary.

  Read rather than restated. These queries used to name write_file and
  edit_file inline, which silently excluded `patch` — a writing tool that has
  been in the vocabulary all along — so an anchored edit by a sibling was
  invisible to both the collaboration list and the staleness notice: two
  workers in one file, one of them patching, and neither told. Reading the
  vocabulary means a project that adds a writing tool gets these for free,
  which is the drift that produced the gap.

  No fallback list: gates.edn is the source, and a second copy here would be
  the one nobody edits."
  []
  (vec (gates/tool-vocab :file-write)))

(defn- placeholders
  "`sql` with its `@tools` marker replaced by an IN list of `n` parameters.

  A marker in ONE string literal rather than SQL concatenated around a
  computed fragment: the vocabulary is data, so its length is not known
  here, but splitting the query into pieces leaves half-sentences in the
  source that read as prose to base-test — and, more to the point, makes the
  query unreadable to whoever has to check it."
  [sql n]
  (str/replace sql "@tools" (str/join ", " (repeat n "?"))))

(defn sibling-writes
  "What OTHER branches on this run have done to the tree: one entry per path,
  naming every branch that has changed it and the turn it was last touched,
  most recently touched first, capped at `limit`.

  Per PATH rather than per write, and naming every collaborator rather than
  the latest: the question a worker has is `who else is in this file`, and a
  list of the last writer alone answers a different one. Live, three branches
  changed src/kit/core.clj and reporting only the most recent would have named
  one of them.

  THE MAILBOX CARRIES WHAT A SIBLING SAID; THIS CARRIES WHAT IT DID. Team
  workers share one working tree by design — the parts of a feature belong in
  the same files — and the only thing that told a worker about its siblings was
  mail they chose to send. Live, three workers wrote src/kit/core.clj fifteen
  times between them, full-file `write_file` overwrites interleaved with
  surgical `edit_file`s, two of them landing on the same turn. The tree came
  out coherent because the last writer happened to hold a complete picture,
  which is not a mechanism.

  Derived from the journal rather than reported by the branches, so it cannot
  drift from what actually happened and costs no turn to produce."
  [conn run-id branch-id limit]
  (->> (let [tools (writing-tools)]
         (db/fetch conn (into [(placeholders
                                "SELECT branch_id, turn, tool_name, args FROM turns
                                  WHERE run_id = ? AND branch_id <> ?
                                    AND tool_name IN (@tools)
                                    AND category = 'success'
                                  ORDER BY turn DESC, id DESC"
                                (count tools))
                               run-id (str branch-id)]
                              tools)))
       (keep (fn [r] (when-let [p (path-of r)]
                       {:branch (:branch_id r) :turn (:turn r) :path p})))
       (reduce (fn [acc {:keys [path branch turn]}]
                 (let [i (first (keep-indexed #(when (= path (:path %2)) %1) acc))]
                   (if i
                     (update-in acc [i :branches] (fn [bs] (if (some #{branch} bs) bs (conj bs branch))))
                     (conj acc {:path path :turn turn :branches [branch]}))))
               [])
       (take limit)
       vec))

(defn run-writes
  "Every path this run has changed: one entry per path, naming the branches
  that touched it and the turn it was last changed, most recently first.

  `sibling-writes` asks what the OTHER branches did, because a worker wants
  to know who else is in a file. This asks what the RUN did, because someone
  watching it wants to know what has changed on disk — the same query without
  the branch exclusion, which is why they sit together."
  [conn run-id limit]
  (->> (let [tools (writing-tools)]
         (db/fetch conn (into [(placeholders
                                "SELECT branch_id, turn, tool_name, args FROM turns
                                  WHERE run_id = ?
                                    AND tool_name IN (@tools)
                                    AND category = 'success'
                                  ORDER BY turn DESC, id DESC"
                                (count tools))
                               run-id]
                              tools)))
       (keep (fn [r] (when-let [p (path-of r)]
                       {:branch (:branch_id r) :turn (:turn r) :path p})))
       (reduce (fn [acc {:keys [path branch turn]}]
                 (let [i (first (keep-indexed #(when (= path (:path %2)) %1) acc))]
                   (if i
                     (update-in acc [i :branches]
                                (fn [bs] (if (some #{branch} bs) bs (conj bs branch))))
                     (conj acc {:path path :turn turn :branches [branch]}))))
               [])
       (take limit)
       vec))

(defn changed-since-read
  "Whether a sibling changed `path` after this branch last READ it, and who.

  Returns {:branch :turn :tool} for the most recent such change, or nil — nil
  also when this branch has never read the path, because a branch writing a
  file it has not looked at is a different problem and this one has nothing to
  say about it.

  This is the moment the shared tree actually bites: `write_file` replaces a
  whole file, so a worker writing from its own picture of what belongs there
  silently drops everything a sibling added since it last looked. The notice
  is a NOTICE — the write goes through. Workers sharing a tree are
  collaborating, and a harness that refuses the write decides for them which
  version wins, which is exactly the judgement it does not have."
  [conn run-id branch-id path]
  (let [tools (writing-tools)
        ;; What counts as having LOOKED: a read, or a write of your own —
        ;; either way this branch has seen the file at that turn.
        ;; A shell statement that prints the file counts too: sed and cat
        ;; out-read read_file in the campaign dbs (karamazov-d5wo.9).
        seen-tools (into ["read_file" "shell"] tools)
        reads (db/fetch conn (into [(placeholders
                                     "SELECT turn, tool_name, args FROM turns
                                       WHERE run_id = ? AND branch_id = ?
                                         AND tool_name IN (@tools)
                                       ORDER BY turn DESC, id DESC"
                                     (count seen-tools))
                                    run-id (str branch-id)]
                                   seen-tools))
        last-seen (some (fn [r] (when (some #{path} (seen-paths r)) (:turn r))) reads)]
    (when last-seen
      (->> (db/fetch conn (into [(placeholders
                                  "SELECT branch_id, turn, tool_name, args FROM turns
                                    WHERE run_id = ? AND branch_id <> ? AND turn >= ?
                                      AND tool_name IN (@tools)
                                      AND category = 'success'
                                    ORDER BY turn DESC, id DESC"
                                  (count tools))
                                 run-id (str branch-id) (long last-seen)]
                                tools))
           (keep (fn [r] (when (= path (path-of r))
                           {:branch (:branch_id r) :turn (:turn r)
                            :tool (:tool_name r)})))
           first))))

(defn record-artifact!
  "A machine-checked result.

  `claim-status` is the confirmed / refuted / ambiguous / existential /
  empirical / unfaithful split. Two of those earn their keep by being neither
  a yes nor a no: existential, where a SAT verdict over free variables says a
  solution exists and does not hand you one, and empirical, where a
  computation produced a number and decided nothing. The done gate refuses to
  let either substantiate an answer on its own."
  [conn run-id {:keys [branch-id turn kind claim code verdict witness
                       claim-status tier]}]
  (db/with-writer
    (db/execute! conn
                   ["INSERT INTO artifacts (run_id, branch_id, turn, kind, claim, code,
                                            verdict, witness, claim_status, tier, created_at,
                                            flow)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                    run-id branch-id turn (name kind) claim (str code)
                    (some-> verdict name) (when witness (js witness))
                    (name claim-status) (name (or tier :fast)) (db/now)
                    ;; What the branch that made it had read (v39).
                    (flow/carried-by-branch conn run-id branch-id)]))
  (emit! conn run-id :artifact {:branch-id branch-id :turn turn
                                :data {:kind kind :claim claim
                                       :claim-status claim-status}}))

(defn artifacts
  ([conn run-id]
   (db/fetch conn ["SELECT * FROM artifacts WHERE run_id = ? ORDER BY id" run-id]))
  ([conn run-id branch-id]
   (db/fetch conn ["SELECT * FROM artifacts WHERE run_id = ? AND branch_id = ? ORDER BY id"
                     run-id branch-id])))

(defn confirmed-artifacts [conn run-id branch-id]
  (db/fetch conn ["SELECT * FROM artifacts
                     WHERE run_id = ? AND branch_id = ? AND claim_status = 'confirmed'
                     ORDER BY id" run-id branch-id]))

(defn ledger
  "What the run has settled, as state rather than narrative.

  Two lists: what is established and what is ruled out. Read from `artifacts`
  rather than `shared_artifacts` for two reasons — the authoritative table
  already carries `claim_status` where the shared pool does not, and the
  ledger has to be COMPLETE. The shared block samples the top five by FTS
  relevance, which is right when the payload is a large encoding and wrong
  here: the whole value of a ledger is that a branch can trust the absence of
  a line.

  `refuted` is the half nothing carried before. 127 of them exist across the
  project's history and loop/shareable? admits only `:confirmed`, so a branch
  was told what siblings had proved and never what they had disproved — and a
  refutation prunes a direction where a confirmation only adds a fact.

  `unfaithful` is deliberately excluded despite being numerous: the encoding
  did not establish the claim, so carrying it would spread an assertion
  nothing verified. `empirical` and `existential` are excluded for now as an
  explicit choice rather than an oversight — a measurement is not a settled
  fact and would need its own section to avoid being read as one.

  Own-branch rows are INCLUDED, unlike `corroborating-artifacts`. Re-reading
  your own established facts as a list is the point; the alternative is
  scanning an eighty-turn transcript for them.

  `:inherited` is what a seed carried in. `seed-from-run!` copies a prior
  run's confirmed artifacts into `shared_artifacts`, NOT into `artifacts`, so
  a seeded run's ledger read `established 0` while the run held eleven
  verified lemmas — telling the branch the opposite of the truth and leaving
  the problem statement's hand-written summary as the only route to them,
  which is the fragility seeding exists to remove.

  Cheap: gen-20's entire confirmed set is 1,495 characters of claim text."
  [conn run-id]
  (let [rows (db/fetch conn
                       ["SELECT id, branch_id, turn, kind, tier, claim, claim_status, flow
                         FROM artifacts
                         WHERE run_id = ?
                           AND claim_status IN ('confirmed', 'refuted', 'sketch')
                         ORDER BY id" run-id])
        by-status (group-by :claim_status rows)]
    {:established (vec (get by-status "confirmed" []))
     :ruled-out (vec (get by-status "refuted" []))
     ;; Plans, not results: a sketch elaborates and cites real lemmas but
     ;; proves nothing, so it rides in its own list under its own prefix
     ;; rather than joining either half of what the run has SETTLED.
     :sketches (vec (get by-status "sketch" []))
     ;; Seeded rows only. A live branch's shared artifacts are already in
     ;; `artifacts` above, so including them here would double-count.
     :inherited (vec (db/fetch conn
                               ["SELECT id, branch_id, turn, kind, tier, claim, flow
                                 FROM shared_artifacts
                                 WHERE run_id = ? AND branch_id LIKE 'seed:%'
                                 ORDER BY id" run-id]))}))

(defn run-turn
  "Whether any branch of the run has a turn numbered `turn`: the first such
  row, or nil. For a reader that watches the whole run, the supervisor, whose
  bare `t12` may be any branch's."
  [conn run-id turn]
  ;; The model turn's own row, not a call it batched (migration v65).
  (db/fetch-one conn ["SELECT * FROM turns WHERE run_id = ? AND turn = ?
                       ORDER BY batched, id LIMIT 1" run-id turn]))

(defn branch-turn
  "One turn of one branch, whole.

  What `fetch_turn` serves: compaction unloads a branch's early turns to one
  line each, and this is how a line gets opened again. Scoped to the branch
  because the digest is of the branch's OWN history — a sibling's turn is not
  what `t8` referred to, and cross-branch reading is what the shared-artifact
  block and the settled-state ledger are for."
  [conn run-id branch-id turn]
  ;; The model turn's own row, which carries what it said and the combined
  ;; result it read; the calls it batched are `batched-calls`.
  (db/fetch-one conn ["SELECT * FROM turns
                       WHERE run_id = ? AND branch_id = ? AND turn = ?
                       ORDER BY batched, id LIMIT 1"
                      run-id branch-id turn]))

(defn batched-calls
  "The calls a branch's model turn batched before its last, in the order they
  ran (migration v65): tool, args, category, result."
  [conn run-id branch-id turn]
  (db/fetch conn ["SELECT tool_name, args, category, result FROM turns
                   WHERE run_id = ? AND branch_id = ? AND turn = ? AND batched = 1
                   ORDER BY id"
                  run-id branch-id turn]))

(defn search-turns
  "Search one branch's user-facing turn text, returning bounded previews.
  Every whitespace-separated term is a literal; reasoning is never searched."
  [conn run-id branch-id query {:keys [limit before preview-chars max-terms]}]
  (let [terms (if max-terms
                (take max-terms (remove str/blank? (str/split (str query) #"\s+")))
                (remove str/blank? (str/split (str query) #"\s+")))
        text "coalesce(assistant_text, '') || ' ' || coalesce(args, '') || ' ' || coalesce(result, '') || ' ' || coalesce(tool_name, '')"
        predicates (vec (repeat (count terms) (str "instr(lower(" text "), lower(?)) > 0")))
        sql (str "SELECT turn, tool_name, substr(coalesce(nullif(trim(result, char(9) || char(10) || char(13) || char(32)), ''), nullif(assistant_text, ''), tool_name, ''), 1, ?) AS preview from turns\nwhere run_id = ? AND branch_id = ? "
                 (when (seq predicates) (str "AND " (str/join " AND " predicates) " "))
                 (when before "AND turn < ? ")
                 "ORDER BY turn DESC LIMIT ?")
        args (concat [preview-chars run-id branch-id] terms (when before [before]) [limit])]
    (if (seq terms)
      (db/fetch conn (into [sql] args))
      [])))

(defn any-turns?
  "Whether `run-id` recorded any turn at all."
  [conn run-id]
  (some? (db/fetch-one conn ["SELECT 1 AS x FROM turns WHERE run_id = ? LIMIT 1" run-id])))

(defn last-turn
  "The highest turn number `branch-id` has recorded in the run, 0 when it has
  none — where a branch that is resumed across passes picks up its count."
  [conn run-id branch-id]
  (or (:n (db/fetch-one conn ["SELECT MAX(turn) AS n FROM turns
                                WHERE run_id = ? AND branch_id = ?"
                               run-id branch-id]))
      0))

(defn shared-artifact-by-id
  "One shared-pool row of this run, whole, including its encoding.

  A separate table from `artifacts` and therefore a separate id space, which
  is why the ledger renders seeded entries as `s#N` and this run's own as
  `a#N`. Run-scoped for the same reason as `artifact-by-id`."
  [conn run-id id]
  (db/fetch-one conn ["SELECT * FROM shared_artifacts WHERE run_id = ? AND id = ?"
                      run-id id]))

(defn artifact-by-id
  "One artifact of this run, whole, including its encoding.

  Scoped to the run on purpose: cross-run reach would let a branch cite
  something the run never established, which the done gate's evidence rungs
  exist to prevent."
  [conn run-id id]
  (db/fetch-one conn ["SELECT * FROM artifacts WHERE run_id = ? AND id = ?"
                      run-id id]))

(defn corroborating-artifacts
  "Everything the rest of the run confirmed or measured.

  A fork opens with its parent's confirmed claims quoted into its first
  message, and every branch sees the shared-artifact block. Both are context
  and neither is an artifact, so the done gate's coverage rung — which read
  only the branch's own list — refused answers that cited what the harness had
  just handed the branch (vf-b9c). Same run, same database, same engines: a
  sibling's confirmed claim is support.

  Own-branch rows are excluded; the caller already holds those."
  [conn run-id branch-id]
  (db/fetch conn ["SELECT * FROM artifacts
                     WHERE run_id = ? AND branch_id <> ?
                       AND claim_status IN ('confirmed', 'empirical')
                     ORDER BY id" run-id branch-id]))

;; --- gate firings -----------------------------------------------------------

(defn- observe-session!
  "Feed the live session tally — and the branch's own, when the caller can
  name it. Wrapped because a counter must never be able to cost a turn: the
  journal's own contract is that it cannot destroy the work it records, and a
  tally is strictly less important than the journal."
  ([path] (observe-session! path nil nil))
  ([path run-id branch-id]
   (try (session/observe! path (when (and run-id branch-id) [run-id branch-id]))
        (catch Throwable _ nil))))

(defn record-gate!
  "A gate fired, with what it expects to happen next.

  The prediction is the point. A gate that cannot say what should change is a
  gate whose effect nobody can check, and settling these deterministically from
  later turns is what turns a steering guess into something falsifiable."
  [conn run-id {:keys [branch-id turn gate priority message prediction window]}]
  ;; Returns the gate_firings row id, NOT the event id. The caller holds this
  ;; to settle the prediction later, and returning the event id instead means
  ;; every settle updates a row that does not exist, leaving the whole tally
  ;; permanently open. That is what the first live run showed.
  (let [id (db/with-writer
             (db/execute! conn
                            ["INSERT INTO gate_firings (run_id, branch_id, turn, gate, priority,
                                                        message, prediction, window, created_at)
                              VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
                             run-id branch-id turn (name gate) (or priority 0)
                             (str message) (str prediction) (or window 0) (db/now)])
             (db/last-insert-id conn))]
    (emit! conn run-id :gate {:branch-id branch-id :turn turn
                              :data {:gate gate :prediction prediction}})
    (observe-session! [:gates (keyword (name gate)) :fired] run-id branch-id)
    id))

(defn settle-gate!
  "Record whether a firing's prediction came true."
  [conn firing-id outcome settled-turn]
  (let [row (db/fetch-one conn ["SELECT gate, run_id, branch_id FROM gate_firings WHERE id = ?"
                                firing-id])]
    (db/with-writer
      (db/execute! conn
                   ["UPDATE gate_firings SET outcome = ?, settled_at_turn = ? WHERE id = ?"
                    (name outcome) settled-turn firing-id]))
    ;; The settlement, not just the firing: a gate that fires and is never
    ;; obeyed is the pattern worth surfacing, and it is invisible from firings
    ;; alone.
    (when-let [g (:gate row)]
      (observe-session! [:gates (keyword g) (keyword (name outcome))]
                        (:run_id row) (:branch_id row)))))

(defn unsettled-gates [conn run-id branch-id]
  (db/fetch conn ["SELECT * FROM gate_firings
                     WHERE run_id = ? AND branch_id = ? AND outcome IS NULL
                     ORDER BY id" run-id branch-id]))

(defn record-gate-checks!
  "One row per measured gate check this turn: value, whether it held, and
  whether it was the gate chosen (karamazov-na2k.7). Best effort — a lost
  measurement must not cost the turn."
  [conn run-id branch-id turn checks fired-gate]
  (when (and conn run-id (seq checks))
    (try
      (db/with-writer
        (doseq [{:keys [gate value held]} checks
                :when (number? value)]
          (db/execute! conn
                       ["INSERT INTO gate_checks (run_id, branch_id, turn, gate, value, held, fired, created_at)
                         VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
                        run-id branch-id turn (name gate) (double value)
                        (if held 1 0) (if (= gate fired-gate) 1 0) (db/now)])))
      (catch Throwable e (log/warn "gate checks not recorded:" (ex-message e))))))

(defn gate-checks
  "Every recorded check of a measured gate on this run, oldest first."
  [conn run-id]
  (db/fetch conn ["SELECT gate, branch_id, turn, value, held, fired FROM gate_checks
                   WHERE run_id = ? ORDER BY id" run-id]))

(defn gate-firings [conn run-id]
  (db/fetch conn ["SELECT * FROM gate_firings WHERE run_id = ? ORDER BY id" run-id]))

(defn gate-tally
  "Per gate: how often it fired, and how its predictions settled. A gate that
  never fires across a benchmark sweep is either dead or guarding something the
  probe set should be provoking; a gate whose predictions never settle is not
  steering anything.

  `met_late` is its own column rather than folded into either side: a gate
  with a high late rate is one whose advice works and whose WINDOW is wrong,
  which is a different repair from a gate nobody obeys."
  [conn run-id]
  (db/fetch conn
              ["SELECT gate,
                       count(*) AS fired,
                       sum(CASE WHEN outcome = 'met' THEN 1 ELSE 0 END) AS met,
                       sum(CASE WHEN outcome = 'met-late' THEN 1 ELSE 0 END) AS met_late,
                       sum(CASE WHEN outcome = 'unmet' THEN 1 ELSE 0 END) AS unmet,
                       sum(CASE WHEN outcome IS NULL THEN 1 ELSE 0 END) AS open
                FROM gate_firings WHERE run_id = ? GROUP BY gate ORDER BY fired DESC"
               run-id]))

(defn retirement-candidates
  "Gates that have earned the question of being DELETED: fired in at least
  `:min-runs` distinct runs and never once met, most-fired first.

  THE MIRROR OF knowledge/graduation-candidates, and it exists because the
  supervisor could only ever add. `gate-tally` above already computes the
  number — its own docstring says a gate whose predictions never settle is
  not steering anything — but it is scoped to one run and goes only to the
  residual report, so nothing crossed runs and nobody was shown it.

  The precedent is in the tree. gates.edn records :reflection being deleted on
  exactly this evidence: \"69 firings and 0 met across two models, five task
  shapes and two harness generations\". A person read that off the record by
  hand. Two of the four accepted edits in 2609.09153v1's evolution run were
  also deletions, and pruning is how MultiChallenge recovered from a bad prior
  there — a loop that can only add is half a loop.

  DISTINCT RUNS, not firings, on corroborate!'s argument: one run goes wrong
  for reasons that have nothing to do with the gate, and a gate that fired
  forty times in one bad afternoon is one observation.

  MET-LATE COUNTS AS MET here, deliberately. journal.clj's gate-tally keeps it
  a separate column because a gate whose advice works and whose WINDOW is
  wrong is a different repair from a gate nobody obeys; folding them would
  nominate a gate for deletion when the fix is to widen its window.

  SURFACES, NEVER RETIRES. Deleting a gate is a judgement about the loop and
  it is the supervisor's, exactly as promoting an episode to a rule is."
  [conn {:keys [min-runs limit] :or {min-runs 3 limit 8}}]
  (vec (db/fetch conn
                 ["SELECT gate,
                          count(*) AS fired,
                          count(DISTINCT run_id) AS runs,
                          sum(CASE WHEN outcome = 'unmet' THEN 1 ELSE 0 END) AS unmet
                     FROM gate_firings
                    GROUP BY gate
                   HAVING count(DISTINCT run_id) >= ?
                      AND sum(CASE WHEN outcome IN ('met', 'met-late') THEN 1 ELSE 0 END) = 0
                      AND sum(CASE WHEN outcome = 'unmet' THEN 1 ELSE 0 END) > 0
                    ORDER BY fired DESC
                    LIMIT ?"
                  (long min-runs) (long limit)])))

;; --- events -----------------------------------------------------------------

(defn events-since
  "Everything after `cursor`. One indexed range scan, which is all a polling
  UI needs and works over any HTTP server."
  ([conn run-id cursor] (events-since conn run-id cursor 500))
  ([conn run-id cursor limit]
   (db/fetch conn ["SELECT * FROM events WHERE run_id = ? AND id > ? ORDER BY id LIMIT ?"
                     run-id (or cursor 0) limit])))

(defn branch-notes
  "The journal notes of `kinds` that belong to a branch's story: its own,
  and the run-wide ones (no branch). Oldest first, the newest `limit`."
  [conn run-id branch-id kinds limit]
  (when (seq kinds)
    (vec (reverse
          (db/fetch conn (into [(str "SELECT * FROM events WHERE run_id = ?
                                        AND (branch_id = ? OR branch_id IS NULL)
                                        AND kind IN ("
                                     (str/join ", " (repeat (count kinds) "?"))
                                     ") ORDER BY id DESC LIMIT ?")
                                run-id branch-id]
                               (concat (map str kinds) [limit])))))))

(defn last-event-id
  "The newest event id for `run-id` (every run's when nil), or 0."
  [conn run-id]
  (or (:id (db/fetch-one conn (if run-id
                                ["SELECT MAX(id) AS id FROM events WHERE run_id = ?" run-id]
                                ["SELECT MAX(id) AS id FROM events"])))
      0))

(def event-epoch
  "The shape of an event as a client reads it — the row projection GET
  /v1/runs/:id/journal and the SSE streams serve. Bump it whenever that
  projection changes, so a client written against the old shape is told to
  reload rather than page on in a shape it misreads."
  1)

(defn event-floor
  "The lowest cursor a resume of `run-id`'s events (every run's when nil) can
  page from without missing a row that no longer exists: a cursor below
  `floor - 1` has missed some.

  Ids are AUTOINCREMENT, and a rolled-back insert rolls its id back with it,
  so a hole in the ids is a DELETE — `prune-finished!` or
  `prune-run-record!`, which take a finished run's rows whole. Hence:

    every run   one past the highest hole, 1 when there is none; one past
                the highest id ever assigned when the newest rows are gone
    one run     1 while it holds any row (its rows go all at once or not at
                all); one past the highest id ever assigned when it holds
                none

  The every-run case is an anti-join over the id index, paid once per
  connection, not per page."
  [conn run-id]
  (let [assigned (or (:seq (db/fetch-one conn ["SELECT seq FROM sqlite_sequence
                                                 WHERE name = 'events'"]))
                     0)]
    (if run-id
      (if (:id (db/fetch-one conn ["SELECT MIN(id) AS id FROM events WHERE run_id = ?" run-id]))
        1
        (inc assigned))
      (let [top (:id (db/fetch-one conn ["SELECT MAX(id) AS id FROM events"]))]
        (if (or (nil? top) (< top assigned))
          (inc assigned)
          (or (:id (db/fetch-one conn ["SELECT MAX(e.id) AS id FROM events e
                                         WHERE e.id > 1
                                           AND NOT EXISTS (SELECT 1 FROM events p
                                                            WHERE p.id = e.id - 1)"]))
              1))))))

(defn all-events-since
  "`events-since` across every run: what a stream following all of them
  reads. Ids are global, so one cursor serves."
  [conn cursor limit]
  (db/fetch conn ["SELECT * FROM events WHERE id > ? ORDER BY id LIMIT ?"
                  (or cursor 0) limit]))

(defn note!
  "A free-form journal entry, for anything without a table of its own."
  [conn run-id kind data]
  (emit! conn run-id kind data))

(defn last-note
  "The data of the most recent `kind` note on this run, parsed back from JSON,
  or nil.

  One stage reading another's conclusion out of the journal rather than out of
  a data map is deliberate: the supervision STREAM runs beside the run and
  hands its output to nobody, so the journal is the only place a pipeline
  stage can meet it (karamazov-poe). Best effort on the parse — a note the
  reader cannot make sense of is not worth failing a stage over."
  [conn run-id kind]
  (when-let [row (first (db/fetch conn
                                  ["SELECT data FROM events
                                     WHERE run_id = ? AND kind = ?
                                     ORDER BY id DESC LIMIT 1"
                                   run-id (name kind)]))]
    (try (json/read-str (str (:data row)) :key-fn keyword)
         (catch Throwable _ nil))))

(defn last-activity-ms
  "Epoch milliseconds of the newest event on `branch-id`, or nil when it has
  none: when the branch last did anything, which is as close as the journal
  comes to when a crashed process stopped working it."
  [conn run-id branch-id]
  (some-> (db/fetch-one conn ["SELECT CAST((julianday(MAX(created_at)) - 2440587.5) * 86400000
                                       AS INTEGER) AS ms
                                 FROM events WHERE run_id = ? AND branch_id = ?"
                               run-id branch-id])
          :ms long))

(defn notes
  "Every note of `kind` on this run, oldest first, each parsed back from
  JSON; one that will not parse is skipped rather than failing the read.

  `last-note`'s plural, for the kinds that accumulate — a run's :stage-error
  notes are the crashes its stages survived, and the supervisor stream wants
  all of them, not the latest (RFC-012 F1: the crashes used to be shown to a
  supervisor stage that no longer exists, so the stream reads them here)."
  [conn run-id kind]
  (into []
        (keep (fn [row]
                (try (json/read-str (str (:data row)) :key-fn keyword)
                     (catch Throwable _ nil))))
        (db/fetch conn ["SELECT data FROM events
                          WHERE run_id = ? AND kind = ?
                          ORDER BY id"
                        run-id (name kind)])))

;; A branch's plan, one event per change (karamazov-k7gl.2): the whole plan
;; and its delta from the one before, so the latest event IS the current plan
;; and the run of them is its history. See samizdat.agent.plans.
(defn plan-snapshot!
  "Record a plan change on `branch-id` at `turn`: `{:plan <snapshot> :delta
  <delta>}`. Returns the event id."
  [conn run-id branch-id turn {:keys [plan delta]}]
  (emit! conn run-id :plan-snapshot {:branch-id branch-id :turn turn
                                     :data {:plan plan :delta delta}}))

(defn- plan-row [{:keys [id turn data created_at]}]
  (when-let [d (try (json/read-str (str data) :key-fn keyword)
                    (catch Throwable _ nil))]
    {:id id :turn turn :at created_at :plan (:plan d) :delta (:delta d)}))

(defn plan-history
  "Every plan snapshot of one branch, oldest first, each
  `{:id :turn :at :plan :delta}`."
  [conn run-id branch-id]
  (into [] (keep plan-row)
        (db/fetch conn ["SELECT id, turn, data, created_at FROM events
                          WHERE run_id = ? AND branch_id = ? AND kind = 'plan-snapshot'
                          ORDER BY id"
                        run-id branch-id])))

(defn latest-plan
  "The newest plan snapshot of one branch, `{:id :turn :at :plan :delta}`, or
  nil when it never declared one."
  [conn run-id branch-id]
  (some-> (db/fetch-one conn ["SELECT id, turn, data, created_at FROM events
                                WHERE run_id = ? AND branch_id = ? AND kind = 'plan-snapshot'
                                ORDER BY id DESC LIMIT 1"
                              run-id branch-id])
          plan-row))

;; Each branch's movement through its workflow, as samizdat.progress records it
;; (karamazov-rz7t.2): what the supervisor reads instead of the steps.
(defn progress
  "Every :progress note of the run grouped by branch id, oldest first, each
  {:turn :key :from :to :at}."
  [conn run-id]
  (reduce (fn [acc {:keys [branch_id turn data created_at]}]
            (if-let [d (try (json/read-str (str data) :key-fn keyword)
                            (catch Throwable _ nil))]
              (update acc branch_id (fnil conj [])
                      (assoc (select-keys d [:key :from :to]) :turn turn :at created_at))
              acc))
          {}
          (db/fetch conn ["SELECT branch_id, turn, data, created_at FROM events
                            WHERE run_id = ? AND kind = 'progress' ORDER BY id"
                          run-id])))

;; Which memories a branch was shown, and how (karamazov-4dn8.1): the
;; context block's first showing of each (:exposed) and every recall.
(defn exposed
  "{memory-id {:turn :via}} for `branch-id`: the first time each memory was
  put in front of it — via the breadcrumb index, the learned-since block, or
  a recall."
  [conn run-id branch-id]
  (reduce (fn [acc {:keys [kind data turn]}]
            (if-let [d (try (json/read-str (str data) :key-fn keyword)
                            (catch Throwable _ nil))]
              (let [via (if (= "recall" kind) "recall" (str (:via d)))
                    t (or (:turn d) turn)]
                (reduce (fn [a id] (if (contains? a id) a (assoc a id {:turn t :via via})))
                        acc (:ids d)))
              acc))
          {}
          (db/fetch conn ["SELECT kind, data, turn FROM events
                            WHERE run_id = ? AND branch_id = ? AND kind IN ('exposed', 'recall')
                            ORDER BY id"
                          run-id branch-id])))

(defn tester-failing
  "The :failing entries of the run's latest :tester-report, or nil."
  [conn run-id]
  (some-> (db/fetch-one conn ["SELECT data FROM events WHERE run_id = ? AND kind = 'tester-report'
                               ORDER BY id DESC LIMIT 1" run-id])
          :data str not-empty (json/read-str :key-fn keyword) :failing seq vec))

(defn review-state
  "Whether a ship review is waiting on the supervisor (karamazov-oi16.11).
  `:supervised?` is whether the supervisor stream has looked at this run at
  all. `:pending?` is whether the newest :ship-review-requested note is still
  unanswered and younger than `max-wait-seconds`. Answered means a spent pass
  (:oversight) ended after it, or the supervisor issued a `review` after it:
  in tb21-review the request arrived mid-pass and the answer was a directive
  minutes before that pass ended. Only a review: a message is a steer
  mid-review, and in tb21-unread make-mips one released the hold and the done
  shipped a minute before the review itself. Seconds, not turns, because a turn is 20 s
  on one task and 50 s on another.

  With `{:tester? true}` (a run the blind tester applies to, karamazov-galq)
  the answer must come after the tester's report: in ctb-r5 bun-sourcemap-leak
  a pass that began before the request ended after it, read as the answer,
  and the tester the next pass started was cancelled at run end. Until a
  report exists the review is pending; once one exists after the request,
  only a pass or a review after the report answers it."
  ([conn run-id max-wait-seconds] (review-state conn run-id max-wait-seconds nil))
  ([conn run-id max-wait-seconds {:keys [tester?]}]
  (let [r (db/fetch-one conn ["SELECT
                                 MAX(CASE WHEN kind IN ('oversight', 'oversight-quiet') THEN 1 END) AS supervised,
                                 MAX(CASE WHEN kind = 'ship-review-requested' THEN id END) AS req,
                                 MAX(CASE WHEN kind = 'oversight' THEN id END) AS pass,
                                 MAX(CASE WHEN kind = 'tester-report' THEN id END) AS report
                               FROM events WHERE run_id = ?" run-id])
        at (fn [id] (db/fetch-one conn ["SELECT created_at,
                                                (julianday('now') - julianday(created_at)) * 86400.0 AS age
                                           FROM events WHERE id = ?" id]))
        req (when (:req r) (at (:req r)))
        ;; What the answer has to come after: the request, or the tester's
        ;; report when the tester applies and reported after the request.
        anchor (cond
                 (not req) nil
                 (not tester?) (:req r)
                 (nil? (:report r)) nil
                 (> (:report r) (:req r)) (:report r)
                 :else (:req r))
        anchor-row (when anchor (at anchor))
        anchor-at (:created_at anchor-row)
        ;; Failures the tester found are released only by the supervisor's
        ;; review, never by a pass merely ending (session-window-debug: the
        ;; branch shipped at 30 of 120 minutes with three still failing).
        open-failures? (when (and tester? anchor (= anchor (:report r)))
                         (some-> (db/fetch-one conn ["SELECT data FROM events WHERE id = ?" anchor])
                                 :data str (json/read-str :key-fn keyword) :failing seq boolean))
        answered? (when anchor
                    (or (and (not open-failures?) (:pass r) (> (:pass r) anchor))
                        (some? (db/fetch-one conn ["SELECT 1 AS x FROM interventions
                                                     WHERE run_id = ? AND issued_by = 'supervisor'
                                                       AND kind = 'review'
                                                       AND created_at > ? LIMIT 1"
                                                    run-id anchor-at]))))]
    ;; The wait counts from what the answer has to follow: the request, or the
    ;; tester's report, so the branch has time to act on what it found.
    (let [age (double (or (:age (or anchor-row req)) 0))
          pending? (boolean (and req (not answered?)
                                 (< age (double (or max-wait-seconds 0)))))]
      (cond-> {:supervised? (some? (:supervised r)) :pending? pending?}
        ;; How long the hold has left, for the supervisor's own deadline gate.
        pending? (assoc :left-seconds (long (- (double max-wait-seconds) age))))))))

(defn minutes-since
  "Minutes since the newest note of `kind` on this run, or since the run's
  first note when there is none, as a double; nil for a run with no notes.
  For the supervisor's check-in: a run that churns without tripping any
  counter still gets a look after a while (ctb-r1 interleaved-vigenere)."
  [conn run-id kind]
  (some-> (db/fetch-one conn ["SELECT (julianday('now') - julianday(COALESCE(
                                 (SELECT MAX(created_at) FROM events WHERE run_id = ? AND kind = ?),
                                 (SELECT MIN(created_at) FROM events WHERE run_id = ?)))) * 1440.0 AS m"
                               run-id (name kind) run-id])
          :m double))

(defn notes-since
  "Notes of any of `kinds` on this run created at or after `since` (an ISO
  instant), oldest first, each its parsed data with :kind beside it."
  [conn run-id kinds since]
  (when (seq kinds)
    (into []
          (keep (fn [row]
                  (try (assoc (json/read-str (str (:data row)) :key-fn keyword)
                              :kind (:kind row))
                       (catch Throwable _ nil))))
          (db/fetch conn (into [(str "SELECT kind, data FROM events
                                      WHERE run_id = ? AND created_at >= ? AND kind IN ("
                                     (str/join ", " (repeat (count kinds) "?"))
                                     ") ORDER BY id")
                                run-id (str since)]
                               (map name kinds))))))

(def ^:private record-tables
  "The tables holding a run's account of itself, and how each one names its
  run. Ordered so an FTS mirror goes before the rows it indexes — deleted the
  other way round, the subquery that finds the rowids has nothing left to find
  and the index keeps ranking against nothing."
  [["DELETE FROM failures_fts WHERE rowid IN
       (SELECT id FROM failures WHERE run_id IN (%s))" :fts]
   ["DELETE FROM shared_artifacts_fts WHERE rowid IN
       (SELECT id FROM shared_artifacts WHERE run_id IN (%s))" :fts]
   ["DELETE FROM turns WHERE run_id IN (%s)" :rows]
   ["DELETE FROM artifacts WHERE run_id IN (%s)" :rows]
   ["DELETE FROM shared_artifacts WHERE run_id IN (%s)" :rows]
   ["DELETE FROM failures WHERE run_id IN (%s)" :rows]
   ["DELETE FROM gate_firings WHERE run_id IN (%s)" :rows]
   ["DELETE FROM messages WHERE run_id IN (%s)" :rows]
   ["DELETE FROM interventions WHERE run_id IN (%s)" :rows]
   ["DELETE FROM events WHERE run_id IN (%s)" :rows]])

(def ^:private finished-before
  "Runs that ended before the cutoff. `status != 'running'` AND a non-null
  `ended_at`, the same pair prune-finished! uses: a row that says it is
  running is either live or a leftover reconcile-orphans! has not seen yet,
  and neither is safe to strip."
  "SELECT id FROM runs WHERE status != 'running' AND ended_at IS NOT NULL
     AND ended_at < ?")

(defn prune-run-record!
  "Delete the RECORD of runs that ended before `cutoff`: turns, artifacts,
  failures, gate firings, branch messages, interventions and events.

  The `runs` and `branches` rows survive. What is left is an index — this run
  existed, it ended this way, at this time — without the bulk, which is a
  strictly better thing to have than a deleted row when somebody asks what
  happened six months ago.

  DESTRUCTIVE, and off unless an operator turns it on. RFC-009's central
  property is that a resume rebuilds branch state by replay and that a crashed
  run stays inspectable; this ends both for the runs it touches. It exists
  because `events/prune-finished!` addressed only half of provenance R2-11 and
  the other four tables grew forever in the one shared file — but a default
  that quietly discarded the record would be the wrong reading of the same
  finding.

  Returns the number of runs whose record was removed."
  [conn cutoff]
  (let [ids (mapv :id (db/fetch conn [finished-before cutoff]))]
    (when (seq ids)
      (let [placeholders (str/join ", " (repeat (count ids) "?"))]
        (db/with-writer
          (doseq [[sql _] record-tables]
            (db/execute! conn (into [(format sql placeholders)] ids))))))
    (count ids)))

(defn prune-finished!
  "Delete the events rows of runs that ended before `cutoff` (an ISO-8601
  timestamp). Events are a tail buffer for the live run — their only readers
  are the live tail and last-progress-at — and every kind that matters is
  also written to a durable table (turns, artifacts, failures,
  gate_firings). Nothing pruned them, so the one shared DB file grew
  without bound (provenance R2-11). The sweep runs on run start, not at finish:
  a tailing client still reads a just-finished run's events to see the
  :run-finished entry — that is how it learns the run ended — so events
  ride out a retention window (gates.edn :retention :events-hours) and go
  after that."
  [conn cutoff]
  (db/with-writer
    (db/execute! conn
                 ["DELETE FROM events WHERE run_id IN
                    (SELECT id FROM runs
                      WHERE status != 'running' AND ended_at IS NOT NULL
                        AND ended_at < ?)"
                  cutoff])))
