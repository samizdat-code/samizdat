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

(ns samizdat.security.policy
  "The shell command permission engine, ported from dirge src/permission/.

  Every command a tool would run faces a decision first: allow, ask, or deny.
  The rules are ordered and last-match-wins; a complex command (one carrying a
  substitution, subshell, compound operator, or unquoted redirection) can
  never ride an allow, because the rest of what the shell would run is
  invisible to the head an allow matched; a deny is head-anchored through
  env/wrapper prefixes AND evaluated per statement segment, so `nohup rm -rf
  /` and `ls; sudo rm -rf /` both still hit `rm -rf /**`; and an allow matches
  the command RAW so a `PATH=/tmp/evil git status` cannot ride a `git *`
  allow.

  Session grants (human-only, from the grants table) are consulted ahead of the
  base rules, so an approved `ask` becomes an allow for the rest of the run —
  but a hard deny always wins. This is the `perm` node of the security model
  (docs/RFCS/RFC-003-security-model.md), and `run-shell` is where it, the env scrub, and the
  redaction boundary meet on the shell tool path."
  (:require [clojure.string :as str]
            [instaparse.combinators :as c]
            [instaparse.core :as insta]
            [samizdat.agent.acceptance :as acceptance]
            [samizdat.agent.gates :as gates]
            [samizdat.approval :as approval]
            [samizdat.config :as config]
            [samizdat.engine.proc :as proc]
            [samizdat.layers :as layers]
            [samizdat.lexicon :as lexicon]
            [samizdat.prompt :as prompt]
            [samizdat.security.confine :as confine]
            [samizdat.security.flow :as flow]
            [samizdat.security.listen :as listen]
            [samizdat.security.secrets :as secrets]
            [samizdat.store.captures :as captures]
            [samizdat.store.grants :as grants]
            [samizdat.util :as util]))

;; --- glob → matcher ---------------------------------------------------------

