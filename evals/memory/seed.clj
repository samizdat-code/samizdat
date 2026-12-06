;; Seed a project's store with the fixture memories before its run starts.
;; Usage (from the repo root): jolt run evals/memory/seed.clj <store-path> <memories.edn> [--without-deciders]
;; --without-deciders leaves out the memories that decide a task (:decides),
;; for the log-recall A/B, where those facts are only in past runs' turns.
(require '[clojure.edn :as edn]
         '[samizdat.store.db :as db]
         '[samizdat.store.knowledge :as knowledge])

(let [[path file flag] *command-line-args*
      conn (db/open! path)]
  (doseq [m (edn/read-string (slurp file))
          :when (not (and (= flag "--without-deciders") (:decides m)))]
    (knowledge/remember! conn (dissoc m :decides)))
  (println "seeded" (knowledge/live-count conn) "memories into" path))
