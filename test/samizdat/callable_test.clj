;; samizdat - a self-hosting agentic harness
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.callable-test
  "Callable cells: library cells a branch calls from eval, with their schemas
  enforced and tools reached only through the runner it was handed
  (karamazov-xn0h.8)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest testing is use-fixtures]]
            [mycelium.cell :as cell]
            [samizdat.callable :as callable]
            [samizdat.cells :as cells]))

(def ^:private src
  "(ns lexcheck.orders
  (:require [mycelium.cell :as cell]
            [samizdat.callable :as callable]))

(cell/defcell :lexcheck/line-count
  {:doc \"How many lines a file has.\"
   :callable true
   :effects [:fs]
   :input [:map [:path :string]]
   :output [:map [:lines :int]]
   :examples [{:in {:path \"a.clj\"} :out {:lines 2}}]}
  (fn [_ {:keys [path]}]
    (let [text (callable/tool \"read_file\" {:path path})]
      ;; Not text passes through, so a test can make the OUTPUT not fit.
      {:lines (if (string? text) (count (clojure.string/split-lines text)) text)})))

(cell/defcell :lexcheck/not-callable
  {:doc \"A workflow cell.\" :pure true}
  (fn [_ d] d))
")

(defn- with-callable-cells [f]
  (cell/trial
   (fn []
     (cells/eval-candidate! src)
     (f))))

(use-fixtures :each with-callable-cells)

(defn- runner [seen]
  (fn [tool args] (swap! seen conj [tool args]) "line one\nline two"))

(deftest only-cells-marked-callable-are-listed
  ;; Its own namespace (karamazov-p80v): another test proposes a project cell named lex,
  ;; and a later cell load drops the :lex/ ids it tracked, which emptied this list twice
  ;; in the full suite while it was running.
  (let [ids (set (map :id (callable/cells)))]
    (is (contains? ids :lexcheck/line-count))
    (is (not (contains? ids :lexcheck/not-callable))))
  (is (= "How many lines a file has." (:doc (first (filter #(= :lexcheck/line-count (:id %)) (callable/cells)))))))

(deftest fixture-undo-preserves-cells-registered-by-other-threads
  (with-callable-cells
    (fn []
      (let [t (Thread. (fn []
                         (cell/register-spec!
                          :lexcheck/concurrent
                          {:id :lexcheck/concurrent :handler (fn [_ d] d)})))]
        (.start t)
        (.join t))))
  (is (some? (cell/get-cell :lexcheck/concurrent))
      "fixture cleanup does not undo another thread's registration"))

(deftest a-call-runs-the-cell-with-the-runner-it-was-handed
  (let [seen (atom [])]
    (is (= {:value {:lines 2}} (callable/invoke! :lexcheck/line-count {:path "a.clj"} (runner seen))))
    (is (= [["read_file" {:path "a.clj"}]] @seen))))

(deftest the-schemas-are-the-cells-opinions
  (testing "input that does not fit is refused before the cell runs"
    (let [seen (atom [])
          r (callable/invoke! :lexcheck/line-count {:path 7} (runner seen))]
      (is (:error r))
      (is (empty? @seen))))
  (testing "output that does not fit is an error, not a value"
    ;; {:lines :not-text} against [:map [:lines :int]]. It used to hand the
    ;; cell nil and rely on split-lines throwing, which jolt 0.8.32 no longer
    ;; does (nil is punned in string functions) — so it never reached the
    ;; output schema at all.
    (let [r (callable/invoke! :lexcheck/line-count {:path "a"} (fn [_ _] :not-text))]
      (is (:error r))
      (is (not (contains? r :value))))))

(deftest a-workflow-cell-cannot-be-called
  (is (:error (callable/invoke! :lexcheck/not-callable {} (runner (atom []))))))

(deftest a-tool-refused-fails-the-cell
  (let [r (callable/invoke! :lexcheck/line-count {:path "a"}
                            (fn [_ _] (throw (ex-info "not in this phase" {}))))]
    (is (str/includes? (:error r) "not in this phase"))))

(deftest examples-are-checked-when-present
  (is (nil? (callable/example-problem :lexcheck/line-count (runner (atom [])))))
  (is (some? (callable/example-problem :lexcheck/line-count (fn [_ _] "just one line"))))
  (is (nil? (callable/example-problem :lexcheck/not-callable (runner (atom []))))
      "no examples, nothing to check"))

(deftest reaching-a-tool-is-an-effect-the-mark-must-cover
  (let [catalog ((requiring-resolve 'samizdat.agent.gates/threshold) :effect-symbols)
        lying (str/replace src ":effects [:fs]" ":pure true")]
    (is (empty? (filter #(= :lexcheck/line-count (:id %)) (cells/effect-problems src catalog))))
    (is (= #{:fs} (:missing (first (filter #(= :lexcheck/line-count (:id %))
                                           (cells/effect-problems lying catalog))))))))
