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

(ns samizdat.repl.reload
  "Dependency-ordered namespace reloading in the PROJECT image, through
  jolt.reload (jolt's port of clj-reload).

  WHY. A session holds state its files do not: a `require` that failed
  halfway, a var renamed in the file but still defined in the image, a
  namespace that depends on one just edited and still holds the old fns.
  `(require 'the.ns :reload)` fixes only the namespace named, and only by
  loading on top of what is there. jolt.reload unloads every namespace whose
  file changed plus everything depending on it, and loads them back in
  dependency order, so the image matches the files again without throwing
  away the run's other definitions the way a restart does.

  Mechanism only: source text for the image to evaluate, and a reader for
  what it answers. Which image may run it is route/guard's business, and
  when to reach for it is the model's, told by the prompts.

  jolt.reload ships with jolt 0.8.32, the floor deps.edn declares. On an older
  jolt (a project image on another binary) the generated
  forms answer `{:unavailable true}` rather than failing, so the model is
  told what to do instead."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.walk :as walk]))

(def default-ns
  "The namespace the reload functions are looked up in."
  'jolt.reload)

(defn mode
  "The reload scope an eval's `reload` argument asks for: :changed for
  true/yes/1/changed, :loaded, :all, else the text itself as a namespace
  regex. nil when the argument is absent, false, or a regex that does not
  compile."
  [arg]
  (let [s (some-> arg str str/trim not-empty)]
    (cond
      (nil? s) nil
      (contains? #{"true" "yes" "1" "changed"} (str/lower-case s)) :changed
      (contains? #{"false" "no" "0"} (str/lower-case s)) nil
      (= "loaded" (str/lower-case s)) :loaded
      (= "all" (str/lower-case s)) :all
      :else (when (try (re-pattern s) (catch Throwable _ nil)) s))))

(defn- only-form
  "The `:only` value for `mode`, as a form."
  [mode]
  (if (string? mode) (list 're-pattern mode) mode))

(defn- source
  "`template` with each placeholder symbol replaced from `subs`, printed
  whole as the text the image evaluates. Data, not string-pasting, so a
  value can never break the form around it."
  [template subs]
  (binding [*print-length* nil *print-level* nil *print-meta* false]
    (pr-str (walk/postwalk-replace subs template))))

(def ^:private resolver
  "Load %ns and resolve %fn in it, or nil when this jolt has no %ns."
  '(when (try (require (quote %ns)) true (catch Throwable _ false))
     (resolve (quote %fn))))

(def ^:private init-template
  '(let [init %resolver
         dirs (filterv (fn [d] (.isDirectory (java.io.File. d))) %dirs)]
     (if init
       (do (init {:dirs dirs :output :quiet}) {:dirs dirs})
       {:unavailable true})))

(def ^:private reload-template
  '(let [reload %resolver]
     (if-not reload
       {:unavailable true}
       (let [r (reload {:throw false :log-fn nil :only %only})
             msgs (fn [e] (->> (iterate (fn [x] (.getCause x)) e)
                               (take-while some?) (take 4)
                               (keep (fn [x] (.getMessage x)))
                               distinct))]
         (cond-> {:unloaded (vec (:unloaded r)) :loaded (vec (:loaded r))}
           (:failed r) (assoc :failed (:failed r)
                              :error (apply str (interpose "\n" (msgs (:exception r))))))))))

(defn- with-resolver [ns-sym fn-name subs]
  (assoc subs '%resolver (walk/postwalk-replace {'%ns ns-sym
                                                  '%fn (symbol (str ns-sym) fn-name)}
                                                 resolver)))

(defn init-source
  "Source that points jolt.reload at the project's own source `dirs` and
  takes the baseline every later :changed reload is measured from. Only the
  dirs that exist are watched: a declared path the project has not created
  yet is not an error. Answers {:dirs [...]} or {:unavailable true}."
  ([dirs] (init-source dirs default-ns))
  ([dirs ns-sym]
   (source init-template (with-resolver ns-sym "init" {'%dirs (vec dirs)}))))

(defn reload-source
  "Source that reloads at `mode` scope (see `mode`) and answers what
  happened as EDN: {:unloaded [...] :loaded [...]}, plus :failed and :error
  when a namespace would not load (the error's message, causes included), or
  {:unavailable true} on a jolt without jolt.reload. Never throws: a reload
  that fails is a result the model reads, not an eval error."
  ([mode] (reload-source mode default-ns))
  ([mode ns-sym]
   (source reload-template (with-resolver ns-sym "reload" {'%only (only-form mode)}))))

(defn outcome
  "The image's answer to `reload-source` or `init-source` (an eval result
  map), read back as data. {:error text} when the eval itself failed or the
  value does not read."
  [{:keys [ok value error]}]
  (if-not ok
    {:error (str error)}
    (let [v (try (edn/read-string {:default tagged-literal} (str value))
                 (catch Throwable _ ::unreadable))]
      (if (map? v)
        v
        {:error (str "reload answered " (pr-str value))}))))
