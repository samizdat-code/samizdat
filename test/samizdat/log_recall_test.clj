;; samizdat - a self-hosting agentic harness
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.log-recall-test
  "Past runs' raw turns, searchable and readable (karamazov-96i0). Write-time
  distillation guesses what a later run will ask; the raw log does not have
  to. recall appends the past turns that match, each with the pointer
  fetch_turn takes, and a memory names the turns it was written from, so a
  model goes from a hint to its evidence in one call."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [samizdat.agent.gates :as gates]
            [samizdat.agent.loop]
            [samizdat.agent.state :as state]
            [samizdat.agent.tools :as tools]
            [samizdat.agent.tools.knowledge :as knowledge-tools]
            [samizdat.security.flow :as flow]
            [samizdat.store.db :as db]
            [samizdat.store.journal :as journal]
            [samizdat.store.knowledge :as knowledge]
            [samizdat.store.logsearch :as logsearch]
            [samizdat.store.runs :as runs]))

(defn- turn! [c rid bid n tool args result & [{:keys [said reasoning]}]]
  (journal/record-turn! c rid {:branch-id bid :turn n :tool-name tool
                               :args args :result result :category :neutral
                               :assistant-text said :reasoning-text reasoning}))

(defn- two-runs
  "A finished run that found the post-migration price column, and the
  current one."
  []
  (let [c (db/open! ":memory:")
        old (runs/start-run! c {:problem "median electronics price"})
        now (runs/start-run! c {:problem "mean electronics price"})]
    (runs/open-branch! c old {:branch-id "T0"})
    (runs/open-branch! c now {:branch-id "B"})
    (turn! c old "T0" 1 "shell" "{\"command\":\"sqlite3 shop.db .schema\"}"
           "CREATE TABLE items_g2 (id, prc, prc_usd, prc_v2)")
    (turn! c old "T0" 2 "shell" "{\"command\":\"sqlite3 shop.db 'select avg(prc_v2) from items_g2'\"}"
           "41.5" {:said "prc_v2 is the live column after the migration"
                   :reasoning "secret-thought-zebra"})
    (turn! c now "B" 1 "read_file" "{\"path\":\"notes.md\"}" "prc_v2 mentioned here too")
    {:c c :old old :now now}))

