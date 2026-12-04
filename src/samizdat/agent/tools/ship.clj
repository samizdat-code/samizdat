;; samizdat - a self-hosting agentic harness
;; License: GPL-3.0-or-later

(ns samizdat.agent.tools.ship
  "Shipping tools: thesis, done, give_up, branch_theses — and the
  claim-evidence gates those methods share (answer-tokens,
  uncovered-tokens, engages-problem? and friends)."
  (:require [clojure.string :as str]
            [samizdat.cancel :as cancel]
            [clojure.walk :as walk]
            [samizdat.agent.acceptance :as acceptance]
            [samizdat.agent.checklist :as checklist]
            [samizdat.agent.code-metrics :as code-metrics]
            [samizdat.agent.exam :as exam]
            [samizdat.agent.files :as files]
            [samizdat.agent.gitdiff :as gitdiff]
            [samizdat.agent.gates :as gates]
            [samizdat.agent.tools.base :as base]
            ;; With jolt.time first, as base and journal load it.
            [jolt.time]
            [clojure.data.json :as json]
            [clojure.tools.logging :as log]
            [samizdat.agent.state :as state]
            [samizdat.agent.stubs :as stubs]
            [samizdat.agent.roles :as roles]
            [samizdat.agent.verify :as verify]
            [samizdat.lexicon :as lexicon]
            [samizdat.prompt :as prompt]
            [samizdat.sandbox.sci :as sandbox]
            [samizdat.security.policy :as policy]
            [samizdat.store.interventions :as interventions]
            [samizdat.store.journal :as journal]
            [samizdat.store.tasks :as tasks]
            [samizdat.util :as util]
            [samizdat.session :as session]))



;; --- registering intent -----------------------------------------------------

(defmethod base/run-tool "thesis" [{:keys [branch] :as ctx}]
  (if-let [m (base/missing ctx :goal :technique)]
    (base/malformed branch m)
    (let [thesis {:goal (base/arg ctx :goal)
                  :subClaims (vec (or (base/arg ctx :subClaims) []))
                  :technique (base/arg ctx :technique)
                  :set-at-turn (:turn ctx)}]
      (base/ok (assoc branch :thesis thesis)
          (str "Thesis registered: " (:goal thesis)
               "\nTechnique: " (:technique thesis)
               (when (seq (:subClaims thesis))
                 (str "\nSub-claims:\n"
                      (str/join "\n" (map-indexed #(str "  " (inc %1) ". " %2)
                                                  (:subClaims thesis))))))
          :progress? true
          :thesis thesis))))

;; --- the claim-evidence gates -----------------------------------------------

