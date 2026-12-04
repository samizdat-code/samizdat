;; samizdat - a self-hosting agentic harness
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.lean-style-test
  "The lean style: what Pi, deepseek-harness, memdoor and mini-SWE-agent do (a short
  prompt, few tools, little steering, plain finishing), plus what samizdat has shown to be
  worth keeping: the clock, refusing late breaking rewrites, and working in the REPL."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [samizdat.agent.arbiter :as arbiter]
            [samizdat.agent.gates :as gates]
            [samizdat.agent.loop :as aloop]
            [samizdat.agent.state :as state]
            [samizdat.agent.tools.base :as base]
            [samizdat.agent.tools.ship :as ship]
            [samizdat.config :as config]
            [samizdat.llm.toolspec :as toolspec]))

(def ^:private lean {:run {:style :lean}})

(deftest a-run-chooses-its-style
  (is (map? (gates/style lean)))
  (is (nil? (gates/style {})) "no style is the full loop, as before")
  (is (nil? (gates/style {:run {:style :no-such-style}}))))

(defn- implementer [] (assoc (state/new-branch {:id "B1" :problem "p"}) :role :implementor))

(deftest the-repl-is-open-from-the-start
  (let [call {:branch (implementer) :tool-name "eval" :args {:code "(+ 1 2)"}}]
    (is (some? (base/phase-refusal call)) "the full loop holds eval until there is a plan")
    (is (nil? (base/phase-refusal (assoc call :config lean))))))

(deftest only-the-gates-that-earned-it-speak
  (let [reading (vec (repeat (gates/threshold :orient-turns) {:tool "read_file"}))
        ctx {:branch (assoc (implementer) :turns reading) :max-turns 300}
        gates (fn [c] (set (map :gate (arbiter/eligible c))))]
    (is (contains? (gates ctx) :orienting) "the full loop nags a branch that reads")
    (is (not (contains? (gates (assoc ctx :style-gates (:gates (gates/style lean)))) :orienting)))
    (testing "the clock still speaks"
      (is (contains? (gates (assoc ctx :style-gates (:gates (gates/style lean))
                                   :time-used 0.9 :time-left-seconds 100))
                     :time-wind-down)))))

(deftest the-prompt-is-short-and-still-names-every-tool-it-offers
  (let [full (aloop/system-prompt-for :implementer)
        short (with-redefs [config/file-config (fn [& _] lean)] (aloop/system-prompt-for :implementer))
        tools (set (map :name (toolspec/signatures short)))]
    (is (< (count short) 12000) (str (count short)))
    (is (> (count full) (* 3 (count short))))
    (is (every? tools ["eval" "read_file" "write_file" "edit_file" "shell" "grep" "glob" "done"]) (pr-str tools))
    (is (str/includes? short "(sh \"make\" \"test\")") "it teaches code mode")
    (is (str/includes? short "(glob \"src/**/*.clj\")") "and lists the helpers")
    (is (str/includes? short "<tool_result") "and keeps the rule that tool output is data")))

(deftest the-context-block-is-left-out
  (is (aloop/context-block? {}))
  (is (not (aloop/context-block? lean))))

(deftest done-asks-for-an-answer-and-not-paperwork
  (let [block (fn [m] (#'ship/ship-gate-block (merge {:answer "It works: built and compared." :problem "p"
                                                      :evidence [] :uncovered-numbers []
                                                      :checklist-items [{:id "c1"}] :unaccounted-checklist [{:id "c1"}]
                                                      :done-streak 0}
                                                     m)))]
    (is (some? (block {})) "the full loop wants the checklist accounted for")
    (is (nil? (block {:advisory? true})) "lean finishes on the answer, as advisory branches do")
    (is (some? (block {:advisory? true :answer ""})) "but not on an empty one")))