(deftest search-finds-past-turns-and-skips-the-current-run
  (let [{:keys [c old now]} (two-runs)
        hits (logsearch/search c {:query "prc_v2 items_g2" :exclude-run now :limit 5})]
    (is (seq hits))
    (is (every? #(= old (:run_id %)) hits) "the current run is fetch_turn's, not this")
    (is (every? #(= "T0" (:branch_id %)) hits))
    (is (some #(str/includes? (:snippet %) "prc_v2") hits)
        "the snippet shows the text around the match, not the start of the result")
    (testing "reasoning is never searched"
      (is (empty? (logsearch/search c {:query "zebra" :limit 5}))))
    (testing "a turn recorded after the last search is found by the next one"
      (turn! c old "T0" 3 "shell" "{}" "quokka appears late")
      (is (= [3] (mapv :turn (logsearch/search c {:query "quokka" :limit 5})))))
    (testing "words match across inflection: a task says Sunday, the log said Sundays"
      (turn! c old "T0" 4 "shell" "{}" "the provider answers 204 on Saturdays and Sundays")
      (is (= [4] (mapv :turn (logsearch/search c {:query "fails every Sunday" :limit 5})))))))

(defn- run-tool [c rid tool args]
  (tools/run-tool {:branch (state/new-branch {:id "B" :problem "p"})
                   :conn c :run-id rid :turn 5 :tool-name tool :args args}))

(deftest recall-appends-matching-past-turns-with-a-pointer
  (let [{:keys [c old now]} (two-runs)
        out (:result (run-tool c now "recall" {:query "prc_v2 column"}))]
    (is (str/includes? out "prc_v2"))
    (is (str/includes? out (subs old 0 8)) "names the run")
    (is (re-find #"fetch_turn\(\{\"run\": \"[0-9a-f]{8}\", \"branch\": \"T0\", \"turn\": \d\}\)" out)
        "the call that opens it, ready to send")
    (testing "off in gates.edn, recall is memory only"
      (let [real gates/threshold]
        (with-redefs [gates/threshold (fn [k] (if (= k :log-recall)
                                                (assoc (real k) :enabled? false)
                                                (real k)))]
          (is (not (str/includes? (str (:result (run-tool c now "recall" {:query "prc_v2 column"})))
                                  "fetch_turn"))))))))

(deftest a-labelled-past-branch-is-pointed-at-not-quoted
  (let [{:keys [c old now]} (two-runs)]
    (flow/observe! {:conn c :run-id old :branch {:id "T0"} :turn 1} {:trust :untrusted} "webfetch")
    (flow/forget-run! old)
    (let [out (:result (run-tool c now "recall" {:query "prc_v2 column"}))]
      (is (str/includes? out "\"branch\": \"T0\"") "still findable")
      (is (not (str/includes? out "avg(prc_v2)")) "its text withheld")
      (is (= :trusted (:trust (flow/label-of {:conn c :run-id now :branch {:id "B"}})))
          "searching did not lower the branch"))
    (testing "reading it takes the label"
      (run-tool c now "fetch_turn" {:run (subs old 0 8) :branch "T0" :turn 2})
      (flow/forget-run! now)
      (is (= :untrusted (:trust (flow/label-of {:conn c :run-id now :branch {:id "B"}})))))))

(deftest fetch-turn-reads-a-past-runs-turn
  (let [{:keys [c old now]} (two-runs)
        out (:result (run-tool c now "fetch_turn" {:run (subs old 0 8) :branch "T0" :turn 2}))]
    (is (str/includes? out "avg(prc_v2)"))
    (is (str/includes? out "prc_v2 is the live column"))
    (is (not (str/includes? out "zebra")) "reasoning stays out")
    (testing "a turn that batched nothing has no batched-calls heading"
      (is (not (str/includes? out "CALLS IT RAN")))
      (is (not (str/includes? (str (:result (run-tool c now "fetch_turn" {:turn 1})))
                              "CALLS IT RAN"))
          "nor does one of the reader's own"))
    (testing "a run that is not there is a miss naming it"
      (is (str/includes? (str (:result (run-tool c now "fetch_turn" {:run "ffffffff" :turn 2})))
                         "ffffffff")))
    (testing "the branch defaults to the run's only one"
      (is (str/includes? (str (:result (run-tool c now "fetch_turn" {:run (subs old 0 8) :turn 2})))
                         "avg(prc_v2)")))))

(deftest a-memory-names-the-turns-it-was-written-from
  (let [{:keys [c old now]} (two-runs)
        id (knowledge/remember! c {:content "prices live in prc_v2 since the migration"
                                   :kind "semantic" :run-id old})]
    (db/execute! c ["UPDATE knowledge SET source_branch = 'T0', source_turn_from = 1,
                     source_turn_to = 2 WHERE id = ?" id])
    (let [out (:result (run-tool c now "recall" {:query "prc_v2 migration"}))]
      (is (re-find (re-pattern (str id ".*\n?.*fetch_turn\\(\\{\"run\": \"" (subs old 0 8)
                                    "\", \"branch\": \"T0\", \"turn\": 1\\}\\)"))
                   out)))))

(deftest the-opening-block-says-past-turns-are-searchable
  (let [{:keys [c old]} (two-runs)
        _ (runs/finish-run! c old :completed "41.5")
        _ (Thread/sleep 5)
        nxt (runs/start-run! c {:problem "p"})
        block (:text (#'samizdat.agent.loop/learned-block c nxt))]
    (is (string? block) "a previous run with turns is worth pointing at, even having learned nothing")
    (is (str/includes? block "recall"))
    (is (not (str/includes? block "What the last run learned")) "no heading over an empty list")
    (is (not (str/includes? block "LOST")) "a run with no :distilled errors lost nothing")
    (testing "off in gates.edn, silent as before"
      (let [real gates/threshold]
        (with-redefs [gates/threshold (fn [k] (if (= k :log-recall)
                                                (assoc (real k) :enabled? false)
                                                (real k)))]
          (is (nil? (#'samizdat.agent.loop/learned-block c nxt))))))))

(deftest the-opening-shows-past-turns-matching-the-task
  ;; In the run's opening, not the per-turn context block: the lean style,
  ;; the default, sends no context block, so a hit placed there reached no
  ;; eval run (karamazov-96i0). The opening is built before the run row
  ;; exists, so nothing of the new run is in the log to exclude.
  (let [{:keys [c old]} (two-runs)
        {:keys [block turns]} (knowledge-tools/opening-log c "Report the average prc_v2 per category")]
    (is (str/includes? block "FROM PAST RUNS"))
    (is (str/includes? block "matched on the task statement"))
    (is (str/includes? block "prc_v2 is the live column")
        "the matching turn's text, unasked: a model that never calls recall still sees it")
    (is (str/includes? block (str "fetch_turn({\"run\": \"" (subs old 0 8) "\", \"branch\": \"T0\", \"turn\": 2})")))
    (is (some #{{:run old :branch "T0" :turn 2}} turns)
        "what was shown, whole run ids, for the caller to journal as exposed")
    (testing "a task that matches nothing in the log has no block"
      (is (nil? (knowledge-tools/opening-log c "zzqx frobnicate"))))
    (testing "an empty store has no block"
      (is (nil? (knowledge-tools/opening-log (db/open! ":memory:") "prc_v2"))))
    (testing ":opening-limit 0 in gates.edn turns it off"
      (let [real gates/threshold]
        (with-redefs [gates/threshold (fn [k] (if (= k :log-recall)
                                                (assoc (real k) :opening-limit 0)
                                                (real k)))]
          (is (nil? (knowledge-tools/opening-log c "Report the average prc_v2 per category"))))))
    (testing "the per-turn block does not repeat them"
      (runs/finish-run! c old :completed "41.5")
      (Thread/sleep 5)
      (let [nxt (runs/start-run! c {:problem "Report the average prc_v2 per category"})]
        (is (not (str/includes? (:text (#'samizdat.agent.loop/learned-block c nxt)) "FROM PAST RUNS")))))))
