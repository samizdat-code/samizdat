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

(ns samizdat.agent.loop
  "WHAT A TURN IS MADE OF. The steps — assemble, call, absorb, dispatch,
  journal, arbitrate, steer — as public functions with nothing composing them.

  What a turn IS lives in the loop manifest, whose cells call these. This
  namespace held a `run-turn` that composed them itself, which meant there were
  two definitions of a turn and an edit to the manifest reached only one; see
  samizdat.workflow/run-turn, which is now the only composition.

  Nothing here assumes it is running alone — every write carries a branch id —
  because the beam schedules many branches through the same steps.

  THE ORDER IS LOAD-BEARING, and the manifest is where it is now written down.
  The tool runs before the arbiter, so a gate sees the state the turn produced
  rather than the state it started from. Predictions settle before new gates
  fire, so a gate cannot be credited with an outcome that preceded it. Those
  constraints are the manifest's to keep; what this namespace guarantees is
  that each step does one thing and says what it touched."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [samizdat.agent.actions :as actions]
            [samizdat.agent.code-lint :as code-lint]
            [samizdat.agent.code-metrics :as code-metrics]
            [samizdat.agent.tools.files :as files-tools]
            [samizdat.agent.tools.knowledge :as knowledge-tools]
            [samizdat.cancel :as cancel]
            [samizdat.repl.route :as route]
            [samizdat.security.exposure :as exposure]
            [samizdat.agent.arbiter :as arbiter]
            [samizdat.agent.files :as files]
            [samizdat.agent.context-rules :as context-rules]
            [samizdat.agent.corrections :as corrections]
            [samizdat.agent.compaction :as cmp]
            [samizdat.agent.gates :as gates]
            [samizdat.agent.no-call :as no-call]
            [samizdat.agent.handoff :as handoff]
            [samizdat.agent.gitdiff :as gitdiff]
            [samizdat.agent.infer :as infer]
            [samizdat.config :as config]
            [samizdat.agent.phases :as phases]
            [samizdat.agent.roles :as roles]
            [samizdat.agent.shrink :as shrink]
            [samizdat.lexicon :as lexicon]
            [samizdat.agent.state :as state]
            [samizdat.agent.storm :as storm]
            [samizdat.agent.thinking :as thinking]
            [samizdat.agent.live :as live]
            [samizdat.agent.tools :as tools]
            [samizdat.agent.skills :as skills]
            [samizdat.llm.message :as message]
            [samizdat.llm.windows :as windows]
            [samizdat.prompt :as prompt]
            [samizdat.session :as session]
            [samizdat.security.flow :as flow]
            [samizdat.store.artifacts :as artifacts]
            [samizdat.store.captures :as captures]
            [samizdat.store.executions :as executions]
            [samizdat.store.failures :as failures]
            [samizdat.store.interventions :as interventions]
            [samizdat.store.journal :as journal]
            [samizdat.store.knowledge :as knowledge]
            [samizdat.store.messages :as messages]
            [samizdat.store.runs :as runs]
            [samizdat.layers :as layers]
            [samizdat.userspace :as userspace]))

(defn max-result-chars
  "How much of one tool result the branch is shown, from gates.edn
  :context-budget. A project reading generated files needs a different number
  from one reading hand-written namespaces, which is why it is not a constant."
  []
  (:tool-result-chars (gates/threshold :context-budget)))

(def system-segments
  "The named sections the system prompt is assembled from, in reading order,
  as [frame-variable prompt-name]. Each is its own prompt — userspace
  versioned, per-model overridable, listed by the `prompt` tool — rendered
  against the same context as the frame and inserted where system.md names
  it (karamazov-o4wm.4). The overridable unit is a section, not the file:
  a per-model wording of one section is one file, not a fork of five
  hundred lines, and a pass-rate change localises to the section whose hash
  moved (see `prompt-manifest`)."
  [["structure" "system-structure"]
   ["turn" "system-turn"]
   ["tools" "system-tools"]
   ["honesty" "system-honesty"]])

(defn- chomp
  "One trailing newline off: a segment file ends the way every file does,
  and the frame's own line end follows the variable, so keeping both would
  double it. Exactly one, so a section that ends in a blank line keeps it."
  [s]
  (if (str/ends-with? s "\n") (subs s 0 (dec (count s))) s))

(defn- render-segments
  "Every segment rendered against `ctx`, keyed by its frame variable. Values
  are inserted into the frame as text and never re-parsed, so each segment
  has to render its own conditionals here, against the same context."
  [ctx]
  (into {}
        (map (fn [[k nm]] [(keyword k) (chomp (prompt/render nm ctx))]))
        system-segments))

