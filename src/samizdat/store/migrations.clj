;; samizdat - a claim-first verification harness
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

(ns samizdat.store.migrations
  "Schema as numbered, idempotent migrations against PRAGMA user_version.

  Every migration is a VECTOR OF SINGLE STATEMENTS, never one multi-statement
  string. db.sqlite/query calls sqlite3_prepare_v2 with a null tail pointer, so
  a string holding several statements executes only the first and reports no
  error at all. migrations-test asserts the statement count of each migration
  against the objects it should have created, so that failure mode cannot
  return quietly.

  Add a migration by appending to `migrations`; never edit one that shipped.
  Each carries a comment saying what it is for, which is the reason dirge's
  schema is still legible eleven migrations in.")

(def ^:private v1
  ;; The run journal. Everything the loop learns is appended here as it
  ;; happens, not assembled at the end, so a crashed run stays inspectable and
  ;; the read API can serve a live run and a finished one with the same query.
  ["CREATE TABLE IF NOT EXISTS runs (
      id            TEXT PRIMARY KEY,
      problem       TEXT NOT NULL,
      status        TEXT NOT NULL DEFAULT 'running',
      provider      TEXT NOT NULL DEFAULT '',
      model         TEXT NOT NULL DEFAULT '',
      max_turns     INTEGER NOT NULL DEFAULT 0,
      beam_width    INTEGER NOT NULL DEFAULT 0,
      prompt_digest TEXT NOT NULL DEFAULT '',
      final_answer  TEXT,
      started_at    TEXT NOT NULL,
      ended_at      TEXT
    )"

   ;; A branch is an entity with a durable id rather than a value threaded
   ;; through the loop, because an intervention has to be able to name one.
   "CREATE TABLE IF NOT EXISTS branches (
      id              TEXT NOT NULL,
      run_id          TEXT NOT NULL REFERENCES runs(id),
      parent_id       TEXT,
      status          TEXT NOT NULL DEFAULT 'active',
      inactive_reason TEXT,
      thesis          TEXT,
      created_at_turn INTEGER NOT NULL DEFAULT 0,
      PRIMARY KEY (run_id, id)
    )"

   "CREATE TABLE IF NOT EXISTS turns (
      id         INTEGER PRIMARY KEY AUTOINCREMENT,
      run_id     TEXT NOT NULL REFERENCES runs(id),
      branch_id  TEXT NOT NULL,
      turn       INTEGER NOT NULL,
      tool_name  TEXT NOT NULL DEFAULT '',
      args       TEXT NOT NULL DEFAULT '',
      result     TEXT NOT NULL DEFAULT '',
      category   TEXT,
      parse_error   TEXT,
      auto_repaired INTEGER NOT NULL DEFAULT 0,
      created_at TEXT NOT NULL
    )"

   "CREATE INDEX IF NOT EXISTS idx_turns_run ON turns(run_id, branch_id, turn)"

   ;; claim_status is the confirmed / refuted / ambiguous / existential split.
   ;; The existential bucket is why this column exists: a SAT verdict over free
   ;; variables says a solution exists and does not hand you one, and the
   ;; done gate refuses to let it substantiate a concrete answer.
   "CREATE TABLE IF NOT EXISTS artifacts (
      id           INTEGER PRIMARY KEY AUTOINCREMENT,
      run_id       TEXT NOT NULL REFERENCES runs(id),
      branch_id    TEXT NOT NULL,
      turn         INTEGER NOT NULL,
      kind         TEXT NOT NULL,
      claim        TEXT NOT NULL,
      code         TEXT NOT NULL DEFAULT '',
      verdict      TEXT,
      witness      TEXT,
      claim_status TEXT NOT NULL,
      tier         TEXT NOT NULL DEFAULT 'fast',
      created_at   TEXT NOT NULL
    )"

   "CREATE INDEX IF NOT EXISTS idx_artifacts_run ON artifacts(run_id, branch_id)"

   ;; The cross-branch failure log. In the TypeScript harness this is a vector
   ;; re-rendered into every branch's context each turn, so it grows without
   ;; bound; backed by FTS5 it becomes a query for the failures most like what
   ;; this branch is about to try.
   "CREATE TABLE IF NOT EXISTS failures (
      id         INTEGER PRIMARY KEY AUTOINCREMENT,
      run_id     TEXT NOT NULL REFERENCES runs(id),
      branch_id  TEXT NOT NULL,
      turn       INTEGER NOT NULL,
      tool_name  TEXT NOT NULL DEFAULT '',
      claim      TEXT NOT NULL DEFAULT '',
      reason     TEXT NOT NULL DEFAULT '',
      created_at TEXT NOT NULL
    )"

   ;; Standalone FTS5, not external-content: the indexed text is a projection
   ;; (claim plus reason), and external-content deletes require the exact
   ;; indexed values back, which a projection cannot promise. Sync is
   ;; app-managed in store.failures, no triggers.
   "CREATE VIRTUAL TABLE IF NOT EXISTS failures_fts USING fts5(claim, reason)"

   ;; Decision observability: a gate firing records what it expected to happen
   ;; next, and a later turn settles that prediction from the journal with no
   ;; LLM in the path. A gate whose predictions never settle is not steering.
   "CREATE TABLE IF NOT EXISTS gate_firings (
      id          INTEGER PRIMARY KEY AUTOINCREMENT,
      run_id      TEXT NOT NULL REFERENCES runs(id),
      branch_id   TEXT NOT NULL,
      turn        INTEGER NOT NULL,
      gate        TEXT NOT NULL,
      priority    INTEGER NOT NULL DEFAULT 0,
      message     TEXT NOT NULL DEFAULT '',
      prediction  TEXT NOT NULL DEFAULT '',
      window      INTEGER NOT NULL DEFAULT 0,
      outcome     TEXT,
      settled_at_turn INTEGER,
      created_at  TEXT NOT NULL
    )"

   "CREATE INDEX IF NOT EXISTS idx_gate_firings_run ON gate_firings(run_id, gate)"

   ;; Human directives. Applied at the next branch boundary, never mid-turn:
   ;; a branch inside a provider call or a Lean tactic is not in a state anyone
   ;; should mutate. status carries pending / applied / rejected so a UI can
   ;; show the difference honestly instead of pretending a click took effect.
   "CREATE TABLE IF NOT EXISTS interventions (
      id          INTEGER PRIMARY KEY AUTOINCREMENT,
      run_id      TEXT NOT NULL REFERENCES runs(id),
      branch_id   TEXT,
      kind        TEXT NOT NULL,
      payload     TEXT NOT NULL DEFAULT '',
      issued_by   TEXT NOT NULL DEFAULT 'human',
      status      TEXT NOT NULL DEFAULT 'pending',
      disposition TEXT,
      created_at  TEXT NOT NULL,
      applied_at_turn INTEGER
    )"

   "CREATE INDEX IF NOT EXISTS idx_interventions_pending
      ON interventions(run_id, status)"

   ;; The event cursor the tail endpoint reads. One row per appended event, so
   ;; GET /v1/runs/:id/journal?since=N is a single indexed range scan and the
   ;; UI needs no cooperation from the loop.
   "CREATE TABLE IF NOT EXISTS events (
      id         INTEGER PRIMARY KEY AUTOINCREMENT,
      run_id     TEXT NOT NULL REFERENCES runs(id),
      branch_id  TEXT,
      turn       INTEGER,
      kind       TEXT NOT NULL,
      data       TEXT NOT NULL DEFAULT '',
      created_at TEXT NOT NULL
    )"

   "CREATE INDEX IF NOT EXISTS idx_events_cursor ON events(run_id, id)"])

(def ^:private v3
  ;; The run-scoped shared confirmed-artifact log, twin of the failure log.
  ;; Branches already share what was disproven; this shares what an engine
  ;; CONFIRMED, with provenance (branch, engine, tier) inline. Only
  ;; engine-confirmed artifacts enter — never self-reports, which is the
  ;; difference from UCLA's harness. Off by default because shared lemmas can
  ;; cost beam diversity; sweep-widths runs it both ways to find out.
  ["CREATE TABLE IF NOT EXISTS shared_artifacts (
      id         INTEGER PRIMARY KEY AUTOINCREMENT,
      run_id     TEXT NOT NULL REFERENCES runs(id),
      branch_id  TEXT NOT NULL,
      turn       INTEGER NOT NULL,
      kind       TEXT NOT NULL DEFAULT '',
      tier       TEXT NOT NULL DEFAULT 'fast',
      claim      TEXT NOT NULL DEFAULT '',
      code       TEXT NOT NULL DEFAULT '',
      created_at TEXT NOT NULL
    )"
   ;; Standalone FTS5 like failures_fts: the indexed text is a projection
   ;; (claim alone here), and sync is app-managed in store.artifacts.
   "CREATE VIRTUAL TABLE IF NOT EXISTS shared_artifacts_fts USING fts5(claim)"])

