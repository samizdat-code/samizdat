;; samizdat - a self-hosting agentic harness
;; SPDX-License-Identifier: GPL-3.0-or-later
;;
;; The agentic loop's cells — dynamically loaded from resources, NOT compiled
;; into src. Each is a thin cell over a named step in samizdat.agent.loop, so
;; the cell layer is policy (wiring, docs, effects) and the step logic it calls
;; is core infrastructure. This file is loaded at runtime by samizdat.cells;
;; edit it and reload to change the loop's behavior without recompiling.
;;
;; The workflow data map carries {:branch :turn} plus per-turn products
;; (:call :parsed :signals :said :result :tool :verdict); resources carry the
;; run ctx ({:conn :run-id :config :llm-adapter :llm-config :max-turns}).
;; Naming is load-bearing: :llm/*, :tool/*, :journal/*, :gate/* are what
;; glob-scoped interceptors match on.
(ns cells.loop
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [mycelium.cell :as cell]
            [samizdat.agent.budget :as budget]
            [samizdat.agent.compaction :as cmp]
            [samizdat.agent.gitdiff :as gitdiff]
            [samizdat.agent.gates :as gates]
            [samizdat.store.tasks :as tasks]
            [samizdat.agent.infer :as infer]
            [samizdat.agent.instructions :as instr]
            [samizdat.agent.loop :as turn]
            [samizdat.agent.reflect :as reflect]
            [samizdat.agent.revise :as revise]
            [samizdat.agent.roles :as roles]
            [samizdat.agent.state :as state]
            [samizdat.cancel :as cancel]
            [samizdat.memory.links :as links]
            [samizdat.prompt :as prompt]
            [samizdat.store.journal :as journal]
            [samizdat.store.knowledge :as knowledge]
            [samizdat.store.runs :as runs]))

;; THE SHAPES. :input is what a cell REQUIRES upstream to have produced and
;; :output is what it lets downstream rely on; mycelium walks every path from
;; :start accumulating outputs and refuses a manifest where a required input is
;; not among them. Declare only what the handler actually reads and writes —
;; malli maps are open, so a cell that names three keys still receives the
;; twenty the turn carries.
;;
;; Optional means "this cell copes with it missing", not "usually there". Each
;; one below is optional for a reason worth reading before tightening it: the
;; key arrives on some incoming edges and not others, or a manifest that is not
;; loop.edn reaches this cell by another route.
;;
;; Two things mycelium does not model, so do not expect it to catch them:
;; a cell that REMOVES a key (:loop/route dissocs the per-turn products on
;; :continue), and a key's meaning as opposed to its presence.
(cell/defcell :loop/assemble
  {:doc "Open the turn: capture the before-snapshot the settle step compares
        against, normalize the role/live/reasoning request context once for
        measurement and dispatch, and run the explore-prologue release valve on a branch whose role
        can write."
   :pure true
   :requires []
   :input  [:map [:branch :map] [:turn :int]]
   :output [:map [:branch :map] [:before :map] [:request-ctx :map]]}
  (fn [ctx {:keys [branch turn] :as data}]
    (assoc data
           :before branch
           :request-ctx (turn/request-context ctx branch)
           ;; The explore/build clock is a writer's: a role that cannot write
           ;; (the supervisor, the tester) has no build phase to be pushed
           ;; into, and was told to make edits it may not make. The same rule
           ;; as gates.edn :prologue-cap.
           :branch (if (roles/may-use? (:role branch) "write_file")
                     (turn/phase-valve branch turn)
                     (assoc branch :current-turn turn)))))

(cell/defcell :budget/admit
  {:doc "Reserve this call's worst case against the run's token budget before
        it is made: the shared prepared request's complete structured input,
        plus its reserved output times gates.edn :token-budget :output-factor.
        When spend, plus what calls in flight hold, plus this one would pass
        the budget, the call is not made and the turn routes to its end as over
        budget (karamazov-05z0.3). A run with no budget reserves nothing."
   :effects [:db]
   :requires [:conn :llm-config :run-id :token-budget]
   :input  [:map [:branch :map] [:request-ctx {:optional true} :map]]
   :output [:map [:reserved {:optional true} :int]
            [:over-budget? {:optional true} :boolean]]}
  (fn [{:keys [conn run-id token-budget] :as ctx} {:keys [branch request-ctx] :as data}]
    (let [p (gates/threshold :token-budget)]
      (if-not (and token-budget conn run-id (:reserve? p))
        (dissoc data :reserved)
        (let [request-context (or request-ctx (turn/request-context ctx branch))
              llm-config (:llm-config request-context)
              preparation (infer/prepare
                           (assoc-in request-context [:llm-config :max-tokens]
                                     (or (:max-tokens llm-config)
                                         (:fallback-max-tokens p)))
                           (infer/of-branch branch) {:attempt 1 :fit? true})
              ask (budget/estimate (:accounting preparation) p)
              spent (or (:total-tokens (journal/run-usage conn run-id)) 0)]
          (if (budget/reserve! run-id spent token-budget ask)
            (assoc data :reserved ask)
            (-> (dissoc data :reserved) (assoc :over-budget? true))))))))

(cell/defcell :llm/infer
  {:doc "One model call, retried once at a doubled budget when the response hit
        the token cap before emitting a tool call. Produces :call {:ok
        :response} or {:ok false :error :reason} — provider failures and local
        request refusals are data, never exceptions. Gives back what
        :budget/admit reserved, plus any retry delta, except for an attempt
        that reported no usage, which keeps its own reservation as its price."
   :effects [:net :db]
   :requires [:run-id]
   :input  [:map [:branch :map] [:reserved {:optional true} :int]
            [:request-ctx {:optional true} :map]]
   :output [:map [:call [:map [:ok :boolean]]]]}
  (fn [{:keys [run-id] :as ctx} {:keys [branch reserved request-ctx] :as data}]
    (let [request-context (or request-ctx (turn/request-context ctx branch))
          request-context (cond-> request-context
                            reserved (assoc :budget-reservation
                                            {:ask reserved
                                             :output-factor (:output-factor
                                                             (gates/threshold :token-budget))}))
          call (try (turn/call-model request-context branch)
                    ;; call-model returns a failure as data; this is for
                    ;; the bug that throws, so it cannot keep the slot.
                    (catch Throwable e
                      (when reserved (budget/release! run-id reserved true))
                      (throw e)))]
      ;; Settle each attempt against its own response. A failed call returned
      ;; nothing to bill; an unpriced response keeps its reservation as cost.
      (when reserved
        (budget/release! run-id reserved
                         (if (contains? call :retry-initial-priced?)
                           (:retry-initial-priced? call)
                           (or (not (:ok call))
                               (some? (get-in call [:response :usage]))))))
      (when-let [delta (:reserved-delta call)]
        (let [priced? (or (not (:ok call))
                          (some? (get-in call [:response :usage])))]
          (if-let [full-ask (:retry-full-ask call)]
            (budget/release! run-id delta priced? full-ask)
            (budget/release! run-id delta priced?))))
      (assoc (dissoc data :reserved) :call call))))

(cell/defcell :llm/parse
  {:doc "Fold the response into the branch: parse the fence, record mechanics
        signals, append what the assistant actually said. On a provider failure
        this passes the data through untouched for the error route."
   :pure true
   :requires [:llm-config]
   :input  [:map [:branch :map] [:call :map] [:turn :int]]
   ;; PER-TRANSITION, because the two halves of the docstring are two shapes.
   ;; On :provider-error the handler returns `data` untouched and adds nothing
   ;; — declaring the parse products here would tell :loop/no-call it may rely
   ;; on keys that route never produced.
   :output [:per-transition
            {:provider-error [:map]
             :no-call [:map [:branch :map] [:parsed :any]
                       [:signals :any] [:said :any]]
             :tool    [:map [:branch :map] [:parsed :any]
                       [:signals :any] [:said :any]]}]}
  (fn [ctx {:keys [branch call turn request-ctx] :as data}]
    (if-not (:ok call)
      data
      (let [{:keys [llm-config]} (or request-ctx (turn/request-context ctx branch))
            {:keys [branch parsed signals said]}
            (turn/absorb-response branch (:response call) turn
                                  (or (:context-window llm-config) (:max-context llm-config)))]
        (assoc data :branch branch :parsed parsed :signals signals :said said)))))

(cell/defcell :loop/provider-error
  {:doc "A provider failure or local request refusal is not the branch's fault:
        journal it as neutral. Context-window reasons squeeze the next render
        without appending a message; other failures tell the branch to retry."
   :effects [:db]
   :requires []
   :input  [:map [:branch :map] [:turn :int] [:call :map]]
   :output [:map [:branch :map]]}
  (fn [ctx {:keys [branch turn call] :as data}]
    (assoc data :branch (turn/provider-error-step ctx branch turn
                                                  (:error call) (:reason call)))))

(cell/defcell :loop/no-call
  {:doc "The response carried no usable tool call: say exactly what was wrong,
        journal the turn as mechanics, and make the next request start
        mid-fence so prose is not an available reply."
   :effects [:db]
   :requires []
   ;; :parsed/:signals/:said arrive on :llm/parse's :no-call transition, which
   ;; is the only edge loop.edn routes here — but no-call-step reads them out
   ;; of a map it builds and tolerates nils, and a manifest may reach this cell
   ;; from elsewhere, so they are declared rather than required.
   :input  [:map [:branch :map] [:turn :int] [:call :map]
            [:parsed {:optional true} :any]
            [:signals {:optional true} :any]
            [:said {:optional true} :any]]
   :output [:map [:branch :map]]}
  (fn [ctx {:keys [branch turn parsed signals said call] :as data}]
    (assoc data :branch (turn/no-call-step ctx branch turn
                                           {:parsed parsed :signals signals
                                            :said said :response (:response call)}))))

(defn- load-instructions
  "Pin the instruction file of every directory this call touched for the
  first time (gates.edn :instructions). The call's own result is not in the
  tape yet, so the file lands just before it, where a claimed task's
  statement lands too."
  [{:keys [root]} parsed branch]
  (let [p (gates/threshold :instructions)
        paths (instr/touched-paths parsed p)]
    (if (or (nil? root) (empty? paths))
      branch
      (let [{:keys [found seen]} (instr/pending root paths (:instructions-seen branch) p)]
        (-> (reduce (fn [b f] (update b :messages conj (instr/pin-message f))) branch found)
            (assoc :instructions-seen seen))))))

;; The read's linked memories ride its result, where the probe put them: the
;; model is reading that file, and a separate turn before the result would read
;; as unprompted. Not pinned: compaction may fold it like any read. Every call of
;; the reply counts — a batch of reads arrives as one result — and a file read
;; through shell or eval counts as much as one read with read_file.
(defn- link-memories
  "Append to a successful result the live memories about the files this
  reply's calls read and the files they import, that this branch has not been
  shown (gates.edn :memory-links)."
  [{:keys [root conn]} parsed {:keys [branch result] :as out}]
  (let [{:keys [enabled? tools clip-chars mark-changed?] max-n :max :as p} (gates/threshold :memory-links)
        calls (concat (map (fn [o] {:name (:tool o) :args (:args o)}) (:batched-calls result))
                      [parsed])
        paths (when (and enabled? root conn
                         (string? (:result result))
                         (not (#{:failure :mechanics} (:category result))))
                (->> calls
                     (filter #(contains? (set tools) (str (:name %))))
                     (mapcat #(links/read-paths root % p))
                     distinct vec))
        shown (set (:memory-links-seen branch))
        fresh (when (seq paths)
                (let [mems (knowledge/live conn)]
                  (->> paths
                       (mapcat #(links/linked mems root % p))
                       (reduce (fn [acc m] (if (some #(= (:id m) (:id %)) acc) acc (conj acc m))) [])
                       (remove #(shown (:id %)))
                       (take max-n))))]
    (if (empty? fresh)
      out
      (let [clip (fn [s] (let [s (str/replace (str s) #"\s+" " ")]
                           (if (> (count s) clip-chars) (str (subs s 0 clip-chars) "…") s)))
            ;; A memory written before its file's last commit is marked: the
            ;; code moved after it was said (karamazov-oxmb). One git call per file.
            commit-of (memoize #(gitdiff/last-commit-instant root %))
            changed? (fn [m] (boolean (and mark-changed? (:about m)
                                           (links/changed-since? (:created_at m) (commit-of (:about m))))))
            lines (mapv (fn [m] {:id (:id m) :kind (:kind m) :text (clip (:content m)) :changed (changed? m)})
                        fresh)
            text (prompt/render "memory-links"
                                {:paths (str/join ", " paths)
                                 :lines lines
                                 :any-changed (boolean (some :changed lines))})]
        (-> out
            (update-in [:result :result] str "\n\n" (str/trim text))
            (update :branch assoc :memory-links-seen (into shown (map :id fresh))))))))

(defn- fold-closed-task
  "Fold the task this call closed down to one line, when its span is long
  enough to be worth the cache rewrite (gates.edn :task-fold). Only a close of
  the HELD task: a close of someone's backlog row, or one the tool refused,
  leaves the held task in place and folds nothing. Nor with nothing left on the
  board, under :only-with-next?: the line left behind says what closed and not
  what it found, and a branch with no next task needs that to decide it is
  finished."
  [{:keys [conn run-id]} parsed before branch]
  (let [{:keys [enabled? min-messages carry only-with-next?]} (gates/threshold :task-fold)
        held (:task before)
        args (:args parsed)
        closed? (and enabled? held (nil? (:task branch))
                     (= "task" (:name parsed))
                     (= "close" (str (or (:action args) (get args "action"))))
                     (or (not only-with-next?) (nil? conn)
                         (some #(= "open" (str (:status %)))
                               (tasks/board conn {:run-id run-id}))))
        span (when closed? (cmp/task-span (:messages branch) (:id held)))]
    (if (and span (>= (- (second span) (first span)) min-messages))
      (let [[from to] (cmp/turn-range (subvec (vec (:messages branch)) (first span) (second span)))
            text (str "[harness] "
                      (prompt/render "task-folded"
                                     {:id (:id held) :title (:title held)
                                      :status (str (or (:status args) (get args "status") "done"))
                                      :from from :to to
                                      ;; What a person answered inside the
                                      ;; span still stands after it closes.
                                      :kept (not-empty (cmp/results-of (:messages branch) span carry))}))]
        (update branch :messages cmp/fold-task span text))
      branch)))

(cell/defcell :tool/dispatch
  {:doc "Phase policy first, then the tool, then the branch bookkeeping the
        outcome demands (outcome counters, artifact banking, repeat-failure
        escalation), then the memories linked to a file it read (gates.edn
        :memory-links), then the fold of a task the call closed, then the
        instruction file of any directory the call reached for the first
        time."
   :effects [:db :fs :proc :net]
   :requires []
   :input  [:map [:branch :map] [:turn :int] [:parsed :any]]
   :output [:map [:branch :map] [:result :any] [:tool :any]]}
  (fn [ctx {:keys [branch turn parsed] :as data}]
    (let [out (turn/tool-step ctx branch turn parsed)
          ;; An annotation on a result that already ran: if it fails, the
          ;; result goes out without it. Run da3ee90b lost every worker to it.
          out (try (link-memories ctx parsed out)
                   (catch Throwable e
                     (when (cancel/control-signal? e) (throw e))
                     (log/warn "memory links skipped:" (or (ex-message e) (str e)))
                     out))]
      (merge data (update out :branch
                          #(->> %
                                (fold-closed-task ctx parsed branch)
                                (load-instructions ctx parsed)))))))

(cell/defcell :journal/record
  {:doc "The durable record of the turn: the turn row, any artifact and its
        entry into the shared pool, any failure, any thesis. Everything a gate
        reads and everything resume replays goes through here."
   :effects [:db]
   :requires []
   ;; Everything past :branch/:turn is optional because this cell is the one
   ;; every route passes through — the provider-error and no-call paths reach
   ;; it with no :parsed and no :result, and journal-step! is written for that.
   :input  [:map [:branch :map] [:turn :int]
            [:parsed {:optional true} :any]
            [:result {:optional true} :any]
            [:tool {:optional true} :any]
            [:said {:optional true} :any]
            [:call {:optional true} :map]
            [:before {:optional true} :map]]
   ;; Returns `data`: the record is a side effect, not a product.
   :output [:map]}
  (fn [ctx {:keys [branch turn parsed result tool said call] :as data}]
    (turn/journal-step! ctx branch turn {:parsed parsed :result result
                                         :tool tool :said said
                                         :response (:response call)
                                         ;; The task held when the turn
                                         ;; STARTED, so the call that closes a
                                         ;; task is one of its turns.
                                         :task-id (:id (:task (:before data)))})
    data))

(cell/defcell :gate/settle
  {:doc "Close out the predictions this turn resolved — before the arbiter
        chooses, so a resolution closes against the gate that asked for it
        and not the one about to. Deterministic; no model in the path."
   :effects [:db]
   :requires []
   ;; :before is REQUIRED and is the point: settling a prediction compares the
   ;; branch as it entered the turn against the branch now, and only
   ;; :loop/assemble writes it. A manifest that routes around assemble settles
   ;; against nil, and this is what refuses it.
   :input  [:map [:before :map] [:branch :map] [:turn :int]
            [:parsed {:optional true} :any]]
   :output [:map [:branch :map] [:settled :map]]}
  (fn [ctx {:keys [before branch turn parsed] :as data}]
    (let [{:keys [branch closed]} (turn/settle-step ctx before branch turn
                                                    {:parsed parsed})]
      (assoc data :branch branch :settled {:turn turn :closed closed}))))

(cell/defcell :gate/arbiter
  {:doc "The single boundary: at most one steer, chosen in priority, plus the
        context block of shared artifacts and similar failures."
   :effects [:db]
   ;; The run's billed spend, read here because this cell may reach the db and
   ;; route may not (karamazov-lq57).
   :requires [:conn :run-id :token-budget]
   ;; :settled is REQUIRED and is the invariant: only :gate/settle writes it,
   ;; so a manifest that reaches the arbiter without closing this turn's
   ;; predictions first — crediting a gate with an outcome that preceded it —
   ;; is refused by the schema chain, naming the path. It used to be one cell
   ;; doing both in order, which no path-based check could see.
   :input  [:map [:settled :map] [:branch :map] [:turn :int]
            [:parsed {:optional true} :any]
            [:result {:optional true} :any]]
   :output [:map [:branch :map] [:over-budget? {:optional true} :boolean]]}
  (fn [{:keys [conn run-id token-budget] :as ctx} {:keys [branch turn parsed result] :as data}]
    (let [;; THE RUN'S TOKEN BUDGET, in every loop that runs a turn
          ;; (karamazov-lq57). It was read only at the beam's round boundary,
          ;; so a feature, team or decompose run — one "turn" to the beam —
          ;; spent without bound inside its nested loops. The sum is the
          ;; run's whole bill off the journal, the same number the beam
          ;; holds; a run with no budget pays for no query.
          ;; Plus what replies with no usage were charged (karamazov-05z0.3),
          ;; which the journal cannot sum.
          spent (when (and token-budget conn run-id)
                  (+ (or (:total-tokens (journal/run-usage conn run-id)) 0)
                     (budget/unpriced run-id)))]
      (cond-> (assoc data :branch (turn/steer-step ctx branch turn
                                                   {:parsed parsed :result result}))
        (and spent (>= spent token-budget)) (assoc :over-budget? true)))))

(cell/defcell :loop/route
  {:doc "Decide the turn's verdict: :continue (next turn), :done, :abandoned,
        or :exhausted at the turn cap. On :continue the per-turn products are
        dropped so the data map does not grow without bound. Reads only the
        branch and the configured cap — no side effects."
   :pure true
   :requires [:max-turns]
   :input  [:map [:branch :map] [:turn :int] [:over-budget? {:optional true} :any]]
   ;; :turn as well as :verdict, because the :continue branch increments it.
   ;; The dissoc of the per-turn products is invisible to mycelium — it models
   ;; what a cell ADDS, never what it drops — and that is safe here only
   ;; because :continue routes back to :start, which the walk has visited.
   :output [:map [:verdict :keyword] [:turn :int]]}
  (fn [ctx {:keys [branch turn] :as data}]
    ;; Plus whatever `extend` directives granted this branch: ctx is fixed for
    ;; the life of the run, so a raised cap has to travel on the branch
    ;; (karamazov-blt.12).
    (let [max-turns (+ (:max-turns ctx) (or (:extended-turns branch) 0))
          verdict (cond
                    (not (state/active? branch))
                    (if (:final-answer branch) :done :abandoned)

                    ;; The provider has failed this many calls in a row, each
                    ;; already retried by the client: an outage, not a bad
                    ;; turn. Ending the branch costs a retry later; going on
                    ;; cost run 3020cbca's supervisor 2810 failed calls to a
                    ;; server that was not running (karamazov-e8iw).
                    (>= (or (:consecutive-provider-errors branch) 0)
                        (gates/threshold :provider-error-limit))
                    :abandoned

                    ;; A wall no retry moves — a refused key, a model the
                    ;; endpoint does not have — ends it on the first
                    ;; (karamazov-kfnn.6).
                    (contains? (set (gates/threshold :provider-terminal-reasons))
                               (:last-provider-reason branch))
                    :abandoned

                    ;; Rate limits lift by themselves, so they get far longer.
                    (>= (or (:consecutive-rate-limits branch) 0)
                        (:limit (gates/threshold :rate-limit)))
                    :abandoned

                    ;; So do transient outages (karamazov-1fai).
                    (>= (or (:consecutive-outages branch) 0)
                        (or (:limit (gates/threshold :provider-outage)) 0))
                    :abandoned

                    ;; The run has spent its token budget (the arbiter read
                    ;; it): every loop's branch ends, nested ones included.
                    (:over-budget? data) :exhausted

                    (>= turn max-turns) :exhausted
                    :else :continue)]
      (cond-> (assoc data :verdict verdict)
        ;; An ending with NO reason is how an oversight pass came to record
        ;; `abandoned` with `ended` and `notes` both null (karamazov-n6ql): the
        ;; provider-error arm and an inactive branch with no answer set none.
        ;; Named here, where the verdict is decided, when nothing else did.
        (and (= verdict :abandoned) (nil? (:inactive-reason branch)))
        (assoc-in [:branch :inactive-reason]
                  (str/trim (prompt/render "abandoned-reason"
                                           (if (state/active? branch)
                                             {:provider-errors (+ (or (:consecutive-provider-errors branch) 0)
                                                                  (or (:consecutive-rate-limits branch) 0)
                                                                  (or (:consecutive-outages branch) 0))
                                              :wall (some-> (:last-provider-reason branch)
                                                            ((set (gates/threshold :provider-terminal-reasons)))
                                                            name)}
                                             {:status (some-> (:status branch) name)}))))

        (= verdict :continue)
        (-> (update :turn inc)
            (dissoc :before :call :parsed :signals :said :result :tool :settled :over-budget?
                    :request-ctx)
            ;; Each mycelium trace entry snapshots the whole data map — branch
            ;; message history included — so an uncapped trace grows
            ;; quadratically over a run. The journal is the durable record; the
            ;; in-data trace is a debugging window, and a window has edges.
            (update :mycelium/trace #(vec (take-last 20 %))))))))

(cell/defcell :memory/distil
  {:doc "What this task leaves behind about the PROJECT.

        Runs when a task ENDS, however it ended. A run that shipped knows how
        the project is built; a run that gave up knows what wasted its turns,
        and that is often the more valuable of the two — a gotcha recorded once
        saves every later session the turn it costs to rediscover.

        A STEP rather than an instruction. The prompt has asked the model to
        `remember` project facts for a while and produced none: 46 turns of
        live runs, zero calls. A node in the manifest runs whether or not the
        model felt like it.

        Fails safe to the data it was given: recording what was learned must
        never be able to stop a finished task from finishing."
   :effects [:net :db]
   :requires [:conn :run-id :llm-adapter :llm-config]
   :input  [:map [:branch :map]]
   ;; Returns the data it was given — see "fails safe" above.
   :output [:map]}
  (fn [ctx {:keys [branch] :as data}]
    (reflect/distil-task! ctx branch)
    data))

(cell/defcell :memory/revise
  {:doc "Revise the memories this branch was shown against the trajectories
        they came from (karamazov-4dn8.4, ReHarness).

        Runs after :memory/distil, when a task ends. The DECISION is here:
        whether to revise at all (gates.edn :memory-revise :enabled?, off
        until the arena has measured it) and after which endings
        (:outcomes) — only clean ones by default, because a revision steered
        by a noisy outcome is the failure the paper reports. The mechanism
        is samizdat.agent.revise.

        Fails safe to the data it was given, like :memory/distil."
   :effects [:net :db]
   :requires [:conn :run-id :llm-adapter :llm-config]
   :input  [:map [:branch :map]]
   :output [:map]}
  (fn [ctx {:keys [branch] :as data}]
    (let [{:keys [enabled? outcomes] :as policy} (gates/threshold :memory-revise)]
      (when (and enabled?
                 (some #{(some-> (:status branch) name)} (map name outcomes)))
        (revise/revise! ctx branch policy)))
    data))

(cell/defcell :loop/finish
  {:doc "Close the run the way the verdict says: branch row, run row, and for
        an exhausted run the residual — what the branch believed it was close
        to when the budget ran out."
   :effects [:db]
   :requires [:conn :run-id]
   ;; :verdict is REQUIRED, which is the whole point of this cell: the `case`
   ;; below dispatches on it and has no default clause, so a verdict outside
   ;; #{:done :abandoned :exhausted} — a nil, or a :continue leaking through —
   ;; THROWS "No matching clause". Worth being exact about, because a throw
   ;; and a nil are handled very differently downstream: feature's `safely`
   ;; catches the first and the beam's unwrap-round-error digs into it, while
   ;; a nil would travel on as a run that quietly closed nothing.
   ;;
   ;; It took the rest of the rollout to get here. Five different cells
   ;; produce it — :loop/route, :decompose/run, :team/supervise,
   ;; :feature/route on its :ship transition, and the composed :loop/worker,
   ;; whose output samizdat derives rather than letting mycelium infer it
   ;; from end-reaching cells alone (karamazov-6y7.6).
   :input  [:map [:branch :map] [:turn :int] [:verdict :keyword]]
   :output [:map [:status :keyword]
            [:answer {:optional true} :any]
            [:residual {:optional true} :any]]}
  (fn [{:keys [conn run-id]} {:keys [branch turn verdict] :as data}]
    (case verdict
      (:done :abandoned)
      (let [status (if (:final-answer branch) :completed :abandoned)]
        (runs/close-branch! conn run-id (:id branch)
                            (:status branch) (:inactive-reason branch))
        (runs/finish-run! conn run-id status (:final-answer branch))
        (assoc data :status status :answer (:final-answer branch)))

      :exhausted
      (let [residual (state/residual branch)]
        (runs/close-branch! conn run-id (:id branch) :exhausted
                            (str "turn cap of " turn " reached"))
        (journal/note! conn run-id :residual
                       {:branch-id (:id branch) :data residual})
        (runs/finish-run! conn run-id :exhausted nil)
        (assoc data :status :exhausted :residual residual)))))