(defn- scope-limits
  "The lean style's scope limits for the bound model family, rendered, or nil."
  [style]
  (when-let [m (:scope-limits style)]
    (let [{:keys [provider model]} (userspace/model-context)
          names (map #(str/lower-case (name (or % ""))) [provider model])
          k (some (fn [k] (when (and (not= :default k)
                                     (some #(str/starts-with? % (name k)) names))
                            k))
                  (keys m))]
      (some-> (get m (or k :default)) prompt/prompt str/trim))))

(defn system-prompt-for
  "The system prompt as ROLE sees it: the tool catalogue filtered to that
  role's surface, with optional core-plus-deferred presentation. The false
  second arity returns the full role-scoped canonical catalogue for discovery.

  Roles used to be the implementer's world plus a suffix, so a supervisor was
  handed 31 tools written for somebody building the project and its own prompt
  had to argue it back out of them — a whole paragraph explaining that its file
  tools cannot reach the harness source, which was there because this prompt
  had just told it it has file tools. Constructing the catalogue instead means
  the argument is unnecessary: a role is not shown a tool it may not call, and
  calling one anyway is refused rather than discouraged.

  The catalogue is still HAND WRITTEN prose in system.md; only WHICH entries
  appear is computed. A nil role keeps all of it, which is what a workflow
  that names no role has always had.

  The TEXT comes through the :system chain (prompt-chain.edn, LR-7), so a
  project can replace the shipped prompt outright or suppress it entirely.
  First-present-wins: a level replaces, never concatenates. A suppressed base
  is legitimate — a workflow's own :prompt then IS the instruction set — so
  this renders empty rather than falling back to the shipped file.

  SCOPED TO THE PROJECT as well as to the role. `self-hosting` gates the
  sections about this harness's own architecture, and `reference-paths` names
  the read-only trees this project declared — both facts about the run's
  target, and both previously rendered as if every run worked on samizdat with
  nothing beside it."
  ([role] (system-prompt-for role true))
  ([role presentation?]
   (let [root (userspace/project-root)
         ;; WHICH IMAGE, or none. The prompt's opening sentence and its whole
         ;; REPL-first section are claims about where `eval` runs, and both were
         ;; unconditional. `repl.clj`'s docstring records what that costs when
         ;; the claim is false — the prompt promising a workflow the harness
         ;; cannot deliver. Under :project the model is in a SEPARATE image
         ;; rooted at the project, not "the same image the harness runs in", so
         ;; :project needs the rewording as much as :off needs the suppression.
         eval-mode (config/eval-mode root)
         ;; PER ROLE, not per run: `:project` is a posture, and the supervisor
         ;; keeps the harness image inside it. Telling a supervisor it is in a
         ;; separate project image while its evals land in the harness would be
         ;; the same false claim this is meant to remove.
         image (config/eval-image eval-mode role)]
     (let [ctx {:templates ""
                :skills (skills/render-catalog)
                :self-hosting (userspace/self-hosting?)
                :repl (not= :off image)
                :harness-image (= :harness image)
                ;; Tools callable from inside an eval (karamazov-xn0h.7):
                ;; only where the bridge serves them, the project image.
                :bridge-tools (let [{:keys [enabled? tools]} (gates/threshold :eval-bridge)]
                                (when (and enabled? (= :project image)) (seq (sort tools))))
                ;; From the config FILES rather than the merged run config,
                ;; which prompt assembly is not handed. Both layers — a
                ;; machine-wide reference tree is a real thing to declare
                ;; once — and they are the operator's rather than the
                ;; agent's.
                ;; With the trees the committed deps.edn declares, which the
                ;; tools read as freely (files/ctx-reference-roots).
                :reference-paths (seq (files/ctx-reference-roots
                                       {:config (config/file-config root) :root root}))
                ;; The split decision is its own prompt so a provider/model
                ;; file can replace the 8 lines that were measured to matter
                ;; without forking the other 490 (karamazov-1g6b.3) — the
                ;; first extract; the sections are the rest (system-segments).
                :split-decision (prompt/prompt "split-decision")
                :limits (scope-limits (gates/style (config/file-config root)))
                ;; A style may leave the shell out of the tools it describes, so
                ;; programs run through eval's `sh` (karamazov-6p51.7). The tool
                ;; stays callable: `sh` reaches it through the bridge.
                :no-shell (boolean (:no-shell? (gates/style (config/file-config root))))
                :terse-reasoning (boolean (:terse-reasoning? (gates/style (config/file-config root))))}]
       ((if presentation? roles/presentation-catalogue roles/scope-catalogue)
        ;; A role may name its own frame in roles.edn :frame, for a fresh-context
        ;; worker that should not read the implementer's whole working method.
        (prompt/render-str (or (some-> (:frame (roles/spec role)) prompt/prompt)
                               ;; The run's style may name a frame of its own (lean).
                               (some-> (gates/style (config/file-config root)) :system-prompt prompt/prompt)
                               (prompt/layer :system)
                               "")
                           (merge ctx (render-segments ctx)))
        role eval-mode)))))

(defn system-prompt
  "The whole system prompt, unscoped — every tool the harness has.

  The tool documentation IS hand written, because a prompt is prose and
  generated prose reads like it. `samizdat.prompt-test` asserts every name in
  `tools/tool-names` appears here, so a new tool cannot be added without being
  documented — that is what kept the whole Lean surface unreachable."
  []
  (system-prompt-for nil))

(defn judge-exemptions
  "The DO-NOT-FLAG list shipped to the audit and review judges. A var rather
  than a slurp inline so the digest can be attributable to it; re-read per
  digest, which is per run."
  []
  ;; Through the prompt seam, so a project can tune what its judges must not
  ;; flag without editing the harness for everyone.
  (prompt/prompt "judge-exemptions"))

(defn prompt-digest
  "A cheap fingerprint of the prompt and gate set a run used. AHE component
  observability: a pass-rate change should be attributable to a file.

  `prompt-suffix` is the run manifest's own `:prompt`, which is part of the
  prompt the run used and so part of what a pass-rate change is attributable
  to — a review run and a factory run recorded the same digest while reading
  different instructions. Conjed only when there is one, so every digest
  already in the run history keeps its value and the comparison this exists
  for still spans the crossover."
  ([] (prompt-digest nil))
  ([prompt-suffix]
   (str (hash (cond-> [(system-prompt) (gates/config) (judge-exemptions)]
                (not (str/blank? prompt-suffix)) (conj prompt-suffix))))))

(defn- segment-entry
  "Where a prompt's text comes from and a hash of it — of the TEXT the run
  read, not of a render, which varies by role and mode."
  [nm]
  (merge (or (userspace/prompt-source nm) {:source :missing})
         {:hash (str (hash (or (userspace/body :prompt nm) "")))}))

(defn prompt-manifest
  "What the system prompt was made of: the frame and every segment, each
  with its source (template, a project version, a project or per-model
  file) and a hash, beside the whole-prompt digest (karamazov-o4wm.4).

  The digest says THAT the prompt changed between two runs; this says WHERE.
  Journalled at run start as a :prompt-manifest note by every driver that
  records the digest."
  ([] (prompt-manifest nil))
  ([prompt-suffix]
   {:digest (prompt-digest prompt-suffix)
    :frame (segment-entry "system")
    :segments (into {}
                    (map (fn [[_ nm]] [nm (segment-entry nm)]))
                    system-segments)}))

(defn shareable?
  "Whether a just-produced artifact belongs in the run's shared pool.

  The policy is gates.edn :share (drg-4026 #5) — which claim statuses count
  and whether relevance gates export — read at fire time, so a project
  retunes its sharing entry condition without a rebuild. The on/off flag
  stays in the run config: it is the diversity trade-off's off switch."
  [branch artifact share?]
  (let [{:keys [statuses require-relevance?]} (gates/threshold :share)]
    (boolean (and share?
                  (contains? statuses (:claim-status artifact))
                  (or (not require-relevance?)
                      (state/advances-thesis? branch (:claim artifact)))))))

(defn time-stamp
  "The seconds left on a timed run, for the end of a tool result, or nil."
  [ctx]
  (when (:enabled? (gates/threshold :time-stamp))
    (when-let [left (gates/run-time-left ctx)]
      (str/trim (prompt/render "time-left-stamp" {:seconds left})))))

(defn truncated-reply-message
  "What a reply that ran out of room before any tool call is told."
  []
  (str/trim (prompt/render "carry-on" {:truncated true})))

(defn- result-window
  "The model's window in tokens, which a tool result's budget scales with."
  [ctx]
  (windows/effective (:llm-config ctx)))

(defn- truncate
  "Clip a tool result to the budget, keeping its start and its end: what a command prints
  last, a test summary or a diff's total, is as often the point as what it prints first.
  The budget grows with the model's window, up to gates.edn :context-budget
  :tool-result-chars, so a small local model is not flooded. The marker says what to do
  about the cut (see gates.edn :tool-clip). `turn`, when given, is named in it, since the
  whole result is kept on that turn's row for read_digest {turns} (karamazov-05z0.15)."
  ([s] (truncate s nil nil))
  ([s turn] (truncate s turn nil))
  ([s turn window] (truncate s turn window nil))
  ([s turn window spill]
   (let [raw (str s)
         {:keys [min-chars message] :as shrink-policy} (gates/threshold :output-shrink)
         keep-re (some-> (lexicon/wordlist :output-keep) re-pattern)
         shrunk (if (and min-chars (> (count raw) (long min-chars)))
                  (shrink/shrink raw (assoc shrink-policy :keep keep-re))
                  raw)
         ;; Shrinking changed it: say so, and where the whole output went.
         s (if (= shrunk raw)
             raw
             (str shrunk (prompt/render-str message
                                            {:total (count raw)
                                             :file (when spill (try (spill raw) (catch Throwable _ nil)))})))
         {:keys [tool-result-chars tool-result-window-share tool-result-floor
                 tool-result-head-share chars-per-token]} (gates/threshold :context-budget)
         cap (if window
               (max tool-result-floor
                    (min tool-result-chars
                         (long (* tool-result-window-share window chars-per-token))))
               tool-result-chars)]
     (if (> (count s) cap)
       (let [head (long (* cap tool-result-head-share))
             tail (- cap head)]
         (str (subs s 0 head)
              (prompt/render-str (:message (gates/threshold :tool-clip))
                                 {:shown cap :total (count s) :turn turn
                                  ;; The whole result in a file a script can read
                                  ;; (karamazov-6p51.3), when the caller keeps one.
                                  :file (when spill (try (spill raw) (catch Throwable _ nil)))})
              "\n"
              (subs s (- (count s) tail))))
       s))))

(defn- spill-to
  "A function writing a clipped result whole to the project's
  .samizdat/results/turn-<turn>.txt and returning that path, relative to the
  root, so a script can grep it (karamazov-6p51.3) — or nil without a root."
  [ctx turn tool]
  (when-let [root (:root ctx)]
    (fn [s]
      (let [rel (str ".samizdat/results/turn-" turn "-" tool ".txt")
            f (io/file root rel)
            max-chars (:spill-chars (gates/threshold :tool-clip))]
        (io/make-parents f)
        (spit f (if (and max-chars (> (count s) max-chars)) (subs s 0 max-chars) s))
        rel))))

(defn- unclipped
  "What a clipped result was before the clip, up to gates.edn :tool-clip
  :keep-chars, for the turn row; nil when nothing was clipped."
  [s]
  (let [s (str s)]
    (when (> (count s) (max-result-chars))
      (let [keep (or (:keep-chars (gates/threshold :tool-clip)) 0)]
        (when (pos? keep) (subs s 0 (min keep (count s))))))))

(defn- workspace-files
  "The project's file names for the first message, when the run's style asks for them."
  []
  (let [root (userspace/project-root)]
    (when-let [{:keys [max-files]} (:workspace-files (gates/style (config/file-config root)))]
      (when-let [fs (seq (try (gitdiff/project-files root) (catch Throwable _ nil)))]
        (str/join "\n" (concat (take max-files fs)
                               (when (> (count fs) max-files)
                                 [(str "… and " (- (count fs) max-files) " more")])))))))

(defn initial-messages
  "The branch's opening messages. A workflow may hand a `prompt-suffix` — extra
  system guidance appended for that workflow — which is how a manifest injects
  its own instructions at the start (a review workflow adds review guidance on
  top of the base prompt, keeping the whole tool surface). nil/blank leaves the
  base prompt untouched.

  `orient` is the opening block that says where the names the problem
  mentions are defined (samizdat.agent.orient, karamazov-fp21.3), rendered
  by the driver once per run and kept on the run row; nil/blank leaves the
  problem turn exactly as it was."
  ([problem] (initial-messages problem nil nil nil))
  ([problem prompt-suffix] (initial-messages problem prompt-suffix nil nil))
  ([problem prompt-suffix role] (initial-messages problem prompt-suffix role nil))
  ([problem prompt-suffix role orient]
   [{:role "system" :content (cond-> (system-prompt-for role)
                               (not (str/blank? prompt-suffix))
                               (str "\n\n" prompt-suffix))}
    ;; The opening user turn is prose the model reads and a project may want
    ;; worded differently — prompts/problem.md, not a `str` here.
    {:role "user" :content (prompt/render "problem" {:problem problem
                                                     :orient (not-empty (str orient))
                                                     :files (workspace-files)})}]))

(defn- shared-tree
  "The other branches' work on this run's tree, for the context block.

  nil when nothing else has written — a solo run is every run of the factory
  loop, and a heading over an empty list is a per-turn tax on the common case."
  [conn run-id branch-id]
  (when (and conn run-id branch-id)
    (let [files (journal/sibling-writes
                 conn run-id branch-id
                 (:tree-lines (gates/threshold :context-budget)))]
      (when (seq files)
        (prompt/render "shared-tree"
                       {:files (mapv (fn [f]
                                       (assoc f :branches (str/join ", " (:branches f))))
                                     files)})))))

(defn- learned-block
  "What the previous run learned about this project, as {:text :ids} — the
  block rendered and the rows in it — or nil.

  nil on a first run, an empty store, or a store that learned nothing since,
  so the block simply does not appear rather than announcing its own absence.
  The prose is userspace like every other block's.

  NOT nil when the previous run's distillation THREW (karamazov-atgu): its
  :distilled note carries the halves that failed, and a branch opening on an
  empty head start has to be able to tell `there was nothing to learn` from
  `the harness failed to keep it` — the second means the store is missing
  what that run would have said, which changes how much to trust its silence.
  Absent and empty errors both mean clean: a run from before the note existed
  has nothing to report, not a failure."
  [conn run-id]
  (when-let [prev (knowledge/last-run-before conn run-id)]
    (let [rows (seq (knowledge/learned-since conn (:started_at prev)))
          errors (seq (:errors (journal/last-note conn (:id prev) :distilled)))
          ;; Its turns are searchable from recall (karamazov-96i0), which a
          ;; model will not try unless it knows there is something there.
          {:keys [enabled? opening-limit opening-snippet-tokens]} (gates/threshold :log-recall)
          log? (and enabled? (journal/any-turns? conn (:id prev)))
          ;; ...and is never searched by a model that does not think to:
          ;; GLM made no recall call in any measured run (evals/memory). So
          ;; the turns closest to the task statement come unasked.
          hits (when (and log? (pos? (long (or opening-limit 0))))
                 (not-empty (knowledge-tools/log-hits
                             {:conn conn :run-id run-id}
                             (:problem (runs/get-run conn run-id))
                             {:limit opening-limit :snippet-tokens opening-snippet-tokens})))]
      (when (or rows errors log?)
        {:text (str (prompt/render "learned-since"
                              {:run (str (:id prev))
                               :log log?
                               ;; Whose word each is (the memory trap, 2611.07554v1).
                               :memories (when rows
                                           (str/join "\n" (map #(str "- " (:content %) " (" (:kind %)
                                                                     ", written by " (:written-by %)
                                                                     (when (:unverified %) ", one run") ")")
                                                                (knowledge/with-provenance rows))))
                               ;; nil, not []: Selmer's `if` takes an
                               ;; empty vector as true, which announced a
                               ;; LOST distillation under every block.
                               :errors (some-> errors vec)})
                    (when hits (prompt/render "log-recall" {:hits hits :opening true})))
         :ids (mapv :id rows)
         :log (mapv (fn [h] {:run (:run-id h) :branch (:branch h) :turn (:turn h)}) hits)}))))

(defn ledger-block
  "The run's ledger as a branch reads it: a claim made by a branch that had
  read web content or private files is WITHHELD — the line stays, with
  `withheld` for its text, since a ledger is read for what is absent; the
  claim is for a branch that fetches it and takes its label
  (samizdat.security.flow, karamazov-3vu1.14)."
  [conn run-id withheld]
  (let [hide (fn [rows] (mapv #(if (not-empty (str (:flow %))) (assoc % :claim withheld) %) rows))]
    (artifacts/render-ledger (-> (journal/ledger conn run-id)
                                 (update :established hide)
                                 (update :ruled-out hide)
                                 (update :sketches hide)
                                 (update :inherited hide)))))

(defn corrections-text
  "The corrections block for `branch`: the rules whose triggers its recent
  turns match, the person's under the project's (samizdat.agent.corrections,
  karamazov-05z0.4). nil when none apply, or when the project has no
  :corrections policy or gates entry yet — an older project runs without
  them until it adopts the role."
  [branch]
  (when-let [p (gates/threshold :corrections)]
    (let [person (try (:value (layers/resolve "corrections" {:global-dir (layers/global-dir)}))
                      (catch Throwable _ nil))
          project (try (userspace/edn-body :policy "corrections") (catch Throwable _ nil))
          shown (corrections/matching
                 (corrections/rules {:corrections (corrections/combine person project)})
                 (corrections/facts branch p) p)]
      (when (seq shown)
        (prompt/render "corrections-block"
                       {:person (filterv #(= "person" (:by %)) shown)
                        :project (filterv #(not= "person" (:by %)) shown)})))))

(defn modes-text
  "The words of the modes `names` the run was started with, as the context
  block's part (resources/modes.edn, karamazov-05z0.18). nil with none, or
  when the project has no :modes policy; a name the policy lacks is skipped."
  [names]
  (when (seq names)
    (let [table (:modes (try (userspace/edn-body :policy "modes") (catch Throwable _ nil)))
          texts (keep (fn [n] (when-let [m (get table (str n))]
                                (some-> (prompt/prompt (:prompt m)) str str/trim not-empty)))
                      names)]
      (when (seq texts)
        (prompt/render "modes-block" {:modes (mapv (fn [t] {:text t}) texts)})))))

(defn context-block?
  "Whether a run sends the per-turn context block: ledger, memories, failures and the
  like. The lean style does not, as no lean harness does."
  [config]
  (not (false? (:context-block? (gates/style config)))))

(defn- context-block
  "What the harness adds to the branch's view before its next turn: the
  failures most like what it just tried, and — when sharing is on — the
  artifacts other branches confirmed that look most like it. Both FTS-ranked
  rather than the whole log, so the block stays small and stays relevant.

  Own-branch entries are excluded from both: a branch re-reading its own
  lemmas is noise, and the value of sharing is exactly the cross-branch hit.
  A shared artifact is journaled the FIRST time it enters this branch's
  context and never again: the block re-renders every turn, so per-serving
  events counted turns (86 events for a 15-row pool on one 28-turn run), not
  distinct sharing. Whether sharing earns the beam its width stays a question
  the journal can answer, now directly. Returns {:block :branch}; the branch
  carries the :shared-served ids the dedup reads."
  ([conn run-id branch last-claim share?]
   (context-block conn run-id branch last-claim share? nil))
  ([conn run-id branch last-claim share? modes]
   (context-block conn run-id branch last-claim share? modes true))
  ([conn run-id branch last-claim share? modes task?]
   (context-block conn run-id branch last-claim share? modes task? nil))
  ([conn run-id branch last-claim share? modes task? context-rule-text]
  (let [;; Other branches' entries, less the labelled ones: these are
        ;; samples put in front of the branch unasked (samizdat.security.flow).
        others #(flow/unlabelled (remove (fn [e] (= (:branch_id e) (:id branch))) %))
        fhits (others (if (str/blank? last-claim)
                        (failures/recent conn run-id 5)
                        (failures/similar conn run-id last-claim 5)))
        ;; Fetched WIDE and then ranked down, not fetched at the display size.
        ;; Ranking a top-5 that is already all seeds just reorders seeds: a
        ;; completed run contributes its whole pool at turn 0 while the live
        ;; run's starts empty, and gen-20 served 67 seeded artifacts to 24 of
        ;; its own. Taking a wider slice is what lets an in-run lemma reach
        ;; the block at all; prefer-in-run then decides the order.
        shared-shown 5
        ahits (when share?
                (->> (if (str/blank? last-claim)
                       (artifacts/recent conn run-id (* 3 shared-shown))
                       (artifacts/similar conn run-id last-claim (* 3 shared-shown)))
                     others
                     artifacts/prefer-in-run
                     (take shared-shown)
                     vec))
        fresh (remove (comp (or (:shared-served branch) #{}) :id) ahits)]
    (doseq [a fresh]
      (journal/note! conn run-id :shared-artifact-hit
                     {:branch-id (:id branch)
                      :data {:claim (:claim a) :source-branch (:branch_id a)}}))
    (let [;; WHICH MEMORIES THIS BRANCH IS SHOWN, journaled the first time
          ;; each enters its context (karamazov-4dn8.1), by the same dedup as
          ;; the shared artifacts above. Without it only an explicit recall
          ;; left a record, and these two blocks are where nearly every
          ;; memory reaches a branch.
          crumb (knowledge/breadcrumb conn last-claim)
          learned (when-not (:learned-shown? branch) (learned-block conn run-id))
          shown (or (:memories-shown branch) #{})
          new-crumb (vec (remove shown (:ids crumb)))
          new-learned (vec (remove (into shown new-crumb) (:ids learned)))
          _ (doseq [[via ids] [["breadcrumb" new-crumb] ["learned" new-learned]]
                    :when (seq ids)]
              (journal/note! conn run-id :exposed
                             {:branch-id (:id branch) :turn (:current-turn branch)
                              :data {:via via :ids ids}}))
          _ (when (seq (:log learned))
              (journal/note! conn run-id :exposed
                             {:branch-id (:id branch) :turn (:current-turn branch)
                              :data {:via "log" :turns (:log learned)}}))
          ;; NAMED, so the turn can say what each part cost (karamazov-2rqb.3).
          ;; These pairs are what `keep identity` used to be handed as bare
          ;; strings; the order is the order the branch reads them in, and a
          ;; renderer that answered nil drops out here exactly as before.
          parts
          (remove (comp nil? second)
                  [[:context-rules context-rule-text]
                   ;; WHAT THIS BRANCH IS WORKING ON, first in the block.
                   ;; Restated every turn rather than held at a fixed position
                   ;; near the top of the array: the block is appended at the
                   ;; END, which is where the prefix-cache boundary already is,
                   ;; so this costs nothing per turn — whereas a block
                   ;; maintained early in the array invalidates every cached
                   ;; token behind it each time the task changes. The task's
                   ;; full statement is pinned into the tape once on claim
                   ;; (tools/tasks); this is the reminder, and the end is where
                   ;; a model attends most.
                   ;; Only for a role that holds the `task` tool: "No task
                   ;; claimed — task create" sent an answerer, which has
                   ;; none, after a tool it could not call (run de04432c).
                   [:task (when task?
                            (if-let [t (:task branch)]
                              (prompt/render "task-current"
                                             {:id (:id t) :title (:title t)})
                              (prompt/render "task-none" {:closed-id (:closed-task branch)})))]
                   ;; The run's settled state, first and complete: what is
                   ;; established and — the half nothing carried before — what
                   ;; is RULED OUT. Read from the artifacts table every turn, so
                   ;; it cannot drift from the record, and cheap: gen-20's whole
                   ;; confirmed set is under 400 tokens of claim text. Unlike
                   ;; the blocks below it is not FTS-sampled, because the value
                   ;; of a ledger is that a branch can trust the absence of a
                   ;; line.
                   [:ledger (ledger-block conn run-id (prompt/prompt "ledger-withheld"))]
                   ;; Breadcrumb index: kept memories surfaced as ids +
                   ;; previews only, relevance-ranked by the branch's
                   ;; last-claim, recent when blank. nil on an empty store, so
                   ;; the remove drops it.
                   [:memories (:text crumb)]
                   ;; WHAT THE LAST RUN LEARNED, once (karamazov-ei6t.9).
                   ;; The breadcrumb index above answers a question the model
                   ;; thought to ask, ranked against its own last claim; this
                   ;; answers the one it does not know to ask, and nothing did
                   ;; before — distil-project! spends every run producing
                   ;; exactly this and no run had ever opened with it.
                   ;;
                   ;; ONCE, on the same reasoning and by the same mechanism as
                   ;; the shared-artifact dedup beside it: the block re-renders
                   ;; every turn, so a part that is news on turn 1 is a
                   ;; standing tax by turn 40. Ported from lemmalog's context
                   ;; assembler, which opens with a "new in memory since last
                   ;; turn" section for the same reason.
                   [:learned (:text learned)]
                   ;; What the person asked for, when the branch's own recent
                   ;; turns match a rule's trigger (karamazov-05z0.4).
                   ;; Re-evaluated every turn, so a stale copy is dropped
                   ;; with the others.
                   [:corrections (corrections-text branch)]
                   ;; The modes the run was started with (karamazov-05z0.18).
                   [:modes (modes-text modes)]
                   ;; Unread mail from other branches on this run, a bounded
                   ;; preview; nil when the inbox is empty. Surfacing does not
                   ;; consume — the message tool's inbox action marks read.
                   [:inbox (messages/render-inbox
                            conn run-id (:id branch)
                            (:inbox-lines (gates/threshold :context-budget))
                            ;; A labelled message's body is not previewed
                            ;; (samizdat.security.flow).
                            (prompt/prompt "inbox-withheld"))]
                   ;; And what the siblings DID, which the mailbox cannot say:
                   ;; it carries what a branch chose to announce, and a worker
                   ;; sharing a tree needs the ground truth. nil for a solo run,
                   ;; so nothing changes for the loops that have one branch.
                   [:shared-tree (shared-tree conn run-id (:id branch))]
                   [:failures (failures/render fhits)]
                   [:artifacts (artifacts/render ahits)]])]
      {:block (when (seq parts)
                (str/join "\n\n"
                          (map (fn [[k text]]
                                 ;; Re-rendered every turn, so an older copy
                                 ;; is a worse version of this one and is
                                 ;; dropped when the compaction frontier
                                 ;; moves (karamazov-05z0.2). :learned is
                                 ;; shown once and must outlive its turn; the
                                 ;; ledger has its own markers.
                                 (if (#{:learned :ledger} k)
                                   text
                                   (str message/context-open text message/context-close)))
                               parts)))
       ;; What each part cost this turn, in the order it was read, for
       ;; `introspect` to render. On the branch beside :shared-served for
       ;; the last-turn view; steer-step also journals it once per turn as
       ;; a :context-block note (one row per turn, not one per part), which
       ;; is where the run-wide average comes from (karamazov-o4wm.6).
       :branch (-> branch
                   (assoc :learned-shown? true)
                   (update :memories-shown (fnil into #{}) (concat new-crumb new-learned))
                   (update :shared-served (fnil into #{}) (map :id fresh))
                   (assoc :context-sizes
                          (mapv (fn [[k v]] [k (count v)]) parts)))}))))

;; --- one turn ---------------------------------------------------------------

(defn request-context
  "Normalize every per-branch request input once: role selection, live model
  overrides, and the branch's reasoning effort. The marker makes this
  idempotent when turn data carries the normalized context through several
  cells and finally into call-model."
  [ctx branch]
  (if (::normalized-request ctx)
    ctx
    (let [off (:off-value (gates/threshold :thinking-budget))]
      (-> (assoc ctx :role (or (:role ctx) (:role branch) :implementor))
          live/in-ctx
          (update :llm-config
                  (fn [c]
                    (assoc c :reasoning-effort
                           (thinking/effort-for branch (:reasoning-effort c) off))))
          (assoc ::normalized-request true)))))

(defn call-model
  "One model call for `branch`, through the injected inference seam.

  The mechanism moved to samizdat.agent.infer, where the tape is a value and
  `complete` is an argument — this is the branch-shaped wrapper the cells and
  the beam call. Same behaviour as before: one retry at a doubled budget when
  the response hit the token cap before emitting a tool call, and a provider
  failure or local refusal returned as {:ok false :error :reason} rather than
  thrown."
  [ctx branch]
  (let [ctx (request-context ctx branch)]
    ;; AN INJECTED `complete` WINS. RFC-004 already says the model call is
    ;; "the ONE effect, as an injectable value" and that a test or a probe
    ;; passes its own — but this call site hardcoded the constructor, so the
    ;; only way to substitute one was with-redefs. Deterministic replay
    ;; (samizdat.replay) needs it as a first-class seam rather than a test
    ;; hack, because the validation gate runs it in production
    ;; (karamazov-ylte.4). Absent from ctx, nothing changes.
    (let [r (if-let [complete (:complete ctx)]
              ;; With the window the live call renders against, so a replay's
              ;; digest is of the request that was sent (karamazov-z5sj).
              (complete (infer/with-window ctx (infer/of-branch branch)))
              ((infer/complete-fn ctx) (infer/of-branch branch)))]
      ;; A REPLAY THAT DIVERGED (karamazov-luqc.2). samizdat.replay serves a
      ;; recorded reply whatever the tape now says — that is what lets an
      ;; edit be measured on a fixed conversation — and reports, once per
      ;; branch, the turn at which the tape stopped being the one the reply
      ;; answered. This is the one place that sees every complete's answer,
      ;; so the note lands here and the loop stays otherwise replay-blind;
      ;; battery/reading turns the note into :diverged-at.
      (when-let [d (get-in r [:response :replay :diverged])]
        (when (and (:conn ctx) (:run-id ctx))
          (journal/note! (:conn ctx) (:run-id ctx) :replay-diverged
                         {:branch-id (:id branch)
                          :data (assoc d :branch (:id branch))})))
      r)))

(defn- action-text
  "One turn's call as text — its tool and its arguments — which a directive's
  settlement compares (karamazov-oi16.7)."
  [parsed]
  (when parsed (str (:name parsed) " " (pr-str (:args parsed)))))

(defn- settle-predictions!
  "Close out any prediction whose window has passed or whose expectation the
  branch just met. Deterministic; no model in the path."
  [conn branch turn tools-called before after & [action-text]]
  (let [{kept true closed false}
        (group-by (fn [p]
                    (nil? (arbiter/settle p {:current-turn turn
                                             :tools-called tools-called
                                             :action-text action-text
                                             :branch-before before
                                             :branch-after after})))
                  (:open-predictions after))]
    (doseq [p closed]
      (journal/settle-gate! conn (:id p)
                            (arbiter/settle p {:current-turn turn
                                               :tools-called tools-called
                                               :action-text action-text
                                               :branch-before before
                                               :branch-after after})
                            turn))
    ;; Stamp the MET settlements onto gate-history: that is the episode
    ;; boundary a budget re-arms at (karamazov-gez). Without it a gate spends
    ;; its whole run's allowance on the first stall and is silent for every
    ;; stall after, however much worse.
    (let [met-gates (into #{}
                          (comp (filter (fn [p]
                                          (contains?
                                           #{:met :met-late}
                                           (arbiter/settle p {:current-turn turn
                                                              :tools-called tools-called
                                                              :action-text action-text
                                                              :branch-before before
                                                              :branch-after after}))))
                                (map :gate))
                          closed)]
      (cond-> (assoc after :open-predictions (vec kept))
        (seq met-gates)
        (update :gate-history
                (fnil into [])
                (map (fn [g] {:gate g :turn turn :settled :met}) met-gates))))))

(defn phase-valve
  "The release valve for the explore prologue (vf-b25): a branch that cannot
  get a skeleton to elaborate must not be locked out of verification for the
  whole run, so at the cap the prologue is declared over and the branch told
  why. The message lands before the model call so the next response actually
  sees it."
  [branch turn]
  (cond-> (assoc branch :current-turn turn)
    ;; :current-turn is the branch's knowledge of the GLOBAL turn, stamped at
    ;; the top of every turn (both drivers come through here). It is what
    ;; state/turn-count serves, so budget arithmetic — last-call, wind-down,
    ;; crossed-fractions, banked-in-last — runs in the same unit as max-turns
    ;; and the artifact/gate stamps. (count :turns) undercounted it: no-call
    ;; and provider-error turns append no :turns entry, and a FORK's log
    ;; starts nearly empty, so a fork born at round 18 of 25 read as turn ~0,
    ;; was never told to ship, and its parent's old artifacts read as
    ;; \"recent\" forever (karamazov-blt.16).
    (state/explore-cap-expired? branch (gates/threshold :explore-cap) turn)
    (-> (state/enter-phase turn)
        (state/add-message
         "user"
           ;; "prologue" only for a branch that has never left explore. Once a
           ;; reframe can send one back (vf-9wx) the same message on a re-entry
           ;; would be describing something that is not happening.
           ;; Tier 2d: the prose is prompts/explore-cap.md — runtime-editable,
           ;; the same seam every gate message reads through.
           (str "[harness] "
                (prompt/render "explore-cap"
                  {:lead (if (:reframe-entered-turn branch)
                           "Your re-planning budget is spent: "
                           "The explore prologue is over: ")
                   :cap (gates/threshold :explore-cap)}))
         {:turn turn}))))

(defn provider-error-step
  "A provider failure is not the branch's fault and must not count against it
  as a verification failure.

  It IS counted against the run, though, which is different and was missing.
  `:provider` existed in the session tally and nothing ever wrote to it — dead
  structure, and the exact trap the fence parser's own comment warns about: a
  signal that is never fed reads identically to a behaviour that never
  happens. A run losing half its turns to empty replies scored as neutral,
  because a provider error is journalled `:neutral` (correctly — the BRANCH
  did nothing wrong) and nothing else looked at it.

  Counted by REASON, because the responses differ. An empty reply means the
  model spent its whole budget thinking and wants more tokens or reasoning
  turned off; a refused connection wants waiting. Telling a supervisor only
  that `the provider failed` gives it nothing to act on."
  ([ctx branch turn error] (provider-error-step ctx branch turn error nil))
  ([{:keys [conn run-id]} branch turn error reason]
   (session/observe! [:provider (or reason :call-failed)]
                     (when (and run-id (:id branch)) [run-id (:id branch)]))
   (log/warn "branch" (:id branch) "turn" turn "model call failed:" error)
   ;; Failed calls in a row, which :loop/route weighs against gates.edn
   ;; :provider-error-limit; absorb-response clears it (karamazov-e8iw). A rate
   ;; limit is counted apart, against its own wider limit: it lifts by itself, and
   ;; five in a row took under a minute.
   (let [rate-limited? (contains? #{:rate-limited :rate-limit-latch} reason)
         ;; A transient failure that outlasted the client's retries: waited
         ;; out on its own wider limit, like a rate limit (karamazov-1fai).
         outage? (= :outage reason)
         branch (-> branch
                    (update (cond rate-limited? :consecutive-rate-limits
                                  outage? :consecutive-outages
                                  :else :consecutive-provider-errors)
                            (fnil inc 0))
                    ;; What failed last, for :loop/route to weigh against
                    ;; gates.edn :provider-terminal-reasons (karamazov-kfnn.6).
                    (assoc :last-provider-reason reason))]
   (journal/record-turn! conn run-id
                         {:branch-id (:id branch) :turn turn
                          :tool-name "__provider_error__" :result error
                          :category "neutral" :task-id (:id (:task branch))})
   (when rate-limited? (cancel/sleep! (:pause-ms (gates/threshold :rate-limit))))
   (when outage? (cancel/sleep! (:pause-ms (gates/threshold :provider-outage))))
   (cond
     (or rate-limited? outage?) branch
     (#{:context-overflow :context-window-exceeded} reason)
     ;; The prompt outgrew the window, or local fitting exhausted its rewrites.
     ;; 'Try again' is exactly wrong here — the failure is upstream of the model
     ;; seeing anything, the next assemble would be just as oversized, and
     ;; APPENDING a message grows the very thing that overflowed. Squeeze the
     ;; branch's compaction budget instead (karamazov-d41): the next render
     ;; fits, and the model continues none the wiser, which is how compaction
     ;; always works.
     (state/squeeze-context branch)
     ;; An empty reply asked for a final answer had DeepSeek describe its unfinished
     ;; work and stop (agenc-core); it is asked to carry on instead.
     (= :empty-reply reason)
     (state/add-message branch "user" (str/trim (prompt/render "carry-on" {:empty true})) {:turn turn})
     :else
     (state/add-message branch "user"
                        (str "[harness] The provider call failed: " error
                             " Try again.")
                        {:turn turn})))))

(defn absorb-response
  "Fold the model's response into the branch.

  Two layers, deliberately separate. The TAPE half — parse the fence, append
  what the assistant actually said, clear the per-turn knobs — is
  `infer/absorb`, a pure function of a tape value that a probe drives without
  a branch anywhere in sight. The BRANCH half is the mechanics tally, which is
  bookkeeping about the branch rather than about the conversation, and which a
  probe deliberately does not touch: a bounce that parsed badly is not a
  branch that called badly."
  ([branch response] (absorb-response branch response nil))
  ([branch response turn] (absorb-response branch response turn nil))
  ([branch response turn window]
   (let [{:keys [tape parsed signals said]}
         (infer/absorb (infer/of-branch branch) response turn)
         ;; PROACTIVE, not reactive (karamazov-3y5). The only thing that used
         ;; to tell a branch its prompt had grown too big was a failed
         ;; request: the overflow came back, THEN the budget was squeezed.
         ;; The provider reports the size of every request it accepted, so
         ;; the wall is visible one turn before it is hit — squeeze on the
         ;; approach and the overflow never happens. Still harness-side and
         ;; invisible to the model, exactly like compaction always is; the
         ;; model-facing half of vis's hint waits on a fold tool to name,
         ;; because telling a model it is near a ceiling it has no lever to
         ;; move is noise.
         pressure (state/context-pressure
                   (get-in response [:usage :prompt-tokens])
                   (gates/threshold :context-pressure)
                   window)
         ;; WHAT THE CACHE WAS ASKED (karamazov-o4wm.1). The response carries
         ;; the fingerprint of the wire messages it answered; against the
         ;; branch's previous render that says whether only the tail moved
         ;; or history behind it was rewritten, and the forced tool rides
         ;; along because a native tool_choice misses with the bytes
         ;; unchanged. Branch memory, read by the journal step; absent when
         ;; the call was a stub or a replay, and absent is recorded as
         ;; absent rather than as a first call.
         wire (:wire response)
         prefix (when wire
                  (assoc (infer/prefix-stats (:last-wire branch) wire)
                         ;; WHICH request, beside how much of it was new
                         ;; (karamazov-luqc.2): a replay of this run checks
                         ;; the tape it renders against this.
                         :request-hash (infer/request-digest wire)
                         :forced-tool (:forced response)
                         :forced-via (:forced-via response)))
         ;; WHAT THE BRANCH IS RUNNING ON (karamazov-a28w), once per branch
         ;; rather than on every row: the model the provider reported is
         ;; branch memory, and a change marker rides for exactly one step
         ;; so the journal step can note it — the first time the branch
         ;; learns it, and again only if the provider switches mid-run. A
         ;; response naming no model (a stub, a replay) leaves what was
         ;; known and marks nothing.
         reported (:model response)
         model-change (when (and reported (not= reported (:model-reported branch)))
                        {:requested (:model-requested response)
                         :reported reported
                         :was (:model-reported branch)})]
     {:parsed parsed
      :signals signals
      :said said
      :pressure pressure
      :branch (cond-> (-> (infer/into-branch branch tape)
                          (state/record-mechanics signals)
                          ;; The provider answered: whatever outage the
                          ;; count measured is over (karamazov-e8iw).
                          (dissoc :last-prefix :model-change :consecutive-provider-errors :last-provider-reason :consecutive-rate-limits
                                  :consecutive-outages))
                (contains? #{:urgent :over} pressure) state/squeeze-context
                wire (assoc :last-wire wire :last-prefix prefix)
                model-change (assoc :model-reported reported
                                    :model-change model-change))})))

(defn no-call-facts
  "What kind of no-call this turn was, as facts the :no-call-recovery table
  keys on. Classification only — which recovery each kind gets is the table's.

  :imitation is a reply that is nothing but a copy of the harness's own
  compaction marker: on a long branch almost every message is an [unloaded]
  digest, and a model reading its history that way starts writing digests
  instead of calls — eight in a row on a live supervisor (karamazov-068).
  :runaway is RUNAWAY REASONING, a different failure from a budget that was
  merely too small: cut off at the limit AND a trace past its own derived
  budget, where more tokens will not help. The streak includes this turn —
  record-outcome has not run yet, so the counter on the branch is the streak
  before it."
  [branch {:keys [parsed signals said response]}]
  (let [streak (inc (or (:consecutive-mechanics-failures branch) 0))
        ladder (gates/threshold :no-call-ladder)
        ending? (>= streak (:end-at ladder))
        tb (gates/threshold :thinking-budget)]
    {:streak streak
     :repeats (or (:periodic-repeats signals) 0)
     :error (:parse-error parsed)
     :always true
     :runaway (boolean (thinking/runaway?
                        {:truncated? (:truncated signals)
                         :parsed parsed
                         :reasoning (:reasoning response)}
                        (thinking/derived-cap (:thinking-grant response) tb)
                        (:chars-per-token tb)))
     :periodic (boolean (:periodic signals))
     :truncated (boolean (:truncated signals))
     :ending ending?
     :withhold (and (not ending?) (>= streak (:withhold-at ladder)))
     :imitation (boolean (and (message/unloaded? said) (not (:truncated signals))))
     :no-call (nil? parsed)
     :repeat (>= streak (or (:repeat-at ladder) 2))}))

(defn no-call-plan
  "What `table` (gates.edn :no-call-recovery) gives a no-call with `facts`.
  See samizdat.agent.no-call."
  [table facts]
  (no-call/plan table facts))

(defn no-call-step
  "No usable call. Say exactly what was wrong; a bare \"try again\" produces
  another identical attempt.

  WHICH answer, and what else happens, is gates.edn :no-call-recovery: this
  classifies the turn (no-call-facts), asks the table (no-call-plan), and
  applies the effects it names. No gate can answer a no-call — the route
  reaches neither :dispatch nor :arbiter, deliberately — so the escalation
  ladder (karamazov-068: the complaint alone went 0-for-42 on run 89f6487a)
  is the table's to order."
  [{:keys [conn run-id]} branch turn {:keys [parsed signals said response] :as step}]
  (let [facts (no-call-facts branch step)
        {:keys [message effects]} (no-call-plan (gates/threshold :no-call-recovery) facts)
        streak (:streak facts)
        ;; A table whose messages name nothing that held still answers, by
        ;; what kind of no-call this was: no fence, or one that did not parse.
        msg (str/trim (prompt/render (or (:prompt message)
                                         (if (:no-call facts) "no-call-missing" "no-call-unparsed"))
                                     (merge (select-keys facts [:streak :repeats :error])
                                            (:with message))))]
    ;; The response matters most on THIS path. A turn that produced no usable
    ;; call records nothing else about what the model did, and without the
    ;; text there is no way to tell a model that rambled from one that emitted
    ;; the wrong fence from one that answered in prose.
    ;; `mechanics`, not `failure`. The branch produced no claim, so there is
    ;; nothing here to hold against its line of inquiry — the same reasoning
    ;; as the provider-error path. The count is still kept and still bounds
    ;; the branch; see record-outcome.
    (journal/record-turn! conn run-id
                          {:branch-id (:id branch) :turn turn
                           :task-id (:id (:task branch))
                           :tool-name (or (:name parsed) "__no_call__")
                           :result msg :category "mechanics"
                           :parse-error (:parse-error parsed)
                           :auto-repaired (:auto-repaired? parsed)
                           :assistant-text said
                           :reasoning-text (:reasoning response)
                           ;; A turn that produced no usable call still cost
                           ;; tokens, and those are the ones worth counting.
                           :usage (:usage response)
                           :elapsed-ms (:elapsed-ms response)
                           :first-content-ms (:first-content-ms response)
                           :attempts (:attempts response)
                           :model-change (:model-change branch)
                           :prefix (:last-prefix branch)
                           :forced-tool (:forced-tool (:last-prefix branch))
                         :forced-via (:forced-via (:last-prefix branch))})
    (-> branch
        (state/record-outcome {:category :mechanics :progress? false})
        (cond-> (effects :thinking-recovery) thinking/recovery)
        ;; WITHHOLD: take away what is being copied. The complaint has already
        ;; been made and ignored; leaving the digests in front of the model is
        ;; leaving it the exemplar (karamazov-068).
        (cond-> (effects :drop-unloaded) state/drop-unloaded)
        ;; END: a branch that cannot emit a call cannot make progress, and the
        ;; rest of its budget spent emitting nothing helps nobody. The same
        ;; outcome :mechanics-streak predicts, on the path that gate cannot
        ;; reach.
        ;; The reason is rendered, not built here: it reaches the model
        ;; through state/summary, so it is prose and belongs in resources.
        (cond-> (effects :abandon) (assoc :status :abandoned
                               :inactive-reason
                               (str/trim (prompt/render "no-call-reason"
                                                        {:streak streak}))))
        (state/add-message "user" msg {:turn turn})
        ;; How the next request recovers depends on WHY this turn made no call,
        ;; because the fixes differ and a content prefill is not free: on
        ;; DeepSeek /beta a trailing assistant prefix makes generation SKIP the
        ;; reasoning phase entirely (measured 3/3, zero reasoning tokens), so
        ;; clamping the fence also takes away the model's thinking on the very
        ;; turn it is struggling.
        ;;
        ;;   - imitation → a clean slate. The prefill is half the trap here:
        ;;     the model opens inside a fence, looks at a context of digest
        ;;     lines, and the likeliest continuation is another digest
        ;;     (karamazov-068). Withhold the exemplar (above), not the prose.
        ;;   - a FIRST plain no-fence → a message-only steer, keeping the
        ;;     model's reasoning. A no-call is usually a format slip it can fix
        ;;     once told, and every provider EXCEPT DeepSeek /beta already
        ;;     recovers this way (the adapter drops a prefill it cannot
        ;;     continue); deepseek-harness never prefills at all. This is the
        ;;     one turn that changes for DeepSeek.
        ;;   - a REPEAT no-call, a truncation, or a runaway → end the request
        ;;     mid-fence so prose is not an available reply. This is the
        ;;     withholding form the ladder was built on: message-only recovery
        ;;     went 0-for-42 on a weak local model and could not lift a strong
        ;;     one out of a 24-turn no-call loop (gen-22). Kept as the second
        ;;     rung, and the only form that helps a truncation (already
        ;;     fencing, out of room) or a runaway (thinking without
        ;;     converging). Bare, no tool named: the branch had a plan and
        ;;     failed to act on it, and naming its next call would replace a
        ;;     mechanics failure with the harness doing the reasoning.
        ;; The table's :prefill condition encodes this (gates.edn
        ;; :no-call-recovery); a loop wants the clamp on its first showing,
        ;; since the text it would continue is the loop.
        (as-> b
              (if (effects :prefill)
                (assoc b :prefill "```tool-call\n")
                (dissoc b :prefill))))))

(defn transition-effects
  "The effect names a turn envelope triggers, per phases.edn `:transitions`.

  A key is a get-in path into the envelope. The value says what the path has
  to hold:

    [effects…]        the path holds anything truthy
    {value [effects…]} the path holds exactly `value`

  The second form is what the table could not previously say, and it is what
  an artifact trigger needs: `:claim-status` is truthy for `:confirmed`,
  `:empirical` and `:sketch` alike, so a truthy test on it would fire the
  confirmed branch's effects on an unverified plan. A status is a
  vocabulary, not a flag, and a table that can only ask `is it set` cannot
  key on one."
  [envelope]
  (mapcat (fn [[path outcome]]
            (let [v (get-in envelope path)]
              (if (map? outcome)
                (get outcome v)
                (when v outcome))))
          (phases/transitions)))

(defn apply-transitions
  "Apply the result-signal transitions the turn's result carries (drg-4026
  #3) — the claim-first state machine as a declarative table (phases.edn
  :transitions) instead of cond-> clauses in the executor. Effect names
  dispatch here to state fns, because a table cannot mutate a branch."
  [result artifact branch]
  (reduce (fn [b effect]
            (case effect
              :mark-green    (state/mark-green b)
              :clear-reframe (state/clear-reframe b)
              ;; phases.edn is runtime-editable, so a typo'd effect name has
              ;; to SAY something — a silent no-op reads as the transition
              ;; working (blt.38).
              (do (log/warn "phases.edn :transitions names an effect this loop"
                            "does not implement:" effect
                            "— known: :mark-green :clear-reframe")
                  b)))
          branch
          (transition-effects {:result result :artifact artifact})))

(defn single-call-eval?
  "Whether an eval's code is nothing but one bridged tool call: a round trip dressed as a
  script, which code mode exists to replace."
  [args]
  (let [code (str/trim (str (:code args)))
        n (loop [i 0 n 0]
            (if-let [j (str/index-of code "(tool/" i)] (recur (inc j) (inc n)) n))]
    (and (= 1 n) (str/starts-with? code "(tool/"))))

(defn tree-load-reports
  "Load reports for the Clojure files among `paths` that a script or shell command
  changed: the same feedback a file tool's write gets, so an edit made with spit in an
  eval cannot leave a broken namespace unnoticed. At most :max-files of them."
  [ctx paths]
  (let [n (:max-files (gates/threshold :load-on-write))]
    (some->> paths
             ;; One that does not read is named with its line, as the file tools would,
             ;; and is not loaded, since it cannot be.
             (keep #(or (files-tools/read-report ctx %) (files-tools/load-report ctx %)))
             (take n)
             seq
             (str/join "\n"))))

(defn- note-tree-writes
  "After a call that could write files, what it changed on disk: a shell heredoc writes a
  file as surely as write_file does, and both models write most files that way."
  [branch ctx tool refused?]
  (let [file-tool? (contains? (gates/tool-vocab :file-write) tool)]
    (if (or refused?
            (not (or file-tool? (contains? (gates/tool-vocab :tree-writers) tool))))
      branch
      (if-let [stamps (gitdiff/file-stamps (:root ctx) (:git-baseline ctx))]
        ;; Output a run leaves behind (a bytecode cache, an object file) is not a
        ;; write: counted as one, every check that imported a module undid itself.
        (let [ignore (:ignore (gates/threshold :tree-writes))
              stamps (into {} (remove (fn [[p _]] (some #(exposure/glob-matches? % p) ignore))) stamps)]
          (state/note-tree-writes branch stamps file-tool?))
        branch))))

(defn- note-storm
  "The storm guard's per-call bookkeeping (karamazov-ekk): note the
  dispatched call in the branch's window, count consecutive withholds as
  strikes for the :storm gate, and put a withheld signature on the reflexion
  log so the stuck/safe-state steers quote it back as a dead end. The
  withhold itself already happened (or did not) in tools/phase-refusal; the
  policy is gates.edn data; the detection is samizdat.agent.storm. A
  withheld call is never noted — it did not run, and keeping the originals
  in the window is what keeps the repeat withheld until the branch actually
  changes course. Tracked dispatched calls reset the strikes; exempt calls
  leave them alone — a read between two withheld attempts is still the same
  storm."
  [branch {:keys [tool sig paths result refused? verify?]} policy]
  (let [tracked? (and (storm/tracked? policy tool)
                      ;; A verify call is invisible to the guard end to end:
                      ;; never counted, never withheld (see storm/verify-call?).
                      (not verify?))
        storm-refused? (contains? #{:storm :storm-oscillation}
                                  (:refusal-rule result))
        failed? (= :failure (:category result))
        digest-chars (:error-digest-chars policy)
        line (str "withheld repeat: " sig)]
    (cond-> branch
      (and tracked? (not refused?))
      (-> (update :storm-window storm/note-call
                  {:sig sig
                   :mutating? (storm/mutating? policy tool)
                   :timeout? (boolean (:timeout? result))
                   :failed? failed?
                   ;; The digest a deliberate retry inherits (retry-diagnosis)
                   :error (when failed?
                            (let [s (str (:result result))]
                              (if (and digest-chars (> (count s) digest-chars))
                                (subs s 0 digest-chars)
                                s)))}
                  policy)
          (assoc :storm-strikes 0))

      ;; The same-file streak counts every dispatched call, exempt tools
      ;; included — re-reading and re-editing one file are the same thrash.
      ;; A refused call touched nothing and leaves the streak alone.
      (not refused?)
      (update :file-touch storm/note-file-touch paths)

      ;; A landed WRITE discharges the file from the repl session's plan. Only
      ;; a write — reading a file you promised to change is not changing it,
      ;; and the whole contract is that exploration ends in a file.
      (and (not refused?)
           (contains? (gates/tool-vocab :file-write) tool)
           (= :success (:category result)))
      (as-> b (reduce state/note-write b paths))

      storm-refused?
      (update :storm-strikes (fnil inc 0))

      (and storm-refused?
           (not (some #{line} (:abandoned branch))))
      (assoc :abandoned (state/abandoned-log branch line)))))

(defn- account-call
  "What one executed call does to the branch's bookkeeping: its outcome on the
  counters, its turn entry, its storm signature, its artifact banked and the
  transitions that artifact triggers. Every call a reply ran goes through
  this — the batched ones first, in the order they ran, then the last — so an
  earlier call's failure moves the streaks and its confirmed artifact is
  banked; only the last used to be (review 2026-11-30 finding 2). A batched
  call's entry is marked :batched?: it is a call, not a model turn, so it
  does not age the branch (state/own-turn-count)."
  [ctx branch turn {:keys [tool args result refused? batched?]} storm-policy]
  (let [branch (-> branch
                   (state/record-outcome
                    (assoc result :tool tool
                           :claim (:claim args)
                           ;; A timeout is the most expensive failure there
                           ;; is; the streak gates read the counter it
                           ;; weights (gates.edn :timeout-failure-weight).
                           :weight (when (:timeout? result)
                                     (gates/threshold :timeout-failure-weight))))
                   (state/add-turn (cond-> {:turn turn :tool tool
                                            :category (:category result)
                                            ;; An eval that ran a program through the bridge
                                            ;; checked something, whatever else it wrote.
                                            :ran? (:ran? result)
                                            :single-call? (when (= "eval" tool) (single-call-eval? args))
                                            :args (when (= "tool_search" tool) args)
                                            ;; The file a call names, so compaction can tell when a
                                            ;; later write replaced an earlier one's whole body.
                                            :path (let [p (:path args)] (when (string? p) p))
                                            ;; Kept for failures AND malformed calls,
                                            ;; only so repeating-failure? can see a
                                            ;; loop. The turns table holds the
                                            ;; authoritative result.
                                            :error (when (#{:failure :mechanics}
                                                          (:category result))
                                                     (str (:result result)))}
                                     batched? (assoc :batched? true)))
                   (note-storm {:tool tool
                                :sig (storm/signature tool args)
                                :paths (storm/touched-paths args)
                                :result result
                                :refused? (boolean refused?)
                                :verify? (storm/verify-call?
                                          tool args
                                          (get-in ctx [:config :run :verify-cmd]))}
                               storm-policy))
        branch (if-let [a (:artifact result)]
                 (state/add-artifact branch (assoc a :turn turn))
                 branch)]
    ;; A green ship-verify is the green point the safe-state rung rewinds
    ;; to, and a confirmed artifact ends a reframe; phases.edn :transitions.
    (apply-transitions result (:artifact result) branch)))

(defn tool-step
  "Dispatch the parsed call: phase policy first, then the tool, then the
  branch bookkeeping the outcome demands. Returns {:branch :result :tool}."
  [ctx branch turn parsed]
  (let [tool (:name parsed)
        sig (storm/signature tool (:args parsed))
        ;; Read BEFORE this call is noted: has this exact call failed before?
        ;; If it fails again — even differently — the retry inherits the
        ;; previous diagnosis below (J-Space's rule: never a blank retry).
        prev-fail (storm/last-failure-of (:storm-window branch) sig)
        ;; Phase policy is consulted before dispatch: a refused call never
        ;; reaches a tool, and the refusal is journalled like any other turn
        ;; (vf-b25, vf-eaw). One place owns the refusals — tools/phase-refusal.
        refusal (tools/phase-refusal
                 (assoc ctx :branch branch :turn turn
                        :tool-name tool :args (:args parsed)))
        ;; WHAT IS ABOUT TO BE IN FLIGHT, on record before it is
        ;; (karamazov-o4wm.2). The turn row is written after the tool, so a
        ;; turn cancelled or crashed inside it left no trace of what it had
        ;; called; forfeit and resume read this note back and hand the
        ;; branch the call it made with its side-effect state. Clipped by
        ;; gates.edn :handoff; best effort, because a note that fails must
        ;; not cost the call.
        _ (when (and (not refusal) (:conn ctx) (:run-id ctx))
            (let [{:keys [args-chars said-chars]} (gates/threshold :handoff)
                  last-m (peek (vec (:messages branch)))]
              (try
                (journal/record-dispatch!
                 (:conn ctx) (:run-id ctx)
                 {:branch-id (:id branch) :turn turn :tool tool
                  :args (handoff/clip-args (:args parsed) args-chars)
                  :said (when (= "assistant" (str (:role last-m)))
                          (handoff/clip (:content last-m) said-chars))})
                ;; A failed note must not cost the call; a cancel must stop
                ;; it, or the tool runs after the turn was stopped.
                (catch Throwable e
                  (when (cancel/control-signal? e) (throw e))
                  nil))))
        ;; Before the call the reply is answered with: that is the order it sent them.
        batched (when (and (not refusal) (seq (:dropped-calls parsed)))
                  (tools/run-batched (assoc ctx :branch branch :turn turn) parsed))
        ;; The earlier calls may have written or read, so the last runs on what they left.
        branch (or (:branch batched) branch)
        result (cond-> (or refusal
                           (tools/run-tool (assoc ctx :branch branch :turn turn
                                                  :tool-name tool :args (:args parsed))))
                 batched (-> (update :result #(str (:text batched) %))
                             (assoc :still-dropped (:still-dropped batched))))
        storm-policy (gates/storm-policy)
        ;; EVERY CALL IT RAN, accounted for the same way: the batched ones in
        ;; the order they ran, then this one (account-call). The model reads
        ;; one combined result; the bookkeeping sees each call.
        branch (as-> (:branch result) b
                 (reduce (fn [b o]
                           (account-call ctx b turn {:tool (:tool o) :args (:args o)
                                                     :result o :batched? true}
                                         storm-policy))
                         b (:outcomes batched))
                 (account-call ctx b turn {:tool tool :args (:args parsed) :result result
                                           :refused? (some? refusal)}
                               storm-policy)
                 (note-tree-writes b ctx tool (some? refusal)))
        ;; And journal-step! gives each of them a turn row of its own.
        result (cond-> result (seq (:outcomes batched)) (assoc :batched-calls (:outcomes batched)))
        ;; A script or shell command that changed Clojure files gets them loaded, as a
        ;; file tool's write does.
        result (if-let [r (when (contains? (gates/tool-vocab :tree-writers) tool)
                            (tree-load-reports (assoc ctx :branch branch) (:last-tree-changes branch)))]
                 (update result :result str "\n" r)
                 result)
        ;; 29 of gen-20's 57 failures were four identical (tool, message)
        ;; pairs, and the harness answered the fifth exactly as it answered
        ;; the first. Say something different instead.
        result (if (state/repeating-failure? branch tool (str (:result result)))
                 (update result :result
                         #(str % "\n\n[harness] This exact call has now"
                               " failed this exact way more than once."
                               " Repeating it will fail again. Change"
                               " the call, or change technique — a"
                               " different tool, a smaller claim, or a"
                               " different encoding of the same one."))
                 result)
        ;; The same call failing DIFFERENTLY is the case repeating-failure?
        ;; cannot see (it needs the identical error), and a blank retry is
        ;; the loop J-Space names: the retry must inherit the diagnosis
        ;; (karamazov-g86). Both failures are put side by side; two
        ;; different failures from one call usually mean the call itself is
        ;; wrong.
        result (if (and prev-fail
                        (= :failure (:category result))
                        (not= (str (:error prev-fail))
                              (subs (str (:result result))
                                    0 (min (count (str (:result result)))
                                           (count (str (:error prev-fail)))))))
                 (update result :result
                         #(str % "\n\n"
                               (prompt/render "retry-diagnosis"
                                              {:previous (:error prev-fail)})))
                 result)
         ;; The artifact and its transitions were applied in account-call.
         ]
    ;; A green verify marks the green point the safe-state rung falls back
    ;; to. The snapshot is the turn cursor: the journal is the store
    ;; checkpoint — append-only, and what resume replays from — so the
    ;; cursor is all the rung needs to name a rewindable state.
    {:branch branch :result result :tool tool}))

(defn- observe-turn!
  "Feed the live session tally with what this turn did and how the reply
  parsed — for the process and for this branch, whose own tally is the
  number the cull and the supervisor share (RFC-012 F3). Never allowed to
  throw a failure: a counter must not be able to cost a turn. A cancel is not
  a failure, and swallowed here it let the turn row be journalled after it."
  [run-id branch tool result signals tokens]
  (try
    (session/observe-turn! {:tool tool
                            :category (:category result)
                            :signals signals
                            ;; what the turn cost, for a verdict's cost rule
                            ;; (karamazov-na2k.3)
                            :tokens tokens
                            :branch (when (and run-id (:id branch))
                                      [run-id (:id branch)])})
    (catch Throwable e
      (when (cancel/control-signal? e) (throw e))
      nil)))

(defn- journal-outcome!
  "What one call produced, on record: its shell capture delivered, its
  artifact (and its entry into the shared pool when it qualifies), its
  failure, its thesis. For every call a
  turn ran, batched or last."
  [{:keys [conn run-id] :as ctx} branch turn tool result]
  ;; Its shell capture delivered, so the delivered-capture pruning sees it.
  (when-let [id (get-in result [:captures :id])]
    (captures/deliver! conn id (gates/threshold :shell-logs)))
  (when-let [a (:artifact result)]
    (journal/record-artifact! conn run-id
                              (assoc a :branch-id (:id branch) :turn turn))
    ;; Only confirmed, on-topic artifacts enter the shared pool — see
    ;; shareable?. The flag is the diversity trade-off's off switch.
    (when (shareable? branch a (get-in ctx [:config :run :share-artifacts?]))
      (artifacts/record! conn run-id
                         {:branch-id (:id branch) :turn turn
                          :kind (:kind a) :tier (:tier a)
                          :claim (:claim a) :code (:code a)})))
  (when-let [f (:failure result)]
    (failures/record! conn run-id
                      (assoc f :branch-id (:id branch) :turn turn
                             :tool-name tool)))
  (when-let [t (:thesis result)]
    (runs/set-thesis! conn run-id (:id branch) t)))

(defn journal-step!
  "The durable record of the turn: the turn row, any artifact (and its entry
  into the shared pool when it qualifies), any failure, any thesis. Side
  effects only; returns nil."
  [{:keys [conn run-id] :as ctx} branch turn {:keys [parsed result tool said response signals task-id]}]
  (observe-turn! run-id branch tool result (or signals
                                 ;; A turn that never reached a tool still has
                                 ;; something to say: the parse flags are how
                                 ;; the harness's OWN failure modes get counted,
                                 ;; and those are the ones a supervisor is least
                                 ;; able to infer from outcomes.
                                 {:parse-error (= "__parse_error__" (:name parsed))
                                  :auto-repaired (:auto-repaired? parsed)})
                 (some-> response :usage :total-tokens))
  ;; THE CALLS IT BATCHED, each a row of its own and ahead of this one, in
  ;; the order they ran (migration v65), with its own text: readers and storm
  ;; replay read a row's result. Resume's conversation replay skips them,
  ;; since this row's combined result already carries their text.
  (doseq [o (:batched-calls result)]
    (journal/record-turn! conn run-id
                          {:branch-id (:id branch) :turn turn
                           :task-id (or task-id (:id (:task branch)))
                           :tool-name (:tool o) :args (:args o)
                           :result (truncate (:result o) turn)
                           :full-result (unclipped (:result o))
                           :category (name (or (:category o) :neutral))
                           :policy-refusal? (:policy-refusal? o)
                           :timeout? (boolean (:timeout? o))
                           :batched? true})
    (journal-outcome! ctx branch turn (:tool o) o))
  (journal/record-turn! conn run-id
                        {:branch-id (:id branch) :turn turn
                         ;; The task the turn served: the caller's, else the
                         ;; one the branch holds now (karamazov-d5wo.5).
                         :task-id (or task-id (:id (:task branch)))
                         :tool-name tool :args (:args parsed)
                         :result (truncate (:result result) turn)
                         :full-result (unclipped (:result result))
                         :category (name (:category result))
                         :policy-refusal? (:policy-refusal? result)
                         ;; This call's own flag, for storm replay (v65): the
                         ;; combined text can carry a batched call's timeout.
                         :timeout? (when result (boolean (:timeout? result)))
                         :auto-repaired (:auto-repaired? parsed)
                         :assistant-text said
                         :reasoning-text (:reasoning response)
                         :usage (:usage response)
                         ;; How long the call took, beside what it produced
                         ;; (karamazov-a28w): tokens per second is a query.
                         :elapsed-ms (:elapsed-ms response)
                         :first-content-ms (:first-content-ms response)
                         :attempts (:attempts response)
                         ;; The model this branch learned it is running on,
                         ;; only on the turn it learned it; absorb-response
                         ;; wrote it.
                         :model-change (:model-change branch)
                         ;; What the cache was asked, beside what it answered
                         ;; (karamazov-o4wm.1); absorb-response wrote it.
                         :prefix (:last-prefix branch)
                         :forced-tool (:forced-tool (:last-prefix branch))
                         :forced-via (:forced-via (:last-prefix branch))})
  (when (and conn run-id (:id branch))
    (executions/deliver-all! conn run-id (:id branch)
                             (assoc (gates/threshold :async) :defer? false)))
  (journal-outcome! ctx branch turn tool result)
  nil)

(defn- drain-directives!
  "Apply the directives waiting at this branch's boundary — a person's, the
  supervisor's or the reflex's; the queue is the one write path and
  `issued_by` says whose (RFC-012).

  TWO DRIVERS, ONE QUEUE, and which drain owns a directive depends on the
  run's shape (karamazov-blt.10):

  On a BEAM run this drain takes only what is addressed to THIS branch —
  a branch-scoped `message`/`review` lands sooner here than at the next
  round top. Everything else (run-wide messages, cull/fork/retract/pause/
  resume/extend) is LEFT PENDING for `:beam/directives`: this used to eat
  and reject the scheduler kinds at whichever branch's boundary came first,
  which — since a round's wall-clock lives inside `:beam/advance` — was
  nearly always before the beam drain ever saw them. A human's pause was
  resolved `:rejected` by a branch.

  On a SINGLE-BRANCH run there is no beam drain, so everything lands here:
  `message`/`review` become the :pending-directive the arbiter puts at
  priority zero, `extend` raises the branch's cap and persists the run row
  (karamazov-blt.12 — the old arm assumed control/extend! had run, which is
  REPL-only, and left the row pending forever), and the scheduler-only kinds
  are rejected with a reason rather than accepted silently.

  The WORKFLOW kinds (`interventions/workflow-kinds`) are left pending in
  both shapes: they decide a workflow's next round, and the workflow's own
  directives stage is the boundary that applies them. Eating them here
  meant a `switch` landed at whichever worker finished a turn first and was
  refused as unknown, rounds before the stage that wanted it.

  Shares the interventions queue with the HTTP control surface, so a REPL
  steer and a UI steer are the same event."
  [{:keys [conn run-id beam?] :as ctx} branch turn]
  (if-not (and conn run-id)
    branch
    (reduce
     (fn [b d]
       (let [scoped-here? (some? (:branch_id d))]
         (case (:kind d)
           ("message" "review")
           (if (and beam? (not scoped-here?))
             b ;; run-wide: the beam broadcasts it to every branch at the round top
             (do (executions/acknowledge! conn d turn)
                 ;; The words carry what their issuer had read: a supervisor's
                 ;; directive its label, a person's none (v39).
                 (flow/receive! (assoc ctx :branch {:id (:id b)} :turn turn)
                                [(:flow d)] "intervene")
                 ;; :payload-text = the parsed human words; the raw column is
                 ;; a JSON blob the gate would render verbatim (blt.38).
                 (assoc (context-rules/apply-directive b d turn) :pending-directive
                        (assoc d :payload-text (interventions/text-of d)
                                 ;; What the issuer expects the branch to do
                                 ;; next, which the steer is settled on
                                 ;; (karamazov-oi16.7).
                                 :expect (interventions/expect-of d)))))

           "extend"
           (if beam?
             b ;; run-level: the beam drain applies and persists it
             (if-let [n (interventions/turns-asked d)]
               (let [b' (update b :extended-turns (fnil + 0) n)]
                 (interventions/resolve! conn run-id (:id d) :applied nil turn)
                 ;; The row is what a crash-resume reads its budget from.
                 (runs/extend-budget! conn run-id
                                      (+ (:max-turns ctx) (:extended-turns b')))
                 b')
               (do (interventions/resolve! conn run-id (:id d) :rejected
                                           (prompt/render "directive-rejected"
                                                          {:extend-no-turns true})
                                           turn)
                   b)))

           "finish" b ;; the round top's, at any width: it needs the whole branch set

           (cond
             ;; A workflow that goes a turn at a time has no round boundary, so
             ;; nothing would ever apply these. Saying so beats leaving a directive
             ;; queued for the rest of the run while its issuer believes it.
             (and (contains? interventions/workflow-kinds (:kind d))
                  (true? (:iterating-loop? ctx)))
             (do (interventions/resolve! conn run-id (:id d) :rejected
                                         (prompt/render "directive-rejected"
                                                        {:no-workflow-boundary true :kind (:kind d)})
                                         turn)
                 b)
             ;; the workflow's own boundary owns these, in either shape
             (contains? interventions/workflow-kinds (:kind d)) b
             ;; scheduler kinds: the beam drain owns them
             beam? b
             :else
             (do (interventions/resolve! conn run-id (:id d) :rejected
                                         (str (:kind d) " applies to the beam scheduler,"
                                              " not a single-branch run")
                                         turn)
                 b)))))
     branch
     (interventions/pending conn run-id (:id branch)))))

(defn apply-effects
  "Apply the fired gate's branch-state effects (drg-4026 #4).

  A gate is data and cannot mutate the branch, so the small set of effect
  IMPLEMENTATIONS lives here; WHICH gate carries which effect is the gate's
  own :effect key in gates.edn, carried through the decision. Naming the
  effect rather than the gate means adding or renaming a state-changing
  gate is a data edit — loop.clj is not a dispatch table of gate names."
  [decision turn max-turns branch]
  (cond-> branch
    (= :notified-fractions (:effect decision))
    (assoc :notified-fractions (gates/crossed-fractions branch max-turns))

    (= :begin-reframe (:effect decision))
    (state/begin-reframe turn
                         (:last-failed-claim branch))))

(defn settle-step
  "Close out the predictions this turn resolved, BEFORE anything chooses a
  new steer: settling compares the branch as it entered the turn against the
  branch now, so a resolution closes against the gate that asked for it and
  not the one about to. Its own step, and its own node in every turn-shaped
  manifest, so that order is a constraint the compiler checks rather than a
  convention inside one cell (karamazov-aqsr.2). Returns {:branch :closed},
  the count being how many predictions this turn closed."
  [{:keys [conn]} before branch turn {:keys [parsed]}]
  (let [open (count (:open-predictions branch))
        branch (settle-predictions! conn branch turn [(:name parsed)] before branch
                                    (action-text parsed))]
    {:branch branch
     :closed (- open (count (:open-predictions branch)))}))

(defn steer-step
  "Pending human directives drain, then the single boundary: at most one
  steer, chosen in priority (a human directive outranks every machine gate),
  plus the context block. Runs on a branch settle-step has already closed
  this turn's predictions on. Returns the branch ready for its next turn (or
  carrying the final answer when the turn shipped)."
  [{:keys [conn run-id max-turns] :as ctx} branch turn {:keys [parsed result]}]
  (let [tool (:name parsed)
        ;; Not on a done turn: the done path renders no steer, so a directive
        ;; drained here was resolved "applied" and never shown (blt.38). Left
        ;; pending, it reaches whoever can still act — another branch, or the
        ;; queue's history as honestly undelivered.
        branch (if (:done? result) branch (drain-directives! ctx branch turn))
        ;; The cap the gates reason against includes whatever `extend`
        ;; directives have granted this branch — otherwise last-call and the
        ;; turn-budget notices keep firing against the spent original cap
        ;; (karamazov-blt.12).
        max-turns (+ max-turns (or (:extended-turns branch) 0))]
    (if (:done? result)
      ;; :tool as well as :turn. Compaction's prune pass replaces an old tool
      ;; result with one line keyed BY TOOL — a shell result's useful line is
      ;; its command, a grep's is its match count, a read's is its size — and
      ;; a message that does not say which tool produced it gets the generic
      ;; preview instead, which is the one shape that carries nothing.
      (state/add-message branch "user"
                         (message/frame-result tool (str (truncate (:result result) turn (result-window ctx) (spill-to ctx turn tool))
                                                             (some->> (time-stamp ctx) (str "\n"))))
                         {:turn turn :tool tool})
      ;; Coverage answers whether the safe-state rung's fallback is honest:
      ;; the green cursor still points into a turn log the journal can
      ;; replay up to.
      (let [coverage (state/snapshot-covers? branch)
            ;; HOW MUCH THIS TASK HAS WRITTEN, measured rather than estimated
            ;; (karamazov-5ot9). Only on a turn that actually wrote a file:
            ;; the budget cannot move on a read, and a git call per turn on a
            ;; run that is exploring would be paid a hundred times to learn
            ;; nothing. Carried on the branch so the gate's :when stays pure —
            ;; the same shape state/unwritten and plan-stale? use.
            branch (if (contains? (gates/tool-vocab :file-write) (str tool))
                     (let [policy (gates/threshold :code-metrics)
                           ;; Its gate is quiet against a clock, so that is not paid for.
                           found (when-not (get-in ctx [:config :run :time-limit-seconds])
                                   (code-metrics/of-tree (:root ctx) (:git-baseline ctx) policy))
                           ;; Not skipped against a clock: a call that runs its
                           ;; input as code matters however little time is left.
                           lint-policy (gates/threshold :code-lint)
                           linted (code-lint/of-tree (:root ctx) (:git-baseline ctx) lint-policy)]
                       (-> branch
                           (state/note-lines (gitdiff/changed-lines (:root ctx) (:git-baseline ctx)))
                           (state/note-metrics found (code-metrics/report policy found))
                           (state/note-lint linted (code-lint/report lint-policy linted))))
                     (state/rebase-lines branch))
            limit (get-in ctx [:config :run :time-limit-seconds])
            now (System/currentTimeMillis)
            gate-ctx {:branch branch
                      :max-turns max-turns
                      :style-gates (:gates (gates/style (:config ctx)))
                      ;; Whether the branch can script its tool calls in a project REPL,
                      ;; which :shell-roundtrips steers it to.
                      :code-mode? (and (:enabled? (route/bridge-policy))
                                       (= :project (try (route/image-of ctx) (catch Throwable _ nil))))
                      ;; Against the wall clock, for :time-wind-down and
                      ;; :time-last-call. nil without a limit.
                      :time-used (gates/time-used limit (:started-ms ctx) now)
                      :time-left-seconds (gates/time-left-seconds limit (:started-ms ctx) now)
                      ;; Seconds until a pending ship review's hold lapses, on the
                      ;; supervisor's own turns, for :review-deadline.
                      :review-left-seconds (when (and conn run-id (= :supervisor (:role branch)))
                                             (:left-seconds (journal/review-state
                                                             conn run-id
                                                             (gates/review-max-wait (:config ctx))
                                                             {:tester? (gates/tester-applies? (:config ctx))})))
                      ;; How wide the beam already is, so the reproduction
                      ;; rung knows whether the run can afford offspring.
                      :branch-count (or (:branch-count ctx) 1)
                      :done-block (:done-block result)
                      :directive (or (:pending-directive branch)
                                     (:directive ctx))
                      ;; What keeps failing in this run and what worked instead, for
                      ;; :repeat-failing-action (karamazov-oi16). Read only on a turn
                      ;; that ran something.
                      :failing-actions (when (and conn run-id (contains? #{"shell" "eval"} (str tool)))
                                         (actions/steer (actions/scores (journal/notes conn run-id :action)
                                                                        (:id branch))
                                                        (gates/threshold :actions)))
                      :safe-state-coverage coverage}
            decision (arbiter/decide gate-ctx)
            ;; Every measured gate's value this check, fired or not, so its
            ;; threshold can be fitted later (karamazov-na2k.7).
            _ (journal/record-gate-checks! conn run-id (:id branch) turn
                                           (arbiter/measurements gate-ctx)
                                           (:gate decision))
            rule-context (context-rules/boundary ctx branch parsed result turn)
            {ctx-block :block branch :branch}
            (if-not (context-block? (:config ctx))
              {:block nil :branch branch}
              (context-block conn run-id branch
                           (get-in parsed [:args :claim])
                           (get-in ctx [:config :run :share-artifacts?])
                           (get-in ctx [:config :run :modes])
                           (roles/may-use? (or (:role ctx) (:role branch) :implementor) "task")
                           (:texts rule-context)))
            branch (assoc branch :context-rule-facts (:facts rule-context))
            ;; What the block cost, durably: one note per turn per branch,
            ;; sizes by part (karamazov-o4wm.6). The branch keeps the same
            ;; vector for introspect's last-turn view; the note is what a
            ;; run-wide average — the number a budget decision needs — is
            ;; read from. Best effort, like every note.
            _ (when-let [sizes (seq (:context-sizes branch))]
                (try
                  (journal/note! conn run-id :context-block
                                 {:branch-id (:id branch) :turn turn
                                  :data (cond-> {:sizes (vec sizes)
                                                 :total (reduce + 0 (map second sizes))
                                                 :parts (cmp/prompt-parts
                                                         (:messages branch)
                                                         (:tools (:write-clip (gates/threshold :compaction))))}
                                          (seq (:contributions rule-context))
                                          (assoc :context-rules
                                                 {:generation turn
                                                  :ids (mapv :id (:contributions rule-context))}))})
                  (catch Throwable e
                    (when (cancel/control-signal? e) (throw e))
                    nil)))
            ;; The tool's output inside a frame it cannot close, and only
            ;; then the harness's own blocks (karamazov-o4wm.3): what the
            ;; model can trust about who is speaking is the frame, not the
            ;; `---` rule — a file can carry one of those.
            body (str (message/frame-result tool (str (truncate (:result result) turn (result-window ctx) (spill-to ctx turn tool))
                                                             (some->> (time-stamp ctx) (str "\n"))))
                      ;; Say which of the reply's other calls did not run.
                      (when-let [dropped (seq (or (:still-dropped result) (:dropped parsed)))]
                        (str "\n\n" (prompt/render "calls-dropped"
                                                    {:ran tool
                                                     :dropped (str/join ", " dropped)})))
                      (when ctx-block (str "\n\n" ctx-block))
                      (when decision (str "\n\n---\n\n" (:message decision))))
            ;; Recorded exactly once. The row id is what a later turn settles,
            ;; so writing it twice would leave one firing permanently open.
            firing-id (when decision
                        (journal/record-gate!
                         conn run-id
                         {:branch-id (:id branch) :turn turn
                          :gate (:gate decision)
                          :priority (:priority decision)
                          :message (:message decision)
                          :prediction (:prediction decision)
                          :window (:window decision)}))]
        (when decision
          (log/debug "branch" (:id branch) "turn" turn
                     "gate" (:gate decision)
                     "passed over" (:passed-over decision)))
         ;; drg-4026 #4: any branch-state effect the fired gate carries is
         ;; keyed by the gate's own :effect (gates.edn data), applied by
         ;; apply-effects — not by gate names hard-coded here.
         (apply-effects decision turn max-turns
           (cond-> (-> branch
                     (dissoc :pending-directive)
                     (state/add-message "user" body {:turn turn}))
           decision (update :gate-history (fnil conj [])
                            {:gate (:gate decision) :turn turn})
           decision (update :open-predictions (fnil conj [])
                            {:id firing-id
                             :gate (:gate decision)
                             :prediction (:prediction decision)
                             :window (:window decision)
                             :turn turn
                             ;; What a directive asked for, and what the branch
                             ;; was doing when it arrived (karamazov-oi16.7).
                             :expect (:expect decision)
                             :addressed (action-text parsed)})
           ;; Consumed by the NEXT call-model and cleared there, so a steer
           ;; forecloses prose on exactly the turn it steers and no later one.
           ;; These are the INTENT: a gate naming a forceable tool sets both a
           ;; prefill with the name and a force-tool spec (a named force), a
           ;; bare steer sets the fence alone (a fence force). Which mechanism
           ;; carries it — prefill, grammar, native tool_choice — is decided
           ;; once in infer/force-mechanism, from gates.edn :force-mechanism
           ;; against the endpoint's features.
           decision (assoc :force-tool (arbiter/force-tool-for decision)
                           :prefill (arbiter/prefill-for decision))))))))
