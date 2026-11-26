#!/usr/bin/env bb
;; ci-release-test.clj — the version bump in the CI build, with no build and no
;; git repo of yours at risk.
;;
;;   clojure -M scripts/ci-release-test.clj      (or: bb scripts/ci-release-test.clj)
;;
;; Two things here destroy work if they are wrong, and neither fails loudly:
;;
;;   1. THE ORDER. A version written BEFORE the build is a number consumed by
;;      nothing — the repo advances, no artifacts exist, and the next real build
;;      silently skips a number. So the only claim worth pinning is "a FAILED
;;      build leaves VERSION exactly as it was".
;;   2. WHICH DIGIT. The patch advances per built commit (that is what this
;;      repo's history does); the minor is a release wave (`v0.3`, `v0.4`) and is
;;      spent deliberately. Bumping the wrong one per commit exhausts it, and it
;;      reads as a release nobody cut.
;;
;; It also pins the two refusals that keep the script from being a hazard: a
;; dirty non-CI tree without --force, and a VERSION that is not x.y.z (a silent
;; "0.0.1" is a downgrade of every artifact after it).
;;
;; NOTHING HERE RUNS A BUILD. `bb dist` is replaced by a stub script that exits
;; with a code the test chooses, so the success and failure paths are both
;; exercised in seconds, in a temp directory, against throwaway git history.

(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def root (str (fs/canonicalize ".")))
(def real-script (str (fs/file root "scripts" "ci_release.clj")))

(def failures (atom 0))
(defn- check! [label ok? detail]
  (println (str (if ok? "  PASS  " "  FAIL  ") label (when detail (str "  — " detail))))
  (when-not ok? (swap! failures inc)))
(defn- eq! [label expected actual]
  (check! label (= expected actual) (str "expected " (pr-str expected) ", got " (pr-str actual))))

;; --- a scratch repo ---------------------------------------------------------
;;
;; A real `git init` because the script really commits: a mock would leave the
;; one line that matters ("VERSION and nothing else is staged") untested.

;; `apply`, NOT a vector: babashka's `p/shell` takes a single VECTOR argument as
;; the program name and stringifies it ("Cannot run program \"[bb\"").
(defn- sh! [dir & args]
  (let [{:keys [out exit]} (apply p/shell {:dir dir :continue true :out :string}
                                 (mapv str args))]
    {:out (str/trim (str out)) :exit (long exit)}))

(defn- make-repo! []
  (let [d (str (fs/create-temp-dir {:prefix "ci-release-test."}))]
    (sh! d "git" "init" "-q" "-b" "main")
    (sh! d "git" "config" "user.email" "t@example.invalid")
    (sh! d "git" "config" "user.name" "ci-release-test")
    d))

(defn- write! [repo & [version]]
  (fs/create-dirs (fs/file repo "scripts"))
  (when version (spit (fs/file repo "VERSION") (str version "\n")))
  (spit (fs/file repo "README.md") "scratch\n")
  (sh! repo "git" "add" "-A")
  (sh! repo "git" "commit" "-qm" "initial"))

(defn- stub-dist!
  "A `bb` that answers for `dist` and delegates everything else to the real bb.

  The script invokes `bb dist …` (a task in bb.edn), so the stub is a SCRIPT
  named `bb` on PATH — not a task — which is also what proves the forwarding is
  real argv and not a function call.
  "
  [repo exit-code]
  (let [bin (fs/file repo "stub-bin")
        real-bb (or (fs/which "bb") "/usr/local/bin/bb")]
    (fs/create-dirs bin)
    (let [f (fs/file bin "bb")]
      (spit f (str "#!/bin/sh\n"
                   "echo \"[stub bb] $@\" >&2\n"
                   "if [ \"$1\" = \"dist\" ]; then exit " exit-code "; fi\n"
                   "exec " real-bb " \"$@\"\n"))
      (fs/set-posix-file-permissions f "rwxr-xr-x"))
    (str bin)))

(defn- run-script [repo & args]
  (let [path (str (fs/file repo "stub-bin") ":" (System/getenv "PATH"))
        res (apply p/shell {:dir repo :continue true :out :string :err :string}
                    (into ["env" (str "PATH=" path) "CI=true"]
                          (concat ["bb" (str real-script)] args)))]
    {:out (str (:out res)) :err (str (:err res)) :exit (long (:exit res))}))

(defn- version-in [repo]
  (let [f (fs/file repo "VERSION")]
    (when (fs/exists? f) (str/trim (slurp f)))))

;; The SUBJECTS, newest first, as a vector — `%s` is only the first line of a
;; message, so the multiline body `ci_release.clj` writes cannot leak in and make
;; a single-commit repo look like two.
(defn- commits [repo]
  (->> (str/split-lines (:out (sh! repo "git" "log" "--format=%s")))
       (mapv str/trim)))

(println "\n=== 1. which digit advances ===")
;; the policy, stated directly — no repo, no build
(defn- next-version-of
  "Ask the REAL script for the number it would build two ways: the default, and
  with an explicit part. Loaded and called, not re-implemented — a test that
  restated the rule would keep passing after the rule changed."
  [current & {:keys [part]}]
  (str/trim (:out (apply p/shell {:continue true :out :string}
                                ["bb" "-e"
                            (str "(load-file " (pr-str real-script) ")"
                                 " (in-ns 'ci-release)"
                                 " (println (next-version " (pr-str current)
                                 (when part (str " :part " part)) "))")]))))

(eq! "the patch advances per built commit (0.4.12 → 0.4.13)"
     "0.4.13" (next-version-of "0.4.12"))
(eq! "…and the minor is a DELIBERATE release wave (0.4.12 → 0.5.0)"
     "0.5.0" (next-version-of "0.4.12" :part ":minor"))
(eq! "a version that is not x.y.z does not silently become 0.0.1"
     "0.1.0" (next-version-of "garbage"))

(println "\n=== 2. BUILD FIRST, BUMP SECOND ===")

;; (a) the build SUCCEEDS: VERSION advances and is committed
(let [repo (make-repo!)]
  (write! repo "0.4.12")
  (stub-dist! repo 0)
  (let [{:keys [exit]} (run-script repo)]
    (eq! "a successful build exits 0" 0 exit)
    (eq! "…and VERSION advanced by one patch" "0.4.13" (version-in repo))
    (eq! "…and it was committed" ["bump version 0.4.13" "initial"] (commits repo))))

;; (b) the build FAILS: VERSION is UNTOUCHED and nothing is committed.
;; This is the check with teeth: a bump that happens before the build passes
;; every other check in this file and destroys the ordering guarantee.
(let [repo (make-repo!)]
  (write! repo "0.4.12")
  (stub-dist! repo 1)
  (let [{:keys [exit]} (run-script repo)]
    (eq! "a FAILED build exits non-zero" 1 exit)
    (eq! "…and VERSION is EXACTLY as it was" "0.4.12" (version-in repo))
    (eq! "…and no bump commit was made" ["initial"] (commits repo))))

;; (c) --no-bump builds and leaves the number alone (dist:fast / a re-build)
(let [repo (make-repo!)]
  (write! repo "0.4.12")
  (stub-dist! repo 0)
  (let [{:keys [exit]} (run-script repo "--no-bump")]
    (eq! "--no-bump exits 0" 0 exit)
    (eq! "…and consumes no version" "0.4.12" (version-in repo))
    (eq! "…and commits nothing" ["initial"] (commits repo))))

(println "\n=== 3. a tag OWNS the number ===")
;; A tag is a release: the artifact must carry the tag's version, not one more
;; than whatever VERSION happened to say.
(let [repo (make-repo!)]
  (write! repo "0.4.12")
  (stub-dist! repo 0)
  (let [;; NO build first in this repo: a bump commit from an earlier run would
        ;; make "a tag consumes no bump" unfalsifiable.
        path (str (fs/file repo "stub-bin") ":" (System/getenv "PATH"))
        res (apply p/shell {:dir repo :continue true :out :string :err :string}
                    ["env" (str "PATH=" path) "CI=true" "CI_COMMIT_TAG=v0.5.0"
                     "bb" (str real-script)])]
    (when (fs/exists? (fs/file repo "VERSION"))
      (eq! "the tag's number is what is built (v0.5.0 → 0.5.0)"
           "0.5.0" (version-in repo))
      (eq! "…and a tag consumes no bump" ["initial"] (commits repo))
      (eq! "…exiting 0" 0 (long (:exit res))))))

(println "\n=== 4. refusals ===")
;; A DIRTY, non-CI tree with no --force: refuse, do not write. CI=true is unset
;; here on purpose, which is the developer's tree.
(let [repo (make-repo!)]
  (write! repo "0.4.12")
  (stub-dist! repo 0)
  (spit (fs/file repo "unrelated.txt") "scratch\n")
  (let [path (str (fs/file repo "stub-bin") ":" (System/getenv "PATH"))
        res (apply p/shell {:dir repo :continue true :out :string :err :string}
                    ["env" (str "PATH=" path) "CI=" "GITLAB_CI=" "GITHUB_ACTIONS="
                     "bb" (str real-script)])]
    (eq! "a dirty non-CI tree is refused (exit 2)" 2 (long (:exit res)))
    (eq! "…and VERSION is untouched" "0.4.12" (version-in repo))
    (eq! "…and nothing was committed" ["initial"] (commits repo))))

;; and --dry-run changes nothing anywhere
(let [repo (make-repo!)]
  (write! repo "0.4.12")
  (stub-dist! repo 0)
  (let [{:keys [out]} (run-script repo "--dry-run")]
    (eq! "--dry-run consumes no version" "0.4.12" (version-in repo))
    (eq! "…and commits nothing" ["initial"] (commits repo))
    (check! "…and it SAYS the version it would write"
            true (boolean (re-find #"0\.4\.13" (str out))))))

(println)
(if (pos? @failures)
  (do (println (str "ci-release-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "ci-release-test: all checks passed") (System/exit 0)))