(def ^:private v2
  ;; What the model actually said.
  ;;
  ;; v1 stored the tool call and the result but not the prose around it, so a
  ;; turn that produced no tool call at all recorded only that fact. Nine of
  ;; twenty turns in a Lean run came back "__no_call__" and there was no way to
  ;; ask why, because the one artefact that would answer it was the one thing
  ;; not kept. A harness whose whole thesis is that decisions must be
  ;; inspectable after the fact should not throw away the decision.
  ;;
  ;; Nullable, because the provider-error path has no response to record.
  ["ALTER TABLE turns ADD COLUMN assistant_text TEXT"
   ;; The reasoning block, split out rather than left inline. Reasoning models
   ;; put most of their output here and it dwarfs the answer, so a UI wants to
   ;; fold it and a query that greps the response should not have to wade
   ;; through it. Empty for models that do not emit one.
   "ALTER TABLE turns ADD COLUMN reasoning_text TEXT"])

(def ^:private v4
  ;; What each turn cost.
  ;;
  ;; The adapter parsed usage and client/chat returned it, and the agent loop
  ;; dropped it: nothing outside the bench harness and the raw passthrough API
  ;; ever read it, and turns had no columns to put it in. So the one number a
  ;; harness whose operating rule is "a generation is hours of provider spend"
  ;; most needs was the number it never kept.
  ;;
  ;; Nullable throughout, deliberately. The provider-error path has no response
  ;; and therefore no usage, and a zero there would claim the call was free —
  ;; summing it would under-report the run rather than admit the gap.
  ["ALTER TABLE turns ADD COLUMN prompt_tokens INTEGER"
   "ALTER TABLE turns ADD COLUMN completion_tokens INTEGER"
   "ALTER TABLE turns ADD COLUMN total_tokens INTEGER"
   ;; The prefix-cache split, when the provider reports one. Each branch
   ;; carries its own growing message list, so a beam of five holds five
   ;; diverging prefixes; whether that is cheap is the question these answer.
   "ALTER TABLE turns ADD COLUMN cache_hit_tokens INTEGER"
   "ALTER TABLE turns ADD COLUMN cache_miss_tokens INTEGER"])

(def ^:private v5
  ;; One bit per turn: whether the tool call was declined by harness phase
  ;; policy (vf-b25/vf-eaw). The cull record has to be able to tell a
  ;; declined call — a perfectly well-formed one the harness refused — from a
  ;; malformed fence, or the reason string lies in the permanent record
  ;; (gen-30 B3.2 was culled with exactly that false reason).
  ["ALTER TABLE turns ADD COLUMN policy_refusal INTEGER"])

(def ^:private v6
  ;; The task board. dirge's issues schema with two generalizations: epic_id
  ;; becomes a self-referential parent_id plus a type column (an epic is a
  ;; TYPE of task, so epics nest and the model decides how many levels it
  ;; wants), and session scoping becomes run scoping (run_id NULL = passive
  ;; backlog, set = claimed onto that run's active board). contract and tests
  ;; are what make a task a delegable unit: the spec the work must satisfy
  ;; and the tests that define delivery, per the decomposition design.
  ["CREATE TABLE IF NOT EXISTS tasks (
      id          TEXT PRIMARY KEY,
      title       TEXT NOT NULL,
      body        TEXT NOT NULL DEFAULT '',
      type        TEXT NOT NULL DEFAULT 'task',
      status      TEXT NOT NULL DEFAULT 'open',
      priority    TEXT NOT NULL DEFAULT 'normal',
      parent_id   TEXT REFERENCES tasks(id),
      run_id      TEXT,
      contract    TEXT NOT NULL DEFAULT '',
      tests       TEXT NOT NULL DEFAULT '',
      created_at  TEXT NOT NULL,
      updated_at  TEXT NOT NULL,
      closed_at   TEXT
    )"
   "CREATE INDEX IF NOT EXISTS idx_tasks_status ON tasks(status)"
   "CREATE INDEX IF NOT EXISTS idx_tasks_parent ON tasks(parent_id)"])

(def ^:private v7
  ;; Workflow definitions: the agentic loop as durable, versioned data. Every
  ;; save is a new version — never an UPDATE — so a bad edit is rolled back by
  ;; pointing at the previous row and the whole edit history stays readable.
  ;; Runs journal which (name, version) drove them.
  ["CREATE TABLE IF NOT EXISTS workflows (
      name       TEXT NOT NULL,
      version    INTEGER NOT NULL,
      edn        TEXT NOT NULL,
      created_at TEXT NOT NULL,
      PRIMARY KEY (name, version)
    )"])

(def ^:private v8
  ;; Session permission grants. When a command that would ask is approved by a
  ;; human, the grant persists here scoped to its run and is consulted ahead of
  ;; the base rules on later commands. Human-only writes: nothing the model
  ;; emits reaches this table (the model has no edge into grants — see the
  ;; security model, docs/RFCS/RFC-003-security-model.md). A grant can never override a hard deny.
  ["CREATE TABLE IF NOT EXISTS grants (
      id         INTEGER PRIMARY KEY AUTOINCREMENT,
      run_id     TEXT NOT NULL,
      pattern    TEXT NOT NULL,
      created_at TEXT NOT NULL
    )"
   "CREATE INDEX IF NOT EXISTS idx_grants_run ON grants(run_id)"])

(def ^:private v9
  ;; Long-term knowledge: facts a run commits to durable rows and recalls by
  ;; search later. Unlike turns/artifacts (the run's own record of what it
  ;; did), a knowledge row is a claim extracted as worth keeping — content is
  ;; the searchable text, kind separates notes from other kinds later. Recall
  ;; is a LIKE scan, so content is the index and needs no extra one.
  ;;
  ;; A ROW IS A VERSION OF A BELIEF, NOT THE BELIEF. `restate!` used to
  ;; UPDATE content in place, and you cannot retract what you overwrote: once
  ;; the previous wording was gone nothing could ask what we believed or what
  ;; made us believe it, so a premise that turned out false left no trace and
  ;; everything downstream of it kept standing (karamazov-oov). That is the
  ;; 238-turn run — every re-read CONFIRMED the code was fine, which is
  ;; exactly why it read again.
  ;;
  ;; `lineage_id` is the subject; `current` says which version speaks for it
  ;; now. A FLAG rather than MAX(version), because max-version cannot express
  ;; "retracted with no replacement" and that is the shape a disproven belief
  ;; has — the run needed its premise withdrawn, not edited into another one.
  ;; A lineage with no current row is a retraction.
  ;;
  ;; `cause` is why the row was written. The model can only act on what it
  ;; knows about, so "this is false" is a dead end where "this is false, and
  ;; here is what made us believe it" is a lead. Nullable like
  ;; userspace.rationale: most writes have nothing to say about their origin,
  ;; and inventing text would make the history lie.
  ["CREATE TABLE IF NOT EXISTS knowledge (
      id             TEXT PRIMARY KEY,
      content        TEXT NOT NULL,
      kind           TEXT NOT NULL DEFAULT 'note',
      created_at     TEXT NOT NULL,
      lineage_id     TEXT,
      current        INTEGER NOT NULL DEFAULT 1,
      cause          TEXT,
      supersedes     TEXT,
      retired_at     TEXT,
      retired_reason TEXT
    )"
   "CREATE INDEX IF NOT EXISTS idx_knowledge_lineage ON knowledge(lineage_id)"
   "CREATE INDEX IF NOT EXISTS idx_knowledge_current ON knowledge(current)"])

(def ^:private v10
  ;; Agent mailbox: durable messages between branches working one feature.
  ;; to_branch NULL means broadcast to the whole run. read_at NULL marks the
  ;; message unread — surfacing it in context does not consume it; the inbox
  ;; tool is what stamps read_at. Inbox queries filter on run_id + read_at,
  ;; so the natural index covers them.
  ["CREATE TABLE IF NOT EXISTS messages (
      id          TEXT PRIMARY KEY,
      run_id      TEXT NOT NULL,
      from_branch TEXT NOT NULL,
      to_branch   TEXT,
      body        TEXT NOT NULL,
      created_at  TEXT NOT NULL,
      read_at     TEXT
    )"

   "CREATE INDEX IF NOT EXISTS idx_messages_run ON messages(run_id, read_at)"])

