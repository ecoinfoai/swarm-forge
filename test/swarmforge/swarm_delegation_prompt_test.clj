(ns swarmforge.swarm-delegation-prompt-test
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def scripts-dir
  (str (fs/absolutize (fs/path "swarmforge" "scripts"))))

(defn tmp-dir []
  (str (fs/create-temp-dir {:prefix "swarmforge-delegation-prompt-test."})))

(defn write-file [path text]
  (fs/create-dirs (fs/parent path))
  (spit (str path) text))

(defn setup-project! [root]
  (sh/sh "git" "init" "-q" (str root))
  (write-file (fs/path root ".swarmforge" "roles.tsv")
              (str "coder\tcoder\t" root "\tswarmforge-coder\tCoder\tpi\ttask\n"))
  (write-file (fs/path root "swarmforge" "roles" "coder.prompt")
              "CODER-OWNS: only src files for the task.\n")
  root)

(defn fake-backlog!
  "A `backlog` fake by absolute path that records its argv and prints `output`."
  [root output exit-code]
  (let [bin (str (fs/path root "bin" "backlog"))]
    (write-file bin (str "#!/usr/bin/env bash\n"
                         "printf '%s\\n' \"$@\" > \"" root "/backlog.argv\"\n"
                         "cat <<'EOF_OUT'\n" output "\nEOF_OUT\n"
                         "exit " exit-code "\n"))
    (sh/sh "chmod" "+x" bin)
    bin))

(defn handoff! [root dir name id task body]
  (write-file (fs/path root ".swarmforge" "handoffs" "inbox" dir name)
              (str "id: " id "\nfrom: specifier\nto: coder\ntask: " task "\n\n" body "\n")))

(defn run-prompt [root backlog role & args]
  (apply sh/sh (concat [(str (fs/path scripts-dir "swarm_delegation_prompt.sh"))] args
                       [:dir root
                        :env (cond-> (-> (into {} (System/getenv))
                                         (dissoc "SWARMFORGE_ROLE" "SWARMFORGE_BACKLOG_BIN")
                                         (assoc "SWARMFORGE_BACKLOG_BIN" backlog))
                               role (assoc "SWARMFORGE_ROLE" role))])))

(defn prompt-text [result]
  (slurp (str/trim (:out result))))

