;; samizdat - a self-hosting agentic harness
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.memory-links-test
  "Memories linked to the file a branch reads (karamazov-81fp): the ones
  that name the file or a file it imports, appended to the read once per
  branch, so a memory the model would not think to search for comes to it."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [jolt.fs :as fs]
            [mycelium.cell :as cell]
            [samizdat.agent.gates]
            [samizdat.agent.gitdiff :as gitdiff]
            [samizdat.agent.loop]
            [samizdat.cells :as cells]
            [samizdat.memory.links :as links]
            [samizdat.store.db :as db]
            [samizdat.store.knowledge :as knowledge]))

(defn- tree []
  (let [dir (str (fs/create-temp-dir))]
    (doseq [d ["src/app" "tests" "ledger/db"]] (fs/create-dirs (fs/path dir d)))
    (fs/spit (fs/path dir "deps.edn") "{:paths [\"src\"]}")
    (fs/spit (fs/path dir "src/app/core.clj")
             "(ns app.core\n  (:require [app.db :as db]\n            [clojure.string :as str]\n            app.util))\n(defn run [] (db/q))\n")
    (fs/spit (fs/path dir "src/app/db.clj") "(ns app.db)\n(defn q [] 1)\n")
    (fs/spit (fs/path dir "src/app/util.clj") "(ns app.util)\n")
    (fs/spit (fs/path dir "ledger/__init__.py") "")
    (fs/spit (fs/path dir "ledger/fx.py") "from ledger.db import session\nimport ledger.missing\n")
    (fs/spit (fs/path dir "ledger/db/session.py") "import sqlite3\n")
    (fs/spit (fs/path dir "tests/test_db.py") "import time\nfrom ledger.db.session import shared_db\nfrom ledger import fx\n")
    dir))