(def ^:private v11
  ;; THE USERSPACE LAYER, per project.
  ;;
  ;; The harness ships a userspace TEMPLATE in resources/ — the cells, the
  ;; manifests, the policy tables, the prompts. A project seeds its own copy
  ;; from that template on first use and then evolves it: every edit the
  ;; supervisor makes is a new version HERE, in this project's database, and
  ;; the shipped files are never written. That is what lets two projects
  ;; running the same harness diverge in how they work, which is the whole
  ;; point of the split — src/ is capability, userspace is the loop that
  ;; assembles capabilities, and the loop belongs to the project.
  ;;
  ;; One table, four kinds ('cell', 'manifest', 'policy', 'prompt'), because
  ;; the lifecycle is identical for all of them: seed from the template, load
  ;; the latest version, append a version on edit, roll back by pointing at an
  ;; older row. Append-only for the same reason the workflows table was — the
  ;; edit history of a system that rewrites itself is the most valuable thing
  ;; in the database.
  ;;
  ;; `body` is TEXT for every kind: Clojure source for a cell, EDN for a
  ;; manifest or a policy table, markdown for a prompt. The kind says how to
  ;; read it; nothing here parses it.
  ["CREATE TABLE IF NOT EXISTS userspace (
      kind       TEXT NOT NULL,
      name       TEXT NOT NULL,
      version    INTEGER NOT NULL,
      body       TEXT NOT NULL,
      created_at TEXT NOT NULL,
      PRIMARY KEY (kind, name, version)
    )"

   ;; Manifests were the one layer that already worked this way. Fold them in
   ;; rather than leaving two mechanisms: the workflows table keeps its rows
   ;; (nothing is dropped, and a rollback to a pre-migration version still
   ;; resolves). store/workflows.clj was a thin shim over this table and has
   ;; since been retired; callers use samizdat.store.userspace directly
   ;; so samizdat.workflow and the manifest tool keep their call sites.
   "INSERT OR IGNORE INTO userspace (kind, name, version, body, created_at)
      SELECT 'manifest', name, version, edn, created_at FROM workflows"

   ;; Reads are always 'the newest version of this name' — the index the
   ;; loader hits on every compile.
   "CREATE INDEX IF NOT EXISTS idx_userspace_latest
      ON userspace(kind, name, version DESC)"])

(def ^:private v12
  ;; WHO holds a task, not just which run.
  ;;
  ;; claim! guarded on `(run_id IS NULL OR run_id = ?)` and set run_id, which
  ;; makes the claim exclusive BETWEEN runs and a no-op WITHIN one. In a team
  ;; workflow the competing agents are branches of a single run — several
  ;; implementors fanned out over one feature — so two workers both claimed the
  ;; same task and both believed they held it. The docstring cited provenance A-4 (two beam
  ;; branches whose reads both saw the unclaimed row) and had fixed the
  ;; read-then-write race while leaving the granularity wrong for exactly the
  ;; case it named.
  ;;
  ;; run_id keeps its meaning — which board a task is on, NULL for the backlog —
  ;; and branch_id says who is working it. Both are needed: the board is shared
  ;; by the run, the work is done by a branch.
  ["ALTER TABLE tasks ADD COLUMN branch_id TEXT"

   ;; Existing claimed rows predate the distinction. Left with branch_id NULL,
   ;; which reads as "on this run's board, nobody holding it" — claimable,
   ;; which is the safe reading: the alternative is a task no branch can ever
   ;; take because it is attributed to a branch that no longer exists.
   "CREATE INDEX IF NOT EXISTS idx_tasks_holder ON tasks(run_id, branch_id)"])

(def ^:private v13
  ;; An index for long-term memory.
  ;;
  ;; `recall` was a LIKE scan and the docstring said so — "content is the whole
  ;; searchable payload, so no extra index" — which is fine at a hundred rows
  ;; and is not a plan. Knowledge is the one table that deliberately OUTLIVES
  ;; every run, so it is the one whose row count only goes up, and a substring
  ;; scan degrades exactly as the memory becomes worth having.
  ;;
  ;; Standalone FTS5 like failures_fts and shared_artifacts_fts: the indexed
  ;; text is a projection, external-content deletes would require the exact
  ;; indexed values back, and sync is app-managed in store.knowledge with no
  ;; triggers. Same shape, same reasons, third time.
  ;;
  ;; Backfilled here rather than lazily, so a project that has been running for
  ;; months does not have a search that silently covers only what it learned
  ;; after the upgrade — the failure mode of a lazy backfill on a recall path
  ;; is a confident empty answer.
  ["CREATE VIRTUAL TABLE IF NOT EXISTS knowledge_fts USING fts5(content)"
   "INSERT INTO knowledge_fts (rowid, content) SELECT rowid, content FROM knowledge"])

(def ^:private v14
  ;; Memory that learns from being used.
  ;;
  ;; A knowledge row was content + kind + a timestamp: everything ever
  ;; remembered, equally, forever. Recall could rank by text relevance (v13)
  ;; but not by whether a memory had ever been WORTH recalling — so the note
  ;; that saved three runs and the note nobody ever read again looked the same,
  ;; and the supervisor reading them had no way to tell which was which.
  ;;
  ;; The axes are dirge's (src/extras/salience.rs), which are in turn the
  ;; converged LangMem/MemoryOS taxonomy:
  ;;
  ;;   salience    — how important, decayed by disuse and reinforced by use
  ;;   confidence  — how likely to be TRUE, which is a different question
  ;;   use_count / last_used_at — being looked up IS the relevance signal
  ;;   success_count / failure_count — did acting on it actually work
  ;;   pinned      — never decayed, never evicted
  ;;
  ;; salience and confidence are separate on purpose: a fact can be important
  ;; but contested, or trivial but certain, and collapsing them loses exactly
  ;; the distinction a supervisor needs when two memories disagree.
  ;;
  ;; run_id records which run formed the memory, so a claim can be traced back
  ;; to the evidence that produced it.
  ["ALTER TABLE knowledge ADD COLUMN salience REAL NOT NULL DEFAULT 0.5"
   "ALTER TABLE knowledge ADD COLUMN confidence REAL NOT NULL DEFAULT 0.6"
   "ALTER TABLE knowledge ADD COLUMN use_count INTEGER NOT NULL DEFAULT 0"
   "ALTER TABLE knowledge ADD COLUMN last_used_at TEXT"
   "ALTER TABLE knowledge ADD COLUMN success_count INTEGER NOT NULL DEFAULT 0"
   "ALTER TABLE knowledge ADD COLUMN failure_count INTEGER NOT NULL DEFAULT 0"
   "ALTER TABLE knowledge ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0"
   "ALTER TABLE knowledge ADD COLUMN run_id TEXT"
   "CREATE INDEX IF NOT EXISTS idx_knowledge_salience ON knowledge(salience DESC)"])

(def ^:private v15
  ;; Corroboration: how many DISTINCT runs have seen this.
  ;;
  ;; A memory could already say how often acting on it worked, and could not
  ;; say how many independent runs produced it in the first place. Those are
  ;; different questions and the second is the one that separates a pattern
  ;; from a bad afternoon: a single run can go wrong for reasons that have
  ;; nothing to do with the loop — a flaky provider, an unlucky task — and a
  ;; supervisor that retunes the harness on one run's evidence is fitting the
  ;; noise.
  ;;
  ;; The mechanic is backpass's (VISION.md, `Evidence is the only currency`):
  ;; a new instruction needs corroboration from at least two distinct
  ;; sessions, one session never counts twice however often it is re-analysed,
  ;; and corroboration accumulates in a ledger across runs rather than
  ;; resetting each time.
  ;;
  ;; `last_run_id` is what makes `distinct` real: a second distillation within
  ;; the same run confirms nothing, and without it a long run would corroborate
  ;; its own findings by repetition.
  ["ALTER TABLE knowledge ADD COLUMN corroborations INTEGER NOT NULL DEFAULT 1"
   "ALTER TABLE knowledge ADD COLUMN last_run_id TEXT"])

(def ^:private v16
  ;; Identity as a COLUMN, which is the whole reason this is a database.
  ;;
  ;; Distillation had to answer `have I written this pattern down before`, and
  ;; answered it by scanning every row of a kind and prefix-matching a marker
  ;; embedded in the content text. That is what backpass has to do — its memory
  ;; is a markdown file, an instruction has no id, so `is this the same gap` is
  ;; a Sorensen-Dice similarity question at a tuned threshold, with a side-car
  ;; JSON ledger keyed by hashed phrasings to hold the count.
  ;;
  ;; None of that is necessary here. A row has a key. Reproducing text-identity
  ;; matching on top of a table with a primary key inherits a constraint we do
  ;; not have, and it is fragile in the way text matching always is: the
  ;; verdict marker embedded the change description, so `beam width 5 -> 2` and
  ;; `beam-width 5→2` were two different levers with two different records.
  ;;
  ;; `pattern_key` is that identity. NULL for an ordinary memory somebody typed
  ;; — those have no pattern, they are just facts — so the index is sparse and
  ;; the column costs nothing on the common row.
  ["ALTER TABLE knowledge ADD COLUMN pattern_key TEXT"
   "CREATE INDEX IF NOT EXISTS idx_knowledge_pattern ON knowledge(pattern_key)"])

(def ^:private v17
  ;; WHOSE COPY IS THIS. A project seeds its own row for every shipped
  ;; template on first read, and that row was authoritative from then on — so
  ;; a harness upgrade could never reach a project again. Live: a project
  ;; seeded gates.edn on its first read, a threshold added afterwards was
  ;; missing from that project's table, and the rule reading it threw rather
  ;; than finding the key absent. Because entries seed lazily at first USE, a
  ;; long-lived project ends up on a sediment of whatever harness version
  ;; happened to touch each one first.
  ;;
  ;; The fix needs to tell `the factory copy, untouched` from `the
  ;; supervisor's own work`, and the version number cannot: `seed!` writes
  ;; version 1, but so does a `save!` of a name that was never seeded. Getting
  ;; that wrong overwrites the supervisor's work with the template, which is
  ;; the one thing userspace exists to prevent — so it is a column, not an
  ;; inference.
  ;;
  ;; Backfilled to 'factory' for a SOLE version-1 row, which is what every
  ;; seeded row looks like today; anything with a version above it is the
  ;; project's own and defaults to 'project'. Agent-authored names have no
  ;; shipped template, so refresh never reaches them either way.
  ["ALTER TABLE userspace ADD COLUMN source TEXT NOT NULL DEFAULT 'project'"
   "UPDATE userspace SET source = 'factory'
     WHERE version = 1
       AND NOT EXISTS (SELECT 1 FROM userspace u2
                        WHERE u2.kind = userspace.kind
                          AND u2.name = userspace.name
                          AND u2.version > 1)"])

(def ^:private v18
  ;; A branch's OWN problem. Sub-workflow branches do not work the run-level
  ;; problem: a decompose unit's branch opens on its unit CONTRACT, a team
  ;; worker on its sub-task. Nothing durable recorded that, so a resume
  ;; rebuilt every branch on the top-level feature text with no role framing —
  ;; re-aiming every worker at the wrong job (karamazov-blt.23). NULL means
  ;; "the run's problem", which is what every branch before this column meant.
  ["ALTER TABLE branches ADD COLUMN problem TEXT"])

(def ^:private v19
  ;; WHY an edit was made, and what it has survived.
  ;;
  ;; Run c2260271: one supervisor landed prompt tuning as v3, and thirteen
  ;; minutes later the next supervisor of the same run reverted it to v2 —
  ;; the history showed bodies and timestamps but never a reason, so a
  ;; successor confronted with an unfamiliar delta had no way to judge it and
  ;; restored what it recognized. Self-tuning without a rationale column is
  ;; self-oscillation (karamazov-c58).
  ;;
  ;; `rationale` is the commit message of self-modification: nullable, because
  ;; seeding and mechanical writes have nothing to say, and inventing text
  ;; would make the history lie. The mutation tools are what demand it.
  ;;
  ;; success/failure counts are the version's STANDING: how many runs ended
  ;; shipped or not while this row was the current version of its name. A
  ;; tuning that has survived green runs has earned something a fresh
  ;; supervisor should weigh before reverting it — the same argument that gave
  ;; knowledge rows outcome columns in v14.
  ["ALTER TABLE userspace ADD COLUMN rationale TEXT"
   "ALTER TABLE userspace ADD COLUMN success_count INTEGER NOT NULL DEFAULT 0"
   "ALTER TABLE userspace ADD COLUMN failure_count INTEGER NOT NULL DEFAULT 0"])

(def ^:private v20
  ;; The run's token budget, so a resume enforces the same bound the run
  ;; started under — max_turns is on the row for exactly that reason. NULL
  ;; is unbounded, which is what every run before this column was
  ;; (karamazov-aqsr.3).
  ["ALTER TABLE runs ADD COLUMN token_budget INTEGER"])

(def ^:private v21
  ;; WHAT A DELEGATED PIECE OWES, addressably (karamazov-ioo.15).
  ;;
  ;; `contract` already held the delegation spec as text, which is right for
  ;; the model — it is pinned into the child's tape and says what to build.
  ;; It is useless to the harness, which has to answer a different question:
  ;; did this piece deliver. That question is `stubs/filled?` over specific
  ;; names in a specific file, and neither was addressable.
  ;;
  ;; `stub_file` and `stubs` (a comma-separated name list) make the contract
  ;; CHECKABLE rather than merely readable. They are how a child's ship gate
  ;; asks whether the functions its parent delegated are implemented, instead
  ;; of trusting that green tests imply it — a test can pass around a hollow
  ;; stub, and a child that DELETED its stub can be greener still.
  ;;
  ;; `attempts` is the count that has to outlive the process. The recursion
  ;; counted attempts in memory, so a resumed run re-litigated every unit from
  ;; zero and "is this making progress" could only be asked of a live branch,
  ;; never of the task. Escalating a piece that keeps failing into a split is
  ;; the design's own fallback, and it needs a number that survives a crash.
  ["ALTER TABLE tasks ADD COLUMN stub_file TEXT NOT NULL DEFAULT ''"
   "ALTER TABLE tasks ADD COLUMN stubs TEXT NOT NULL DEFAULT ''"
   "ALTER TABLE tasks ADD COLUMN attempts INTEGER NOT NULL DEFAULT 0"])

(def ^:private v22
  ;; AGE IN RUNS (karamazov-h27r, measured in karamazov-4ay9).
  ;;
  ;; The salience model decayed a memory by the wall clock: unused for more
  ;; than N days, lose a step. Measured across every campaign db, that window
  ;; never fired — no row was older than it — while 1073 of 1117 rows in the
  ;; ten-run db had sunk to within 0.2 of the floor anyway, because curate!
  ;; read a never-set last_used_at as stale and took a step off every unread
  ;; memory at the end of the run that wrote it. The most-corroborated
  ;; findings in the store ranked below `pwd works`.
  ;;
  ;; A run is an opportunity for a memory to be needed; a day is not. A
  ;; harness idle for a month should not forget, and one that ran ten times
  ;; without needing a memory has evidence about it. `idle_runs` counts the
  ;; run ends a memory existed through without being used — bumped by
  ;; knowledge/age! at distil-session!, reset by touch! and corroborate! —
  ;; and both the recent-use bonus and decay read it instead of the clock.
  ;; Zero for every existing row: nothing has aged until a run ends.
  ["ALTER TABLE knowledge ADD COLUMN idle_runs INTEGER NOT NULL DEFAULT 0"])

(def ^:private v23
  ;; WHICH ROLE A BRANCH RAN AS (karamazov-5ge3).
  ;;
  ;; A branch's role scopes its tool surface and picks its system prompt
  ;; (roles.edn, loop/system-prompt-for), and it lived only on the in-memory
  ;; branch map. Every rebuild from the journal — resume, and now the
  ;; training-data export — rendered every branch as the unrestricted default:
  ;; a resumed supervisor came back holding the implementor's catalogue, and
  ;; an exported supervisor tape opened with "You are a Clojure developer".
  ;; NULL is the unscoped default every branch before this column was.
  ["ALTER TABLE branches ADD COLUMN role TEXT"])

(def ^:private v24
  ;; WHAT A BRANCH OPENED ON (karamazov-kgvg).
  ;;
  ;; A branch's opening messages are initial-messages(problem, suffix, role).
  ;; The problem went on the row in v18 and the role in v23; the SUFFIX — the
  ;; board's owner prompt, a decompose unit's attempt framing, a team worker's
  ;; role prompt, the supervisor's role text — was built by the cell at open
  ;; time and never written down. Every rebuild from the journal opened the
  ;; branch on the run manifest's :prompt instead: a resumed unit lost its
  ;; attempt framing, an exported supervisor tape opened on the supervisor
  ;; system prompt without the supervisor role text.
  ;;
  ;; open-branch! writes the suffix it is handed, and "" when handed none, so
  ;; the row is authoritative: "" is a recorded none. NULL is a row older
  ;; than this column, and only that falls back to the manifest's :prompt —
  ;; which is what every rebuild used before, and what the beam's own
  ;; branches did open on.
  ["ALTER TABLE branches ADD COLUMN prompt_suffix TEXT"])

(def ^:private v25
  ;; WHAT THE SIDE MODELS SPENT (karamazov-2rqb.1).
  ;;
  ;; run-usage summed the turns table, and the turns table holds only the
  ;; committed turn. Everything else the harness asks a model — the reader
  ;; behind read_digest, the critic scoring a beam, the end-of-task reflection,
  ;; the trajectory scorer — spent provider tokens no query could reach, so
  ;; HARNESS_TOKEN_BUDGET bounded one call per turn and nothing else. The
  ;; digest shunt makes it worse the more it works: its whole purpose is to
  ;; move reading onto a second model, and every read it moves left the bill.
  ;;
  ;; A SEPARATE TABLE, not a kind column on turns. `turns` is what resume
  ;; replays a crashed run from and what every progress guard counts over;
  ;; a row in it that is not a turn would have to be filtered out of each of
  ;; those, and the one that got missed would be the bug.
  ;;
  ;; Nullable branch_id and turn: a side call made between turns, or on behalf
  ;; of the run rather than a branch, is still the run's money.
  ["CREATE TABLE IF NOT EXISTS side_calls (
      id                INTEGER PRIMARY KEY,
      run_id            TEXT NOT NULL REFERENCES runs(id),
      branch_id         TEXT,
      turn              INTEGER,
      kind              TEXT NOT NULL,
      role              TEXT,
      model             TEXT,
      prompt_tokens     INTEGER,
      completion_tokens INTEGER,
      total_tokens      INTEGER,
      cache_hit_tokens  INTEGER,
      cache_miss_tokens INTEGER,
      created_at        TEXT NOT NULL
    )"

   "CREATE INDEX IF NOT EXISTS side_calls_run ON side_calls(run_id)"])

(def v26
  "WHAT SUPPORTS A MEMORY, not just how much (karamazov-ei6t.5).

  `corroborations` is a count, so the store can say a memory was seen three
  times and cannot say BY WHAT. For a store whose failure mode is a
  confidently false standing claim (karamazov-ko5b), \"show me the support\" is
  the one diagnostic that was missing: the claim read as authoritative and
  nothing could ask which run and which turn it came from.

  A JSON array of run ids on the row rather than a join table. The set is
  small and bounded by how many runs touch one memory, it is written on the
  same UPDATE that bumps the count, and a memory is never queried BY its
  supports — only shown with them. A table would buy a query nobody makes and
  cost a write nobody wants on the corroboration path.

  Nullable, so every row that predates this reads as \"support not recorded\"
  rather than as \"no support\", which are different facts."
  ["ALTER TABLE knowledge ADD COLUMN supported_by TEXT"])

(def v27
  "THE APPROVED PLAN, as the task's contract (karamazov-vale).

  A task claimed under the plan phase has an implementation plan the critic —
  and, when attended, a human — signed off on before construction. Persisting
  it on the task makes it the contract that construction is judged against and
  that the post-construction diff critic reads, so what was planned and what is
  reviewed cannot drift apart. It also survives a resume: a run that planned,
  crashed, and resumed does not re-plan from nothing.

  Nullable: a trivial task the triage skipped has no plan, and a pre-v27 row
  has none either. Absent is not the same as empty."
  ["ALTER TABLE tasks ADD COLUMN plan TEXT"])

(def v28
  "WHAT KIND of plan a task carries (karamazov-dq1r): \"rfc\" when the plan is a
  full RFC that decomposed into child tasks, otherwise unset for a lightweight
  Goal/Files/Tests plan.

  It is what tells the board an epic was RFC-planned without sniffing the plan
  text — so a decomposed epic's children skip their own RFC, and the
  end-of-phase critic knows to validate the whole diff against the RFC. Nullable
  for the same reason plan is: a skipped or lightweight-planned task has none."
  ["ALTER TABLE tasks ADD COLUMN plan_kind TEXT"])

(def v29
  "A CRASH IS AN OUTCOME OF ITS OWN (karamazov-a6mj.1).

  Both standing records — a workflow's row in `knowledge` (what select reads
  to choose how a run drives itself) and a project-authored `userspace`
  version (what the next supervisor reads before reverting a tuning) — had
  two buckets, shipped and not. A Throwable escaping the beam's rounds was
  written into the second, so a provider outage or a jolt bug taught the
  chooser that the MANIFEST fails this project and taught the supervisor that
  the current tuning fails runs. That is evidence about the harness filed as
  evidence about the thing being judged.

  It still has to be written down — five crashes reading as \"no runs\" taught
  nothing (blt.38) — so it gets a third counter rather than silence. A reader
  can then tell 3 green / 0 failed / 4 crashed from 3 / 4 / 0.

  Not nullable: a pre-v29 row has had no crash recorded, and zero is the true
  count."
  ["ALTER TABLE knowledge ADD COLUMN error_count INTEGER NOT NULL DEFAULT 0"
   "ALTER TABLE userspace ADD COLUMN error_count INTEGER NOT NULL DEFAULT 0"])

(def v30
  "WHAT THE CACHE WAS ASKED, beside what it answered (karamazov-o4wm.1).

  A turn row held the provider's cache split and nothing about the request
  that earned it, so a miss after a compaction fold, a miss after a forced
  native tool_choice and a branch's first call all read the same. On
  endless-flight (GLM-5.3, 2026-09-13) 33 of 1352 turns hit under half their
  prompt, 19 of them the turn after a gate fired, and none could be joined
  to the 249 caps and 11 folds the run also recorded.

  `prefix_stable_chars` is how many of this call's wire characters were
  identical to the previous call's, counted from the front in whole
  messages; `prefix_chars` is the whole request. `prefix_change` is one of
  first | tail | rewritten: a branch's first call, the normal turn where
  only the tail moved, or a message behind the tail rewritten — which is
  compaction's doing and nobody else's. `forced_tool` is the tool a native
  tool_choice named, recorded because that busts GLM's cache with the
  prefix byte-stable, so a forced miss and a rewritten miss are different
  findings.

  Nullable: a stubbed call has no fingerprint, and a pre-v30 row was never
  measured (a replayed call has carried one since karamazov-luqc.2, of the
  tape it would have sent). Nothing here changes a byte of what goes over
  the wire; it records what did."
  ["ALTER TABLE turns ADD COLUMN prefix_stable_chars INTEGER"
   "ALTER TABLE turns ADD COLUMN prefix_chars INTEGER"
   "ALTER TABLE turns ADD COLUMN prefix_change TEXT"
   "ALTER TABLE turns ADD COLUMN forced_tool TEXT"])

(def v31
  "WHAT THE OPENING CARRIED beside the problem (karamazov-fp21.3).

  The first user turn may now carry a block saying where the names the
  problem mentions are defined (samizdat.agent.orient). It is computed from
  the tree at run start, and a resume that recomputed it would reopen every
  branch on a different first message than the one it ran under — a prefix
  rewrite, and a history the journal cannot explain. So the driver keeps the
  rendered block on the run row and the rebuild reads it back. NULL means
  the opening was the problem alone: the policy was off, nothing was named,
  or nothing was found."
  ["ALTER TABLE runs ADD COLUMN opening_context TEXT"])

(def v32
  "HOW a turn was forced, beside which tool (karamazov-fp21.1).

  `forced_tool` (v30) was read off the request's native tool_choice, so a
  turn forced by a llama.cpp grammar recorded no force at all: the first
  grammar-forced turn on Bonsai 2 (2026-09-18) sat in the journal as an
  ordinary done. `forced_via` is native | grammar | prefill. They are
  different findings on the cache — a native force rewrites the prefix, a
  grammar or a prefill leaves it byte-identical — and journal/cache-misses
  attributes a miss to the force only for native. NULL on an unforced turn and on every row from
  before this column, which was native or nothing."
  ["ALTER TABLE turns ADD COLUMN forced_via TEXT"])

(def v33
  "HOW LONG the model took, beside what it produced (karamazov-a28w).

  client/chat has returned :elapsed-ms since the first adapter and the
  journal never kept it, so every decode and prefill rate the project quotes
  (AGENTS.md: 20 tok/s short, 14-17 long, ~6 each with two running) was a
  stopwatch on one machine. With the column beside completion_tokens the
  rate is a query, per turn, per branch, per run — and :gen-floor-tps, which
  sizes every read timeout, can be checked against what the journal saw
  rather than set from memory. NULL when there was no call to time: the
  provider-error row, a replay, every row from before this column."
  ["ALTER TABLE turns ADD COLUMN elapsed_ms INTEGER"])

(def v34
  "WHICH request a turn answered, beside how much of it was new
  (karamazov-luqc.2).

  The v30 columns measure a request against the previous one; nothing named
  the request itself, so a replay of the run could not tell whether the tape
  a candidate renders at turn k is the one the recorded reply answered — it
  served the reply regardless, and replay.clj called that its blind spot.
  `request_hash` is infer/request-digest over the wire fingerprint, stable
  across processes; replay/record carries it beside each reply and
  replay/complete-fn compares it to what the candidate renders, reporting
  the first mismatch as a :replay-diverged note. NULL when the call carried
  no fingerprint and on every row from before this column, which a replay
  reads as `not judged`, never as `diverged`."
  ["ALTER TABLE turns ADD COLUMN request_hash INTEGER"])

(def v35
  "WHICH TASK a turn worked on (karamazov-d5wo.5).

  Turns carried run, branch and number, and nothing tied one to the task it
  served, so a question about one task was a scan of the whole run. task_id
  is the task the branch held when the turn started, or the one the turn
  claimed. NULL for a turn no task held and on every row from before this
  column."
  ["ALTER TABLE turns ADD COLUMN task_id TEXT"])

(def v36
  "EVERY CHECK of a gate that declares a :measure, fired or not
  (karamazov-na2k.7).

  gate_firings holds the checks that fired, so a threshold's data was
  censored: the value it compared was never kept, and the checks under it
  not at all. A threshold cannot be fitted from one side of its own cut
  (DSPy's ReAnchor fits cut points at midpoints of observed values and keeps
  one only if it wins a held-out check). value is what the :measure form
  returned, held whether the :when held, fired whether this gate was the
  one chosen."
  ["CREATE TABLE IF NOT EXISTS gate_checks (
     id INTEGER PRIMARY KEY AUTOINCREMENT,
     run_id TEXT NOT NULL,
     branch_id TEXT,
     turn INTEGER,
     gate TEXT NOT NULL,
     value REAL,
     held INTEGER NOT NULL,
     fired INTEGER NOT NULL,
     created_at TEXT NOT NULL)"
   "CREATE INDEX IF NOT EXISTS idx_gate_checks_run ON gate_checks(run_id, gate)"])