(defn- glob->regex
  "A shell-style glob to a regex string. `*` and `**` both match any run of
  characters (including `/`), which is dirge's command-glob semantic — unlike
  a path glob, a `*` is not stopped by a slash. Everything else is literal.
  A trailing ` *` makes the args optional (`ls *` matches bare `ls`)."
  [pattern]
  (let [;; A trailing ` *`/` **` (space then stars) becomes an optional args
        ;; group, so the bare command with no args also matches.
        [head optional?] (if-let [m (re-matches #"(.*?)\s+\*+" pattern)]
                           [(nth m 1) true]
                           [pattern false])
        rx (->> head
                (partition-by #(= \* %))
                (map (fn [chs]
                       (if (= \* (first chs))
                         ".*"
                         (java.util.regex.Pattern/quote (apply str chs)))))
                (apply str))]
    (str "^" rx (when optional? "(?:\\s.*)?") "$")))

(defn matches?
  "Whether `input` matches the shell glob `pattern`."
  [pattern input]
  (boolean (re-matches (re-pattern (glob->regex pattern)) input)))

;; --- command classification -------------------------------------------------

(def ^:private complex-markers
  "A command carrying any of these was not decomposed: the shell would run an
  inner command an allow rule never sees. Treated as ask-regardless. (Compound
  operators and redirection are caught separately, by shell-split, because a
  regex cannot tell a quoted `;` from an operator.)"
  [#"\$\(" #"`" #"<\(" #">\(" #"\$\[" #"\(\("])

(def ^:private shell-grammar
  "The shell STRUCTURE a decision needs, as a grammar rather than as state
  flags in a scanner: statements, the separators between them, quoting, and
  redirection. A POSIX subset — exactly the subset the old char-by-char pass
  tracked — so a rule reads structure the shell would agree with, and a
  string the shell would refuse (an unclosed quote, a dangling escape) is a
  parse FAILURE with a position instead of a silently wrong split.

  Built with the combinator API so the regexes are regex literals; the same
  grammar in EBNF would carry three levels of string escaping.

    command  = seg (sep seg)*            ; && is two seps and an empty seg
    seg      = item*
    item     = squote / dquote / escape / benign / redirect / plain
    squote   = '...'                     ; literal, nothing inside is an operator
    dquote   = \"...\"                   ; backslash escapes honoured
    escape   = \\ + any char, or a trailing backslash
    benign   = >&N, >/dev/null, >>/dev/null — a redirection that writes
               nothing and runs nothing; must end at a word boundary, so
               `> /dev/nullx` is an ordinary write
    redirect = <<, <>, <& or >           ; a heredoc, a write, a dup: opaque
    input    = a lone <                  ; stdin from a file: runs nothing,
                                         ; writes nothing (outside-reads
                                         ; judges what it shows)
    sep      = ; | & or a newline
    plain    = a run of anything else

  Ordered choice (/), so benign is tried before redirect. Tags are hidden on
  everything but seg, sep and redirect: a segment's children come back as
  the strings that spell it, quotes and all, and the two tagged items are
  the two facts the decision reads."
  {:command  (c/cat (c/nt :seg) (c/star (c/cat (c/nt :sep) (c/nt :seg))))
   :seg      (c/star (c/nt :item))
   :item     (c/hide-tag (c/ord (c/nt :squote) (c/nt :dquote) (c/nt :escape)
                                (c/nt :benign) (c/nt :redirect) (c/nt :input) (c/nt :plain)))
   :squote   (c/hide-tag (c/regexp #"'[^']*'"))
   :dquote   (c/hide-tag (c/regexp #"(?s)\"(?:[^\"\\]|\\.)*\""))
   :escape   (c/hide-tag (c/regexp #"(?s)\\.|\\$"))
   :benign   (c/hide-tag (c/regexp #"(?:>&[0-9]+|>>?[ \t]*/dev/null)(?![A-Za-z0-9_./-])"))
   ;; `python3 solution.py < tests/1.in` was opaque, so a granted python3
   ;; could not run its own sample (eval run, 2026-12-03).
   :redirect (c/regexp #"<<|<>|<&|>")
   :input    (c/hide-tag (c/regexp #"<"))
   :sep      (c/regexp #"[;|&\n]")
   :plain    (c/hide-tag (c/regexp #"[^;|&\n<>'\"\\]+"))})

(def ^:private shell-parser
  (insta/parser shell-grammar :start :command))

(defn- segment-text
  "The text of one :seg node — its children, spelled back out."
  [[_ & items]]
  (apply str (map (fn [x] (if (vector? x) (second x) x)) items)))

(defn shell-split
  "A command string's shell STRUCTURE: the statement segments (split at an
  unquoted `;`, `|`, `&` or newline), WHICH of those separators it actually
  saw, and whether an unquoted redirection that can hide or write anything
  (`>`, `<<`, `<>`, `<&`) appears anywhere. A lone `<` reads stdin from a
  file and is not one.

  The separator set is reported because they are not equally dangerous. A
  `|` feeds one allowed command into the next and runs nothing an allow rule
  cannot see; a `;` or `&` starts a statement that has nothing to do with the
  first.

  A redirection that only discards or folds stderr does not count as one: it
  writes nothing and runs nothing, and treating `find … 2>/dev/null` as
  opaque cost a live run a turn every time it looked around (karamazov-7es).

  Quote semantics follow bash: single quotes are literal (nothing inside is
  an operator, not even backslash), double quotes honour backslash escapes,
  and an unquoted backslash escapes the next character. Operators inside
  quotes are string literals — `git commit -m \"a; b\"` is one statement.

  Redirection does not split: it does not start a new command, and a deny
  glob (`.*` spans the rest of the string) already covers the tail of its
  segment. This is the lexer provenance A-1 asked for — the old regex-only
  classification let `echo pwned; rm -rf ~` ride `echo **` because `.*`
  matches `;` too.

  A string the grammar refuses — an unclosed quote — comes back as its one
  raw segment plus `:malformed {:index i}`, the character the parse stopped
  at. The scanner used to swallow an unclosed quote to the end of the string
  and let the command through on its head, for bash to fail with `unexpected
  EOF`; `classify` now marks it opaque and the refusal names the position."
  [raw]
  (let [tree (shell-parser raw)]
    (if (insta/failure? tree)
      (let [{:keys [index]} (insta/get-failure tree)]
        {:segments [raw] :separators #{} :redirection? false
         :malformed {:index index}})
      (let [nodes (rest tree)]
        {:segments (->> nodes
                        (filter #(= :seg (first %)))
                        (map segment-text)
                        (map str/trim)
                        (remove str/blank?)
                        vec)
         :separators (into #{} (comp (filter #(= :sep (first %)))
                                     (map #(first (second %))))
                           nodes)
         :redirection? (boolean
                        (some (fn [[tag & items]]
                                (and (= :seg tag)
                                     (some #(and (vector? %) (= :redirect (first %)))
                                           items)))
                              nodes))}))))

(defn- exec-prefix-stripped
  "The command with leading `VAR=val` assignments and exec wrappers
  (env/nohup/nice/…) removed, so a head-anchored deny still sees the real
  command. Deny-side only: widening here can only over-deny."
  [raw]
  (let [wrappers #{"env" "nohup" "nice" "ionice" "setsid" "stdbuf" "time"
                   "timeout" "xargs" "sudo" "doas"}]
    (loop [s (str/trim raw)]
      (let [tok (first (str/split s #"\s+"))
            rest (str/trim (subs s (min (count s) (count tok))))]
        (cond
          ;; a VAR=value assignment prefix — strip and keep going
          (re-matches #"[A-Za-z_][A-Za-z0-9_]*=.*" (str tok))
          (if (str/blank? rest) s (recur rest))
          ;; an exec wrapper — strip and keep going, but a bare wrapper with
          ;; nothing after it IS the command (e.g. `env` alone), so stop there
          (and (contains? wrappers tok) (not (str/blank? rest)))
          (recur rest)
          :else s)))))

(def ^:private hijacking-vars
  "Environment variables that change WHICH program runs, or what it loads
  before running. An assignment of one of these is an exec wrapper wearing a
  different syntax, and must not be stripped when matching an allow.

  `PATH=/tmp/evil git status` is the canonical case (dirge-8zem) and it was
  already pinned by a test — the loader and interpreter variables below are
  the same trick through a different door, and the git ones make git itself
  exec an arbitrary program. Matched by prefix for the LD_/DYLD_/GIT_
  families, because their members are numerous and keep being added.

  Anything NOT here falls through to today's behaviour when in doubt: the
  command is matched raw, no allow rule fires, and a human is asked."
  {:names #{"IFS" "ENV" "BASH_ENV" "SHELLOPTS" "PYTHONPATH" "PYTHONSTARTUP"
            "PYTHONHOME" "NODE_OPTIONS" "NODE_PATH" "PERL5LIB" "PERL5OPT"
            "RUBYOPT" "RUBYLIB" "GEM_PATH" "CLASSPATH" "JAVA_TOOL_OPTIONS"
            "JDK_JAVA_OPTIONS" "_JAVA_OPTIONS" "PATH"}
   :prefixes ["LD_" "DYLD_" "GIT_"]})

(defn- hijacking-var? [nm]
  (let [nm (str nm)]
    (boolean (or (contains? (:names hijacking-vars) nm)
                 (some #(str/starts-with? nm %) (:prefixes hijacking-vars))))))

(defn- assignments-stripped
  "The command with leading `VAR=val` assignments removed — and nothing else,
  and only for variables that cannot change what runs.

  An ordinary assignment prefix and an exec wrapper are not the same act, and
  treating them as one made a documented workflow unreachable. `sudo cmd`,
  `xargs cmd` and `timeout cmd` all change what runs — `sudo` escalates,
  `xargs` runs the command once per input line — so an allow rule matched past
  them would be approving something it never read. `FOO=1 cmd` runs exactly
  `cmd` with one more variable in its environment, and the program may read
  its environment either way (what it may SEE is scrub-env's question).

  The exception is the variables in `hijacking-vars`, which do choose the
  program or its libraries. Hitting one stops the walk, so the command is
  matched raw and falls through to `ask`.

  Live consequence (run a3566c73): the brief said to verify with
  `RAYLIB_APP_AUTO_QUIT_MS=1500 jolt -M:run`, which is how the examples repo
  documents a headless smoke run — and the assignment in head position meant
  no allow rule could match it, not even the one for `jolt -M:test`. The
  branch asked four times across the run and was refused every time.

  Anything a substitution could hide (`FOO=$(…)`) is a complex-marker and is
  caught by `classify` before this matters."
  [raw]
  (loop [s (str/trim (str raw))]
    (let [tok (str (first (str/split s #"\s+")))
          rest (str/trim (subs s (min (count s) (count tok))))]
      (if (and (re-matches #"[A-Za-z_][A-Za-z0-9_]*=.*" tok)
               (not (hijacking-var? (first (str/split tok #"=" 2))))
               (not (str/blank? rest)))
        (recur rest)
        s))))

(defn- command-head
  "The leading executable token of the real command — env/wrapper prefixes
  stripped — for display and rule matching."
  [raw]
  (or (first (str/split (exec-prefix-stripped raw) #"\s+")) ""))

(defn classify
  "A shell command string into {:raw :head :complex?}. A complex command is
  one the shell would expand or compound — substitution, subshell, arithmetic,
  a `;`/`|`/`&`/newline separator, or an unquoted redirection — because in
  every one of those cases an allow rule matched on the head never saw the
  rest of what would run."
  [command]
  (let [raw (str/trim (str command))
        {:keys [segments redirection? malformed]} (shell-split raw)]
    {:raw raw
     :head (command-head raw)
     :segments segments
     ;; The shell would refuse this string (an unclosed quote); nothing a
     ;; rule reads off it is trustworthy, so it is opaque like a substitution.
     :malformed malformed
     ;; DECOMPOSABLE: the command is exactly a list of statements, with
     ;; nothing the shell would expand into a command a rule cannot see — no
     ;; substitution, no subshell, no redirection that writes. Every segment
     ;; is then a command an allow rule can read in full, which is what lets
     ;; `decide` allow a compound whose every part is independently allowed.
     ;; The separator does not enter into it: `|`, `;`, `&&` and a newline
     ;; all run exactly the statements shell-split just handed back.
     :decomposable? (boolean (and (> (count segments) 1)
                                  (not redirection?)
                                  (not (some #(re-find % raw) complex-markers))))
     :complex? (boolean (or malformed
                            (some #(re-find % raw) complex-markers)
                            redirection?
                            (> (count segments) 1)))}))

;; --- the rules --------------------------------------------------------------

(def base-rules
  "The curated allow/ask/deny table, ported from dirge permission/mod.rs
  base_bash_rules. Ordered; last match wins. Interpreters (python/node/npx),
  git push, destructive git, package installs, sudo, and curl/wget are
  deliberately absent — they fall through to the default `ask`. Hard denies
  come last so they win over any allow.

  In src/ rather than resources/ on purpose, and not an exception to the
  behaviour-lives-in-resources rule: this table confines the agent, and
  resources are agent-editable, so a table there could be widened by the
  party it constrains (the same reasoning as `protected-paths`). A human
  widens it with a grant (samizdat.store.grants)."
  [;; read-only inspection
   ["ls **" :allow] ["cd **" :allow] ["pwd" :allow] ["echo **" :allow] ["printf **" :allow]
   ["which **" :allow] ["type **" :allow] ["cat **" :allow] ["head **" :allow]
   ["tail **" :allow] ["wc **" :allow] ["sort **" :allow] ["uniq **" :allow]
   ["cut **" :allow] ["diff **" :allow] ["grep **" :allow] ["rg **" :allow]
   ;; sed and awk sit with the other text tools rather than with the mutators
   ;; because refusing them cost a turn every time a run reached for the most
   ;; ordinary way to read part of a file, and `sed -n` is a read.
   ;;
   ;; THE JUSTIFICATION THAT USED TO BE HERE WAS FALSE, and it is worth saying
   ;; so rather than replacing it quietly. It read "the agent already has an
   ;; unrestricted write_file", which was never true: write_file is confined to
   ;; the project root (files/resolve-under-root), and eval — the other thing
   ;; that could once write anywhere — is confined too now (karamazov-zrq). An
   ;; argument of the form "this is open anyway" outlived the two things that
   ;; made it true, which is exactly how a hole survives a review.
   ;;
   ;; What is actually true: `sed -i` here CAN write outside the project root,
   ;; and nothing above catches it unless the path is in protected-paths. That
   ;; is a real gap, accepted for the read case's sake and written down instead
   ;; of dressed up. Narrowing it means splitting the read and write forms of
   ;; these heads, which the classifier cannot do today.
   ["sed **" :allow] ["awk **" :allow]
   ["find **" :allow] ["file **" :allow] ["stat **" :allow] ["env" :allow]
   ;; `magick` reads an image and reports on it — a histogram, the dimensions,
   ;; the mean colour. It sits with the read-only inspectors because that is
   ;; what a graphical project needs it for: run 69880d84 rendered a frame to
   ;; shot.png, had no way to find out whether anything was IN it, and burned
   ;; four turns being refused (135, 136, 140, and again after a grant). The
   ;; model cannot see an image, so a histogram is the only evidence available
   ;; to it that a frame is not blank — and "the process exited 0" is not
   ;; evidence that anything was drawn.
   ;;
   ;; ImageMagick can also WRITE, and this allows that — the same accepted gap
   ;; as sed/awk above, and on the same terms: it is allowed for the read case,
   ;; the write half is not separately gated, and that is a cost rather than a
   ;; non-issue. It is NOT justified by write_file being unrestricted, which it
   ;; never was.
   ["magick **" :allow] ["identify **" :allow]
   ["date **" :allow] ["whoami" :allow] ["hostname" :allow]
   ;; benign shell builtins
   ["export *" :allow] ["set *" :allow] ["unset *" :allow]
   ["pushd *" :allow] ["popd *" :allow]
   ;; git — local read/write inside the repo (push/reset/checkout/clean omitted)
   ["git status **" :allow] ["git log **" :allow] ["git diff **" :allow]
   ["git show **" :allow] ["git branch **" :allow] ["git add **" :allow]
   ["git commit **" :allow] ["git pull **" :allow] ["git fetch **" :allow]
   ["git remote **" :allow] ["git tag **" :allow] ["git blame **" :allow]
   ["git rev-parse **" :allow] ["git rev-list **" :allow] ["git ls-files **" :allow]
   ;; a NEW branch: switch -c refuses a name that exists and carries the
   ;; working tree's changes across, so it can lose nothing (checkout can)
   ["git switch -c **" :allow]
   ;; a revert adds a commit undoing others; the history keeps both
   ["git revert **" :allow]
   ;; filesystem mutators
   ["mkdir **" :allow] ["touch **" :allow] ["mv **" :allow] ["cp **" :allow]
   ["ln **" :allow] ["chmod **" :allow]
   ;; project-scoped runners — jolt/clojure toolchain for THIS project, plus
   ;; the common ecosystems dirge trusts. Bare interpreters stay excluded.
   ;; The project's own toolchain — running its tests and evaluating Clojure
   ;; in the project image is the core self-modification workflow, and jolt
   ;; runs THIS project's code (same trust as editing it). The colon-alias
   ;; forms (`-A:test`, `-M:test`, `-A:dev`) need their own patterns: a
   ;; trailing ` **` makes args optional only after a space, so `jolt -A **`
   ;; does not match `jolt -A:test …`. Surfaced by the first dogfood run,
   ;; which blocked on exactly this and needed a manual grant to proceed.
   ["jolt test **" :allow] ["jolt build **" :allow]
   ["jolt -e **" :allow] ["jolt -A **" :allow] ["jolt -M **" :allow]
   ["jolt -A:test **" :allow] ["jolt -M:test **" :allow] ["jolt -A:dev **" :allow]
   ["jolt -A:test -e **" :allow] ["jolt -M:test -e **" :allow]
   ;; ANY alias, not one row per alias (karamazov-9nsf): a project's own
   ;; aliases run its own code, the same trust as its test alias, and a row per
   ;; name meant every alias a project added was refused until somebody wrote
   ;; one. A mid-pattern `*` matches the alias name; compound splitting, the
   ;; wrapper promotion and the hard denies still apply per segment.
   ["jolt -A:* **" :allow] ["jolt -M:* **" :allow]
   ;; The project's RUN alias, beside its test alias. `cargo run` and `go run`
   ;; were already here and this was not, purely because the colon-alias quirk
   ;; above needs one pattern per alias and nobody had needed this one. Live
   ;; consequence (run a3566c73): the brief's second acceptance criterion is
   ;; `RAYLIB_APP_AUTO_QUIT_MS=1500 jolt -M:run`, and the branch spent three
   ;; turns being refused a command it had been told to run. Running the
   ;; project's own entry point is the same trust as running its tests, and
   ;; the shell timeout still bounds a program that never exits.
   ["jolt -M:run **" :allow] ["jolt -A:run **" :allow] ["jolt run **" :allow]
   ["clj -M **" :allow] ["clojure -M **" :allow] ["lein test **" :allow]
   ["cargo check **" :allow] ["cargo build **" :allow] ["cargo test **" :allow]
   ["cargo fmt **" :allow] ["cargo clippy **" :allow] ["cargo run **" :allow]
   ["pytest **" :allow] ["ruff **" :allow] ["black **" :allow] ["mypy **" :allow]
   ["go build **" :allow] ["go test **" :allow] ["go run **" :allow]
   ["make **" :allow] ["just **" :allow] ["bd **" :allow]
   ;; hard denies — destructive system-level operations, last so they win
   ["rm -rf /**" :deny] ["sudo rm -rf /**" :deny] ["dd **" :deny]
   ["mkfs **" :deny] ["mkfs.* **" :deny] ["fdisk **" :deny] ["mkswap **" :deny]])

(def ^:private default-effect :ask)

;; --- what cannot be undone ------------------------------------------------------

(def ^:private irreversible-table
  "Commands whose effect cannot be taken back (karamazov-kfnn.9): each
  [label regex]. Matched per statement, case-insensitively, after the same
  splitting the deny side uses. A hit makes the command an ask that only a
  PERSON can answer — not a grant, not yolo, not the auto classifier, not an
  unattended timeout (approval/resolve-ask). Why each cannot be undone is
  prose, in prompts/shell-refused.md by label.

  In src/ for the reason `base-rules` gives: it confines the agent, and a
  table the agent can edit is not one. Conservative on purpose: a miss here
  falls back to the ordinary table, where git push and installs are already
  asks; a false hit costs a run a person's attention."
  [[:force-push #"(?i)^git\s+push\b.*(\s(-f|--force|--force-with-lease)\b|\s\+[^\s]+)"]
   [:remote-delete #"(?i)^git\s+push\b.*\s(--delete|-d)\b"]
   [:discard-work #"(?i)^git\s+(reset\s+.*--hard|clean\s+(-[a-z]*f|--force))"]
   [:drop-data #"(?i)\b(drop\s+(table|database|schema)|truncate\s+(table\s+)?[a-z_\"`])"]
   [:publish #"(?i)^((npm|yarn|pnpm)\s+publish|cargo\s+publish|gem\s+push|twine\s+upload|poetry\s+publish|docker\s+push|gh\s+release\s+create)\b"]
   [:infra #"(?i)^(terraform\s+(destroy|apply\b.*-auto-approve)|kubectl\s+delete|helm\s+(uninstall|delete))\b"]])

(defn irreversible
  "{:label :statement} for the first statement of `command` that cannot
  be undone, or nil. A statement inside quotes (grep 'drop table') is data,
  so the SQL rule is read only where a database client is the head."
  [command]
  (let [raw (str/trim (str command))
        stmts (->> (cons raw (:segments (shell-split raw)))
                   (mapcat (fn [st] [st (exec-prefix-stripped st) (assignments-stripped st)]))
                   (map str/trim)
                   distinct)
        sql-head? #(re-find #"(?i)^(psql|mysql|mariadb|sqlite3|sqlcmd|clickhouse-client|duckdb|mongosh|cockroach)\b" %)]
    (first (for [[label re] irreversible-table
                 st stmts
                 :when (and (re-find re st)
                            (or (not= :drop-data label) (sql-head? st)))]
             {:label label :statement st}))))

;; --- protected paths ---------------------------------------------------------

(def ^:private protected-paths
  "Paths no shell statement may reach under a head that can write.
  .samizdat/config.edn defines the ship gates (:run :verify-cmd,
  :require-test?): run 671e8a99 replaced its verify command mid-run with one
  that ran 0 tests and exited 0 — a Gate 2 that always passes
  (karamazov-kvw). The file tools refuse it too (files/run-config?); this
  closes the mv/cp/sed side doors those allows would otherwise leave open.

  Hardcoded rather than policy data on purpose: gates.edn is agent-editable
  userspace, so a protected list living there could be unprotected by the
  party it protects against. Not airtight — a segment can name the file
  without its full path — but the failure it exists to stop is a run drifting
  into rewriting its own gate, not a jailbreak; `eval` containment is its own
  open problem (karamazov-zrq).

  The machine-wide layer is listed too (karamazov-k7gl.5): it can hold the
  tool ceiling and the argument rules, and a shell run with `:shell :sandbox
  :none` is not kept out of ~/.config/samizdat by the OS. `operator-paths`
  adds the layers whose place is only known at run time."
  [".samizdat/config.edn" ".config/samizdat/config.edn"])

(defn- operator-paths
  "The config.edn layers whose path depends on the environment: the file
  SAMIZDAT_CONFIG_FILE names (as given, and absolute) and the selected
  profile's global file. Mentioned under a head that can write, each denies
  like a protected path."
  []
  (->> (layers/candidates "config" {:global-dir (layers/global-dir)})
       (mapcat (fn [{:keys [path]}]
                 [path (try (str (.getCanonicalPath (java.io.File. (str path))))
                            (catch Throwable _ nil))]))
       (remove str/blank?)
       distinct))

(def ^:private read-only-heads
  "Heads that cannot write their file arguments, so a protected path in their
  arguments is a READ — which stays open: a run may always inspect its own
  gates. Anything else touching a protected path is denied, and over-denying
  (an unlisted read like `sed -n`) is the correct direction; `cat` is the
  road."
  #{"cat" "head" "tail" "wc" "grep" "rg" "less" "more" "diff" "ls" "stat"
    "file" "find" "sort" "uniq" "cut" "md5" "shasum" "echo"})

(defn- protected-path-hit
  "The first protected path some candidate statement mentions under a head
  that can write, or nil."
  [candidates]
  (let [paths (delay (concat protected-paths (operator-paths)))]
    (some (fn [seg]
            (when-not (contains? read-only-heads (command-head seg))
              (some #(when (str/includes? seg %) %) @paths)))
          candidates)))

(defn- last-match
  "The last rule — [pattern effect] — whose pattern matches any of
  `candidates`, or nil when none match. The rule and not just its effect, so
  a decision can say which one made it."
  [rules candidates]
  (reduce (fn [acc [pattern _ :as rule]]
            (if (some #(matches? pattern %) candidates)
              rule
              acc))
          nil
          rules))

(def ^:private structural-rules
  "The rules that are not table rows: how the table, the grants and the
  protected paths combine into one decision. Enumerable beside the table,
  and every decision names the one that made it."
  [{:name :deny :doc "hard deny; always wins"}
   {:name :protected-path :doc "writes the run config"}
   {:name :grant :doc "a human's allow"}
   {:name :allow :doc "an allow-table match"}
   {:name :compound-allow :doc "every statement allowed"}
   {:name :complex-downgrade :doc "allow demoted; command opaque"}
   {:name :blocked-segment :doc "one statement not allowed"}
   {:name :irreversible :doc "cannot be undone; a person's ask only"}
   {:name :malformed :doc "unparseable by the shell"}
   {:name :default :doc "nothing matched; ask"}])

(defn rules
  "The whole policy as data: {:structural [...] :table base-rules}.

  :structural is the decision's own logic, most authoritative first — a deny
  from the table or a protected path beats a grant beats the table beats the
  default — with the two compound outcomes (every statement allowed, or the
  first statement that is not) and the downgrade an opaque command gets. A
  decision's :rule is one of these by name, with the pattern, path or
  statement that made it."
  []
  {:structural structural-rules :table base-rules})

(defn head-has-allow?
  "Whether some allow rule starts with command head `h` — so a refusal can say
  that THIS form of it is not allowed, rather than that the command is closed.
  `jolt` refused on `-A:foo` while `jolt -M:test` runs read as \"jolt is not
  on the allow list\" (karamazov-9nsf)."
  [h]
  (boolean (and h (some (fn [[pat eff]]
                          (and (= :allow eff) (= h (first (str/split (str pat) #"\s+")))))
                        base-rules))))

(defn decide
  "The decision for a shell command: {:effect :allow|:ask|:deny :head :raw
  :rule}, where :rule names which rule made it — see `rules`.

  Order, most-authoritative last: a hard deny in the base rules always wins;
  otherwise a session grant (human-only) allows; otherwise the base rules
  (last match); otherwise the default `ask`. A complex command whose only
  support is an allow is downgraded to `ask` — its inner command is invisible.

  `session` is {:grants [pattern ...]} from the grants table (empty is fine)."
  [session command]
  (let [{:keys [raw head complex? decomposable? segments malformed]} (classify command)
        ;; Allow matching sees the command RAW — a wrapper prefix changes what
        ;; runs and must not ride an allow. Deny matching sees EVERY statement
        ;; segment (each is a command the shell would run on its own) plus its
        ;; exec-prefix-stripped form, so a denied command hidden after a `;`, a
        ;; newline, or a pipe still denies — widening here can only over-deny.
        ;; …with one exception, and only one: a leading `VAR=val` assignment,
        ;; which sets a variable for the very command a rule is about to read
        ;; rather than standing in front of a different one. See
        ;; `assignments-stripped` — exec wrappers are deliberately NOT stripped
        ;; here.
        allow-candidates (distinct [raw (assignments-stripped raw)])
        deny-candidates (->> (shell-split raw)
                             :segments
                             (cons raw)
                             (mapcat (fn [s] [s (exec-prefix-stripped s)]))
                             distinct
                             vec)
        deny-rule (last-match (filter #(= :deny (second %)) base-rules) deny-candidates)
        ;; A statement that can write a protected path is a hard deny like the
        ;; base deny rules — it wins over grants, and compound decomposition
        ;; cannot resurrect it.
        protected-hit (protected-path-hit deny-candidates)
        deny-hit (or (second deny-rule) (when protected-hit :deny))
        grant-pattern (some #(when (matches? % raw) %) (:grants session))
        grant-hit (when grant-pattern :allow)
        base-rule (last-match base-rules allow-candidates)
        base-hit (second base-rule)
        effect (cond
                 deny-hit :deny
                 grant-hit :allow
                 :else (or base-hit default-effect))
        ;; The statements of a decomposable command, each judged on its own.
        ;; A compound was refused wholesale — `find . -type f | sort`,
        ;; `ls -la; cat deps.edn`, `git status && ls -la` — every part on the
        ;; allow list, nothing hidden from a rule, and a run spends a turn on
        ;; each refusal it walks into. What makes a compound opaque is a
        ;; command a rule never saw, not the punctuation between commands: if
        ;; shell-split enumerated every statement and each one matched an
        ;; allow, then every command the shell will run has been allowed.
        ;; Substitution, subshells and writing redirections still hide a
        ;; command and still downgrade.
        ;; Judged exactly as a whole command is, assignment prefix and all —
        ;; the two paths reading the same statement differently is how
        ;; `jolt -M:test | tail` was allowed while
        ;; `RAYLIB_APP_AUTO_QUIT_MS=1500 jolt -M:test | tail` was not.
        ;; GRANTS COUNT HERE TOO. The rule this path already states is that if
        ;; every statement matched an allow, every command the shell will run
        ;; has been allowed — and a grant IS an allow, a human's. Reading only
        ;; base-rules made a grant work alone and fail inside `cd X && granted`,
        ;; which is the shape agents actually use: run 69880d84 was granted
        ;; `magick **` to unblock a render gate and was still refused, told
        ;; "`magick` is not on the allow list" moments after a human put it
        ;; there. A deny still wins above; this only widens the allow side.
        granted? (fn [cands] (some (fn [p] (some #(matches? p %) cands))
                                   (:grants session)))
        segment-effects (when decomposable?
                          (map (fn [seg]
                                 (let [cands (distinct [seg (assignments-stripped seg)])]
                                   (if (granted? cands)
                                     :allow
                                     (second (last-match base-rules cands)))))
                               segments))
        compound-allow? (and decomposable?
                             (not deny-hit)
                             (seq segments)
                             (every? #(= :allow %) segment-effects))
        ;; The first statement that is not independently allowed — what the
        ;; refusal names, so the model fixes THAT rather than re-splitting a
        ;; command whose other parts were never the problem.
        blocked-segment (when (and decomposable? (not compound-allow?))
                          (->> (map vector segments segment-effects)
                               (some (fn [[s e]] (when-not (= :allow e) s)))))
        ;; A complex command cannot otherwise ride an allow: downgrade
        ;; allow → ask, but a deny still stands.
        promoted? (and complex? (not compound-allow?)
                       (= :allow (or base-hit default-effect))
                       (not deny-hit) (not grant-hit))
        downgraded? (and complex? (not compound-allow?) (= :allow effect))
        effect (cond
                 (and compound-allow? (not= :deny effect)) :allow
                 downgraded? :ask
                 :else effect)
        ;; What cannot be undone asks whatever allowed it — a person's grant
        ;; included, which widened a KIND of command and never promised the
        ;; one that cannot be taken back (karamazov-kfnn.9).
        irrev (when (not= :deny effect) (irreversible raw))
        effect (if (and irrev (= :allow effect)) :ask effect)
        ;; WHICH RULE MADE IT, most authoritative first, mirroring the
        ;; cascade above — so the refusal names the rule instead of leaving
        ;; the model to guess at a table it has never seen.
        rule (cond
               deny-rule {:name :deny :pattern (first deny-rule)}
               protected-hit {:name :protected-path :path protected-hit}
               compound-allow? {:name :compound-allow}
               malformed {:name :malformed :index (:index malformed)}
               blocked-segment {:name :blocked-segment :segment blocked-segment}
               downgraded? {:name :complex-downgrade
                            :pattern (or grant-pattern (first base-rule))}
               grant-pattern {:name :grant :pattern grant-pattern}
               base-rule {:name :allow :pattern (first base-rule)}
               :else {:name :default})]
    ;; `:promoted?` — this command WOULD have been allowed on its head and was
    ;; downgraded for being compound. Returned because the refusal has to be
    ;; able to say so: without it the message reads "`ls` is not on the allow
    ;; list", which is false and sent a live run round the same wall twice.
    {:effect effect :head head :raw raw :complex? complex? :promoted? promoted?
     :blocked-segment blocked-segment :malformed malformed
     :rule (if irrev {:name :irreversible :label (:label irrev)} rule)
     :irreversible irrev
     ;; Which protected path forced the deny, so the refusal can name it.
     :protected-path protected-hit}))

;; --- the shell tool ---------------------------------------------------------

(defn- max-output-chars
  "How much of a command's output the model sees. gates.edn
  `:context-budget :shell-output-chars`.

  How much the model gets to see is one table, and this was a constant
  outside it — larger than `:tool-result-chars` for a good reason (a build
  log's useful part is at the end of a great deal of noise) that nobody
  reading either number could see, because they were not in the same place.

  A truncation limit, not a security control: the redaction boundary is
  applied to what remains, not to what is cut, so raising this cannot expose
  anything redaction would have caught."
  []
  (lexicon/budget :shell-output-chars))

(defn- complex-markers-in
  "Which compound-command constructs `raw` actually contains, so a refusal can
  name the one the model used instead of listing every possibility."
  [raw]
  (->> [["&&" "&&"] ["||" "||"] ["|" "|"] [";" ";"] ["$(" "$(...)"]
        ["`" "backticks"] ["<(" "<(...)"] [">" ">"]]
       (keep (fn [[needle label]] (when (str/includes? raw needle) label)))
       distinct))

;; Defined below, with the other readers of a command's paths.
(declare outside-reads read-paths)

(defn read-only?
  "Whether `command` only reads: every statement's head is one of the flow
  table's `:read-only-heads` (a `git` one with a read-only subcommand), with
  nothing the shell would expand or redirect and no `find` action that runs
  or deletes. Anything else — a VAR= prefix, a wrapper — is not."
  [command]
  (let [{:keys [segments complex? decomposable? malformed]} (classify command)
        {:keys [read-only-heads read-only-git read-only-refused-args
                read-only-refused-by-head]} flow/table
        statement? (fn [seg]
                     (let [[head sub :as ws] (str/split (str/trim seg) #"\s+")
                           refused (into read-only-refused-args (get read-only-refused-by-head head))]
                       (and (contains? read-only-heads head)
                            (or (not= "git" head) (contains? read-only-git sub))
                            (not-any? (fn [w] (some #(or (= w %) (str/starts-with? w (str % "="))) refused))
                                      ws))))]
    (boolean (and (not malformed)
                  (or (not complex?) decomposable?)
                  (seq segments)
                  (every? statement? segments)))))

(defn shell-gaps
  "What a branch labelled `label` lacks to run `command`
  (samizdat.security.flow). `configured` is the set of commands the
  operator's config names for the run (acceptance/configured-commands)."
  ([label command] (shell-gaps label command #{}))
  ([label command configured]
   ;; LAZY (karamazov-0e2c.23, after xi's needs-*? checks): a clean label
   ;; has no gap, so the command is not parsed; and `configured` (a set, or
   ;; a delay of one) is read only when a trust gap could be cleared by it.
   (if (= (select-keys label [:trust :audience]) flow/top)
     []
     (let [ro (read-only? command)
           gaps (flow/gaps flow/table "shell" {:read-only? ro} label)
           gaps (if (and (some #(= :trust (:gap %)) gaps)
                         (contains? (set (force configured)) (str/trim (str command))))
                  (flow/gaps flow/table "shell" {:read-only? ro :configured? true} label)
                  gaps)]
       (with-meta gaps {::read-only ro})))))

(defn- flow-reason
  "A gap as the short rule text a person's dialog shows beside the call."
  [{:keys [gap required actual because]}]
  (str "flow " (name gap) " " (name actual) " (needs " (name required) ")"
       (when-let [t (:tool because)] (str " since " t (some->> (:turn because) (str " turn "))))))

(defn with-flow
  "`decided` (a `decide` result, after the run's own adjustments) for a
  branch labelled `label`: the flow gaps and the ways forward attached, and an
  allow turned into an ask when there is a gap (karamazov-3vu1.7). A deny
  stays a deny. Not cleared by a grant: a grant says the command is fine,
  not that the branch is. Pure — run-shell and the policy trace replay
  (samizdat.security.replay) both decide through it."
  [decided label command configured]
  (let [assessment (when (not= :deny (:effect decided))
                     (shell-gaps label command configured))
        gaps (not-empty assessment)]
    (cond-> decided
      (contains? (meta assessment) ::read-only)
      (assoc :execution-recovery (if (::read-only (meta assessment))
                                   :safe-restart :unknown))
      gaps (assoc :gaps gaps :remedies (flow/remedies "shell" gaps))
      (and gaps (= :allow (:effect decided)))
      (assoc :effect :ask :flow? true
             :rule {:name :flow :pattern (str/join "; " (map flow-reason gaps))}))))

(defn- allocate-capture [{:keys [conn run-id root branch] :as ctx}]
  (when (and conn run-id root (:id branch))
    (let [policy (gates/threshold :shell-logs)
          id (or (:execution-id ctx) (str (random-uuid)))
          stdout (str root "/.samizdat/shell-logs/" id ".stdout")
          stderr (str root "/.samizdat/shell-logs/" id ".stderr")
          stdout-read (str stdout ".read")
          stderr-read (str stderr ".read")]
      (when-not (captures/capture conn id)
        (captures/create! conn {:id id :run-id run-id :branch-id (:id branch)
                                :stdout-path stdout :stderr-path stderr
                                :stdout-read-path stdout-read :stderr-read-path stderr-read}))
      (when-not ((requiring-resolve 'samizdat.store.executions/execution) conn id)
        ((requiring-resolve 'samizdat.store.executions/start!)
         conn {:id id :run-id run-id :branch-id (:id branch)
               :kind "shell" :specification (:args ctx)
               :recovery (or (:execution-recovery ctx) :unknown)}))
      {:id id :policy policy
       :options {:stdout stdout :stderr stderr
                 :retain-bytes (:retain-bytes-per-stream policy)
                 :tail-bytes (:preview-chars policy)}
       :stdout-path stdout :stderr-path stderr
       :stdout-read-path stdout-read :stderr-read-path stderr-read})))

(defn- capture-public [allocation result]
  (when allocation
    (let [streams (:capture result)
          status (cond
                   (:cancelled result) :cancelled
                   (:timeout result) :timeout
                   (:error result) :error
                   (some :error (vals streams)) :capture-error
                   :else :complete)]
      (into {:id (:id allocation)}
            (for [stream [:stdout :stderr]]
              [stream (cond-> (assoc (get streams stream)
                                     :status status
                                     :uri (str "shell-log:" (:id allocation)
                                               "?stream=" (name stream)))
                        (#{:error :capture-error :cancelled} status)
                        (assoc :complete? false))])))))

(defn- redact-capture-file [source target known]
  (spit target (secrets/redact (slurp source) known)))

(defn- stream-text
  "One stream of a finished command as data for a script (karamazov-6p51.4):
  the redacted capture file when there was one, the redacted text the
  process returned otherwise, cut to `cap` characters. Not the preview: a
  script filters what it gets, so it gets all of it up to the cap."
  [path text known cap]
  (let [s (or (when path (try (slurp path) (catch Throwable _ nil)))
              (secrets/redact (str text) known))]
    (if (and cap (> (count s) cap)) (subs s 0 cap) s)))

(defn- preview-stream [text cap known]
  (util/truncate-middle (secrets/redact (str text) known) cap))

(defn preview-caps
  "How much of each stream one command's preview shows, out of `total`: each
  has its share, and what one does not use goes to the other. A fixed split
  showed half the preview for a command with nothing on stderr."
  [stdout-chars stderr-chars total fraction]
  (let [stdout-share (long (Math/round (* (double total) (double fraction))))
        stderr-share (- total stdout-share)]
    [(max stdout-share (- total (min stderr-chars stderr-share)))
     (max stderr-share (- total (min stdout-chars stdout-share)))]))

(defn- shell-gate
  "The decision half of the shell path, shared by `run-shell` and
  `start-shell`: the rules, the session's grants, outside reads, refused env
  refs, the branch's flow label and a person's answer to an :ask.

  {:effect :deny|:ask :result <the refusal's tool result>} — or
  {:effect :allow :command :env :settings :known :decided :outside-all}, what
  the spawn needs."
  [{:keys [conn run-id args root] :as ctx}]
  (let [command (str (:command args))
        env (or (:env ctx) (into {} (System/getenv)))
        ;; The run's grants, what a person allowed always this session, and
        ;; what the operator allowed in config.edn :shell :allow — a file no
        ;; tool the agent holds can write, so it is a person's yes too.
        session (update (if (and conn run-id) (grants/for-run conn run-id) {:grants []})
                        :grants into (concat (approval/session-grants run-id)
                                             (:allow (config/shell-sandbox root))))
        {:keys [head complex? promoted? blocked-segment protected-path
                malformed rule]
         :as decided}
        (decide session command)
        ;; A read outside the project turns an allow into a question — unless
        ;; the allow was a person's own grant, which already answered it.
        ;; Only when the caller named the readable roots: a caller that did
        ;; not is not a run's shell tool.
        ;; Every outside read, granted or not: what it brings in narrows the
        ;; branch's flow label either way.
        outside-all (when (and (:read-roots ctx) (= :allow (:effect decided)))
                      (not-empty (outside-reads command root (:read-roots ctx))))
        outside (when (not= :grant (:name rule)) outside-all)
        ;; WHAT THE BRANCH HAS READ (karamazov-3vu1.7): after web content a
        ;; command that does more than read is asked about, and after a
        ;; private read anything that is not read-only is too.
        label (when (and run-id (or (get-in ctx [:branch :id]) (:branch-id ctx)))
                (flow/label-of ctx))
        settings (config/shell-sandbox root)
        ;; A {{env/NAME}} the operator did not list is refused outright: the
        ;; model never sees the value, but it can still SPEND it — write it
        ;; into a URL and fetch that (karamazov-3vu1.4).
        refused-refs (not-empty (secrets/refs-refused command (:env-refs settings)))
        decided (cond-> decided
                  outside (assoc :effect :ask :outside outside
                                 :rule {:name :outside-project})
                  refused-refs (assoc :effect :deny :env-refs refused-refs
                                      :rule {:name :env-ref})
                  label (with-flow label command
                                   (delay (acceptance/configured-commands (config/file-config root)))))
        rule (:rule decided)
        rule-text (str/join " " (remove nil? [(name (:name rule)) (some-> (:label rule) name) (:pattern rule)
                                              (:path rule) (:segment rule)
                                              (:index rule)]))
        ;; A person's chance to turn an :ask into an :allow, bounded by
        ;; gates.edn :approval. Default `:mode :refuse` means this is
        ;; identity and the harness behaves exactly as it always has —
        ;; blocking is something a project opts into, never something a
        ;; release turns on under an unattended run.
        {:keys [effect note timed-out]}
        (approval/resolve-ask ctx (assoc decided :input command :reason rule-text))
        known (secrets/known-values env command)]
    (case effect
      :deny
      ;; :mechanics, not :failure: a deny is the harness declining a
      ;; well-formed call, not evidence about the branch's line of inquiry —
      ;; charging it to the cull counter was karamazov-blt.15. The shell tool
      ;; stamps :policy-refusal? on top, which is what routes it to the
      ;; refusal counter.
      {:effect :deny
       :result
       {:category :mechanics :progress? false
        :result (prompt/render "shell-refused"
                               (cond
                                 (:env-refs decided)
                                 {:envrefs (str/join ", " (map #(str "`{{env/" % "}}`")
                                                               (sort (:env-refs decided))))
                                  :rule rule-text}
                                 protected-path
                                 {:protected true :path protected-path :rule rule-text}
                                 :else
                                 {:denied true :head head :rule rule-text}))
        ;; :refused names what was refused, so a branch can count a head it
        ;; keeps being refused across varied commands (karamazov-q1tt).
        :policy {:effect :deny :refused (or (some-> blocked-segment command-head) head)}}}

      :ask
      ;; The refusal has to teach the fix, or it is just a wall. Observed live
      ;; twice in one run: the model opened with `ls -la && cat README.md`,
      ;; was refused, and four turns later tried
      ;; `find . -type f | head -50 && echo --- && …` — the same shape, because
      ;; nothing in the first refusal said that being COMPOUND was the reason.
      ;; It reads as "the shell is closed" rather than "issue these separately".
      {:effect :ask
       :result
       {:category :neutral :progress? false :needs-approval true
        :result (if (:flow? decided)
                  (prompt/render "flow-blocked"
                                 {:command command
                                  :gaps (mapv (fn [{:keys [gap because]}]
                                                {:trust (= :trust gap) :audience (= :audience gap)
                                                 :tool (:tool because) :via (:via because) :turn (:turn because)})
                                              (:gaps decided))
                                  :asking (= :block (:mode (approval/policy run-id)))
                                  :narrow (some #(= :narrow (:plan %)) (:remedies decided))
                                  :configured (some->> (acceptance/configured-commands
                                                        (config/file-config root))
                                                       sort (map #(str "`" % "`"))
                                                       (str/join ", ") not-empty)
                                  :note note :unanswered timed-out})
                  (prompt/render "shell-refused"
                               {:command command :head head :complex complex?
                                :irreversible (some-> (:irreversible decided) :label name)
                                :outside (some->> (:outside decided)
                                                  (map #(str "`" % "`"))
                                                  (str/join ", "))
                                :promoted promoted? :rule rule-text
                                :malformed (:index malformed)
                                ;; Named when the command DID decompose and one
                                ;; statement is the whole reason: pointing at
                                ;; that part beats telling a model to re-split a
                                ;; command whose other parts were never refused.
                                :blocked blocked-segment
                                :blockedhead (some-> blocked-segment command-head)
                                :blockedform (head-has-allow? (some-> blocked-segment command-head))
                                :headform (head-has-allow? head)
                                :markers (when complex?
                                           (str/join " or "
                                                     (map #(str "`" % "`")
                                                          (complex-markers-in command))))
                                ;; What a person said when they denied it, and
                                ;; whether the refusal is a rule or simply
                                ;; nobody being there. Both are absent under
                                ;; the default :refuse mode, where the
                                ;; template renders exactly as before.
                                :note note
                                :unanswered timed-out}))
        :policy {:effect :ask
                 :gaps (:gaps decided)
                 :remedies (:remedies decided)
                 :refused (or (some-> blocked-segment command-head) head)
                 ;; No grant unlocks a COMPLEX command (invariant 5 downgrades
                 ;; it to :ask even over a grant), so suggesting `head *` for
                 ;; one taught a fix that could not work — the observed
                 ;; same-wall-twice loop through the grant path (blt.38). The
                 ;; refusal text already teaches "issue these separately".
                 :suggest (when-not complex? (approval/grant-pattern head command))}}}

      :allow
      {:effect :allow :command command :env env :settings settings :known known
       :decided decided :outside-all outside-all})))

(defn- confined-spawn
  "The argv, environment and directory `command` runs with once allowed."
  [root command env settings]
  (let [resolved (secrets/resolve-refs command env)
        ;; The child sees ONLY the scrubbed environment — name-sensitive
        ;; vars removed, value-shaped credentials redacted — so a
        ;; subprocess cannot read a secret the parent holds even by
        ;; expanding $VAR itself. env -i semantics (see proc/run :env).
        child-env (secrets/scrub-env env (:pass-env settings))]
    ;; UNDER THE OS SANDBOX (karamazov-3vu1.5): writes only in the
    ;; project, its scratch and the build caches, the secret regions
    ;; unreadable, the harness's own ports unreachable. The allow
    ;; table admits heads that run code the agent wrote (make,
    ;; jolt -e), so the table alone never confined anything.
    ;; The child starts in the root (:dir) and `cd root &&` is
    ;; prefixed as well; the root is quoted, `resolved` is the model's
    ;; own command and deliberately NOT — running it as written is the
    ;; tool.
    (confine/shell-command
     ;; NOT overridable from ctx: a cell builds the ctx
     ;; it hands tool-step, and a knob here would be a
     ;; cell's way out of the sandbox.
     {:backend (confine/backend (:sandbox settings))
      :root (or root ".") :command resolved
      :env child-env :ports (listen/ports)
      :settings settings})))

(defn- observe-reads!
  "What an allowed command read, into the branch's flow label."
  [ctx command outside-all]
  ;; What ran read outside the project: the branch holds it now.
  (when outside-all
    (flow/observe! ctx (:outside-read flow/table) "shell"))
  ;; And a project file it printed carries what its writer had read —
  ;; looked for only when some file carries a label.
  (try (when (flow/any-labelled-file? (:conn ctx))
         (flow/read! ctx (read-paths command) "shell"))
       (catch Throwable _
         (flow/observe! ctx flow/uncertain-label "shell"))))

(def shell-timeout
  "How long one shell command may run: :default-ms unless the call asks for
  more (shell's timeout_ms), capped at :max-ms (eca: 60 s default, 10 min
  cap). A security bound, so not in agent-editable gates.edn: a limit the
  agent could raise is not a limit. In the programbench runs 36 calls passed
  timeout_ms and had it ignored, and 34 were killed at the fixed 120 s."
  {:default-ms 120000 :max-ms 600000})

(defn- run-allowed
  [{:keys [conn root] :as ctx} {:keys [command env settings known decided outside-all]}]
  (let [{:keys [argv env dir]} (confined-spawn root command env settings)
        allocation (allocate-capture (assoc ctx :execution-recovery
                                            (:execution-recovery decided)))
        r (try
            (apply proc/run (cond-> {:timeout-ms (or (:timeout-ms ctx)
                                                     (:default-ms shell-timeout))
                                     :env env :dir dir
                                     ;; Killed by group when it ends: an orphan
                                     ;; it left filled html-js-filter's 8 GiB.
                                     ;; A process meant to outlive the call is
                                     ;; a background job (shell background).
                                     :own-group? true}
                              allocation (assoc :capture (:options allocation)))
                   argv)
            (catch Throwable e
              {:error true :message (ex-message e) :out "" :err ""
               :capture {:stdout {:observed-bytes 0 :retained-bytes 0
                                  :complete? false :error (ex-message e)}
                         :stderr {:observed-bytes 0 :retained-bytes 0
                                  :complete? false :error (ex-message e)}}}))
        finalization-error
        (when allocation
          (try
            (redact-capture-file (:stdout-path allocation) (:stdout-read-path allocation) known)
            (redact-capture-file (:stderr-path allocation) (:stderr-read-path allocation) known)
            (captures/finish! conn (:id allocation)
                              (cond
                                (:error r) :error
                                (:cancelled r) :cancelled
                                (some :error (vals (:capture r))) :capture-error
                                (:timeout r) :timeout
                                :else :complete)
                              (:capture r)
                              (select-keys allocation [:stdout-read-path :stderr-read-path]))
            nil
            (catch Throwable e
              (captures/finish! conn (:id allocation) :error (:capture r)
                                (select-keys allocation [:stdout-read-path :stderr-read-path]))
              e)))
        out (if allocation
              (let [policy (:policy allocation)
                    stdout-text (str (:out r) (:out-tail r)
                                     (when (:timeout r)
                                       (str "\n[timed out after " (:ms r) "ms]"))
                                     (when (:cancelled r) "\n[cancelled]")
                                     (when (:message r) (str "\n" (:message r)))
                                     (when finalization-error
                                       (str "\n" (ex-message finalization-error))))
                    stderr-text (str (:err r) (:err-tail r))
                    [stdout-cap stderr-cap] (preview-caps (count stdout-text) (count stderr-text)
                                                          (:preview-chars policy)
                                                          (:preview-stdout-fraction policy))
                    stdout (preview-stream stdout-text stdout-cap known)
                    stderr (preview-stream stderr-text stderr-cap known)]
                (str stdout (when (seq stderr) (str "\n" stderr))))
              (cond
                (:message r) (str (:message r))
                (:timeout r) (str "[timed out after " (:ms r) "ms]")
                :else (str (:out r) (when (seq (:err r)) (str "\n" (:err r))))))
        redacted (if allocation
                   out
                   (util/truncate-middle (secrets/redact out known)
                                         (max-output-chars)))
        public-capture (capture-public allocation
                                       (cond-> r
                                         finalization-error
                                         (assoc :error (ex-message finalization-error))))
        _ (when allocation
            ((requiring-resolve 'samizdat.store.executions/complete!)
             conn (:id allocation)
             {:status (cond
                        finalization-error :error
                        (:cancelled r) :cancelled
                        (:timeout r) :timeout
                        (:error r) :error
                        :else :complete)
              :artifacts (mapv :uri (vals (select-keys public-capture [:stdout :stderr])))
              ;; The caller is holding the result, so it needs no message
              ;; saying the command finished (karamazov-0wvc.4).
              :delivered? true}))
        ;; Only when there is more to fetch than was shown.
        streams (vals (select-keys public-capture [:stdout :stderr]))
        reference-note (when (and public-capture
                                  (or (not-every? #(= :complete (:status %)) streams)
                                      (some #(false? (:complete? %)) streams)
                                      (> (reduce + 0 (map #(long (or (:observed-bytes %) 0)) streams))
                                         (long (:preview-chars (:policy allocation))))))
                         (str "\nCaptures: " (pr-str public-capture)))]
    (observe-reads! ctx command outside-all)
    ;; A missing exit code is a spawn that did not report one, which is
    ;; not evidence the command succeeded. `(or (:exit r) 0)` read it as
    ;; success, the opposite of what run-verify does with the same shape;
    ;; both now fail closed.
    (cond->
      {:category (if (and (not finalization-error) (not (:timeout r))
                          (zero? (or (:exit r) 1)))
                   :success :failure)
       :progress? true
       ;; How it ended, first: a failure with no output read like a
       ;; success, and the model echoed $? by hand (karamazov-1fai).
       :result (str (str/trim (prompt/render "shell-status"
                                             {:exit (:exit r)
                                              :timeout (boolean (:timeout r))
                                              :seconds (some-> (:ms r) (quot 1000))
                                              :max-seconds (quot (:max-ms shell-timeout) 1000)}))
                    "\n" redacted reference-note)
       ;; Carried as a flag rather than left to string-matching the output:
       ;; the loop weights a timeout heavier on the failure streak and drops
       ;; the storm window's retry allowance for the call that hung.
       :timeout? (boolean (:timeout r))
       ;; The same run as data, for a script calling the tool through
       ;; the eval bridge: it composes on the exit code and the streams
       ;; rather than parsing the text written for the model.
       :data (let [cap (:data-chars (gates/threshold :eval-bridge))]
               {:exit (:exit r) :timeout? (boolean (:timeout r))
                :out (stream-text (when (and allocation (not finalization-error))
                                    (:stdout-read-path allocation))
                                  (str (:out r) (:out-tail r)) known cap)
                :err (stream-text (when (and allocation (not finalization-error))
                                    (:stderr-read-path allocation))
                                  (str (:err r) (:err-tail r)) known cap)})
       :policy {:effect :allow}}
      public-capture (assoc :captures public-capture))))

(defn run-shell
  "Run a shell command through the full gate: decide, then (on allow) resolve
  symbolic refs, spawn with a scrubbed environment, and redact the output
  before it returns. Returns a tool-result map.

  `ctx` carries :conn :run-id :root and :args {:command …}; :env defaults to
  the process environment. This is the one place the perm, scrub, and redact
  nodes of the security model meet.

  The command runs in the run's `:root`, like every other tool. It used to run
  wherever the harness process happened to be: the file tools resolve paths
  under the root and the ship gate's verify `cd`s into it, so a run targeting
  another checkout had `shell` reading and building a different tree than
  `read_file` and `done` — with the same relative paths naming different
  files. Absent root, the process cwd, which is what it always did."
  [ctx]
  (let [gate (shell-gate ctx)]
    (if (= :allow (:effect gate))
      (run-allowed ctx gate)
      (:result gate))))

(defn start-shell
  "A shell command that is NOT waited for: the same gate as `run-shell` — the
  decision, the scrubbed environment, the root and the OS sandbox are built
  exactly as for a command — and then, instead of running it, `launch` is
  handed {:argv :env :dir :command :known} and its tool result is returned.
  Who owns the process from there (samizdat.engine.jobs, for the shell
  tool's background mode) is the launcher's business; the argv is what keeps
  it confined, because a sandbox wraps the process it starts, and that
  process is the job's own rather than a child of a call that returns.

  A refusal comes back exactly as `run-shell` returns it, never launched."
  [{:keys [root conn] :as ctx} launch]
  (let [{:keys [effect command env settings known outside-all decided] :as gate} (shell-gate ctx)]
    (if (not= :allow effect)
      (:result gate)
      (let [spawn (confined-spawn root command env settings)
            ;; Captured like any command's output (shell-log:<id>), finished
            ;; when the job ends: the launcher's buffer keeps only the tail.
            allocation (allocate-capture (assoc ctx :execution-recovery
                                                (:execution-recovery decided)))
            finish (when allocation
                     (fn [{:keys [status capture]}]
                       (let [status (case status
                                      :killed :cancelled
                                      (if (some :error (vals capture)) :capture-error :complete))]
                         (redact-capture-file (:stdout-path allocation) (:stdout-read-path allocation) known)
                         (redact-capture-file (:stderr-path allocation) (:stderr-read-path allocation) known)
                         (captures/finish! conn (:id allocation) status capture
                                           (select-keys allocation [:stdout-read-path :stderr-read-path]))
                         ((requiring-resolve 'samizdat.store.executions/complete!)
                          conn (:id allocation)
                          {:status status
                           :artifacts (mapv #(str "shell-log:" (:id allocation) "?stream=" %)
                                            ["stdout" "stderr"])}))))
            r (launch (cond-> (assoc (select-keys spawn [:argv :env :dir])
                                     :command command :known known)
                        allocation (assoc :capture (assoc (select-keys (:options allocation) [:stdout :stderr])
                                                          :retain-bytes (get-in allocation [:options :retain-bytes]))
                                          :capture-id (:id allocation)
                                          :on-end finish)))]
        (observe-reads! ctx command outside-all)
        (assoc r :policy {:effect :allow})))))

;; --- reads through the shell (karamazov-d5wo.9) -------------------------------
;;
;; Measured over the campaign dbs, sed and cat carried ~39% of every tool
;; result's characters — more than read_file — and every read-side mechanism
;; (the digest steer, stale-read notices, provider exposure) saw only
;; read_file. These name the files a statement prints, when it can be known.

(def ^:private content-readers
  "Heads that print a file's content to the model."
  #{"cat" "head" "tail" "sed" "less" "more" "nl"})

(defn- words
  "`s` split into shell words: whitespace outside quotes separates, quotes
  are removed, a backslash escapes the next character outside single quotes."
  [s]
  (loop [cs (seq (str s)) cur nil q nil out []]
    (let [c (first cs)]
      (cond
        (nil? c) (if cur (conj out cur) out)
        (and (nil? q) (Character/isWhitespace (char c))) (recur (rest cs) nil nil (if cur (conj out cur) out))
        (and (nil? q) (#{\' \"} c)) (recur (rest cs) (or cur "") c out)
        (= q c) (recur (rest cs) cur nil out)
        (and (not= q \') (= c \\) (second cs)) (recur (nnext cs) (str cur (second cs)) q out)
        :else (recur (rest cs) (str cur c) q out)))))

(defn- flag? [w] (str/starts-with? w "-"))

(defn- segment-reads
  "The files one statement prints, or nil when it prints none this can name."
  [seg]
  (let [[h & args] (words seg)]
    (case h
      ("cat" "less" "more" "nl") (vec (remove flag? args))
      ("head" "tail") (loop [as args out []]
                        (let [a (first as)]
                          (cond (nil? a) out
                                (#{"-n" "-c"} a) (recur (nnext as) out)
                                (flag? a) (recur (rest as) out)
                                :else (recur (rest as) (conj out a)))))
      "sed" (when-not (some #(or (str/starts-with? % "-i") (= % "--in-place")) args)
              (loop [as args script? false out []]
                (let [a (first as)]
                  (cond (nil? a) out
                        (#{"-e" "-f"} a) (recur (nnext as) true out)
                        (flag? a) (recur (rest as) script? out)
                        script? (recur (rest as) true (conj out a))
                        :else (recur (rest as) true out)))))
      nil)))

(defn read-paths
  "The files a shell command prints to the model, as written. Empty when it
  prints none, and when that cannot be known: a substitution, a redirection,
  an unparseable string, or a `cd` that moves what a relative path means."
  [command]
  (let [raw (str/trim (str command))
        {:keys [segments redirection? malformed]} (shell-split raw)
        heads (map #(first (words %)) segments)]
    (if (or malformed redirection?
            (some #(re-find % raw) complex-markers)
            (some #{"cd" "pushd"} heads))
      []
      (->> segments
           (mapcat #(segment-reads (exec-prefix-stripped %)))
           ;; `cat < f` reads f: the `<` is not a file
           (map #(str/replace-first % #"^<" ""))
           (remove str/blank?)
           vec))))

(defn- without-heredocs
  "`command` with each heredoc's body removed, so the lines a program reads on
  stdin are not taken for statements: `python3 - <<'EOF'` then a script used
  to report `import` and `EOF` as programs."
  [command]
  (loop [lines (str/split-lines (str command)) out [] end nil]
    (if-let [l (first lines)]
      (cond
        end (recur (rest lines) out (when-not (= end (str/trim l)) end))
        :else (recur (rest lines) (conj out l)
                     (some-> (re-find #"<<-?\s*['\"]?([A-Za-z_][A-Za-z0-9_]*)['\"]?" l) second)))
      (str/join "\n" out))))

(defn command-heads
  "The program each statement of a shell command runs, in order, wrapper
  prefixes stripped; empty for a string that does not split."
  [command]
  (let [{:keys [segments malformed]} (shell-split (str/trim (without-heredocs command)))]
    (if malformed
      []
      (vec (distinct (keep #(not-empty (command-head %)) segments))))))

(defn- action-arg
  "What a program runs, as an action key shows it: a file path by its name,
  a directory without its trailing slash."
  [w]
  (let [w (str/replace w #"/+$" "")
        base (last (str/split w #"/"))]
    (if (and (str/includes? w "/") (str/includes? (str base) ".")) base w)))

(defn command-keys
  "What each statement of a shell command runs, as the key a run's record of
  actions knows it by (karamazov-oi16.1): the program and the first thing it
  is given that is not a flag — `pip install`, `python3 solve.py`, `pytest
  tests` — or the program alone. `-` (a script on stdin) counts as what it
  runs. A shell's `-c` script is the statements inside it."
  [command]
  (let [{:keys [segments malformed]} (shell-split (str/trim (without-heredocs command)))]
    (if malformed
      []
      (vec
       (mapcat
        (fn [seg]
          ;; `timeout 60 cmd` leaves its duration ahead of the command.
          (let [[head & args] (drop-while #(re-matches #"\d+(\.\d+)?[a-z]?" %)
                                          (words (exec-prefix-stripped seg)))
                prog (last (str/split (str head) #"/"))
                script (when (contains? #{"sh" "bash" "zsh" "dash"} prog)
                         (second (drop-while #(not= "-c" %) args)))]
            (cond
              (str/blank? prog) []
              script (command-keys script)
              :else (let [arg (first (remove #(and (flag? %) (not= "-" %))
                                             (remove #(str/starts-with? % "<") args)))]
                      [(if arg (str prog " " (action-arg arg)) prog)]))))
        segments)))))

(defn whole-file-read?
  "Whether the command prints one whole file and nothing cuts it: a lone
  `cat FILE`. The shell twin of files/large-untargeted-read?'s question."
  [command]
  (let [{:keys [segments]} (shell-split (str/trim (str command)))]
    (boolean (and (= 1 (count segments))
                  (= "cat" (first (words (first segments))))
                  (= 1 (count (read-paths command)))))))

;; --- reading outside the project (karamazov-3vu1.3) --------------------------
;;
;; `cat **` is on the allow table, so `cat ~/.aws/credentials` was allowed, and
;; its output was redacted only where a value LOOKED like a credential. The OS
;; sandbox now keeps the secret regions unreadable whatever the table says;
;; this is the layer above it, and the one the operator asked for: the project
;; and its declared reference roots are readable without asking, and a read
;; anywhere else is a question for a person — a grant, an approval, or yolo.

(def ^:private non-reading-heads
  "Heads whose arguments are printed, not opened."
  #{"echo" "printf"})

(defn- canonical [p]
  (let [f (java.io.File. (str p))]
    (try (.getCanonicalPath f) (catch Throwable _ (.getAbsolutePath f)))))

(defn- inside? [dir p]
  (or (= p dir) (str/starts-with? p (str dir "/"))))

(defn- path-like
  "The path a shell word names, `~` and `$HOME` expanded, or nil when the word
  does not look like one this can judge. The value of a `--flag=value` is
  judged as its own word."
  [w home]
  (let [w (if (and (str/starts-with? w "-") (str/includes? w "="))
            (subs w (inc (str/index-of w "=")))
            w)
        w (cond
            (and home (or (= w "~") (str/starts-with? w "~/"))) (str home (subs w 1))
            (and home (str/starts-with? w "${HOME}")) (str home (subs w 7))
            (and home (str/starts-with? w "$HOME")) (str home (subs w 5))
            :else w)]
    (when (and (not (str/starts-with? w "-"))
               (or (str/starts-with? w "/") (str/includes? w "..")))
      w)))

(defn outside-reads
  "The existing files and directories `command` names that lie outside `root`
  and every one of `roots` (canonical or not), as canonical paths. Empty when
  it names none.

  A word counts when it looks like a path — absolute, `~`, `$HOME`, or
  climbing with `..` — AND names something that exists. The second half is
  what keeps `sed -n '/pattern/p'` from reading as a path. /tmp and /dev are
  never outside: the shell writes the first anyway, and the second is where
  output is thrown away. `echo` and `printf` print their arguments rather than
  open them.

  A command this cannot decompose names nothing here; the policy already asks
  about those whole."
  [command root roots]
  (let [{:keys [segments malformed]} (shell-split (str/trim (str command)))
        home (System/getenv "HOME")
        allowed (map canonical (concat [root] roots ["/tmp" "/dev"]))]
    (if malformed
      []
      (->> segments
           (mapcat (fn [seg]
                     (let [[h & args] (words (exec-prefix-stripped seg))]
                       ;; `<f` is a read of f, spaced or not
                       (when-not (contains? non-reading-heads h)
                         (remove str/blank? (map #(str/replace-first % #"^<" "") args))))))
           (keep #(path-like % home))
           (map (fn [p] (canonical (if (str/starts-with? p "/") p (str (or root ".") "/" p)))))
           (filter #(.exists (java.io.File. ^String %)))
           (remove (fn [p] (some #(inside? % p) allowed)))
           distinct
           vec))))

(defn- hidden-expansion?
  "Whether the shell would expand something in `s` into text it does not
  show: a command or process substitution, or a variable other than HOME
  (which `path-like` expands itself). Single quotes keep their contents
  literal, as the shell does."
  [s]
  (loop [cs (seq (str s)) q nil]
    (let [[c n] cs]
      (cond
        (nil? c) false
        (= q \') (recur (rest cs) (when-not (= c \') q))
        (and (= c \\) n) (recur (nnext cs) q)
        (and (nil? q) (= c \')) (recur (rest cs) \')
        (= c \") (recur (rest cs) (if q nil \"))
        (= c \`) true
        (and (nil? q) (#{\< \>} c) (= n \()) true
        (and (= c \$) n (or (= n \() (= n \{) (= n \_) (Character/isLetter (char n))))
        (let [braced? (= \{ n)
              id (apply str (take-while #(or (= \_ %) (Character/isLetterOrDigit (char %)))
                                        (if braced? (nnext cs) (rest cs))))]
          (if (and (= "HOME" id) (or (not braced?) (= \} (nth cs (+ 2 (count id)) nil))))
            (recur (rest cs) q)
            true))
        :else (recur (rest cs) q)))))

(defn paths-opaque?
  "Whether where `command` reaches cannot be read off its text, so
  `outside-reads` naming nothing says nothing: an unparseable string, a
  substitution or a variable (`hidden-expansion?`), a glob in a word that
  looks like a path, or a `cd`/`pushd` that leaves `root` — after which a
  relative path means somewhere `outside-reads` did not measure from."
  [command root]
  (let [raw (str/trim (str command))
        {:keys [segments malformed]} (shell-split raw)
        home (System/getenv "HOME")
        root (canonical (or root "."))
        resolve (fn [w] (let [p (or (path-like w home) w)]
                          (canonical (if (str/starts-with? p "/") p (str root "/" p)))))]
    (boolean
     (or malformed
         (hidden-expansion? raw)
         (some (fn [seg]
                 (let [[h & args :as ws] (words (exec-prefix-stripped seg))]
                   (or (some #(some->> (path-like % home) (re-find #"[*?\[]")) ws)
                       (and (#{"cd" "pushd"} h)
                            (let [t (first (remove flag? args))]
                              (or (nil? t) (= "-" t) (not (inside? root (resolve t)))))))))
               segments)))))
