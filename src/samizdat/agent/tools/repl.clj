;; samizdat - a self-hosting agentic harness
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

(ns samizdat.agent.tools.repl
  "The REPL tools: eval, doc, complete.

  Evaluating Clojure in the live image is the primary feedback loop; these
  three methods only dispatch it. See samizdat.agent.tools.base for the
  shared result helpers and the run-tool multimethod.

  THE REDACTION BOUNDARY APPLIES HERE TOO (RFC-003 F1). `eval` runs in the
  harness process, so unlike the shell it can read the environment, the
  resolved config and the secret store directly — strictly more capability
  than the path that gets a scrubbed env and a redacted result. It had
  neither, and the security model asserted that no path from the environment
  reaches model space unredacted while its graph omitted this tool entirely.

  What redacting here does and does not buy: it closes the ACCIDENTAL leak,
  which is the realistic one — a model prints a config map while debugging and
  a provider key lands in the branch messages and the journal permanently.
  It does not stop deliberate exfiltration, because a model that wants the
  value out can encode it, and in-process execution cannot be contained from
  inside the process. That case is out of scope by design and RFC-003 says so
  rather than leaving it silently unhandled."
  (:require [clojure.string :as str]
            [samizdat.agent.source :as source]
            [samizdat.bridge :as bridge]
            [samizdat.callable :as callable]
            [samizdat.agent.gates :as gates]
            [samizdat.agent.tools.base :as base]
            [samizdat.lexicon :as lexicon]
            [samizdat.prompt :as prompt]
            [samizdat.repl :as repl]
            [samizdat.repl.reload :as reload]
            [samizdat.repl.route :as route]
            [samizdat.security.secrets :as secrets]
            [samizdat.store.journal :as journal]))

(defn- scrubbed
  "A model-bound eval payload with known secret values and credential-shaped
  strings replaced. Same function the shell path uses, so the two boundaries
  cannot drift in what they consider a secret."
  [s]
  (secrets/redact (str s) (secrets/known-values (into {} (System/getenv)))))

(defn eval-hint
  "The move that works instead of what `error` says failed, from wordlists.edn
  :eval-hints (first match), or nil (karamazov-0e2c.18)."
  [error]
  (some (fn [[pattern hint]]
          (when (try (re-find (re-pattern pattern) (str error)) (catch Throwable _ nil))
            hint))
        (try (lexicon/wordlist :eval-hints) (catch Throwable _ nil))))

