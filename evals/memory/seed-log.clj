;; Seed a project's journal with earlier runs before its run starts: the
;; log-recall A/B's past (karamazov-96i0). Each run is opened, its turns
;; recorded on one branch, and finished, so the next run finds it as the
;; previous one.
;; Usage (from the repo root): jolt run evals/memory/seed-log.clj <store-path> <past-runs.edn>
(require '[clojure.edn :as edn]
         '[samizdat.store.db :as db]
         '[samizdat.store.journal :as journal]
         '[samizdat.store.runs :as runs])

(let [[path file] *command-line-args*
      conn (db/open! path)
      past (edn/read-string (slurp file))]
  (doseq [{:keys [problem turns]} past]
    (let [rid (runs/start-run! conn {:problem problem})]
      (runs/open-branch! conn rid {:branch-id "T0"})
      (doseq [[i {:keys [tool args result said]}] (map-indexed vector turns)]
        (journal/record-turn! conn rid {:branch-id "T0" :turn (inc i) :tool-name tool
                                        :args args :result result :category :neutral
                                        :assistant-text said}))
      (runs/finish-run! conn rid :completed "done")
      (Thread/sleep 5)))
  (println "seeded" (count past) "past runs into" path))
