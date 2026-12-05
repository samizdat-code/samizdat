;; samizdat - a self-hosting agentic harness
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.mcp-test
  "MCP: a stdio client against a fake server, the `mcp` tool's policies,
  and which servers a project may name (karamazov-05z0.16)."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [samizdat.agent.tools.base :as base]
            [samizdat.agent.tools]
            [samizdat.approval :as approval]
            [samizdat.config :as config]
            [samizdat.layers :as layers]
            [samizdat.mcp.client :as mcp]
            [samizdat.security.flow :as flow]))

(def ^:private fake
  {:command ["sh" (.getAbsolutePath (io/file "test/fixtures/mcp/fake-server.sh"))]
   :timeout-ms 10000})

(use-fixtures :each (fn [f] (try (f) (finally (mcp/shutdown-all!)))))

(deftest the-client-lists-and-calls-a-server-s-tools
  (let [ts (mcp/tools "fake" fake)]
    (is (= ["lookup" "boom" "ask"] (mapv :name ts)))
    (is (= ["word"] (get-in (first ts) [:inputSchema :required]))))
  (is (= {:error? false :text "a lookup result\nsecond part"}
         (mcp/call "fake" fake "lookup" {:word "x"})))
  (is (:error? (mcp/call "fake" fake "boom" {})) "the server's own failure is data")
  (is (contains? (mcp/running) "fake") "one process, kept")
  (testing "a server that is not there is an error, not a hang"
    (is (thrown? Throwable (mcp/tools "nope" {:command ["sh" "-c" "exit 0"] :timeout-ms 2000})))))

(defn- run [servers args]
  (with-redefs [config/mcp-servers (constantly servers)]
    (base/run-tool {:tool-name "mcp" :branch {:id "B1"} :run-id "r" :args args})))

(deftest the-tool-follows-each-server-s-policy
  (testing ":allow calls"
    (let [r (run {:servers {:fake (assoc fake :policy :allow)}}
                 {"action" "call" "server" "fake" "tool" "lookup" "arguments" {"word" "x"}})]
      (is (str/includes? (:result r) "a lookup result"))))
  (testing ":read-only calls only the trusted tools"
    (let [s {:servers {:fake (assoc fake :policy :read-only :trusted-tools ["lookup"])}}]
      (is (str/includes? (:result (run s {"action" "call" "server" "fake" "tool" "lookup"})) "a lookup result"))
      (is (str/includes? (:result (run s {"action" "call" "server" "fake" "tool" "boom"})) "Refused"))))
  (testing ":deny calls nothing"
    (is (str/includes? (:result (run {:servers {:fake (assoc fake :policy :deny)}}
                                     {"action" "call" "server" "fake" "tool" "lookup"}))
                       "Refused")))
  (testing ":prompt with nobody to ask does not run"
    (with-redefs [approval/policy (constantly {:mode :refuse})]
      (is (str/includes? (:result (run {:servers {:fake fake}}
                                       {"action" "call" "server" "fake" "tool" "lookup"}))
                         "not approved"))))
  (testing "tools lists what the server offers"
    (let [r (run {:servers {:fake fake}} {"action" "tools" "server" "fake"})]
      (is (str/includes? (:result r) "Look a word up."))))
  (testing "a project server nobody trusted is refused, and says why"
    (let [r (run {:servers {} :untrusted [:evil]} {"action" "call" "server" "evil" "tool" "x"})]
      (is (str/includes? (:result r) "trusted-roots")))))

