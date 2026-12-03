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

(ns samizdat.llm-stream-test
  "A provider reply streamed: the chunks folded back into the completion the
  adapters already parse, and each delta handed on as it arrives."
  (:refer-clojure :exclude [chunk])
  (:require [jolt.time]
            [clojure.core.async :as async]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [ring-chez.adapter :as adapter]
            [ring-chez.sse :as rsse]
            [samizdat.llm.stream :as stream]))

(defn- chunk [delta & [extra]]
  (merge {:id "c1" :model "m" :choices [{:index 0 :delta delta :finish_reason nil}]} extra))

(def ^:private chunks
  [(chunk {:role "assistant" :reasoning_content "think"})
   (chunk {:reasoning_content "ing"})
   (chunk {:content "Hel"})
   (chunk {:content "lo"})
   (chunk {:tool_calls [{:index 0 :id "call_1" :type "function"
                         :function {:name "read_file" :arguments "{\"pa"}}]})
   (chunk {:tool_calls [{:index 0 :function {:arguments "th\":\"a\"}"}}]})
   (merge (chunk {}) {:choices [{:index 0 :delta {} :finish_reason "tool_calls"}]})
   {:id "c1" :model "m" :choices [] :usage {:prompt_tokens 10 :completion_tokens 3 :total_tokens 13}}])

(deftest chunks-fold-into-the-completion
  (let [c (stream/completion (reduce stream/accumulate nil chunks))
        m (get-in c [:choices 0 :message])]
    (is (= "Hello" (:content m)))
    (is (= "thinking" (:reasoning_content m)))
    (is (= "assistant" (:role m)))
    (is (= [{:id "call_1" :type "function"
             :function {:name "read_file" :arguments "{\"path\":\"a\"}"}}]
           (:tool_calls m)))
    (is (= "tool_calls" (get-in c [:choices 0 :finish_reason])))
    (is (= 13 (get-in c [:usage :total_tokens])))
    (is (= "m" (:model c)))))

(deftest tool-call-fragments-from-sloppier-streams-still-merge
  ;; eca's openai_chat merge: an empty id in a later chunk (Qwen/DashScope)
  ;; overwrote the real one, a provider that repeats the whole name on every
  ;; chunk produced read_fileread_file, and a missing index merged parallel
  ;; calls into one unparseable argument string.
  (let [calls (fn [cs] (get-in (stream/completion (reduce stream/accumulate nil cs))
                               [:choices 0 :message :tool_calls]))]
    (is (= [{:id "call_1" :type "function" :function {:name "read_file" :arguments "{\"path\":\"a\"}"}}]
           (calls [(chunk {:tool_calls [{:index 0 :id "call_1" :type "function"
                                         :function {:name "read_file" :arguments "{\"pa"}}]})
                   (chunk {:tool_calls [{:index 0 :id "" :function {:name "read_file" :arguments "th\":\"a\"}"}}]})]))
        "an empty id does not erase the real one, and a repeated name is not doubled")
    (is (= ["a" "b"]
           (map #(get-in % [:function :name])
                (calls [(chunk {:tool_calls [{:id "c1" :type "function" :function {:name "a" :arguments "{}"}}]})
                        (chunk {:tool_calls [{:id "c2" :type "function" :function {:name "b" :arguments "{}"}}]})])))
        "with no index, calls are told apart by id")
    (is (= "{\"x\":1}"
           (get-in (first (calls [(chunk {:tool_calls [{:id "c1" :type "function" :function {:name "a" :arguments "{\"x\""}}]})
                                  (chunk {:tool_calls [{:function {:arguments ":1}"}}]})]))
                   [:function :arguments]))
        "and a fragment with neither continues the last call")))

(deftest a-delta-is-the-text-and-the-reasoning-it-adds
  (is (= {:text "Hel"} (stream/delta (chunk {:content "Hel"}))))
  (is (= {:reasoning "think"} (stream/delta (chunk {:reasoning_content "think"}))))
  (is (= {:reasoning "r"} (stream/delta (chunk {:reasoning "r"}))))
  (is (nil? (stream/delta (chunk {:tool_calls [{:index 0}]})))))

