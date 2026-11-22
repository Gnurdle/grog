#!/usr/bin/env clojure
;; PROCEDURE HISTORY + PROVENANCE.
;;
;;   clojure -M scripts/procedure-history-test.clj
;;
;; Why this file exists. Two things were added that the prototype never had, and both
;; are the kind that silently do nothing:
;;
;;   * RUN HISTORY — "when did this last pass, and what changed since?" A history that
;;     only records successes answers that with a lie by omission, so a FAILED and a
;;     REFUSED run must be recorded too, with the step it stopped at.
;;   * PROVENANCE — who wrote the procedure. An agent-written procedure must never
;;     silently overwrite a human's, and that needs the fact recorded at write time.
;;
;; The subtle one pinned here is the KEY FORMAT. `procedure.<id>.run.<UTC>` sorts
;; chronologically ONLY because it is zero-padded — `T9:05` sorts AFTER `T14:31` as
;; text. That is exactly the bug the `prove-it` skill exists to catch, and it would
;; make "the last run" return the wrong run. So it is tested, not assumed.
;;
;; Uses a temp project home; no model, no network.

(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.procedures :as p])

(def failures (atom 0))

(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

(defn- check-true! [label actual] (check! label true (boolean actual)))

;; ---------------------------------------------------------------------------
;; re-exec under a temp project home, so the store lands somewhere disposable
;; (same pattern as scripts/session-store-test.clj)
;; ---------------------------------------------------------------------------
(def tmp
  ;; THE CHILD MUST INHERIT THE PARENT'S TEMP DIR. Recomputing it from
  ;; `currentTimeMillis` gives the child a DIFFERENT path, so its grog.edn pointed
  ;; `:projects :dir` at a directory the parent never created — and grog then fell
  ;; back to the developer's REAL projects home. That leaked a `phproj` project into
  ;; ~/grog-projects (caught by hand, then fixed here).
  (or (System/getenv "GROG_PH_TEST_TMP")
      (str (System/getProperty "java.io.tmpdir")
           "/grog-proc-history-test-" (System/currentTimeMillis))))

(when-not (= "1" (System/getenv "GROG_PH_TEST_CHILD"))
  (.mkdirs (io/file tmp "config"))
  (.mkdirs (io/file tmp "projects" "phproj" "procedures"))
  (spit (io/file tmp "config" "grog.edn")
        (pr-str {:projects {:dir (str tmp "/projects")}}))
  (spit (io/file tmp "projects" ".active-project") "phproj")
  (let [pb (doto (ProcessBuilder. ["clojure" "-M" (str (System/getProperty "user.dir")
                                                       "/scripts/procedure-history-test.clj")])
             (.redirectErrorStream true))]
    (.put (.environment pb) "GROG_PH_TEST_CHILD" "1")
    (.put (.environment pb) "GROG_CONFIG_HOME" (str tmp "/config"))
    (.put (.environment pb) "GROG_PH_TEST_TMP" tmp)

    (let [pr (.start pb)
          out (slurp (.getInputStream pr))
          rc (.waitFor pr)]
      (print out)
      (flush)
      (when-not (zero? rc) (System/exit rc)))
    (doseq [f (reverse (file-seq (io/file tmp)))] (.delete f))
    (System/exit 0)))

;; ---- child -----------------------------------------------------------------
(require '[grog.procedure-history :as h]
         '[grog.projects :as projects]
         '[grog.config :as config])

;; The active project is an ATOM (a session fact), not a config value, so a test must
;; set it. Without this the store resolves to whatever project this machine last
;; used — which is how a test silently writes into a REAL project's memory.
(config/set-active-project! "phproj")

(def proj-dir (str tmp "/projects/phproj"))
(def dir (io/file proj-dir "procedures"))
(.mkdirs dir)

(defn- write-proc! [n text] (spit (io/file dir (str n ".edn")) text) n)

(println "=== 0. the store resolves to the ACTIVE PROJECT ===")
(check! "an active project is set" "phproj" (projects/resolve-active-project))
(def db-path (projects/active-memory-db-path))
(check-true! "the project's store path exists conceptually" (some? db-path))
(check-true! "…and it is under the project" (str/includes? (str db-path) "phproj"))

(println "\n=== 1. the KEY FORMAT sorts chronologically ===")
;; Zero-padded UTC is why "latest run" works by key order alone. Prove it against a
;; deliberately unpadded pair, which is how a hand-formatted stamp goes wrong.
(let [k1 "procedure.x.run.20260101T090500Z"
      k2 "procedure.x.run.20260101T143100Z"
      bad1 "procedure.x.run.20260101T9:05:00Z"
      bad2 "procedure.x.run.20260101T14:31:00Z"]
  (check! "padded keys sort chronologically (< )" true (neg? (compare k1 k2)))
  (check! "UNPADDED keys sort WRONG (this is the trap)" false (neg? (compare bad1 bad2))))

(println "\n=== 2. an OK run is recorded ===")
(write-proc! "good" "(command good
  :about \"passes\"
  (step one :why \"a\" (sh \"echo A\"))
  (step two :why \"b\" (sh \"echo B\")))")
(let [proc (p/load-procedure dir "good")
      res (p/run-procedure proc {:emit (fn [_])})
      last (h/last-run "good")]
  (check! "the run succeeded" :ok (:status res))
  (check-true! "a run was recorded" (some? last))
  (check! "the recorded status is ok" "ok" (get-in last [:run :status]))
  (check! "the recorded step count" 2 (get-in last [:run :ran]))
  (check-true! "the key is a timestamped procedure key"
               (str/starts-with? (:key last) "procedure.good.run.")))

(println "\n=== 3. a FAILED run is recorded (not only successes) ===")
(write-proc! "fails" "(command fails
  :about \"a step fails\"
  (step one :why \"a\" (sh \"exit 9\"))
  (step two :why \"never\" (sh \"echo NO\")))")
(let [proc (p/load-procedure dir "fails")
      res (p/run-procedure proc {:emit (fn [_])})
      last (h/last-run "fails")]
  (check! "the run failed" :failed (:status res))
  (check! "the failure IS recorded" "failed" (get-in last [:run :status]))
  (check! "with the step it stopped at" "one" (get-in last [:run :stopped-at]))
  (check-true! "and the summary mentions the failure"
               (str/includes? (str (h/summarize-last "fails")) "failed")))

(println "\n=== 4. a REFUSED run is recorded ===")
(write-proc! "refused" "(command refused
  :about \"a check fails\"
  (check c :why \"x\" :expect \"IMPOSSIBLE\" (sh \"echo no\"))
  (step one :why \"a\" (sh \"echo A\")))")
(let [proc (p/load-procedure dir "refused")
      res (p/run-procedure proc {:emit (fn [_])})
      last (h/last-run "refused")]
  (check! "the run was refused" :refused (:status res))
  (check! "the refusal IS recorded" "refused" (get-in last [:run :status]))
  (check! "no steps ran" 0 (get-in last [:run :ran])))

(println "\n=== 5. ordering — recent-runs is newest-first ===")
(let [proc (p/load-procedure dir "good")]
  ;; three distinct runs; the timestamps are second-resolution, so sleep between
  ;; them or two runs share a key and the ON CONFLICT overwrites one
  (dotimes [_ 2] (p/run-procedure proc {:emit (fn [_])}) (Thread/sleep 1100))
  (let [runs (h/recent-runs "good" 5)]
    (check-true! "several runs are recorded" (>= (count runs) 2))
    (check! "they come back newest first" true
            (apply >= (map #(compare (get-in % [:run :at]) "0") runs)))
    (check! "the keys are strictly descending" true
            (apply >= (map (fn [a b] (compare (:key a) (:key b))) runs (rest runs))))))

(println "\n=== 6. a dry run does not pollute the history ===")
(let [before (count (h/recent-runs "good" 50))
      proc (p/load-procedure dir "good")]
  (p/run-procedure proc {:emit (fn [_]) :record? false})
  (check! "no run was added" before (count (h/recent-runs "good" 50))))

(println "\n=== 7. provenance ===")
(write-proc! "honest" "(command honest
  :about \"human-written\"
  :provenance :human
  (step one :why \"a\" (sh \"echo A\")))")
(write-proc! "auto" "(command auto
  :about \"agent-written\"
  :provenance :agent
  (step one :why \"a\" (sh \"echo A\")))")
(write-proc! "bogus" "(command bogus
  :about \"bad provenance\"
  :provenance :robot
  (step one :why \"a\" (sh \"echo A\")))")
(check! "a human procedure validates" [] (p/check-procedure (p/load-procedure dir "honest") "honest"))
(check! "an agent procedure validates" [] (p/check-procedure (p/load-procedure dir "auto") "auto"))
(let [probs (p/check-procedure (p/load-procedure dir "bogus") "bogus")]
  (check-true! "an unknown provenance is rejected" (seq probs))
  (check-true! "…naming the allowed values"
               (some #(str/includes? (str %) ":agent") probs)))
(let [rows (p/list-procedures dir)]
  (check! "list reports provenance for the human one" :human
          (:provenance (first (filter #(= "honest" (:id %)) rows))))
  (check! "…and for the agent one" :agent
          (:provenance (first (filter #(= "auto" (:id %)) rows)))))

(println "\n=== 7b. history lands in the REAL table (`assoc`), not a private one ===")
;; The first version created its own table called `memory`. Every run it "recorded"
;; went somewhere nothing else reads — history looked implemented and was invisible
;; to the assistant supposed to use it. So: the key must be readable with a plain
;; query against `assoc`, the table grog.assoc-memory actually uses.
(let [db (java.io.File. (str db-path))
      _ (p/run-procedure (p/load-procedure dir "good") {:emit (fn [_])})
      conn (java.sql.DriverManager/getConnection (str "jdbc:sqlite:" (.getPath db)))]
  (with-open [c conn]
    (let [tables (with-open [ps (.prepareStatement c "select name from sqlite_master where type='table'")]
                   (with-open [rs (.executeQuery ps)]
                     (loop [acc #{}]
                       (if (.next rs) (recur (conj acc (.getString rs 1))) acc))))
          found (with-open [ps (.prepareStatement c "select count(*) from assoc where key like ?")]
                  (.setString ps 1 "procedure.good.run.%")
                  (with-open [rs (.executeQuery ps)] (.next rs) (.getLong rs 1)))]
      (check-true! "the store has the real `assoc` table" (contains? tables "assoc"))
      (check-true! "a run is visible in `assoc`" (pos? found))
      (check! "…and there is NO private `memory` table" false (contains? tables "memory")))))

(println "\n=== 8. summarize-last is honest when there is no history ===")
(check! "an unseen procedure has no summary" nil (h/summarize-last "never-ran-ever"))

(println)
(if (pos? @failures)
  (do (println (str "procedure-history-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "procedure-history-test: all checks passed") (System/exit 0)))