;; Tier 1c: both the framing stopwords and the tool-version pattern are
;; wordlists.edn data — retunable at runtime without a rebuild. The section
;; comments recording why words are on the list moved with the words.
;; Both memoized against the wordlists' generation rather than realized at
;; namespace load: system/start! calls lexicon/reload! so a list edit takes
;; effect, and a top-level def turned that call into a no-op here.
(def ^:private stopwords
  (util/generation-cache lexicon/gen #(lexicon/wordlist :answer-framing)))

(defn- min-token
  "The shortest token the answer-evidence gate will hold against an answer.
  wordlists.edn `:claim-matching :answer-token-min-length`."
  []
  (lexicon/tuning :claim-matching :answer-token-min-length))

(def ^:private tool-version-re
  (util/generation-cache lexicon/gen
                         #(re-pattern (lexicon/wordlist :tool-version))))

;; The completeness rung's three lists (karamazov-g86), wordlists.edn data
;; like every vocabulary above.
(def ^:private completeness-forward
  (util/generation-cache lexicon/gen #(lexicon/wordlist :completeness-forward)))
(def ^:private completeness-work-verbs
  (util/generation-cache lexicon/gen #(lexicon/wordlist :completeness-work-verbs)))
(def ^:private completeness-second-person
  (util/generation-cache lexicon/gen
                         #(lexicon/wordlist :completeness-second-person)))
(def ^:private completeness-blocked
  (util/generation-cache lexicon/gen
                         #(lexicon/wordlist :completeness-blocked)))
(def ^:private asks-the-reader-phrases
  (util/generation-cache lexicon/gen #(lexicon/wordlist :asks-the-reader)))

(defn- word-starting-with?
  "Whether `needle` occurs in `haystack` at the START of a word.

  THE LEADING BOUNDARY ONLY, and both halves of that are load-bearing —
  dirge's completeness_gate.rs learned each one from a false firing.

  Requiring a boundary at all is what stops `test` reading out of `latest`,
  `fix` out of `prefix`, and `you ` out of `bayou `. Measured here before the
  fix: \"The bayou samples are done; I will fix the parser\" did not fire,
  because the unanchored second-person check found `you ` inside `bayou ` and
  read a genuine abandoned intention as advice to the reader.

  Requiring only the LEADING one is what keeps inflections. The verbs are
  listed in the infinitive and a sentence inflects them — \"I will be
  implementing the retry path\" is the most natural way a model announces
  work it has not done, and an exact-token match misses every one of them.
  Measured here before the fix: that sentence did not fire either.

  So the two rules pull in opposite directions and both are needed. A gate
  that fires on honest work gets switched off; a gate that misses the ordinary
  phrasing never fires at all."
  [haystack needle]
  (let [h (str haystack) n (str needle)]
    (and (seq n)
         (loop [from 0]
           (if-let [i (str/index-of h n from)]
             (if (or (zero? i)
                     (not (re-matches #"[a-z0-9]" (subs h (dec i) i))))
               true
               (recur (inc i)))
             false)))))

(defn unfinished-claim?
  "Whether the answer says, in the model's own first-person voice, that work
  remains (dirge completeness_gate.rs, karamazov-g86). Fires only when ONE
  SENTENCE holds a first-person forward marker and a concrete work verb
  (exact token, so 'latest' cannot read as 'test') and NEITHER exemption:
  second-person address — advice to the reader is a legitimate ending — nor
  a stated limit. The conjunction IS the control: a run that edits real
  files, verifies, claims nothing false, and stops halfway is the most
  ordinary bad ending an autonomous run has, and this is its one lexical
  tell. The lists are wordlists.edn data; dirge's warning against widening
  them travels with the lists.

  WHY A LIMIT IS NOT A PLAN, which is the second exemption and the one with
  a measurement behind it. \"I still need to implement the CLI\" is work the
  run chose to leave. \"I have not been able to test the visual output: the
  host has no window server\" is what the run FOUND — the same voice, the
  same verb, the opposite meaning, and the second is a result.

  The exemption is anchored on FIRST-PERSON inability, and that anchor is
  load-bearing: a third-person obstacle reads identically in a limit and in a
  plan (\"I will fix the parser that fails to handle escapes\" names an
  obstacle and IS an abandoned intention), so keying on one would switch the
  rung off for the shape it exists to catch.

  Measured on run dbe64eea-successor of the arena sweep, against its real
  problem text: the owner was asked to exercise its change on screen, the
  host had no window server, and the two most natural ways to say so were
  both refused here while an answer that never mentioned the requirement
  shipped. The critic then failed the round for precisely that — \"the
  requirement is silently dropped rather than met or escalated as a
  blocker\". A gate that refuses the honest answer and passes the silent one
  does not merely fail to catch omission; it selects for it.

  The exemption is per SENTENCE, not per answer, so an honest limit in one
  sentence cannot license an abandoned plan in the next."
  [answer]
  (let [fwd (completeness-forward)
        verbs (completeness-work-verbs)
        second-p (completeness-second-person)
        blocked (completeness-blocked)]
    (boolean
     (some (fn [sentence]
             (let [s (str " " (str/lower-case (str/trim sentence)) " ")]
               (and (some #(word-starting-with? s %) fwd)
                    (some #(word-starting-with? s %) verbs)
                    (not-any? #(word-starting-with? s %) second-p)
                    (not-any? #(word-starting-with? s %) blocked))))
           (str/split (str answer) #"[.!?\n]+")))))

(defn asks-the-reader?
  "Whether the answer ENDS by asking its reader something — a question to the
  user, an offer of more work, a request for confirmation — which is the one
  ending `done` cannot be (karamazov-a6mj.3; thinkingbox's <DONE> rule: a
  final message may not both close and ask). A run with a question left is a
  run that should ask it — `ask_human`, answered by a person or by the
  simulated user — and then finish, not ship the question as the result.

  THE LAST NON-BLANK LINE ONLY, and a phrase from wordlists :asks-the-reader
  on it: the line is a question mark away from a request, but a bare `?` is
  not enough. `Why did it fail? The port was taken.` is prose that answers
  itself; `Is the clamp right? I checked: yes` the same; the `?` operator
  appears in explanations of code. What makes a request is the second person
  or the offer, and those are the list. Checked at word starts for the
  reason unfinished-claim? gives (`bayou` is not `you`). A line with a
  request phrase but no question mark still fires when the phrase is itself
  the request (`let me know`, `please confirm`)."
  [answer]
  (let [line (some->> (str/split-lines (str answer))
                      (map str/trim)
                      (remove str/blank?)
                      last)
        s (when line (str " " (str/lower-case line) " "))
        phrases (asks-the-reader-phrases)
        hit (when s (some #(when (word-starting-with? s %) %) phrases))]
    (boolean
     (and hit
          (or (str/ends-with? (str line) "?")
              ;; the imperative requests carry no question mark
              (str/starts-with? hit "please")
              (= "let me know" hit))))))

(defn answer-tokens
  "Substantive tokens from a proposed answer: numbers and words that are not
  stopwords. Numbers matter most — an answer naming a size, a bound, or a
  witness has to have that number in the evidence."
  [text]
  (->> (str/split (str/lower-case (str/replace (or text "") (tool-version-re) " "))
                  #"[^a-z0-9_.-]+")
       ;; `.` and `-` stay INSIDE the split class so 3.5 and cross-check survive
       ;; as one token, which means a sentence-final period rides along with the
       ;; last word. Trim the edges, keep the interior.
       (map #(str/replace % #"^[.-]+|[.-]+$" ""))
       (remove str/blank?)
       (remove (stopwords))
       ;; A hyphenated compound is one token, so `engine-confirmed` survived a
       ;; list holding every one of its parts. A compound with a substantive
       ;; half — `optimal-flow` — is not exempt.
       (remove #(and (str/includes? % "-")
                     (let [parts (remove str/blank? (str/split % #"-"))]
                       (and (seq parts)
                            (every? (fn [p] (or ((stopwords) p)
                                                (< (count p) (min-token))))
                                    parts)))))
       (filter #(or (re-matches #"[0-9]+(\.[0-9]+)?" %) (>= (count %) (min-token))))
       distinct))

(def ^:private word-suffixes
  "Stripped longest-first, one only. Enough to see that `enumeration` and
  `enumerating` are the same word, which raw substring matching cannot."
  ["ations" "ation" "ising" "izing" "ings" "ing" "ions" "ion" "ies" "ied"
   "es" "ed" "s"])

(defn- stem
  "The token with one morphological suffix removed, or nil.

  Never below the lexicon's `:answer-suffix-min-stem`, so nothing is
  shortened into a prefix that matches everything."
  [w]
  (some (fn [suf]
          (when (and (str/ends-with? w suf)
                     (>= (- (count w) (count suf))
                         (lexicon/tuning :claim-matching :answer-suffix-min-stem)))
            (subs w 0 (- (count w) (count suf)))))
        word-suffixes))

(defn number-token?
  "Whether an answer token is a figure rather than a word. The two halves of
  the coverage check treat them completely differently: a figure blocks a
  ship, a word advises."
  [token]
  (boolean (re-matches #"[0-9]+(\.[0-9]+)?" token)))

(defn- covered?
  "Whether `token` appears in the evidence.

  Numbers are matched exactly, against the artifacts alone. That is the strict
  half and it stays strict: an answer naming a size, a bound or a witness that
  nothing produced is the fabricated report this whole rung exists to catch.

  Words get three chances — the token itself, the token with hyphens
  normalised, and its stem — because a refusal over `residues` when the
  evidence says `residue` teaches the model to strip its prose rather than to
  verify anything."
  [token artifact-text word-text]
  (if (number-token? token)
    (str/includes? artifact-text token)
    (or (str/includes? word-text token)
        (and (str/includes? token "-")
             (or (str/includes? word-text (str/replace token "-" " "))
                 (str/includes? word-text (str/replace token "-" ""))))
        (when-let [s (stem token)] (str/includes? word-text s))
        ;; One derivational step further, for long words only: `computability`
        ;; against `computable` is the same complaint as `residues` against
        ;; `residue`, and no suffix list reaches it.
        (let [long-enough (lexicon/tuning :claim-matching :answer-prefix-token-length)
              prefix (lexicon/tuning :claim-matching :answer-prefix-match-length)]
          (and (>= (count token) long-enough)
               (str/includes? word-text (subs token 0 prefix)))))))

(defn observed-output
  "What this branch MEASURED, as one artifact-shaped entry for the figure rung,
  or nil when it measured nothing.

  On a coding run the only artifact anything produces is an accepted done's
  own answer (see the :artifact below), so the rung used to check a branch's
  figures against its siblings' answers and its own earlier ones — and never
  against the test run or `eval` it had just watched. Run 5f8de58c's exercise
  branch re-derived every figure in a single eval, exactly as the refusal
  told it to, was refused for all of them, and exhausted (karamazov-3s54).

  The corpus is the results of the branch's :verification-vocabulary calls
  (gates.edn — eval and shell): an output the harness ran and handed back is
  a measurement. A read_file or grep result is not — a test file's expected
  value is an input, which is the fabrication this rung exists to catch — and
  a refused `done`'s result echoes the answer's own figures, so it must never
  count either. `turn-rows` are journal/branch-turns rows."
  ([turn-rows] (observed-output turn-rows nil))
  ([turn-rows extra-vocab]
  (let [measuring (into (or (gates/tool-vocab :verification) #{}) extra-vocab)
        text (->> turn-rows
                  (filter #(contains? measuring (str (:tool_name %))))
                  (map #(str (:result %)))
                  (remove str/blank?)
                  (str/join "\n"))]
    (when (seq text)
      {:kind :observed :witness text}))))

(defn uncovered-tokens
  "Answer tokens no confirmed artifact mentions.

  The claim-evidence gate, deterministic and with no model in the path. An
  answer asserting a number that appears nowhere in the evidence is a
  fabricated report."
  ([answer artifacts] (uncovered-tokens answer artifacts nil))
  ([answer artifacts word-context]
   (let [artifact-text (str/lower-case
                        (str/join " " (for [a artifacts]
                                        (str (:claim a) " " (:code a) " "
                                             (pr-str (:witness a))))))
         ;; Words may also come from `word-context`: the problem statement the
         ;; harness handed the branch. Numbers get none of this — a figure has
         ;; to come from an artifact.
         word-text (str artifact-text " "
                        (str/lower-case
                         (if (coll? word-context)
                           (str/join " " (remove nil? word-context))
                           (str word-context))))]
     (remove #(covered? % artifact-text word-text) (answer-tokens answer)))))

(defn engages-problem?
  "Whether the answer shares any substantive vocabulary with the problem.

  The free rung, and deliberately the weakest one: lexical overlap cannot tell
  an answer to the question from an answer about the question's machinery.
  Zero overlap is the only thing it decides, and it decides it with no model
  in the path.

  A problem with no substantive vocabulary of its own — a stub, a test
  fixture — means there is nothing to be irrelevant to, and this passes."
  [problem answer]
  ;; Without the words that frame the REQUEST — "explain", "project", "chat"
  ;; (wordlists.edn :request-framing). They say what to do, not what about:
  ;; "explain the project in the chat" refused an accurate description of the
  ;; game for not saying "project", and the branch got past it by prefixing
  ;; "I am explaining the project in the chat" (karamazov-1wv9).
  (let [terms (set (remove (or (lexicon/wordlist :request-framing) #{})
                           (answer-tokens problem)))]
    (or (empty? terms)
        (boolean (some terms (answer-tokens answer))))))

;; --- the ship rungs as data (drg-4026 #44) -----------------------------------
;;
;; The model-free lexical rungs live in gates.edn :ship-gates and are
;; compiled HERE at load into predicate/message closures — the same pattern
;; as the steer gates (tier 3): the forms see the evidence keys as plain
;; locals, fns resolve in this namespace at compile, and the VALUES arrive
;; at fire time. Adding a rung is a data edit.

(defn unchecked-write?
  "Whether the branch wrote something and ran nothing that succeeded after its last write:
  a done on that is a claim no check backs (agenc-core's completion gate)."
  [branch]
  (let [ts (vec (:turns branch))
        writes (gates/tool-vocab :file-write)
        category (fn [t] (name (or (:category t) :none)))
        ;; A script that ran a program that succeeded is a check, and one that also
        ;; wrote checked its own write, so it is not the write a later check has to
        ;; follow. A successful eval is :neutral (base/ok), so that counts here:
        ;; requiring :success refused every eval check (tb21-code protein-assembly).
        ran? (fn [t] (and (:ran? t) (contains? #{"success" "neutral"} (category t))))
        last-write (last (keep-indexed (fn [i t] (when (or (contains? writes (str (:tool t)))
                                                           (and (:wrote t) (not (ran? t))))
                                                   i))
                                       ts))]
    (boolean
     (and last-write
          (not-any? (fn [t] (or (ran? t)
                                (and (contains? #{"eval" "shell" "run_check"} (str (:tool t)))
                                     (= "success" (category t))
                                     (not (:wrote t)))))
                    (subvec ts (inc last-write)))))))

(defn- compile-rung-form
  "In SCI, in the :ship home (samizdat.sandbox.sci): `str/…`, `checklist/…`,
  `exam/…` and this namespace's `engages-problem?`, `asks-the-reader?` and
  `unfinished-claim?` resolve as they did when the rungs were `eval`ed here,
  and nothing else does — gates.edn is agent-editable (karamazov-3vu1.9)."
  [form]
  (sandbox/form-fn :ship '[ctx]
           `(let [~'answer            (get ~'ctx :answer)
                  ~'problem           (get ~'ctx :problem)
                  ~'evidence          (get ~'ctx :evidence)
                  ~'uncovered-numbers (get ~'ctx :uncovered-numbers)
                  ;; Whether the branch's role may write: what covers a
                  ;; figure, and so what a refusal should ask for, differs.
                  ~'can-write?        (get ~'ctx :can-write? true)
                  ;; A reviewer or supervisor, whose answer is a verdict.
                  ~'advisory?         (get ~'ctx :advisory? false)
                  ;; The checklist items the answer has not accounted for
                  ;; (karamazov-dsfx); empty when nothing is owed.
                  ~'unaccounted-checklist (get ~'ctx :unaccounted-checklist)
                  ~'checklist-items   (get ~'ctx :checklist-items)
                  ;; `done` calls refused in an unbroken row before this one.
                  ~'done-streak       (get ~'ctx :done-streak 0)
                  ;; How many times each rung, by name, has already refused this
                  ;; branch: a rung that sends a branch back once reads this, as a
                  ;; streak resets whenever work comes between two dones.
                  ~'refused           (get ~'ctx :refused {})
                  ;; Pre-existing tests changed or deleted with no reason
                  ;; given (karamazov-fgsb); empty when none.
                  ~'unexplained-tests (get ~'ctx :unexplained-tests)
                  ;; The share of the run's time limit gone, nil without one, and the
                  ;; share at which it winds down.
                  ~'time-used         (get ~'ctx :time-used)
                  ;; A branch whose done delivers a verdict (reviewer, supervisor,
                  ;; worker), as against one held to the advisory rungs by its style.
                  ~'verdict?          (get ~'ctx :verdict? false)
                  ;; What the time-left rung says, from prompts/keep-working.md.
                  ~'keep-working      (get ~'ctx :keep-working)
                  ;; Its later refusals' words, and the share of the clock and the
                  ;; count they stop at (gates.edn :time-budget).
                  ~'keep-working-again (get ~'ctx :keep-working-again)
                  ~'keep-going-share  (get ~'ctx :keep-going-share)
                  ~'keep-going-max    (get ~'ctx :keep-going-max)
                  ;; Something was written and nothing ran after it, and what to say.
                  ~'unchecked-write?  (get ~'ctx :unchecked-write? false)
                  ~'check-before-done (get ~'ctx :check-before-done)
                  ;; The change is unusual against the project's history, and what
                  ;; to say (jolt-metrics' metrics.entropy).
                  ~'unusual-change    (get ~'ctx :unusual-change false)
                  ~'review-unusual    (get ~'ctx :review-unusual)
                  ~'wind-down         (get ~'ctx :wind-down)
                  ;; A supervisor stream is watching this run, a ship review it
                  ;; was asked for has not landed, and what to say meanwhile
                  ;; (karamazov-oi16.11).
                  ~'supervised?       (get ~'ctx :supervised? false)
                  ~'review-pending?   (get ~'ctx :review-pending? false)
                  ~'review-hold       (get ~'ctx :review-hold)
                  ;; A directive to this branch is queued and no boundary has
                  ;; delivered it yet, and what to say.
                  ~'unread-directive? (get ~'ctx :unread-directive? false)
                  ~'unread-hold       (get ~'ctx :unread-hold)
                  ;; The blind tester's failing commands that still fail when
                  ;; rerun now, and what to say.
                  ~'tester-still-failing (get ~'ctx :tester-still-failing)
                  ~'tester-hold       (get ~'ctx :tester-hold)]
              ~form)))

(def ship-gates
  "The lexical ship rungs, compiled from gates.edn :ship-gates.

  A function, memoized against the config generation, so adding or retuning a
  rung is the data edit the docstring in gates.edn promises. As a top-level
  def the rungs were compiled once at namespace load and `reload-config!`
  could not touch them."
  (util/generation-cache
   gates/gen
   #(mapv (fn [rung]
            (assoc rung
                   :when (compile-rung-form (:when rung))
                   :message (if (:message-form rung)
                              (compile-rung-form (:message-form rung))
                              (:message rung))))
          (gates/threshold :ship-gates))))

(defn- split-entry
  "A failure entry as [command expectation]: split at the earliest of
  `separators` that appears, or the whole entry as the command."
  [s separators]
  (let [hits (keep (fn [sep] (when-let [i (str/index-of s sep)] [i sep])) separators)]
    (if-let [[i sep] (first (sort-by first hits))]
      [(str/trim (subs s 0 i)) (str/trim (subs s (+ i (count sep))))]
      [(str/trim s) nil])))

(defn rerun-checks
  "Rerun the blind tester's failure `entries` (\"<command> — <what it expected>\")
  in the run's root, each distinct command once (gates.edn :tester), as
  {:failing [{:command :expected [..] :output}] :passing [command]
   :not-runnable [command]}. An entry whose command the shell cannot find or
  run (exit 126 or 127) is prose, not a check (\"NOT SETTLED: ...\"), and holds
  nothing. A command the policy refuses or asks about is in none of them."
  [ctx entries]
  (let [{:keys [command-separators rerun-timeout-seconds output-chars]} (gates/threshold :tester)]
    (if-not (seq command-separators)
      {:failing [] :passing [] :not-runnable []}
      (let [parsed (for [entry entries
                         :let [[command expectation] (split-entry (str entry) command-separators)]
                         :when (not (str/blank? command))]
                     [command expectation])
            commands (distinct (map first parsed))
            expected (reduce (fn [m [c e]] (cond-> m e (update c (fnil conj []) e))) {} parsed)
            runs (for [command commands
                       :let [r (policy/run-shell (cond-> (assoc (select-keys ctx [:conn :run-id :root])
                                                                :args {:command command})
                                                   rerun-timeout-seconds
                                                   (assoc :timeout-ms (* 1000 rerun-timeout-seconds))))]
                       :when (not (contains? #{:deny :ask} (get-in r [:policy :effect])))]
                   [command r])
            exit-of (fn [r] (or (:exit r) (get-in r [:data :exit])))
            not-a-command? (fn [r] (contains? #{126 127} (exit-of r)))]
        {:failing (vec (for [[command r] runs
                             :when (and (contains? #{:failure :timeout} (:category r))
                                        (not (not-a-command? r)))]
                         {:command command
                          :expected (get expected command [])
                          :output (let [o (str (:result r))]
                                    (if (and output-chars (> (count o) output-chars))
                                      (subs o (- (count o) output-chars))
                                      o))}))
         :passing (vec (for [[command r] runs :when (= :success (:category r))] command))
         :not-runnable (vec (for [[command r] runs :when (not-a-command? r)] command))}))))

(defn tester-still-failing
  "The blind tester's latest reported failures whose command still fails when
  rerun now, as {:command :expected [..] :output} (see rerun-checks)."
  [ctx]
  (:failing (rerun-checks ctx (journal/tester-failing (:conn ctx) (:run-id ctx)))))

(defn ship-gate-rung
  "The first lexical ship rung that fires on this evidence, as `{:name :message}`,
  or nil."
  [evidence]
  (some (fn [rung]
          (when ((:when rung) evidence)
            (let [m (:message rung)]
              {:name (:name rung) :message (if (fn? m) (m evidence) m)})))
        (cond->> (ship-gates)
          (:advisory? evidence) (filter :advisory?)
          ;; A style may name the only rungs it keeps (gates.edn :styles :done-rungs).
          (:done-rungs evidence) (filter #(contains? (:done-rungs evidence) (:name %))))))

(defn ship-gate-block
  "The first lexical ship rung that fires on this evidence, or nil. Pure —
  `done` computes the evidence and calls this.

  On an ADVISORY branch (`:advisory?` in the evidence) only the rungs marked
  `:advisory? true` apply: its answer is a verdict that quotes the run's own
  figures, so the evidence rungs do not fit it, but some — that there is an
  answer at all — do, and which is a gates.edn decision."
  [evidence]
  (:message (ship-gate-rung evidence)))

;; --- the give_up rungs ------------------------------------------------------

(defn- compile-give-up-form
  "Like compile-rung-form, with the symbols a give_up rung sees. Its own
  bindings rather than a shared set, because a rung that could reference
  `answer` here would compile and always read nil."
  [form]
  (sandbox/form-fn :ship '[ctx]
           `(let [~'reason  (get ~'ctx :reason)
                  ~'problem (get ~'ctx :problem)
                  ~'floor   (get ~'ctx :floor)]
              ~form)))

(def give-up-gates
  "The lexical give_up rungs, compiled from gates.edn :give-up-gates.
  Memoized against the config generation like `ship-gates`, so retuning them
  is the data edit gates.edn promises."
  (util/generation-cache
   gates/gen
   #(mapv (fn [rung]
            (assoc rung
                   :when (compile-give-up-form (:when rung))
                   :message (if (:message-form rung)
                              (compile-give-up-form (:message-form rung))
                              (:message rung))))
          (gates/threshold :give-up-gates))))

(defn give-up-block
  "The first give_up rung that fires, or nil.

  ABANDONING IS THE ONE ENDING THAT HAS TO EXPLAIN ITSELF, and until
  karamazov-ylte.1 it was the only one with no gate at all: `done` faces four
  lexical rungs plus verification, and `give_up` took an optional string and
  defaulted it to \"no reason given\". Of the four ways a branch can end that
  made this the cheapest, and a loop teaches by what it makes cheap.

  Lexical and model-free, like the ship rungs beside it. The bar is not
  'convince a judge' — it is that the branch spent a sentence naming what it
  tried and what stopped it, which a branch that is genuinely blocked can
  always do and a branch that has merely stopped cannot."
  [reason problem]
  (let [ctx {:reason reason :problem problem
             :floor (gates/threshold :give-up-reason-floor)}]
    (some (fn [rung]
            (when ((:when rung) ctx)
              (let [m (:message rung)]
                (if (fn? m) (m ctx) m))))
          (give-up-gates))))

;; --- shipping ---------------------------------------------------------------

(declare done*)

(defn await-review
  "`review` (journal/review-state) after waiting for it to land, when it is
  pending: re-read with `read` every `:poll-ms` until it is not or `:wait-ms`
  has passed, then returned as it stands. A pending review answered with a
  refusal had the branch call done again and again: ctb-r12
  payments-pipeline-fix spent 22 turns that way during one review and ran out
  at its turn cap. `:now` and `:sleep!` are the clock, for tests."
  [read review {:keys [wait-ms poll-ms now sleep!]}]
  (if-not (:pending? review)
    review
    (let [deadline (+ (now) wait-ms)]
      (loop [r review]
        (if (or (not (:pending? r)) (>= (now) deadline))
          r
          (do (sleep! (min poll-ms (max 0 (- deadline (now)))))
              (recur (read))))))))

(defn assumptions-of
  "done's `assumptions`, normalized: [{:question :chosen :alternatives :why}]
  with blanks dropped. A string entry is a question with its answer unstated."
  [ctx]
  (let [raw (base/arg ctx :assumptions)
        raw (if (string? raw) (try (json/read-str raw) (catch Throwable _ [raw])) raw)
        txt #(some-> % str str/trim not-empty)
        get* (fn [m k] (or (get m k) (get m (name k))))]
    (vec (for [e (if (sequential? raw) raw [])
               :let [m (if (map? e) e {:question e})
                     q (txt (get* m :question))]
               :when q]
           (cond-> {:question q}
             (txt (get* m :chosen)) (assoc :chosen (txt (get* m :chosen)))
             (seq (get* m :alternatives)) (assoc :alternatives (str/join ", " (keep txt (get* m :alternatives))))
             (txt (get* m :why)) (assoc :why (txt (get* m :why))))))))

(defmethod base/run-tool "done" [{:keys [branch] :as ctx}]
  ;; A ROLE'S OUTPUT CONTRACT first (karamazov-05z0.14): a role that declares
  ;; one in roles.edn :output finishes with a `result` that fits it, so the
  ;; caller reads a value instead of parsing the answer's prose and failing
  ;; open on whatever it could not read. A result that does not fit is a
  ;; malformed call, answered with the contract — the branch tries again on
  ;; its next turn.
  (if-let [schema (roles/output-schema (:role branch))]
    (let [result (base/arg ctx :result)
          result (if (string? result)
                   (try (json/read-str result) (catch Throwable _ result))
                   result)
          result (if (map? result) (roles/coerce-result schema result) result)
          problem (if (map? result)
                    (roles/result-problems schema result)
                    :missing)]
      (if problem
        (base/malformed branch (prompt/render "done-result"
                                              {:schema (pr-str schema)
                                               :missing (= :missing problem)
                                               :problem (when-not (= :missing problem) (pr-str problem))}))
        ;; A tester failure must be a command that FAILS: the done-time rerun
        ;; reads its exit code, and a check that prints a defect and exits 0
        ;; reran as a pass and shipped it (music-harmony one-music-1). Refused
        ;; up to :tester :check-refusals times, then taken as it is.
        ;; Never on the last turn: refused there, the tester ended with no
        ;; report at all (music-harmony one-music-2).
        (let [failing (get result "failing" (get result :failing))
              {:keys [check-refusals]} (gates/threshold :tester)
              turns-left? (let [mt (:max-turns ctx)] (or (nil? mt) (< (or (:turn ctx) 0) mt)))
              checked (when (and (= :tester (:role branch)) (seq failing) check-refusals turns-left?
                                 (< (state/done-streak branch) check-refusals))
                        (rerun-checks ctx failing))]
          (if (or (seq (:passing checked)) (seq (:not-runnable checked)))
            (base/malformed branch (prompt/render "tester-check-passes"
                                                  {:commands (:passing checked)
                                                   :not-runnable (:not-runnable checked)}))
            (let [r (done* ctx)]
              (cond-> r
                (:done? r) (assoc-in [:branch :final-result] (walk/keywordize-keys result))))))))
    (done* ctx)))

(defn- done* [{:keys [branch] :as ctx}]
  ;; Slimmed from the proof harness's seven-rung ship gate: the audit, review
  ;; and LLM-relevance rungs left with the judge machinery. What remains is
  ;; every rung that runs with no model in the path — an answer must exist,
  ;; its figures must come from the evidence, and it must engage the problem
  ;; — now data-defined (gates.edn :ship-gates, drg-4026 #44). The coding
  ;; loop's ship gate (tests pass, review passed) rebuilds on this seam.
  (let [answer (base/arg ctx :answer)
        ;; The answer's checklist entries (karamazov-dsfx). Their evidence is
        ;; part of what the answer claims, so the figure rung reads it too.
        accounted (checklist/entries (base/arg ctx :checklist))
        claimed (str/join "\n" (cons (str answer) (keep :evidence (vals accounted))))
        ;; An ADVISORY branch (a reviewer or supervisor role loop) delivers a
        ;; VERDICT through done, not shippable work: it quotes the run's own
        ;; figures ("19 tests, 7 failed") and, on a red tree, describes the
        ;; redness it is reporting. The figure rung demanded artifacts for
        ;; those numbers and the verify rung demanded the very green the
        ;; verdict may be saying is absent, so every advisory role ground out
        ;; its whole budget unable to say what it had concluded, and the
        ;; caller read an exhaustion fallback instead of the verdict
        ;; (karamazov-t86 — observed on every supervisor branch of three
        ;; consecutive live runs). run-role marks the branch.
        ;; The lean style finishes on the answer, as an advisory branch does.
        advisory? (boolean (or (:advisory? branch)
                               (:lenient-done? (gates/style (:config ctx)))))
        confirmed (state/confirmed-artifacts branch)
        ;; Plus what the branch itself measured — its eval and shell output
        ;; off the journal. Computed here and banked nowhere: it is evidence
        ;; for THIS check, not an artifact to share (karamazov-3s54).
        observed (when (and (:conn ctx) (:run-id ctx))
                   (observed-output
                    (journal/branch-turns (:conn ctx) (:run-id ctx) (:id branch))
                    ;; A role that cannot write describes what it read, and
                    ;; may quote it (gates.edn :tool-vocab :describing).
                    (when-not (roles/may-use? (:role branch) "write_file")
                      (gates/tool-vocab :describing))))
        own (concat confirmed (state/empirical-artifacts branch)
                    (when observed [observed]))
        ;; And what the rest of the run established: a branch is shown the
        ;; shared-artifact block, so refusing the answer that cites it would
        ;; punish the branch for reading what the harness handed it (vf-b9c).
        elsewhere (when (and (:conn ctx) (:run-id ctx))
                    (journal/corroborating-artifacts
                     (:conn ctx) (:run-id ctx) (:id branch)))
        evidence (concat own elsewhere)
        problem (:problem branch)
        uncovered (uncovered-tokens claimed evidence [problem])
        uncovered-numbers (filter number-token? uncovered)
        borrowed (when (seq elsewhere)
                   (seq (remove (set uncovered)
                                (uncovered-tokens claimed own [problem]))))
        held (when (and (:conn ctx) (:run-id ctx) (:id branch))
               (tasks/held-by (:conn ctx) (:run-id ctx) (:id branch)))
        criteria (when-not advisory?
                   (acceptance/normalize (get-in ctx [:config :run :acceptance])))
        ;; THE CHECKLIST (karamazov-dsfx): what this answer must account
        ;; for, item by item. The list items of what the branch was asked —
        ;; the run's problem, or for a board piece its task's contract — its
        ;; task's tests, what it declared with plan, and for a branch holding
        ;; no task the run's acceptance criteria. An advisory branch's
        ;; verdict owes none.
        ;; A board REVISION branch carries its task on the branch while the
        ;; claim stays with the original branch id (board.clj), so held-by
        ;; misses it; it still works a task and is not the run's answer (run
        ;; 582980ef's T1r1 was asked for another piece's HUD).
        works-task? (or (some? held) (some? (:task branch)))
        run-level? (not works-task?)
        binds? (fn [source] (or (not (contains? (:run-level (checklist/policy)) source)) run-level?))
        items (when-not advisory?
                (checklist/items {:acceptance (when (binds? :acceptance) criteria)
                                  :task-tests (:tests held)
                                  :declared (state/checklist branch)
                                  :problem (if held (:contract held) problem)
                                  :whole-problem? works-task?}))
        ;; THE EXAM RATCHET (karamazov-fgsb): every test that was there when
        ;; the run started and is not in the tree unchanged, and the reasons
        ;; the answer gives. An explanation journalled earlier in the run for
        ;; the same state of the test counts, so a sibling shipping over a
        ;; change it did not make is not asked about it.
        explained (exam/explanations (base/arg ctx :changed_tests))
        touched-tests (when (and (not advisory?) (:root ctx) (:git-baseline ctx)
                                 (= :explain (:at-done (exam/policy))))
                        (let [root (:root ctx) base (:git-baseline ctx)
                              now (fn [p] (when-let [abs (files/resolve-under-root root p)]
                                            (let [f (java.io.File. ^String abs)]
                                              (when (.isFile f) (slurp f)))))]
                          (exam/touched
                           (for [p (gitdiff/changed-files root base)
                                 :when (exam/test-path? p)]
                             {:path p :before (gitdiff/file-at root base p) :after (now p)}))))
        prior-explained (when (and (seq touched-tests) (:conn ctx) (:run-id ctx))
                          (into #{} (comp (mapcat :entries)
                                          (map (juxt :path :test :after-hash)))
                                (journal/notes (:conn ctx) (:run-id ctx) :tests-explained)))
        ;; AN UNUSUAL CHANGE (jolt-metrics' metrics.entropy): the run's change
        ;; moved the code's information content far more than the project's
        ;; commits do. Read on a first done only, and not for a verdict.
        review? (and (not advisory?) (:root ctx) (:git-baseline ctx)
                     (zero? (state/done-streak branch)))
        unusual (when review?
                  (code-metrics/unusual-change (:root ctx) (:git-baseline ctx)
                                               (gates/threshold :code-metrics)))
        ;; And a file it changed whose words stand out from the project's others.
        odd-files (when review?
                    (code-metrics/unusual-file-change (:root ctx) (:git-baseline ctx)
                                                      (gates/threshold :code-metrics)))
        ;; Whether a supervisor is watching and a review it was asked for is
        ;; still out (karamazov-oi16.11). A branch that delivers a verdict is
        ;; never held, so it skips the read — keyed on the BRANCH, not on
        ;; `advisory?`, which lean also sets for its implementer and which
        ;; kept the review from ever running there.
        read-review #(journal/review-state (:conn ctx) (:run-id ctx)
                                           (gates/review-max-wait (:config ctx))
                                           {:tester? (gates/tester-applies? (:config ctx))})
        review (when (and (not (:advisory? branch)) (:conn ctx) (:run-id ctx))
                 (let [r (read-review)
                       {:keys [done-wait-seconds done-poll-seconds]} (gates/threshold :ship-review)]
                   ;; Already told once that the review is out: wait for it here,
                   ;; in this call, instead of refusing again.
                   ;; Only where a supervisor stream is running to answer it: a
                   ;; run without one (a replay, a tool called on its own) would
                   ;; sit out the whole wait for a review nobody writes.
                   (if (and done-wait-seconds done-poll-seconds (:supervisor-live? ctx)
                            (get (:ship-refused branch) :supervisor-review))
                     (await-review read-review r {:wait-ms (* 1000 done-wait-seconds)
                                                  :poll-ms (* 1000 done-poll-seconds)
                                                  :now #(System/currentTimeMillis)
                                                  :sleep! cancel/sleep!})
                     r)))
        time-used (gates/time-used (get-in ctx [:config :run :time-limit-seconds])
                                   (:started-ms ctx) (System/currentTimeMillis))
        wind-down (:wind-down (gates/threshold :time-budget))
        ;; The blind tester's reported failures, rerun now: a review that
        ;; approved past them does not make them pass (vf2-speedup-networkx).
        still-failing (when (and (not (:advisory? branch)) (:conn ctx) (:run-id ctx)
                                 time-used wind-down (< time-used wind-down)
                                 (gates/tester-applies? (:config ctx)))
                        (tester-still-failing ctx))
        ;; Directives queued for this branch that no boundary has delivered:
        ;; a done ahead of them ships without the branch having read them.
        unread (when (and (:conn ctx) (:run-id ctx) (:id branch))
                 (let [kinds (set (:unread-kinds (gates/threshold :ship-review)))]
                   (filter #(contains? kinds (:kind %))
                           (interventions/pending (:conn ctx) (:run-id ctx) (:id branch)))))
        rung (ship-gate-rung
                {:answer answer :problem problem
                 :refused (or (:ship-refused branch) {})
                 :evidence evidence
                 :uncovered-numbers uncovered-numbers
                 :can-write? (roles/may-use? (:role branch) "write_file")
                 :advisory? advisory?
                 :done-rungs (some-> (gates/style (:config ctx)) :done-rungs set)
                 :unaccounted-checklist (checklist/unaccounted items accounted)
                 :checklist-items items
                 :done-streak (state/done-streak branch)
                 :time-used time-used
                 :wind-down wind-down
                 :tester-still-failing still-failing
                 :tester-hold (when (seq still-failing)
                                (prompt/render "tester-failures-hold" {:failing still-failing}))
                 :supervised? (:supervised? review)
                 :review-pending? (:pending? review)
                 :review-hold (prompt/render "ship-review-hold" {:pending (:pending? review)})
                 :unread-directive? (boolean (seq unread))
                 :unread-hold (when (seq unread)
                                (prompt/render "unread-directive-hold"
                                               {:issuers (str/join ", " (distinct (map :issued_by unread)))}))
                 :verdict? (boolean (:advisory? branch))
                 :keep-working (prompt/prompt "keep-working")
                 :keep-working-again (prompt/prompt "keep-working-again")
                 :keep-going-share (:keep-going-share (gates/threshold :time-budget))
                 :keep-going-max (:keep-going-max (gates/threshold :time-budget))
                 :unchecked-write? (unchecked-write? branch)
                 :check-before-done (prompt/prompt "check-before-done")
                 :unusual-change (boolean (or unusual (seq odd-files)))
                 :review-unusual (when (or unusual (seq odd-files))
                                   (prompt/render "unusual-change"
                                                  {:change (some? unusual)
                                                   :z (some-> unusual :z double abs (->> (format "%.1f")))
                                                   :added (some-> unusual :delta pos?)
                                                   :commits (:commits unusual)
                                                   :files (str/join ", " (map #(str "`" % "`") (take 5 (:files unusual))))
                                                   :odd (seq odd-files)
                                                   :odd-files (str/join ", " (for [{:keys [path z]} (take 5 odd-files)]
                                                                              (format "`%s` (%.1f)" path (double z))))}))
                 :unexplained-tests (exam/unexplained touched-tests explained (or prior-explained #{}))})
        block (:message rung)
        ;; The test rung — what makes the loop test-driven rather than one-shot.
        ;; `done` is not terminal until the unit's tests actually pass: run the
        ;; unit's tests, and a red / hollow / untested result is fed back so the
        ;; branch keeps iterating. Verification is FOCUSED — it runs only the
        ;; test namespaces the branch touched, so the loop iterates in seconds
        ;; against its own new test. On when a :verify-cmd is set or
        ;; :verify-focused? is true; loops with neither behave exactly as before.
        verify-cmd (get-in ctx [:config :run :verify-cmd])
        verify-focused? (get-in ctx [:config :run :verify-focused?] false)
        ;; Paired samples that passed on this very program are its test: a
        ;; program with them has nothing further to pin.
        require-test? (and (get-in ctx [:config :run :require-test?] true)
                           (not (verify/samples-pinned? (:root ctx) (:green-check branch))))
        ;; THE TEST FILE THIS PIECE WAS DELEGATED, from the task it holds.
        ;; A split leaves the tree RED on purpose — the stubs are the failing
        ;; tests — so a child that ran the whole suite would drown in its
        ;; siblings' unimplemented work and conclude it had broken something.
        ;; Its contract names the tests that define ITS delivery, and those are
        ;; the ones it is judged on (karamazov-ioo.15).
        ;; THE HELD TASK AND ANY PIECES UNDER IT. A branch assembling a split
        ;; is judged on its own contract AND on every child's, which is what
        ;; makes the parent's freedom to adjust the pieces safe: it may reshape
        ;; a signature that turned out awkward, and it may not quietly break a
        ;; piece that met its contract. A branch with no children reduces to
        ;; the plain delegated case, and a branch holding nothing to the old
        ;; behaviour exactly.
        specs (when held
                (into [held] (when (:conn ctx) (tasks/children-of (:conn ctx) (:id held)))))
        contracted-tests (->> specs
                              (map #(str (:tests %)))
                              (filter verify/test-file?)
                              distinct
                              vec
                              not-empty)
        ;; THE OTHER HALF OF THE CONTRACT, and the half green tests cannot see:
        ;; are the functions it was handed implemented. The composition calls
        ;; them by name, so a test passing around a hollow stub, or a stub
        ;; deleted rather than filled, leaves that caller broken. Read off the
        ;; tree at ship time rather than trusted.
        source-of (fn [path]
                    (when-let [abs (files/resolve-under-root (:root ctx) path)]
                      (let [f (java.io.File. ^String abs)]
                        (when (.isFile f) (slurp f)))))
        unfilled (vec (distinct
                       (mapcat (fn [t]
                                 (let [file (not-empty (str (:stub_file t)))
                                       owed (when (not-empty (str (:stubs t)))
                                              (str/split (str (:stubs t)) #","))]
                                   (when (and file (seq owed))
                                     ;; A file gone or escaping the root leaves
                                     ;; everything it should define unfilled:
                                     ;; the honest answer, and the safe one.
                                     (stubs/unfilled (source-of file) owed))))
                               specs)))
        stub-file (not-empty (str (:stub_file held)))
        ;; A contract that names tests turns the rung ON by itself. The whole
        ;; point of the delegation is that those tests define delivery, so a
        ;; piece must not ship without them having been run — whether or not
        ;; the run happened to configure verification.
        verify-on? (and (not advisory?)
                        (nil? block)
                        ;; A role that cannot write has no change to verify:
                        ;; the answerer's reply is its whole deliverable, and
                        ;; this rung refused it for changing no files — run
                        ;; 3020cbca's branches wrote four documents to get
                        ;; past it (karamazov-1wv9). A role the table does not
                        ;; name may write, so every other run is as before.
                        (roles/may-use? (:role branch) "write_file")
                        (or verify-focused? contracted-tests
                            (not (str/blank? (str verify-cmd)))))
        changed (when verify-on? (gitdiff/changed-files (:root ctx) (:git-baseline ctx)))
        ;; Prefer the focused command; fall back to the configured one. Run only
        ;; when the cheap pre-checks (nothing changed / no test yet) haven't
        ;; already doomed the ship — a wasted suite run is a wasted minute.
        ;;
        ;; The contracted tests are focused on ALONGSIDE whatever the branch
        ;; touched, not instead of it: a child that wrote extra tests of its own
        ;; should have them run too, and a child that edited a sibling's test
        ;; file should have to face it.
        focus (distinct (concat contracted-tests
                                (when (or verify-focused? contracted-tests) changed)))
        cmd (when verify-on? (or (verify/focused-cmd focus) verify-cmd))
        pre-doomed? (or (and (some? changed) (empty? changed))
                        (and require-test? (some? changed)
                             (verify/owes-test? changed)
                             (nil? contracted-tests)))
        ;; Through the run's memory of this tree (gates.edn :verify-memo):
        ;; :feature/verify runs the same command on the same tree next.
        vresult (when (and verify-on? cmd (not pre-doomed?))
                  (verify/run-remembered (:run-id ctx) (:root ctx) cmd
                                         (get-in ctx [:config :run :verify-timeout-ms])))
        verify-block (verify/verify-block
                      {:verify-on? verify-on? :result vresult
                       :changed changed :require-test? require-test?
                       :contracted-tests contracted-tests
                       :unfilled unfilled :stub-file stub-file})
        block (or block verify-block)
        ;; THE ACCEPTANCE RUNG (karamazov-a6mj.2): criteria the OPERATOR
        ;; wrote before the run, in .samizdat/config.edn — which the run
        ;; cannot write — checked over the tree as it stands. Only the :check
        ;; criteria run here: this gate is model-free like every other rung
        ;; in it, and the :judge criteria wait for the critic role at
        ;; :feature/verify. Not paid for when an earlier rung already
        ;; refused, on ship-verify's economy — the answer is going back
        ;; anyway. system/start! validated the spec, so normalize cannot
        ;; throw here on a spec that let the system come up.
        acceptance (when (and (seq criteria) (nil? block))
                     (acceptance/check
                      criteria
                      {:kinds #{:check}
                       :run-check #(verify/run-remembered
                                    (:run-id ctx) (:root ctx) %
                                    (get-in ctx [:config :run :verify-timeout-ms]))}))
        block (or block (some-> acceptance acceptance/refusal))
        ;; The accounted checklist rides on the shipped answer: the critic
        ;; and the operator read the claims, and a `met` with nothing behind
        ;; it is visible where the answer is judged.
        answer (if (seq items) (str answer (checklist/render items accounted)) answer)
        reasons (exam/explained-record touched-tests explained prior-explained)
        answer (if (seq reasons) (str answer (exam/render touched-tests explained prior-explained)) answer)
        ;; What the run decided without asking (karamazov-kfnn.8), on the
        ;; answer where the operator reads it and can overrule it.
        assumed (assumptions-of ctx)
        answer (if (seq assumed)
                 (str answer "\n\n" (str/trim (prompt/render "done-assumptions" {:entries assumed})))
                 answer)]
    (when (and (nil? block) (seq assumed) (:conn ctx) (:run-id ctx))
      (journal/note! (:conn ctx) (:run-id ctx) :assumptions
                     {:branch-id (:id branch) :turn (:turn ctx) :data {:entries assumed}}))
    (when (and (nil? block) (seq reasons) (:conn ctx) (:run-id ctx))
      (journal/note! (:conn ctx) (:run-id ctx) :tests-explained
                     {:branch-id (:id branch) :turn (:turn ctx) :data {:entries reasons}}))
    (when (and (seq items) (:conn ctx) (:run-id ctx))
      (journal/note! (:conn ctx) (:run-id ctx) :checklist
                     {:branch-id (:id branch) :turn (:turn ctx)
                      :data (assoc (checklist/record items accounted) :shipped? (nil? block))}))
    ;; Journalled whether the tests RAN or not. A rung that was configured on
    ;; and then did nothing used to leave no trace at all — the note fired only
    ;; when there was a result — so a run that shipped unverified looked
    ;; identical in the record to one that shipped green. `:ran false` with a
    ;; reason is the difference between a gate that passed and a gate that was
    ;; never asked.
    ;; The live tally, so a supervisor can see the gate being skipped WHILE it
    ;; is happening rather than by reading the journal afterwards.
    (when verify-on?
      (let [on-branch (when (and (:run-id ctx) (:id branch))
                        [(:run-id ctx) (:id branch)])]
        (session/observe! (if vresult
                            [:verify (if (:green? vresult) :green :red)]
                            [:verify :skipped])
                          on-branch)
        (when vresult (session/observe! [:verify :ran] on-branch))))
    (when (and verify-on? (:conn ctx) (:run-id ctx))
      (journal/note! (:conn ctx) (:run-id ctx) :ship-verify
                     {:branch-id (:id branch) :turn (:turn ctx)
                      :data (if vresult
                              {:ran true
                               :green (:green? vresult) :timeout (:timeout? vresult)
                               :blocked (some? verify-block)}
                              {:ran false
                               :blocked (some? verify-block)
                               ;; A keyword, not a sentence: this is a journal
                               ;; row somebody queries, and a stable token is
                               ;; worth more to whoever is counting than prose
                               ;; that reads nicely once.
                               :why (cond
                                      (nil? changed) :no-git-baseline
                                      (empty? changed) :nothing-changed
                                      (nil? cmd) :no-test-among-changed
                                      :else :pre-checks-decided)})}))
    ;; Per criterion, whichever way it went: the table is what a reader of
    ;; the run — and the arena's measure — sees of the operator's definition
    ;; of done, and a criterion not run here says so ("not run") rather than
    ;; reading as met.
    (when (and acceptance (:conn ctx) (:run-id ctx))
      (journal/note! (:conn ctx) (:run-id ctx) :acceptance
                     {:branch-id (:id branch) :turn (:turn ctx)
                      :data {:at "done"
                             :passed? (acceptance/all-passed? acceptance)
                             ;; Bounded like every judgement the harness
                             ;; journals (karamazov-3htz): a check's output
                             ;; is a test log, and a test log can be long.
                             :results (mapv #(update % :output
                                                     (fn [o] (util/truncate-middle
                                                              (str o)
                                                              (:reply-chars (gates/threshold :verdict-record)))))
                                            acceptance)}}))
    ;; Journalled whether or not anything blocked, so the run record still
    ;; shows what the lexical check saw even though words no longer decide.
    (when-let [words (and (:conn ctx) (:run-id ctx)
                          (seq (remove number-token? uncovered)))]
      (journal/note! (:conn ctx) (:run-id ctx) :uncovered-words
                     {:branch-id (:id branch) :turn (:turn ctx)
                      :data {:words (vec (take 20 words)) :blocked? (some? block)}}))
    (when (and borrowed (:conn ctx) (:run-id ctx))
      (journal/note! (:conn ctx) (:run-id ctx) :cross-branch-citation
                     {:branch-id (:id branch) :turn (:turn ctx)
                      :data {:tokens (vec (take 20 borrowed))
                             :sources (vec (distinct (keep :branch_id elsewhere)))}}))
    ;; A rung may name a note to journal the first time it refuses a branch —
    ;; :supervisor-review asks the supervisor stream for its review that way.
    ;; And may name a branch to TELL, through the directive queue: a supervisor
    ;; pass already running reads its brief only at the start, so a review
    ;; asked for mid-pass reached nobody until the hold ran out (tb21-review
    ;; dna-assembly). The notice lands at that branch's next turn.
    (when-let [spec (and rung (:conn ctx) (:run-id ctx)
                         (not (get (:ship-refused branch) (:name rung)))
                         (some #(when (= (:name rung) (:name %)) %) (ship-gates)))]
      (when-let [k (:note-once spec)]
        (journal/note! (:conn ctx) (:run-id ctx) (keyword (name k))
                       {:branch-id (:id branch) :turn (:turn ctx)
                        :data {:answer (str answer) :rung (:name rung) :branch (:id branch)}}))
      (when-let [{to :branch p :prompt by :issued-by} (:tell spec)]
        (try (interventions/submit! (:conn ctx) (:run-id ctx)
                                    {:branch-id to :kind "message" :issued-by by
                                     :payload (prompt/render p {:branch (:id branch) :turn (:turn ctx)
                                                                :wait (gates/review-max-wait (:config ctx))
                                                                :answer (str answer)})})
             (catch Throwable e
               (log/warn "ship: telling" to "failed:" (ex-message e))))))
    (if block
      ;; Which lexical rung refused, counted on the branch for `refused`. The later
      ;; blocks (verify, acceptance) apply only when no rung fired.
      (base/fail (cond-> branch rung (update-in [:ship-refused (:name rung)] (fnil inc 0)))
                 (str "`done` refused.\n\n" block) :done-block block)
      (cond->
       {:branch (assoc branch :final-answer answer :status :done)
        :category :success
        :progress? true
        :done? true
        :answer answer
        ;; The green point the safe-state rung rewinds to (loop.clj tool-step
        ;; consumes this): done with the suite actually passing is the branch's
        ;; last known-good state.
        :verified-green? (boolean (:green? vresult))
        :result (str "Answer accepted.\n\n" answer)}

        ;; A green ship-verify IS this loop's confirmed artifact.
        ;;
        ;; The proof engines produced :confirmed artifacts and left with the
        ;; proof harness, and nothing replaced them — so `confirmed-artifacts`
        ;; was empty on every run, by construction, and everything keyed on it
        ;; was dead code that still read like live policy: the milestone,
        ;; branch-out and emergency-review gates could not fire, `shareable?`
        ;; admitted nothing so the shared pool stayed empty (and with it
        ;; corroborating-artifacts and seed-from-run!), the figure-coverage
        ;; ship rung had no evidence to check figures against, two of the
        ;; winner rubric's five components were always 0, and arbiter's
        ;; `progressed?` — which is how prologue-cap and progress-stalled
        ;; settle — could never be true.
        ;;
        ;; A test run the harness itself spawned and observed exit 0 is the
        ;; coding loop's exact analogue of an engine confirmation: machine-
        ;; checked, not self-reported, and produced by the same
        ;; verify-before-you-ship discipline. So emit one.
        ;;
        ;; :tier :slow because a real test run is not a one-shot syntax check
        ;; — it is the cross-check the rubric's slow-seen component means.
        (:green? vresult)
        (assoc :artifact {:kind :test
                          :claim answer
                          :code cmd
                          :verdict :pass
                          :claim-status :confirmed
                          :tier :slow})))))

(defmethod base/run-tool "give_up" [{:keys [branch] :as ctx}]
  ;; The rungs are in gates.edn; see `give-up-block` for why this ending has
  ;; any at all. An ADVISORY branch is exempt for the same reason it is exempt
  ;; from the ship rungs (karamazov-t86): a reviewer or supervisor loop
  ;; reporting that it cannot reach a verdict is delivering that verdict, and
  ;; holding it to a contract about project work would strand it.
  (let [reason (str (base/arg ctx :reason))
        blocks (or (:give-up-blocks branch) 0)
        ;; BOUNDED, and the bound is not optional. :max-done-blocks is "how
        ;; often `done` may be refused before the branch is told to give up",
        ;; so giving up IS the escape hatch from a refused done — gating it
        ;; with no ceiling leaves a stuck branch refused at both exits and
        ;; spending its budget being told no, which is the quiet spin these
        ;; rungs exist to stop, rebuilt one door along. Fail-open on
        ;; cells/critic.clj's reasoning: a backstop that can wedge the loop is
        ;; worse than no backstop.
        relieved? (>= blocks (gates/threshold :max-give-up-blocks))
        block (when-not (or (:advisory? branch) relieved?)
                (give-up-block reason (:problem branch)))]
    (if block
      ;; :done-block, NOT a key of its own, and the existing wiring says this
      ;; is right: gates.edn's :settle-called already lists `give_up` in the
      ;; :done-blocked gate's vocabulary, so that gate was always meant to
      ;; cover both terminal calls. A key nothing reads would mean a refused
      ;; give_up drew no steer and spent no :max-done-blocks budget.
      (base/fail (assoc branch :give-up-blocks (inc blocks))
                 (str "`give_up` refused.\n\n" block)
                 :done-block block)
      {:branch (assoc branch :status :abandoned :inactive-reason reason)
       :category :neutral :progress? false :gave-up? true
       ;; What the branch could not do is end CHEAPLY. When the ceiling
       ;; relieves it the abandonment still lands, and the record carries the
       ;; fact that the account never came — a finding rather than a silence.
       :gave-up-unaccounted? (boolean (and relieved? (seq (str reason))))
       :result (str "Gave up: " reason)})))

;; --- forking ----------------------------------------------------------------

;; Tier 1b: the cap is gates.edn :max-branch-theses — data, so a project
;; retunes its fork budget at runtime without a rebuild.

(defmethod base/run-tool "branch_theses" [{:keys [branch] :as ctx}]
  (let [proposals (base/arg ctx :theses)
        max-branch-theses (gates/threshold :max-branch-theses)]
    (cond
      (or (not (sequential? proposals)) (empty? proposals))
      (base/malformed branch (str "`theses` must be a non-empty array of"
                        " {goal, subClaims, technique} objects."))

      (> (count proposals) max-branch-theses)
      (base/malformed branch (str "At most " max-branch-theses " theses per call; you proposed "
                             (count proposals) "."))

      (not (every? #(and (map? %) (string? (:goal %))) proposals))
      (base/malformed branch "Every thesis must be an object with a `goal` string.")

      :else
      ;; The first commits THIS branch; the rest become siblings. The scheduler
      ;; reads :pending-branch-theses after the turn and clears it, so a tool
      ;; never creates a branch itself — one place owns the branch table.
      (let [[mine & others] proposals
            thesis (assoc mine :set-at-turn (:turn ctx))]
        (base/ok (assoc branch :thesis thesis
                   :pending-branch-theses (vec others))
            (str "Committed to: " (:goal thesis)
                 (when (seq others)
                   (str "\nRequested " (count others) " sibling branch(es) for: "
                        (str/join "; " (map :goal others))
                        "\nThey explore independently and share this branch's"
                        " failure log, so none of you will repeat another's"
                        " dead end.")))
            :progress? true
            :thesis thesis)))))