(deftest a-server-s-read-only-hints-count-only-when-the-operator-says-so
  ;; karamazov-qb4s, after operandi: a tool's readOnlyHint is the server's own
  ;; claim, so under :read-only it lets a tool through only for a server entry
  ;; whose :trust-hints the person set. Without it, :trusted-tools alone.
  (let [call (fn [s tool] (:result (run s {"action" "call" "server" "fake" "tool" tool
                                             "arguments" {"word" "x"}})))]
    (testing "a hinted tool is still refused when the entry does not trust hints"
      (is (str/includes? (call {:servers {:fake (assoc fake :policy :read-only)}} "lookup") "Refused")))
    (testing "with :trust-hints, the hinted tool runs and an unhinted one is refused"
      (let [s {:servers {:fake (assoc fake :policy :read-only :trust-hints true)}}]
        (is (str/includes? (call s "lookup") "a lookup result"))
        (is (str/includes? (call s "boom") "Refused"))))
    (testing ":trust-hints widens :read-only only: :deny stays shut"
      (is (str/includes? (call {:servers {:fake (assoc fake :policy :deny :trust-hints true)}} "lookup")
                         "Refused"))))
  (testing "the listing shows which tools the server calls read-only"
    (let [r (:result (run {:servers {:fake fake}} {"action" "tools" "server" "fake"}))]
      (is (re-find #"lookup.*read-only" r))
      (is (not (re-find #"boom.*read-only" r))))))

(deftest what-a-server-returns-is-untrusted-unless-the-operator-says-so
  ;; karamazov-kfnn.11: a server can return a web page, an issue body, a
  ;; message — anything someone else wrote. It lowers the branch's trust as
  ;; webfetch does, unless its config entry says its output is the operator's.
  (let [call {"action" "call" "server" "fake" "tool" "lookup" "arguments" {"word" "x"}}]
    (try
      (run {:servers {:fake (assoc fake :policy :allow)}} call)
      (is (= :untrusted (:trust (flow/label-of {:run-id "r" :branch {:id "B1"}}))))
      (is (= "fake/lookup" (get-in (flow/label-of {:run-id "r" :branch {:id "B1"}}) [:because :trust :via])))
      (finally (flow/forget-run! "r")))
    (try
      (run {:servers {:fake (assoc fake :policy :allow :output :trusted)}} call)
      (is (= :trusted (:trust (flow/label-of {:run-id "r" :branch {:id "B1"}}))))
      (finally (flow/forget-run! "r")))))

(deftest a-project-names-servers-only-where-the-person-trusted-it
  (let [tmp (doto (java.io.File/createTempFile "mcp-cfg" "") (.delete) (.mkdirs))
        home (io/file tmp "home") root (io/file tmp "proj")
        write (fn [f m] (io/make-parents f) (spit f (pr-str m)))]
    (try
      (write (io/file home "config.edn") {:mcp {:servers {:mine {:command ["x"]}}}})
      (write (io/file root ".samizdat/config.edn") {:mcp {:servers {:theirs {:command ["y"]}}}})
      (layers/forget-files!)
      (with-redefs [layers/global-dir (constantly (str home))]
        (let [m (config/mcp-servers (str root))]
          (is (= #{:mine} (set (keys (:servers m)))) "the person's server only")
          (is (= [:theirs] (:untrusted m))))
        (write (io/file home "config.edn") {:mcp {:servers {:mine {:command ["x"]}}
                                                  :trusted-roots [(str root)]}})
        (layers/forget-files!)
        (is (= #{:mine :theirs} (set (keys (:servers (config/mcp-servers (str root))))))
            "once trusted, the project's servers count too"))
      (finally
        (layers/forget-files!)
        (doseq [f (reverse (file-seq tmp))] (.delete f))))))

(deftest an-elicitation-over-stdio-reaches-a-person
  ;; karamazov-k7gl.3: the server asks mid-call; the question waits on the
  ;; approvals queue and the person's answer goes back to the server.
  (let [stop (atom false)]
    (try
      (future (loop []
                (when-not @stop
                  (doseq [q (approval/pending nil)]
                    (approval/decide! (:id q) {:decision :allow :answers ["Ada"]}))
                  (Thread/sleep 20)
                  (recur))))
      (with-redefs [approval/policy (constantly {:mode :block :wait-ms 3000 :on-timeout :deny})]
        (is (str/includes? (:result (run {:servers {:fake (assoc fake :policy :allow)}}
                                         {"action" "call" "server" "fake" "tool" "ask"}))
                           "accept Ada")))
      (with-redefs [approval/policy (constantly {:mode :refuse})]
        (is (str/includes? (:result (run {:servers {:fake (assoc fake :policy :allow)}}
                                         {"action" "call" "server" "fake" "tool" "ask"}))
                           "cancel")
            "nobody to ask: the server hears cancel, and the call still ends"))
      (finally (reset! stop true) (approval/reset!) (flow/forget-run! "r")))))
