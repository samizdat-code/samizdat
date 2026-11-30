;; samizdat - a self-hosting agentic harness
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.repl-reload-test
  "Reloading the project image through jolt.reload: what the eval tool's
  `reload` argument asks for, the source the image runs, and what it answers."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest testing is use-fixtures]]
            [samizdat.agent.state :as state]
            [samizdat.agent.tools.base :as base]
            [samizdat.agent.tools.repl]
            [samizdat.fake-reload :as fake]
            [samizdat.repl]
            [samizdat.repl.image]
            [samizdat.repl.reload :as reload]
            [samizdat.repl.route :as route]))

(use-fixtures :each (fn [t]
                      (reset! fake/calls [])
                      (reset! fake/next-result {:unloaded [] :loaded []})
                      (t)))

(defn- run [src] (eval (read-string src)))

(deftest the-reload-argument-names-a-scope
  (is (= :changed (reload/mode true)))
  (is (= :changed (reload/mode "true")))
  (is (= :changed (reload/mode "changed")))
  (is (= :loaded (reload/mode "loaded")))
  (is (= :all (reload/mode "ALL")))
  (is (= "todo\\..*" (reload/mode "todo\\..*")) "anything else is a namespace regex")
  (testing "absent, false, or a regex that does not compile asks for nothing"
    (is (nil? (reload/mode nil)))
    (is (nil? (reload/mode "")))
    (is (nil? (reload/mode false)))
    (is (nil? (reload/mode "no")))
    (is (nil? (reload/mode "(unclosed")))))

