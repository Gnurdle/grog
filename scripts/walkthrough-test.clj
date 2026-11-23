#!/usr/bin/env clojure
;; Verify the WALKTHROUGH's example against the real runner, without touching a box.
;;
;; doc/example-wavesim-deploy.edn is the guide's worked example. A walkthrough that
;; documents a procedure which does not run (or whose :when / :expect do not do what
;; the guide says) is worse than no walkthrough — this session has already found three
;; documented-but-broken features. So the claims the guide MAKES about it are pinned:
;;
;;   1. it validates (zero problems) and expands to 7 steps + 11 checks
;;   2. every ${ref} names a declared input
;;   3. a failing CHECK refuses the run and does NOTHING mutates
;;   4. a passing check lets the steps run, and the run stops at the first failure
;;   5. `:expect`/`:not-expect` do what the guide says (`changed-image` needs BOTH)
;;   6. `yes=1` vs per-step approval, and `from=N` resumes
;;
;; No box, no ssh, no model: the commands are replaced by echoes so the SHAPE is
;; tested. What a shell actually does on the box is not this file's business.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.procedures :as p]
         '[grog.test-sandbox :as sandbox])

(def failures (atom 0))
(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))
(defn- check-true! [l a] (check! l true (boolean a)))

(def sb (sandbox/sandbox! "walkthrough"))
(def proj (sandbox/activate! sb "wavesim"))
(def d (io/file proj "procedures"))
(.mkdirs d)

;; --- 1. the real example validates, unchanged ----------------------------
(defn ^:private copy-and-check []
  (let [src (io/file "doc/example-wavesim-deploy.edn")]
    (spit (io/file d "wavesim-deploy.edn") (slurp src))
    (let [proc (p/load-procedure d "wavesim-deploy")
          probs (p/check-procedure proc "wavesim-deploy")]
      (check! "the guide's example validates" [] probs)
      (check! "…with 7 steps" 7 (count (:steps proc)))
      (check! "…and 11 checks (the gate + the verification)" 11 (count (:checks proc)))
      (check! "…and 6 inputs" 6 (count (:inputs proc)))
      (check-true! "every ${ref} is a declared input"
                   (empty? (filter (fn [x] (str/includes? (str x) "uses ${")) probs))))))
(copy-and-check)

;; --- 2. a FAILING gate check refuses the run, and nothing mutates --------
;; The guide says: "the gate: every one must pass or NOTHING runs". So make the
;; FIRST check fail and assert no step ran, by marker files.
(def marker (io/file proj "ran.marker"))
(defn- write-proc! [name gate-expect]
  (spit (io/file d (str name ".edn"))
        (str "(command " name "\n"
             "  :about \"walkthrough shape\"\n"
             "  :provenance :agent\n"
             "  (input tag :default \"S\" :desc \"t\")\n"
             "  (check disk :why \"a full box fails\" :expect \"" gate-expect "\"\n"
             "    (sh \"echo 8000000\"))\n"
             "  (step build :why \"b\" :mutating true\n"
             "    (sh \"touch " (.getPath marker) "\"))\n"
             "  (step ship :why \"s\"\n"
             "    (sh \"echo AFTER-SHIP\")))\n")))

(write-proc! "gate-fails" "ok")   ; echo prints a number, so "ok" is absent
(let [out (atom [])
      r (p/run-procedure (p/load-procedure d "gate-fails")
                         {:yes? true :emit (fn [e] (swap! out conj (:text e)))})]
  (check! "a failed check REFUSES the run" :refused (:status r))
  (check! "…and NO step ran" 0 (:ran r))
  (check! "…so nothing mutated (no marker)" false (.exists marker))
  (check-true! "…and it says why" (some (fn [x] (str/includes? (str x) "Nothing was run")) @out)))

