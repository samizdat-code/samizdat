;; samizdat - a self-hosting agentic harness
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.batched-accounting-test
  "Every call a reply's batch executed is accounted for, not only the last:
  its outcome reaches the counters, its artifact is banked, and it has a turn
  row of its own that resume replays. The model still reads one combined
  turn. (Review 2026-11-30 finding 2: read_file then shell recorded only
  [\"shell\" :success].)"
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [samizdat.agent.gates :as gates]
            [samizdat.agent.loop :as aloop]
            [samizdat.agent.resume :as resume]
            [samizdat.agent.state :as state]
            [samizdat.agent.tools]
            [samizdat.store.db :as db]
            [samizdat.store.journal :as journal]
            [samizdat.store.runs :as runs]))

(def ^:private parsed
  {:name "shell" :args {:command "make"}
   :dropped ["read_file"]
   :dropped-calls [{:name "read_file" :args {:path "a.clj"}}]})

(defn- step
  "tool-step over stub tools: `first-result` for the batched read_file,
  `last-result` (a success by default) for the final shell."
  ([ctx first-result]
   (step ctx first-result {:result "built" :category :success :progress? true}))
  ([ctx first-result last-result]
   (with-redefs [samizdat.agent.tools/phase-refusal (fn [_] nil)
                 samizdat.agent.tools/run-tool
                 (fn [{:keys [tool-name branch]}]
                   (assoc (if (= "read_file" tool-name) first-result last-result) :branch branch))]
     (aloop/tool-step ctx (state/new-branch {:id "B1" :problem "p"}) 4 parsed))))

(deftest an-earlier-calls-failure-reaches-the-counters
  (let [{:keys [branch result]} (step {} {:result "no such file" :category :failure})]
    (is (= [["read_file" :failure] ["shell" :success]]
           (mapv (juxt :tool :category) (:turns branch)))
        "both calls are on the branch, in the order they ran")
    (is (true? (:batched? (first (:turns branch)))))
    (is (= ["read_file"] (mapv :tool (:batched-calls result)))))
  (testing "two failures in one reply are a streak of two"
    (let [{:keys [branch]} (step {} {:result "no such file" :category :failure}
                                 {:result "make: error" :category :failure})]
      (is (= 2 (:consecutive-failures branch)) "the earlier failure counted"))))

(deftest the-model-still-reads-one-combined-turn
  (let [{:keys [result]} (step {} {:result "no such file" :category :failure})]
    (is (str/includes? (:result result) "no such file"))
    (is (str/includes? (:result result) "built"))))

(deftest an-earlier-calls-artifact-is-banked
  (let [a {:kind :test :claim "reads" :claim-status :confirmed}
        {:keys [branch]} (step {} {:result "ok" :category :success :artifact a})]
    (is (= ["reads"] (mapv :claim (:artifacts branch))))
    (is (= 4 (:turn (first (:artifacts branch)))))))

(deftest batching-does-not-age-a-branch
  (let [{:keys [branch]} (step {} {:result "ok" :category :neutral})]
    (is (= 1 (state/own-turn-count branch)) "one model turn, two calls")))

(deftest each-executed-call-gets-a-turn-row-and-resume-replays-it
  (let [c (db/open! ":memory:")
        rid (runs/start-run! c {:problem "p"})
        a {:kind :test :claim "reads" :claim-status :confirmed}]
    (try
      (runs/open-branch! c rid {:branch-id "B1"})
      (let [ctx {:conn c :run-id rid}
            {:keys [branch result tool]} (step ctx {:result "no such file" :category :failure
                                                    :artifact a})]
        (aloop/journal-step! ctx branch 4 {:parsed parsed :result result :tool tool
                                           :said "two calls"})
        (let [rows (journal/turns c rid)]
          (is (= [["read_file" "failure" 1] ["shell" "success" 0]]
                 (mapv (juxt :tool_name :category :batched) rows)))
          (is (= "" (:result (first rows))) "its text is already in the combined result")
          (is (str/includes? (str (:full_result (first rows))) "no such file"))
          (is (= ["reads"] (mapv :claim (journal/artifacts c rid))) "its artifact is on record")
          (testing "resume counts the earlier call"
            (let [rebuilt (#'resume/rebuild-branch {:problem "p"}
                                                   {:id "B1" :role "implementor" :status "active"
                                                    :created_at_turn 0}
                                                   {"B1" rows} {} {} 10 (gates/storm-policy) nil)]
              (is (= [["read_file" :failure] ["shell" :success]]
                     (mapv (juxt :tool :category) (:turns rebuilt))))
              (is (true? (:batched? (first (:turns rebuilt)))))
              (is (= (:messages (#'resume/rebuild-branch {:problem "p"}
                                                         {:id "B1" :role "implementor" :status "active"
                                                          :created_at_turn 0}
                                                         {"B1" [(last rows)]} {} {} 10 (gates/storm-policy) nil))
                     (:messages rebuilt))
                  "the replayed conversation is the one the model saw: the batched row adds no message")))))
      (finally (db/close c)))))