(deftest the-reload-source-passes-the-scope-and-never-throws
  (reset! fake/next-result {:unloaded '[a.core b.core] :loaded '[a.core b.core]})
  (is (= {:unloaded '[a.core b.core] :loaded '[a.core b.core]}
         (run (reload/reload-source :changed 'samizdat.fake-reload))))
  (let [[op opts] (last @fake/calls)]
    (is (= :reload op))
    (is (= :changed (:only opts)))
    (is (false? (:throw opts)) "a failed load comes back as data")
    (is (nil? (:log-fn opts)) "nothing printed into the eval's output"))
  (run (reload/reload-source "todo\\..*" 'samizdat.fake-reload))
  (let [only (:only (second (last @fake/calls)))]
    (is (instance? java.util.regex.Pattern only))
    (is (= "todo\\..*" (str only)))))

(deftest a-namespace-that-will-not-load-says-which-and-why
  (reset! fake/next-result {:unloaded '[a.core] :loaded []
                            :failed 'a.core
                            :exception (ex-info "Failed to load a.core"
                                                {} (Exception. "Unable to resolve symbol: frob"))})
  (let [r (run (reload/reload-source :changed 'samizdat.fake-reload))]
    (is (= 'a.core (:failed r)))
    (is (str/includes? (:error r) "Failed to load a.core"))
    (is (str/includes? (:error r) "Unable to resolve symbol: frob") "the cause too")
    (is (not (contains? r :exception)) "no Throwable crosses the wire")))

(deftest init-watches-only-the-dirs-that-exist
  (let [real (str (System/getProperty "user.dir") "/src")
        r (run (reload/init-source [real "/no/such/dir"] 'samizdat.fake-reload))]
    (is (= {:dirs [real]} r))
    (is (= [:init {:dirs [real] :output :quiet}] (last @fake/calls)))))

(deftest a-jolt-without-the-namespace-is-told-so
  (is (= {:unavailable true} (run (reload/reload-source :changed 'samizdat.no-such-reloader))))
  (is (= {:unavailable true} (run (reload/init-source ["src"] 'samizdat.no-such-reloader)))))

(deftest the-answer-reads-back-as-data
  (is (= {:unloaded '[a] :loaded '[a]}
         (reload/outcome {:ok true :value "{:unloaded [a], :loaded [a]}"})))
  (is (= {:error "boom"} (reload/outcome {:ok false :error "boom"})))
  (is (contains? (reload/outcome {:ok true :value "nil"}) :error)))

;; --- the eval tool's `reload` ------------------------------------------------

(defn- eval-tool
  "Run the eval tool with `args` in `image`, the route answering a reload
  with `answer` and any other code with its text. Returns [result codes-run]."
  [image args answer]
  (let [ran (atom [])]
    (with-redefs [route/eval-for (fn [_ code _ _]
                                   (swap! ran conj code)
                                   (if (str/includes? code "jolt.reload")
                                     {:ok true :value (pr-str answer)}
                                     {:ok true :value (str "ran " code)}))]
      [(base/run-tool {:tool-name "eval" :eval-image image :role :implementor
                       :branch (assoc (state/new-branch {:id "B1" :problem "p"})
                                      :role :implementor)
                       :args args})
       @ran])))

(deftest reload-alone-needs-no-code-and-says-what-it-reloaded
  (let [[r ran] (eval-tool :project {:reload true} {:unloaded '[a.core b.core]
                                                    :loaded '[a.core b.core]})]
    (is (= 1 (count ran)))
    (is (str/includes? (first ran) ":only :changed"))
    (is (= :neutral (:category r)) (pr-str r))
    (is (str/includes? (:result r) "Reloaded a.core, b.core"))))

(deftest reload-runs-before-the-code-in-the-same-call
  (let [[r ran] (eval-tool :project {:reload "loaded" :code "(+ 1 2)"}
                           {:unloaded '[a.core] :loaded '[a.core]})]
    (is (= 2 (count ran)))
    (is (str/includes? (first ran) ":only :loaded"))
    (is (= "(+ 1 2)" (second ran)))
    (is (str/includes? (:result r) "Reloaded a.core"))
    (is (str/includes? (:result r) "ran (+ 1 2)"))))

(deftest a-reload-that-fails-names-the-namespace-and-skips-the-code
  (let [[r ran] (eval-tool :project {:reload true :code "(+ 1 2)"}
                           {:unloaded '[a.core] :loaded [] :failed 'a.core
                            :error "Unable to resolve symbol: frob"})]
    (is (= 1 (count ran)) "the code would run against a half-loaded image")
    (is (= :failure (:category r)))
    (is (str/includes? (:result r) "stopped at a.core"))
    (is (str/includes? (:result r) "Unable to resolve symbol: frob"))
    (is (str/includes? (:result r) "Your code was not run"))))

(deftest nothing-changed-says-how-to-reload-anyway
  (let [[r _] (eval-tool :project {:reload true} {:unloaded [] :loaded []})]
    (is (= :neutral (:category r)))
    (is (str/includes? (:result r) "Reloaded nothing"))))

(deftest an-old-jolt-is-told-what-to-do-instead
  (let [[r _] (eval-tool :project {:reload true :code "(+ 1 2)"} {:unavailable true})]
    (is (str/includes? (:result r) "no jolt.reload"))
    (is (str/includes? (:result r) "ran (+ 1 2)") "the code still runs: nothing was unloaded")))

(deftest a-reload-that-found-the-repl-dead-says-it-was-restarted
  (with-redefs [route/eval-for (fn [_ _ _ _] {:ok true :value (pr-str {:unloaded [] :loaded []})
                                              :restarted :stopped})]
    (let [r (base/run-tool {:tool-name "eval" :eval-image :project :role :implementor
                            :branch (assoc (state/new-branch {:id "B1" :problem "p"}) :role :implementor)
                            :args {:reload true}})]
      (is (str/includes? (:result r) "The REPL had stopped") (:result r)))))

(deftest the-harness-image-does-not-reload
  (let [[r ran] (eval-tool :harness {:reload true :code "(+ 1 2)"} {:unloaded [] :loaded []})]
    (is (empty? ran))
    (is (true? (:policy-refusal? r)) (pr-str r))
    (is (str/includes? (:result r) "live harness image"))))

;; --- the image takes its baseline when it starts ------------------------------

(deftest a-new-project-image-points-jolt-reload-at-the-projects-roots
  (let [evals (atom [])
        root "/tmp/samizdat-reload-root"]
    (with-redefs [samizdat.repl.image/start! (fn [_] {:id 1})
                  samizdat.repl.image/eval-in (fn [_ code & _] (swap! evals conj code) {:ok true :value "nil"})
                  samizdat.repl/declared-roots (fn [_] [(str root "/src") (str root "/test")])]
      (try
        (route/release! root)
        (route/image-for! root :none)
        (let [init (some #(when (str/includes? % "jolt.reload") %) @evals)]
          (is (some? init) "jolt.reload was initialised")
          (is (str/includes? init (pr-str [(str root "/src") (str root "/test")]))
              "over the project's own declared roots, not every dependency's"))
        (finally (route/release! root))))))
