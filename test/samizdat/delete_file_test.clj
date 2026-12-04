;; samizdat - a self-hosting agentic harness
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.delete-file-test
  "delete_file (karamazov-ruj7): a run may delete what can be had back — a
  file the run's starting baseline holds, or one the run itself created —
  and nothing else. Code mode's `rm` goes through it, so an unattended run
  can clean up after itself without `rm` on the shell's allow list."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [jolt.fs :as fs]
            [jolt.process :as process]
            [samizdat.agent.files :as files]
            [samizdat.agent.gitdiff :as gitdiff]
            [samizdat.agent.tools :as tools]))

(defn- git! [dir & args]
  (apply process/sh "git" "-C" dir "-c" "user.name=t" "-c" "user.email=t@example.invalid" args))

(defn- repo
  "A git project with a committed file, an untracked one and an ignored one,
  and the baseline a run would take at its start."
  []
  (let [dir (str (fs/canonicalize (fs/create-temp-dir)))]
    (git! dir "init" "-q")
    (fs/spit (fs/path dir ".gitignore") "build/\n")
    (fs/spit (fs/path dir "kept.txt") "committed")
    (git! dir "add" "-A")
    (git! dir "commit" "-qm" "init")
    (fs/spit (fs/path dir "loose.txt") "untracked before the run")
    (fs/create-dirs (fs/path dir "build"))
    (fs/spit (fs/path dir "build/out.bin") "ignored before the run")
    (fs/create-dirs (fs/path dir ".samizdat"))
    (fs/spit (fs/path dir ".samizdat/config.edn") "{}")
    {:dir dir :baseline (gitdiff/baseline dir)}))

(defn- delete [{:keys [dir baseline]} path]
  (files/delete-file {:root dir :git-baseline baseline :branch {:id "B1"} :args {:path path}}))

(defn- gone? [dir path] (not (fs/exists? (fs/path dir path))))

(deftest a-file-the-baseline-holds-can-be-deleted-and-says-how-to-restore-it
  (let [{:keys [dir baseline] :as r} (repo)]
    (testing "committed"
      (let [out (delete r "kept.txt")]
        (is (= :success (:category out)))
        (is (gone? dir "kept.txt"))
        (is (str/includes? (:result out) (subs baseline 0 8)) "the restore names the baseline")))
    (testing "untracked when the run started: the baseline took it too"
      (is (= :success (:category (delete r "loose.txt"))))
      (is (gone? dir "loose.txt")))))

(deftest a-file-the-run-created-can-be-deleted
  (let [{:keys [dir] :as r} (repo)]
    (fs/spit (fs/path dir "scratch_check.py") "print(1)")
    (is (= :success (:category (delete r "scratch_check.py"))))
    (is (gone? dir "scratch_check.py"))))

(deftest what-cannot-be-had-back-is-refused-and-left-alone
  (let [{:keys [dir] :as r} (repo)]
    (testing "an ignored file that was there before the run is in no baseline"
      (let [out (delete r "build/out.bin")]
        (is (= :mechanics (:category out)))
        (is (not (gone? dir "build/out.bin")))
        (is (str/includes? (:result out) "build/out.bin"))))
    (testing "outside the root"
      (is (= :mechanics (:category (delete r "../elsewhere.txt")))))
    (testing "the harness's own directory"
      (is (= :mechanics (:category (delete r ".samizdat/config.edn"))))
      (is (not (gone? dir ".samizdat/config.edn"))))
    (testing "a path that is not there"
      (is (= :mechanics (:category (delete r "nope.txt")))))))

(deftest outside-git-nothing-can-be-had-back
  (let [dir (str (fs/create-temp-dir))]
    (fs/spit (fs/path dir "a.txt") "x")
    (let [out (delete {:dir dir :baseline nil} "a.txt")]
      (is (= :mechanics (:category out)))
      (is (fs/exists? (fs/path dir "a.txt"))))))

(deftest a-directory-goes-only-when-empty
  (let [{:keys [dir] :as r} (repo)]
    (fs/create-dirs (fs/path dir "tmp/inner"))
    (fs/spit (fs/path dir "tmp/inner/x.txt") "x")
    (is (= :mechanics (:category (delete r "tmp/inner"))) "not empty")
    (is (= :success (:category (delete r "tmp/inner/x.txt"))))
    (is (= :success (:category (delete r "tmp/inner"))))
    (is (gone? dir "tmp/inner"))))

(deftest the-tool-dispatches-and-code-mode-rm-uses-it
  (let [{:keys [dir baseline]} (repo)]
    (fs/spit (fs/path dir "made.txt") "x")
    (is (= :success (:category (tools/run-tool {:root dir :git-baseline baseline :branch {:id "B1"}
                                                :tool-name "delete_file" :args {:path "made.txt"}}))))
    (is (gone? dir "made.txt")))
  (let [helpers (slurp "resources/prompts/code-mode-helpers.clj")]
    (is (str/includes? helpers "\"delete_file\"") "rm deletes through the tool")
    (is (not (re-find #"\(sh \"rm\"" helpers)) "and no longer through the shell, where rm needs a person")))
