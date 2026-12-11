(ns swarmforge.delegate-test
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def scripts-dir
  (str (fs/absolutize (fs/path "swarmforge" "scripts"))))

(defn script [name]
  (str (fs/path scripts-dir name)))

(defn tmp-dir []
  (str (fs/create-temp-dir {:prefix "swarmforge-delegate-test."})))

(defn write-file [path text]
  (fs/create-dirs (fs/parent path))
  (spit (str path) text))

(def ok-json
  (str "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,"
       "\"duration_ms\":4200,\"num_turns\":7,\"result\":\"Implemented TASK-1.\","
       "\"total_cost_usd\":0.25,"
       "\"usage\":{\"input_tokens\":120,\"output_tokens\":3400}}"))

(defn fake-claude!
  "Puts a `claude` on PATH that records its argv, stdin and cwd, prints
  `output` and exits with `exit-code`."
  [root output exit-code]
  (let [bin (fs/path root "bin")
        out-file (fs/path root "claude.out")]
    (fs/create-dirs bin)
    (spit (str out-file) output)
    (write-file (fs/path bin "claude")
                (str "#!/usr/bin/env bash\n"
                     "printf '%s\\n' \"$@\" > \"$FAKE_DIR/argv\"\n"
                     "cat > \"$FAKE_DIR/stdin\"\n"
                     "pwd > \"$FAKE_DIR/cwd\"\n"
                     "env > \"$FAKE_DIR/env\"\n"
                     "cat \"$FAKE_DIR/claude.out\"\n"
                     "exit " exit-code "\n"))
    (sh/sh "chmod" "+x" (str (fs/path bin "claude")))
    (str bin)))

(defn setup-project!
  "A SwarmForge project root with a coder worktree and a delegation table."
  [root table]
  (let [worktree (fs/path root ".worktrees" "coder")]
    (sh/sh "git" "init" "-q" (str root))
    (sh/sh "git" "-C" (str root) "commit" "-q" "--allow-empty" "-m" "init"
           :env {"PATH" (System/getenv "PATH") "GIT_CONFIG_NOSYSTEM" "1"
                 "GIT_AUTHOR_NAME" "t" "GIT_AUTHOR_EMAIL" "t@example.invalid"
                 "GIT_COMMITTER_NAME" "t" "GIT_COMMITTER_EMAIL" "t@example.invalid"
                 "HOME" (str root)})
    (sh/sh "git" "-C" (str root) "worktree" "add" "-q" "-b" "swarmforge-coder" (str worktree))
    (write-file (fs/path root ".swarmforge" "roles.tsv")
                (str "specifier\tmaster\t" root "\tswarmforge-specifier\tSpecifier\tpi\ttask\n"
                     "coder\tcoder\t" worktree "\tswarmforge-coder\tCoder\tpi\ttask\n"))
    (when table
      (write-file (fs/path root "swarmforge" "delegation.tsv") table))
    (write-file (fs/path worktree "prompt.md") "Implement TASK-1 with TDD.\n")
    (str worktree)))

(defn delegate
  "Runs the delegate with the fake named by absolute path, so a login shell
  that rebuilds PATH can never reach a real `claude`."
  [root worktree role & args]
  (apply sh/sh (concat [(script "swarm_delegate.sh")] args
                       [:dir worktree
                        :env (cond-> (-> (into {} (System/getenv))
                                         (dissoc "SWARMFORGE_ROLE")
                                         (assoc "SWARMFORGE_CLAUDE" (str (fs/path root "bin" "claude"))
                                                "FAKE_DIR" (str root)
                                                "ANTHROPIC_API_KEY" "sk-test-should-not-leak"
                                                "ANTHROPIC_AUTH_TOKEN" "tok-test-should-not-leak"))
                               role (assoc "SWARMFORGE_ROLE" role))])))

