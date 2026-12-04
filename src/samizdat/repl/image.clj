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

(ns samizdat.repl.image
  "The PROJECT image: a `jolt nrepl-server` subprocess rooted at the project,
  under the sandbox, that the harness evaluates into over loopback.

  WHY A SUBPROCESS AT ALL, separately from the sandbox. Three bugs share one
  cause — `eval` running in the harness process:

  - Confinement. A run could slurp harness source by relative path, patch it,
    and `(require … :reload)` it into the LIVE image, past the file tools'
    root confinement, the shell policy, and the mutation protocol
    (karamazov-zrq, run a3ba69bb S2).
  - Classpath. Workers on another project complained `eval` could not see
    that project's namespaces, because the harness image's source roots are
    samizdat's.
  - Working directory. `(slurp \"README.md\")` inside `eval` read SAMIZDAT's
    README and answered plausibly, because relative paths resolved against
    the harness's cwd. `samizdat.repl/warn-if-not-cwd!` exists only to shout
    about that, and this is the fix it could not be.

  Moving evaluation into a process whose cwd IS the project root fixes all
  three, and it fixes the last two even with `:sandbox :none` — which is why
  the container case loses nothing that matters.

  THE PROFILE LIVES WHERE THE IMAGE CANNOT WRITE. The image gets its own
  scratch directory rather than all of /tmp, and the profile is written
  somewhere outside every writable path. A confined process that can rewrite
  its own confinement has none the moment anything restarts it."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [ebb.core :as ebb]
            [jolt.fs :as fs]
            [jolt.process :as process]
            ;; registers java.net.(Server)Socket: a built binary has only
            ;; what is required (binary-test)
            [jolt.socket]
            [nrepl.transport :as transport]
            [samizdat.agent.gates :as gates]
            [samizdat.bridge :as bridge]
            [samizdat.cancel :as cancel]
            [samizdat.engine.proc :as proc]
            [samizdat.prompt :as prompt]
            [samizdat.security.confine :as confine]
            [samizdat.security.listen :as listen]
            [samizdat.security.sandbox :as sandbox]
            [samizdat.security.secrets :as secrets]
            [samizdat.util :as util]))

(defn connect-timeout-ms
  "How long to wait for the image's nREPL port to answer. gates.edn
  :image-connect-ms.

  Userspace-tunable, and safe to be: shrinking it cannot buy an escape,
  because an image that fails to start fails the eval and never falls back to
  the harness image."
  []
  (gates/threshold :image-connect-ms))

(defn free-port
  "A port nothing is listening on. Racy by nature — the gap between closing
  this socket and the child binding it is unavoidable without passing an
  inherited fd — but it is the standard answer and a lost race surfaces as a
  clean bind failure rather than a wrong answer."
  []
  (with-open [s (java.net.ServerSocket. 0)]
    (.getLocalPort s)))

(def nrepl-sha
  "The jolt-lang/nrepl the image runs: the SAME one deps.edn pins for the
  harness's own nREPL, so the image carries nrepl.middleware.interruptible-eval
  and a runaway eval can be interrupted rather than the image killed
  (RFC-013). A bare `jolt nrepl-server` answers the interrupt op with
  unknown-op. base-test holds this equal to deps.edn's pin, so the two cannot
  drift."
  "eb33e8b56fb6145d23c6e63f70151b0df7ada41f")

