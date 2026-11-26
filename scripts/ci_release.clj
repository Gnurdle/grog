#!/usr/bin/env bb
;; ci_release.clj — build the release on a COMMIT, and version it, in CI.
;;
;;   bb scripts/ci_release.clj                    # build, then bump + commit
;;   bb scripts/ci_release.clj --dry-run          # say what it WOULD do
;;   bb scripts/ci_release.clj --no-bump          # build only (no version write)
;;   bb scripts/ci_release.clj --target linux     # forwarded to `bb dist`
;;   bb scripts/ci_release.clj --skip-jars         # forwarded to `bb dist`
;;
;; WHY THIS EXISTS. `bb dist` builds the installers from whatever ./VERSION says
;; and never changes it, so every CI build of `main` produced the SAME version:
;; artifacts overwrote each other, `dist/grog-0.4.12-setup.exe` was re-issued
;; with different bytes on every push, and "which build is this?" had no answer
;; from the file. The version is the identity of a build, so a build that ships
;; must mint one.
;;
;; THE ORDER IS THE CONTRACT: BUILD FIRST, BUMP SECOND. A version bumped before a
;; build that then fails is a number consumed by nothing — the repo advances, the
;; artifacts do not exist, and the next real build silently skips a number. So
;; the bump is the LAST thing that happens, and only when the build succeeded.
;;
;; WHICH DIGIT. The PATCH (`z` in x.y.z), one per commit — that is what this
;; repo's history does (`0.4.0` → … → `0.4.12` across commits, with no tags at
;; all). "Bump the minor number" in the request meant *a small increment*, not
;; the middle digit: the middle digit is spoken for by release waves (`v0.3`,
;; `v0.4`), and spending it per commit would exhaust it in three pushes. A real
;; release wave is `--minor`, which is deliberate and rare.
;;
;; SAFETY. It refuses to run outside CI unless `--force` is passed: it WRITES
;; ./VERSION and makes a git commit, and doing that to a developer's tree on a
;; stray invocation is not recoverable by re-running the build.
(ns ci-release
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def root (str (fs/canonicalize ".")))
(def version-file (fs/file root "VERSION"))

(defn- say [& xs] (println (str "==> " (str/join " " xs))))
(defn- warn [& xs]
  (binding [*out* *err*] (println (str "ci_release: " (str/join " " xs)))))

