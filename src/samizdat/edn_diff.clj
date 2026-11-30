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

(ns samizdat.edn-diff
  "What one EDN text changes about another, as data: editscript's path edits
  with the old value put back beside each, so a reader sees `[:cells :x
  :params] {...} -> {...}` instead of two whole files to compare by eye.

  Layout and comments are not data, so a reformatted file diffs as no change.
  Mechanism only: whether a caller shows this or the texts is its business."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [editscript.core :as es]
            [editscript.patch :as patch]))

(defn read-one
  "`text` as exactly one EDN form, or ::none when it is not that (unreadable,
  empty, or several forms — code rather than data). Unknown tags read as
  tagged literals."
  [text]
  (if-not (string? text)
    ::none
    (try
      (let [r (java.io.PushbackReader. (java.io.StringReader. text))
            opts {:eof ::eof :default tagged-literal}
            v (edn/read opts r)]
        (if (and (not= ::eof v) (= ::eof (edn/read opts r)))
          v
          ::none))
      (catch Throwable _ ::none))))

(defn- value-at
  "The value at editscript `path` in `data`: a map key, a vector or list
  index, a set member."
  [data path]
  (reduce (fn [x k]
            (cond (map? x) (get x k)
                  (set? x) (get x k)
                  (sequential? x) (nth (seq x) k nil)
                  :else nil))
          data path))

(def ^:private ops {:+ :add :- :remove :r :replace})

(defn edits
  "The edits taking `old-text` to `new-text`, as [{:op :add|:remove|:replace
  :path [...] :old v :new v}], :old absent on an add and :new on a remove.
  [] when they hold the same data; nil when either is not one EDN form."
  [old-text new-text]
  (let [a (read-one old-text) b (read-one new-text)]
    (when-not (or (= ::none a) (= ::none b))
      ;; A path addresses the data AS THE EDITS BEFORE IT LEFT IT — after an
      ;; insert into a vector every later index is shifted — so the old
      ;; value is read from the data patched up to that edit, not from `a`.
      ;; :quick is linear in the data's size; A* is minimal but can be slow
      ;; on long vectors, and a reader needs a correct diff, not the
      ;; shortest one.
      (loop [data a
             [e & more :as todo] (es/get-edits (es/diff a b {:algo :quick}))
             out []]
        (if-not (seq todo)
          out
          (let [[path op v] e
                op' (ops op op)]
            (recur (patch/patch* data e)
                   more
                   (conj out (cond-> {:op op' :path path}
                               (not= :add op') (assoc :old (value-at data path))
                               (not= :remove op') (assoc :new v))))))))))

(defn- shown
  "`v` printed on one line, cut to `cap` characters."
  [v cap]
  (let [s (binding [*print-length* nil *print-level* nil] (pr-str v))]
    (if (and cap (> (count s) cap))
      (str (subs s 0 cap) " …")
      s)))

(defn render
  "One line per edit: `+ path new`, `- path old`, `~ path old -> new`, each
  value cut to `:value-chars`."
  [edits {:keys [value-chars]}]
  (str/join "\n"
            (for [{:keys [op path old new]} edits]
              (case op
                :add (str "+ " (pr-str path) " " (shown new value-chars))
                :remove (str "- " (pr-str path) " " (shown old value-chars))
                (str "~ " (pr-str path) " " (shown old value-chars)
                     " -> " (shown new value-chars))))))