(def v37
  "THE HELD-OUT BATTERY and what it measured (karamazov-7mo.4 / ylte.4).

  battery_cases is the battery's authority: a case is written once under its
  id and never rewritten, so the running agent may add a case and may not
  weaken or delete one — a case file edited or removed under .samizdat/battery
  changes nothing that runs (samizdat.heldout/cases). body is the case as EDN:
  its replay, its expectations, its fixture sha, its loop and model.

  heldout_checks is one row per target per edit measured, with what the
  number was measured ON beside it — the case's fixture, the harness
  revision, the recorded model, the scorer — because a score without those
  is only a number. accepted is the verdict on the whole edit."
  ["CREATE TABLE IF NOT EXISTS battery_cases (
     id TEXT PRIMARY KEY,
     subject TEXT NOT NULL,
     body TEXT NOT NULL,
     added_at TEXT NOT NULL)"
   "CREATE TABLE IF NOT EXISTS heldout_checks (
     id INTEGER PRIMARY KEY AUTOINCREMENT,
     edit_kind TEXT,
     edit_name TEXT,
     case_id TEXT NOT NULL,
     target TEXT NOT NULL,
     ok_before INTEGER NOT NULL,
     ok_after INTEGER NOT NULL,
     accepted INTEGER NOT NULL,
     fixture TEXT,
     revision TEXT,
     model TEXT,
     scorer TEXT,
     created_at TEXT NOT NULL)"
   "CREATE INDEX IF NOT EXISTS idx_heldout_checks_edit ON heldout_checks(edit_kind, edit_name)"])

