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

(ns samizdat.image-test
  "The sandboxed project image, spawned for real.

  ONE TEST HERE STARTS A PROCESS, on purpose. Everything this round exists to
  do is a property of a running image under a real kernel policy — that the
  cwd is the project, that a write to $HOME is refused, that the shell is not
  reachable — and none of it can be asserted against a string. The pure parts
  are tested as pure parts; the confinement is tested by trying to escape it."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [jolt.fs :as fs]
            [jolt.process :as process]
            [nrepl.transport]
            [samizdat.repl.image :as image]
            [samizdat.repl.route :as route]
            [samizdat.security.confine :as confine]
            [samizdat.security.sandbox :as sandbox]))

;; --- pure -------------------------------------------------------------------

(def ^:private image-cmd ["jolt" "-Sdeps" image/nrepl-sdeps "nrepl-server" "--no-port-file" "7888"])

;; The image is started with these libraries merged over the project's deps,
;; and is seeded from the harness's caches (seed-dirs), so every one has to be
;; pinned at the same sha in samizdat's deps.edn: a library only the image
;; names is not in the cache a task container seeds from.
(deftest the-image-s-libraries-are-pinned-the-same-in-deps-edn
  (let [image-deps (:deps (read-string image/nrepl-sdeps))
        deps (:deps (read-string (slurp "deps.edn")))]
    (is (contains? image-deps 'yogthos/relatum) "relatum is offered to eval")
    (doseq [[lib coord] image-deps]
      (is (= (:git/sha coord) (get-in deps [lib :git/sha]))
          (str lib " is pinned differently in deps.edn")))))

(deftest spawn-argv-wraps-for-the-backend
  ;; The image runs the harness's own nrepl (with interruptible-eval) merged
  ;; over the project's deps, so a runaway eval is interrupted, not killed.
  (is (= image-cmd (image/spawn-argv :none {:profile "/p.sb"} 7888)))
  (is (= (into ["sandbox-exec" "-f" "/p.sb"] image-cmd)
         (image/spawn-argv :seatbelt {:profile "/p.sb"} 7888)))
  (testing "bwrap: the harness's own sh hands the filter to bwrap as fd 3,
            and the image's argv follows the --"
    (let [argv (image/spawn-argv :bwrap {:profile "/p.bpf"
                                         :spec {:project-root "/work/p"}} 7888)]
      (is (= ["sh" "-c" "exec bwrap \"$@\" 3<\"$0\"" "/p.bpf" "--ro-bind" "/" "/"]
             (subvec argv 0 7)))
      (is (= ["--seccomp" "3"] (subvec argv (.indexOf argv "--seccomp")
                                       (+ 2 (.indexOf argv "--seccomp")))))
      (is (= (into ["--"] image-cmd) (subvec argv (- (count argv) 7))))))
  (testing "the image writes no .nrepl-port into the project (karamazov-kfnn):
            the project's root is the operator's, and a port file there
            points their editor at the agent's image, then vanishes with it"
    (is (some #{"--no-port-file"} (image/spawn-argv :none {} 7888)))))

(deftest free-port-is-actually-free
  (let [p (image/free-port)]
    (is (pos? p))
    (is (with-open [s (java.net.ServerSocket. p)] (= p (.getLocalPort s)))
        "free-port handed back a port something was already holding")))

;; --- the running image ------------------------------------------------------

(defn- project!
  "A minimal project tree with one readable asset."
  []
  (let [root (str (fs/create-temp-dir))]
    (spit (str root "/deps.edn") (pr-str {:paths ["src"]}))
    (fs/create-dirs (str root "/resources"))
    (spit (str root "/resources/asset.txt") "asset-ok")
    root))

(deftest a-sandboxed-image-works-on-the-project-and-cannot-leave-it
  ;; The whole bead, end to end. If this passes, karamazov-zrq is closable
  ;; once the routing in round 4 points eval here.
  (let [root (project!)
        home (System/getenv "HOME")
        escape (str home "/SAMIZDAT-IMAGE-TEST-ESCAPE.txt")
        im (image/start! {:root root
                          ;; Whatever :auto resolves to on this host, which is
                          ;; what a run would get.
                          :backend (sandbox/backend-for :auto (System/getProperty "os.name")
                                                        (some? (fs/which "bwrap")))
                          :sandbox-spec {:deny-read [(str home "/.ssh") "/etc"
                                                    (str (fs/cwd))]
                                         ;; The runtime's own directory. /usr/bin
                                         ;; here would allow /usr/bin/env and
                                         ;; friends — see route/sandbox-spec.
                                         :exec-roots (route/runtime-exec-roots)}})]
    (try
      (is (some? im) "the image did not come up at all")
      (when im
        (testing "it evaluates"
          (is (= "3" (:value (image/eval-in im "(+ 1 2)")))))

        (testing "relative paths resolve in the PROJECT, not the harness"
          ;; The bug warn-if-not-cwd! exists to shout about. A harness-rooted
          ;; image answers this with samizdat's own tree.
          (let [r (image/eval-in im "(str (.getCanonicalFile (java.io.File. \".\")))")]
            (is (:ok r))
            (is (str/includes? (str (:value r)) (str (fs/canonicalize root)))
                "the image's cwd is not the project root")))

        (testing "relatum is on the image's classpath, so eval can compute over a graph"
          (is (= "[1 2 3]"
                 (:value (image/eval-in im "(do (require 'relatum.graph)
                                               (:path (relatum.graph/shortest-path
                                                       (relatum.graph/graph [{:src 1 :dst 2} {:src 2 :dst 3}])
                                                       1 3)))")))))

        (testing "the project's own files are readable — this is the point of it"
          (is (= "\"asset-ok\""
                 (:value (image/eval-in im "(clojure.string/trim (slurp \"resources/asset.txt\"))")))))

        ;; The escape battery, under whichever backend the host has. On a
        ;; host with none the image is a plain subprocess and these would
        ;; fail honestly; skipping them there is what lets the test run
        ;; everywhere the split itself is worth testing.
        (when (not= :none (:backend im))
          (testing "but it cannot write outside the project"
            (image/eval-in im (str "(try (spit \"" escape "\" \"x\") (catch Throwable _ nil))"))
            (is (not (.exists (java.io.File. escape)))
                "the image wrote into $HOME"))

          (testing "and it cannot reach a shell"
            (let [r (image/eval-in im "(do (require 'jolt.process)
                                           (try (:out (jolt.process/sh \"echo\" \"X\"))
                                                (catch Throwable e (str \"DENIED \" (.getMessage e)))))")]
              (is (str/includes? (str (:value r)) "DENIED")
                  "the REPL shelled out of the sandbox")))

          ;; Seatbelt only. bwrap shares the host network and seccomp cannot
          ;; tell a loopback connect from any other, so on Linux the image
          ;; CAN connect; the API's token and the nREPL's gate are what make
          ;; that worth nothing there (RFC-003 invariant 18).
          (when (= :seatbelt (:backend im))
          (testing "and it cannot connect to a port on loopback, where the harness listens"
            ;; karamazov-3vu1.1: the harness's HTTP API and nREPL are on
            ;; loopback, and the image used to be allowed outbound there.
            (let [listener (java.net.ServerSocket. 0)]
              (try
                (let [r (image/eval-in im (str "(try (.close (java.net.Socket. \"127.0.0.1\" "
                                               (.getLocalPort listener) ")) :CONNECTED"
                                               " (catch Throwable _ :DENIED))"))]
                  (is (= ":DENIED" (:value r))))
                (finally (.close listener))))))

          (testing "it builds from the project's confined caches, not the harness's (karamazov-1gbh)"
            (let [cenv (confine/confined-env home root)]
              (doseq [k ["JOLT_GITLIBS_DIR" "JOLT_CACHE_DIR" "JOLT_MAVEN_REPOSITORY" "GITLIBS"]]
                (is (= (pr-str (get cenv k))
                       (:value (image/eval-in im (str "(System/getenv \"" k "\")"))))
                    k)))
            (let [planted (str home "/.jolt/SAMIZDAT-IMAGE-TEST-PLANT")]
              (image/eval-in im (str "(try (spit \"" planted "\" \"x\") (catch Throwable _ nil))"))
              (is (not (.exists (java.io.File. planted))) "the image wrote into ~/.jolt")
              (.delete (java.io.File. planted))))

          (testing "and it cannot read the harness's own source"
            ;; The first move of the observed escape.
            (let [r (image/eval-in im "(try (slurp \"src/samizdat/agent/tools/introspect.clj\")
                                            (catch Throwable _ :DENIED))")]
              (is (= ":DENIED" (:value r)))))))
      (finally
        (image/stop! im)
        (.delete (java.io.File. escape))))))

(deftest stopping-an-image-kills-it-and-is-idempotent
  (let [root (project!)
        im (image/start! {:root root
                          ;; Whatever :auto resolves to on this host, which is
                          ;; what a run would get.
                          :backend (sandbox/backend-for :auto (System/getProperty "os.name")
                                                        (some? (fs/which "bwrap")))
                          :sandbox-spec {:deny-read []
                                         :exec-roots (route/runtime-exec-roots)}})]
    (is (some? im))
    (when im
      (is (image/alive? im))
      (image/stop! im)
      (is (not (image/alive? im)) "the image survived its own teardown")
      (testing "the profile does not outlive the image it confined"
        (is (not (.exists (java.io.File. ^String (:profile im))))))
      (testing "stopping twice is not an error"
        (is (nil? (image/stop! im)))))))

(defn- pid-alive? [pid]
  (zero? (:exit (process/sh ["kill" "-0" pid]))))

(defn- await-file [path ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop []
      (let [s (try (str/trim (slurp path)) (catch Exception _ ""))]
        (cond (seq s) s
              (< (System/currentTimeMillis) end) (do (Thread/sleep 50) (recur)))))))

(deftest an-image-goes-when-the-harness-that-started-it-is-killed
  ;; karamazov-jikg: a harness killed without running stop! (SIGKILL, the
  ;; arena's clock kill) left its images up for hours. The harness holds the
  ;; image's stdin; dying closes it, whatever the signal. Here a separate
  ;; process holds that pipe and is SIGKILLed, so nothing in this test runs a
  ;; teardown for it.
  (let [dir (str (fs/create-temp-dir))
        holder (str dir "/holder.pid")
        child (str dir "/child.pid")
        argv (#'image/watched-argv ["sh" "-c" (str "echo $$ >" child "; exec sleep 600")]
                                   (str dir "/image.log"))
        proc (process/process (into ["sh" "-c" (str "sh -c 'echo $$ >" holder "; exec sleep 600' | \"$@\"")
                                     "sh"]
                                    argv))]
    (try
      (let [hp (await-file holder 5000)
            cp (await-file child 5000)]
        (is (and hp cp) "both processes started")
        (when (and hp cp)
          (is (pid-alive? cp))
          (process/sh ["kill" "-9" hp])
          (let [end (+ (System/currentTimeMillis) 5000)]
            (while (and (pid-alive? cp) (< (System/currentTimeMillis) end))
              (Thread/sleep 50)))
          (is (not (pid-alive? cp)) "the image outlived the process holding its stdin")
          (when (pid-alive? cp) (process/sh ["kill" "-9" cp]))))
      (finally
        (try (process/destroy-tree proc) (catch Exception _ nil))
        (fs/delete-tree dir)))))

(deftest stopping-nothing-is-not-an-error
  ;; start! returns nil on failure and callers tear down in a finally, so this
  ;; is the common path on a bad profile — it must not mask the real error.
  (is (nil? (image/stop! nil))))

;; --- one connection per eval ------------------------------------------------

(deftest concurrent-evals-do-not-read-each-others-replies
  ;; The image is shared by every branch and the beam runs branches in
  ;; PARALLEL. With one transport for the image they interleaved: send is
  ;; locked internally but recv is not, and both readers share the transport's
  ;; buffer atom, so a branch could drain the reply meant for another. Two
  ;; competing branches reading each other's results is the exact thing branch
  ;; isolation exists to prevent.
  (let [root (project!)
        im (image/start! {:root root
                          ;; Whatever :auto resolves to on this host, which is
                          ;; what a run would get.
                          :backend (sandbox/backend-for :auto (System/getProperty "os.name")
                                                        (some? (fs/which "bwrap")))
                          :sandbox-spec {:deny-read []
                                         :exec-roots (route/runtime-exec-roots)}})]
    (try
      (is (some? im))
      (when im
        (let [rs (mapv deref
                       (doall (for [i (range 8)]
                                (future [i (:value (image/eval-in im (str "(do (Thread/sleep 40) (* " i " 100))")))]))))]
          (is (every? (fn [[i v]] (= (str (* i 100)) v)) rs)
              (str "a concurrent eval read another's reply: " (pr-str rs)))))
      (finally (image/stop! im)))))

(deftest an-abandoned-eval-does-not-poison-the-next-one
  ;; route/eval-for bounds an eval by abandoning the future blocked in recv.
  ;; With a shared transport, closing the socket under it freed the fd for
  ;; reuse and the abandoned reader ate the NEXT image's replies — measured:
  ;; after one timeout every later eval timed out too and the image never came
  ;; back. Per-eval connections make the abandoned one nobody else's problem.
  (let [root (project!)
        ctx {:root root :role :implementor}]
    (try
      (is (= "3" (:value (route/eval-for ctx "(+ 1 2)" nil 25000))))
      (let [t (route/eval-for ctx "(loop [] (recur))" nil 3000)]
        (is (:timeout? t))
        (is (= "timeout" (:error-type t))))
      (is (= "42" (:value (route/eval-for ctx "(+ 40 2)" nil 25000)))
          "the image never recovered from a timed-out eval")
      (finally (route/release! root)))))

(deftest a-read-that-comes-back-empty-is-tried-again
  ;; On Linux a poll error or an EINTR makes one recv answer nil mid-eval, with
  ;; the connection still open. Taking that nil for a dead image reported a
  ;; timed-out eval as image-down before its budget was up (CI, after
  ;; karamazov-xn0h.13). Only nils that outlast the receive deadline are.
  (let [msgs (atom [nil nil {"out" "hi"} nil {"value" "3" "status" ["done"]}])]
    (with-redefs [nrepl.transport/recv (fn [_] (let [m (first @msgs)] (swap! msgs rest) m))]
      (is (= {:value "3" :out "hi" :err ""}
             (#'image/collect {:recv-timeout-ms 1000})))))
  (testing "a read that stays empty past the deadline is the image gone"
    (with-redefs [nrepl.transport/recv (fn [_] nil)]
      (let [t0 (System/currentTimeMillis)]
        (is (thrown? Exception (#'image/collect {:recv-timeout-ms 300})))
        (is (< (- (System/currentTimeMillis) t0) 5000))))))

(deftest a-child-that-dies-fails-fast-and-is-tried-again
  ;; karamazov-69p0 / tetz: a start that failed waited out the whole connect
  ;; deadline and logged only the profile path. A child that has exited will
  ;; not come up, so the wait ends there, and the start is tried once more on
  ;; a fresh port before the eval fails.
  (let [spawned (atom 0)]
    (with-redefs [image/fetch-deps! (fn [& _] nil)
                  image/spawn-argv (fn [_ _ _] (swap! spawned inc) ["sh" "-c" "echo boom; exit 7"])]
      (let [t0 (System/currentTimeMillis)
            img (image/start! {:root (System/getProperty "java.io.tmpdir") :backend :none
                               :sandbox-spec {}})]
        (is (nil? img) "no image")
        (is (= 2 @spawned) "tried again on a fresh port")
        (is (< (- (System/currentTimeMillis) t0) 10000)
            "and did not wait out the connect deadline for a child that had died")))))

(deftest the-image-s-deps-are-seeded-from-the-harness-s-caches
  ;; ctb-r12: the confined caches started empty and the image fetched nrepl, sci
  ;; and its Maven deps itself, which a task container without git (bun) or TLS
  ;; (react) cannot.
  (let [from {:gitlibs (str (fs/create-temp-dir)) :m2 (str (fs/create-temp-dir))}
        to {:gitlibs (str (fs/create-temp-dir)) :m2 (str (fs/create-temp-dir))}
        g (fn [& p] (str/join "/" (cons (:gitlibs from) p)))
        m (fn [& p] (str/join "/" (cons (:m2 from) p)))
        cp [(str "./src")
            (g "https___github.com_x_a" "aaa" "src")
            (g "https___github.com_x_a" "aaa" "resources")
            (m "org" "x" "c" "1.0" "c-1.0.jar")]
        dirs (image/seed-dirs cp from)]
    (is (= [["https___github.com_x_a/aaa" :gitlibs] ["org/x/c/1.0" :m2]] dirs)
        "one entry per lib directory; the project's own path is skipped")
    (fs/create-dirs (g "https___github.com_x_a" "aaa" "src"))
    (spit (g "https___github.com_x_a" "aaa" "src" "a.clj") "(ns a)")
    (fs/create-dirs (m "org" "x" "c" "1.0"))
    (spit (m "org" "x" "c" "1.0" "c-1.0.pom") "<project/>")
    (is (= ["https___github.com_x_a/aaa" "org/x/c/1.0"] (image/seed-caches! dirs from to)))
    (is (.exists (io/file (:gitlibs to) "https___github.com_x_a/aaa/src/a.clj")))
    (is (.exists (io/file (:m2 to) "org/x/c/1.0/c-1.0.pom")) "the pom comes with the jar's directory")
    (is (empty? (image/seed-caches! dirs from to)) "what is already there is left alone")
    (is (empty? (image/seed-caches! dirs (assoc from :m2 nil) {:gitlibs nil :m2 nil}))
        "no roots, nothing to do")))
