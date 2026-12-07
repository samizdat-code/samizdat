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

(ns samizdat.memory.links
  "Which memories are ABOUT a file: the ones that name it, by path or by the
  namespace it declares, or name a file it imports (karamazov-81fp).

  Why it exists. A model recalls by words, and a memory written in other
  words than the task's is not found: in a mocked probe GLM recalled in every
  episode and still missed the one fact that decided the task in 8 of 12,
  while the same memory listed after the read of a file that imports the file
  it names was taken up 12 times in 12. So the link is made from what the
  model is already looking at, the file, and not from what it thinks to ask.

  Mechanism only: what a file imports and which memories name a set of files.
  Whether, when and how many to show is :tool/dispatch's call, from gates.edn
  :memory-links."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [jolt-lsp.extract :as lsp-extract]
            [samizdat.repl :as repl]))

(defn- slurp-under [root rel]
  (let [f (io/file root rel)]
    (when (.isFile f) (try (slurp f) (catch Throwable _ nil)))))

(defn- rel-to [root abs]
  (let [r (str (.getCanonicalPath (io/file root)) "/")
        a (.getCanonicalPath (io/file abs))]
    (when (str/starts-with? a r) (subs a (count r)))))

(defn- clojure? [path] (boolean (re-find #"\.clj[cs]?$" path)))
(defn- python? [path] (str/ends-with? path ".py"))

(defn- ns->file
  "The project file that declares namespace `ns`, under one of the source
  roots `root` declares, as a root-relative path; nil when it is a library's."
  [root ns]
  (let [stem (-> ns (str/replace "-" "_") (str/replace "." "/"))]
    (first (for [src (repl/declared-roots root)
                 ext [".clj" ".cljc" ".cljs"]
                 :let [f (io/file src (str stem ext))]
                 :when (.isFile f)
                 :let [rel (rel-to root f)]
                 :when rel]
             rel))))

(defn- module->file
  "The project file for Python module `mod` (a.b.c → a/b/c.py, or the
  package's a/b/c/__init__.py), relative to the root; nil when it is not
  the project's."
  [root mod]
  (let [stem (str/replace mod "." "/")]
    (first (filter #(.isFile (io/file root %)) [(str stem ".py") (str stem "/__init__.py")]))))

(defn- python-imports [root source]
  (distinct
   (for [[_ from names plain] (re-seq #"(?m)^[ \t]*(?:from[ \t]+([\w.]+)[ \t]+import[ \t]+\(?([\w \t,]+)\)?|import[ \t]+([\w.]+))" source)
         f (if plain
             [(module->file root plain)]
             ;; `from a.b import c` names either a module a/b/c.py or a name
             ;; in a/b; a module is the more specific link, and is taken when
             ;; it exists.
             (let [mods (keep #(module->file root (str from "." (str/trim %)))
                              (remove str/blank? (str/split names #",")))]
               (if (seq mods) mods [(module->file root from)])))
         :when f]
     f)))

(defn imports
  "The project files the file at root-relative `path` imports: a Clojure
  ns's requires that resolve under the declared source paths, or a Python
  file's imports that resolve under the root. Anything else, or a file that
  cannot be read, imports nothing."
  [root path]
  (let [path (str path)
        source (slurp-under root path)]
    (vec (cond
           (nil? source) []
           (clojure? path)
           (keep #(ns->file root (str %))
                 (try (lsp-extract/required-namespaces source path) (catch Throwable _ #{})))
           (python? path) (remove #{path} (python-imports root source))
           :else []))))

(defn- declared-ns [root path]
  (when (clojure? path)
    (some-> (slurp-under root path)
            (as-> s (try (lsp-extract/ns-name s path) (catch Throwable _ nil)))
            str not-empty)))

(defn- names-of
  "What a memory could call the file at `path`: the path, and the namespace
  it declares."
  [root path]
  (cond-> [path] (declared-ns root path) (conj (declared-ns root path))))

(defn- mentions?
  "Whether `content` names `nm` as a whole token: `app.db` is not named by
  `app.dbx`, nor `src/a.clj` by `src/a.cljs`."
  [content nm]
  (boolean (re-find (re-pattern (str "(?<![\\w.\\-/])" (java.util.regex.Pattern/quote nm) "(?![\\w\\-]|\\.\\w)"))
                    (str content))))

(defn- layers
  "The files around `path` out to `depth` import hops, nearest first, each
  file once: [[path] [its imports] [theirs] ...]."
  [root path depth]
  (loop [out [[path]] seen #{path} frontier [path] d 0]
    (if (>= d depth)
      out
      (let [nxt (vec (distinct (remove seen (mapcat #(imports root %) frontier))))]
        (if (empty? nxt)
          out
          (recur (conj out nxt) (into seen nxt) nxt (inc d)))))))

(defn- project-relative
  "`path` as the root-relative path the links are keyed on: an absolute path
  under the root loses the root, a leading ./ goes."
  [root path]
  (let [p (str path)]
    (if (.isAbsolute (io/file p))
      (or (rel-to root p) p)
      (str/replace p #"^(\./)+" ""))))

(defn linked
  "The memories in `memories` (rows with :id and :content) about the file at
  root-relative `path` or the files it imports out to `:depth` hops, nearest
  file first and, within one file, a path mention before a namespace one.
  Each carries `:about`, the root-relative file it was linked through.
  Rows whose :pattern_key starts with one of `:skip-pattern-prefixes` are
  left out: derived facts that name a path because a command did, not
  because they say anything about the file."
  [memories root path {:keys [depth skip-pattern-prefixes] :or {depth 1}}]
  (let [skip? (fn [m] (some #(str/starts-with? (str (:pattern_key m)) %) skip-pattern-prefixes))
        pool (remove skip? memories)]
    (->> (layers root (project-relative root path) depth)
         (mapcat identity)
         (mapcat (fn [f] (map #(vector f %) (names-of root f))))
         (mapcat (fn [[f nm]] (map #(assoc % :about f) (filter #(mentions? (:content %) nm) pool))))
         (reduce (fn [[out seen] m] (if (seen (:id m)) [out seen] [(conj out m) (conj seen (:id m))]))
                 [[] #{}])
         first)))

(defn changed-since?
  "Whether a memory written at `created-at` (an ISO-8601 string, as the
  knowledge table keeps it) predates `last-commit` (an Instant, or nil) of
  the file it is about: the file has moved since, so what the memory says is
  a lead to check rather than a fact (karamazov-oxmb, after operandi's
  findings ledger). Nothing known, nothing said."
  [created-at last-commit]
  (boolean
   (when last-commit
     (when-let [t (try (java.time.Instant/parse (str created-at)) (catch Throwable _ nil))]
       (.isAfter ^java.time.Instant last-commit t)))))

;; --- which files a call read ---------------------------------------------------
;;
;; The first live run read every file through `shell` (`cat a; cat b`) and a
;; batch of read_file calls, and only a read_file that was a reply's LAST call
;; reached the dispatch cell: the memory that decided the task never showed.
;; So the files a call read are collected from every way it can read one.

(defn- existing-file [root base tok]
  (let [p (str/replace (str tok) #"^['\"]|['\"]$" "")
        rel (if (.isAbsolute (io/file p)) (rel-to root p) (str (when (seq base) (str base "/")) p))
        rel (some-> rel (str/replace #"^(\./)+" ""))]
    (when (and rel (.isFile (io/file root rel)) (rel-to root (io/file root rel)))
      (rel-to root (io/file root rel)))))

(defn- cd-to
  "Where `cd target` leaves a command that was at `base`: a root-relative
  directory (\"\" for the root itself), or nil once it is outside the root,
  where a relative read is not a project file. `base` nil is outside already.
  An absolute target used to be joined under the root, and io/file refuses
  that: `cd /abs && ...` threw out of the dispatch cell and killed every
  worker that ran one (run da3ee90b)."
  [root base target]
  (let [t (str/replace (str target) #"^['\"]|['\"]$" "")
        home (System/getProperty "user.home")
        t (cond (or (str/blank? t) (= "~" t)) home
                (str/starts-with? t "~/") (str home (subs t 1))
                :else t)
        dir (cond (.isAbsolute (io/file t)) (io/file t)
                  base (io/file (str root (when (seq base) (str "/" base))) t))]
    (when (and dir (.isDirectory ^java.io.File dir))
      (let [canon (.getCanonicalPath ^java.io.File dir)]
        (if (= canon (.getCanonicalPath (io/file root)))
          ""
          (rel-to root canon))))))

(defn- shell-reads
  "The project files a shell command hands to one of `readers` as an
  argument: `cat a b`, `head -n 5 a`, `sed -n '1,9p' a`, each segment of a
  `;`, `&&`, `||` or `|` chain, following each `cd` — none while it is
  outside the root."
  [root command readers]
  (let [readers (set readers)]
    (loop [segs (str/split (str command) #"&&|\|\||;|\||\n") base "" out []]
      (if-let [seg (first segs)]
        (let [toks (remove #(re-find #"^\w+=" %) (str/split (str/trim seg) #"\s+"))
              head (some-> (first toks) (str/split #"/") last)]
          (cond
            (= "cd" head)
            (recur (rest segs) (cd-to root base (second toks)) out)

            (nil? base) (recur (rest segs) base out)

            (readers head)
            (recur (rest segs) base
                   (into out (keep #(when-not (str/starts-with? % "-") (existing-file root base %)) (rest toks))))
            :else (recur (rest segs) base out)))
        (vec (distinct out))))))

(defn- eval-reads
  "The project files code-mode code reads with one of `readers` given a
  literal path: (cat \"a\"), (head \"a\" 20), (slurp \"a\")."
  [root code readers]
  (let [pat (re-pattern (str "\\((?:[\\w.\\-]+/)?(?:"
                             (str/join "|" (map #(java.util.regex.Pattern/quote %) readers))
                             ")\\s+\"([^\"]+)\""))]
    (vec (distinct (keep #(existing-file root "" (second %)) (re-seq pat (str code)))))))

(defn read-paths
  "The root-relative project files `call` ({:name :args}) read: a file
  tool's path arguments, the files a shell command passes to a reader, the
  files code-mode code reads by a literal path. Only files that exist."
  [root {:keys [name args]} {:keys [path-args shell-readers eval-readers]}]
  (let [arg (fn [k] (or (get args (keyword k)) (get args k)))]
    (case (str name)
      "shell" (shell-reads root (arg "command") shell-readers)
      "eval" (eval-reads root (arg "code") eval-readers)
      (vec (distinct (for [k path-args
                           :let [v (arg k)]
                           p (if (sequential? v) v [v])
                           :when (string? p)
                           :let [f (existing-file root "" (project-relative root p))]
                           :when f]
                       f))))))