(def v38
  "WHAT WROTE IT, for the rows one branch writes and another reads
  (karamazov-3vu1.13): the writer's flow label (samizdat.security.flow) as
  JSON, NULL when it had read nothing that lowers one. A branch that reads a
  labelled message, task or memory on purpose takes its label; what is put
  in front of a branch unasked leaves a labelled row's text out."
  ["ALTER TABLE messages ADD COLUMN flow TEXT"
   "ALTER TABLE tasks ADD COLUMN flow TEXT"
   "ALTER TABLE knowledge ADD COLUMN flow TEXT"])

(def v39
  "The rest of what the harness itself hands between branches carries a flow
  label too (karamazov-3vu1.14): an artifact (the ledger, the shared pool,
  crossover), a failure, a directive. And file_flow: what the branch that
  last wrote a project file had read, keyed by its canonical path, so a
  branch — in this run or a later one — that reads the file takes it. A
  clean whole rewrite deletes the row."
  ["ALTER TABLE artifacts ADD COLUMN flow TEXT"
   "ALTER TABLE shared_artifacts ADD COLUMN flow TEXT"
   "ALTER TABLE failures ADD COLUMN flow TEXT"
   "ALTER TABLE interventions ADD COLUMN flow TEXT"
   "CREATE TABLE IF NOT EXISTS file_flow (
     path TEXT PRIMARY KEY,
     flow TEXT NOT NULL,
     run_id TEXT,
     updated_at TEXT NOT NULL)"])

(def v40
  "WHERE A MEMORY CAME FROM (karamazov-4dn8.3): the branch and the turn range
  it was written from. A row kept only its run id, so nothing could put a
  memory back beside the trajectory it was drawn from — which is what
  revising it against its source needs. NULL when the writer did not know."
  ["ALTER TABLE knowledge ADD COLUMN source_branch TEXT"
   "ALTER TABLE knowledge ADD COLUMN source_turn_from INTEGER"
   "ALTER TABLE knowledge ADD COLUMN source_turn_to INTEGER"])

(def v41
  "PAPERCUTS (karamazov-05z0.5): friction a branch reports about the harness
  itself — a tool that misleads, a gate that fires wrong — kept across runs,
  folded together when the same one is reported again, and closed only with
  the experiment whose verdict says the fix helped. `flow` is the reporter's
  flow label (samizdat.security.flow), as on messages: a papercut is
  model-written text another branch reads."
  ["CREATE TABLE IF NOT EXISTS papercuts (
     id TEXT PRIMARY KEY,
     title TEXT NOT NULL,
     body TEXT NOT NULL DEFAULT '',
     run_id TEXT,
     branch_id TEXT,
     status TEXT NOT NULL DEFAULT 'open',
     reports INTEGER NOT NULL DEFAULT 1,
     first_at TEXT NOT NULL,
     last_at TEXT NOT NULL,
     last_run_id TEXT,
     resolution TEXT,
     experiment TEXT,
     verdict TEXT,
     closed_at TEXT,
     flow TEXT)"
   "CREATE INDEX IF NOT EXISTS idx_papercuts_status ON papercuts(status, last_at)"])