(defn- with-server
  "Run `f` with the port of a server on `handler`. Port 0 lets the OS pick
  and the handle names it: asking for a free port first and binding it after
  left a window another process could take it in."
  [handler f]
  (let [server (adapter/run-server handler {:port 0})]
    (try (f (:port server)) (finally (adapter/stop-server server)))))

(deftest a-streamed-post-hands-on-each-delta-and-returns-the-whole
  (let [seen (atom [])
        handler (fn [_]
                  (let [ch (async/chan 64)]
                    (future
                      (doseq [c chunks]
                        (rsse/send! ch {:data (json/write-str c)})
                        (Thread/sleep 5))
                      (rsse/send! ch {:data "[DONE]"})
                      (async/close! ch))
                    {:status 200 :headers {"Content-Type" "text/event-stream"} :body ch}))]
    (with-server handler
      (fn [port]
        (let [r (stream/post (str "http://127.0.0.1:" port "/v1/chat/completions")
                             {:headers {"Content-Type" "application/json"} :body "{}"
                              :socket-timeout 5000 :conn-timeout 2000}
                             #(swap! seen conj %))]
          (is (= 200 (:status r)))
          (is (= "Hello" (get-in (json/read-str (:body r) :key-fn keyword)
                                 [:choices 0 :message :content])))
          (is (= [{:reasoning "think"} {:reasoning "ing"} {:text "Hel"} {:text "lo"}] @seen)
              "each delta, in order, as it came"))))))

(deftest an-error-status-comes-back-with-its-body
  (with-server (fn [_] {:status 400 :headers {"Content-Type" "application/json"}
                        :body "{\"error\":{\"message\":\"bad request\"}}"})
    (fn [port]
      (let [r (stream/post (str "http://127.0.0.1:" port "/x")
                           {:headers {} :body "{}" :socket-timeout 5000 :conn-timeout 2000}
                           (fn [_] (throw (ex-info "no deltas on an error" {}))))]
        (is (= 400 (:status r)))
        (is (= "{\"error\":{\"message\":\"bad request\"}}" (:body r)))))))

(deftest an-error-frame-mid-stream-is-the-reply
  ;; A stream can end in `data: {"error": {...}}` — GLM sends its business
  ;; codes that way. The frame has no choices, so it folded into nothing and
  ;; the call read as an empty reply, misreported and never classified
  ;; (karamazov-jvdu). The error is what comes back.
  (let [acc (reduce stream/accumulate nil
                    [(chunk {:content "Hel"})
                     {:error {:code "1302" :message "请求过快"}}])]
    (is (= {:error {:code "1302" :message "请求过快"}}
           (select-keys (stream/completion acc) [:error])))))

(deftest an-sse-stream-that-closes-before-done-keeps-its-partial-completion
  (with-server (fn [_]
                 (let [ch (async/chan 2)]
                   (future
                     (rsse/send! ch {:data (json/write-str (chunk {:content "partial answer"}))})
                     (async/close! ch))
                   {:status 200 :headers {"Content-Type" "text/event-stream"} :body ch}))
    (fn [port]
      (try
        (stream/post (str "http://127.0.0.1:" port "/v1/chat/completions")
                     {:headers {} :body "{}" :socket-timeout 5000 :conn-timeout 2000}
                     (fn [_]))
        (is false "a stream without [DONE] is a cut, not a short answer")
        (catch clojure.lang.ExceptionInfo e
          (is (string? (:partial-body (ex-data e))))
          (is (= "partial answer"
                 (get-in (json/read-str (:partial-body (ex-data e)) :key-fn keyword)
                         [:choices 0 :message :content]))))))))

(deftest a-stream-that-stalls-after-it-started-is-cut-at-the-idle-bound
  ;; tb21-paced configure-git-webserver: one DeepSeek stream went quiet after
  ;; it had started and held the turn ten and a half minutes of a fifteen-
  ;; minute task, because the only bounds were a per-read socket timeout sized
  ;; for a whole generation and a total deadline checked between chunks. A
  ;; started stream that sends nothing for :idle-ms is closed, so the read
  ;; fails and the client's retry takes over.
  (with-server (fn [_]
                 (let [ch (async/chan 2)]
                   (future
                     (rsse/send! ch {:data (json/write-str (chunk {:content "partial"}))})
                     (Thread/sleep 20000)
                     (async/close! ch))
                   {:status 200 :headers {"Content-Type" "text/event-stream"} :body ch}))
    (fn [port]
      (let [t0 (System/currentTimeMillis)
            r (try (stream/post (str "http://127.0.0.1:" port "/v1/chat/completions")
                                {:headers {} :body "{}" :socket-timeout 30000 :conn-timeout 2000
                                 :idle-ms 1000}
                                (fn [_]))
                   (catch Throwable e e))
            took (- (System/currentTimeMillis) t0)]
        (is (instance? Throwable r) "a stall is a failure, not an answer")
        (is (< took 8000) (str "cut near the idle bound, not the socket timeout: " took "ms"))))))

(defn- keepalive-server
  "A stream that sends `content` first (or nothing), then only SSE comment
  keep-alives for 20 s: bytes, but no content."
  [content]
  (fn [_]
    (let [ch (async/chan 64)]
      (future
        (when content (rsse/send! ch {:data (json/write-str (chunk {:content content}))}))
        (dotimes [_ 40] (async/>!! ch ": keep-alive\r\n\r\n") (Thread/sleep 500))
        (async/close! ch))
      {:status 200 :headers {"Content-Type" "text/event-stream"} :body ch})))

(deftest keep-alives-are-not-progress
  ;; karamazov-uqmg: music-harmony lost 14 minutes on one call that sent no
  ;; tokens; keep-alives reset the socket read and the idle clock, which counted
  ;; bytes rather than content.
  (testing "after content, keep-alives alone are a stall"
    (with-server (keepalive-server "partial")
      (fn [port]
        (let [t0 (System/currentTimeMillis)
              r (try (stream/post (str "http://127.0.0.1:" port "/v1/chat/completions")
                                  {:headers {} :body "{}" :socket-timeout 30000 :conn-timeout 2000
                                   :idle-ms 1500}
                                  (fn [_]))
                     (catch Throwable e e))
              took (- (System/currentTimeMillis) t0)]
          (is (instance? Throwable r))
          (is (< took 8000) (str "cut near the idle bound: " took "ms"))))))
  (testing "before content, a first-content bound cuts a stream that never starts"
    (with-server (keepalive-server nil)
      (fn [port]
        (let [t0 (System/currentTimeMillis)
              r (try (stream/post (str "http://127.0.0.1:" port "/v1/chat/completions")
                                  {:headers {} :body "{}" :socket-timeout 30000 :conn-timeout 2000
                                   :idle-ms 1500 :first-content-ms 2000}
                                  (fn [_]))
                     (catch Throwable e e))
              took (- (System/currentTimeMillis) t0)]
          (is (instance? Throwable r))
          (is (str/includes? (str (ex-message r)) "no content") (ex-message r))
          (is (< took 8000) (str "cut near the first-content bound: " took "ms")))))))

(deftest a-reply-says-when-its-first-content-came
  (with-server (fn [_]
                 (let [ch (async/chan 64)]
                   (future
                     (Thread/sleep 300)
                     (doseq [c chunks] (rsse/send! ch {:data (json/write-str c)}))
                     (rsse/send! ch {:data "[DONE]"})
                     (async/close! ch))
                   {:status 200 :headers {"Content-Type" "text/event-stream"} :body ch}))
    (fn [port]
      (let [r (stream/post (str "http://127.0.0.1:" port "/v1/chat/completions")
                           {:headers {} :body "{}" :socket-timeout 5000 :conn-timeout 2000}
                           (fn [_]))]
        (is (<= 250 (:first-content-ms r) 3000) (pr-str (:first-content-ms r)))))))

