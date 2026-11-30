;; samizdat - a self-hosting agentic harness
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.beam-cancel-test
  "The beam over ebb (RFC-013 section 2, karamazov-3cll.2): a turn is a task
  the beam starts with its own callbacks, keeps the canceller of, and cancels
  at the deadline; the branch forfeits while its cancelled turn has not yet
  terminated, and never runs beside it. Abort is the same cancel from outside."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [samizdat.prompt]
            [ebb.core :as ebb]
            [samizdat.agent.beam :as beam]
            [samizdat.agent.critic :as critic]
            [samizdat.agent.state :as state]
            [samizdat.api.control :as api-control]
            [samizdat.cancel :as cancel]
            [samizdat.store.db :as db]
            [samizdat.store.journal :as journal]
            [samizdat.store.runs :as runs]))

(defn- now [] (System/currentTimeMillis))

(deftest starting-a-task-returns-before-its-body-runs
  ;; An sp runs its body on the caller until the first park (the spike, row
  ;; h). `spawn` yields first, so the canceller comes back at once and the
  ;; body runs on its own fiber: five branches start in parallel rather than
  ;; each waiting for the previous one's prefix.
  (let [t0 (now)
        done (promise)
        busy (fn [] (let [end (+ (now) 300)] (loop [] (when (< (now) end) (recur)))) :ran)
        cancel ((cancel/spawn busy) (fn [v] (deliver done v)) (fn [e] (deliver done e)))
        returned-after (- (now) t0)]
    (is (fn? cancel))
    (is (< returned-after 100) "the canceller came back before the 300ms prefix")
    (is (= :ran (deref done 2000 :timeout)) "and the body still ran to completion")))

(defn- ctx [deadline-ms]
  {:iterating-loop? true :turn-deadline-ms deadline-ms :cancelling (atom {})})

;; --- a job that goes quiet (karamazov-abzd) ---------------------------------
;;
;; A non-iterating manifest (feature, team, decompose) runs the whole job as
;; one turn, so the turn deadline is skipped — and with it every bound: run
;; sweep5/2 journalled its last event and then sat silent for twenty minutes
;; until a rig outside the harness killed it. The bound is on SILENCE, not on
;; length: a job may run for hours as long as the run keeps journalling.

(defn- job-ctx [conn rid stall-ms]
  {:iterating-loop? false :job-stall-ms stall-ms :cancelling (atom {})
   :conn conn :run-id rid})