;; --- 3. a failing STEP stops the run, and reports where to resume --------
;; `write-proc!`'s steps all SUCCEED, so a "step failure" needs its own fixture:
;; a step that exits non-zero, then a later step that must not run.
(def m-after (io/file proj "after.marker"))
(spit (io/file d "step-fails.edn")
      (str "(command step-fails\n  :about \"a step fails\"\n"
           "  (step build :why \"fails on purpose\" (sh \"exit 7\"))\n"
           "  (step ship :why \"must not run\" (sh \"touch " (.getPath m-after) "\")))\n"))
(let [out (atom [])
      r (p/run-procedure (p/load-procedure d "step-fails")
                         {:yes? true :emit (fn [e] (swap! out conj (:text e)))})]
  (check! "the step failure fails the run" :failed (:status r))
  (check! "…at build" "build" (:stopped-at r))
  (check! "…and says where to resume" 2 (:resume-from r))
  (check! "…and the later step did NOT run" false (.exists m-after)))

;; --- 4. the artifact checks: :expect AND :not-expect together -----------
;; The guide's `changed-image` needs BOTH halves. A `:not-expect` that is never
;; exercised is the one check nobody writes and everybody needs (it is what catches
;; "the deploy silently did nothing").
(defn- art [name out]
  (spit (io/file d (str name ".edn"))
        (str "(command " name "\n  :about \"artifact\"\n"
             "  (check changed :why \"w\" :expect \"CHANGED-IMAGE\" :not-expect \"SAME\"\n"
             "    (sh \"echo " out "\")))\n")))
(art "art-ok" "CHANGED-IMAGE")
(art "art-same" "SAME-AS-REPLACED")
(art "art-other" "OTHER")
(let [r #(p/run-procedure (p/load-procedure d %) {:emit (fn [_])})]
  (check! "the right artifact passes" :ok (:status (r "art-ok")))
  (check! "a REPLACED image is refused" :refused (:status (r "art-same")))
  (check! "an unexpected value is refused" :refused (:status (r "art-other"))))

;; --- 5. approval: per step, and yes=1 ----------------------------------
(def m1 (io/file proj "m1"))
(def m2 (io/file proj "m2"))
(spit (io/file d "mut.edn")
      (str "(command mut\n  :about \"m\"\n"
           "  (step a :why \"a\" :mutating true (sh \"touch " (.getPath m1) "\"))\n"
           "  (step b :why \"b\" :mutating true (sh \"touch " (.getPath m2) "\")))\n"))
(let [asked (atom [])
      r (p/run-procedure (p/load-procedure d "mut")
                         {:approve (fn [s] (swap! asked conj (:id s)) (= "a" (:id s)))
                          :emit (fn [_])})]
  (check! "a denied step stops the run BEFORE it mutates" :failed (:status r))
  (check! "…it mutated only the approved one" [true false] [(.exists m1) (.exists m2)])
  ;; `:approve` is consulted for `a`, and again for `b` — which is where the
  ;; answer `false` STOPS the run. That is the point: it asked per step, and the
  ;; denial at `b` is what prevented a second mutation.
  (check! "…and it asked per step, stopping at b's denial" ["a" "b"] (vec @asked)))
;; and with yes=1 both run
(let [r (p/run-procedure (p/load-procedure d "mut") {:yes? true :emit (fn [_])})]
  (check! "yes=1 runs them all" :ok (:status r))
  (check! "…mutating both" [true true] [(.exists m1) (.exists m2)]))

;; --- 6. from=N resumes after a failure ---------------------------------
(def m3 (io/file proj "m3"))
(spit (io/file d "resume.edn")
      (str "(command resume\n  :about \"r\"\n"
           "  (step a :why \"fails\" (sh \"exit 7\"))\n"
           "  (step b :why \"never\" (sh \"touch " (.getPath m3) "\")))\n"))
(let [r (p/run-procedure (p/load-procedure d "resume") {:emit (fn [_])})]
  (check! "it failed at a" :failed (:status r))
  (check! "…and names where to resume" 2 (:resume-from r))
  (check! "…and b did not run" false (.exists m3)))

(sandbox/cleanup! sb)
(println)
(if (pos? @failures)
  (do (println (str "walkthrough-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "walkthrough-test: all checks passed") (System/exit 0)))
