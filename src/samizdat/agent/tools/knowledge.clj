;; samizdat - a self-hosting agentic harness
;; License: GPL-3.0-or-later

(ns samizdat.agent.tools.knowledge
  "Long-term memory tools: remember a fact, recall it by search.

  Both are :neutral on purpose — same reasoning as the task board and
  fetch_artifact. Recording a memory is bookkeeping; the fact it stores was
  established by whatever turn produced it, and that turn already got its
  credit. Charging recall would be worse: reading your own notes back is not
  progress, and a run that searches before every claim would farm the
  counter."
  (:require [clojure.string :as str]
            [samizdat.agent.gates :as gates]
            [samizdat.agent.gitdiff :as gitdiff]
            [samizdat.lexicon :as lexicon]
            [samizdat.agent.tools.base :as base]
            [samizdat.basis :as basis]
            [samizdat.security.flow :as flow]
            [samizdat.store.evidence :as evidence]
            [samizdat.store.journal :as journal]
            [samizdat.store.knowledge :as knowledge]
            [samizdat.store.logsearch :as logsearch]
            [samizdat.prompt :as prompt]))

(defn- msg [ctx] (prompt/render "memory-tool" ctx))

(def ^:private usage (delay (msg {:usage true})))

(defn- short-run
  "A run id cut to the prefix fetch_turn takes."
  [run-id]
  (let [n (long (:run-chars (gates/threshold :log-recall)))
        r (str run-id)]
    (subs r 0 (min n (count r)))))

(defn- source-line
  "Where a memory was written from, as the fetch_turn call that opens it, or
  nil when the row does not say. A memory is a claim about turns; naming them
  lets a reader check the claim in one call instead of trusting it."
  [{:keys [run_id source_branch source_turn_from source_turn_to]}]
  (when (and run_id source_branch source_turn_from)
    (prompt/render "log-recall"
                   {:source true :run (short-run run_id) :branch source_branch
                    :turn source_turn_from
                    :to (when (and source_turn_to (not= source_turn_to source_turn_from))
                          source_turn_to)})))

