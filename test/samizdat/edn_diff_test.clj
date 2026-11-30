;; samizdat - a self-hosting agentic harness
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.edn-diff-test
  "A structural diff of two EDN texts: what changed, by path, with the old
  value beside the new — or nil when either side is not data to diff."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [samizdat.edn-diff :as d]))

(deftest the-edits-name-each-path-with-old-and-new
  (let [es (d/edits "{:a 1 :b [1 2 3] :c {:d 1}}" "{:a 2 :b [1 2 3] :c {:d 1 :e 2}}")]
    (is (= #{{:op :replace :path [:a] :old 1 :new 2}
             {:op :add :path [:c :e] :new 2}}
           (set es)))))

(deftest a-removal-carries-what-was-removed
  (is (= [{:op :remove :path [:gone] :old {:x 1}}]
         (d/edits "{:keep 1 :gone {:x 1}}" "{:keep 1}"))))

(deftest a-path-after-an-insert-names-the-element-it-reaches
  ;; editscript's paths address the data as the earlier edits left it, so
  ;; the old value has to be read from there, not from the original.
  (let [es (d/edits "{:v [1 2 3 4]}" "{:v [0 1 3 4]}")]
    (is (some #(= {:op :remove :old 2} (select-keys % [:op :old])) es) (pr-str es))
    (is (not-any? #(and (= :remove (:op %)) (not= 2 (:old %))) es))))

(deftest identical-data-has-no-edits-whatever-the-layout
  (is (= [] (d/edits "{:a 1 :b 2}" ";; a comment\n{:b 2\n :a 1}"))))

(deftest text-that-is-not-one-edn-form-is-not-diffed
  (is (nil? (d/edits "{:a 1" "{:a 1}")) "unreadable")
  (is (nil? (d/edits "(ns x)" "(ns x) (defn y [])")) "code, several forms")
  (is (nil? (d/edits nil "{:a 1}"))))

(deftest reader-tags-do-not-stop-the-diff
  (is (= [{:op :replace :path [:re] :old (tagged-literal 'regex "a") :new (tagged-literal 'regex "b")}]
         (d/edits "{:re #regex \"a\"}" "{:re #regex \"b\"}"))))

(deftest the-rendering-is-one-line-per-edit-and-capped
  (let [text (d/render [{:op :replace :path [:a] :old 1 :new 2}
                        {:op :add :path [:c :e] :new (vec (range 100))}
                        {:op :remove :path [:gone] :old "x"}]
                       {:value-chars 30})]
    (is (= 3 (count (str/split-lines text))))
    (is (str/includes? text "~ [:a] 1 -> 2"))
    (is (str/includes? text "+ [:c :e] [0 1 2"))
    (is (str/includes? text "…") "a long value is cut")
    (is (str/includes? text "- [:gone] \"x\""))))
