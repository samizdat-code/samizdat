;; samizdat - a self-hosting agentic harness
;; License: GPL-3.0-or-later

(ns samizdat.agent.tools.journal
  "Reading the run's own record: fetch_artifact, fetch_turn."
  (:require
            [clojure.string :as str]
            [samizdat.agent.gates :as gates]
            [samizdat.agent.tools.base :as base]
            [samizdat.agent.context-edit :as context-edit]
            [samizdat.contracts :as contracts]
            [samizdat.security.flow :as flow]
            [samizdat.prompt :as prompt]
            [samizdat.store.db :as db]
            [samizdat.store.journal :as journal]
            [samizdat.store.runs :as runs]
            [samizdat.llm.message :as message]))

;; --- the journal, readable --------------------------------------------------

(defmethod base/run-tool "fetch_artifact" [{:keys [branch conn run-id] :as ctx}]
  ;; The ledger lists claims with ids and leaves the encodings out, so the code
  ;; costs a turn only when a branch actually wants it rather than riding in
  ;; every context block. This is what makes an id actionable.
  ;;
  ;; Deliberately :neutral, via `ok`: a lookup establishes nothing. Reporting
  ;; :success would clear the branch's consecutive-failure count and read as
  ;; progress, which is the "well-formed but useless call" failure the
  ;; progress guards exist to catch.
  (if-let [m (base/missing ctx :id)]
    (base/malformed branch m)
    (let [raw (str/trim (str (base/arg ctx :id)))
          ;; `a#` is this run's own artifacts, `s#` the shared pool a seed was
          ;; copied into — two tables, two id spaces. A bare number means the
          ;; branch's own, which is the common case. `p#` is also this run's
          ;; own artifacts — the ledger's handle for a SKETCH, same table,
          ;; different status, so the prefix survives the round trip.
          shared? (str/starts-with? raw "s#")
          own? (or (str/starts-with? raw "a#") (str/starts-with? raw "p#"))
          sketch? (str/starts-with? raw "p#")
          id (parse-long (str/replace raw #"^[aps]#" ""))
          ;; An explicit prefix is honoured exactly. A BARE number tries this
          ;; run's own artifacts and then falls back to the shared pool:
          ;; insisting on the prefix cost six of the first eleven fetches in
          ;; an observed run.
          own (when (and conn run-id id (not shared?))
                (journal/artifact-by-id conn run-id id))
          a (or own
                (when (and conn run-id id (not own?))
                  (journal/shared-artifact-by-id conn run-id id)))
          ;; Which space it actually came from, so the echoed handle matches
          ;; what the ledger showed.
          from-shared? (and a (nil? own))]
      (if-not a
        ;; :mechanics, not :failure — a lookup that finds nothing refutes
        ;; nothing; a bad id is a call made wrong.
        (base/malformed branch (str "No artifact " raw " in this run."
                          " Ids come from the settled-state block: `a#12` for"
                          " something this run established, `s#7` for something"
                          " it inherited. A run cannot reach another run's"
                          " artifacts."))
        (do
         ;; Reading it takes what its maker had read (v39).
         (flow/receive! ctx [(:flow a)] "fetch_artifact")
         (base/ok branch
            (str (if from-shared? "s#" (if sketch? "p#" "a#")) (:id a)
                 " [" (:branch_id a) " " (:kind a) "/" (:tier a) "]"
                 ;; The status travels with the encoding or a refutation reads
                 ;; as an established result. Seeded rows carry no status
                 ;; column of their own; seed-from-run! copies only confirmed
                 ;; artifacts, so saying so is accurate rather than a guess.
                 " status " (if from-shared?
                              "CONFIRMED (inherited from the seed run)"
                              (str/upper-case (str (:claim_status a))))
                 (when (:verdict a) (str ", verdict " (:verdict a)))
                 "\n\nCLAIM\n" (:claim a)
                 "\n\nENCODING\n" (:code a))))))))

(defn- fetch-turn-search [ctx query]
  (let [{:keys [branch conn run-id]} ctx
        bid (or (some-> (base/arg ctx :branch) str str/trim not-empty)
                (:id branch))
        {:keys [limit max-limit preview-chars max-query-chars max-terms]}
        (gates/threshold :journal-recall)
        limit (max 0 (min (long (or (base/arg ctx :limit) limit)) (long max-limit)))
        before (some-> (base/arg ctx :before) str str/trim parse-long)
        bounded-query (subs query 0 (min (count query) (long max-query-chars)))
        rows (mapv #(update % :preview message/strip-think-blocks)
                   (journal/search-turns conn run-id bid bounded-query
                                         {:limit limit :before before
                                          :preview-chars preview-chars
                                          :max-terms max-terms}))]
    (when (not= bid (:id branch))
      (flow/receive! ctx [(flow/encode (flow/label-of (assoc ctx :branch {:id bid})))]
                     "fetch_turn"))
    (base/ok branch
             (prompt/render "fetch-turn-results"
                            {:query (str bounded-query (when (< (count bounded-query) (count query)) "…"))
                             :branch bid :rows rows
                             :more (and (pos? limit) (= limit (count rows)))}))))

(defn- render-turn
  "One journal turn as fetch_turn shows it. `run-id` is the run it is read
  from, which names itself in the header when it is not the reader's."
  [conn run-id bid branch t & [{:keys [run-label]}]]
  (str "t" (:turn t)
       (when (or run-label (not= bid (:id branch))) (str " [" (when run-label (str run-label " ")) bid "]"))
       " " (:tool_name t)
       " → " (or (:category t) "neutral")
       (when (seq (str (:args t))) (str "\n\nARGUMENTS\n" (:args t)))
       ;; Reasoning is stripped: it is 96% of stored assistant text
       ;; and is dropped from every prior turn on the way to the
       ;; wire anyway. Reloading it here would undo that in one call.
       (when-let [said (some-> (:assistant_text t)
                               message/strip-think-blocks
                               not-empty)]
         (str "\n\n" (if run-label "WHAT WAS SAID" "WHAT YOU SAID") "\n" said))
       "\n\nRESULT\n" (:result t)
       ;; The calls this turn batched before its last (migration
       ;; v65), named: their own rows are not the turn.
       (str/trimr (prompt/render "fetch-turn-batched"
                                 ;; not-empty: an empty vector is truthy to
                                 ;; Selmer's `if`, which printed the heading
                                 ;; under every turn that batched nothing.
                                 {:calls (not-empty (journal/batched-calls
                                                     conn run-id (str (:branch_id t)) (:turn t)))}))))

(defn- fetch-past-turn
  "fetch_turn({run, turn, branch?}): a turn from ANOTHER run, the pointer
  recall's log hits hand out (karamazov-96i0). The run is named by id or a
  prefix of one; the branch may be left out when only one branch of that run
  has the turn. Reading it takes what that branch had read."
  [{:keys [branch conn] :as ctx} raw-run]
  (let [raw (str/trim (str (base/arg ctx :turn)))
        n (parse-long (str/replace raw #"^t" ""))
        ids (when conn (mapv :id (db/fetch conn ["SELECT id FROM runs WHERE id LIKE ? LIMIT 2"
                                                 (str raw-run "%")])))
        rid (when (= 1 (count ids)) (first ids))
        named (some-> (base/arg ctx :branch) str str/trim not-empty)
        hits (when (and rid n)
               (if named
                 (when-let [t (journal/branch-turn conn rid named n)] [[named t]])
                 (keep (fn [r] (when-let [t (journal/branch-turn conn rid (str (:id r)) n)]
                                 [(str (:id r)) t]))
                       (runs/branches conn rid))))]
    (if (not= 1 (count hits))
      (base/malformed branch
                      (prompt/render "fetch-turn-miss"
                                     {:past true :run raw-run :turn raw :branch named
                                      :no-run (nil? rid) :ambiguous-run (< 1 (count ids))
                                      :branches (when (and rid (nil? named) (seq hits))
                                                  (str/join ", " (map first hits)))}))
      (let [[bid t] (first hits)]
        (flow/receive! ctx [(flow/encode (flow/label-at-rest conn rid bid))] "fetch_turn")
        (base/ok branch (render-turn conn rid bid branch t
                                     {:run-label (str "run " raw-run)}))))))

(defmethod base/run-tool "fetch_turn" [{:keys [branch conn run-id] :as ctx}]
  ;; The other half of compaction. Unloading a branch's early turns to one
  ;; line each is only honest if a line can be opened again; before this,
  ;; the digest pointed at a journal the branch had no tool to read.
  ;;
  ;; :neutral for the same reason as fetch_artifact — a lookup establishes
  ;; nothing, and reporting success would clear the failure count.
  (or (when-let [problem (contracts/problem contracts/fetch-turn-contract (:args ctx))]
        (base/malformed branch problem))
  (if-let [past (and (some? (base/arg ctx :turn))
                     (some-> (base/arg ctx :run) str str/trim not-empty))]
    (fetch-past-turn ctx past)
  (if-let [query (and (nil? (base/arg ctx :turn))
                      (some-> (base/arg ctx :query) str str/trim not-empty))]
    (fetch-turn-search ctx query)
    (if-let [m (base/missing ctx :turn)]
      (base/malformed branch m)
      (let [raw (str/trim (str (base/arg ctx :turn)))
            n (parse-long (str/replace raw #"^t" ""))
            ;; An explicit :branch reads ANOTHER branch's turn — the diagnosis
            ;; affordance the run-health digest's failure exemplars point at:
            ;; the supervisor is handed "turn 3 (T0, ...)" and has to be able
            ;; to open it, or the digest points at records its reader cannot
            ;; reach. Deliberate and auditable (the fetch is itself a journalled
            ;; turn); the DEFAULT stays own-branch, so sibling isolation — what
            ;; crosses between peers is the settled-state block — still holds
            ;; unless a branch asks for a specific other turn by name.
            named (some-> (base/arg ctx :branch) str str/trim not-empty)
            bid (or named (:id branch))
            t (when (and conn run-id n)
                (journal/branch-turn conn run-id bid n))
            ;; The supervisor has no siblings to be isolated from: it watches
            ;; the run, and a bare turn it names is the implementer's. When
            ;; its own branch lacks it and exactly one other branch has it,
            ;; that one (tb21-unread raman-fitting spent a review turn on it).
            [bid t] (or (when (and (nil? t) (nil? named) conn run-id n
                                   (= "supervisor" (some-> (:role branch) name)))
                          (let [hits (keep (fn [r]
                                             (when-let [t (journal/branch-turn conn run-id (str (:id r)) n)]
                                               [(str (:id r)) t]))
                                           (remove #(= (str (:id %)) (str (:id branch)))
                                                   (runs/branches conn run-id)))]
                            (when (= 1 (count hits)) (first hits))))
                        [bid t])]
        (if-not t
          ;; :mechanics for the same reason as fetch_artifact's miss. The words
          ;; are prompts/fetch-turn-miss.md — the prose ratchet's rule.
          (base/malformed branch
                          (prompt/render "fetch-turn-miss"
                                         {:turn raw
                                          :branch bid
                                          :cross (not= bid (:id branch))}))
          (do
            ;; Another branch's turn carries what that branch had read.
            (when (not= bid (:id branch))
              (flow/receive! ctx [(flow/encode (flow/label-of (assoc ctx :branch {:id bid})))]
                             "fetch_turn"))
            (base/ok branch (render-turn conn run-id bid branch t))))))))))

(defmethod base/run-tool "context_edit" [{:keys [branch run-id args]}]
  (try
    (let [out (context-edit/edit! run-id (:id branch) branch args)]
      (base/ok out (str "context updated; revision " (:context-revision out)
                        ", head " (:context-head out)
                        ". Original turns remain available through fetch_turn.")))
    (catch clojure.lang.ExceptionInfo e
      (base/malformed branch (ex-message e)))))
