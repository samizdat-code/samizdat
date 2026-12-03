;; samizdat - a claim-first verification harness
;; Copyright (C) 2026 Dmitri Sotnikov
;;
;; This program is free software: you can redistribute it and/or modify
;; it under the terms of the GNU General Public License as published by
;; the Free Software Foundation, either version 3 of the License, or
;; (at your option) any later version.
;;
;; This program is distributed in the hope that it will be useful,
;; but WITHOUT ANY WARRANTY; without even the implied warranty of
;; MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
;; GNU General Public License for more details.
;;
;; You should have received a copy of the GNU General Public License
;; along with this program.  If not, see <https://www.gnu.org/licenses/>.
;;
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.logic-test
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.string :as str]
            [clolog.core :as clolog]
            [jolt.fibers :as fib]
            [samizdat.logic :as logic]))

(def family
  "parent(tom, bob).
   parent(bob, ann).
   parent(ann, joe).
   % recursion: what a one-shot join cannot do
   ancestor(X, Y) :- parent(X, Y).
   ancestor(X, Y) :- parent(X, Z), ancestor(Z, Y).")

(defn- solve [program query & {:as opts}]
  (logic/solve (merge {:program program :query query :timeout-ms 5000} opts)))

(defn- values [r var] (mapv #(get % var) (:answers r)))

(deftest recursive-rules-derive-what-no-fact-states
  (let [r (solve family "ancestor(tom, X)")]
    (is (= :yes (:status r)))
    (is (= ["bob" "ann" "joe"] (values r "X"))))
  (testing "a ground query answers yes or no"
    (is (= :yes (:status (solve family "?- ancestor(tom, joe)."))))
    (is (= :no (:status (solve family "ancestor(joe, tom)"))))
    (is (= [] (:answers (solve family "ancestor(joe, tom)"))))))

(deftest control-and-comparison
  (testing "negation as failure"
    (is (= ["joe"] (values (solve family "parent(_, X), \\+ parent(X, _)") "X"))))
  (testing "if-then-else"
    (is (= ["leaf"] (values (solve family "( parent(joe, _) -> R = inner ; R = leaf )") "R"))))
  (testing "disjunction"
    (is (= #{"bob" "joe"} (set (values (solve family "( parent(tom, X) ; parent(ann, X) )") "X")))))
  (testing "unification and its negation"
    (is (= ["b"] (values (solve "" "f(a, X) = f(a, b)") "X")))
    (is (= :no (:status (solve "" "a \\= a"))))
    (is (= :yes (:status (solve "" "a \\= b")))))
  (testing "once/1 keeps the first solution"
    (is (= ["bob"] (values (solve family "once(ancestor(tom, X))") "X")))))

(deftest arithmetic-lists-and-the-prelude
  (testing "is and comparison"
    (is (= ["7"] (values (solve "" "X is 3 + 2 * 2") "X")))
    (is (= ["2.5"] (values (solve "" "X is 5 / 2") "X")))
    (is (= ["1"] (values (solve "" "X is 7 mod 3") "X")))
    (is (= :yes (:status (solve "" "3 < 4, 4 >= 4, 2 =< 3, 5 > 1, 2 =:= 1 + 1, 2 =\\= 3"))))
    (is (= :no (:status (solve "" "4 < 3")))))
  (testing "arithmetic over an unbound variable fails rather than erroring"
    (is (= :error (:status (solve "" "X is Y + 1")))))
  (testing "lists, [H|T], and the list prelude"
    (is (= ["[b,c]"] (values (solve "" "[a|T] = [a,b,c]") "T")))
    (is (= ["3"] (values (solve "" "length([a,b,c], N)") "N")))
    (is (= ["a" "b"] (values (solve "" "member(X, [a,b])") "X")))
    (is (= ["[1,2,3]"] (values (solve "" "append([1], [2,3], L)") "L")))
    (is (= ["[c,b,a]"] (values (solve "" "reverse([a,b,c], L)") "L")))
    (is (= ["6"] (values (solve "" "sum_list([1,2,3], S)") "S")))
    (is (= ["1" "2" "3"] (values (solve "" "between(1, 3, X)") "X"))))
  (testing "findall collects every solution"
    (is (= ["[bob,ann,joe]"] (values (solve family "findall(Y, ancestor(tom, Y), L)") "L")))
    (is (= ["3"] (values (solve family "findall(Y, ancestor(tom, Y), L), length(L, N)") "N")))
    (is (= ["[]"] (values (solve family "findall(Y, ancestor(joe, Y), L)") "L")))))

(deftest terms-read-and-print-as-prolog
  (is (= ["'hello world'"] (values (solve "" "X = 'hello world'") "X")))
  (is (= ["\"a string\""] (values (solve "" "X = \"a string\"") "X")))
  (is (= ["-3"] (values (solve "" "X = -3") "X")))
  (is (= ["1.5"] (values (solve "" "X = 1.5") "X")))
  (is (= ["point(1,2)"] (values (solve "" "X = point(1, 2)") "X")))
  (testing "an unbound variable in an answer prints as _"
    (is (= ["f(_)"] (values (solve "" "X = f(_)") "X"))))
  (testing "comments of both kinds"
    (is (= :yes (:status (solve "/* block\n comment */ p(a). % line\n" "p(a)"))))))

(deftest a-syntax-error-names-where
  (let [e (try (logic/parse "p(a).\nq(b :- c.") nil
               (catch clojure.lang.ExceptionInfo e e))]
    (is (some? e))
    (is (= :syntax (:logic/error (ex-data e))))
    (is (= 2 (:line (ex-data e))))
    (is (keyword? (:reason (ex-data e)))))
  (let [r (solve "p(a" "p(a)")]
    (is (= :error (:status r)))
    (is (= :syntax (:kind r)))
    (is (= 1 (:line r)))))

(deftest nothing-the-model-writes-reaches-eval
  ;; clolog's Clojure-calling predicates eval their argument. Prolog syntax
  ;; cannot spell most of them, but a quoted atom can.
  ;; lisp/1, lisp/2 and lispp/1 are predicate transforms initialize-prolog
  ;; installs, expanding to do, evals-from? and truthy?.
  (doseq [goal ["do(x)" "'evals-from?'(X, y)" "'truthy?'(x)" "'->?'(x)"
                "lisp(x)" "lisp(X, y)" "lispp(x)"]]
    (testing goal
      (let [r (solve "" goal)]
        (is (= :error (:status r)))
        (is (= :unavailable (:reason r))))))
  (testing "nor can a clause define a builtin"
    (is (= :error (:status (solve "not(x)." "true"))))
    (is (= :error (:status (solve "'evals-from?'(a, b)." "true")))))
  (testing "nor reach one through a variable bound to a goal-shaped term"
    (is (= :error (:status (solve "p(lisp(x))." "p(G), call(G)")))))
  (testing "a bound term stays data where arithmetic substitutes it"
    (let [printed (with-out-str
                    (is (not= :yes (:status (solve "" "X = 'clojure.core/println'(pwned), Y is X + 1")))))]
      (is (not (str/includes? printed "pwned"))))))

(deftest cut-is-refused-with-the-alternative
  (let [r (solve "p(a) :- !." "p(a)")]
    (is (= :error (:status r)))
    (is (= :cut (:reason r)))))

(deftest a-runaway-query-times-out-and-stops
  (let [before (count (fib/fibers))
        t0 (System/currentTimeMillis)
        r (solve "loop(X) :- loop(X)." "loop(a)" :timeout-ms 500)]
    (is (= :timeout (:status r)))
    (is (< (- (System/currentTimeMillis) t0) 5000))
    (testing "the query's fiber is killed, not left spinning"
      (Thread/sleep 300)
      (is (<= (count (fib/fibers)) before)))))

(deftest answers-are-capped
  (let [r (solve "n(1). n(2). n(3). n(4)." "n(X)" :limit 2)]
    (is (= ["1" "2"] (values r "X")))
    (is (:truncated? r))))

(deftest explain-returns-the-derivation
  (let [r (solve family "ancestor(tom, ann)" :explain? true)]
    (is (= :yes (:status r)))
    (is (str/includes? (:trace r) "ancestor"))
    (is (str/includes? (:trace r) "parent"))))

(deftest explain-traces-a-long-derivation-whole
  ;; jolt 0.8.32 dropped trace lines when the run was preempted on a fiber
  ;; (jolt-lang/jolt#2051); a chain of 30 makes that likely at a small quantum.
  (let [chain (str/join " " (for [i (range 30)] (str "parent(p" i ", p" (inc i) ").")))
        program (str chain " ancestor(X, Y) :- parent(X, Y)."
                     " ancestor(X, Y) :- parent(X, Z), ancestor(Z, Y).")]
    (try
      (fib/set-preempt-ticks! 1000)
      (let [r (solve program "ancestor(p0, p30)" :explain? true :trace-chars 200000)]
        (is (= :yes (:status r)))
        ;; the proof's 30, and the one the search for a second answer
        ;; makes when it retries ancestor(p29, p30) by its second clause
        (is (= 31 (count (re-seq #"Succeeded `parent`/2" (:trace r)))))
        (is (not (str/includes? (:trace r) "truncated"))))
      (finally (fib/set-preempt-ticks! nil)))))

(deftest explain-on-a-runaway-query-returns-what-it-traced
  (let [t0 (System/currentTimeMillis)
        r (solve "loop(X) :- loop(X)." "loop(a)" :timeout-ms 500 :explain? true :trace-chars 2000)]
    (is (= :timeout (:status r)))
    (is (str/includes? (:trace r) "loop"))
    (is (str/includes? (:trace r) "truncated"))
    (is (< (- (System/currentTimeMillis) t0) 5000))))

(deftest each-solve-has-its-own-knowledge-base
  (is (= :yes (:status (solve "secret(1)." "secret(1)"))))
  (is (= :no (:status (solve "" "secret(1)"))))
  (testing "and clolog's global one is untouched"
    (is (empty? (get @clolog/*assertions* 'secret)))))

(deftest explain-stops-at-the-deadline-without-the-writer
  ;; The trace writer ends a run by throwing when it is written to past the
  ;; deadline. A search that stopped writing would never see that, so the
  ;; deadline is also checked on every search step.
  (let [writes (atom 0)]
    (with-redefs-fn {#'logic/trace-writer
                     (fn [_sb _cap _deadline]
                       (proxy [java.io.Writer] []
                         (write ([_] (swap! writes inc)) ([_ _ _] (swap! writes inc)))
                         (flush []) (close [])))}
      (fn []
        (let [r (solve "loop(X) :- loop(X)." "loop(a)" :timeout-ms 300 :explain? true)]
          (is (= :timeout (:status r)))
          (Thread/sleep 1500)
          (let [n @writes]
            (Thread/sleep 500)
            (is (= n @writes) "the trace run has stopped")))))))

(deftest unification-has-the-occurs-check
  (doseq [[q why] [["X = f(X)" "direct"]
                   ["X = f(Y), Y = g(X)" "through another variable"]
                   ["X = Y, X = f(Y)" "through an aliased variable"]]]
    (testing why
      (is (= :no (:status (solve "" q :timeout-ms 1000))))))
  (testing "in a clause head too"
    (is (= :no (:status (solve "p(X, f(X))." "p(Y, Y)" :timeout-ms 1000)))))
  (is (= ["f(a)"] (values (solve "" "X = f(Y), Y = a") "X"))))

(deftest arithmetic-on-an-unknown-functor-is-a-type-error
  (let [r (solve "" "X is foo(1)" :timeout-ms 1000)]
    (is (= :error (:status r)))
    (is (= :not-a-number (:reason r)))
    (is (= "foo(1)" (:token r)))))

(deftest arithmetic-on-an-unbound-variable-is-an-error-not-a-failure
  (let [r (solve "" "X < 3" :timeout-ms 1000)]
    (is (= :error (:status r)))
    (is (= :not-a-number (:reason r)))))

(deftest term-identity-on-unbound-variables
  (is (= :yes (:status (solve "" "X == X"))))
  (is (= :no (:status (solve "" "X == Y"))))
  (is (= :yes (:status (solve "" "X \\== Y"))))
  (is (= :no (:status (solve "" "X \\== X"))))
  (is (= :yes (:status (solve "" "X = Y, X == Y"))))
  (is (= :yes (:status (solve "" "f(X, a) == f(X, a)"))))
  (is (= :no (:status (solve "" "f(X) == f(Y)"))))
  (is (= :no (:status (solve "" "X == a")))))

(deftest findall-leaves-a-shared-variable-unbound
  (let [r (solve family "findall(Y, parent(X, Y), L), X = tom")]
    (is (= :yes (:status r)))
    (is (= [{"X" "tom" "L" "[bob,ann,joe]"}]
           (mapv #(select-keys % ["X" "L"]) (:answers r)))))
  (testing "bound first, it still restricts the goal"
    (is (= ["[bob]"] (values (solve family "X = tom, findall(Y, parent(X, Y), L)") "L")))))

(deftest list-predicates-with-unbound-indices-and-lengths
  (is (= ["1"] (values (solve "" "nth0(N, [a,b,c], b)") "N")))
  (is (= ["2"] (values (solve "" "nth1(N, [a,b,c], b)") "N")))
  (is (= ["c"] (values (solve "" "nth0(2, [a,b,c], X)") "X")))
  (let [r (solve "" "length(L, 3)" :timeout-ms 1000)]
    (is (= :yes (:status r)))
    (is (= ["[_,_,_]"] (values r "L")))
    (is (not (:truncated? r)))))

(deftest if-then-else-commits-to-the-condition
  (is (= ["1"] (values (solve "" "( member(X, [1,2]) -> true ; X = 3 )") "X")))
  (is (= [{"X" "1" "Y" "2"}] (:answers (solve "" "( true -> X = 1, Y = 2 ; true )"))))
  (is (= :no (:status (solve "" "( true -> fail ; true )"))))
  (is (= ["1" "2"] (values (solve "" "( true -> member(X, [1,2]) ; X = 3 )") "X")))
  (testing "every answer, duplicates included, as Prolog gives them"
    (is (= ["a" "a"] (values (solve "" "member(X, [a,a])") "X")))))