(def v42
  "WHEN AN EDIT SHOULD COME OUT (karamazov-05z0.7): a version's removal
  condition, in words — `remove once upstream ships X`. A rationale says why
  an edit went in; nothing said when it stops being needed, so overrides
  only accumulated. NULL for the versions that named none."
  ["ALTER TABLE userspace ADD COLUMN remove_when TEXT"])

(def v43
  "GENERATIONS (karamazov-05z0.8): at every run's end, which project versions
  were current and how the run ended. last-good fallback works one role at a
  time and cannot say which versions worked TOGETHER; a set that passes every
  check and makes every run error was never offered for removal, because
  pruning ignores crashes. `versions` is EDN: {[kind name] version}."
  ["CREATE TABLE IF NOT EXISTS generations (
     id INTEGER PRIMARY KEY AUTOINCREMENT,
     run_id TEXT,
     outcome TEXT NOT NULL,
     versions TEXT NOT NULL,
     created_at TEXT NOT NULL)"])

(def v44
  "A TASK'S REVIEW LEDGER (karamazov-05z0.9): its findings as EDN {id
  {:text :status :reason}}, and the digest of the diff last reviewed. A
  review was stateless — a finding the owner thought wrong could only be
  argued with by changing code, and an unchanged diff paid the judge again
  for the same answer."
  ["ALTER TABLE tasks ADD COLUMN findings TEXT"
   "ALTER TABLE tasks ADD COLUMN reviewed_digest TEXT"])

(def v45
  "WHAT A CLIPPED RESULT WAS before the clip (karamazov-05z0.15): the tool's
  output up to gates.edn :tool-clip :keep-chars, only on a turn whose result
  was clipped, NULL otherwise. The result column holds what the model saw;
  this is what read_digest {turns} reads, so a long result can be
  questioned whole instead of paged back."
  ["ALTER TABLE turns ADD COLUMN full_result TEXT"])

