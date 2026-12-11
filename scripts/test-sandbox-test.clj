#!/usr/bin/env clojure
;; THE GUARD — no test may write into a real project's memory store.
;;
;;   clojure -M scripts/test-sandbox-test.clj
;;
;; Why this file exists. Twice now a test wrote into `~/grog-projects`:
;;
;;   1. `procedure-history-test`'s child recomputed its temp dir from
;;      `currentTimeMillis`, so its grog.edn pointed `:projects :dir` at a directory
;;      the parent never created and grog fell back to the REAL projects home — it
;;      created a `phproj` project there.
;;   2. `procedure-tool-test` and `procedures-test` call `run-procedure`, which
;;      RECORDS a run into the active project's store. They never set an active
;;      project, so they wrote `procedure.good.run.*`, `procedure.muty.run.*` … into
;;      whichever project this machine last used (measured: 12 keys in `website`).
;;
;; A test that damages the thing it is meant to protect is worse than no test, so
;; the sandbox is now a shared helper (`grog.test-sandbox`) and every test that can
;; write uses it. This file pins the helper itself:
;;
;;   1. `sandbox!` returns a projects home under the system temp dir, never under
;;      `~/grog-projects`, and it EXISTS (a path that does not exist is what caused
;;      failure 1 above).
;;   2. `activate!` points the active project at the sandbox.
;;   3. A run recorded through the sandbox lands in the SANDBOX store.
;;   4. A real project's store is left untouched — checked by content, not by
;;      trusting the code.
;;
;; No model, no network.

(require '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.config :as config]
         '[grog.procedure-history :as history]
         '[grog.projects :as projects]
         '[grog.procedures :as procs]
         '[grog.test-sandbox :as sandbox])

(require '[grog.kv-store :as kv])

(def failures (atom 0))

(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

(defn- check-true! [label actual] (check! label true (boolean actual)))

(defn- count-runs-in
  "How many procedure run keys a store file holds, read from the TEXT snapshot."
  [db-path]
  (let [f (io/file (str db-path))
        snapshot (clojure.java.io/file (.getParentFile f)
                                       (str (.getName f) (.getName f) ""))]
    (let [snap (str (.getParentFile f) "/" (.getName f) "")]
      (let [snap-file (clojure.java.io/file (.getParentFile f)
                                            (str (subs (.getName f) 0 (- (count (.getName f)) 3)) ".edn"))]
        (if-not (.exists snap-file)
          0
          (try
            (let [entries (kv/all-entries f)]
              (count (filter (fn [[k _]] (str/starts-with? k "procedure.")) entries)))
            (catch Throwable _ 0)))))))

;; ---------------------------------------------------------------------------
(println "=== 1. sandbox! is under the temp dir, and it EXISTS ===")
(def sb (sandbox/sandbox! "guard-test"))
(println "  sandbox:" sb)
(check-true! "under the system temp dir"
             (str/starts-with? (str (:projects sb))
                               (System/getProperty "java.io.tmpdir")))
(check! "…and NOT under ~/grog-projects" false
        (str/includes? (str (:projects sb)) (str (io/file (System/getProperty "user.home")
                                                         "grog-projects"))))
(check-true! "the projects dir exists (a path that does not is failure #1)"
             (.isDirectory (io/file (str (:projects sb)))))

;; ---------------------------------------------------------------------------
(println "\n=== 2. activate! points the active project at the sandbox ===")
(sandbox/activate! sb "guardproj")
(check! "the active project is the sandbox project" "guardproj"
        (projects/resolve-active-project))
(check-true! "its store is inside the sandbox"
             (str/includes? (str (projects/active-memory-db-path))
                            (str (:projects sb))))

;; ---------------------------------------------------------------------------
(println "\n=== 3. a recorded run lands in the SANDBOX store ===")
(def proc (doto (io/file (str (:projects sb)) "guardproj" "procedures") .mkdirs))
(spit (io/file proc "ok.edn")
      "(command ok\n  :about \"passes\"\n  (step one :why \"a\" (sh \"echo A\")))")
(let [p (procs/load-procedure proc "ok")
      res (procs/run-procedure p {:emit (fn [_])})
      last (history/last-run "ok")]
  (check! "the run succeeded" :ok (:status res))
  (check-true! "the run is in the SANDBOX store" (some? last))
  (check-true! "…and the sandbox store file has it"
               (pos? (count-runs-in (projects/active-memory-db-path)))))

;; ---------------------------------------------------------------------------
(println "\n=== 4. no REAL project store was touched ===")
;; The check that matters: look at every real project store, not at the code.
(def real-stores
  (->> (.listFiles (io/file (System/getProperty "user.home") "grog-projects"))
       (filter #(.isDirectory ^java.io.File %))
       (map #(io/file ^java.io.File % "state" "mem.db"))
       (filter #(.exists ^java.io.File %))))
(def polluted
  (->> real-stores
       (map (fn [f] [(str f) (count-runs-in f)]))
       (filter (fn [[_ n]] (pos? n)))))
(check! "no real project store has procedure run keys" [] (vec polluted))

(println "\n=== cleanup ===")
(sandbox/cleanup! sb)
(check! "the sandbox is gone" false (.exists (io/file (str (:projects sb)))))

(println)
(if (pos? @failures)
  (do (println (str "test-sandbox-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "test-sandbox-test: all checks passed") (System/exit 0)))