(deftest a-file-s-imports-resolve-to-files-in-the-project
  (let [dir (tree)]
    (testing "Clojure requires, through the source paths deps.edn declares"
      (is (= #{"src/app/db.clj" "src/app/util.clj"} (set (links/imports dir "src/app/core.clj")))
          "clojure.string is not in the project, so it is not a link"))
    (testing "Python imports, as modules or as names from a package"
      (is (= #{"ledger/db/session.py" "ledger/fx.py"} (set (links/imports dir "tests/test_db.py"))))
      (is (= #{"ledger/db/session.py"} (set (links/imports dir "ledger/fx.py")))
          "`from ledger.db import session` is the module ledger/db/session.py; a module that does not exist is dropped"))
    (testing "a file that cannot be read, or another language, links to nothing"
      (is (empty? (links/imports dir "nope.clj")))
      (is (empty? (links/imports dir "deps.edn"))))))

(deftest memories-that-name-the-file-or-what-it-imports-are-linked
  (let [dir (tree)
        mems [{:id "k-1" :content "src/app/db.clj opens one connection per call."}
              {:id "k-2" :content "app.core/run is the entry point."}
              {:id "k-3" :content "Nothing to do with these files."}
              {:id "k-4" :content "In app.util keep helpers pure." :pattern_key "cmd-works:x"}
              {:id "k-5" :content "src/app/core.clj was split in May."}]]
    (is (= ["k-5" "k-2" "k-1"]
           (mapv :id (links/linked mems dir "src/app/core.clj" {:depth 1 :skip-pattern-prefixes ["cmd-works:"]})))
        "the file's own memories first (by path, then by namespace), then the imports'; skipped patterns are left out")
    (is (= ["k-5" "k-2"] (mapv :id (links/linked mems dir "src/app/core.clj" {:depth 0})))
        "depth 0 is the file alone")
    (is (= ["k-1"] (mapv :id (links/linked mems dir "src/app/db.clj" {:depth 1}))))
    (testing "a namespace named as part of a longer one is not a mention"
      (is (empty? (links/linked [{:id "k-9" :content "app.dbx is unrelated"}] dir "src/app/db.clj" {:depth 0}))))))

(def ^:private gate-on (atom true))

(deftest the-files-a-call-read-come-from-every-way-of-reading-one
  (let [dir (tree)
        p {:path-args ["path"] :shell-readers ["cat" "head" "sed"] :eval-readers ["cat" "slurp"]}
        reads #(links/read-paths dir % p)]
    (is (= ["src/app/core.clj"] (reads {:name "read_file" :args {:path "./src/app/core.clj"}})))
    (is (empty? (reads {:name "read_file" :args {:path "missing.clj"}})) "only files that exist")
    (testing "a shell command's reader arguments, across a chain and after a cd"
      (is (= ["ledger/fx.py" "tests/test_db.py" "src/app/db.clj" "ledger/db/session.py"]
             (reads {:name "shell"
                     :args {:command "cat ledger/fx.py; echo ---; head -n 5 tests/test_db.py && sed -n '1,9p' src/app/db.clj | cat; cd ledger && cat db/session.py"}})))
      (is (empty? (reads {:name "shell" :args {:command "python3 tests/test_db.py; ls src"}}))
          "running or listing a file is not reading it"))
    (testing "a cd to an absolute path"
      ;; Run da3ee90b: `cd /abs && ...` threw out of the dispatch cell —
      ;; (io/file root base "/abs") — and killed every worker that ran one.
      (is (= ["ledger/fx.py"] (reads {:name "shell" :args {:command (str "cd " dir "/ledger && cat fx.py")}}))
          "inside the root is followed")
      (is (empty? (reads {:name "shell" :args {:command "cd /tmp && cat ledger/fx.py"}}))
          "outside the root reads nothing of the project's")
      (is (= ["ledger/fx.py"] (reads {:name "shell" :args {:command (str "cd /tmp; cd " dir " && cat ledger/fx.py")}}))
          "and coming back is followed too")
      (is (empty? (reads {:name "shell" :args {:command "cd .. && cat ledger/fx.py"}}))
          "a relative cd that leaves the root leaves it"))
    (testing "code-mode reads by a literal path"
      (is (= ["src/app/core.clj" "ledger/fx.py"]
             (reads {:name "eval" :args {:code "(do (cat \"src/app/core.clj\") (slurp \"ledger/fx.py\") (cat x))"}}))))))

(defn- dispatch* [ctx branch parsed result]
  (with-redefs [samizdat.agent.loop/tool-step
                (fn [_ctx b _turn _parsed] {:branch b :result result :tool (:name parsed)})
                samizdat.agent.gates/threshold
                (let [real samizdat.agent.gates/threshold]
                  (fn [k & more]
                    (if (= k :memory-links) (assoc (real k) :enabled? @gate-on) (apply real k more))))]
    ((:handler (cell/get-cell! :tool/dispatch))
     ctx {:branch branch :turn 3 :parsed parsed})))

(defn- dispatch [ctx branch path result]
  (dispatch* ctx branch {:name "read_file" :args {:path path}} result))

(deftest a-link-that-fails-does-not-take-the-turn-down
  ;; The annotation is extra. Run da3ee90b lost every worker to it.
  (cells/load-cells!)
  (let [dir (tree)
        conn (db/open! ":memory:")
        ok {:result "1 (ns app.core ...)" :category :neutral}
        out (with-redefs [links/read-paths (fn [& _] (throw (IllegalArgumentException. "/tmp is not a relative path")))]
              (dispatch {:root dir :conn conn} {:id "B1" :messages []} "src/app/core.clj" ok))]
    (is (= "1 (ns app.core ...)" (get-in out [:result :result])))))

(deftest a-read-carries-the-memories-linked-to-the-file-once-per-branch
  (cells/load-cells!)
  (let [dir (tree)
        conn (db/open! ":memory:")
        long (str "src/app/db.clj keeps ONE connection for the whole process; " (apply str (repeat 500 "x")))
        _ (knowledge/remember! conn {:content long :kind "semantic"})
        _ (knowledge/remember! conn {:content "Unrelated: the README is stale." :kind "semantic"})
        ctx {:root dir :conn conn}
        ok {:result "1 (ns app.core ...)" :category :neutral}
        once (dispatch ctx {:id "B1" :messages []} "src/app/core.clj" ok)
        text (str (get-in once [:result :result]))]
    (is (str/includes? text "1 (ns app.core ...)") "the read itself is untouched")
    (is (str/includes? text "src/app/db.clj keeps ONE connection") "the imported file's memory follows it")
    (is (not (str/includes? text "README")) "a memory about neither file does not")
    (is (str/includes? text "…") "a long memory is cut; recall {id} has the rest")
    (testing "the same memory is not shown to the branch twice"
      (let [again (dispatch ctx (:branch once) "src/app/db.clj" ok)]
        (is (= "1 (ns app.core ...)" (str (get-in again [:result :result]))))))
    (testing "a failed read gets nothing"
      (let [failed (dispatch ctx {:id "B2" :messages []} "src/app/core.clj" {:result "No such file" :category :failure})]
        (is (= "No such file" (get-in failed [:result :result])))))
    (testing "and with the gate off, nothing is added"
      (reset! gate-on false)
      (try (is (= ok (:result (dispatch ctx {:id "B3" :messages []} "src/app/core.clj" ok))))
           (finally (reset! gate-on true))))
    (testing "a batch of reads, and a read through shell, count too"
      (let [batched (assoc ok :batched-calls [{:tool "read_file" :args {:path "src/app/util.clj"}}
                                               {:tool "shell" :args {:command "cat src/app/db.clj"}}])
            r (dispatch* ctx {:id "B5" :messages []} {:name "grep" :args {:pattern "x"}} batched)]
        (is (str/includes? (str (get-in r [:result :result])) "keeps ONE connection"))))
    (testing "an absolute path under the root links the same file"
      (let [abs (dispatch ctx {:id "B4" :messages []} (str (.getCanonicalPath (java.io.File. dir)) "/src/app/core.clj") ok)]
        (is (str/includes? (str (get-in abs [:result :result])) "keeps ONE connection"))))))

;;; --- a memory older than its file's last commit (karamazov-oxmb) -------------
;;
;; After operandi's findings ledger: a claim about code holds as of a revision,
;; and one recorded before the code moved is a lead to check, not a fact.

(deftest each-linked-memory-says-which-file-it-is-about
  (let [dir (tree)
        mems [{:id "k-1" :content "src/app/db.clj opens one connection per call."}
              {:id "k-5" :content "src/app/core.clj was split in May."}]]
    (is (= [["k-5" "src/app/core.clj"] ["k-1" "src/app/db.clj"]]
           (mapv (juxt :id :about) (links/linked mems dir "src/app/core.clj" {:depth 1}))))))

(deftest a-memory-is-changed-when-its-file-was-committed-after-it
  (let [t (java.time.Instant/parse "2026-06-01T00:00:00Z")]
    (is (links/changed-since? "2026-05-01T00:00:00.000Z" t))
    (is (not (links/changed-since? "2026-07-01T00:00:00.000Z" t)))
    (is (not (links/changed-since? "2026-05-01T00:00:00.000Z" nil)) "no commit: nothing to say")
    (is (not (links/changed-since? "not a time" t)) "an unreadable time says nothing either")))

(deftest a-file-s-last-commit-comes-from-git
  (let [dir (str (fs/create-temp-dir))
        git (fn [& args] (apply samizdat.engine.proc/run {:timeout-ms 15000} "git" "-C" dir args))]
    (git "init" "-q")
    (fs/spit (fs/path dir "a.clj") "(ns a)")
    (fs/spit (fs/path dir "b.clj") "(ns b)")
    (git "add" "a.clj")
    (git "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-q" "-m" "a")
    (is (instance? java.time.Instant (gitdiff/last-commit-instant dir "a.clj")))
    (is (nil? (gitdiff/last-commit-instant dir "b.clj")) "never committed")
    (is (nil? (gitdiff/last-commit-instant (str (fs/create-temp-dir)) "a.clj")) "not a repository")))

(deftest a-linked-memory-older-than-its-file-s-last-commit-is-marked
  (cells/load-cells!)
  (let [dir (tree)
        conn (db/open! ":memory:")
        _ (knowledge/remember! conn {:content "src/app/db.clj keeps ONE connection." :kind "semantic"})
        _ (knowledge/remember! conn {:content "app.core/run is the entry point." :kind "semantic"})
        later (.plusSeconds (java.time.Instant/now) 3600)
        ok {:result "1 (ns app.core ...)" :category :neutral}]
    (with-redefs [gitdiff/last-commit-instant (fn [_ path] (when (= path "src/app/db.clj") later))]
      (let [text (str (get-in (dispatch {:root dir :conn conn} {:id "B1" :messages []} "src/app/core.clj" ok)
                              [:result :result]))
            line-of (fn [needle] (first (filter #(str/includes? % needle) (str/split-lines text))))]
        (is (str/includes? (line-of "keeps ONE connection") "changed since")
            "db.clj was committed after the memory was written")
        (is (not (str/includes? (line-of "entry point") "changed since"))
            "core.clj has no later commit")))))
