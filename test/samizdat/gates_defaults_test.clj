;; samizdat - a self-hosting agentic harness
;; SPDX-License-Identifier: GPL-3.0-or-later

(ns samizdat.gates-defaults-test
  "A project whose gates.edn predates a key gets the shipped template's value
  for it, not nil. A project that edited its copy is offered later templates
  rather than given them (userspace/offers), so its table can lack anything
  a later release added — :turn-teardown and :no-call-recovery among them."
  (:require [clojure.edn :as edn]
            [clojure.test :refer [deftest is testing]]
            [samizdat.agent.gates :as gates]
            [samizdat.userspace :as userspace]))

(defn- shipped [] (edn/read-string (userspace/template :policy "gates")))

(deftest a-key-the-project-table-lacks-comes-from-the-template
  ;; The reload that restores the real table runs OUTSIDE the redefs: inside
  ;; them it would cache the stub for every later test.
  (let [old (dissoc (shipped) :turn-teardown :no-call-recovery)]
    (try
      (with-redefs [gates/load-config (constantly old)]
        (gates/reload-config!)
        (is (= {:grace-ms 5000 :defer-max-ms 600000} (gates/threshold :turn-teardown)))
        (is (vector? (:messages (gates/threshold :no-call-recovery)))))
      (testing "a key the project has is the project's"
        (with-redefs [gates/load-config (constantly (assoc-in old [:turn-teardown :value :grace-ms] 7))]
          (gates/reload-config!)
          (is (= 7 (:grace-ms (gates/threshold :turn-teardown))))))
      (finally (gates/reload-config!)))))