(def v46
  "LEARNED DECISIONS (RFC-015, karamazov-dcnj): one row per occurrence of a
  decision point an LLM answers — what the learner predicted before the LLM
  answered, what the LLM said, which of the two was used, whether it was an
  audit, and the outcome when one arrives later (a person's answer). The
  evidence for every agreement figure and threshold. `learned_points` holds
  each point's mode per model family, with its last report and its CUSUM, as
  EDN."
  ["CREATE TABLE IF NOT EXISTS learned_decisions (
     id TEXT PRIMARY KEY,
     run_id TEXT,
     branch_id TEXT,
     point TEXT NOT NULL,
     family TEXT NOT NULL,
     key TEXT NOT NULL,
     head TEXT,
     features TEXT,
     learner_label TEXT,
     learner_p REAL,
     llm_label TEXT,
     outcome TEXT,
     decided_by TEXT NOT NULL,
     audited INTEGER NOT NULL DEFAULT 0,
     created_at TEXT NOT NULL,
     resolved_at TEXT)"
   "CREATE INDEX IF NOT EXISTS idx_learned_point ON learned_decisions(point, family, created_at)"
   "CREATE TABLE IF NOT EXISTS learned_points (
     point TEXT NOT NULL,
     family TEXT NOT NULL,
     mode TEXT NOT NULL DEFAULT 'shadow',
     state TEXT NOT NULL DEFAULT '{}',
     updated_at TEXT NOT NULL,
     PRIMARY KEY (point, family))"])

(def v47
  "Revisioned resource changes. Intent and original snapshots survive process
  loss, while proposal tokens remain process-local. Member rows make partial
  publication and explicit recovery visible without putting original text in
  model-facing journal events."
  ["CREATE TABLE IF NOT EXISTS resource_changes (
     id TEXT PRIMARY KEY,
     run_id TEXT NOT NULL,
     branch_id TEXT NOT NULL,
     status TEXT NOT NULL,
     created_at TEXT NOT NULL,
     updated_at TEXT NOT NULL)"
   "CREATE INDEX IF NOT EXISTS idx_resource_changes_owner
     ON resource_changes(run_id, branch_id, status)"
   "CREATE TABLE IF NOT EXISTS resource_change_members (
     change_id TEXT NOT NULL,
     ordinal INTEGER NOT NULL,
     uri TEXT NOT NULL,
     base_revision TEXT,
     original_text TEXT,
     replacement_text TEXT,
     operation TEXT NOT NULL DEFAULT 'write',
     replacement_uri TEXT,
     metadata TEXT,
     publication_revision TEXT,
     status TEXT NOT NULL,
     detail TEXT,
     PRIMARY KEY (change_id, uri),
     FOREIGN KEY (change_id) REFERENCES resource_changes(id) ON DELETE CASCADE)"])

(def v48
  "Private inference frames, their explicit context views, and content-addressed
  external context. Traces retain lineage and evidence; the parent conversation
  receives only contracted values and trace identifiers."
  ["CREATE TABLE IF NOT EXISTS inference_frames (
     id TEXT PRIMARY KEY,
     run_id TEXT,
     branch_id TEXT,
     parent_id TEXT,
     task TEXT NOT NULL,
     schema TEXT,
     role TEXT,
     model TEXT,
     status TEXT NOT NULL,
     result TEXT,
     usage TEXT,
     created_at TEXT NOT NULL,
     updated_at TEXT NOT NULL)"
   "CREATE INDEX IF NOT EXISTS idx_inference_frames_parent ON inference_frames(parent_id)"
   "CREATE TABLE IF NOT EXISTS inference_views (
     id INTEGER PRIMARY KEY AUTOINCREMENT,
     frame_id TEXT NOT NULL,
     label TEXT NOT NULL,
     digest TEXT NOT NULL,
     content TEXT NOT NULL,
     FOREIGN KEY (frame_id) REFERENCES inference_frames(id) ON DELETE CASCADE)"
   "CREATE TABLE IF NOT EXISTS inference_contexts (
     digest TEXT PRIMARY KEY,
     label TEXT NOT NULL,
     content TEXT NOT NULL,
     created_at TEXT NOT NULL)"])

(def v49
  "Inference lineage and ownership: side calls name their frame, and external
  context is readable only by its owning run and branch."
  ["ALTER TABLE side_calls ADD COLUMN trace_id TEXT"
   "ALTER TABLE inference_contexts ADD COLUMN run_id TEXT"
   "ALTER TABLE inference_contexts ADD COLUMN branch_id TEXT"])

(def v50
  "Content addressing is separate from exact-owner grants: identical bytes may
  be interned independently by multiple branches without transferring access."
  ["CREATE TABLE IF NOT EXISTS inference_context_owners (
     digest TEXT NOT NULL,
     run_id TEXT NOT NULL,
     branch_id TEXT NOT NULL,
     created_at TEXT NOT NULL,
     PRIMARY KEY (digest, run_id, branch_id),
     FOREIGN KEY (digest) REFERENCES inference_contexts(digest) ON DELETE CASCADE)"
   "INSERT OR IGNORE INTO inference_context_owners (digest, run_id, branch_id, created_at)
    SELECT digest, run_id, branch_id, created_at FROM inference_contexts
    WHERE run_id IS NOT NULL AND branch_id IS NOT NULL"
   "CREATE TABLE IF NOT EXISTS inference_attempts (
     id INTEGER PRIMARY KEY AUTOINCREMENT,
     frame_id TEXT NOT NULL,
     attempt INTEGER NOT NULL,
     messages TEXT NOT NULL,
     response TEXT,
     error TEXT,
     usage TEXT,
     created_at TEXT NOT NULL,
     FOREIGN KEY (frame_id) REFERENCES inference_frames(id) ON DELETE CASCADE)"])

(def v51
  "Bounded shell stream captures, exact ownership, delivery, and pruning state."
  ["CREATE TABLE IF NOT EXISTS shell_captures (
     id TEXT PRIMARY KEY,
     run_id TEXT NOT NULL,
     branch_id TEXT NOT NULL,
     status TEXT NOT NULL,
     stdout_path TEXT NOT NULL,
     stderr_path TEXT NOT NULL,
     stdout_observed INTEGER NOT NULL DEFAULT 0,
     stdout_retained INTEGER NOT NULL DEFAULT 0,
     stderr_observed INTEGER NOT NULL DEFAULT 0,
     stderr_retained INTEGER NOT NULL DEFAULT 0,
     delivered INTEGER NOT NULL DEFAULT 0,
     created_at TEXT NOT NULL,
     updated_at TEXT NOT NULL,
     completed_at TEXT)"
   "CREATE INDEX IF NOT EXISTS idx_shell_captures_owner
    ON shell_captures(run_id, branch_id, created_at)"
   "CREATE INDEX IF NOT EXISTS idx_shell_captures_pruning
    ON shell_captures(delivered, status, created_at)"])

(def v52
  "Shell captures keep private raw streams separate from command-scrubbed reads."
  ["ALTER TABLE shell_captures ADD COLUMN stdout_read_path TEXT"
   "ALTER TABLE shell_captures ADD COLUMN stderr_read_path TEXT"])

(def v53
  "Evidence and premise edges for locally recomputed knowledge status."
  ["CREATE TABLE IF NOT EXISTS knowledge_evidence (
     id TEXT PRIMARY KEY,
     claim_id TEXT NOT NULL,
     source_type TEXT NOT NULL,
     source_id TEXT,
     path TEXT,
     quotation TEXT,
     revision TEXT,
     observed_at TEXT NOT NULL,
     expires_at TEXT,
     disputed INTEGER NOT NULL DEFAULT 0,
     metadata TEXT,
     FOREIGN KEY (claim_id) REFERENCES knowledge(id) ON DELETE CASCADE)"
   "CREATE INDEX IF NOT EXISTS idx_knowledge_evidence_claim ON knowledge_evidence(claim_id)"
   "CREATE TABLE IF NOT EXISTS knowledge_premises (
     claim_id TEXT NOT NULL,
     premise_id TEXT NOT NULL,
     created_at TEXT NOT NULL,
     PRIMARY KEY (claim_id, premise_id),
     FOREIGN KEY (claim_id) REFERENCES knowledge(id) ON DELETE CASCADE,
     FOREIGN KEY (premise_id) REFERENCES knowledge(id) ON DELETE CASCADE)"])

(def v54
  "Reusable exact-owner diagnosis cases and probe evidence."
  ["CREATE TABLE IF NOT EXISTS diagnosis_cases (
     id TEXT PRIMARY KEY,
     run_id TEXT NOT NULL,
     branch_id TEXT NOT NULL,
     status TEXT NOT NULL,
     hypotheses TEXT NOT NULL,
     known TEXT NOT NULL,
     trace TEXT NOT NULL,
     created_at TEXT NOT NULL,
     updated_at TEXT NOT NULL)"])

(def v55
  "Last delivered evidence status, for change notification at safe recall boundaries."
  ["CREATE TABLE IF NOT EXISTS knowledge_status_deliveries (
     claim_id TEXT PRIMARY KEY,
     status TEXT NOT NULL,
     delivered_at TEXT NOT NULL,
     FOREIGN KEY (claim_id) REFERENCES knowledge(id) ON DELETE CASCADE)"])

(def v56
  "Durable execution records, artifacts, completion receipts, and revival claims."
  ["CREATE TABLE IF NOT EXISTS executions (
     id TEXT PRIMARY KEY,
     run_id TEXT NOT NULL,
     branch_id TEXT NOT NULL,
     kind TEXT NOT NULL,
     specification TEXT NOT NULL,
     lineage TEXT,
     status TEXT NOT NULL,
     recovery TEXT NOT NULL,
     revived_from TEXT,
     created_at TEXT NOT NULL,
     updated_at TEXT NOT NULL)"
   "CREATE INDEX IF NOT EXISTS idx_executions_owner ON executions(run_id, branch_id)"
   "CREATE TABLE IF NOT EXISTS execution_receipts (
     execution_id TEXT PRIMARY KEY,
     status TEXT NOT NULL,
     artifacts TEXT NOT NULL,
     delivery_status TEXT NOT NULL,
     created_at TEXT NOT NULL,
     delivered_at TEXT,
     FOREIGN KEY (execution_id) REFERENCES executions(id) ON DELETE CASCADE)"])

(def v57
  "Receipt idempotence and explicit revival rationale."
  ["ALTER TABLE execution_receipts ADD COLUMN intervention_id TEXT"
   "ALTER TABLE executions ADD COLUMN revival_reason TEXT"])

(def v58
  "Durable debug event artifacts."
  ["CREATE TABLE IF NOT EXISTS debug_events (
     id INTEGER PRIMARY KEY AUTOINCREMENT,
     session_id TEXT NOT NULL,
     run_id TEXT NOT NULL,
     branch_id TEXT NOT NULL,
     event TEXT NOT NULL,
     body TEXT NOT NULL,
     created_at TEXT NOT NULL,
     FOREIGN KEY (session_id) REFERENCES executions(id) ON DELETE CASCADE)"
   "CREATE INDEX IF NOT EXISTS idx_debug_events_session ON debug_events(session_id, id)"])

(def v59
  "Retain original diagnosis hypotheses separately from the remaining open set."
  ["ALTER TABLE diagnosis_cases ADD COLUMN open_hypotheses TEXT NOT NULL DEFAULT '[]'"
   "UPDATE diagnosis_cases SET open_hypotheses = hypotheses"])

(def v60
  "Who wrote a memory: user, harness, agent or inferred. Null on older rows."
  ["ALTER TABLE knowledge ADD COLUMN origin TEXT"])

(def v61
  "HOW the call went, beside how long it took (karamazov-uqmg). A stream
  that sent keep-alives and no content for 14 minutes read as one slow turn
  in elapsed_ms. first_content_ms is when the first reasoning or text
  arrived; call_attempts is how many tries the call needed. NULL when there
  was no call, or the call was not streamed."
  ["ALTER TABLE turns ADD COLUMN first_content_ms INTEGER"
   "ALTER TABLE turns ADD COLUMN call_attempts INTEGER"])

(def v62
  "A task's own check (karamazov-kfnn.4): a shell command that exits 0 when
  the task is done. Closing it done runs the check first. Empty for a task
  that has none, which closes as it always did."
  ["ALTER TABLE tasks ADD COLUMN check_cmd TEXT NOT NULL DEFAULT ''"])

(def v63
  "SELF-IMPROVEMENT MEMORY (karamazov-amgk, after 'Self-Improvement Memory
  Enables Continual Recursive Self-Improvement').

  A userspace version says which run made it, and so which model it was made
  under: an edit tuned on one model can hurt another, and after a switch the
  supervisor has to know which edits to reassess.

  sim_problems is one row per root cause the supervisor named; sim_attempts
  one row per change made against it, never rewritten in place: what was
  changed and why, the version it made, which battery cases it was predicted
  to fix (EDN) and which it fixed or missed once replayed, its verdict and
  settlement, and the run, model and project it was measured under. The
  lever memory keeps a running score; this keeps the history."
  ["ALTER TABLE userspace ADD COLUMN run_id TEXT"
   "ALTER TABLE userspace ADD COLUMN model TEXT"
   "CREATE TABLE IF NOT EXISTS sim_problems (
     id INTEGER PRIMARY KEY AUTOINCREMENT,
     name TEXT NOT NULL,
     norm TEXT NOT NULL UNIQUE,
     opened_run TEXT,
     created_at TEXT NOT NULL)"
   "CREATE TABLE IF NOT EXISTS sim_attempts (
     id INTEGER PRIMARY KEY AUTOINCREMENT,
     problem_id INTEGER REFERENCES sim_problems(id),
     run_id TEXT,
     experiment TEXT,
     change TEXT NOT NULL,
     hypothesis TEXT,
     target_kind TEXT,
     target_name TEXT,
     target_version INTEGER,
     model TEXT,
     provider TEXT,
     project TEXT,
     predicted TEXT,
     fixed TEXT,
     missed TEXT,
     unresolved TEXT,
     verdict TEXT,
     settled TEXT,
     fitness_before REAL,
     fitness_after REAL,
     prediction_hit INTEGER,
     created_at TEXT NOT NULL,
     updated_at TEXT)"
   "CREATE INDEX IF NOT EXISTS idx_sim_attempts_problem ON sim_attempts(problem_id)"
   "CREATE INDEX IF NOT EXISTS idx_sim_attempts_target ON sim_attempts(target_kind, target_name)"])

