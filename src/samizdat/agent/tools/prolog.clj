;; samizdat - a self-hosting agentic harness
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.agent.tools.prolog
  "The `prolog` tool: facts and rules in Prolog syntax, a query against them,
  and the answers the engine derives (samizdat.logic). The model states what
  it knows and lets the derivation, not its prose, reach the conclusion.

  `paths` names project files holding clauses (a .pl file the model keeps
  beside the work), read before the inline `program`; it is the argument name
  the exposure check already reads paths from. The numbers are gates.edn
  :prolog, the words prompts/prolog-tool.md.

  :neutral either way: a derivation from the model's own clauses establishes
  nothing about the code under work."
  (:require [clojure.string :as str]
            [samizdat.agent.files :as files]
            [samizdat.agent.gates :as gates]
            [samizdat.agent.tools.base :as base]
            [samizdat.logic :as logic]
            [samizdat.prompt :as prompt]))

(defn- msg [vars] (prompt/render "prolog-tool" vars))

(defn- clamp [v default most]
  (let [n (cond (number? v) (long v)
                (string? v) (parse-long (str/trim v))
                :else nil)]
    (max 1 (min most (or n default)))))

(defn- read-paths
  "[text nil], or [nil the path that could not be read]."
  [ctx paths]
  (let [roots (files/ctx-reference-roots ctx)]
    (reduce (fn [[acc _] p]
              (let [abs (try (files/resolve-read! ctx roots (str p)) (catch Throwable _ nil))
                    f (some-> abs str java.io.File.)]
                (if (and f (.isFile f))
                  [(str acc (slurp f) "\n") nil]
                  (reduced [nil (str p)]))))
            ["" nil]
            paths)))

(defn- answer-line [vars row]
  (str/join ", " (map #(str % " = " (get row %)) vars)))

(defmethod base/run-tool "prolog" [{:keys [branch] :as ctx}]
  (if-let [m (base/missing ctx :query)]
    (base/malformed branch (str m "\n\n" (msg {:usage true})))
    (let [{:keys [max-answers timeout-ms max-timeout-ms trace-chars max-program-chars]}
          (gates/threshold :prolog)
          paths (let [p (base/listed (base/arg ctx :paths))]
                  (cond (nil? p) [] (sequential? p) p :else [p]))
          [from-files unreadable] (read-paths ctx paths)
          program (str from-files (or (base/arg ctx :program) ""))]
      (cond
        unreadable
        (base/malformed branch (msg {:unreadable true :path unreadable}))

        (> (count program) max-program-chars)
        (base/malformed branch (msg {:too-long true :chars (count program) :most max-program-chars}))

        :else
        (let [query (str (base/arg ctx :query))
              limit (clamp (base/arg ctx :limit) max-answers max-answers)
              timeout (clamp (base/arg ctx :timeout-ms) timeout-ms max-timeout-ms)
              explain? (contains? #{true "true"} (base/arg ctx :explain))
              {:keys [status vars answers truncated? trace error] :as r}
              (logic/solve {:program program :query query :limit limit
                            :timeout-ms timeout :explain? explain?
                            :trace-chars trace-chars})
              common {:query query :trace trace :explain explain?}]
          (case status
            ;; the reason is a flag the prompt words; an engine error has
            ;; none and shows its message
            :error (base/malformed branch
                                   (msg (cond-> (merge common (select-keys r [:token :name :line :col])
                                                       {:error true})
                                          (:reason r) (assoc (keyword (name (:reason r))) true)
                                          (nil? (:reason r)) (assoc :engine true :detail error))))
            :timeout (base/ok branch (msg (assoc common :timeout true :ms (:timeout-ms r))))
            :no (base/ok branch (msg (assoc common :no true)))
            :yes (base/ok branch
                          (msg (assoc common :yes true
                                      :ground (empty? vars)
                                      :answers (mapv #(answer-line vars %) answers)
                                      :count (count answers)
                                      :truncated truncated?)))))))))
