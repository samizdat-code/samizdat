;; samizdat - a self-hosting agentic harness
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

(ns samizdat.agent.no-call
  "The mechanism under gates.edn :no-call-recovery: the facts a no-call turn
  can be classified into, the effects the loop knows how to apply, how a
  condition is read, what a table picks, and what is wrong with a table.
  Pure. Which recovery a kind of no-call gets is the table's; loop/no-call-step
  classifies and applies.")

(def facts
  "What loop/no-call-facts classifies a turn into, by name."
  #{:runaway :periodic :truncated :ending :withhold :imitation :no-call :repeat :always})

(def effects
  "What loop/no-call-step knows how to do."
  #{:thinking-recovery :drop-unloaded :abandon :prefill})

(defn holds?
  "Whether `c` — a fact keyword, [:not c], [:any c ...] or [:all c ...] —
  holds over `fact-map`."
  [c fact-map]
  (cond
    (keyword? c) (boolean (get fact-map c))
    (vector? c) (let [[op & cs] c]
                  (case op
                    :not (not (holds? (first cs) fact-map))
                    :any (boolean (some #(holds? % fact-map) cs))
                    :all (every? #(holds? % fact-map) cs)
                    false))
    :else false))

(defn plan
  "What `table` gives a no-call with `fact-map`: the first message whose
  condition holds (nil when none does) and the set of effects whose
  conditions hold."
  [table fact-map]
  {:message (some (fn [[c spec]] (when (holds? c fact-map) spec)) (:messages table))
   :effects (set (keep (fn [[effect c]] (when (holds? c fact-map) effect)) (:effects table)))})

(defn- condition-problems [c]
  (cond
    (keyword? c) (when-not (contains? facts c) [{:kind :unknown-fact :what c}])
    (and (vector? c) (contains? #{:not :any :all} (first c)))
    (concat (when (and (= :not (first c)) (not= 2 (count c)))
              [{:kind :not-arity :what c}])
            (mapcat condition-problems (rest c)))
    :else [{:kind :not-a-condition :what c}]))

(defn problems
  "What is wrong with a :no-call-recovery table, as data — {:kind :what},
  :kind one of :messages-shape :effects-shape :not-a-pair :no-prompt
  :unknown-fact :unknown-effect :not-a-condition :not-arity — empty when
  nothing is. A table that names an unknown fact or effect would otherwise
  never fire, silently. The words are prompts/no-call-table-problems.md."
  [table]
  (let [{:keys [messages] effect-map :effects} table]
    (vec
     (concat
      (when-not (sequential? messages) [{:kind :messages-shape :what messages}])
      (when-not (map? effect-map) [{:kind :effects-shape :what effect-map}])
      (when (sequential? messages)
        (mapcat (fn [m]
                  (if-not (and (vector? m) (= 2 (count m)))
                    [{:kind :not-a-pair :what m}]
                    (let [[c spec] m]
                      (concat (condition-problems c)
                              (when-not (string? (:prompt spec))
                                [{:kind :no-prompt :what m}])))))
                messages))
      (when (map? effect-map)
        (mapcat (fn [[e c]]
                  (concat (when-not (contains? effects e)
                            [{:kind :unknown-effect :what e}])
                          (condition-problems c)))
                effect-map))))))