(deftest a-job-that-goes-silent-is-cut-off-and-says-why
  (let [c (db/open! ":memory:")
        rid (runs/start-run! c {:problem "p"})
        b (state/new-branch {:id "B1" :problem "p"})]
    (try
      (with-redefs [beam/advance-branch (fn [_ b _] (ebb/? (ebb/sleep 60000)) b)]
        (let [t0 (now)
              [r] (beam/advance-all (job-ctx c rid 300) [b] 1)]
          (is (< (- (now) t0) 3000) "cut off after the silence, not after the job")
          (is (= :abandoned (:status r)))
          (is (re-find #"(?i)silent|stall" (str (:inactive-reason r))) (str (:inactive-reason r)))))
      (finally (db/close c)))))

(deftest a-job-that-keeps-journalling-is-left-to-run
  (let [c (db/open! ":memory:")
        rid (runs/start-run! c {:problem "p"})
        b (state/new-branch {:id "B1" :problem "p"})]
    (try
      (with-redefs [beam/advance-branch (fn [_ b _]
                                          (dotimes [i 8]
                                            (ebb/? (ebb/sleep 100))
                                            (journal/note! c rid :step {:data {:i i}}))
                                          (assoc b :finished true))]
        (let [[r] (beam/advance-all (job-ctx c rid 300) [b] 1)]
          (is (:finished r) "eight hundred ms of work under a 300 ms silence bound")
          (is (not= :abandoned (:status r)))))
      (finally (db/close c)))))

(deftest a-turn-past-the-deadline-is-cancelled-and-the-branch-forfeits-until-it-stops
  ;; The turn parks (a provider call would); the deadline cancels it; the park
  ;; sees the cancel at once, so by the next round the branch is free again.
  (let [calls (atom 0)
        b (state/new-branch {:id "B1" :problem "p"})]
    (with-redefs [beam/advance-branch (fn [_ b _]
                                        (if (= 1 (swap! calls inc))
                                          (do (ebb/? (ebb/sleep 2000)) (assoc b :slow true))
                                          (assoc b :fast true)))]
      (let [c (ctx 50)
            [r1] (beam/advance-all c [b] 1)]
        (is (= 1 (:timeouts r1)) "the slow turn forfeits")
        (is (contains? @(:cancelling c) "B1") "and the cancelled turn is tracked until it terminates")
        (Thread/sleep 100)
        (is (realized? (get @(:cancelling c) "B1"))
            "the park saw the cancel: terminated well inside the 2s it was sleeping for")
        (let [[r2] (beam/advance-all c [b] 2)]
          (is (true? (:fast r2)) "so the next round advances instead of forfeiting again")
          (is (= 2 @calls))
          (is (not (contains? @(:cancelling c) "B1")) "and the entry is released"))))))

(deftest a-turn-that-cannot-see-the-cancel-still-never-runs-beside-itself
  ;; karamazov-blt.18, restated over the promise: a turn blocked in a host
  ;; call the cancel cannot reach (the spike, rows a and d) keeps the branch
  ;; forfeiting until it terminates, and no second turn of that branch runs.
  (let [calls (atom 0)
        b (state/new-branch {:id "B1" :problem "p"})]
    (with-redefs [beam/advance-branch (fn [_ b _]
                                        (if (= 1 (swap! calls inc))
                                          (do (Thread/sleep 400) (assoc b :slow true))
                                          (assoc b :fast true)))]
      (let [c (ctx 50)
            [r1] (beam/advance-all c [b] 1)]
        (is (= 1 (:timeouts r1)))
        (let [[r2] (beam/advance-all c [b] 2)]
          (is (= 1 (:timeouts r2)) "still cancelling: forfeits again")
          (is (= 1 @calls) "no second turn ran beside the first"))
        (Thread/sleep 500)
        (let [[r3] (beam/advance-all c [b] 3)]
          (is (true? (:fast r3)) "once it terminated, the branch advances")
          (is (not (contains? @(:cancelling c) "B1"))))))))

(deftest a-cancelled-turns-result-is-discarded
  ;; The cancelled turn may still produce a value (the host call returned and
  ;; nothing checked). It must not become the branch: the beam forfeited it.
  (let [calls (atom 0)
        b (state/new-branch {:id "B1" :problem "p"})]
    (with-redefs [beam/advance-branch (fn [_ b _]
                                        (swap! calls inc)
                                        (Thread/sleep 200)
                                        (assoc b :late-value true))]
      (let [c (ctx 50)
            [r1] (beam/advance-all c [b] 1)]
        (is (nil? (:late-value r1)))
        (is (= 1 (:timeouts r1)))))))

(deftest a-branch-that-keeps-throwing-is-abandoned-not-the-beam
  (let [b (state/new-branch {:id "B1" :problem "p"})]
    (with-redefs [beam/advance-branch (fn [_ _ _] (throw (ex-info "kaboom" {})))]
      (testing "the first throw costs the turn, and the branch hears why"
        (let [[r] (beam/advance-all (ctx 500) [b] 1)]
          (is (= :active (:status r)))
          (is (= 1 (:stage-errors r)))
          (is (re-find #"kaboom" (str (:content (peek (:messages r))))))))
      (testing "telling the branch cannot itself take the run down"
        (with-redefs [samizdat.prompt/render (fn [& _] (throw (ex-info "no such prompt" {})))]
          (let [[r] (beam/advance-all (ctx 500) [b] 1)]
            (is (= :active (:status r)))
            (is (re-find #"kaboom" (str (:content (peek (:messages r)))))))))
      (testing "at the limit the branch goes, and the beam does not"
        (let [[r] (beam/advance-all (ctx 500) [(assoc b :stage-errors 2)] 1)]
          (is (= :abandoned (:status r)))
          (is (re-find #"kaboom" (str (:inactive-reason r))))))
      (testing "a turn that is the whole job is not gone round again"
        (let [[r] (beam/advance-all (assoc (ctx 500) :iterating-loop? false) [b] 1)]
          (is (= :abandoned (:status r))))))))

(deftest abort-cancels-the-run-task
  ;; The abort flag becomes a cancel of the run task. A run parked in a
  ;; provider call (here, a sleep) comes back cancelled at once, not at the
  ;; top of the next round.
  (let [c (db/open! ":memory:")]
    (try
      (let [rid (runs/start-run! c {:problem "p"})
            ended (promise)]
        (with-redefs [beam/run! (fn [{:keys [on-start]}]
                                  (on-start rid)
                                  (try (ebb/? (ebb/sleep 5000))
                                       (catch Throwable e (deliver ended [:threw e]) (throw e)))
                                  (deliver ended [:finished])
                                  {:status :completed :run-id rid})]
          (let [r (api-control/start-run! {:conn c :config {:llm {:provider :local :model "m"}}}
                                          {:problem "p"})]
            (is (= rid (get-in r [:body :run_id])))
            (is (contains? @api-control/active rid))
            (let [t0 (now)
                  a (api-control/abort! c rid)
                  [how e] (deref ended 3000 [:timeout nil])]
              (is (= "aborting" (get-in a [:body :status])))
              (is (= :threw how) "the run task was cancelled while parked")
              (is (ebb/cancelled? e))
              (is (< (- (now) t0) 1000) "within the park, not after it"))
            (Thread/sleep 50)
            (is (not (contains? @api-control/active rid)) "deregistered when it ended"))))
      (finally (db/close c)))))

;; --- the driver runs on a fiber, and so must these tests -------------------
;;
;; Every test above drives advance-all from the test thread, where a park is
;; a plain block. The live driver is an sp process on a fiber, and the first
;; live run on ebb died at the spawn handshake there while the whole suite
;; stayed green (2026-09-07, karamazov-p3jo; a jolt before 0.8.13 raised on a
;; park inside mapv). Driven this way, that bug HUNG the calling thread, so
;; a hang here is the bug, not a slow test.

(deftest advancing-a-branch-whose-turn-parks-works-on-a-fiber
  (let [b (state/new-branch {:id "B1" :problem "p"})]
    (with-redefs [beam/advance-branch (fn [_ b _]
                                        (ebb/? (ebb/sleep 20))
                                        (assoc b :advanced true))]
      (let [[r] (ebb/? (ebb/sp (beam/advance-all (ctx 2000) [b] 1)))]
        (is (true? (:advanced r)) "the turn ran and its result came back")
        (is (nil? (:timeouts r)))))))

(deftest scoring-a-branch-whose-critic-parks-works-on-a-fiber
  (let [b (state/new-branch {:id "B1" :problem "p"})]
    (with-redefs [critic/score! (fn [_ _ _ turn]
                                  (ebb/? (ebb/sleep 20))
                                  {:scores {:progress 3 :momentum 3 :distinctness 3 :viability 3}
                                   :turn turn})]
      (let [[r] (ebb/? (ebb/sp (beam/ensure-scored {} [b] 1)))]
        (is (= 3 (get-in r [:critic :scores :progress])))))))

(deftest a-forfeited-turn-tells-the-branch-what-was-in-flight
  ;; karamazov-o4wm.2. The forfeit kept the pre-turn branch, so the call the
  ;; model made was gone from its tape and the only word it got was
  ;; "abandoned". If that call was a mutating shell, the obvious next move —
  ;; make it again — is the unsafe one. The dispatch note the turn wrote
  ;; before running the tool is what the forfeit reads back.
  (let [c (db/open! ":memory:")]
    (try
      (db/migrate! c)
      (let [rid (runs/start-run! c {:problem "p" :beam-width 1})
            _ (runs/open-branch! c rid {:branch-id "B1" :created-at-turn 0})
            b (state/new-branch {:id "B1" :problem "p"})
            n (count (:messages b))]
        (with-redefs [beam/advance-branch
                      (fn [_ b turn]
                        ;; the turn journals its dispatch, then hangs in the tool
                        (samizdat.store.journal/record-dispatch!
                         c rid {:branch-id "B1" :turn turn :tool "shell"
                                :args {:cmd "make deploy"} :said "deploying"})
                        (ebb/? (ebb/sleep 2000))
                        b)]
          (let [[r] (beam/advance-all (assoc (ctx 50) :conn c :run-id rid) [b] 1)
                msgs (drop n (:messages r))]
            (is (= 1 (:timeouts r)))
            (is (= ["assistant" "user"] (mapv :role msgs))
                "the call it made, then what the harness knows")
            (is (= "deploying" (:content (first msgs))))
            (is (str/includes? (:content (second msgs)) "`shell`"))
            (is (str/includes? (:content (second msgs)) "not known whether"))
            (testing "and the forfeit is on the record, with what it interrupted"
              (is (= {:tool "shell" :side-effect "unknown" :seconds 0}
                     (samizdat.store.journal/last-note c rid :forfeit)))))))
      (finally (db/close c)))))

(deftest a-forfeit-with-nothing-in-flight-says-only-that-the-turn-was-lost
  (let [c (db/open! ":memory:")]
    (try
      (db/migrate! c)
      (let [rid (runs/start-run! c {:problem "p" :beam-width 1})
            _ (runs/open-branch! c rid {:branch-id "B1" :created-at-turn 0})
            b (state/new-branch {:id "B1" :problem "p"})
            n (count (:messages b))]
        (with-redefs [beam/advance-branch (fn [_ b _] (ebb/? (ebb/sleep 2000)) b)]
          (let [[r] (beam/advance-all (assoc (ctx 50) :conn c :run-id rid) [b] 1)
                msgs (drop n (:messages r))]
            (is (= ["user"] (mapv :role msgs)))
            (is (str/includes? (:content (first msgs)) "deadline"))
            (is (nil? (:tool (samizdat.store.journal/last-note c rid :forfeit)))))))
      (finally (db/close c)))))

;; --- serial turns, for a replay (karamazov-x0dx) -----------------------------
;;
;; A held-out replay of a run that forked read 11/14 and 13/14 on the same
;; baseline minutes apart: every branch's turn starts at once, and which lands
;; first is timing. Under :serial-turns? each turn runs to its end before the
;; next starts, in the order the branches are listed.

(deftest serial-turns-run-one-at-a-time-in-list-order
  (let [log (atom [])
        bs (mapv #(state/new-branch {:id % :problem "p"}) ["B1" "B1.2" "B1.3"])]
    (with-redefs [beam/advance-branch (fn [_ b _]
                                        (swap! log conj [:start (:id b)])
                                        ;; the first listed is the slowest, so
                                        ;; a concurrent round would finish it last
                                        (ebb/? (ebb/sleep (if (= "B1" (:id b)) 150 10)))
                                        (swap! log conj [:end (:id b)])
                                        (assoc b :ran true))]
      (let [out (beam/advance-all (assoc (ctx 5000) :serial-turns? true) bs 1)]
        (is (= [[:start "B1"] [:end "B1"] [:start "B1.2"] [:end "B1.2"]
                [:start "B1.3"] [:end "B1.3"]]
               @log)
            "each turn ends before the next begins, in list order")
        (is (= ["B1" "B1.2" "B1.3"] (mapv :id out)) "results in the branches' order")
        (is (every? :ran out))))))

(deftest a-round-that-throws-cancels-the-turns-it-started
  ;; karamazov-odyx: advance-all cancelled its in-flight turns only when the
  ;; throw was a cancel signal, so any other failure while waiting left the
  ;; turns it had spawned running past the driver that owned them.
  (let [finished (atom #{})
        bs (mapv #(state/new-branch {:id % :problem "p"}) ["B1" "B2"])]
    (with-redefs [beam/advance-branch (fn [_ b _]
                                        (ebb/? (ebb/sleep 1500))
                                        (swap! finished conj (:id b))
                                        b)
                  cancel/await-or-cancel (fn [& _] (throw (ex-info "the barrier broke" {})))]
      (is (thrown-with-msg? Exception #"the barrier broke"
                            (beam/advance-all (ctx 5000) bs 1)))
      (Thread/sleep 2000)
      (is (empty? @finished) "the turns it had started were cancelled, not left running"))))

(deftest a-round-that-throws-waits-for-the-turns-it-cancelled
  ;; The review probe: advance-all cancelled its turns and rethrew at once, so
  ;; the driver went on to dispose the branch's eval session and the project
  ;; image while a turn blocked in a host call had not yet seen the cancel.
  ;; Now the turns it started have terminated by the time the throw arrives.
  (let [log (atom [])
        running (promise)
        b (state/new-branch {:id "B1" :problem "p"})]
    (with-redefs [beam/advance-branch (fn [_ b _]
                                        (deliver running true)
                                        (Thread/sleep 300) ; a host call the cancel cannot reach
                                        (swap! log conj :terminated)
                                        b)
                  ;; Breaks once the turn is in its host call, not on a clock.
                  cancel/await-or-cancel (fn [& _] (deref running 5000 nil)
                                           (throw (ex-info "the barrier broke" {})))]
      (is (thrown? Exception (beam/advance-all (assoc (ctx 5000) :teardown-grace-ms 5000) [b] 1)))
      (is (= [:terminated] @log) "terminated before advance-all returned"))))

(deftest a-turn-past-the-grace-is-left-registered-not-forgotten
  ;; The barrier breaks only once the turn is IN its host call: cancelled
  ;; before its body starts, a turn ends at once and is rightly not kept,
  ;; which under a loaded suite is what this raced into.
  (let [b (state/new-branch {:id "B1" :problem "p"})
        c (assoc (ctx 5000) :teardown-grace-ms 50)
        running (promise)]
    (with-redefs [beam/advance-branch (fn [_ b _] (deliver running true) (Thread/sleep 600) b)
                  cancel/await-or-cancel (fn [& _]
                                           (deref running 5000 nil)
                                           (throw (ex-info "the barrier broke" {})))]
      (let [t0 (now)]
        (is (thrown? Exception (beam/advance-all c [b] 1)))
        (is (< (- (now) t0) 500) "bounded by the grace, not the turn")
        (let [p (get @(:cancelling c) "B1")]
          (is (some? p) "the teardown can still see it")
          (is (not (realized? p))))))))

(deftest teardown-waits-for-cancelled-turns-and-defers-past-the-grace
  (testing "a turn that ends inside the grace is waited for, then released"
    (let [log (atom []) p (promise)
          cancelling (atom {"B1" p})]
      (future (Thread/sleep 100) (swap! log conj :terminated) (deliver p :done))
      (beam/release-when-settled! cancelling {:grace-ms 2000 :defer-max-ms 5000}
                                  #(swap! log conj :released))
      (is (= [:terminated :released] @log))))
  (testing "one past the grace defers the release until it ends"
    (let [log (atom []) p (promise)
          cancelling (atom {"B1" p})]
      (beam/release-when-settled! cancelling {:grace-ms 50 :defer-max-ms 5000}
                                  #(swap! log conj :released))
      (is (= [] @log) "nothing freed underneath a running turn")
      (swap! log conj :terminated) (deliver p :done)
      (Thread/sleep 300)
      (is (= [:terminated :released] @log))))
  (testing "nothing registered releases at once"
    (let [log (atom [])]
      (beam/release-when-settled! (atom {}) {:grace-ms 50 :defer-max-ms 50} #(swap! log conj :released))
      (is (= [:released] @log)))))
