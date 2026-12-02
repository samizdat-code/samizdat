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
            [samizdat.agent.storm]
            [samizdat.agent.tools :as tools]
            [samizdat.store.captures]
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
          (is (str/includes? (:result (first rows)) "no such file")
              "its own text, as any row has: readers and storm replay read it")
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

(defn- journalled
  "A run with the two-call turn journalled; `f` gets [conn run-id live-branch]."
  [first-result f]
  (let [c (db/open! ":memory:")
        rid (runs/start-run! c {:problem "p"})]
    (try
      (runs/open-branch! c rid {:branch-id "B1"})
      (let [ctx {:conn c :run-id rid}
            {:keys [branch result tool]} (step ctx first-result)]
        (aloop/journal-step! ctx branch 4 {:parsed parsed :result result :tool tool
                                           :said "two calls"})
        (f c rid branch))
      (finally (db/close c)))))

(deftest fetch-turn-shows-the-model-turn-not-the-batched-row
  ;; Review of #121: branch-turn took the first row, the batched one, and
  ;; fetch_turn showed `t4 read_file → failure` with an empty RESULT.
  (journalled {:result "no such file" :category :failure}
    (fn [c rid _]
      (let [r (:result (tools/run-tool {:tool-name "fetch_turn" :conn c :run-id rid
                                        :branch {:id "B1"} :args {:turn 4}}))]
        (is (str/includes? r "t4 shell") r)
        (is (str/includes? r "built") "the combined result")
        (is (str/includes? r "read_file") "and the call it batched is named")))))

(deftest the-turn-list-shows-a-batched-calls-own-text
  (journalled {:result "no such file" :category :failure}
    (fn [c rid _]
      (let [rows (journal/branch-turns c rid "B1")]
        (is (= [1 0] (mapv :batched rows)))
        (is (str/includes? (str (:result (first rows))) "no such file"))))))

(deftest resume-rebuilds-a-batched-timeout-as-the-live-loop-saw-it
  (journalled {:result "[timed out after 10s] make" :category :failure :timeout? true}
    (fn [c rid live]
      (let [rebuilt (#'resume/rebuild-branch {:problem "p"}
                                             {:id "B1" :role "implementor" :status "active"
                                              :created_at_turn 0}
                                             {"B1" (journal/turns c rid)} {} {} 10
                                             (gates/storm-policy) nil)]
        (is (= (:storm-window live) (:storm-window rebuilt)))))))

(deftest a-batched-shell-timeout-rebuilds-on-the-call-that-timed-out
  (let [c (db/open! ":memory:")
        rid (runs/start-run! c {:problem "p"})
        two-shells {:name "shell" :args {:command "make"}
                    :dropped ["shell"]
                    :dropped-calls [{:name "shell" :args {:command "slow-thing"}}]}]
    (try
      (runs/open-branch! c rid {:branch-id "B1"})
      (with-redefs [samizdat.agent.tools/phase-refusal (fn [_] nil)
                    samizdat.agent.tools/run-tool
                    (fn [{:keys [args branch]}]
                      (if (= "slow-thing" (:command args))
                        {:result "[timed out after 10s] slow-thing" :category :failure
                         :timeout? true :branch branch}
                        {:result "built" :category :success :branch branch}))]
        (let [ctx {:conn c :run-id rid}
              {:keys [branch result tool]} (aloop/tool-step ctx (state/new-branch {:id "B1" :problem "p"})
                                                           4 two-shells)
              _ (aloop/journal-step! ctx branch 4 {:parsed two-shells :result result :tool tool})
              rebuilt (#'resume/rebuild-branch {:problem "p"}
                                               {:id "B1" :role "implementor" :status "active"
                                                :created_at_turn 0}
                                               {"B1" (journal/turns c rid)} {} {} 10
                                               (gates/storm-policy) nil)]
          (is (some :timeout? (:storm-window branch)) "live: the slow call timed out")
          (is (= (:storm-window branch) (:storm-window rebuilt)))))
      (finally (db/close c)))))

(deftest a-batched-shell-calls-capture-is-delivered
  ;; Only the last call's capture was delivered, so an earlier one stayed
  ;; undelivered and missed the delivered-capture pruning path.
  (let [c (db/open! ":memory:")
        rid (runs/start-run! c {:problem "p"})]
    (try
      (runs/open-branch! c rid {:branch-id "B1"})
      (samizdat.store.captures/create! c {:id "cap-1" :run-id rid :branch-id "B1"
                                           :stdout-path "/tmp/samizdat-cap-1.out"
                                           :stderr-path "/tmp/samizdat-cap-1.err"})
      (with-redefs [samizdat.agent.tools/phase-refusal (fn [_] nil)
                    samizdat.agent.tools/run-tool
                    (fn [{:keys [tool-name branch]}]
                      (if (= "read_file" tool-name)
                        {:result "out" :category :success :captures {:id "cap-1"} :branch branch}
                        {:result "built" :category :success :branch branch}))]
        (let [ctx {:conn c :run-id rid}
              {:keys [branch result tool]} (aloop/tool-step ctx (state/new-branch {:id "B1" :problem "p"}) 4 parsed)]
          (aloop/journal-step! ctx branch 4 {:parsed parsed :result result :tool tool})
          (is (= 1 (:delivered (samizdat.store.captures/capture c "cap-1"))))))
      (finally (db/close c)))))

(deftest a-v64-database-upgrades-with-its-rows-unbatched
  (let [c (db/open! ":memory:")]
    (try
      (let [rid (runs/start-run! c {:problem "p"})]
        ;; Back to v64: the columns v65 adds are not there, and a row is
        ;; written the way a v64 binary wrote it.
        (db/execute! c ["ALTER TABLE turns DROP COLUMN batched"])
        (db/execute! c ["ALTER TABLE turns DROP COLUMN timed_out"])
        ;; v66
        (db/execute! c ["DROP INDEX IF EXISTS idx_messages_seq"])
        (db/execute! c ["ALTER TABLE messages DROP COLUMN seq"])
        (db/execute! c ["DROP INDEX IF EXISTS idx_learned_decisions_seq"])
        (db/execute! c ["ALTER TABLE learned_decisions DROP COLUMN seq"])
        (db/execute! c ["DROP INDEX IF EXISTS idx_tasks_seq"])
        (db/execute! c ["ALTER TABLE tasks DROP COLUMN seq"])
        (db/execute! c ["PRAGMA user_version = 64"])
        (db/execute! c ["INSERT INTO turns (run_id, branch_id, turn, tool_name, args, result, category, created_at)
                         VALUES (?, 'B1', 3, 'shell', '{\"command\":\"make\"}', '[timed out after 10s] make', 'failure', ?)"
                        rid (db/now)])
        (is (= (count samizdat.store.migrations/migrations) (db/migrate! c)))
        (let [[row] (journal/turns c rid)]
          (is (= 0 (:batched row)) "an old row is a model turn")
          (is (nil? (:timed_out row)) "with no journalled flag")
          (testing "so storm replay keeps reading its timeout from the text"
            (is (some :timeout? (samizdat.agent.storm/window-from-turns [row] (gates/storm-policy)))))))
      (finally (db/close c)))))
