(ns grog.test-sandbox
  "A throwaway projects home for tests that can WRITE, so none of them can touch the
  developer's real `~/grog-projects`.

  WHY THIS EXISTS, in two incidents from one session (2026-11-22):

    1. `procedure-history-test` re-execs under a temp `GROG_CONFIG_HOME`. But the
       CHILD recomputed its temp dir from `currentTimeMillis`, so its grog.edn pointed
       `:projects :dir` at a directory the parent never created — and grog fell back
       to the REAL projects home, creating a `phproj` project in `~/grog-projects`.

    2. `procedure-tool-test` and `procedures-test` call `procedures/run-procedure`,
       which RECORDS the run in the ACTIVE project's store. They never set one, so
       `procedure.good.run.*`, `procedure.muty.run.*` … landed in whichever project
       the machine last used (measured: 12 keys in `website`).

  Neither was caught by the tests themselves; both were caught by LOOKING at the real
  projects afterwards. That is the wrong way round — a test must be able to fail
  without leaving damage behind — so the sandbox is now one shared helper, and
  `scripts/test-sandbox-test.clj` pins it, including a scan of every real store.

  USE:
      (def sb (sandbox/sandbox! \"my-test\"))       ; a temp projects home
      (sandbox/activate! sb \"proj\")               ; make it the active project
      … test …
      (sandbox/cleanup! sb)                        ; delete it

  `activate!` sets `grog.config/!active-project` — the SAME atom a session sets — so
  the code under test needs no special case for being in a test. The alternative (a
  `:db-path` override threaded through the runner) would mean the test exercises a
  different path than production, which is how a test stops testing anything."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [grog.config :as config]
            [grog.projects :as projects]))

(defn sandbox!
  "Create a throwaway projects home under the system temp dir. Returns
  {:root <dir> :projects <dir>}. The directories EXIST when this returns — a
  configured path that does not exist is what caused incident 1 above."
  ([label] (sandbox! label nil))
  ([label config-map]
   (let [root (io/file (System/getProperty "java.io.tmpdir")
                       (str "grog-sandbox-" label "-" (System/currentTimeMillis)))
         projects-dir (io/file root "projects")]
     (.mkdirs projects-dir)
     (when config-map
       (.mkdirs (io/file root "config"))
       (spit (io/file root "config" "grog.edn")
             (pr-str (assoc-in config-map [:projects :dir] (str projects-dir)))))
     {:root (.getPath root)
      :projects (.getPath projects-dir)})))

(defn activate!
  "Make `project` the active project, creating its directory. Sets the same atom a
  live session sets, so nothing under test needs a test-only code path."
  [sb project]
  (let [d (io/file (str (:projects sb)) (str project))]
    (.mkdirs (io/file d "procedures"))
    (.mkdirs (io/file d "state"))
    ;; `projects/projects-home` reads `:projects :dir` from the MERGED config, which
    ;; is cached in a private atom. A test cannot re-merge the user's files, so the
    ;; sandbox installs its own config through the one public hook that exists.
    (config/override-config! {:projects {:dir (str (:projects sb))}})
    (config/set-active-project! (str project))
    (str d)))

(defn cleanup!
  "Delete the sandbox tree. Safe to call twice."
  [sb]
  (when-let [root (:root sb)]
    (doseq [f (reverse (file-seq (io/file (str root))))]
      (.delete ^java.io.File f))))
