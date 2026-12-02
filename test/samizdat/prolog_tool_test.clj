(ns samizdat.prolog-tool-test
  "The `prolog` tool: a program and a query in Prolog syntax, answered by
  samizdat.logic, with the policy numbers from gates.edn :prolog."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [samizdat.agent.gates :as gates]
            [samizdat.agent.tools.base :as base]
            [samizdat.agent.tools.prolog]))

(def family
  "parent(tom, bob).
   parent(bob, ann).
   ancestor(X, Y) :- parent(X, Y).
   ancestor(X, Y) :- parent(X, Z), ancestor(Z, Y).")

(defn- call [args & [root]]
  (base/run-tool {:tool-name "prolog" :args args :root (or root "/tmp")
                  :run-id "r" :branch {:id "W1"}}))

(deftest answers-come-back-as-bindings
  (let [r (call {:program family :query "ancestor(tom, X)"})]
    (is (= :neutral (:category r)))
    (is (str/includes? (:result r) "X = bob"))
    (is (str/includes? (:result r) "X = ann"))))

(deftest a-ground-query-says-true-or-false
  (is (str/includes? (:result (call {:program family :query "ancestor(tom, ann)"})) "true."))
  (let [r (call {:program family :query "ancestor(ann, tom)"})]
    (is (= :neutral (:category r)))
    (is (str/includes? (:result r) "false."))))

(deftest program-text-can-come-from-project-files
  (let [d (str "/tmp/samizdat-prolog-" (System/nanoTime))]
    (.mkdirs (java.io.File. d))
    (spit (str d "/family.pl") family)
    (testing "a path and the inline program are read together"
      (let [r (call {:paths ["family.pl"] :program "grand(X, Z) :- parent(X, Y), parent(Y, Z)."
                     :query "grand(tom, Z)"} d)]
        (is (str/includes? (:result r) "Z = ann"))))
    (testing "a missing file is the call's mistake, named"
      (let [r (call {:paths ["nope.pl"] :query "true"} d)]
        (is (= :mechanics (:category r)))
        (is (str/includes? (:result r) "nope.pl"))))))

(deftest mistakes-are-malformed-not-failures
  (testing "no query"
    (is (= :mechanics (:category (call {:program family})))))
  (testing "a syntax error names the line"
    (let [r (call {:program "p(a).\nq(b :- c." :query "p(a)"})]
      (is (= :mechanics (:category r)))
      (is (str/includes? (:result r) "Line 2")))))

(deftest a-runaway-query-is-reported-as-a-timeout
  (let [r (call {:program "loop(X) :- loop(X)." :query "loop(a)" :timeout_ms 300})]
    (is (= :neutral (:category r)))
    (is (str/includes? (:result r) "300 ms"))))

(deftest the-limits-come-from-gates
  (let [{:keys [max-answers]} (gates/threshold :prolog)
        program (str/join " " (map #(str "n(" % ").") (range (+ 5 max-answers))))
        r (call {:program program :query "n(X)" :limit 100000})]
    (is (pos? max-answers))
    (is (= max-answers (count (re-seq #"X = " (:result r)))))
    (is (str/includes? (:result r) "more"))))

(deftest explain-adds-the-derivation
  (let [r (call {:program family :query "ancestor(tom, ann)" :explain true})]
    (is (str/includes? (:result r) "parent"))
    (is (str/includes? (:result r) "Matched head"))))