(defn- gated
  "Run tool `op` with `args` for `ctx`'s branch the way a turn's call runs —
  phase refusals, then the gated run-tool (exposure, flow, approval,
  redaction) — if gates.edn :eval-bridge lists it, and a refusal naming the
  ones it does list if not. Journaled as an :eval-call on the turn that made
  it; not a turn of its own, so it moves no turn counter and no storm
  streak."
  [{:keys [branch conn run-id turn] :as ctx} op args]
  (let [allowed (set (:tools (route/bridge-policy)))
        call (assoc ctx :tool-name op :args (if (map? args) args {}) :via "eval")
        r (if-not (contains? allowed op)
            {:category :mechanics
             :result (prompt/render "bridge-refused" {:op op :tools (sort allowed)})}
            (or (base/phase-refusal call)
                ((requiring-resolve 'samizdat.agent.tools/run-tool) call)))]
    (when (and conn run-id)
      (try (journal/note! conn run-id :eval-call
                          {:branch-id (:id branch) :turn turn
                           :data {:tool op :category (name (or (:category r) :unknown))
                                  :chars (count (str (:result r)))}})
           (catch Throwable _ nil)))
    r))

(defn tool-runner
  "What a callable cell's `callable/tool` calls on `ctx`'s behalf: the gated
  path above, returning the result text or throwing the refusal or failure,
  so it fails the cell the way it fails an eval (karamazov-xn0h.8). The
  eval bridge hands it to a cell a branch calls; propose_cell runs a
  proposal's examples with it."
  [ctx]
  (fn [op args]
    (let [a (bridge/answer (gated ctx (str op) args))]
      (if (contains? a :error)
        (throw (ex-info (:error a) {:bridge/op op}))
        (:value a)))))

(defn- bridge-handler
  "What answers a call the eval's code makes through the bridge
  (karamazov-xn0h.7): a tool through `gated`, or — a \"cell\" request — a
  callable cell (karamazov-xn0h.8) whose own tool calls take that same path
  and no other. nil when the bridge is off."
  [{:keys [branch conn run-id turn] :as ctx}]
  (let [{:keys [enabled? cells?]} (route/bridge-policy)
        runner (tool-runner ctx)]
    (when enabled?
      (fn [{:keys [op args]}]
        (let [op (str op)]
          (if (and (= "cell" op) cells?)
            (let [id (:id args)
                  r (callable/invoke! (if (keyword? id) id (keyword (str id)))
                                      (:args args) runner)]
              (when (and conn run-id)
                (try (journal/note! conn run-id :eval-call
                                    {:branch-id (:id branch) :turn turn
                                     :data {:tool (str "cell " id)
                                            :category (if (:error r) "failure" "success")
                                            :chars (count (pr-str (or (:value r) (:error r))))}})
                     (catch Throwable _ nil)))
              r)
            (let [r (gated ctx op args)]
              (when (and (= "shell" op) (= :success (:category r)))
                (some-> (:ran ctx) (reset! true)))
              ;; A write the script made is the turn's progress, as the same
              ;; write by the file tool would be (ctb-r10 bun-sourcemap-leak:
              ;; :progress-stalled fired on a branch editing inside eval).
              (when (:progress? r)
                (some-> (:wrote ctx) (reset! true)))
              (bridge/answer r))))))))

(declare result-of)

(defn- reloaded
  "Run jolt.reload at `mode` scope in `ctx`'s image before its code, and say
  what happened: {:line text :stop? bool :failed? bool}. `:stop?` means the
  code must not run — the image is half-loaded, or the reload was refused.
  `code?` says whether there is code to skip, for the sentence.

  NOT IN THE HARNESS IMAGE. Its source roots are samizdat's, so a reload
  there is the hot-load guard/kernel-write? refuses; the guard would refuse
  the generated form anyway, and this says so in words that name the
  supported route instead of a rule."
  [ctx mode session timeout code?]
  (let [say (fn [m] (str/trim (prompt/render "repl-reloaded" (assoc m :skipped code?))))]
    (if (= :harness (route/image-of ctx))
      {:line (say {:harness true}) :stop? true :refused? true}
      (let [raw (route/eval-for (dissoc ctx :bridge) (reload/reload-source mode) session timeout)
            o (reload/outcome raw)
            names (fn [xs] (str/join ", " xs))
            ;; The image was found dead and started again on the way: its
            ;; definitions are gone, which the model must hear, as an eval
            ;; that restarted would tell it.
            restarted (when-let [why (:restarted raw)]
                        (str (str/trim (prompt/render "repl-restarted" {(name why) true})) "\n"))]
        (update
         (cond
          (:unavailable o) {:line (say {:unavailable true})}
          (:failed o) {:line (say {:failed (str (:failed o)) :message (:error o)
                                   :loaded (not-empty (names (:loaded o)))})
                       :stop? true :failed? true}
          (:error o) {:line (say {:broken (:error o)}) :stop? true :failed? true}
          :else {:line (say {:done true :loaded (not-empty (names (:loaded o)))
                             :one (= 1 (count (:loaded o)))})})
         :line #(str restarted %))))))

(defn- eval-vetted
  "Evaluate source that has already passed the syntax gate. `note` is the
  repair sentence when the harness closed a truncation, so the model is told
  its code was completed rather than silently corrected — an invisible repair
  teaches nothing and the next form drops the same closer."
  [{:keys [branch repl-session] :as ctx} code note]
  (let [timeout (some-> (base/arg ctx :timeout-ms) str str/trim not-empty parse-long)
        session (or (:repl-session branch) repl-session)
        restart? (contains? #{"true" "yes" "1"} (str/lower-case (str (base/arg ctx :restart))))
        prefix (if note (str "[harness] " note "\n") "")
        ;; WHICH IMAGE, decided per role by the operator's config. Everything
        ;; below is unchanged: route/eval-for answers in the same shape
        ;; repl/eval-code always did, so the redaction boundary, the syntax
        ;; gate and the timeout flag all still apply exactly as they did.
        flag (fn [k] (contains? #{"true" "yes" "1"} (str/lower-case (str (base/arg ctx k)))))
        ran (atom false)
        wrote (atom false)
        r (route/eval-for (assoc ctx :bridge (bridge-handler (assoc ctx :ran ran :wrote wrote)) :restart? restart?
                                 :wait? (flag :wait) :abort? (flag :abort)
                                 :print (some-> (gates/threshold :eval-print)
                                                (select-keys [:length :level])))
                          code session timeout)
        prefix (if-let [why (:restarted r)]
                 (str (str/trim (prompt/render "repl-restarted" {(name why) true})) "\n" prefix)
                 prefix)
        ;; An eval handed back while it runs on, and what became of it
        ;; (karamazov-6p51.5): said in one line, ahead of any result it carries.
        said (fn [m] (str "[harness] " (str/trim (prompt/render "eval-detached" m)) "\n"))]
    ;; `:ran?`: the script ran a program that succeeded, so the eval is a check
    ;; even when it also wrote (ship/unchecked-write?).
    (cond->
     (cond
      (or (:stalled r) (:busy r) (:idle r))
      (base/ok branch (str prefix (said (select-keys r [:stalled :busy :idle :seconds]))))

      (:aborted r)
      (base/ok branch (str prefix (said {:aborted (:aborted r) :stuck (:stuck? r)})
                           (some->> (:finished r) (result-of ctx "") :result)))

      (:earlier r)
      (let [e (:earlier r)]
        (update (result-of ctx prefix (dissoc r :earlier)) :result
                #(str (said {:unasked (:unasked e)}) (:result (result-of ctx "" e)) "\n\n" %)))

      (:waited r)
      (result-of ctx (str prefix (said {:waited (:waited r)})) r)

      :else (result-of ctx prefix r))
     @ran (assoc :ran? true)
     @wrote (assoc :progress? true))))

(defn form-label
  "A form's first line, cut to `limit` characters, marked when there is more."
  [text limit]
  (let [text (str/trim (str text))
        line (first (str/split-lines text))
        cut? (and limit (> (count line) limit))]
    (str (if cut? (subs line 0 limit) line)
         (when (or cut? (< (count line) (count text))) " …"))))

(defn per-form
  "Each form of a batch under its first line, with what it printed and its
  value — the way jolt-nrepl-mcp's eval shows a batch (after clojure-mcp's)."
  [forms limit]
  (str/join "\n" (for [{:keys [text out value]} forms]
                   (str "-- " (form-label text limit) "\n"
                        (when (seq out) (str (str/trimr out) "\n"))
                        "=> " value))))

(defn- result-of
  "The tool result for eval result `r`, after `prefix`."
  [{:keys [branch] :as ctx} prefix r]
  (do
    (if (:ok r)
      (base/ok branch (scrubbed (if (next (:forms r))
                                  (str prefix (per-form (:forms r)
                                                        (:label-chars (gates/threshold :eval-print))))
                                  (str prefix "=> " (:value r)
                                       (when (seq (:out r)) (str "\n" (:out r)))))))
      (assoc (base/fail branch
                        (scrubbed (str prefix "Eval error: " (:error r)
                                       (when (seq (:out r)) (str "\n" (:out r)))
                                       ;; What works instead, when the error
                                       ;; is one jolt users meet by habit.
                                       (when-let [h (eval-hint (:error r))]
                                         (str "\n\n" (prompt/render "eval-hint" {:hint h})))
                                       ;; WHICH FORM, in a batch: the ones
                                       ;; before it ran and their effects
                                       ;; stand, so the move is to fix that
                                       ;; form, not to re-run the batch
                                       ;; (karamazov-xn0h.3).
                                       (when-let [{:keys [count completed] :as f} (:form r)]
                                         (when (> count 1)
                                           (str "\n\n" (prompt/render "eval-form-failed"
                                                                      (assoc f :one-before (= 1 completed))))))
                                       ;; WHERE it ran, every time it fails.
                                       ;; A branch that cannot tell a stale
                                       ;; session from a broken file reads
                                       ;; every eval failure as a defect in
                                       ;; its own code and goes looking in the
                                       ;; file — which is exactly what run
                                       ;; f2014821 did for ten turns until a
                                       ;; supervisor pass told it otherwise
                                       ;; (karamazov-60c).
                                       (when (:where r)
                                         (str "\n\n"
                                              (prompt/render "eval-error"
                                                             {:where (:where r)
                                                              :harness (= :harness (route/image-of ctx))}))))))
             ;; Same flag run-shell carries: a timed-out eval burned its
             ;; whole budget, and the loop weights it accordingly.
             :timeout? (= "timeout" (:error-type r))))))

(defn- eval-reloading
  "The eval tool with a `reload` argument: reload first, then the code, if
  any, after the reload's sentence. A restart in the same call wins — a fresh
  image loads everything from its files and has nothing stale to reload."
  [{:keys [branch repl-session] :as ctx} mode run-code]
  (let [code (some-> (base/arg ctx :code) str str/trim not-empty)
        timeout (or (some-> (base/arg ctx :timeout-ms) str str/trim not-empty parse-long)
                    repl/default-eval-timeout-ms)
        {:keys [line stop? failed? refused?]}
        (reloaded ctx mode (or (:repl-session branch) repl-session) timeout (some? code))
        line (str line "\n")]
    (cond
      refused? (base/refusal branch line)
      stop? (base/fail branch line)
      (nil? code) (base/ok branch (str/trimr line))
      :else (update (run-code) :result #(str line %)))))

(defmethod base/run-tool "eval" [{:keys [branch] :as ctx}]
  ;; The BRANCH's session when it has one, the run's otherwise. Per-branch is
  ;; what keeps two competing branches from seeing each other's defs; the run
  ;; session remains the answer for a single-branch driver and for a resume
  ;; that rebuilt a branch without one.
  ;; Evaluate Clojure in the live harness image. REPL-first development: the
  ;; agent tries a form, sees the value and output, and iterates before
  ;; committing it to a file. :neutral — evaluating establishes nothing on its
  ;; own; a define-and-test is exploration, and progress is the file it leads
  ;; to. Defs persist across evals within a run (the session is per-run).
  (cond
    ;; Waiting on or stopping the eval this session handed back takes no code
    ;; (karamazov-6p51.5).
    (some #(contains? #{"true" "yes" "1"} (str/lower-case (str (base/arg ctx %)))) [:wait :abort])
    (eval-vetted ctx "" nil)

    ;; Reload the project's namespaces from their files first, through
    ;; jolt.reload, unless the same call restarts the image.
    (and (reload/mode (base/arg ctx :reload))
         (not (contains? #{"true" "yes" "1"} (str/lower-case (str (base/arg ctx :restart))))))
    (eval-reloading ctx (reload/mode (base/arg ctx :reload))
                    #(base/run-tool (update ctx :args dissoc :reload "reload")))

    (base/missing ctx :code)
    (base/malformed branch (base/missing ctx :code))

    :else
    ;; THE SAME GATE THE FILE TOOLS USE. An eval form is wholly authored in
    ;; this call, so nothing pre-existing can be re-parented and a dropped
    ;; closer is repaired exactly as it would be in a write_file — which is
    ;; what this path did NOT do, for no reason anyone had decided. Run
    ;; 5e8b5973 lost 2 of its first 17 turns to `Eval error: Unmatched
    ;; delimiter: )`, a message with no line, no column and no repair, for text
    ;; the harness already knew how to fix. Unrepairable source never reaches
    ;; the reader at all: it is a malformed CALL, not a failed evaluation, so
    ;; it is :mechanics with a line and a column rather than :failure with the
    ;; reader's guess at where things went wrong.
    (let [{:keys [code problem note]} (source/vet (str (base/arg ctx :code))
                                                  {:whole? true})]
      (if problem
        ;; WHICH KIND of problem, so the advice matches it. The template used
        ;; to append a delimiter hint to every refusal, including reasons that
        ;; have nothing to do with delimiters: run ace34d83 refused a bad
        ;; string escape six times and told the model about parens each time,
        ;; which is where T0 spent its last six turns.
        (base/malformed branch
                        (prompt/render "eval-syntax"
                                       {:syntax note
                                        (name (:reason problem)) true
                                        :delimiter (not= :does-not-read
                                                         (:reason problem))}))
        (eval-vetted ctx code note)))))

(defmethod base/run-tool "doc" [{:keys [branch] :as ctx}]
  (if-let [m (base/missing ctx :symbol)]
    (base/malformed branch m)
    (let [d (route/doc-for ctx (str (base/arg ctx :symbol)))]
      (if (:not-found d)
        (base/malformed branch (str "No var " (base/arg ctx :symbol) " is loaded."))
        (base/ok branch (str (:name d) "\n" (pr-str (:arglists d)) "\n\n" (:doc d)
                             (when (:file d)
                               (str "\n\n" (:file d) (when (:line d) (str ":" (:line d)))))))))))

(defmethod base/run-tool "complete" [{:keys [branch] :as ctx}]
  (if-let [m (base/missing ctx :prefix)]
    (base/malformed branch m)
    (let [ms (route/complete-for ctx (str (base/arg ctx :prefix)))]
      (base/ok branch (if (seq ms)
                   (str/join "\n" (take 50 ms))
                   (str "No symbols match " (base/arg ctx :prefix) "."))))))