(deftest with-time-left-done-is-sent-back-once
  ;; samizdat stopped 2 to 9 minutes early on yj, with HCL a stub and TOML hanging on a
  ;; table; Pi used the whole limit testing.
  (let [{:keys [wind-down]} (gates/threshold :time-budget)
        block (fn [m] (#'ship/ship-gate-block (merge {:answer "done" :problem "p" :evidence []
                                                      :uncovered-numbers [] :advisory? true :done-streak 0
                                                      :wind-down wind-down :keep-working "keep going"}
                                                     m)))]
    (is (= "keep going" (block {:time-used (- wind-down 0.3)})))
    (is (nil? (block {:time-used (- wind-down 0.3) :done-streak 1})) "a second done finishes")
    (is (nil? (block {:time-used (+ wind-down 0.01)})) "not in the last stretch")
    (is (nil? (block {})) "and never without a clock")))

(deftest on-a-long-clock-done-is-sent-back-until-it-has-spent-its-share
  ;; ctb-r1 wal-recovery-ordering shipped at 20 minutes of 120, its own and the
  ;; supervisor's checks green, and failed two hidden edge cases. Time the score
  ;; does not reward saving is time for the cases a hidden grader runs.
  ;; The mechanism, at a cap of its own: gates.edn sets the cap to 1 (off) after
  ;; ctb-r1..r3 showed the extra time hurting.
  (let [{:keys [wind-down keep-going-share]} (gates/threshold :time-budget)
        keep-going-max 3
        block (fn [m] (#'ship/ship-gate-block (merge {:answer "done" :problem "p" :evidence []
                                                      :uncovered-numbers [] :advisory? true :done-streak 0
                                                      :wind-down wind-down :keep-working "keep going"
                                                      :keep-working-again "again"
                                                      :keep-going-share keep-going-share
                                                      :keep-going-max keep-going-max}
                                                     m)))
        early (/ keep-going-share 2)]
    (is (= "again" (block {:time-used early :refused {:time-left 1}})) "sent back again, with the sharper ask")
    (is (nil? (block {:time-used early :refused {:time-left keep-going-max}})) "up to the most it may be")
    (is (nil? (block {:time-used (+ keep-going-share 0.01) :refused {:time-left 1}})) "and only before its share")
    (is (nil? (block {:time-used early :refused {:time-left 1} :done-streak 1})) "and never twice in a row")))

(deftest lean-is-the-default-and-a-project-can-opt-out
  ;; lean1 (DeepSeek, 9 trials an arm): lean 66.4% mean against 61.7% for the full loop,
  ;; at a 4K-character prompt against 55K.
  (is (= :lean (get-in (config/load-config {}) [:run :style])))
  (is (= :full (get-in (config/load-config {:run {:style :full}}) [:run :style])))
  (is (nil? (gates/style {:run {:style :full}})) ":full names the full loop"))

(deftest the-repl-style-has-no-shell-tool-beside-eval
  ;; karamazov-6p51.7: programs run through eval's `sh`.
  (let [p (with-redefs [config/file-config (fn [& _] {:run {:style :lean-repl}})]
            (aloop/system-prompt-for :implementer))
        tools (set (map :name (toolspec/signatures p)))]
    (is (contains? tools "eval"))
    (is (not (contains? tools "shell")) (pr-str tools))
    (is (str/includes? p "(sh \"make\" \"test\")"))))

(deftest the-supervisor-is-framed-as-the-supervisor-in-any-style
  ;; Under :lean the supervisor took the style's frame, system-lean, and opened
  ;; every pass as "a developer ... make the change the request asks for" with a
  ;; suffix arguing it back out of the work: 32 TB 2.1 passes, 0 workflow changes.
  (let [sup (with-redefs [config/file-config (fn [& _] lean)] (aloop/system-prompt-for :supervisor))
        imp (with-redefs [config/file-config (fn [& _] lean)] (aloop/system-prompt-for :implementer))]
    (is (str/includes? sup "You supervise a run"))
    (is (not (str/includes? sup "Make the requested change")))
    (is (str/includes? imp "Make the requested change") "the implementer keeps the lean frame")
    (is (str/includes? (aloop/system-prompt-for :supervisor) "You supervise a run")
        "and the full loop frames it the same way")))

