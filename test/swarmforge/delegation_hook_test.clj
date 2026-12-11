(ns swarmforge.delegation-hook-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [swarmforge.script-test :as st]))

(def ok-line "DELEGATION: role=coder model=sonnet status=ok turns=3")

(defn run-hook
  "Stages `files` in a fresh repo, runs the hook on `msg`; returns result map plus :msg-after."
  [{:keys [files msg paths]}]
  (let [root (st/tmp-dir)]
    (try
      (st/init-repo! root)
      (when paths
        (st/write-file (fs/path root "swarmforge" "delegation-paths") paths))
      (doseq [f files]
        (st/write-file (fs/path root f) "x\n"))
      (st/run {:dir root} "git" "add" "-A")
      (let [msg-file (fs/path root ".git" "COMMIT_EDITMSG")]
        (spit (str msg-file) msg)
        (let [res (st/run {:dir root :ok? false :env {"SWARMFORGE_ROLE" "coder"}}
                          "bb" (st/script "commit_msg_hook.bb") (str msg-file))]
          (assoc res :msg-after (slurp (str msg-file)))))
      (finally
        (fs/delete-tree root)))))

(deftest rejects-source-change-without-delegation
  (let [{:keys [exit err msg-after]} (run-hook {:files ["src/foo.clj" "test/foo_test.clj"]
                                                :msg "Add foo\n"})]
    (is (= 1 exit))
    (is (str/includes? err "src/foo.clj"))
    (is (str/includes? err "test/foo_test.clj"))
    (is (str/includes? err "swarm_delegate.sh"))
    (is (str/includes? msg-after "By coder."))))

(deftest accepts-source-change-with-delegation-line
  (let [{:keys [exit msg-after]} (run-hook {:files ["src/foo.clj"]
                                            :msg (str "Add foo\n\n" ok-line "\n")})]
    (is (= 0 exit))
    (is (str/includes? msg-after ok-line))
    (is (str/includes? msg-after "By coder."))))

(deftest accepts-indented-delegation-line
  (is (= 0 (:exit (run-hook {:files ["src/foo.clj"]
                             :msg (str "Add foo\n\n  " ok-line "\n")})))))

(deftest passes-non-delegated-paths
  (is (= 0 (:exit (run-hook {:files ["tasks/a.md" "backlog/b.md" "docs/c.md" ".swarmforge/d"]
                             :msg "Update notes\n"})))))

(deftest passes-empty-diff
  (is (= 0 (:exit (run-hook {:files [] :msg "Empty\n"})))))

(deftest custom-paths-file-overrides-defaults
  (let [paths "lib/**\n"]
    (is (= 0 (:exit (run-hook {:files ["src/x.clj"] :msg "m\n" :paths paths}))))
    (is (= 1 (:exit (run-hook {:files ["lib/y.clj"] :msg "m\n" :paths paths}))))))

(deftest paths-file-ignores-comments-and-blank-lines
  (let [paths "# comment\n\n   \n**/*.feature\n"]
    (is (= 1 (:exit (run-hook {:files ["features/a.feature"] :msg "m\n" :paths paths}))))
    (is (= 0 (:exit (run-hook {:files ["src/a.clj"] :msg "m\n" :paths paths}))))))

(deftest star-does-not-cross-directories
  (let [paths "*.ex\n"]
    (is (= 1 (:exit (run-hook {:files ["a.ex"] :msg "m\n" :paths paths}))))
    (is (= 0 (:exit (run-hook {:files ["deep/a.ex"] :msg "m\n" :paths paths}))))))

(deftest rejects-delegation-with-error-status
  (is (= 1 (:exit (run-hook {:files ["src/foo.clj"]
                             :msg "x\n\nDELEGATION: role=coder status=error turns=1\n"})))))

(deftest rejects-status-ok-without-delegation-prefix
  (is (= 1 (:exit (run-hook {:files ["src/foo.clj"] :msg "x\n\nnote status=ok\n"})))))
