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

(ns samizdat.store.logsearch
  "The raw turn log, BM25-searchable across runs (karamazov-96i0).

  Distillation decides at run end what a later run will want to know, and a
  guess made then loses what nobody predicted. The journal keeps every turn
  verbatim, so a later run can search it instead of guessing. This is the
  mechanism: an index and a query. Whether recall shows the hits, and how
  many, is gates.edn :log-recall.

  What a turn is indexed as is what the model saw of it — tool name,
  arguments, what it said, the result — and never its reasoning, which
  fetch_turn does not reopen either. turns_fts (v67) is filled lazily: each
  search first indexes every turn past the highest rowid the index holds, so
  a project upgraded with months of turns and a turn written a second ago
  are covered by the same step, and the write path pays nothing."
  (:require [clojure.string :as str]
            [samizdat.llm.message :as message]
            [samizdat.store.db :as db]
            [samizdat.store.knowledge :as knowledge]))

(def ^:private batch 500)

(defn- body
  "What the model said comes before the arguments: a snippet's window opens
  near the matches, and a long command ahead of the conclusion it led to
  spent the window on the command."
  [{:keys [tool_name args assistant_text result]}]
  (str/join " " [(str tool_name)
                 (or (some-> assistant_text message/strip-think-blocks) "")
                 (str args)
                 (str result)]))

(defn catch-up!
  "Index every turn past the highest rowid turns_fts holds; returns how many.
  Under the store's lock throughout, so two searches at once cannot both
  index the same turn."
  [conn]
  (db/with-writer
    (loop [n 0]
      (let [from (or (:m (db/fetch-one conn ["SELECT max(rowid) AS m FROM turns_fts"])) 0)
            rows (db/fetch conn ["SELECT id, tool_name, args, assistant_text, result
                                  FROM turns WHERE id > ? ORDER BY id LIMIT ?" from batch])]
        (if (empty? rows)
          n
          (do (db/atomic conn
                         #(doseq [r rows]
                            (db/execute! conn ["INSERT INTO turns_fts (rowid, body) VALUES (?, ?)"
                                               (:id r) (body r)])))
              (recur (+ n (count rows)))))))))

(defn search
  "Turns matching `query`, closest first: {:id :run_id :branch_id :turn
  :tool_name :created_at :snippet}. The snippet is the text around the
  match, `snippet-tokens` long, which is what lets a reader judge a hit
  without opening it. `exclude-run` leaves one run out (the reader's own,
  which fetch_turn already searches). Empty when the query has no usable
  term or the library lacks FTS5 — a search that cannot run finds nothing,
  it does not fail the call that asked."
  [conn {:keys [query exclude-run limit snippet-tokens]
         :or {limit 5 snippet-tokens 24}}]
  (let [q (knowledge/fts-query query)]
    (if (or (str/blank? q) (not (db/fts5-available? conn)))
      []
      (do (catch-up! conn)
          (db/fetch conn
                    (into
                     [(str "SELECT t.id, t.run_id, t.branch_id, t.turn, t.tool_name, t.created_at,
                                  snippet(turns_fts, 0, '', '', '…', ?) AS snippet
                           FROM turns_fts f JOIN turns t ON t.id = f.rowid
                           WHERE turns_fts MATCH ?"
                          (when exclude-run " AND t.run_id <> ?")
                          " ORDER BY bm25(turns_fts) LIMIT ?")
                      (long (min 64 (max 1 snippet-tokens)))
                      q]
                     (concat (when exclude-run [exclude-run]) [(long limit)])))))))