(def v64
  "THE CODE INDEX (karamazov-k7gl.7): a project's source as BM25-ranked
  chunks, for code_search and GET /v1/harness/search (samizdat.code-index).

  Keyed by ROOT, because one database file can serve more than one checkout.
  code_files is what a refresh compares against — mtime and size to skip a
  file without reading it, the content hash to skip one only touched.
  code_chunks_fts is standalone like failures_fts, its rowid the chunk's id,
  with the path a column of its own so bm25 can weight it above the body.
  Built lazily by the first search, not backfilled here."
  ["CREATE TABLE IF NOT EXISTS code_files (
      root       TEXT NOT NULL,
      path       TEXT NOT NULL,
      mtime      INTEGER NOT NULL,
      size       INTEGER NOT NULL,
      hash       TEXT NOT NULL,
      indexed_at TEXT NOT NULL,
      PRIMARY KEY (root, path))"
   "CREATE TABLE IF NOT EXISTS code_chunks (
      id         INTEGER PRIMARY KEY AUTOINCREMENT,
      root       TEXT NOT NULL,
      path       TEXT NOT NULL,
      start_line INTEGER NOT NULL,
      end_line   INTEGER NOT NULL,
      text       TEXT NOT NULL)"
   "CREATE INDEX IF NOT EXISTS idx_code_chunks_file ON code_chunks(root, path)"
   "CREATE VIRTUAL TABLE IF NOT EXISTS code_chunks_fts USING fts5(path, body)"])

(def v65
  "A CALL A REPLY BATCHED gets its own turn row (review 2026-11-30 finding
  2). A reply may send several calls and the loop runs the earlier ones
  before the last; only the last had a row, so an earlier failure never
  reached the counters resume rebuilds, and an earlier artifact or claim was
  lost. `batched` marks the extra rows; each has its own text, and resume's
  conversation replay skips them because the last call's row already carries
  the combined result the model read.

  `timed_out` journals the timeout flag itself. Storm replay used to find a
  timeout by matching the result text, and the last call's combined text
  carries a batched call's timeout message, so a resumed branch marked the
  wrong call. NULL on rows from before this migration, which keep the text
  match."
  ["ALTER TABLE turns ADD COLUMN batched INTEGER NOT NULL DEFAULT 0"
   "ALTER TABLE turns ADD COLUMN timed_out INTEGER"])

(def v66
  "INSERTION ORDER as a column. Three tables break created_at ties by rowid
  — messages (a thread, an inbox), learned_decisions (the newest rows) and
  tasks (a replay hands out the ids in the order the run made them) — and
  all three have a TEXT primary key. Under SQLite their rowid counts up;
  under DoltLite a TEXT-keyed table is clustered on its key and its rowid is
  a hash of it, so the tie went to whichever random id sorted first.

  `seq` is assigned at insert as one more than the table's largest, inside
  the statement, and every write already runs under the store's one lock.
  The backfill copies rowid, which is insertion order in every SQLite file
  written before this, the only kind that has rows to backfill."
  ["ALTER TABLE messages ADD COLUMN seq INTEGER"
   "UPDATE messages SET seq = rowid"
   "CREATE INDEX IF NOT EXISTS idx_messages_seq ON messages(seq)"
   "ALTER TABLE learned_decisions ADD COLUMN seq INTEGER"
   "UPDATE learned_decisions SET seq = rowid"
   "CREATE INDEX IF NOT EXISTS idx_learned_decisions_seq ON learned_decisions(seq)"
   "ALTER TABLE tasks ADD COLUMN seq INTEGER"
   "UPDATE tasks SET seq = rowid"
   "CREATE INDEX IF NOT EXISTS idx_tasks_seq ON tasks(seq)"])

(def v67
  "THE RAW LOG, SEARCHABLE ACROSS RUNS (karamazov-96i0): turns_fts over what
  each turn showed — tool name, arguments, what the model said, the result —
  never its reasoning. Standalone like code_chunks_fts, its rowid the turn's
  id. Not backfilled here: turns is the largest table a project has, so
  samizdat.store.logsearch indexes what is past the highest rowid it holds
  on each search instead, which covers old rows and new ones the same way."
  ["CREATE VIRTUAL TABLE IF NOT EXISTS turns_fts USING fts5(body)"])

(def v68
  "turns_fts STEMMED (karamazov-96i0): a task says `fails every Sunday` and
  the turn that explains it said `Saturdays and Sundays`; unstemmed, the
  two share no term. Rebuilt rather than altered — FTS5 fixes its tokenizer
  at creation — and left empty, since logsearch indexes everything past the
  highest rowid on the next search anyway."
  ["DROP TABLE IF EXISTS turns_fts"
   "CREATE VIRTUAL TABLE IF NOT EXISTS turns_fts USING fts5(body, tokenize='porter unicode61')"])

(def migrations
  "Ordered. Index 0 is migration 1; PRAGMA user_version holds the count applied."
  [v1 v2 v3 v4 v5 v6 v7 v8 v9 v10 v11 v12 v13 v14 v15 v16 v17 v18 v19 v20 v21 v22 v23 v24
   v25 v26 v27 v28 v29 v30 v31 v32 v33 v34 v35 v36 v37 v38 v39 v40 v41 v42 v43 v44 v45 v46 v47 v48 v49 v50 v51 v52 v53 v54 v55 v56 v57 v58 v59 v60 v61 v62 v63 v64 v65 v66 v67 v68])