(deftest prompt-collects-task-criteria-handoff-role-and-rules
  ;; Given a task document, backlog criteria, an inbound handoff and a role prompt
  ;; When the prompt is generated
  ;; Then the file lands under delegation-prompts, its path is printed, and it
  ;; holds every section plus the TDD rules and the three prohibitions
  (let [root (setup-project! (tmp-dir))
        backlog (fake-backlog! root "CRITERIA-FROM-BACKLOG" 0)]
    (write-file (fs/path root "tasks" "feat-x.md") "TASK-DOC-BODY\nbacklog-id: TASK-42\n")
    (handoff! root "new" "a.handoff" "20260101T000000_1_from_specifier" "feat-x" "HANDOFF-BODY")
    (let [result (run-prompt root backlog "coder" "feat-x")
          out (str/trim (:out result))
          text (prompt-text result)]
      (is (zero? (:exit result)) (:err result))
      (is (= 1 (count (str/split-lines out))))
      (is (str/starts-with? out (str root "/.swarmforge/delegation-prompts/")))
      (is (re-find #"/\d{8}-\d{6}-coder-feat-x\.md$" out))
      (doseq [needle ["TASK-DOC-BODY" "CRITERIA-FROM-BACKLOG" "HANDOFF-BODY"
                      "CODER-OWNS" "RED" "GREEN" "REFACTOR" "just check"
                      "do not commit" "do not hand off" "do not run the handoff scripts"]]
        (is (str/includes? (str/lower-case text) (str/lower-case needle)) needle))
      (is (str/includes? (slurp (str (fs/path root "backlog.argv"))) "TASK-42")))))

(deftest prompt-degrades-gracefully-on-missing-inputs
  ;; Given no task document, a failing backlog and no handoff
  ;; When the prompt is generated
  ;; Then it still succeeds with placeholder lines
  (let [root (setup-project! (tmp-dir))
        backlog (fake-backlog! root "boom" 1)
        result (run-prompt root backlog "coder" "feat-y")
        text (prompt-text result)]
    (is (zero? (:exit result)) (:err result))
    (is (str/includes? text "(no operator task document at tasks/feat-y.md)"))
    (is (str/includes? text "(backlog view failed)"))
    (is (str/includes? text "(none found)"))))

(deftest newest-inbound-handoff-wins-across-folders
  ;; Given two handoffs for one task, the newer id sitting in completed
  ;; When the prompt is generated
  ;; Then the higher id wins over the older one in new
  (let [root (setup-project! (tmp-dir))
        backlog (fake-backlog! root "c" 0)]
    (handoff! root "new" "old.handoff" "20260101T000000_1_from_a" "feat-z" "OLD-BODY")
    (handoff! root "completed" "newer.handoff" "20260202T000000_1_from_a" "feat-z" "NEWER-BODY")
    (let [text (prompt-text (run-prompt root backlog "coder" "feat-z"))]
      (is (str/includes? text "NEWER-BODY"))
      (is (not (str/includes? text "OLD-BODY"))))))

(deftest handoff-matches-by-task-header
  ;; Given a similarly named other-task file and the real one
  ;; When the prompt is generated
  ;; Then only the file whose task: header equals the task name is used
  (let [root (setup-project! (tmp-dir))
        backlog (fake-backlog! root "c" 0)]
    (handoff! root "new" "feat-w.handoff" "20260303T000000_1_from_a" "feat-w-other" "OTHER-BODY")
    (handoff! root "new" "zzz.handoff" "20260101T000000_1_from_a" "feat-w" "RIGHT-BODY")
    (let [text (prompt-text (run-prompt root backlog "coder" "feat-w"))]
      (is (str/includes? text "RIGHT-BODY"))
      (is (not (str/includes? text "OTHER-BODY"))))))

(deftest prompt-refuses-bad-usage
  ;; Given a missing role or a missing task argument
  ;; When the script runs
  ;; Then it exits 2 with usage on stderr
  (let [root (setup-project! (tmp-dir))
        backlog (fake-backlog! root "c" 0)]
    (testing "no role"
      (let [r (run-prompt root backlog nil "feat-x")]
        (is (= 2 (:exit r)))
        (is (str/includes? (:err r) "SWARMFORGE_ROLE is not set"))))
    (testing "no task"
      (let [r (run-prompt root backlog "coder")]
        (is (= 2 (:exit r)))
        (is (str/includes? (:err r) "Usage: swarm_delegation_prompt.sh"))))))

(deftest backlog-id-comes-from-the-card-text
  ;; Given a card named task-<n>-<slug> whose document says "backlog task TASK-<n>"
  ;; When the prompt is generated
  ;; Then Backlog is asked for TASK-<n>, not for the card name
  (let [root (setup-project! (tmp-dir))
        backlog (fake-backlog! root "CRITERIA" 0)]
    (write-file (fs/path root "tasks" "task-3-parse-csv.md")
                "Implement backlog task TASK-3. Read it with `backlog task view TASK-3 --plain`.\n")
    (run-prompt root backlog "coder" "task-3-parse-csv")
    (is (= "task\nview\nTASK-3\n--plain\n" (slurp (str (fs/path root "backlog.argv")))))))

(deftest backlog-id-falls-back-to-the-card-name-number
  ;; Given a card named task-<n>-<slug> without a task document
  ;; When the prompt is generated
  ;; Then Backlog is asked for TASK-<n>
  (let [root (setup-project! (tmp-dir))
        backlog (fake-backlog! root "CRITERIA" 0)]
    (run-prompt root backlog "coder" "task-7-report")
    (is (= "task\nview\nTASK-7\n--plain\n" (slurp (str (fs/path root "backlog.argv")))))))
