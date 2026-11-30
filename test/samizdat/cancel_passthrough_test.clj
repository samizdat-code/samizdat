;; samizdat - a self-hosting agentic harness
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.cancel-passthrough-test
  "A cancel that lands inside a provider call or a tool call travels on as the
  cancel it is (samizdat.cancel/control-signal?), never as a failed call: the
  wrappers that turn every other throw into a value rethrow it first, and
  nothing the call would have done afterwards — the flow observation, the
  result shaping — runs."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [samizdat.agent.infer :as infer]
            [samizdat.agent.loop :as aloop]
            [samizdat.agent.state :as state]
            [samizdat.cancel :as cancel]
            [samizdat.store.db :as db]
            [samizdat.store.journal :as journal]
            [samizdat.store.runs :as runs]
            [samizdat.agent.tools :as tools]
            [samizdat.agent.tools.base :as base]
            [samizdat.llm.client]
            [samizdat.security.flow :as flow]
            [samizdat.session]))

(def ^:private tape {:id "B1" :messages [{:role "system" :content "s"}
                                         {:role "user" :content "u"}]})

(defn- thrown [f]
  (try (f) ::returned (catch Throwable e e)))

(deftest a-provider-call-interrupted-is-not-a-failed-call
  (with-redefs [samizdat.llm.client/chat (fn [& _] (throw (InterruptedException. "cancelled")))]
    (let [e (thrown #((infer/complete-fn {:llm-adapter ::a :llm-config {}} {:journal? false}) tape))]
      (is (instance? InterruptedException e) (pr-str e))))
  (testing "a cancel wrapped in another exception is still a cancel"
    (with-redefs [samizdat.llm.client/chat
                  (fn [& _] (throw (ex-info "transport" {} (InterruptedException. "cancelled"))))]
      (let [e (thrown #((infer/complete-fn {:llm-adapter ::a :llm-config {}} {:journal? false}) tape))]
        (is (instance? Throwable e))
        (is (not= ::returned e)))))
  (testing "an ordinary failure is still a value"
    (with-redefs [samizdat.llm.client/chat (fn [& _] (throw (ex-info "refused" {})))]
      (let [r ((infer/complete-fn {:llm-adapter ::a :llm-config {}} {:journal? false}) tape)]
        (is (false? (:ok r)))))))

(defn- with-probes
  "Run `f` with two throwaway tools registered — one interrupted, one that
  breaks — and removed again after, so the registry the tool-surface tests
  read (every tool documented, every tool on the security graph) never sees
  them."
  [f]
  (.addMethod ^clojure.lang.MultiFn base/run-tool "cancel_probe"
              (fn [_] (throw (InterruptedException. "cancelled"))))
  (.addMethod ^clojure.lang.MultiFn base/run-tool "fail_probe"
              (fn [_] (throw (ex-info "broke" {}))))
  ;; A host call the cancel cannot reach: it returns normally, late.
  ;; A self-edit the harness declined: run-tool journals it after the call.
  (.addMethod ^clojure.lang.MultiFn base/run-tool "rejected_probe"
              (fn [{:keys [branch]}] (base/rejected branch "did not compile")))
  (.addMethod ^clojure.lang.MultiFn base/run-tool "slow_probe"
              (fn [{:keys [branch]}] (Thread/sleep 300) {:result "done" :category :success :branch branch}))
  (try (f)
       (finally (remove-method base/run-tool "cancel_probe")
                (remove-method base/run-tool "fail_probe")
                (remove-method base/run-tool "slow_probe")
                (remove-method base/run-tool "rejected_probe"))))

(use-fixtures :each with-probes)

(deftest a-tool-call-interrupted-is-not-a-mechanics-result
  (let [observed (atom 0)]
    (with-redefs [flow/observe! (fn [& _] (swap! observed inc))]
      (let [ctx {:run-id "R1" :branch {:id "B1"} :args {}}
            e (thrown #(tools/run-tool (assoc ctx :tool-name "cancel_probe")))]
        (is (instance? InterruptedException e) (pr-str e))
        (is (zero? @observed) "nothing the call would have done afterwards ran"))
      (testing "an ordinary throw is still a result"
        (let [r (tools/run-tool {:run-id "R1" :branch {:id "B1"} :args {} :tool-name "fail_probe"})]
          (is (map? r))
          (is (= :mechanics (:category r))))))))

(deftest a-turn-cancelled-inside-its-tool-leaves-no-turn-behind
  ;; Through the loop's own step, against a real store: the cancel reaches the
  ;; caller as a cancel, the flow table is not lowered for a call that was
  ;; stopped, and no turn row claims a result the tool never produced. The
  ;; dispatch note the step writes BEFORE the tool stays, which is what resume
  ;; reads to tell the branch what was in flight.
  (let [c (db/open! ":memory:")
        rid (runs/start-run! c {:problem "p"})
        observed (atom 0)
        b (state/new-branch {:id "B1" :problem "p"})]
    (try
      (with-redefs [flow/observe! (fn [& _] (swap! observed inc))
                    tools/phase-refusal (fn [_] nil)]
        (let [e (thrown #(aloop/tool-step {:conn c :run-id rid} b 3 {:name "cancel_probe" :args {}}))]
          (is (instance? InterruptedException e) (pr-str e))
          (is (zero? @observed))
          (is (empty? (journal/turns c rid)) "no turn row")
          (is (seq (journal/notes c rid :dispatch)) "the in-flight note is there")))
      (finally (db/close c)))))

(deftest a-call-that-returns-after-a-cancel-is-still-cancelled
  ;; The cancel lands while the tool is in a host call that cannot see it, and
  ;; the tool returns normally. Nothing after the call may run as if it had
  ;; not been cancelled.
  (let [observed (atom 0)]
    (with-redefs [flow/observe! (fn [& _] (swap! observed inc))]
      (let [t (cancel/start! (cancel/spawn #(tools/run-tool {:run-id "R1" :branch {:id "B1"} :args {}
                                                             :tool-name "slow_probe"})))]
        (Thread/sleep 50)
        ((:cancel t))
        (let [[tag e] (deref (:done t) 3000 [:timeout nil])]
          (is (= :err tag) (pr-str tag))
          (is (cancel/control-signal? e) (pr-str e))
          (is (zero? @observed) "no flow accounting for a cancelled call"))))))

(deftest a-cancel-in-the-post-call-journal-is-not-swallowed
  ;; journal-refusal! and observe-turn! are best effort: a failure there must
  ;; not cost the call. A cancel is not a failure.
  (testing "the refused-edit note"
    (with-redefs [journal/note! (fn [& _] (throw (InterruptedException. "cancelled")))]
      (let [e (thrown #(tools/run-tool {:conn ::c :run-id "R1" :branch {:id "B1"} :args {}
                                        :tool-name "rejected_probe"}))]
        (is (instance? InterruptedException e) (pr-str e)))))
  (testing "the session tally, before the turn row"
    (let [rows (atom 0)]
      (with-redefs [samizdat.session/observe-turn! (fn [_] (throw (InterruptedException. "cancelled")))
                    journal/record-turn! (fn [& _] (swap! rows inc))]
        (let [e (thrown #(aloop/journal-step! {:conn ::c :run-id "R1"} {:id "B1"} 3
                                              {:parsed {:name "shell" :args {}} :tool "shell"
                                               :result {:result "ok" :category :success}}))]
          (is (instance? InterruptedException e) (pr-str e))
          (is (zero? @rows) "no turn row journalled after the cancel"))))))

(deftest a-cancel-while-noting-the-dispatch-stops-the-tool
  ;; The in-flight note is written just before the tool runs; swallowed
  ;; there, a cancel let the tool run after the turn was stopped.
  (let [ran (atom 0)]
    (with-redefs [journal/record-dispatch! (fn [& _] (throw (InterruptedException. "cancelled")))
                  tools/phase-refusal (fn [_] nil)
                  tools/run-tool (fn [_] (swap! ran inc) {:result "ok" :category :success})]
      (let [e (thrown #(aloop/tool-step {:conn ::c :run-id "R1"} (state/new-branch {:id "B1" :problem "p"})
                                        3 {:name "shell" :args {:command "ls"}}))]
        (is (instance? InterruptedException e) (pr-str e))
        (is (zero? @ran) "the tool did not run")))))
