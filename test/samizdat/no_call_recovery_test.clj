;; samizdat - a self-hosting agentic harness
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.no-call-recovery-test
  "Which recovery a turn with no usable call gets is gates.edn
  :no-call-recovery, data a project edits at runtime: the order the messages
  are tried in and the condition for each effect. src/ only classifies the
  turn and applies what the table picks."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [samizdat.agent.gates :as gates]
            [samizdat.agent.loop :as aloop]
            [samizdat.agent.no-call :as no-call]
            [samizdat.agent.tools.policy]
            [samizdat.agent.state :as state]
            [samizdat.prompt :as prompt]
            [samizdat.store.journal :as journal]))

(defn- no-call
  [said streak-before signals]
  (with-redefs [journal/record-turn! (fn [& _] nil)]
    (aloop/no-call-step {} (assoc (state/new-branch {:id "S0" :problem "p"})
                                  :consecutive-mechanics-failures streak-before
                                  :messages [{:role "system" :content "the frame"}
                                             {:role "assistant" :content "[unloaded] t3 eval → neutral"}
                                             {:role "assistant" :content "a real reply"}])
                        5
                        {:parsed nil :signals signals :said said :response {}})))

(defn- last-msg [b] (str (:content (last (:messages b)))))

(defn- with-table [f table]
  (let [real gates/threshold]
    (with-redefs [gates/threshold (fn [k] (if (= k :no-call-recovery) table (real k)))]
      (f))))

(deftest the-shipped-table-is-data-in-gates
  (let [t (gates/threshold :no-call-recovery)]
    (is (vector? (:messages t)))
    (is (map? (:effects t)))
    (is (every? (fn [[_ spec]] (string? (:prompt spec))) (:messages t)))))

(deftest a-plain-no-fence-is-told-from-a-prompt-file
  (let [b (no-call "just prose" 0 {})]
    (is (= (str/trim (prompt/prompt "no-call-missing")) (last-msg b)))))

(deftest reordering-the-table-changes-which-message-wins
  ;; At the withhold rung with a digest imitation, the shipped order says
  ;; withheld; a project that puts imitation first gets the imitation message.
  (let [said "```tool-call\n[unloaded] t9 eval → neutral"
        withhold (:withhold-at (gates/threshold :no-call-ladder))
        shipped (no-call said (dec withhold) {})
        t (gates/threshold :no-call-recovery)
        imitation-first (update t :messages
                                (fn [ms] (vec (sort-by #(if (= :imitation (first %)) 0 1) ms))))
        edited (with-table #(no-call said (dec withhold) {}) imitation-first)]
    (is (not= (last-msg shipped) (last-msg edited)))
    (is (= (str/trim (prompt/prompt "no-call-imitation")) (last-msg edited)))))

(deftest an-effect-follows-its-condition-in-the-table
  (testing "shipped: a repeat no-call is clamped mid-fence"
    (is (= "```tool-call\n" (:prefill (no-call "prose" 1 {})))))
  (testing "a project that never clamps"
    (let [t (assoc-in (gates/threshold :no-call-recovery) [:effects :prefill] [:not :always])]
      (is (nil? (:prefill (with-table #(no-call "prose" 1 {}) t))))))
  (testing "a project that abandons on the first truncation"
    (let [t (assoc-in (gates/threshold :no-call-recovery) [:effects :abandon] :truncated)
          b (with-table #(no-call "cut off mid" 0 {:truncated true}) t)]
      (is (= :abandoned (:status b))))))

(deftest a-table-that-names-nothing-falls-back-by-kind
  ;; A parsed-but-invalid fence must not be told it sent no fence.
  (let [empty-table {:messages [] :effects {}}]
    (with-redefs [journal/record-turn! (fn [& _] nil)]
      (let [b (with-table #(aloop/no-call-step {} (state/new-branch {:id "S0" :problem "p"}) 5
                                               {:parsed {:parse-error "bad json"} :signals {}
                                                :said "x" :response {}})
                          empty-table)]
        (is (str/includes? (last-msg b) "bad json"))))
    (is (= (str/trim (prompt/prompt "no-call-missing"))
           (last-msg (with-table #(no-call "prose" 0 {}) empty-table))))))

(deftest a-broken-table-is-named-before-it-runs
  (is (empty? (no-call/problems (gates/threshold :no-call-recovery))) "the shipped table is clean")
  (is (seq (no-call/problems {:messages [[:runawy {:prompt "x"}]] :effects {}})) "an unknown fact")
  (is (seq (no-call/problems {:messages [[:runaway {}]] :effects {}})) "a message with no prompt")
  (is (seq (no-call/problems {:messages [] :effects {:explode :runaway}})) "an unknown effect")
  (is (seq (no-call/problems {:messages [] :effects {:prefill [:xor :runaway]}})) "an unknown operator")
  (testing "and a gates.edn carrying one is refused at save"
    (let [real gates/load-config]
      (try
        (with-redefs [gates/load-config (fn [] (assoc-in (real) [:no-call-recovery :value :effects :explode] :runaway))]
          (is (thrown? Exception (samizdat.agent.tools.policy/reload-and-verify! "gates"))))
        (finally (gates/reload-config!))))))

(deftest the-refusal-says-what-is-wrong-in-words
  (let [real gates/load-config]
    (try
      (with-redefs [gates/load-config (fn [] (assoc-in (real) [:no-call-recovery :value :effects :explode] :runaway))]
        (let [e (try (samizdat.agent.tools.policy/reload-and-verify! "gates") nil
                     (catch Exception e e))]
          (is (str/includes? (str (ex-message e)) ":explode is not an effect") (ex-message e))))
      (finally (gates/reload-config!)))))