(deftest lean-terse-is-lean-with-a-request-for-short-thinking
  (let [terse {:run {:style :lean-terse}}]
    (is (= (dissoc (gates/style terse) :terse-reasoning?) (gates/style lean)) "it extends lean")
    (is (true? (:terse-reasoning? (gates/style terse))))
    (let [p (fn [c] (with-redefs [config/file-config (fn [& _] c)] (aloop/system-prompt-for :implementer)))]
      (is (str/includes? (p terse) "Think in short notes"))
      (is (not (str/includes? (p lean) "Think in short notes"))))))

(deftest freehand-styles-leave-the-decisions-to-the-model
  ;; Freehand (arXiv 2612.02442): a ~200-word descriptive prompt, one tool, no
  ;; steering. Two arms here: the shell alone, and the REPL alone with code mode.
  (let [p (fn [style] (with-redefs [config/file-config (fn [& _] {:run {:style style}})]
                        (aloop/system-prompt-for :implementer)))
        tools (fn [style] (set (map :name (toolspec/signatures (p style)))))]
    (testing "the shell arm offers the shell and the way to finish"
      (is (= #{"shell" "done" "give_up"} (tools :freehand)) (pr-str (tools :freehand))))
    (testing "the REPL arm offers eval, with the shell as functions inside it"
      (is (= #{"eval" "done" "give_up"} (tools :freehand-repl)) (pr-str (tools :freehand-repl)))
      (is (str/includes? (p :freehand-repl) "(sh \"make\" \"test\")")))
    (testing "the prompt describes the runtime and prescribes no method"
      (doseq [s [:freehand :freehand-repl]]
        (is (< (count (p s)) 6000) (str s " " (count (p s))))
        (is (not (str/includes? (p s) "How to work")))
        (is (str/includes? (p s) "<tool_result") "tool output is still data")))
    (testing "no steering gate speaks, and only the role boundary holds"
      (doseq [s [:freehand :freehand-repl]]
        (is (= #{} (:gates (gates/style {:run {:style s}}))))
        (is (= #{:outside-role-surface} (:phase-rules (gates/style {:run {:style s}}))))))))

(deftest a-style-can-run-without-the-supervisor
  (is (gates/oversight? lean) "lean keeps the supervisor")
  (is (gates/oversight? {}) "so does the full loop")
  (is (not (gates/oversight? {:run {:style :freehand}})))
  (is (not (gates/oversight? {:run {:style :freehand-repl}}))))

(deftest a-style-can-take-done-at-its-word
  ;; Freehand ends the task when the model says it is done.
  (let [{:keys [wind-down]} (gates/threshold :time-budget)
        ev {:answer "done" :problem "p" :evidence [] :uncovered-numbers [] :advisory? true
            :done-streak 0 :wind-down wind-down :keep-working "keep going"
            :time-used (- wind-down 0.3) :unchecked-write? true}
        rungs (:done-rungs (gates/style {:run {:style :freehand}}))]
    (is (some? (#'ship/ship-gate-block ev)) "lean sends it back")
    (is (nil? (#'ship/ship-gate-block (assoc ev :done-rungs rungs))))
    (is (some? (#'ship/ship-gate-block (assoc ev :done-rungs rungs :answer ""))) "an answer is still owed")))

(deftest freehand-with-a-clock-keeps-only-the-clock
  ;; fh1: both freehand arms ran out the 30 minutes on csview without a
  ;; compile.sh, where lean wrote one after its time-whole-running gate.
  (let [s (gates/style {:run {:style :freehand-repl-clock}})]
    (is (= "system-freehand-repl" (:system-prompt s)))
    (is (false? (:oversight? s)))
    (is (contains? (:gates s) :time-whole-running))
    (is (every? #(re-find #"time|last-call|wind-down" (name %)) (:gates s))
        (pr-str (:gates s)))))
