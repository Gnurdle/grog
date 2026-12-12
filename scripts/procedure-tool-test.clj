#!/usr/bin/env clojure
;; THE PROCEDURE TOOL — can the AGENT actually list, check and run a procedure?
;;
;;   clojure -M scripts/procedure-tool-test.clj
;;
;; Why this file exists. `grog.procedures` is a runner, and the runner working is
;; not the same as the MODEL being able to reach it. The skill loader taught that
;; lesson expensively: the function was fine, the wiring was dead, and it shipped
;; twice because nothing exercised the tool from the agent's side.
;;
;; So this drives `tools/session-tools` the way the loop does and calls the
;; `procedure` handler with the arguments a model would send. It pins:
;;   1. list — the project's procedures, and a helpful message when there are none
;;   2. check — a good procedure is runnable; a broken one is refused with reasons
;;   3. run — a passing procedure runs; a failing one reports FAILED and the resume point
;;   4. the gate — a procedure whose check fails runs NOTHING
;;   5. :mutating — refused without yes, runs with it (marker file, not echoed text)
;;   6. an undeclared input is an error the MODEL can read, not a silent default
;;   7. the tool is ABSENT when there is no project directory to run from
;;
;; No model, no network.

(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.agent.tools :as tools]
         '[grog.procedures :as procedures])

(def failures (atom 0))

