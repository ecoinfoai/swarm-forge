#!/usr/bin/env bb

(ns swarm-delegate
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.java.shell :as sh]
            [clojure.string :as str])
  (:import (java.time Instant ZoneOffset)
           (java.time.format DateTimeFormatter)))

(def usage-text
  (str "Usage: swarm_delegate.sh [--model <model>] [--effort <level>] <prompt-file>\n"
       "Runs the prompt through `claude -p` in this worktree. The model and effort\n"
       "come from swarmforge/delegation.tsv for $SWARMFORGE_ROLE unless given.\n"
       "SWARMFORGE_DELEGATE_TIMEOUT sets the time limit in seconds (default 1800)."))

;; The longest delegation measured so far took 7 minutes. A Claude run that
;; refuses without output, or waits on a background job, would otherwise hold
;; the role forever.
(def default-timeout-seconds 1800)

(def ledger-header
  ["started_at" "role" "model" "effort" "duration_ms" "num_turns"
   "input_tokens" "output_tokens" "cost_usd" "status" "log"])

(defn exit! [code message]
  (binding [*out* *err*] (println message))
  (System/exit code))

(defn parse-args [args]
  (loop [args args opts {}]
    (let [[flag value & more] args]
      (cond
        (empty? args) opts
        (#{"--model" "--effort"} flag)
        (if (str/blank? value)
          (exit! 2 (str "Missing value for " flag "\n" usage-text))
          (recur more (assoc opts (keyword (subs flag 2)) value)))
        (str/starts-with? flag "-") (exit! 2 (str "Unknown option: " flag "\n" usage-text))
        (:prompt opts) (exit! 2 (str "Only one prompt file is allowed\n" usage-text))
        :else (recur (rest args) (assoc opts :prompt flag))))))

(defn roles-at? [dir]
  (and dir (fs/exists? (fs/path dir ".swarmforge" "roles.tsv"))))

(defn project-root []
  (let [git (sh/sh "git" "rev-parse" "--path-format=absolute" "--git-common-dir")
        parent (when (zero? (:exit git)) (str (fs/parent (str/trim (:out git)))))]
    (cond
      (roles-at? parent) parent
      (roles-at? (str (fs/cwd))) (str (fs/cwd))
      :else (exit! 2 "Cannot find the SwarmForge project root (.swarmforge/roles.tsv)"))))

(defn delegation-table [root]
  (let [file (fs/path root "swarmforge" "delegation.tsv")]
    (if (fs/exists? file)
      (->> (str/split-lines (slurp (str file)))
           (remove #(or (str/blank? %) (str/starts-with? (str/trim %) "#")))
           (map #(str/split (str/trim %) #"\s+"))
           (into {} (map (fn [[role model effort]] [role {:model model :effort effort}]))))
      {})))

(defn read-prompt [path]
  (cond
    (nil? path) (exit! 2 usage-text)
    (not (fs/regular-file? path)) (exit! 2 (str "Prompt file not found: " path))
    :else (let [text (slurp path)]
            (if (str/blank? text)
              (exit! 2 (str "Prompt file is empty: " path))
              text))))

(defn timeout-seconds []
  (let [value (System/getenv "SWARMFORGE_DELEGATE_TIMEOUT")]
    (cond
      (str/blank? value) default-timeout-seconds
      (re-matches #"[1-9][0-9]*" value) (parse-long value)
      :else (exit! 2 (str "SWARMFORGE_DELEGATE_TIMEOUT must be a positive number of seconds, got: " value)))))

(defn run-claude
  "Runs Claude and returns its result, or a timeout result after stopping the
  whole process tree when it runs past `limit` seconds."
  [argv text env limit]
  (let [proc (process/process argv {:in text :out :string :err :string :env env})
        done (deref proc (* 1000 limit) ::timeout)]
    (if (= ::timeout done)
      (do (process/destroy-tree proc)
          {:exit 124 :out "" :timeout? true
           :err (str "Claude did not finish within " limit " s; stopped it.")})
      done)))

(defn claude-argv [model effort]
  (cond-> [(or (not-empty (System/getenv "SWARMFORGE_CLAUDE")) "claude") "-p" "--model" model]
    effort (into ["--effort" effort])
    true (into ["--permission-mode" "bypassPermissions" "--output-format" "json"])))

(defn parse-result [text]
  (try (json/parse-string text true) (catch Exception _ nil)))

(defn stamp [^Instant instant pattern]
  (.format (.withZone (DateTimeFormatter/ofPattern pattern) ZoneOffset/UTC) instant))

(defn append-ledger! [root row]
  (let [file (fs/path root ".swarmforge" "delegations.tsv")
        line #(str (str/join "\t" %) "\n")]
    (fs/create-dirs (fs/parent file))
    (when-not (fs/exists? file) (spit (str file) (line ledger-header)))
    (spit (str file) (line row) :append true)))

(defn -main [& args]
  (let [{:keys [prompt] :as opts} (parse-args args)
        text (read-prompt prompt)
        role (or (not-empty (System/getenv "SWARMFORGE_ROLE"))
                 (exit! 2 "SWARMFORGE_ROLE is not set; run this from a SwarmForge role"))
        root (project-root)
        entry (get (delegation-table root) role)
        model (or (:model opts) (:model entry)
                  (exit! 2 (str "No delegation model for role " role
                                "; add it to swarmforge/delegation.tsv or pass --model")))
        effort (or (:effort opts) (when-not (:model opts) (:effort entry)))
        limit (timeout-seconds)
        started (Instant/now)
        ;; Without these, Claude Code bills the API account instead of using
        ;; the subscription login.
        env (dissoc (into {} (System/getenv)) "ANTHROPIC_API_KEY" "ANTHROPIC_AUTH_TOKEN")
        result (run-claude (claude-argv model effort) text env limit)
        wall-ms (- (.toEpochMilli (Instant/now)) (.toEpochMilli started))
        raw (if (str/blank? (:out result)) (:err result) (:out result))
        parsed (parse-result (:out result))
        ok? (and (zero? (:exit result)) parsed (false? (:is_error parsed)))
        status (cond ok? "ok" (:timeout? result) "timeout" :else "error")
        log (str (fs/path root ".swarmforge" "delegations"
                          (str (stamp started "yyyyMMdd'T'HHmmssSSS'Z'") "-" role ".json")))
        duration-ms (or (:duration_ms parsed) wall-ms)]
    (fs/create-dirs (fs/parent log))
    (spit log raw)
    (append-ledger! root [(stamp started "yyyy-MM-dd'T'HH:mm:ss'Z'") role model (or effort "")
                          duration-ms (or (:num_turns parsed) "")
                          (or (get-in parsed [:usage :input_tokens]) "")
                          (or (get-in parsed [:usage :output_tokens]) "")
                          (or (:total_cost_usd parsed) "") status log])
    (println (if parsed (:result parsed) raw))
    (println (str "DELEGATION: role=" role " model=" model " effort=" (or effort "default")
                  " seconds=" (format "%.1f" (/ duration-ms 1000.0))
                  " turns=" (or (:num_turns parsed) "")
                  " cost_usd=" (or (:total_cost_usd parsed) "")
                  " status=" status " log=" log))
    (System/exit (if ok? 0 1))))

(apply -main *command-line-args*)
