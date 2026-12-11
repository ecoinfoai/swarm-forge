#!/usr/bin/env bb

(ns swarm-delegation-prompt
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.java.shell :as sh]
            [clojure.string :as str])
  (:import (java.time Instant ZoneOffset)
           (java.time.format DateTimeFormatter)))

(def usage-text
  (str "Usage: swarm_delegation_prompt.sh <task-name>\n"
       "Writes .swarmforge/delegation-prompts/<stamp>-<role>-<task>.md for\n"
       "$SWARMFORGE_ROLE and prints its path. Feed it to swarm_delegate.sh."))

(defn exit! [code message]
  (binding [*out* *err*] (println message))
  (System/exit code))

(defn roles-at? [dir]
  (and dir (fs/exists? (fs/path dir ".swarmforge" "roles.tsv"))))

(defn project-root []
  (let [git (sh/sh "git" "rev-parse" "--path-format=absolute" "--git-common-dir")
        parent (when (zero? (:exit git)) (str (fs/parent (str/trim (:out git)))))]
    (cond
      (roles-at? parent) parent
      (roles-at? (str (fs/cwd))) (str (fs/cwd))
      :else (exit! 2 "Cannot find the SwarmForge project root (.swarmforge/roles.tsv)"))))

(defn read-or [path placeholder]
  (if (fs/regular-file? path) (slurp (str path)) placeholder))

(defn header [text key]
  (some (fn [line]
          (when-let [[_ v] (re-matches (re-pattern (str "^" key ":\\s*(.*?)\\s*$")) line)]
            v))
        (take-while (complement str/blank?) (str/split-lines text))))

(defn backlog-id
  "A `backlog-id:` line, else the first TASK-<n> in the card text (as
  idea-to-backlog writes it), else the number of a `task-<n>-...` card name."
  [task task-text]
  (or (some->> (str/split-lines (or task-text ""))
               (some #(second (re-matches #"^backlog-id:\s*(\S+)\s*$" %))))
      (some->> task-text (re-find #"\bTASK-\d+(?:\.\d+)*\b"))
      (some->> (re-find #"^task-(\d+)(?:-|$)" task) second (str "TASK-"))
      task))

(defn backlog-view [root id]
  (let [bin (or (not-empty (System/getenv "SWARMFORGE_BACKLOG_BIN")) "backlog")
        result (try (process/sh {:dir root :continue true} bin "task" "view" id "--plain")
                    (catch Exception _ nil))]
    (if (and result (zero? (:exit result)))
      (str/trim (:out result))
      "(backlog view failed)")))

(defn handoff-candidates [root]
  (mapcat (fn [dir]
            (let [d (fs/path root ".swarmforge" "handoffs" "inbox" dir)]
              (when (fs/directory? d) (filter fs/regular-file? (fs/list-dir d)))))
          ["new" "in_process" "completed"]))

(defn latest-handoff [root task]
  (let [entries (map (fn [f] (let [text (slurp (str f))]
                               {:text text
                                :id (header text "id")
                                :task (header text "task")
                                :mtime (.toMillis (fs/last-modified-time f))
                                :name (str (fs/file-name f))}))
                     (handoff-candidates root))
        by-header (filter #(= task (:task %)) entries)
        matches (if (seq by-header)
                  by-header
                  (filter #(and (nil? (:task %)) (str/includes? (:name %) task)) entries))]
    (last (sort-by (juxt #(or (:id %) "") :mtime) matches))))

(defn stamp []
  (.format (.withZone (DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss") ZoneOffset/UTC)
           (Instant/now)))

(defn build-prompt [{:keys [role task task-text criteria handoff role-text]}]
  (str "# Delegation: " role " — " task "\n\n"
       "Do the task below in this worktree, as the " role " role, and report what you did.\n\n"
       "## Task\n\n" task-text "\n\n"
       "## Acceptance criteria\n\n" criteria "\n\n"
       "## Latest inbound handoff\n\n"
       (if handoff (:text handoff) "(none found)") "\n\n"
       "## Your ownership limits\n\n" role-text "\n\n"
       "## Rules\n\n"
       "- Use TDD: write a failing test first (RED), make it pass with minimal code (GREEN), then REFACTOR with the tests green.\n"
       "- Verify with `just check` before you report done.\n"
       "- Work in this worktree and edit only files the task touches.\n"
       "- Do not commit.\n"
       "- Do not hand off.\n"
       "- Do not run the handoff scripts.\n"
       "- Stay inside the ownership limits above.\n"))

(defn -main [& args]
  (let [task (first args)
        _ (when (or (str/blank? task) (next args)) (exit! 2 usage-text))
        role (or (not-empty (System/getenv "SWARMFORGE_ROLE"))
                 (exit! 2 "SWARMFORGE_ROLE is not set; run this from a SwarmForge role"))
        root (project-root)
        task-file (fs/path root "tasks" (str task ".md"))
        task-text (read-or task-file (str "(no operator task document at tasks/" task ".md)"))
        safe (str/replace task #"[/\\]" "-")
        out (fs/path root ".swarmforge" "delegation-prompts" (str (stamp) "-" role "-" safe ".md"))
        text (build-prompt {:role role :task task
                            :task-text (str/trim task-text)
                            :criteria (backlog-view root (backlog-id task (when (fs/regular-file? task-file) task-text)))
                            :handoff (latest-handoff root task)
                            :role-text (str/trim (read-or (fs/path root "swarmforge" "roles" (str role ".prompt"))
                                                          (str "(no role prompt at swarmforge/roles/" role ".prompt)")))})]
    (fs/create-dirs (fs/parent out))
    (spit (str out) text)
    (println (str (fs/absolutize out)))
    (System/exit 0)))

(apply -main *command-line-args*)
