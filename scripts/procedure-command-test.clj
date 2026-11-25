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

(defn- capture-route
  "The ROUTING verdict for a slash line, its output discarded — the question
  `does this line reach a handler, or does it go to the model?`"
  [line]
  (binding [*out* (java.io.StringWriter.)]
    (core/route-slash-command! line)))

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
(let [out (capture "/proc")]
  (check-true! "no argument prints the help" (says? out "/proc run")))
(let [out (capture "/proc frobnicate")]
  (check-true! "an unknown argument says so" (says? out "Unknown")))

(println "\n=== 7. /proc is the name; /procedure is the alias ===")
;; THE REPORTED DEAD END: a user typed `/proc`, nothing recognised it, and the
;; line went to the model to be *deciphered* — an LLM turn spent guessing that a
;; half-remembered command existed. `/proc` must route on its own, and the long
;; name must still work for anyone whose fingers learned it first.
(doseq [line ["/proc" "/proc list" "/proc check ok" "/proc run ok"
              "/proc\n" "  /proc list  " "\t/proc\t"]]
  (check! (pr-str line) :grog.core/handled (capture-route line)))
(doseq [line ["/procedure" "/procedure list" "/procedure check ok"]]
  (check! (str (pr-str line) " (alias)") :grog.core/handled (capture-route line)))

;; …and the near misses must NOT be swallowed by the command itself: `/project`
;; is a DIFFERENT command and keeps its own routing, and a line that is prose —
;; not a near miss of any command — still reaches the model.
(check! "/project is still its own command" :grog.core/handled (capture-route "/project"))
(doseq [line ["/process list" "/proceed help" "run /proc" "what does /proc do?"
              "/tmp is full"]]
  (check! (str (pr-str line) " → the model") :grog.core/llm (capture-route line)))
;; A near miss of a real command is a TYPO, and a typo is answered locally (see
;; section 9) — `/procedures list` is one edit from `/procedure`, so it must not
;; be paid for with a model turn.
(check! "/procedures list is a typo, not prose" :grog.core/handled
        (capture-route "/procedures list"))
(check! "/procX list is a typo, not prose" :grog.core/handled
        (capture-route "/procX list"))

(println "\n=== 8. the messages name the command the user must type ===")
;; A message that says `/procedure list` while the help says `/proc` sends the
;; user to a name that (now) only works as an alias. Every hint names `/proc`.
(doseq [[line needle] [["/proc list" "INVALID (1) — /proc check"]
                       ["/proc run nosuch" "— /proc list"]
                       ["/proc check nosuch" "— /proc list"]
                       ["/proc frobnicate" "Unknown /proc argument"]]]
  (check-true! (str (pr-str line) " names /proc") (says? (capture line) needle)))

(println "\n=== 9. an unrecognised command is answered WITHOUT a model ===")
;; The other half of the report: `/proc` reached the MODEL because nothing local
;; claimed it, and a typo must not cost a turn. A bare `/word` is answered here,
;; with a suggestion when it is a near miss.
(let [out (capture "/modle")]
  (check! "a near miss is handled locally" :grog.core/handled (capture-route "/modle"))
  (check-true! "…and says it is not a command" (says? out "Not a command: /modle"))
  (check-true! "…and names the command it meant" (says? out "Did you mean /model?")))
(let [out (capture "/procedres list")]
  (check-true! "a near miss WITH arguments is handled too"
               (says? out "Did you mean /proc?")))
(let [out (capture "/xyzzy")]
  (check! "an unrecognisable command is still handled" :grog.core/handled
          (capture-route "/xyzzy"))
  (check-true! "…and points at /help instead of inventing a suggestion"
               (and (says? out "/help lists every command")
                    (not (says? out "Did you mean")))))

;; …and the narrow part REALLY is narrow: prose that merely MENTIONS a command
;; must reach the model, because it is a question about a command, not a typo.
(doseq [line ["what does /proc do?" "run /proc now" "explain /proc" "hello"]]
  (check! (str (pr-str line) " → the model") :grog.core/llm (capture-route line)))

(println "\n=== cleanup ===")
(sandbox/cleanup! sb)

(println)
(if (pos? @failures)
  (do (println (str "procedure-command-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "procedure-command-test: all checks passed") (System/exit 0)))