(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

(defn- check-true! [label actual] (check! label true (boolean actual)))

;; THE SANDBOX IS MANDATORY, not tidiness: `run-procedure` RECORDS each run in the
;; active project's store, and with no active project set these tests wrote
;; `procedure.good.run.*` … into whichever project this machine last used (measured:
;; 12 keys in `website`). `grog.test-sandbox` is the shared fix.
(require '[grog.test-sandbox :as sandbox])
(def sb (sandbox/sandbox! "procedure-tool-test"))
(sandbox/activate! sb "sandboxproj")

(def tmp (str (System/getProperty "java.io.tmpdir")
              "/grog-procedure-tool-test-" (System/currentTimeMillis)))
(def dir (io/file tmp))
(.mkdirs dir)

(defn- write-proc! [name text]
  (spit (io/file dir (str name ".edn")) text)
  name)

(defn- tool
  "The procedure handler, wired exactly as client/loop.clj wires it.

  :procedure-dir is a THUNK, not a File: the directory is resolved per call so a
  session follows its own project instead of keeping whichever was active at session
  creation. The handler CALLS it (`!x` reads as `(x)`), so a File here would throw a ClassCastException."
  []
  (let [st (tools/session-tools {:ask-user! (fn [_] "no")
                                 :load-skill! (fn [_] "no skills")
                                 :spawn-agent! (fn [_] "no")
                                 :view-image! (fn [_] nil)
                                 :procedure-dir (fn [] dir)
                                 :!procedure-run procedures/run-procedure})]
    (get-in st [:handlers "procedure"])))

(defn- call [& args] ((tool) (apply hash-map args)))

;; --- fixtures -------------------------------------------------------------
(write-proc! "good"
             "(command good
  :about \"a procedure that passes\"
  (check ready :why \"must hold\" :expect \"ok\"
    (sh \"echo ok\"))
  (step one :why \"first\" (sh \"echo ONE-RAN\"))
  (step two :why \"second\" (sh \"echo TWO-RAN\")))")

(write-proc! "fails"
             "(command fails
  :about \"a procedure whose check fails\"
  (check ready :why \"this fails\" :expect \"IMPOSABLE\"
    (sh \"echo nope\"))
  (step never :why \"must not run\" (sh \"echo NEVER-RAN\")))")

(write-proc! "broken"
             "(command broken
  :about \"an invalid procedure\"
  (step one :why \"a step with no (sh ...) form\"))")

(write-proc! "stepfails"
             "(command stepfails
  :about \"a procedure whose step fails\"
  (step one :why \"fails\" (sh \"exit 7\"))
  (step two :why \"never\" (sh \"echo TWO-RAN\")))")

(def marker (io/file dir "mut.marker"))
(write-proc! "muty"
             (str "(command muty
  :about \"a mutating procedure\"
  (step go :why \"writes\" :mutating true
    (sh \"touch " (.getPath marker) "\")))"))

(write-proc! "needsinput"
             "(command needsinput
  :about \"declares an input\"
  (input tag :default \"dflt\" :desc \"the tag\")
  (step show :why \"prints it\" :expect \"given\"
    (sh \"echo ${tag}\")))")

;; ---------------------------------------------------------------------------
(println "=== 1. list ===")
(let [r (call :op "list")]
  (check! "list succeeds" false (:error? r))
  (check-true! "names the good procedure" (str/includes? (:text r) "good"))
  (check-true! "shows its :about" (str/includes? (:text r) "a procedure that passes"))
  ;; A procedure that cannot RUN must not be listed as though it can — that is
  ;; where a careless `run` starts. `INVALID` (validated, won't run) is distinct
  ;; from `BROKEN` (did not even parse).
  (check-true! "marks the unrunnable one INVALID, not as fine"
               (str/includes? (:text r) "INVALID"))
  (check-true! "…and points at the diagnosis" (str/includes? (:text r) "op=check")))

(println "\n=== 2. check ===")
(let [good (call :op "check" :name "good")
      bad (call :op "check" :name "broken")
      missing (call :op "check" :name "nope")]
  (check! "a good procedure is runnable" false (:error? good))
  (check-true! "…and it says so with counts" (str/includes? (:text good) "runnable"))
  (check! "a broken procedure is refused" true (:error? bad))
  (check-true! "…naming the problem" (str/includes? (:text bad) "sh"))
  (check! "an unknown name is an error" true (:error? missing))
  (check-true! "…that tells the model how to find them"
               (str/includes? (:text missing) "op=list")))

(println "\n=== 3. run ===")
(let [r (call :op "run" :name "good")]
  (check! "a passing procedure succeeds" false (:error? r))
  (check-true! "its output is in the result" (str/includes? (:text r) "ONE-RAN"))
  (check-true! "…all steps" (str/includes? (:text r) "TWO-RAN"))
  (check-true! "…and it says OK" (str/includes? (:text r) "OK")))
(let [r (call :op "run" :name "stepfails")]
  (check! "a failing step is an error" true (:error? r))
  (check-true! "it says FAILED" (str/includes? (:text r) "FAILED"))
  (check-true! "it names the failing step" (str/includes? (:text r) "one"))
  (check-true! "it gives the resume point" (str/includes? (:text r) "from="))
  (check-true! "the later step did NOT run" (not (str/includes? (:text r) "TWO-RAN"))))

(println "\n=== 4. the gate — a failed check runs NOTHING ===")
(let [r (call :op "run" :name "fails")]
  (check! "it is refused" true (:error? r))
  (check-true! "it says REFUSED" (str/includes? (:text r) "REFUSED"))
  (check-true! "no step ran" (not (str/includes? (:text r) "NEVER-RAN"))))

(println "\n=== 5. :mutating needs `yes` ===")
(let [r (call :op "run" :name "muty")]
  (check! "without yes it refuses" true (:error? r))
  (check! "…and did not mutate (no marker file)" false (.exists marker)))
(let [r (call :op "run" :name "muty" :yes true)]
  (check! "with yes it runs" false (:error? r))
  (check! "…and DID mutate (marker file exists)" true (.exists marker)))

(println "\n=== 6. an undeclared input is a readable error ===")
(let [r (call :op "run" :name "needsinput" :inputs {"tagg" "given"})]
  (check! "a misspelled input is an error" true (:error? r))
  (check-true! "…naming the typo" (str/includes? (:text r) "tagg")))
(let [r (call :op "run" :name "needsinput" :inputs {"tag" "given"})]
  (check! "the declared input works" false (:error? r)))

(println "\n=== 7. NO PROJECT BOUND — the tool still exists and says so ===")
;; This section asserted the OLD contract: no captured directory meant the tool was
;; absent from the schema entirely. That is no longer true and should not be: the
;; directory is resolved per call, so "is there a directory?" is not knowable when
;; the tools are built. A call with no project bound now gets an error that NAMES
;; that condition, which is more useful than the tool silently not existing.
(let [st (tools/session-tools {:ask-user! (fn [_] "no")
                               :load-skill! (fn [_] "no")
                               :spawn-agent! (fn [_] "no")
                               :view-image! (fn [_] nil)
                               :procedure-dir (fn [] nil)})
      h (get-in st [:handlers "procedure"])]
  (check! "the tool IS offered" true (fn? h))
  (check-true! "and its schema is listed"
               (boolean (some #(= "procedure" (:name %)) (:tools st))))
  (let [r (h {:op "list"})]
    (check! "calling it reports the missing project, not an empty one" true (:error? r))
    (check-true! "…naming the project condition"
                 (str/includes? (:text r) "no project is bound"))))

(println "\n=== 8. unknown op ===")
(let [r (call :op "frobnicate" :name "good")]
  (check! "an unknown op is an error" true (:error? r))
  (check-true! "…that lists the valid ones" (str/includes? (:text r) "list")))

(println "\n=== cleanup ===")
(doseq [f (reverse (file-seq dir))] (.delete ^java.io.File f))

(println)
(if (pos? @failures)
  (do (println (str "procedure-tool-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "procedure-tool-test: all checks passed") (System/exit 0)))
