#!/usr/bin/env clojure
;; PROCEDURES — the runner, and the two attributes the prototype only documented.
;;
;;   clojure -M scripts/procedures-test.clj
;;
;; Why this file exists. The babashka prototype (`proc.bb` in the hothouse bench)
;; shipped a `proc.digest` that DOCUMENTED `:when` on a step ("run only if this
;; earlier step id succeeded") and `:each` on a check ("re-run once per matching
;; step id prefix") — and implemented NEITHER. A procedure could declare
;; conditional execution and silently get unconditional execution. That is the same
;; documentation-vs-behaviour contradiction that let a dead skill loader ship twice
;; (v0.4, v0.4.9), so this port must not inherit it.
;;
;; What is pinned here:
;;   1. `:when` — a step whose guard did not succeed is SKIPPED, and one whose
;;      guard DID succeed runs. Both directions, or the check is decoration.
;;   2. `:each` — a check runs once per matching step id.
;;   3. The gate — one failed check refuses the WHOLE run (nothing mutates).
;;   4. Stop at the first failing step (a later step must not run).
;;   5. `:mutating` needs approval, and WITHOUT it the step does not run.
;;   6. An undeclared input is REFUSED (a typo must not silently use the default).
;;   7. `check-procedure` rejects a `:when`/`:each` that names nothing.
;;   8. The four real procedures in the bench still load, expand and validate.
;;
;; No model, no network. Fixtures are written to a temp dir and cleaned up.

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

(defn- check-true! [label actual]
  (check! label true (boolean actual)))

;; THE SANDBOX IS MANDATORY, not tidiness: `run-procedure` RECORDS each run in the
;; active project's store, and with no active project set these tests wrote
;; `procedure.good.run.*` … into whichever project this machine last used (measured:
;; 12 keys in `website`). `grog.test-sandbox` is the shared fix.
(require '[grog.test-sandbox :as sandbox])
(def sb (sandbox/sandbox! "procedures-test"))
(sandbox/activate! sb "sandboxproj")

(def tmp (str (System/getProperty "java.io.tmpdir")
              "/grog-procedures-test-" (System/currentTimeMillis)))
(def dir (io/file tmp))
(.mkdirs dir)

(defn- write-proc! [name text]
  (spit (io/file dir (str name ".edn")) text)
  name)

;; ---------------------------------------------------------------------------
(println "=== 1. :when — the attribute the prototype ignored ===")
;; `beta` runs only if `alpha` succeeded. `alpha` fails here, so beta MUST NOT run,
;; and gamma (no guard) must still run — a guard is per step, not a rail.
(write-proc! "when-guard"
             "(command when-guard
  :about \"prove :when gates a step\"
  (step alpha :why \"this one fails on purpose\"
    (sh \"exit 1\"))
  (step beta :why \"must be skipped: its guard failed\" :when alpha
    (sh \"echo beta-ran\"))
  (step gamma :why \"no guard, so it runs\"
    (sh \"echo gamma-ran\")))")
(let [proc (p/load-procedure dir "when-guard")
      out (atom [])
      r (p/run-procedure proc {:emit (fn [e] (swap! out conj (str (:text e) "\n" (:out e))))})]
  (check! "the run failed at alpha" :failed (:status r))
  (check! "it stopped at alpha, not beta" "alpha" (:stopped-at r))
  (check-true! "beta was NOT run (its :when guard failed)"
               (not-any? #(str/includes? (str %) "beta-ran") @out))
  (check-true! "beta was reported SKIPPED" (some #(str/includes? (str %) "SKIPPED") @out))
  (check-true! "gamma did not run either (the loop stops at alpha)"
               (not-any? #(str/includes? (str %) "gamma-ran") @out)))

(println "\n=== 1b. :when with a guard that SUCCEEDED — the step must run ===")
;; The other direction. Without this the :when implementation could be `always skip`
;; and the test above would still pass.
(write-proc! "when-ok"
             "(command when-ok
  :about \"prove :when allows a step when its guard passed\"
  (step alpha :why \"passes\"
    (sh \"echo alpha-ok\"))
  (step beta :why \"guard satisfied, so it runs\" :when alpha
    (sh \"echo beta-ran\")))")
(let [proc (p/load-procedure dir "when-ok")
      out (atom [])
      r (p/run-procedure proc {:emit (fn [e] (swap! out conj (str (:text e) "\n" (:out e))))})]
  (check! "the run succeeded" :ok (:status r))
  (check! "both steps ran" 2 (:ran r))
  (check-true! "beta DID run" (some #(str/includes? (str %) "beta-ran") @out)))

;; ---------------------------------------------------------------------------
(println "\n=== 2. :each — one check per matching step id ===")
;; Two steps named `ship-a` / `ship-b`; a check with :each 'ship runs twice. A
;; counter file proves it, because the check's own output only shows the last one.
(write-proc! "each-check"
             "(command each-check
  :about \"prove :each re-runs a check per matching step\"
  (check pre :why \"runs once per ship-* step\" :each ship :expect \"ok\"
    (sh \"echo ok\"))
  (step ship-a :why \"first\" (sh \"echo a\"))
  (step ship-b :why \"second\" (sh \"echo b\")))")
(let [proc (p/load-procedure dir "each-check")
      seen (atom 0)
      r (p/run-procedure proc {:emit (fn [e]
                                       (when (and (str/includes? (str (:text e)) "pre")
                                                  (str/includes? (str (:text e)) "ok"))
                                         (swap! seen inc)))})]
  (check! "the run succeeded" :ok (:status r))
  (check! "the :each check ran once per matching step (2)" 2 @seen))

;; ---------------------------------------------------------------------------
(println "\n=== 3. the gate — a failed check refuses the whole run ===")
(write-proc! "gate"
             "(command gate
  :about \"a failed check means nothing runs\"
  (check must-hold :why \"this fails\" :expect \"IMPOSIBLE\"
    (sh \"echo nope\"))
  (step touch :why \"must not run\" :mutating true
    (sh \"echo todo\")))")
(let [proc (p/load-procedure dir "gate")
      out (atom [])
      r (p/run-procedure proc {:yes? true :emit (fn [e] (swap! out conj (str (:text e) "\n" (:out e))))})]
  (check! "status is :refused" :refused (:status r))
  (check! "one check failure reported" 1 (:check-failures r))
  (check! "no step ran" 0 (:ran r))
  (check-true! "it says nothing was run"
               (some #(str/includes? (str %) "Nothing was run") @out)))

(println "\n=== 4. the loop stops at the FIRST failing step ===")
(write-proc! "stop-early"
             "(command stop-early
  :about \"prove the loop stops\"
  (step one :why \"fails\" (sh \"exit 1\"))
  (step two :why \"never-reached\" (sh \"echo TWO-RAN\"))
  (step three :why \"never-reached\" (sh \"echo THREE-RAN\")))")
(let [proc (p/load-procedure dir "stop-early")
      out (atom [])
      r (p/run-procedure proc {:emit (fn [e] (swap! out conj (str (:text e) "\n" (:out e))))})]
  (check! "status :failed" :failed (:status r))
  (check! "exactly one step ran" 1 (:ran r))
  (check! "stopped-at one" "one" (:stopped-at r))
  (check! "resume-from points at step two (2)" 2 (:resume-from r))
  (check-true! "step two did NOT run" (not-any? #(str/includes? (str %) "TWO-RAN") @out)))

;; ---------------------------------------------------------------------------
(println "\n=== 5. :mutating needs approval ===")
;; The marker is a FILE, not echoed text: `echo MUTATED` appears in the command
;; that is printed either way, so asserting on output would pass even when the
;; step never ran. The file can only exist if the shell actually executed.
(def marker (io/file dir "mutated.marker"))
(write-proc! "mutating"
             (str "(command mutating
  :about \"a mutating step needs approval\"
  (step dangerous :why \"writes the world\" :mutating true
    (sh \"touch " (.getPath marker) "\")))"))
(let [proc (p/load-procedure dir "mutating")]
  (let [out (atom [])
        r (p/run-procedure proc {:emit (fn [e] (swap! out conj (str (:text e) "\n" (:out e))))})]
    (check! "without approval the run fails" :failed (:status r))
    (check! "it did NOT mutate (no marker file)" false (.exists marker))
    (check-true! "it says approval was needed"
                 (some #(str/includes? (str %) "not approved") @out)))
  (let [out (atom [])
        r (p/run-procedure proc {:yes? true :emit (fn [e] (swap! out conj (str (:text e) "\n" (:out e))))})]
    (check! "with :yes? true it runs" :ok (:status r))
    (check! "and it DID mutate (marker file exists)" true (.exists marker)))
  (let [asked (atom 0)
        r (p/run-procedure proc {:approve (fn [_] (swap! asked inc) true)
                                 :emit (fn [_])})]
    (check! "per-step :approve was consulted once" 1 @asked)
    (check! "and the run succeeded" :ok (:status r))))

;; ---------------------------------------------------------------------------
(println "\n=== 6. an undeclared input is REFUSED (a typo must not use the default) ===")
(write-proc! "inputs"
             "(command inputs
  :about \"declares one input\"
  (input tag :default \"20260101\" :desc \"the tag\")
  (step show :why \"print the tag\" :expect \"20260202\"
    (sh \"echo ${tag}\")))")
(let [proc (p/load-procedure dir "inputs")]
  (let [r (try (p/run-procedure proc {:inputs {"tagg" "20260202"} :emit (fn [_])})
               (catch Exception e {:error (.getMessage e)}))]
    (check-true! "a misspelled input throws" (some? (:error r)))
    (check-true! "…and the message names it" (str/includes? (str (:error r)) "tagg")))
  (let [r (p/run-procedure proc {:inputs {"tag" "20260202"} :emit (fn [_])})]
    (check! "the declared input is used" :ok (:status r)))
  (let [r (p/run-procedure proc {:emit (fn [_])})]
    (check! "with no input the default is used, so the expect fails" :failed (:status r))))

;; ---------------------------------------------------------------------------
(println "\n=== 7. check-procedure rejects a :when / :each that names nothing ===")
(write-proc! "bad-when"
             "(command bad-when
  :about \"a :when naming no step\"
  (step one :why \"a\" :when nosuchstep (sh \"echo a\")))")
(let [probs (p/check-procedure (p/load-procedure dir "bad-when") "bad-when")]
  (check-true! "an unmatched :when is a problem" (seq probs))
  (check-true! "…and says it would mean ALWAYS RUN"
               (some #(str/includes? (str %) "ALWAYS RUN") probs)))
(write-proc! "bad-each"
             "(command bad-each
  :about \"a :each matching no step\"
  (check c :why \"x\" :each nosuch :expect \"ok\" (sh \"echo ok\"))
  (step one :why \"a\" (sh \"echo a\")))")
(let [probs (p/check-procedure (p/load-procedure dir "bad-each") "bad-each")]
  (check-true! "an unmatched :each is a problem" (seq probs))
  (check-true! "…and says it would verify nothing"
               (some #(str/includes? (str %) "verify nothing") probs)))

;; ---------------------------------------------------------------------------
(println "\n=== 8. the REAL procedures in the bench still load and validate ===")
(let [bench (io/file (System/getProperty "user.home") "grog-projects/hothouse")]
  (if-not (.isDirectory bench)
    (println "  (skipped: no hothouse bench on this machine)")
    (let [procs (p/list-procedures (p/procedures-dir bench))]
      (check-true! "the bench has procedures" (seq procs))
      (doseq [{:keys [id file]} (sort-by :id procs)]
        (let [proc (p/load-procedure (p/procedures-dir bench) id)
              probs (p/check-procedure proc id)]
          (check! (str "the real procedure " id " validates") [] probs))))))

;; ---------------------------------------------------------------------------
(println "\n=== cleanup ===")
(doseq [f (reverse (file-seq dir))] (.delete ^java.io.File f))

(println)
(if (pos? @failures)
  (do (println (str "procedures-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "procedures-test: all checks passed") (System/exit 0)))
