#!/usr/bin/env bb
;; DIST RETENTION — `bb dist` must not let ./dist grow without bound.
;;
;;   bb scripts/dist-prune-test.clj
;;
;; Why this test exists. dist/ had reached 4.0 GB (versions 0.4.3 through 0.4.6,
;; every one of them a ~780 MB set of installer + AppImage + blockmap + tarball)
;; on a filesystem with 7.4 GB free. Nothing pruned it, because "remember to
;; delete the old ones" is not a build step.
;;
;; The prune is now part of `bb dist` — which means it runs UNATTENDED, in CI on
;; every release, against a directory holding the release artifacts. That is
;; exactly the kind of code that must be tested rather than trusted: a too-eager
;; regex deletes the build it was just asked to make, and a too-timid one leaks
;; gigabytes forever. Both failure modes are silent.
;;
;; What it pins:
;;   1. the newest N versions survive, everything older goes;
;;   2. "newest" is NUMERIC (0.4.10 > 0.4.9) — a string sort deletes the wrong one;
;;   3. THE VERSION BEING BUILT IS ALWAYS KEPT, even if the tree says otherwise
;;      (`bb dist --version 0.4.5` on a 0.4.8 tree must not delete 0.4.5);
;;   4. every artifact naming electron-builder and build_dist produce is
;;      recognised — an unrecognised name is never deleted, so it leaks;
;;   5. `grog-0.4.60-…` does not get counted as version `0.4.6`;
;;   6. NOTHING that is not a released artifact is touched: the unpacked trees
;;      (reused by the next build), builder-*.yml, and stray files survive.
;;
;; It runs entirely in a temp directory. It never reads or writes the repo's real
;; dist/, so running it cannot cost you an installer.
(require '[babashka.fs :as fs]
         '[clojure.string :as str])

(def failures (atom 0))
;; TWO helpers, because the difference caught a real bug IN THIS TEST. `check!`
;; takes a BOOLEAN ("did it pass"); `check=` takes expected + actual. Calling
;; `check!` with an expected VECTOR as its boolean guard is always truthy — a
;; non-empty collection is truthy in Clojure — so the assertion passes no matter
;; what the code did. That happened here: a deliberately-broken `artifact-version-re`
;; (matching only `-setup.exe`) still reported "all checks passed", because every
;; equality check was written as `check!` and every expected value was non-empty.
;; A mutation test is what exposes a vacuous one; assume any new check needs one.
(defn- check!
  ([id ok?] (check! id ok? nil))
  ([id ok? detail]
   (println (str (if ok? "  PASS  " "  FAIL  ") id (when detail (str "  — " detail))))
   (when-not ok? (swap! failures inc))))

(defn- check=
  "Assert `expected` = `actual` (as data). Use this, not `check!`, for any
  comparison — see the note above."
  ([id expected actual] (check= id expected actual nil))
  ([id expected actual detail]
   (let [ok? (= expected actual)]
     (println (str (if ok? "  PASS  " "  FAIL  ") id
                   "  — expected " (pr-str expected) ", got " (pr-str actual)
                   (when detail (str "  " detail))))
     (when-not ok? (swap! failures inc)))))

;; The real script guards `-main` on `*file* = babashka.file`, so load-file gives
;; us the functions WITHOUT running a build. `root` is a private def computed at
;; load time, so it is rebound per-case below — privacy restricts symbol
;; RESOLUTION, not `def`, and the test must not operate on the repo's dist/.
(load-file (str (fs/parent *file*) "/build_dist.clj"))

(defn- in-temp-dist
  "Run `f` with `build-dist/root` pointing at a fresh temp dir whose dist/ holds
  exactly `names`. Returns whatever `f` returns."
  [names f]
  (let [tmp (fs/create-temp-dir {:prefix "grog-dist-prune-"})]
    (try
      (let [dist (fs/file tmp "dist")]
        (fs/create-dirs dist)
        (doseq [n names] (fs/create-file (fs/file dist n))))
      (with-redefs-fn {(resolve 'build-dist/root) (str tmp)}
        #(f (fs/file tmp "dist")))
      (finally (fs/delete-tree tmp)))))

(defn- prune
  "Prune a temp dist holding `names` as if building `version`; returns the
  sorted names left behind."
  [names version]
  (in-temp-dist names
                (fn [dist]
                  ((resolve 'build-dist/prune-dist!) version)
                  (->> (fs/list-dir dist) (map #(str (fs/file-name %))) sort vec))))

(defn- artifacts
  "A full release set for one version, under every naming we ship or may ship."
  [v]
  [(str "grog-" v "-setup.exe")
   (str "grog-" v "-setup.exe.blockmap")
   (str "grog-" v "-x86_64.AppImage")
   (str "grog-" v "-x64.tar.gz")])

;; Files that are NOT releases and must never be pruned.
(def ^:private not-artifacts
  ["builder-debug.yml" "builder-effective-config.yaml" "e"])

(println "=== 1. the newest two versions survive, the rest go ===")
(let [names (vec (concat (mapcat artifacts ["0.4.3" "0.4.4" "0.4.5" "0.4.6"])
                         not-artifacts))]
  (check! "building 0.4.6 leaves exactly 0.4.5 + 0.4.6"
          (vec (sort (concat (artifacts "0.4.5") (artifacts "0.4.6")
                             (sort not-artifacts))))
          (prune names "0.4.6")))

(println "\n=== 2. \"newest\" is NUMERIC, not lexicographic ===")
;; The bug a string sort causes: "0.4.9" > "0.4.10" character-wise, so it would
;; keep 0.4.9 and DELETE the 0.4.10 that was just built. Three versions are
;; needed for the window to have to choose — with only two, both survive and the
;; check would pass without exercising the ordering at all.
(let [kept (prune (vec (concat (artifacts "0.4.8") (artifacts "0.4.9") (artifacts "0.4.10")))
                  "0.4.10")]
  (check= "0.4.10 (the newest) survives"
          (vec (sort (artifacts "0.4.10")))
          (vec (filter #(str/includes? % "0.4.10") kept)))
  (check= "0.4.9 survives as the previous release"
          (vec (sort (artifacts "0.4.9")))
          (vec (filter #(str/includes? % "0.4.9-") kept)))
  (check= "0.4.8 is the one that goes (a string sort would have deleted 0.4.10 instead)"
          []
          (vec (filter #(str/includes? % "0.4.8") kept))))

(println "\n=== 3. the version being built is ALWAYS kept ===")
;; Releasing an older version (a hotfix, a rebuild of last week's tag) must not
;; have its own output deleted by its own build.
(check! "building 0.4.5 on a 0.4.8 tree keeps 0.4.5"
        true (boolean (some #(str/includes? % "0.4.5-")
                            (prune (vec (concat (artifacts "0.4.5") (artifacts "0.4.6")
                                                (artifacts "0.4.7") (artifacts "0.4.8")))
                                   "0.4.5"))))
(check! "…and it keeps the newest (0.4.8), so the window is still 2 wide"
        true (boolean (some #(str/includes? % "0.4.8-")
                            (prune (vec (concat (artifacts "0.4.5") (artifacts "0.4.6")
                                                (artifacts "0.4.7") (artifacts "0.4.8")))
                                   "0.4.5"))))

(println "\n=== 4. every artifact naming is recognised (an unseen name leaks) ===")
;; Retention only prunes what it can attribute to a version. A name it does not
;; recognise is left alone — so a NEW packaging target whose output is not in
;; `artifact-version-re` would silently accumulate. This enumerates them.
;;
;; THREE versions are needed, not two: with only 0.1.0 and 0.2.0 present both are
;; inside a two-wide window and nothing would be pruned, so the check would pass
;; for the wrong reason (it would measure the window, not the naming).
(let [names ["grog-0.1.0-setup.exe" "grog-0.1.0-setup.exe.blockmap"
             "grog-0.1.0-x86_64.AppImage" "grog-0.1.0-x64.tar.gz"
             "grog-0.1.0-x64.zip" "grog-0.1.0-manifest.edn"
             "grog-0.1.0-amd64.deb" "grog-0.1.0-1.2.3.x86_64.rpm"]
      kept (prune (vec (concat names (artifacts "0.2.0") (artifacts "0.3.0")))
                  "0.3.0")]
  (check= "0.1.0 is really gone (the test is not vacuous)"
          []
          (vec (filter #(str/includes? % "0.1.0") kept)))
  (doseq [n names]
    (check! (str "recognised and pruned: " n) true (not (some #{n} kept)))))

(println "\n=== 5. a version PREFIX must not collide with a longer one ===")
;; grog-0.4.60-… must not be read as version 0.4.6. A prefix match here would
;; let one version's prune delete a different version's files.
(let [kept (prune ["grog-0.4.6-setup.exe" "grog-0.4.60-setup.exe"
                   "grog-0.4.61-setup.exe"] "0.4.61")]
  (check= "0.4.6 is pruned, 0.4.60 and 0.4.61 survive (numeric: 0.4.61 newest)"
          ["grog-0.4.60-setup.exe" "grog-0.4.61-setup.exe"]
          (vec (sort kept))))

(println "\n=== 6. non-artifacts are never touched ===")
(check= "the unpacked trees, builder yml and a stray file all survive"
        (vec (sort (concat not-artifacts ["linux-unpacked" "win-unpacked"])))
        (vec (sort (filter #(not (str/starts-with? % "grog-"))
                           (prune (vec (concat not-artifacts
                                               ["linux-unpacked" "win-unpacked"]
                                               (artifacts "0.1.0") (artifacts "0.2.0")))
                                  "0.2.0")))))
;; Directories specifically: `linux-unpacked`/`win-unpacked` are REUSED by the
;; next electron-builder run, so deleting them would make the next build slower
;; for no lasting space gain.
(let [tmp (fs/create-temp-dir {:prefix "grog-dist-dirs-"})]
  (try
    (let [dist (fs/file tmp "dist")]
      (fs/create-dirs (fs/file dist "linux-unpacked" "nested"))
      (fs/create-file (fs/file dist "grog-0.1.0-setup.exe"))
      (with-redefs-fn {(resolve 'build-dist/root) (str tmp)}
        #((resolve 'build-dist/prune-dist!) "0.9.9"))
      (check! "a nested directory inside dist survives the prune"
              true (fs/directory? (fs/file dist "linux-unpacked" "nested"))))
    (finally (fs/delete-tree tmp))))

(println "\n=== 7. an empty or absent dist is not an error ===")
;; The first build on a fresh clone has no dist/ at all.
(let [tmp (fs/create-temp-dir {:prefix "grog-dist-none-"})]
  (try
    (with-redefs-fn {(resolve 'build-dist/root) (str tmp)}
      #(check= "pruning a dist that does not exist returns nothing, and does not throw"
               {:kept [] :deleted []}
               ((resolve 'build-dist/prune-dist!) "1.0.0")))
    (finally (fs/delete-tree tmp))))

(println)
(if (zero? @failures)
  (do (println "dist-prune-test: all checks passed") (System/exit 0))
  (do (println (str "dist-prune-test: " @failures " check(s) FAILED")) (System/exit 1)))