(defn ledger-rows [root]
  (let [file (fs/path root ".swarmforge" "delegations.tsv")]
    (when (fs/exists? file)
      (map #(str/split % #"\t" -1) (str/split-lines (slurp (str file)))))))

(def table "# role\tmodel\teffort\ncoder\tsonnet\thigh\narchitect\topus\txhigh\n")

(deftest delegate-runs-claude-with-the-role-model-in-the-worktree
  ;; Given a coder worktree whose role maps to sonnet/high in delegation.tsv
  ;; When the coder delegates a prompt file
  ;; Then claude runs headless in that worktree with that model and effort,
  ;; full permissions, JSON output, and the prompt on stdin
  (let [root (tmp-dir)
        worktree (setup-project! root table)]
    (fake-claude! root ok-json 0)
    (let [result (delegate root worktree "coder" "prompt.md")
          argv (str/split-lines (slurp (str (fs/path root "argv"))))]
      (is (zero? (:exit result)) (:err result))
      (is (= ["-p" "--model" "sonnet" "--effort" "high"
              "--permission-mode" "bypassPermissions" "--output-format" "json"]
             argv))
      (is (= "Implement TASK-1 with TDD.\n" (slurp (str (fs/path root "stdin")))))
      (is (= (str (fs/canonicalize worktree))
             (str (fs/canonicalize (str/trim (slurp (str (fs/path root "cwd")))))))))))

(deftest delegate-prints-the-result-and-a-summary-line
  ;; Given a successful delegation
  ;; When it finishes
  ;; Then the role sees Claude's result text and one DELEGATION summary line
  (let [root (tmp-dir)
        worktree (setup-project! root table)]
    (fake-claude! root ok-json 0)
    (let [out (:out (delegate root worktree "coder" "prompt.md"))]
      (is (str/includes? out "Implemented TASK-1."))
      (is (re-find #"(?m)^DELEGATION: role=coder model=sonnet effort=high seconds=4\.2 turns=7 cost_usd=0\.25 status=ok log=\S+\.json$"
                   out)))))

(deftest delegate-keeps-the-raw-output-and-appends-a-ledger-row
  ;; Given two successful delegations
  ;; When they finish
  ;; Then each raw output is kept under .swarmforge/delegations and the
  ;; project ledger has a header and one measurement row per delegation
  (let [root (tmp-dir)
        worktree (setup-project! root table)]
    (fake-claude! root ok-json 0)
    (delegate root worktree "coder" "prompt.md")
    (delegate root worktree "coder" "prompt.md")
    (let [[header & rows] (ledger-rows root)
          row (first rows)]
      (is (= ["started_at" "role" "model" "effort" "duration_ms" "num_turns"
              "input_tokens" "output_tokens" "cost_usd" "status" "log"]
             header))
      (is (= 2 (count rows)))
      (is (= ["coder" "sonnet" "high" "4200" "7" "120" "3400" "0.25" "ok"]
             (subvec row 1 10)))
      (is (= ok-json (slurp (nth row 10)))))))

(deftest delegate-flags-override-the-table
  ;; Given a role in the table
  ;; When --model and --effort are passed
  ;; Then they win over the table
  (let [root (tmp-dir)
        worktree (setup-project! root table)]
    (fake-claude! root ok-json 0)
    (delegate root worktree "coder" "--model" "opus" "--effort" "max" "prompt.md")
    (let [argv (str/split-lines (slurp (str (fs/path root "argv"))))]
      (is (= ["--model" "opus" "--effort" "max"] (subvec argv 1 5))))))

(deftest delegate-reports-a-claude-error-and-still-records-it
  ;; Given Claude answers but marks the run as an error
  ;; When the role delegates
  ;; Then the delegation exits 1, says status=error, and the ledger keeps it
  (let [root (tmp-dir)
        worktree (setup-project! root table)]
    (fake-claude! root (str/replace ok-json "\"is_error\":false" "\"is_error\":true") 0)
    (let [result (delegate root worktree "coder" "prompt.md")]
      (is (= 1 (:exit result)))
      (is (str/includes? (:out result) "status=error"))
      (is (= "error" (nth (second (ledger-rows root)) 9))))))

(deftest delegate-fails-when-claude-exits-without-json
  ;; Given Claude exits non-zero with plain text
  ;; When the role delegates
  ;; Then the delegation exits 1, shows that text, and keeps it in the log
  (let [root (tmp-dir)
        worktree (setup-project! root table)]
    (fake-claude! root "API Error: rate limited" 1)
    (let [result (delegate root worktree "coder" "prompt.md")
          row (second (ledger-rows root))]
      (is (= 1 (:exit result)))
      (is (str/includes? (str (:out result) (:err result)) "API Error: rate limited"))
      (is (= "error" (nth row 9)))
      (is (= "API Error: rate limited" (slurp (nth row 10)))))))

(deftest delegate-refuses-bad-usage-without-calling-claude
  ;; Given misuse: no prompt file, an empty prompt, no role, an unmapped role
  ;; When the role delegates
  ;; Then it exits 2 with an English reason and never starts Claude
  (let [root (tmp-dir)
        worktree (setup-project! root table)]
    (fake-claude! root ok-json 0)
    (write-file (fs/path worktree "empty.md") "  \n")
    (testing "missing prompt file"
      (let [r (delegate root worktree "coder" "nope.md")]
        (is (= 2 (:exit r)))
        (is (str/includes? (:err r) "Prompt file not found: nope.md"))))
    (testing "no prompt argument"
      (let [r (delegate root worktree "coder")]
        (is (= 2 (:exit r)))
        (is (str/includes? (:err r) "Usage: swarm_delegate.sh"))))
    (testing "empty prompt"
      (let [r (delegate root worktree "coder" "empty.md")]
        (is (= 2 (:exit r)))
        (is (str/includes? (:err r) "Prompt file is empty: empty.md"))))
    (testing "role not set"
      (let [r (delegate root worktree nil "prompt.md")]
        (is (= 2 (:exit r)))
        (is (str/includes? (:err r) "SWARMFORGE_ROLE is not set"))))
    (testing "role missing from the table"
      (let [r (delegate root worktree "refactorer" "prompt.md")]
        (is (= 2 (:exit r)))
        (is (str/includes? (:err r) "No delegation model for role refactorer"))))
    (is (not (fs/exists? (fs/path root "argv"))))
    (is (nil? (ledger-rows root)))))

(deftest delegate-works-without-a-table-when-the-model-is-given
  ;; Given a project with no delegation.tsv
  ;; When the role passes --model
  ;; Then Claude runs with that model and no --effort flag
  (let [root (tmp-dir)
        worktree (setup-project! root nil)]
    (fake-claude! root ok-json 0)
    (let [result (delegate root worktree "coder" "--model" "sonnet" "prompt.md")
          argv (str/split-lines (slurp (str (fs/path root "argv"))))]
      (is (zero? (:exit result)) (:err result))
      (is (= ["-p" "--model" "sonnet" "--permission-mode" "bypassPermissions"
              "--output-format" "json"]
             argv)))))

(deftest delegate-strips-api-credentials-so-claude-uses-the-subscription
  ;; Given the role's environment carries ANTHROPIC_API_KEY and ANTHROPIC_AUTH_TOKEN
  ;; When the role delegates
  ;; Then Claude starts without them, so it signs in with the subscription
  ;; login instead of billing an API account
  (let [root (tmp-dir)
        worktree (setup-project! root table)]
    (fake-claude! root ok-json 0)
    (delegate root worktree "coder" "prompt.md")
    (let [env (slurp (str (fs/path root "env")))]
      (is (str/includes? env "FAKE_DIR="))
      (is (not (str/includes? env "ANTHROPIC_API_KEY")))
      (is (not (str/includes? env "ANTHROPIC_AUTH_TOKEN"))))))

(defn slow-claude!
  "Puts a fake `claude` that never answers within the test's time limit."
  [root]
  (write-file (fs/path root "bin" "claude")
              "#!/usr/bin/env bash\ncat > /dev/null\nsleep 60\necho never\n")
  (sh/sh "chmod" "+x" (str (fs/path root "bin" "claude"))))

(deftest delegate-stops-claude-at-the-time-limit
  ;; Given Claude hangs (a silent refusal, or waiting on a background job)
  ;; When the role delegates with a 1-second limit
  ;; Then the delegation stops it, exits 1 with status=timeout, and records it
  (let [root (tmp-dir)
        worktree (setup-project! root table)]
    (slow-claude! root)
    (let [started (System/currentTimeMillis)
          result (apply sh/sh (concat [(script "swarm_delegate.sh") "prompt.md"]
                                      [:dir worktree
                                       :env (-> (into {} (System/getenv))
                                                (assoc "SWARMFORGE_ROLE" "coder"
                                                       "SWARMFORGE_CLAUDE" (str (fs/path root "bin" "claude"))
                                                       "SWARMFORGE_DELEGATE_TIMEOUT" "1"))]))
          elapsed (- (System/currentTimeMillis) started)]
      (is (= 1 (:exit result)))
      (is (< elapsed 30000) "the delegation returns long before the fake would finish")
      (is (str/includes? (:out result) "status=timeout"))
      (is (str/includes? (str (:out result) (:err result)) "did not finish within 1 s"))
      (is (= "timeout" (nth (second (ledger-rows root)) 9))))))

(deftest delegate-rejects-a-bad-time-limit-without-calling-claude
  ;; Given SWARMFORGE_DELEGATE_TIMEOUT is not a positive number of seconds
  ;; When the role delegates
  ;; Then it fails with usage status 2 and Claude never runs
  (let [root (tmp-dir)
        worktree (setup-project! root table)]
    (fake-claude! root ok-json 0)
    (let [result (apply sh/sh (concat [(script "swarm_delegate.sh") "prompt.md"]
                                      [:dir worktree
                                       :env (-> (into {} (System/getenv))
                                                (assoc "SWARMFORGE_ROLE" "coder"
                                                       "SWARMFORGE_CLAUDE" (str (fs/path root "bin" "claude"))
                                                       "FAKE_DIR" (str root)
                                                       "SWARMFORGE_DELEGATE_TIMEOUT" "soon"))]))]
      (is (= 2 (:exit result)))
      (is (str/includes? (:err result) "SWARMFORGE_DELEGATE_TIMEOUT"))
      (is (not (fs/exists? (fs/path root "argv")))))))