(defn log-hits
  "Past runs' turns matching `query`, as the reader sees them; [] when
  gates.edn :log-recall is off or the search cannot run. `over` replaces
  the gate's :limit and :snippet-tokens (the opening block's own). A hit from a branch
  that carried a flow label keeps its pointer and loses its text: recall
  shows these unasked, and the label is taken by opening the turn, not by
  searching."
  [{:keys [conn run-id]} query & [over]]
  (let [{:keys [enabled? limit snippet-tokens]} (merge (gates/threshold :log-recall) (into {} (remove (comp nil? val)) over))]
    (if-not (and enabled? conn (pos? (long (or limit 0))))
      []
      (->> (try (logsearch/search conn {:query query :exclude-run run-id
                                        :limit limit :snippet-tokens snippet-tokens})
                (catch Throwable _ []))
           (mapv (fn [{:keys [run_id branch_id turn tool_name created_at snippet]}]
                   {:run (short-run run_id) :run-id run_id :branch branch_id :turn turn :tool tool_name
                    :date (or (re-find #"^\d{4}-\d{2}-\d{2}" (str created_at)) (str created_at))
                    :snippet (str/trim (str/replace (str snippet) #"\s+" " "))
                    :withheld (some? (flow/encode (flow/label-at-rest conn run_id branch_id)))}))))))

(defn opening-log
  "The past turns closest to `problem`, for the run's opening: {:block
  :turns}, or nil when there are none or gates.edn :log-recall
  :opening-limit is 0. In the opening because a model that never calls
  recall never sees a hit it has to ask for (GLM made no recall call in
  any measured run, evals/memory), and because the lean style sends no
  per-turn context block. Built before the run row exists, so there is
  nothing of the run itself to leave out. :turns names what was shown,
  whole run ids, for the caller to journal."
  [conn problem]
  (let [{:keys [enabled? opening-limit opening-snippet-tokens]} (gates/threshold :log-recall)]
    (when (and enabled? (pos? (long (or opening-limit 0))))
      (when-let [hits (not-empty (log-hits {:conn conn} problem
                                           {:limit opening-limit
                                            :snippet-tokens opening-snippet-tokens}))]
        {:block (str/trim (prompt/render "log-recall" {:hits hits :opening true}))
         :turns (mapv (fn [h] {:run (:run-id h) :branch (:branch h) :turn (:turn h)}) hits)}))))

(defn- memory-line
  "One memory as the model reads it, with the two numbers that say why it is
  ranked where it is. A list that hid its own ordering would be asking the
  model to trust it; showing the standing and the record lets the model judge
  a memory the way the ranking did."
  ([m] (memory-line m nil nil))
  ([m this-run] (memory-line m this-run nil))
  ([m this-run delivery]
   (str (:id m) " [" (:kind m) "]"
        (when-let [s (:salience m)] (format " s%.2f" (double s)))
        ;; Where the TEXT stage put it, when there was one. A high standing
        ;; beside a distant match is a memory the record lifted, not the
        ;; words — and that is the one to read with the most suspicion when
        ;; it pulls toward something other than the task (karamazov-sb3j).
        (when-let [r (:text-rank m)] (str " m" r))
        (let [w (or (:success_count m) 0) f (or (:failure_count m) 0)]
          (when (pos? (+ w f)) (str " " w "✓/" f "✗")))
        " " (:content m)
        ;; A COMPLETION CLAIM FROM ANOTHER RUN IS NOT AUTHORITY OVER THIS ONE.
        ;; It was true of a tree that no longer exists, or it was never true —
        ;; run cc88a760 recalled two such claims from FAILED runs and a worker
        ;; concluded its part was already done. The claim still shows, because
        ;; it is often the useful hint that the work has a history; what it no
        ;; longer does is settle the question (karamazov-mjb).
        (when (and this-run
                   (:run_id m)
                   (not= (str (:run_id m)) (str this-run))
                   (knowledge/completion-claim?
                    (:content m) (lexicon/wordlist :completion-claim)))
          (str "\n    ↳ " (prompt/prompt "memory-stale-completion")))
        (source-line m)
        (when delivery
          (msg (assoc delivery :status-change true))))))

(defn- unverified-completion?
  "Whether this memory claims the work is finished while the branch has changed
  nothing on disk.

  Both halves required. A memory that merely records a FINDING is not gated —
  a supervisor writing down what it diagnosed has no diff and should not need
  one. What is gated is a claim about the tree made by a branch the tree does
  not corroborate.

  Fails OPEN: when git cannot answer, `changed-files` returns nil, which is
  \"cannot tell\" and not \"nothing changed\". Refusing on an unknown would
  block honest memories on any checkout without git."
  [{:keys [root git-baseline]} content]
  (boolean (and (knowledge/completion-claim?
                 content (lexicon/wordlist :completion-claim))
                (when (and root git-baseline)
                  (let [changed (gitdiff/changed-files root git-baseline)]
                    (and (some? changed) (empty? changed)))))))

(defmethod base/run-tool "remember" [{:keys [branch conn] :as ctx}]
  (if-let [miss (base/missing ctx :content)]
    (base/malformed branch (str miss "\n\n" @usage))
    ;; Episodic unless it says it is a rule: the memory trap (2611.07554v1)
    ;; found 69-94% of notes stating a standing rule from one occasion.
    (let [kind (or (base/arg ctx :kind) "episodic")
          content (base/arg ctx :content)
          ;; WHAT IT RESTS ON (karamazov-0e2c.12): turns, artifacts, tasks
          ;; or memories it names, each of which must be in the record.
          cited (basis/refs (base/arg ctx :basis))
          bad (when (seq cited) (seq (basis/unresolved ctx cited)))]
      (cond
        bad (base/malformed branch (basis/refusal bad))
        :else
      (if (unverified-completion? ctx content)
        ;; GROUND TRUTH, and it is the only memory the harness can check.
        ;; Prototyping in eval is not finishing, and a "settled and verified"
        ;; recorded off an empty diff is the exact poison that told run
        ;; cc88a760's worker its part was already done (karamazov-mjb).
        (base/fail branch (prompt/prompt "memory-unverified"))
        (let [evidence-items (mapv #(update % :source-type keyword)
                                   (or (base/arg ctx :evidence) []))
              premises (or (base/arg ctx :premises) [])
              _ (doseq [item evidence-items] (evidence/validate! item))
              id (knowledge/remember!
                  conn {:content content
                        :kind kind
                        :confidence (some-> (base/arg ctx :confidence) str parse-double)
                        :run-id (:run-id ctx)
                        :origin :agent
                        :evidence? (boolean (or (seq evidence-items) (seq premises) (seq cited)))
                        ;; WHY you believe it, not just that you do. A memory
                        ;; with no recorded origin can only be deleted later,
                        ;; never reconsidered — and the next run cannot judge a
                        ;; claim whose evidence went unrecorded (karamazov-oov).
                        :cause (let [why (some-> (base/arg ctx :cause) str not-empty)]
                                 (if (seq cited)
                                   (str (or why "") (when why " ") "[basis: " (clojure.string/join ", " cited) "]")
                                   why))
                        ;; What this branch had read goes with it, into later
                        ;; runs too.
                        :flow (flow/carried ctx)
                        ;; And where it was written from (karamazov-4dn8.3).
                        :source {:branch (:id branch) :from (:turn ctx) :to (:turn ctx)}})
              _ (doseq [item evidence-items] (evidence/add! conn id item))
              _ (doseq [premise premises] (evidence/add-premise! conn id premise))
              row (knowledge/get-by-id conn id)]
          (if (knowledge/quarantined? row)
            (base/fail branch (prompt/render "memory-directive"
                                             {:reason (knowledge/quarantine-reason row)}))
            (base/ok branch (msg {:remembered true :id id :kind kind
                                  :content (:content row)})))))))))

(defmethod base/run-tool "outcome" [{:keys [branch conn] :as ctx}]
  ;; The axis that makes memory a loop rather than a list. Kind, use and
  ;; recency all measure whether a memory gets READ; only this measures
  ;; whether reading it HELPED.
  (if-let [miss (base/missing ctx :id)]
    (base/malformed branch (str miss "\n\n" @usage))
    (let [id (str (base/arg ctx :id))
          worked? (contains? #{"true" "yes" "1"} (str/lower-case (str (base/arg ctx :worked))))]
      (if-not (knowledge/get-by-id conn id)
        (base/fail branch (msg {:no-memory true :id id}))
        (do (knowledge/record-outcome! conn id worked?)
            (base/ok branch (msg {:outcome-recorded true :id id :worked worked?})))))))

(defmethod base/run-tool "retire" [{:keys [branch conn] :as ctx}]
  ;; WITHDRAWING A BELIEF, which is different from deleting a note. `forget`
  ;; is for noise; this is for something that turned out to be WRONG, and the
  ;; difference matters to whoever comes next: the row stays readable with its
  ;; cause and the reason it fell, so the same wrong idea is not rediscovered
  ;; from scratch. It stops being recalled either way.
  (if-let [miss (base/missing ctx :id)]
    (base/malformed branch (str miss "\n\n" @usage))
    (let [id (str (base/arg ctx :id))
          reason (some-> (base/arg ctx :reason) str not-empty)]
      (cond
        (nil? (knowledge/get-by-id conn id))
        (base/fail branch (msg {:no-memory true :id id}))

        (nil? reason)
        (base/malformed branch (msg {:retire-needs-reason true :id id}))

        :else
        (if (knowledge/retire! conn id {:reason reason})
          (base/ok branch (msg {:retired true :id id :reason reason}))
          (base/fail branch (msg {:already-retired true :id id})))))))

(defmethod base/run-tool "forget" [{:keys [branch conn] :as ctx}]
  (if-let [miss (base/missing ctx :id)]
    (base/malformed branch (str miss "\n\n" @usage))
    (if (pos? (knowledge/forget! conn (base/arg ctx :id)))
      (base/ok branch (msg {:forgot true :id (base/arg ctx :id)}))
      (base/fail branch (msg {:no-memory true :id (base/arg ctx :id)})))))

(defn- delivery [ctx row]
  (evidence/status-change (:conn ctx) (:id row)
                         (evidence/status (:conn ctx) (:id row)
                                            {:check-file (evidence/file-checker (:root ctx))})))

(defn- deliver! [conn row delivery]
  (evidence/record-delivery! conn (:id row) (:status delivery)))

(defmethod base/run-tool "recall" [{:keys [branch conn] :as ctx}]
  (if-let [id (base/arg ctx :id)]
    (if-let [row (knowledge/get-by-id conn id)]
      (let [_ (flow/receive! ctx [(:flow row)] "recall")
            explanation (evidence/explain conn id {:check-file (evidence/file-checker (:root ctx))})
            delivery (delivery ctx row)
            _ (deliver! conn row delivery)
            explained? (or (seq (:evidence explanation)) (seq (:premises explanation)))]
        (base/ok branch (cond-> (memory-line row (:run-id ctx) delivery)
                          explained? (str "\n" (msg (assoc explanation :explanation true))))))
      (base/fail branch (msg {:no-memory true :id id})))
    (if-let [miss (base/missing ctx :query)]
      (base/malformed branch (str miss "\n\n" @usage))
      (let [rows (knowledge/recall conn (base/arg ctx :query))
            hits (log-hits ctx (base/arg ctx :query))
            ;; WHAT WAS ASKED AND WHAT CAME BACK (karamazov-ei6t.2). Recall was
            ;; called exactly twice per run in each of three live runs of 167,
            ;; 203 and 219 turns, and nothing recorded what it returned — so a
            ;; memory returned and ignored and a memory never returned looked
            ;; identical in the record, and the question "is recall unused
            ;; because it is unknown, or because it is useless?" had no
            ;; evidence either way.
            ;;
            ;; The ids are kept so the NEXT turn can be read against them: that
            ;; is the half that decides whether recall is worth anything, and
            ;; it is the half a count alone cannot answer.
            _ (when (and conn (:run-id ctx))
                (try
                  (journal/note! conn (:run-id ctx) :recall
                                 {:branch-id (:id branch)
                                  :data {:query (str (base/arg ctx :query))
                                         :returned (count rows)
                                         :log-hits (count hits)
                                         :ids (mapv :id rows)
                                         :live (knowledge/live-count conn)
                                         :turn (:turn ctx)}})
                  (catch Throwable _ nil)))]
        ;; Reading them takes what their writers had read.
        (flow/receive! ctx (map :flow rows) "recall")
        (base/ok branch
                 (str
                 (cond
                   (seq rows)
                   (str/join "\n" (map (fn [row]
                                         (let [d (delivery ctx row)]
                                           (deliver! conn row d)
                                           (memory-line row (:run-id ctx) d)))
                                       rows))

                   ;; WHICH KIND OF NOTHING. An empty store and a missed query
                   ;; call for opposite actions — write it down, or search
                   ;; again — and reading the same is how a model concludes a
                   ;; thing was never recorded when its wording was just wrong
                   ;; (karamazov-13w).
                   (= :empty (knowledge/recall-status conn (base/arg ctx :query)))
                   (msg {:store-empty true})

                   :else
                   (msg {:no-match true :query (base/arg ctx :query)
                         :live (knowledge/live-count conn)}))
                 ;; The log after the memories: what earlier runs did, for
                 ;; the question no memory was written to answer.
                 (when (seq hits)
                   (prompt/render "log-recall" {:hits hits}))))))))