(def nrepl-sdeps
  "The -Sdeps map the image is started with, over the project's deps: nrepl
  and its middleware, the sandbox interpreter used by inference environments,
  and relatum, so `eval` can load a table and run a graph query over it
  without the project declaring a library. Each is pinned at the same sha in
  samizdat's deps.edn, which is what seeds the image's caches (image-test)."
  (pr-str {:deps {'jolt-lang/nrepl {:git/url "https://github.com/jolt-lang/nrepl"
                                    :git/sha nrepl-sha}
                  'yogthos/sci {:git/url "https://github.com/yogthos/sci.git"
                                :git/sha "0784dfcbe81a9469413f6aea7e6c1b9eb12a3cec"}
                  'yogthos/relatum {:git/url "https://github.com/yogthos/relatum"
                                    :git/sha "17bdfc05f8a682484ff4b25be4d1783852a9c393"}}
           :nrepl/middleware ['nrepl.middleware/default-middleware]}))

(defn spawn-argv
  "The argv that starts the image: `jolt -Sdeps <nrepl-sdeps> nrepl-server
  --no-port-file <port>`, wrapped for the backend given `{:profile path :spec spec}`. Pure."
  [backend confinement port]
  ;; --no-port-file: the image runs with the PROJECT as its directory, and a
  ;; .nrepl-port there replaces the operator's own (their editor then connects
  ;; to the agent's image) and is deleted when the image stops. The harness
  ;; knows the port; nothing needs the file.
  (sandbox/wrap backend confinement ["jolt" "-Sdeps" nrepl-sdeps "nrepl-server" "--no-port-file" (str port)]))

(defn- await-port!
  "Block until `port` accepts a connection, `deadline-ms` passes, or `proc`
  has exited — a child that died will not come up, and waiting out the whole
  deadline for it only hides why. True when it came up."
  [port deadline-ms proc]
  (let [end (+ (System/currentTimeMillis) deadline-ms)]
    (loop []
      (cond
        (try (with-open [_ (java.net.Socket. "127.0.0.1" (int port))] true)
             (catch Exception _ false))
        true

        (and proc (not (process/alive? proc)))
        false

        (< (System/currentTimeMillis) end)
        (do (Thread/sleep 100) (recur))))))

(defn- watched-argv
  "`argv` with the child's stdout and stderr sent to `log`. They were pipes
  nobody read (jolt.process's default), so a child that printed enough while
  starting — a cold cache's warnings — could fill one and stall before it
  bound its port (karamazov-69p0). The redirect is made by a shell OUTSIDE the
  sandbox wrapper, so the confinement profile is not touched.

  The same shell ties the image's life to the harness's (karamazov-jikg). A
  harness killed without running `stop!` — SIGKILL, the arena's clock kill —
  left its images up for hours, reparented to init. The harness holds the
  shell's stdin pipe and never writes to it; the kernel closes it however the
  harness dies, and on the watcher's EOF the image and its children are
  killed. Process ids, not a process group: dash turns `set -m` off without a
  tty. bwrap's --die-with-parent covered only Linux, and only while bwrap was
  the direct child. An image that exits on its own still ends the shell with
  its status, which is how `await-port!` sees a child that died."
  [argv log]
  (into ["sh" "-c"
         (str "exec 3<&0; "
              "\"$@\" >>\"$0\" 2>&1 </dev/null 3<&- & c=$!; "
              "{ cat >/dev/null; pkill -TERM -P $c; kill -TERM $c; sleep 2; kill -KILL $c; } "
              "<&3 >/dev/null 2>&1 & w=$!; "
              "exec 3<&-; wait $c; s=$?; pkill -TERM -P $w 2>/dev/null; kill -TERM $w 2>/dev/null; exit $s")
         (str log)]
        argv))

(defn- tail-of-text [text n]
  (->> (str text) str/split-lines (take-last n) (str/join "\n")))

(defn- tail-of [f n]
  (try (tail-of-text (slurp f) n)
       (catch Exception _ "")))

(defn seed-dirs
  "Where each entry of a classpath `entries` (paths) comes from and goes, as
  [relative-dir root-key] pairs: a gitlib's source path names its lib/sha
  directory under `:gitlibs`, a jar its Maven version directory (jar and pom)
  under `:m2`. Entries under neither root are the project's own and skipped.
  Pure."
  [entries {:keys [gitlibs m2]}]
  (let [under (fn [root e]
                (let [r (str (str/replace (str root) #"/+$" "") "/")]
                  (when (and root (str/starts-with? (str e) r))
                    (subs (str e) (count r)))))]
    (vec (distinct
          (keep (fn [e]
                  (if-let [rel (under gitlibs e)]
                    (let [[lib sha] (str/split rel #"/")]
                      (when (and lib sha) [(str lib "/" sha) :gitlibs]))
                    (when-let [rel (under m2 e)]
                      (let [parts (str/split rel #"/")]
                        (when (> (count parts) 1)
                          [(str/join "/" (butlast parts)) :m2])))))
                entries)))))

(defn seed-caches!
  "Copy into the `to` roots each directory of `dirs` (from seed-dirs) that
  the `from` roots hold and `to` lacks, so the image's own confined caches
  start with what the harness already fetched. Copied, not shared: the image
  may write its caches, and the harness loads code from its own
  (karamazov-1gbh). Without this the image fetched every dependency itself,
  which needs git, network and TLS in the project's environment: a task
  container without git (ctb-r12 bun-sourcemap-leak) never got a REPL.
  Returns the relative paths copied."
  [dirs from to]
  (vec (for [[d k] dirs
             :let [src (some-> (get from k) (io/file d))
                   dst (some-> (get to k) (io/file d))]
             :when (and src dst (.isDirectory src) (not (.exists dst)))]
         (do (fs/create-dirs (str (.getParentFile dst)))
             (fs/copy-tree (str src) (str dst))
             d))))

(defn- harness-caches
  "Where the harness's own jolt keeps git and Maven dependencies."
  []
  {:gitlibs (or (not-empty (System/getenv "JOLT_GITLIBS_DIR"))
                (not-empty (System/getenv "GITLIBS"))
                (str (System/getenv "HOME") "/.jolt/gitlibs"))
   :m2 (or (not-empty (System/getenv "JOLT_MAVEN_REPOSITORY"))
           (str (System/getenv "HOME") "/.m2/repository"))})

(defn- image-classpath
  "The image's classpath as the harness's own jolt resolves it, from the
  harness's caches. Run in a scratch directory: it leaves a cache where it
  runs."
  []
  (let [dir (str (fs/create-temp-dir))
        r (proc/run {:dir dir :timeout-ms (:fetch-ms (gates/threshold :image-start))}
                    "jolt" "-Sdeps" nrepl-sdeps "-Spath")]
    (try (fs/delete-tree dir) (catch Throwable _ nil))
    (when (= 0 (:exit r))
      (remove str/blank? (str/split (str/trim (str (:out r))) #":")))))

(defn- fetch-deps!
  "Fetch the image's dependencies into the project's confined caches, under
  the SHELL's confinement (karamazov-1gbh). The image has no network, and
  builds only from what is already there; the harness does not resolve a
  deps.edn the agent writes outside a sandbox either. Logs a failure and
  carries on: the start that follows says what is missing."
  [root backend env]
  (let [{:keys [argv env dir]} (confine/shell-command
                                {:backend backend :root root :env env
                                 :ports (listen/ports)
                                 :command (str "jolt -Sdeps " (util/sh-quote nrepl-sdeps) " -P")})
        r (apply proc/run {:env env :dir dir
                           :timeout-ms (:fetch-ms (gates/threshold :image-start))}
                 argv)]
    (when-not (= 0 (:exit r))
      (log/warn "fetching the project image's dependencies did not finish cleanly"
                (if (:timeout r) "(timed out)" (str "(exit " (:exit r) ")"))
                (tail-of-text (str (:out r) "\n" (:err r))
                              (:image-log-lines (gates/threshold :image-start)))))))

(defn start!
  "Start a project image at `root` and return it, or nil when it could not be
  started.

  `:backend` decides confinement; `:sandbox-spec` is the paths it confines,
  minus the scratch and profile locations, which are made here precisely so
  the image cannot write the file that confines it."
  [{:keys [root backend sandbox-spec]}]
  (let [scratch (str (fs/create-temp-dir))
        ;; A SEPARATE directory from the scratch, and not under any writable
        ;; path: this is the file that says what the image may do.
        profile-dir (str (fs/create-temp-dir))
        profile (str (io/file profile-dir "image.profile"))
        port (free-port)
        ;; Its own jolt caches, not the harness's (karamazov-1gbh): the image
        ;; reads its dependencies from them and writes only its AOT cache.
        cenv (confine/confined-env (System/getenv "HOME") root)
        _ (doseq [d (vals cenv)] (try (fs/create-dirs d) (catch Throwable _ nil)))
        env (merge (secrets/scrub-env (into {} (System/getenv))) cenv
                   ;; route/image-for! initialises jolt.reload over the
                   ;; project's own roots; loading it must not first walk
                   ;; every dependency's (repl.reload).
                   {"JOLT_RELOAD_AUTO_INIT" "false"})
        ;; The deny list classified for bwrap, which hides a directory and a
        ;; file differently and cannot mount over a path that is not there;
        ;; seatbelt reads the plain list and ignores the classification.
        spec (merge sandbox-spec
                    {:project-root root
                     :scratch-paths [scratch (get cenv "JOLT_CACHE_DIR")]
                     :protect (confine/protected root)
                     :hide (confine/hidden root)}
                    (sandbox/deny-read-kinds (:deny-read sandbox-spec)))]
    (try (let [from (harness-caches)
               to {:gitlibs (get cenv "JOLT_GITLIBS_DIR") :m2 (get cenv "JOLT_MAVEN_REPOSITORY")}]
           (when-let [copied (seq (seed-caches! (seed-dirs (image-classpath) from) from to))]
             (log/info "seeded the project image's caches from the harness's:" (str/join ", " copied))))
         (catch Throwable e (log/warn "seeding the project image's caches failed:" (ex-message e))))
    (fetch-deps! root backend env)
    (sandbox/write-profile! backend profile spec)
    (loop [attempt 1 port port]
    (let [argv (watched-argv (spawn-argv backend {:profile profile :spec spec} port)
                            (io/file scratch "image.log"))
          ;; THE CHILD SEES ONLY A SCRUBBED ENVIRONMENT, the same one the shell
          ;; tool's subprocess gets. boundary-test's security map records the
          ;; rule this is obeying: a tool whose reach is :spawns-process "must
          ;; not RECEIVE secrets in the first place — output redaction is not
          ;; enough on its own". eval used to be :in-process for every role and
          ;; so was covered by the redaction wrapper alone; for every role but
          ;; the supervisor it now spawns, and inheriting the harness's
          ;; environment would have handed the model every provider key inside
          ;; a process that can also write files into the project.
          proc (process/process argv {:dir (str root) :env env})]
      (if (await-port! port (connect-timeout-ms) proc)
        (do (log/info "project image up on" port "rooted at" root
                      (if (= :none backend) "(unsandboxed)" (str "under " (name backend))))
            {:proc proc :port port :root (str root) :backend backend
             :profile profile :scratch scratch
             ;; Namespaces already created in this image. See eval-in.
             ;; No shared transport: eval-in connects per call, because a
             ;; shared one crossed concurrent branches' replies and let a
             ;; timed-out eval poison every later one.
             :sessions (atom #{})
             ;; What the eval bridge was last installed with (install-bridge!).
             :bridge (atom nil)
             ;; The installed code-mode helper namespace, for sessions made later.
             :helper-ns (atom nil)})
        (let [exit (when-not (process/alive? proc)
                     (try (.exitValue ^java.lang.Process (:proc proc)) (catch Exception _ nil)))]
          (try (process/destroy-tree proc) (catch Exception _ nil))
          ;; WHY, where it used to say only where the profile was: the
          ;; deadline in force, whether the child had exited and how, and
          ;; what it printed. A start that failed under full-suite load left
          ;; nothing to go on (karamazov-69p0, karamazov-tetz).
          (log/error "project image did not come up on" port
                     (str "(attempt " attempt ", waited up to " (connect-timeout-ms) " ms"
                          (if exit (str ", child exited " exit) ", child still running") ")")
                     "— profile at" profile "\n" (tail-of (io/file scratch "image.log")
                                                         (:image-log-lines (gates/threshold :image-start))))
          ;; Once more on a fresh port: the free-port gap is a real race, and
          ;; a load spike is not a reason to fail the eval.
          (when (< attempt (:attempts (gates/threshold :image-start)))
            (recur (inc attempt) (free-port)))))))))

(defn- reap-timeout-ms
  "How long to wait for a killed image to actually be gone. gates.edn
  :image-reap-ms.

  DESTROYING IS ASYNCHRONOUS. `destroy-tree` signals and returns, and the
  first version of `stop!` returned with it — so the image was still alive the
  instant afterwards, and a long-lived `serve` process would have leaked one
  sandboxed nREPL server per run, each holding a port. Teardown is not done
  until the process is gone. The kill itself is unconditional, so this only
  decides how long to watch before warning."
  []
  (gates/threshold :image-reap-ms))

(defn- reaped?
  "Poll until `proc` is gone or the deadline passes."
  [proc]
  (let [end (+ (System/currentTimeMillis) (reap-timeout-ms))]
    (loop []
      (cond
        (not (try (process/alive? proc) (catch Exception _ false))) true
        (< end (System/currentTimeMillis)) false
        :else (do (Thread/sleep 50) (recur))))))

(defn stop!
  "Tear an image down: close the connection, kill the process TREE, wait for it
  to actually die, drop the profile. Idempotent and never throws — teardown
  runs on paths that are already failing, and a teardown that throws loses the
  original error."
  [{:keys [proc profile scratch] :as image}]
  (when image
    ;; The process first. Connections are per-eval and owned by their caller;
    ;; killing the image EOFs any that are still open, including one an
    ;; abandoned timeout future is blocked on.
    (try (some-> proc process/destroy-tree) (catch Exception _ nil))
    (when (and proc (not (reaped? proc)))
      ;; Say so rather than leaking quietly. A survivor holds a port and a
      ;; sandbox, and the next run's free-port will simply route around it.
      (log/warn "project image did not die within" (reap-timeout-ms)
                "ms — it may be holding port" (:port image)))
    ;; The profile is the last thing to go: it is evidence while anything is
    ;; still running, and litter afterwards.
    (doseq [d [profile scratch]]
      (try (when d (fs/delete-tree (io/file d))) (catch Exception _ nil))))
  nil)

(defn- collect
  "Drain one nREPL eval exchange into `{:value :out :err}`.

  The value and the `done` status arrive in the SAME message, so a loop that
  returns on `done` before reading the message it saw it in loses the answer
  every time — which is what the first version of this did.

  A nil from recv is not always the end. A closed connection or an elapsed
  receive timeout answers nil, and so, on Linux, does one read a poll error
  or an EINTR cut short, with the connection still open. So a nil is read
  again, and only nils that outlast the transport's receive deadline since
  the last message are the image gone (karamazov-xn0h.9: taking the first
  one for that reported a timed-out eval as image-down). Without a deadline
  the read is retried for as long as the caller waits."
  [{:keys [recv-timeout-ms] :as t}]
  (loop [acc {:value nil :out [] :err []}
         quiet-since nil]
    (let [asked (System/currentTimeMillis)
          m (transport/recv t)]
      (if (nil? m)
        (let [since (or quiet-since asked)]
          (when (and recv-timeout-ms (>= (- (System/currentTimeMillis) since) recv-timeout-ms))
            (throw (ex-info "the image stopped answering before the eval finished" {})))
          (Thread/sleep 10)
          (recur acc since))
        (let [acc (cond-> acc
                    (get m "value") (assoc :value (get m "value"))
                    (get m "out") (update :out conj (get m "out"))
                    (get m "err") (update :err conj (get m "err")))]
          (if (some #{"done"} (get m "status"))
            (-> acc
                (update :out #(str/join "" %))
                (update :err #(str/join "" %)))
            (recur acc nil)))))))

(declare eval-in)

(defn- serve-bridge!
  "While eval `eval-id` runs, collect the bridge requests it queues every
  `poll-ms`, answer each with `on-request`, and deliver the answer — on
  connections of their own, since the eval's is parked in recv
  (karamazov-xn0h.7). Returns the function that stops it; stopping takes one
  last look, so a request queued just before the eval ended is not left
  waiting.

  EVERY WAIT IS BOUNDED by `call-ms` (karamazov-xn0h.9). An eval wedged in a
  foreign call leaves the image unable to answer a poll; unbounded, the poll
  never returned, the stop waited on it, and the eval's own deadline could
  never come back — the branch hung for good. A stop after a timed-out eval
  (`last-look?` false) does not wait at all: what that eval queued is moot."
  [im eval-id on-request poll-ms call-ms]
  (let [stop (atom false)
        opts {:recv-timeout-ms call-ms}
        serve-once (fn []
                     (let [r (eval-in im (bridge/take-source eval-id) nil opts)]
                       (doseq [{:keys [id] :as q} (bridge/requests (:value r))]
                         (let [a (try (on-request q)
                                      (catch Throwable e {:error (or (ex-message e) (str e))}))]
                           (eval-in im (bridge/deliver-source id a) nil opts)))))
        worker (future
                 (loop []
                   (when-not @stop
                     (try (serve-once) (catch Throwable e (log/warn "eval bridge:" (ex-message e))))
                     (Thread/sleep poll-ms)
                     (recur))))]
    (fn [last-look?]
      (reset! stop true)
      (if last-look?
        (try (deref worker call-ms nil) (catch Throwable _ nil))
        (future-cancel worker))
      nil)))

(defn install-bridge!
  "Install the eval bridge in the image with `tools` callable from the `tool`
  namespace and each callable cell id in `cells` from its own
  (samizdat.bridge/install-source). Installed again only when that set
  changed since the last install — a cell adopted mid-run reaches the next
  eval. `helpers` is the code-mode helper source (karamazov-6p51.4), or nil;
  an edit to it installs again too. Returns the eval result."
  ([im tools cells config] (install-bridge! im tools cells config nil))
  ([{:keys [bridge sessions] :as im} tools cells config helpers]
   (let [sig [(set tools) (set cells) (hash helpers)]]
     (if (and bridge (= sig @bridge))
       {:ok true}
       (let [r (eval-in im (bridge/install-source tools cells 'tool config helpers
                                                  (some-> sessions deref)))]
         (when (and bridge (:ok r))
           (reset! bridge sig)
           (when-let [h (bridge/helper-ns helpers)]
             (reset! (:helper-ns im (atom nil)) h)))
         r)))))

(defn- ensure-session!
  "Make `ns-sym` exist in the image, once, with clojure.core referred into it.

  BRANCH ISOLATION IS OURS TO KEEP, not nREPL's. jolt's nREPL hands out
  distinct session ids from `clone`, but they share one evaluation namespace —
  measured: a def made under one session was readable from the other. Branches
  are competing approaches and a def one makes after a fork must not appear in
  the other (`repl/fork-session` exists for exactly that), so isolation here is
  a namespace per session, which the eval op's `ns` key does honour."
  [{:keys [transport sessions helper-ns]} ns-sym]
  (when (and ns-sym sessions (not (contains? @sessions ns-sym)))
    (transport/send transport
                    {"op" "eval"
                     "code" (str "(do (create-ns '" ns-sym ")"
                                 " (binding [*ns* (the-ns '" ns-sym ")] (refer-clojure))"
                                 ;; The code-mode helpers, once installed.
                                 " " (bridge/refer-source (some-> helper-ns deref) ns-sym)
                                 " :ok)")})
    (loop [] (when-not (some #{"done"} (get (transport/recv transport) "status")) (recur)))
    (swap! sessions conj ns-sym)))

(defn- clone!
  "A session of our own in the image, so a runaway eval can be interrupted by
  id from another connection. nil if the image does not answer within a few
  seconds, in which case the eval runs without one and a timeout falls back
  to the restart. On its OWN connection with a short receive timeout: the
  eval connection's timeout is the whole eval budget, and a server that never
  answers `clone` would otherwise spend the budget here and look like a
  stuck eval. Sessions are server-global, so an id cloned here is valid on
  the eval connection."
  [{:keys [port]}]
  (let [t (try (transport/connect "127.0.0.1" port {:recv-timeout-secs 3})
               (catch Exception _ nil))]
    (when t
      (try
        (transport/send t {"op" "clone"})
        (loop []
          (let [m (transport/recv t)]
            (cond (nil? m) nil
                  (get m "new-session") (get m "new-session")
                  (some #{"done"} (get m "status")) nil
                  :else (recur))))
        (catch Exception _ nil)
        (finally (try (transport/close t) (catch Exception _ nil)))))))

(defn- interrupt!
  "Ask the image to abort the eval running in session `sid`. jolt's nREPL
  aborts even a tight loop at its next engine tick; an eval blocked in a
  foreign call aborts when that call returns. Best effort, on its own
  connection, because the eval's connection is parked in recv."
  [{:keys [port]} sid]
  (when sid
    (let [t (try (transport/connect "127.0.0.1" port {:recv-timeout-secs 5})
                 (catch Exception _ nil))]
      (when t
        (try
          (transport/send t {"op" "interrupt" "session" sid})
          (loop []
            (let [m (transport/recv t)]
              (when (and m (not (some #{"done"} (get m "status")))) (recur))))
          (catch Exception _ nil)
          (finally (try (transport/close t) (catch Exception _ nil))))))))

(defn- finish [{:keys [value out err]}]
  (if (str/blank? err)
    {:ok true :value value :out out}
    {:ok false :error err :out out}))

(defn eval-in
  "Evaluate `code` in the image, in `session`'s namespace when one is given.
  Same result shape as `samizdat.repl/eval-code` so the caller cannot tell
  which image answered except by asking.

  ONE CONNECTION PER EVAL, and both reasons it has to be are bugs that a
  shared one actually produced:

  - CONCURRENT BRANCHES CROSSED WIRES. The beam runs branches in parallel and
    they share an image, so two `send`/`recv` pairs interleaved on one socket
    and each could drain the other's reply. Competing branches reading each
    other's results is the precise thing branch isolation exists to prevent.
  - A TIMED-OUT EVAL POISONED THE NEXT ONE. `route/eval-for` bounds an eval by
    abandoning the future that is blocked in `recv`; closing the shared socket
    under it freed the fd for reuse, and the abandoned reader then ate the
    replies meant for the new image. Measured: after one timeout, every later
    eval timed out too, and the image never recovered.

  Namespace state lives in the IMAGE, not the connection — isolation is the
  `ns` key, not an nREPL session — so a fresh socket per call costs a loopback
  connect and no semantics.

  WITH `:timeout-ms` (RFC-013) the eval is bounded in two stages. At the
  budget the image is asked to INTERRUPT the eval — its nREPL aborts even a
  tight loop at the next engine tick — and the aborted eval's reply is waited
  for up to `:grace-ms` (gates.edn :image-interrupt-grace-ms): `{:timeout? true :interrupted? true}`,
  image alive, defs intact. Only an eval that does not answer the interrupt
  (blocked in a foreign call) comes back `{:timeout? true :stuck? true}`, and
  that is the one case the caller restarts the image for. The eval connection
  carries a receive timeout so an abandoned reader dies on its own."
  ([im code] (eval-in im code nil))
  ([im code session] (eval-in im code session nil))
  ([{:keys [port] :as im} code session {:keys [timeout-ms grace-ms on-request bridge-eval
                                                poll-ms call-timeout-ms recv-timeout-ms
                                                on-interrupt]}]
   (let [grace-ms (or grace-ms (gates/threshold :image-interrupt-grace-ms))
         ;; `recv-timeout-ms` alone bounds the read without the interrupt
         ;; machinery: the bridge's own polls, which must not outlive an
         ;; image that has stopped answering.
         recv-ms (cond timeout-ms (+ timeout-ms grace-ms 1000)
                       recv-timeout-ms recv-timeout-ms)
         t (try (transport/connect "127.0.0.1" port
                                   (when recv-ms
                                     {:recv-timeout-secs (int (Math/ceil (/ recv-ms 1000.0)))}))
                (catch Exception _ nil))]
     (if-not t
       {:ok false :error-type "image-down"
        :error (prompt/render "image-down" {:detail "the connection was refused"})}
       (try
         (ensure-session! (assoc im :transport t) session)
         (let [sid (when timeout-ms (clone! im))
               ;; How someone else stops this eval: an eval handed back to the
               ;; branch while it runs on can be aborted later (karamazov-6p51.5).
               _ (when (and on-interrupt sid) (on-interrupt #(interrupt! im sid)))
               ;; The bridge is served for exactly as long as this eval runs.
               policy (when on-request (gates/threshold :eval-bridge))
               stop-bridge (when on-request
                             (serve-bridge! im bridge-eval on-request
                                            (or poll-ms (:poll-ms policy))
                                            (or call-timeout-ms (:call-timeout-ms policy))))
               timed-out (volatile! false)]
          (try
           (transport/send t (cond-> {"op" "eval" "code" (str code)}
                               session (assoc "ns" (str session))
                               sid (assoc "session" sid)))
           (if-not timeout-ms
             (finish (collect t))
             (let [{:keys [signal cancel] :as started} (cancel/start! (ebb/via ebb/blk (collect t)))
                   ;; Stage one parks on the reader's signal WITHOUT cancelling
                   ;; it at the deadline: the reader has to stay in recv to
                   ;; collect the reply the interrupt below produces. (A cancel
                   ;; of this fiber's own task still takes the reader down.)
                   r1 (try (ebb/? (ebb/timeout signal timeout-ms ::timeout))
                           (catch Throwable e
                             (when (cancel/control-signal? e) (cancel))
                             (throw e)))]
               (if (not= ::timeout r1)
                 (let [[tag r] r1] (if (= :ok tag) (finish r) (throw r)))
                 (do (vreset! timed-out true)
                     (interrupt! im sid)
                     ;; Stage two: the grace for the aborted eval's reply. Past
                     ;; it the reader is cancelled — nrepl's recv is
                     ;; interruptible from v0.1.2, so the thread comes back
                     ;; within a slice — and the image is the caller's to
                     ;; restart.
                     (let [[tag2 r2] (cancel/await-or-cancel started grace-ms)]
                       (if (= :ok tag2)
                         {:ok false :error-type "timeout" :timeout? true :interrupted? true
                          :error (:err r2) :out (:out r2)}
                         {:ok false :error-type "timeout" :timeout? true :stuck? true}))))))
           (finally (when stop-bridge (stop-bridge (not @timed-out))))))
         (catch Exception e
           {:ok false
            :error (prompt/render "image-down" {:detail (ex-message e)})
            :error-type "image-down"})
         (finally
           (try (transport/close t) (catch Exception _ nil))))))))

(defn fork-ns!
  "Copy `parent`'s defs into a new namespace `child` in the image — the image
  half of repl/fork-session, for a forked branch whose defs live here
  (karamazov-xn0h.4). Copied, not shared, with each var's metadata so a macro
  stays a macro. A parent the image never saw leaves nothing to copy."
  [im parent child]
  (let [r (eval-in im (str "(when-let [p (find-ns '" parent ")]"
                           " (let [c (create-ns '" child ")]"
                           "  (binding [*ns* c] (refer-clojure))"
                           "  (doseq [[s v] (ns-interns p)]"
                           "   (when (bound? v) (intern c (with-meta s (meta v)) @v)))"
                           "  :forked))"))]
    (when (and (:ok r) (= ":forked" (:value r)))
      (some-> (:sessions im) (swap! conj child)))
    r))

(defn alive?
  [{:keys [proc]}]
  (boolean (try (some-> proc process/alive?) (catch Exception _ false))))
