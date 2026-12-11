#!/usr/bin/env bb

(ns commit-msg-hook
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as sh]
            [clojure.string :as str]))

(defn git-toplevel []
  (let [result (sh/sh "git" "rev-parse" "--show-toplevel")]
    (when (zero? (:exit result))
      (str/trim (:out result)))))

(defn same-path? [a b]
  (try
    (= (str (fs/canonicalize a)) (str (fs/canonicalize b)))
    (catch Exception _
      (= (str a) (str b)))))

(defn roles-file []
  (when-let [root (git-toplevel)]
    (let [direct (fs/path root ".swarmforge" "roles.tsv")]
      (if (fs/exists? direct)
        direct
        (let [common (sh/sh "git" "rev-parse" "--git-common-dir")
              common-path (when (zero? (:exit common))
                            (let [path (fs/path (str/trim (:out common)))]
                              (if (fs/absolute? path) path (fs/absolutize path))))
              candidate (some-> common-path fs/parent (fs/path ".swarmforge" "roles.tsv"))]
          (when (and candidate (fs/exists? candidate))
            candidate))))))

(defn infer-role []
  (when-let [file (roles-file)]
    (let [here (or (git-toplevel) (str (fs/cwd)))]
      (some (fn [line]
              (let [cols (str/split line #"\t")
                    role (first cols)
                    wt (when (>= (count cols) 3) (nth cols 2))]
                (when (and (not-empty role) (not-empty wt) (same-path? wt here))
                  role)))
            (str/split-lines (slurp (str file)))))))

(defn role []
  (or (not-empty (System/getenv "SWARMFORGE_ROLE"))
      (infer-role)))

(defn byline [role-name]
  (str "By " role-name "."))

(defn append-byline [text role-name]
  (str (str/trimr text) "\n\n" (byline role-name) "\n"))

(def default-paths-file
  (some-> *file* fs/parent (fs/path "delegation-paths.default")))

(defn main-checkout-root []
  (let [common (sh/sh "git" "rev-parse" "--git-common-dir")]
    (when (zero? (:exit common))
      (some-> (fs/absolutize (fs/path (str/trim (:out common)))) fs/normalize fs/parent))))

(defn delegation-paths-file
  "Prefers the commit's own worktree, then the main checkout, so role worktrees
  that never received a copy still see the project's list; then the default
  shipped beside this script."
  []
  (->> [(some-> (git-toplevel) (fs/path "swarmforge" "delegation-paths"))
        (some-> (main-checkout-root) (fs/path "swarmforge" "delegation-paths"))
        default-paths-file]
       (filter #(and % (fs/exists? %)))
       first))

(defn parse-globs [text]
  (->> (str/split-lines text)
       (map str/trim)
       (remove #(or (str/blank? %) (str/starts-with? % "#")))
       vec))

(defn load-globs []
  (if-let [file (delegation-paths-file)]
    (parse-globs (slurp (str file)))
    (binding [*out* *err*]
      (println (str "commit-msg: no delegation path list: swarmforge/delegation-paths and "
                    default-paths-file " are both missing"))
      (System/exit 1))))

(defn glob->regex
  "`**/` spans zero or more directories, `**` spans anything, `*` stays in one segment."
  [glob]
  (let [n (count glob)
        sb (StringBuilder.)]
    (loop [i 0]
      (when (< i n)
        (let [c (.charAt glob i)]
          (cond
            (and (= c \*) (< (inc i) n) (= (.charAt glob (inc i)) \*))
            (if (and (< (+ i 2) n) (= (.charAt glob (+ i 2)) \/))
              (do (.append sb "(?:.*/)?") (recur (+ i 3)))
              (do (.append sb ".*") (recur (+ i 2))))
            (= c \*) (do (.append sb "[^/]*") (recur (inc i)))
            (= c \?) (do (.append sb "[^/]") (recur (inc i)))
            :else (do (.append sb (java.util.regex.Pattern/quote (str c))) (recur (inc i)))))))
    (re-pattern (str sb))))

(defn matches-any? [globs path]
  (boolean (some #(re-matches (glob->regex %) path) globs)))

(defn staged-files []
  (let [result (sh/sh "git" "diff" "--cached" "--name-only")]
    (when (zero? (:exit result))
      (remove str/blank? (str/split-lines (:out result))))))

(defn delegated-files [globs files]
  (filter #(matches-any? globs %) files))

(defn delegation-ok? [text]
  (boolean (some #(re-find #"^\s*DELEGATION:.*\bstatus=ok\b" %)
                 (str/split-lines text))))

(defn rejection-message [files]
  (str "commit-msg: files under delegated paths changed without a delegation:\n"
       (str/join "\n" (map #(str "  " %) files)) "\n"
       "Every step that writes or changes project files must be delegated through\n"
       "swarm_delegate.sh (see swarmforge/constitution/articles/local-delegation.prompt);\n"
       "copy the DELEGATION: status=ok summary line into this commit message.\n"
       "To let a path commit without delegation, remove it from\n"
       "swarmforge/delegation-paths.\n"))

(defn merging?
  "A merge brings in other roles' commits, which carried their own delegation."
  []
  (zero? (:exit (sh/sh "git" "rev-parse" "-q" "--verify" "MERGE_HEAD"))))

(defn check-delegation!
  "Exits 1 when delegated paths changed and the message lacks a DELEGATION: status=ok line."
  [msg-file]
  (let [hits (when-not (merging?) (delegated-files (load-globs) (staged-files)))]
    (when (and (seq hits) (not (delegation-ok? (slurp msg-file))))
      (binding [*out* *err*]
        (print (rejection-message hits))
        (flush))
      (System/exit 1))))

(defn -main [& args]
  (when-not (= 1 (count args))
    (System/exit 0))
  (let [msg-file (first args)]
    (when-let [role-name (role)]
      (let [text (slurp msg-file)]
        (when-not (str/includes? text (byline role-name))
          (spit msg-file (append-byline text role-name)))))
    (check-delegation! msg-file))
  (System/exit 0))

(when (= (str *file*) (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
