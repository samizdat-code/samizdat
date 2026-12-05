;; Seed a project's store with the fixture memories before its run starts.
;; Usage (from the repo root): jolt run evals/memory/seed.clj <store-path> <memories.edn>
(require '[clojure.edn :as edn]
         '[samizdat.store.db :as db]
         '[samizdat.store.knowledge :as knowledge])

(let [[path file] *command-line-args*
      conn (db/open! path)]
  (doseq [m (edn/read-string (slurp file))]
    (knowledge/remember! conn (dissoc m :decides)))
  (println "seeded" (knowledge/live-count conn) "memories into" path))
