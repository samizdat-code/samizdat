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

(ns samizdat.logic
  "Prolog, in Prolog's own syntax, over clolog. MECHANISM: text in, answers
  out, no tools, no opinion about what the program is for.

  WHY PROLOG SYNTAX. The model writes it. Models have read a great deal of
  Prolog and very little clolog, and the point of the engine is that the
  model states facts and rules and the ENGINE does the inference — exactly,
  with a trace — instead of the model deriving conclusions in prose, which is
  where it invents a fact nobody stated (eugeneasahara.com, 2024-08-04).

  WHY CLOLOG and not samizdat.symbolic. symbolic's fact rules are one-shot
  joins: a rule cannot derive a fact another rule then uses, so nothing
  chains or recurses. clolog is a full depth-first Prolog — recursion,
  negation as failure, if-then-else, disjunction — with a leash trace that is
  the derivation. It runs unmodified on jolt.

  THE ONE HAZARD clolog brings: four built-ins call Clojure — `do`,
  `evals-from?`, `truthy?`, `->?` — and they `eval` their argument. Nothing the
  model writes may reach them. The parser refuses those names as goals and
  refuses any clause that would define a built-in; the only Clojure forms in a
  compiled program are the ones this namespace emits, for arithmetic and
  findall, and they take the model's terms QUOTED. clolog substitutes bindings
  inside a quoted form, so a bound term arrives at `arith` as data and is
  never evaluated; an unbound one arrives as a ?name@index symbol
  (clolog/*eval-non-ground*), one per variable.

  WHAT IS SUPPORTED. Facts and rules; `,` `;` `->` `\\+`; `=` `\\=` `==` `\\==`;
  `is` and `< > =< >= =:= =\\=` over `+ - * / // mod abs min max`; `once/1`,
  `findall/3`, `var/1`, `ground/1`, `true`, `fail`; lists with `[H|T]`;
  quoted atoms and strings; `%` and `/* */` comments; and a small list library
  (member, append, length, reverse, nth0, nth1, last, select, sum_list,
  max_list, min_list, between, memberchk). Unification has the occurs check.
  Arithmetic on an unbound variable or an unknown functor is a type error
  (:not-a-number), as ISO Prolog raises one. NOT supported: cut (use once/1),
  assert/retract, call/N on a variable, and I/O.

  EVERY SOLVE IS ITS OWN WORLD: a fresh knowledge base, bound for that call,
  under a deadline. The answers run on a fiber killed at the deadline; the
  explain trace runs on a thread that checks it on every search step
  (clolog/*step-check*). A left-recursive rule would otherwise run forever."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [clolog.core :as clolog]
            [jolt.fibers :as fib]))

;; --- tokens ------------------------------------------------------------------

(def ^:private symbol-chars (set "+-*/\\^<>=~:.?@#&$"))
(def ^:private solo #{\( \) \[ \] \, \| \! \;})

(defn- syntax-error
  "Throw a syntax error. `reason` is a keyword the caller words (the prolog
  tool's prompt); `data` the token or name it is about."
  [reason {:keys [line col]} & {:as data}]
  (throw (ex-info (str "prolog syntax " (name reason) " at " line ":" col)
                  (merge {:logic/error :syntax :reason reason :line line :col col} data))))

(defn- tokenize [^String s]
  (let [n (count s)]
    (loop [i 0 line 1 col 1 out (transient [])]
      (if (>= i n)
        (persistent! (conj! out {:type :eof :line line :col col}))
        (let [c (.charAt s i)
              at {:line line :col col}
              peek (fn [k] (when (< (+ i k) n) (.charAt s (+ i k))))
              ;; advance over s[i..j), keeping line/col
              adv (fn [j tok]
                    (let [seg (subs s i j)
                          nl (count (filter #{\newline} seg))
                          col' (if (pos? nl)
                                 (- (count seg) (str/last-index-of seg "\n"))
                                 (+ col (count seg)))]
                      [j (+ line nl) col' (if tok (conj! out (merge at tok)) out)]))]
          (cond
            (Character/isWhitespace c)
            (let [[j l cl o] (adv (inc i) nil)] (recur j l cl o))

            (= c \%)
            (let [j (or (str/index-of s "\n" i) n)
                  [j l cl o] (adv j nil)] (recur j l cl o))

            (and (= c \/) (= (peek 1) \*))
            (let [e (str/index-of s "*/" (+ i 2))
                  _ (when-not e (syntax-error :unterminated-comment at))
                  [j l cl o] (adv (+ e 2) nil)] (recur j l cl o))

            (Character/isDigit c)
            (let [int-end (loop [j i] (if (and (< j n) (Character/isDigit (.charAt s j))) (recur (inc j)) j))
                  frac? (and (< (inc int-end) n) (= \. (.charAt s int-end))
                             (Character/isDigit (.charAt s (inc int-end))))
                  end (if frac?
                        (loop [j (inc int-end)] (if (and (< j n) (Character/isDigit (.charAt s j))) (recur (inc j)) j))
                        int-end)
                  text (subs s i end)
                  [j l cl o] (adv end {:type :num :val (if frac? (Double/parseDouble text) (Long/parseLong text))})]
              (recur j l cl o))

            (or (Character/isLetter c) (= c \_))
            (let [end (loop [j i] (if (and (< j n) (let [d (.charAt s j)] (or (Character/isLetterOrDigit d) (= d \_))))
                                    (recur (inc j)) j))
                  text (subs s i end)
                  var? (or (Character/isUpperCase c) (= c \_))
                  [j l cl o] (adv end {:type (if var? :var :atom) :val text
                                       :call? (and (not var?) (< end n) (= \( (.charAt s end)))})]
              (recur j l cl o))

            (or (= c \') (= c \"))
            (let [q c
                  [end text] (loop [j (inc i) sb (StringBuilder.)]
                               (cond
                                 (>= j n) (syntax-error (if (= q \') :unterminated-atom :unterminated-string) at)
                                 (and (= (.charAt s j) q) (< (inc j) n) (= (.charAt s (inc j)) q))
                                 (recur (+ j 2) (.append sb q))
                                 (= (.charAt s j) q) [(inc j) (str sb)]
                                 (= (.charAt s j) \\)
                                 (let [e (when (< (inc j) n) (.charAt s (inc j)))]
                                   (recur (+ j 2) (.append sb (case e \n \newline \t \tab e))))
                                 :else (recur (inc j) (.append sb (.charAt s j)))))
                  [j l cl o] (adv end (if (= q \')
                                        {:type :atom :val text :quoted? true
                                         :call? (and (< end n) (= \( (.charAt s end)))}
                                        {:type :str :val text}))]
              (recur j l cl o))

            (solo c)
            (let [[j l cl o] (adv (inc i) {:type :punct :val (str c)})] (recur j l cl o))

            (symbol-chars c)
            (let [end (loop [j i] (if (and (< j n) (symbol-chars (.charAt s j))) (recur (inc j)) j))
                  text (subs s i end)]
              (if (and (= text ".")
                       (or (>= end n) (Character/isWhitespace (.charAt s end)) (= \% (.charAt s end))))
                (let [[j l cl o] (adv end {:type :end})] (recur j l cl o))
                (let [[j l cl o] (adv end {:type :atom :val text :symbolic? true
                                           :call? (and (< end n) (= \( (.charAt s end)))})]
                  (recur j l cl o))))

            :else (syntax-error :unexpected-char at :token (str c))))))))

;; --- terms: an operator-precedence parser --------------------------------------
;;
;; The AST: [:var name] [:atom name] [:num n] [:str s] [:list items tail]
;; [:cmp name args]. Operators become :cmp terms, as in Prolog itself, and
;; goals are only decided later, by `goal`.

(def ^:private infix
  {":-" [1200 :xfx] ";" [1100 :xfy] "->" [1050 :xfy] "," [1000 :xfy]
   "=" [700 :xfx] "\\=" [700 :xfx] "==" [700 :xfx] "\\==" [700 :xfx]
   "<" [700 :xfx] ">" [700 :xfx] "=<" [700 :xfx] ">=" [700 :xfx]
   "=:=" [700 :xfx] "=\\=" [700 :xfx] "is" [700 :xfx]
   "+" [500 :yfx] "-" [500 :yfx] "*" [400 :yfx] "/" [400 :yfx] "//" [400 :yfx]
   "mod" [400 :yfx]})

(def ^:private prefix {"?-" [1200 :fx] ":-" [1200 :fx] "\\+" [900 :fy] "-" [200 :fy]})

(defn- op-name [tok]
  (when (#{:atom :punct} (:type tok)) (:val tok)))

(declare parse-term)

(defn- expect [st v]
  (let [t (nth (:toks st) (:i st))]
    (if (and (= :punct (:type t)) (= v (:val t)))
      (update st :i inc)
      (syntax-error :expected t :token v))))

(defn- tok [st] (nth (:toks st) (:i st)))

(defn- parse-args [st]
  (loop [st st args []]
    (let [[a st] (parse-term st 999)
          args (conj args a)
          t (tok st)]
      (cond
        (and (= :punct (:type t)) (= "," (:val t))) (recur (update st :i inc) args)
        (and (= :punct (:type t)) (= ")" (:val t))) [args (update st :i inc)]
        :else (syntax-error :bad-arguments t)))))

(defn- parse-list [st]
  (let [t (tok st)]
    (if (and (= :punct (:type t)) (= "]" (:val t)))
      [[:atom "[]"] (update st :i inc)]
      (loop [st st items []]
        (let [[a st] (parse-term st 999)
              items (conj items a)
              t (tok st)]
          (cond
            (and (= :punct (:type t)) (= "," (:val t))) (recur (update st :i inc) items)
            (and (= :punct (:type t)) (= "|" (:val t)))
            (let [[tail st] (parse-term (update st :i inc) 999)]
              [[:list items tail] (expect st "]")])
            (and (= :punct (:type t)) (= "]" (:val t))) [[:list items [:atom "[]"]] (update st :i inc)]
            :else (syntax-error :bad-list t)))))))

(defn- term-start? [t]
  (and t (or (#{:var :num :str} (:type t))
             (and (= :atom (:type t)) (not (contains? infix (:val t))))
             (and (= :atom (:type t)) (contains? prefix (:val t)))
             (and (= :punct (:type t)) (#{"(" "[" "!"} (:val t))))))

(defn- parse-primary
  "[term precedence state]"
  [st max-prec]
  (let [t (tok st)
        st1 (update st :i inc)]
    (case (:type t)
      :num [[:num (:val t)] 0 st1]
      :str [[:str (:val t)] 0 st1]
      :var [[:var (:val t)] 0 st1]
      :punct (case (:val t)
               "(" (let [[x st] (parse-term st1 1200)] [x 0 (expect st ")")])
               "[" (let [[x st] (parse-list st1)] [x 0 st])
               "!" [[:atom "!"] 0 st1]
               (syntax-error :unexpected-token t :token (:val t)))
      :atom
      (let [name (:val t)]
        (cond
          (:call? t)
          (let [[args st] (parse-args (update st1 :i inc))] [[:cmp name args] 0 st])

          ;; a negative number literal
          (and (= "-" name) (= :num (:type (tok st1))))
          [[:num (- (:val (tok st1)))] 0 (update st1 :i inc)]

          (and (contains? prefix name) (not (:quoted? t)) (term-start? (tok st1)))
          (let [[p kind] (prefix name)
                p (if (> p max-prec) 999 p)
                [arg st] (parse-term st1 (if (= kind :fy) p (dec p)))]
            [[:cmp name [arg]] p st])

          :else [[:atom name] (if (and (contains? infix name) (not (:quoted? t))) 1201 0) st1]))
      (syntax-error (if (= :end (:type t)) :unexpected-end-of-clause :unexpected-end-of-input) t))))

(defn- parse-term
  "[term state] for a term of at most `max-prec`."
  [st max-prec]
  (let [[left lp st] (parse-primary st max-prec)]
    (loop [left left lp lp st st]
      (let [t (tok st)
            name (op-name t)
            [p kind] (when (and name (not (:quoted? t))) (infix name))]
        (if (and p (<= p max-prec)
                 (<= lp (if (= kind :yfx) p (dec p))))
          (let [[right st] (parse-term (update st :i inc) (if (= kind :xfy) p (dec p)))]
            (recur [:cmp name [left right]] p st))
          [left st])))))

(defn- parse-clauses [text]
  (let [toks (tokenize text)]
    (loop [st {:toks toks :i 0} out []]
      (if (= :eof (:type (tok st)))
        out
        (let [start (tok st)
              [x st] (parse-term st 1200)
              t (tok st)]
          (when-not (= :end (:type t))
            (syntax-error :missing-operator t))
          (recur (update st :i inc) (conj out (with-meta [x] (select-keys start [:line :col])))))))))

;; --- compiling to clolog ----------------------------------------------------

(def ^:private list-functor (symbol "[|]"))
(def ^:private anon (atom 0))
(def ^:private empty-list (symbol "[]"))

(def ^:private eval-predicates
  "clolog built-ins that eval a Clojure form, and the predicate transforms
  initialize-prolog installs over them (lisp/1, lisp/2, lispp/1). The model
  names none of them."
  #{"do" "evals-from?" "truthy?" "->?" "lisp" "lispp"})

(def ^:private builtins
  "Names a clause may not define: clolog's built-ins and our compiled forms."
  (into eval-predicates #{"and" "or" "not" "if" "first" "same" "different" "var"
                          "ground" "true" "false" "fail" "is" "=" "\\=" "==" "\\=="
                          "<" ">" "=<" ">=" "=:=" "=\\=" "," ";" "->" "\\+" "once"
                          "findall" "call" "!"}))

(defn- refuse
  "Throw a refusal: a well-formed term this front end does not run. `reason`
  is a keyword the caller words, as for syntax-error."
  [reason ast & {:as data}]
  (throw (ex-info (str "prolog refused " (name reason))
                  (merge {:logic/error :refused :reason reason :term ast} data))))

(defn- data
  "A term as clolog data. `escape` renames chosen variables to plain symbols,
  for findall (see `findall-goal`)."
  ([ast] (data ast {}))
  ([[kind a b :as ast] escape]
   (case kind
     :var (cond
            ;; every _ is its own fresh variable. Not clolog's anonymous
            ;; ?var — any whose name starts ?_ — which in a clause head stops
            ;; backtracking into the clauses after it (member/2 found only
            ;; its first answer). So _ and _Name get a $ that no Prolog
            ;; variable can spell.
            (= a "_") (symbol (str (if (escape "_") "%" "?") "$" (swap! anon inc)))
            :else (let [nm (if (str/starts-with? a "_") (str "$" a) a)]
                    (symbol (str (if (escape a) "%" "?") nm))))
     :atom (do (when (str/starts-with? a "?")
                 (refuse :question-atom ast :name a))
               (if (= a "[]") empty-list (symbol a)))
     :num a
     :str a
     :list (reduce (fn [tail item] (list list-functor (data item escape) tail))
                   (data b escape) (reverse a))
     :cmp (apply list (symbol a) (map #(data % escape) b)))))

(defn- vars-in [[kind a b]]
  (case kind
    :var (if (= a "_") #{} #{a})
    :list (into (vars-in b) (mapcat vars-in a))
    :cmp (into #{} (mapcat vars-in b))
    #{}))

(def ^:private arith-ops #{"+" "-" "*" "/" "//" "mod" "abs" "min" "max"})
(def ^:private compare-ops #{"<" ">" "=<" ">=" "=:=" "=\\="})

(declare goal)

(defn- vars-outside
  "The variables of `ast` outside the template and goal of the findall
  `node` — the ones the rest of the clause shares with it."
  [ast node]
  (let [[kind a b] ast]
    (cond
      (identical? ast node) (vars-in (nth (nth node 2) 2))
      (= kind :var) (if (= a "_") #{} #{a})
      (= kind :list) (into (vars-outside b node) (mapcat #(vars-outside % node) a))
      (= kind :cmp) (into #{} (mapcat #(vars-outside % node) b))
      :else #{})))

(defn- findall-goal
  "findall(T, G, L). clolog evaluates a Clojure form only when every ?var in
  it is bound, and a findall's own variables are unbound by design — so they
  go in renamed (%X), and `findall` renames them back before the nested
  query. A variable the rest of the clause shares stays a ?var: bound, it is
  substituted as usual; unbound, it reaches `findall` as a fresh ?var of the
  nested query (clolog/*eval-non-ground*), so the findall leaves it unbound,
  as Prolog's does."
  [[_ _ [t g l] :as node] clause-ast]
  (let [outer-vars (vars-outside clause-ast node)
        local (into #{"_"} (remove outer-vars (into (vars-in t) (vars-in g))))]
    (list 'evals-from? (data l)
          (list 'samizdat.logic/findall
                (list 'quote (data t local))
                (list 'quote (goal g local clause-ast))))))

(defn- goal
  "A body term as a clolog goal."
  ([ast] (goal ast {} ast))
  ([[kind name args :as ast] escape clause-ast]
   (let [d #(data % escape)
         g #(goal % escape clause-ast)]
     (case kind
       :var (refuse :variable-goal ast)
       (:num :str :list) (refuse :non-callable-goal ast)
       :atom (case name
               "true" '(true)
               ("fail" "false") '(false)
               "!" (refuse :cut ast)
               (if (eval-predicates name)
                 (refuse :unavailable ast :name name)
                 (list (symbol name))))
       :cmp
       (let [[a b] args
             arity (count args)]
         (cond
           (and (= name ",") (= 2 arity)) (list 'and (g a) (g b))
           (and (= name ";") (= 2 arity))
           (if (and (= :cmp (first a)) (= "->" (second a)))
             ;; Prolog's -> commits to the condition's first solution;
             ;; clolog's if would retry it, so the condition goes in first
             (let [[c t] (nth a 2)] (list 'if (list 'first (g c)) (g t) (g b)))
             (list 'or (g a) (g b)))
           (and (= name "->") (= 2 arity)) (list 'if (list 'first (g a)) (g b) '(false))
           (and (= name "\\+") (= 1 arity)) (list 'not (g a))
           (and (= name "=") (= 2 arity)) (list 'same (d a) (d b))
           (and (= name "\\=") (= 2 arity)) (list 'different (d a) (d b))
           (and (= name "==") (= 2 arity))
           (list 'truthy? (list 'samizdat.logic/identical-terms? (list 'quote (d a)) (list 'quote (d b))))
           (and (= name "\\==") (= 2 arity))
           (list 'truthy? (list 'clojure.core/not (list 'samizdat.logic/identical-terms? (list 'quote (d a)) (list 'quote (d b)))))
           (and (= name "is") (= 2 arity))
           (list 'evals-from? (d a) (list 'samizdat.logic/arith (list 'quote (d b))))
           (and (compare-ops name) (= 2 arity))
           (list 'truthy? (list 'samizdat.logic/arith-compare name (list 'quote (d a)) (list 'quote (d b))))
           (and (= name "once") (= 1 arity)) (list 'first (g a))
           (and (= name "call") (= 1 arity)) (g a)
           (and (= name "findall") (= 3 arity)) (findall-goal ast clause-ast)
           (eval-predicates name) (refuse :unavailable ast :name name)
           :else (apply list (symbol name) (map d args))))))))

(defn- conjuncts [[kind name [a b] :as ast]]
  (if (and (= kind :cmp) (= name ",")) (concat (conjuncts a) (conjuncts b)) [ast]))

(defn- clause
  "A parsed clause as a clolog assertion: (head goal*)."
  [[ast]]
  (let [[kind name [h body]] ast
        [head body] (if (and (= kind :cmp) (= name ":-") (= 2 (count (nth ast 2))))
                      [h body]
                      [ast nil])
        hname (case (first head) (:atom :cmp) (second head) nil)]
    (cond
      (and (= kind :cmp) (#{"?-" ":-"} name) (= 1 (count (nth ast 2))))
      (refuse :directive ast)
      (nil? hname) (refuse :bad-head head)
      (builtins hname) (refuse :builtin-head head :name hname))
    (apply list (data head)
           (when body (map #(goal % {} ast) (conjuncts body))))))

(defn parse
  "Parse a Prolog program into clolog assertions. Throws ex-info with
  :logic/error :syntax (and :line, :col) or :refused."
  [text]
  (mapv (fn [c]
          (try (clause c)
               (catch clojure.lang.ExceptionInfo e
                 (let [{:keys [line col]} (meta c)]
                   ;; a refusal has no position of its own: the clause's
                   (throw (ex-info (ex-message e)
                                   (merge {:line line :col col} (ex-data e)) e))))))
        (parse-clauses (or text ""))))

(defn parse-query
  "A query (with or without ?- and the final .) as [goals vars], where vars
  are its named variables in order of appearance."
  [text]
  (let [t (str/trim (or text ""))
        t (if (str/starts-with? t "?-") (subs t 2) t)
        t (if (str/ends-with? t ".") t (str t " ."))
        [c & more] (parse-clauses t)
        _ (when (or (nil? c) more)
            (throw (ex-info "prolog syntax one-query"
                            {:logic/error :syntax :reason :one-query :line 1 :col 1})))
        ast (first c)
        ;; a findall's own template and goal variables are not answers
        order (fn order [[kind a b]]
                (case kind
                  :var (if (= a "_") [] [a])
                  :list (concat (mapcat order a) (order b))
                  :cmp (if (and (= a "findall") (= 3 (count b)))
                         (order (nth b 2))
                         (mapcat order b))
                  []))
        vars (vec (distinct (order ast)))]
    [(mapv #(goal % {} ast) (conjuncts ast)) vars]))

;; --- what compiled programs call ----------------------------------------------

(declare arith render)

(defn- num-of [x]
  (cond
    (number? x) x
    (seq? x) (arith x)
    :else (throw (ex-info "prolog type not-a-number"
                          {:logic/error :type :reason :not-a-number :token (render x)}))))

(defn- norm [x]
  (if (ratio? x) (double x) x))

(defn arith
  "Evaluate an arithmetic term — data, never code."
  [e]
  (if (number? e)
    e
    (let [[op a b] (when (seq? e) e)
          n (when (seq? e) (count e))
          op (str op)]
      (norm
       (cond
         (and (= n 2) (= op "-")) (- (num-of a))
         (and (= n 2) (= op "abs")) (abs (num-of a))
         (and (= n 3) (arith-ops op))
         (let [x (num-of a) y (num-of b)]
           (case op
             "+" (+ x y) "-" (- x y) "*" (* x y)
             "/" (if (and (integer? x) (integer? y) (zero? (rem x y))) (quot x y) (/ (double x) y))
             "//" (quot (long x) (long y))
             "mod" (mod (long x) (long y))
             "min" (min x y) "max" (max x y)))
         (seq? e) (throw (ex-info "prolog type not-a-number"
                                  {:logic/error :type :reason :not-a-number :token (render e)}))
         :else (num-of e))))))

(defn arith-compare [op a b]
  (let [x (arith a) y (arith b)]
    (case op
      "<" (< x y) ">" (> x y) "=<" (<= x y) ">=" (>= x y)
      "=:=" (== x y) "=\\=" (not (== x y)))))

(defn- i?var?
  "An unbound variable from below the answer's level: clolog's I?var record,
  which it does not export. (str of the type is \"class clolog.core.I?var\".)"
  [x]
  (str/ends-with? (str (type x)) "clolog.core.I?var"))

(defn- i?var->? [x]
  (if (i?var? x) (symbol "?_") x))

(defn identical-terms? [a b] (= a b))

(defn- unescape [x]
  (cond
    (and (symbol? x) (str/starts-with? (name x) "%")) (symbol (str "?" (subs (name x) 1)))
    (seq? x) (apply list (map unescape x))
    (vector? x) (mapv unescape x)
    :else x))

(defn findall
  "Every instance of `template` for which `g` holds, as a Prolog list. Runs
  inside the caller's knowledge base: same thread, same dynamic binding."
  [template g]
  (let [answers (clolog/query (unescape template) (list (unescape g)) :limit nil)]
    (reduce (fn [tail a] (list list-functor (walk/postwalk i?var->? a) tail))
            empty-list (reverse answers))))

;; --- printing answers as Prolog -------------------------------------------------

(defn- quote-atom [s]
  (if (re-matches #"[a-z][A-Za-z0-9_]*|\[\]" s)
    s
    (str "'" (str/replace s "'" "\\'") "'")))

(defn render
  "clolog data as Prolog text."
  [x]
  (cond
    (nil? x) "[]"
    (string? x) (pr-str x)
    (ratio? x) (str (double x))
    (number? x) (str x)
    (i?var? x) "_"
    (symbol? x) (if (str/starts-with? (name x) "?") "_" (quote-atom (name x)))
    (and (seq? x) (= list-functor (first x)) (= 3 (count x)))
    (loop [items [(render (second x))] tail (nth x 2)]
      (cond
        (= tail empty-list) (str "[" (str/join "," items) "]")
        (and (seq? tail) (= list-functor (first tail)) (= 3 (count tail)))
        (recur (conj items (render (second tail))) (nth tail 2))
        :else (str "[" (str/join "," items) "|" (render tail) "]")))
    (seq? x) (let [[f & args] x]
               (if (seq args)
                 (str (render f) "(" (str/join "," (map render args)) ")")
                 (render f)))
    (vector? x) (str "[" (str/join "," (map render x)) "]")
    :else (pr-str x)))

;; --- the list library -----------------------------------------------------------

(def ^:private prelude-text
  "member(X, [X|_]).
   member(X, [_|T]) :- member(X, T).
   memberchk(X, L) :- once(member(X, L)).
   append([], L, L).
   append([H|T], L, [H|R]) :- append(T, L, R).
   length(L, N) :- ( var(N) -> length_count(L, 0, N) ; length_make(N, L) ).
   length_count([], N, N).
   length_count([_|T], A, N) :- A1 is A + 1, length_count(T, A1, N).
   length_make(0, []).
   length_make(N, [_|T]) :- N > 0, M is N - 1, length_make(M, T).
   reverse(L, R) :- reverse_(L, [], R).
   reverse_([], A, A).
   reverse_([H|T], A, R) :- reverse_(T, [H|A], R).
   nth0(N, L, X) :- ( var(N) -> nth0_find(L, X, 0, N) ; nth0_at(N, L, X) ).
   nth0_at(0, [X|_], X).
   nth0_at(N, [_|T], X) :- N > 0, M is N - 1, nth0_at(M, T, X).
   nth0_find([X|_], X, I, I).
   nth0_find([_|T], X, I, N) :- I1 is I + 1, nth0_find(T, X, I1, N).
   nth1(N, L, X) :- ( var(N) -> nth0(M, L, X), N is M + 1 ; M is N - 1, nth0(M, L, X) ).
   last([X], X).
   last([_|T], X) :- last(T, X).
   select(X, [X|T], T).
   select(X, [H|T], [H|R]) :- select(X, T, R).
   sum_list([], 0).
   sum_list([H|T], S) :- sum_list(T, S0), S is S0 + H.
   max_list([X], X).
   max_list([H|T], M) :- max_list(T, M0), M is max(H, M0).
   min_list([X], X).
   min_list([H|T], M) :- min_list(T, M0), M is min(H, M0).
   between(L, H, L) :- L =< H.
   between(L, H, X) :- L < H, L1 is L + 1, between(L1, H, X).")

(def ^:private prelude (delay (parse prelude-text)))

;; --- solving ----------------------------------------------------------------------

(defn- run-query
  "Answers to `goals`, in a knowledge base of its own. With a `trace` writer,
  clolog's leash trace is printed to it. `step-check`, when given, runs
  before every search step and ends the search by throwing.

  Unification has the occurs check, so X = f(X) fails rather than building
  a cyclic term. Compiled forms see unbound variables (as ?name@index
  symbols), which is what lets ==/2 compare them, findall/3 leave them
  unbound, and arithmetic on one report it rather than fail."
  [clauses goals vars limit trace & [step-check]]
  (binding [clolog/*assertions* (atom {})
            clolog/*predicate-transforms* (atom {})
            clolog/*leash* (some? trace)
            clolog/*occurs-check* true
            ;; every answer, in order, as Prolog gives them: clolog by
            ;; default drops one a more general answer subsumes
            clolog/*discard-subsumed-answers* false
            clolog/*discard-equivalent-answers* false
            clolog/*eval-non-ground* true
            clolog/*step-check* step-check]
    (clolog/initialize-prolog)
    ;; initialize-prolog installs transforms, two of which (lisp, lispp)
    ;; expand to eval. Programs here compile their own control forms and use
    ;; none of them.
    (reset! clolog/*predicate-transforms* {})
    (doseq [c (concat @prelude clauses)] (clolog/assert<- c))
    (let [template (if (seq vars) (mapv #(symbol (str "?" %)) vars) 'true)]
      (if trace
        (binding [*out* trace] (clolog/query template goals :limit (inc limit)))
        (clolog/query template goals :limit (inc limit))))))

(defn- trace-writer
  "A Writer into `sb` that ends the run writing to it, by throwing, once `sb`
  holds `cap` characters or `deadline` (epoch ms) has passed. Under leash every
  step of the search prints, so a runaway query reaches one or the other."
  [^StringBuilder sb cap deadline]
  (let [put (fn [^String s]
              (when (or (>= (.length sb) cap) (> (System/currentTimeMillis) deadline))
                (throw (ex-info "trace stopped" {::trace-stop true})))
              (.append sb s))]
    (proxy [java.io.Writer] []
      (write
        ([x] (put (cond (string? x) x (char? x) (str x) :else (String. ^chars x))))
        ([x off len] (put (subs (if (string? x) x (String. ^chars x)) off (+ off len)))))
      (flush [])
      (close []))))

(defn- trace-of
  "The leash trace of the query, at most `cap` characters.

  On a thread rather than a fiber, and without with-out-str: jolt through
  0.8.32 re-pushes with-out-str's *out* frame when a preempted fiber resumes
  inside one (jolt-lang/jolt#2051), and the leash's cl-format prints through a
  pr-str, so a trace made on a fiber lost every line after the first
  preemption. The deadline, checked by the writer and on every search step,
  ends a runaway run, not a cancel."
  [clauses goals vars limit timeout-ms cap]
  (let [sb (StringBuilder.)
        deadline (+ (System/currentTimeMillis) timeout-ms)
        w (trace-writer sb cap deadline)
        ;; and on every search step, so a search that stops writing stops too
        past-deadline #(when (> (System/currentTimeMillis) deadline)
                         (throw (ex-info "trace stopped" {::trace-stop true})))
        run (future (try (run-query clauses goals vars limit w past-deadline)
                         (catch clojure.lang.ExceptionInfo e
                           (when-not (::trace-stop (ex-data e)) (throw e)))))
        done? (not= ::late (deref run (+ timeout-ms 1000) ::late))
        t (str sb)]
    (if (and done? (< (count t) cap))
      t
      (str (subs t 0 (min cap (count t))) "\n… (trace truncated)"))))

(defn solve
  "Run `query` against `program` (Prolog text). Options:
    :limit       answers to return (default 20); :truncated? says there were more
    :timeout-ms  wall-clock budget (default 2000)
    :explain?    return clolog's derivation trace under :trace
    :trace-chars cap on the trace (default 6000)

  Answers {:status :yes|:no|:timeout|:error, :answers [{\"X\" \"text\"}],
  :vars (the query's, in order), :truncated?, :trace, :timeout-ms, :error, :kind (:syntax :refused :type
  :engine) and, for the first three, :reason with :token, :name, :line and
  :col as it has them}. :no is Prolog's closed world: nothing in the
  program proves the query, which is not the same as the query being false."
  [{:keys [program query limit timeout-ms explain? trace-chars]
    :or {limit 20 timeout-ms 2000 trace-chars 6000}}]
  (try
    (let [clauses (parse program)
          [goals vars] (parse-query query)
          ;; A fiber, not a future: clolog's search is one trampoline loop
          ;; that never parks, so cancelling a future leaves it spinning.
          ;; A fiber is preempted, and kill! lands at its next preemption.
          f (fib/spawn #(run-query clauses goals vars limit nil))
          r (fib/join f timeout-ms ::timeout)]
      (if (= r ::timeout)
        (do (fib/kill! f (ex-info "prolog query deadline" {:logic/error :timeout}))
            ;; the trace of a runaway query is how to see where it loops
            (cond-> {:status :timeout :answers [] :timeout-ms timeout-ms}
              explain? (assoc :trace (trace-of clauses goals vars limit timeout-ms trace-chars))))
        (let [shown (vec (take limit r))
              rows (mapv (fn [a]
                           (if (seq vars) (zipmap vars (map render a)) {}))
                         shown)]
          (cond-> {:status (if (seq r) :yes :no)
                   :vars vars
                   :answers rows
                   :truncated? (> (count r) limit)}
            explain? (assoc :trace (trace-of clauses goals vars limit timeout-ms trace-chars))))))
    (catch clojure.lang.ExceptionInfo e
      (merge {:status :error :answers [] :error (ex-message e)
              :kind (or (:logic/error (ex-data e)) :engine)}
             (select-keys (ex-data e) [:reason :token :name :line :col])))
    (catch Throwable e
      {:status :error :answers [] :error (str (ex-message e)) :kind :engine})))
