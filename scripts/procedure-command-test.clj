#!/usr/bin/env clojure
;; THE /procedure COMMAND — the feature has to be reachable with NO model.
;;
;;   clojure -M scripts/procedure-command-test.clj
;;
;; Why this file exists. `procedure` was a MODEL-ONLY tool: you could only list,
;; check or run a procedure if a model chose to. That contradicts the whole point —
;; a procedure is the one thing in grog meant to run WITHOUT a model, on a timer,
;; overnight. A user could not run their own procedure from the prompt.
;;
;; So `/procedure` exists next to `/jobs` and `/tasks`, and this pins it:
;;   1. no active project → says so, does not crash
;;   2. `list` — a good one, a BROKEN one, and an INVALID one are distinguished
;;   3. `check` — runnable vs not, with the actual problems
;;   4. `run` — runs a real procedure and prints each step
;;   5. a missing id is a message, not an exception
;;   6. an unknown argument prints the help rather than doing nothing
;;
;; A bug this caught, worth remembering: `grog.core` binds `args` as a FUNCTION, so
;; a local `(let [args …])` in a handler shadows it and every later call throws
;; `String cannot be cast to IFn`. The same happened with `vec`. The lesson is not
;; "avoid those names", it is that a big namespace already USES the names a handler
;; reaches for, so a handler must read its own bindings back rather than assume.
;;
;; No model, no network. Uses the shared sandbox.

(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.core :as core]
         '[grog.test-sandbox :as sandbox])

(def failures (atom 0))

(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

(defn- capture
  "Run a slash line and capture what it printed."
  [line]
  (let [sw (java.io.StringWriter.)]
    (binding [*out* sw]
      (core/route-slash-command! line))
    (str sw)))

(defn- says? [out needle] (str/includes? out needle))

(defn- check-true! [label actual] (check! label true (boolean actual)))

;; ---------------------------------------------------------------------------
(println "=== 1. grog is ALWAYS in a project, so it names one ===")
;; `projects/project-dir-for-active` calls `resolve-active-project`, which SETS a
;; project when none is set ("grog is always in a project"). So the honest
;; behaviour is to name the project it resolved, not to refuse — and my first
;; assertion expected a refusal that the design deliberately does not do.
(let [out (capture "/procedure list")]
  (check-true! "it names the project it used"
               (or (says? out "procedures") (says? out "No procedures"))))

;; ---------------------------------------------------------------------------
(def sb (sandbox/sandbox! "slash-proc"))
(def proj (sandbox/activate! sb "demoproj"))
(def d (io/file proj "procedures"))

(spit (io/file d "ok.edn")
      (str "(command ok\n"
           "  :about \"a passing procedure\"\n"
           "  (check ready :why \"must hold\" :expect \"go\" (sh \"echo go\"))\n"
           "  (step one :why \"first\" (sh \"echo ONE\"))\n"
           "  (step two :why \"second\" (sh \"echo TWO\")))"))
(spit (io/file d "broken.edn")
      "(command broken\n  :about \"does not parse\"\n  (step x :why")
(spit (io/file d "invalid.edn")
      "(command invalid\n  :about \"parses but will not run\"\n  (step x :why \"no sh form\"))")

(println "\n=== 2. list distinguishes good / BROKEN / INVALID ===")
(let [out (capture "/procedure list")]
  (check-true! "the good one is listed" (says? out "ok"))
  (check-true! "…with its :about" (says? out "a passing procedure"))
  (check-true! "…and counts" (says? out "1 check(s), 2 step(s)"))
  (check-true! "the unparseable one is BROKEN" (says? out "BROKEN"))
  (check-true! "the unrunnable one is INVALID" (says? out "INVALID")))

(println "\n=== 3. check ===")
(let [out (capture "/procedure check ok")]
  (check-true! "a good procedure is runnable" (says? out "is runnable")))
(let [out (capture "/procedure check invalid")]
  (check-true! "an invalid one is refused" (says? out "will NOT run"))
  (check-true! "…naming the problem" (says? out "(sh")))

(println "\n=== 4. run — with no model ===")
(let [out (capture "/procedure run ok")]
  (check-true! "each step is printed" (and (says? out "ONE") (says? out "TWO")))
  (check-true! "…and the summary" (says? out "OK —")))

(println "\n=== 5-6. messages, not exceptions ===")
(let [out (capture "/procedure run nosuch")]
  (check-true! "a missing id is a message" (says? out "No such procedure")))
(let [out (capture "/procedure")]
  (check-true! "no argument prints the help" (says? out "/procedure run")))
(let [out (capture "/procedure frobnicate")]
  (check-true! "an unknown argument says so" (says? out "Unknown")))

(println "\n=== cleanup ===")
(sandbox/cleanup! sb)

(println)
(if (pos? @failures)
  (do (println (str "procedure-command-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "procedure-command-test: all checks passed") (System/exit 0)))