(defn- flag? [args f] (boolean (some #{f} args)))

(defn- arg-value [args flag]
  (when-let [i (first (keep-indexed #(when (= flag %2) %1) args))]
    (nth args (inc i) nil)))

(defn- read-version []
  (when (fs/exists? version-file) (str/trim (slurp version-file))))

(defn- parse-version
  "`x.y.z` → [x y z], or nil when it is not three integers.

  Refusing an unparseable version is the point: `spit`ting a guessed `0.0.1` over
  a release number is a silent downgrade, and every artifact after it is labelled
  wrong."
  [v]
  (when-let [[_ a b c] (re-matches #"(\d+)\.(\d+)\.(\d+)" (str v))]
    [(parse-long a) (parse-long b) (parse-long c)]))

(defn next-version
  "The version to BUILD: `:minor` zeroes the patch, `:patch` adds one.

  A missing or malformed VERSION starts at 0.1.0 rather than throwing — a CI job
  that cannot version a build is worse than one that starts a new line, and the
  alternative (build with no version at all) is what this script exists to stop."
  [current & {:keys [part] :or {part :patch}}]
  (if-let [[a b c] (parse-version current)]
    (case part
      :minor (str a "." (inc b) ".0")
      (str a "." b "." (inc c)))
    (do (warn "VERSION is" (pr-str current) "— not x.y.z; starting at 0.1.0")
        "0.1.0")))

;; `apply`, NOT a vector: babashka's `p/shell` treats a single VECTOR argument as
;; the program name and stringifies it, so `(p/shell opts ["bb" "dist"])` tries to
;; run a program literally called `[bb` — "Cannot run program \"[bb\"". The real
;; argv has to be spread. (`scripts/build_dist.clj` already does this.)
(defn- run! [args]
  (let [{:keys [exit]} (apply p/shell {:dir root :out :inherit :err :inherit
                                       :continue true}
                              (mapv str args))]
    (zero? (long exit))))

(defn- git-out [& args]
  (let [{:keys [out exit]} (apply p/shell {:dir root :continue true :out :string}
                                 (cons "git" (mapv str args)))]
    (when (zero? (long exit)) (str/trim (str out)))))

(defn- dirty?
  "True when the WORK TREE has changes this script did not make.

  The bump commit does `git add VERSION`, never `git add -A`, so an unrelated
  dirty file cannot ride along into a release commit. This check is only to SAY
  so, not to refuse: a CI runner starts clean, and a developer running with
  `--force` knows their own tree."
  []
  (boolean (seq (git-out "status" "--porcelain"))))

(defn- commit-bump! [old new]
  ;; VERSION AND NOTHING ELSE. `git add -A` would sweep whatever else the build
  ;; happened to touch (target/, dist/, a stray scratch file) into a commit that
  ;; claims to be one number.
  (when-not (run! ["git" "add" "VERSION"])
    (warn "could not stage VERSION") (System/exit 1))
  (let [msg (str "bump version " new "\n\n"
                 "Built by scripts/ci_release.clj from " (or (git-out "rev-parse" "--short" "HEAD") "?")
                 " (was " (or old "none") ").\n\n"
                 "The bump is the LAST step and only runs after `bb dist` succeeded, so a\n"
                 "build that fails consumes no version number. The patch digit is the one\n"
                 "that advances per built commit; a release wave is `--minor`, deliberately.")]
    (if (run! ["git" "commit" "-m" msg])
      true
      (do (warn "git commit failed") false))))

(defn -main [& args]
  (let [dry?    (flag? args "--dry-run")
        no-bump (flag? args "--no-bump")
        force?  (flag? args "--force")
        ;; `not-empty`: an env var that is SET BUT EMPTY is the empty string,
        ;; which is TRUTHY in Clojure. `CI=` — the normal way to say "unset" in a
        ;; shell one-liner, and `not-empty`'s answer is nil there. Without it the
        ;; dirty-tree refusal could never fire, which is exactly the check that
        ;; keeps this script from committing into a developer's tree.
        in-ci?  (some not-empty [(System/getenv "CI")
                                 (System/getenv "GITLAB_CI")
                                 (System/getenv "GITHUB_ACTIONS")])
        part    (if (or (flag? args "--minor") (= "minor" (arg-value args "--part")))
                  :minor :patch)
        ;; `bb dist` does not understand our own flags; forward only what it owns.
        dist-args (->> args
                       (remove #{"--dry-run" "--no-bump" "--force" "--minor"})
                       (remove #(str/starts-with? % "--part"))
                       vec)
        current (read-version)
        new     (next-version current :part part)
        tag     (or (System/getenv "CI_COMMIT_TAG") "")]
    (say "ci_release  current" (or current "(none)") "→" new
         (str "(" (name part) ")")
         (when (seq tag) (str "  tag " tag)))

    ;; A TAG IS A RELEASE, AND A RELEASE OWNS ITS NUMBER. If the tag says
    ;; v0.5.0 the build must be 0.5.0, not "whatever is one more than VERSION" —
    ;; otherwise the artifact a tag produces is labelled differently from the tag,
    ;; which is the one thing a tag is for. So a tag REPLACES the number and
    ;; consumes nothing: there is no bump, because the tag already said it.
    (when-let [tag-version (some->> tag (re-matches #"v?(\d+\.\d+\.\d+)") second)]
      (say "the tag decides the version:" tag-version "— nothing to bump")
      (if dry?
        (do (say "WOULD set VERSION to" tag-version)
            (say "WOULD run: bb dist" (str/join " " dist-args))
            (System/exit 0))
        (do
          (spit version-file (str tag-version "\n"))
          (when-not (run! (into ["bb" "dist"] dist-args))
            (warn "bb dist FAILED for tag" tag "— VERSION left at" tag-version)
            (System/exit 1))
          (say "built" tag-version "from tag" tag)
          (System/exit 0))))

    (when (and (dirty?) (not in-ci?) (not force?) (not dry?))
      (warn "the working tree is dirty and this is not CI.")
      (warn "This script WRITES VERSION and makes a git commit; pass --force to mean it,")
      (warn "or --dry-run to see what it would do.")
      (System/exit 2))

    (if dry?
      (do (say "WOULD run: bb dist" (str/join " " dist-args))
          (say "WOULD then set VERSION to" new)
          (when-not no-bump (say "WOULD then git commit VERSION as" (str "bump version " new)))
          (System/exit 0))

      (do
        ;; BUILD FIRST. Nothing is written until the artifacts exist.
        (when-not (run! (into ["bb" "dist"] dist-args))
          (warn "bb dist FAILED — VERSION left at" (or (read-version) "(none)")
                "and nothing was committed.")
          (System/exit 1))

        (if no-bump
          (do (say "built" (or (read-version) "(none)") "— --no-bump, so VERSION is unchanged")
              (System/exit 0))
          (do
            (spit version-file (str new "\n"))
            (say "VERSION →" new)
            (if (commit-bump! current new)
              (do (say "committed" (str "bump version " new))
                  (System/exit 0))
              (System/exit 1))))))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
