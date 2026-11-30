;; samizdat - a self-hosting agentic harness
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.teardown-test
  "Nothing a cancelled turn shares is freed while it still runs, through
  every way a run ends: the round driver, run!'s and resume!'s own
  finalizers, and a branch that goes inactive mid-run (a stalled job). Past
  the grace the release is deferred, bounded, and never takes an image a
  later run started on the same project."
  (:require [clojure.test :refer [deftest is testing]]
            [samizdat.agent.beam :as beam]
            [samizdat.agent.resume :as resume]
            [samizdat.agent.state :as state]
            [samizdat.llm.client :as llm]
            [samizdat.repl :as repl]
            [samizdat.repl.image :as image]
            [samizdat.repl.route :as route]
            [samizdat.store.db :as db]
            [samizdat.store.runs :as runs]))

(defn- eventually [pred ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (cond (pred) true
                   (> (System/currentTimeMillis) end) false
                   :else (do (Thread/sleep 20) (recur))))))

(defn- watching
  "Run `f` with session and image release recorded in `log` rather than done."
  [log f]
  (with-redefs [repl/close-session (fn [_] (swap! log conj :session))
                route/release-image! (fn [_ _] (swap! log conj :image))
                route/release! (fn [_] (swap! log conj :image))]
    (f)))

(deftest run-does-not-release-under-a-turn-still-cancelling
  (let [c (db/open! ":memory:") log (atom []) p (promise)]
    (try
      (watching log
        #(with-redefs [beam/run-rounds (fn [ctx _ _]
                                         (swap! (:cancelling ctx) assoc "B1" p)
                                         {:status :completed :branches []})
                       llm/chat (fn [& _] {:content "" :finish-reason "stop"})]
           (beam/run! {:conn c :config {:run {:width 1}} :llm-adapter :a
                       :llm-config {:max-tokens 100} :problem "p" :max-turns 3})
           (is (not-any? #{:session :image} @log) "nothing freed while the turn runs")
           (deliver p [:ok nil])
           (is (eventually #(some #{:session} @log) 3000) "released once it ended")))
      (finally (db/close c)))))

(deftest resume-carries-the-registry-and-defers-the-same-way
  (let [c (db/open! ":memory:") log (atom []) p (promise)
        rid (runs/start-run! c {:problem "p" :max-turns 10 :beam-width 1})]
    (try
      (watching log
        #(with-redefs [beam/run-rounds (fn [ctx _ _]
                                         (is (some? (:cancelling ctx)) "resume's ctx has the registry")
                                         (swap! (:cancelling ctx) assoc "B1" p)
                                         {:status :completed :branches []})]
           (resume/resume! {:conn c :config {} :llm-adapter :a :llm-config {} :run-id rid})
           (is (not-any? #{:session :image} @log))
           (deliver p [:ok nil])
           (is (eventually #(some #{:session} @log) 3000))))
      (finally (db/close c)))))

(deftest a-stalled-branch-keeps-its-session-until-its-turn-ends
  (let [c (db/open! ":memory:")
        rid (runs/start-run! c {:problem "p"})
        disposed (atom [])
        b (state/new-branch {:id "B1" :problem "p"})
        ;; Long enough that the turn is in its host call when the stall cuts
        ;; it off, even on a loaded machine; short of the call itself.
        ctx {:iterating-loop? false :job-stall-ms 500 :cancelling (atom {})
             :conn c :run-id rid}]
    (try
      (runs/open-branch! c rid {:branch-id "B1"})
      (with-redefs [beam/advance-branch (fn [_ b _] (Thread/sleep 2000) b)
                    beam/dispose-branch-engines! (fn [b] (swap! disposed conj (:id b)))]
        (let [[r] (beam/advance-all ctx [b] 1)]
          (is (= :abandoned (:status r)) "stalled")
          (beam/record-inactive! ctx [r])
          (is (empty? @disposed) "its turn is still blocked, so its session stays")
          (is (eventually #(= ["B1"] @disposed) 6000) "released when the turn ends")))
      (finally (db/close c)))))

(deftest the-deferral-is-bounded-and-releases-once
  (let [log (atom [])
        never (promise)]
    (beam/release-when-settled! (atom {"B1" never}) {:grace-ms 10 :defer-max-ms 150}
                                #(swap! log conj :released))
    (is (empty? @log))
    (is (eventually #(= [:released] @log) 2000) "after the cap, even though the turn never ended")))

(deftest the-run-release-is-idempotent
  (let [log (atom [])]
    (watching log
      #(let [parts {:branches [] :repl-session :s :root "/tmp/samizdat-teardown-root"}]
         (beam/release-run! (atom {}) parts)
         (beam/release-run! (atom {}) parts)
         (is (= 2 (count (filter #{:session} @log)))
             "each call releases what is still held; the operations themselves are idempotent")))))

(deftest a-late-release-spares-an-image-a-later-run-started
  (let [root "/tmp/samizdat-teardown-image-root" started (atom 0) stopped (atom [])]
    (with-redefs [image/start! (fn [_] {:id (swap! started inc)})
                  image/stop! (fn [im] (swap! stopped conj (:id im)))
                  image/eval-in (fn [& _] {:ok true :value "nil"})
                  repl/declared-roots (fn [_] [])]
      (try
        (route/release! root)
        (let [old (route/image-for! root :none)]
          (route/release! root)
          (route/image-for! root :none)
          (reset! stopped [])
          (route/release-image! root old)
          (is (empty? @stopped) "the newer image is left alone")
          (route/release-image! root (route/current-image root))
          (is (= [2] @stopped) "the one captured is released"))
        (finally (route/release! root))))))
