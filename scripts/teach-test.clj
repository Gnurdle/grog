#!/usr/bin/env clojure
;; THE CLASSIFIER — the top technical risk of Phase 2, measured.
;;
;;   clojure -M scripts/teach-test.clj
;;
;; Why this file exists. `grog.teach` decides which of a session's tool calls become
;; STEPS of a procedure, which become CHECKS, and which are NOISE that must be
;; dropped. Everything downstream depends on it: a missed step means the drafted
;; procedure does not do the work, and a false step means it mutates something the
;; human only ever looked at.
;;
;; The fixture is 82 REAL tool calls from the engage-box deploy session, HAND-LABELLED
;; (evals/fixtures/engage-box-4c8b5bf8-labels.edn). Hand-labelling it changed my own
;; mind twice, which is the value: my first mechanical pass scored 18 steps, the
;; honest hand-label said 11, and the classifier then found a 12th — call 69 runs
;; BOTH `docker inspect` and `docker tag … -prev` in one ssh command, so my label was
;; wrong and the classifier was right.
;;
;; What is pinned:
;;   1. ZERO missed steps. A lost step is silent; it must not happen at all.
;;   2. ZERO false steps. Mutating what you only meant to inspect is the other
;;      unrecoverable error.
;;   3. Accuracy over ALL calls, stated as a number rather than a vibe.
;;   4. The specific hard cases, one at a time: a read-only `docker run … cat` is a
;;      check while `docker run -d` is a step; a compound ssh command with one
;;      mutation is a step; `cat Makefile` is not a build.
;;   5. DISCRIMINATION — the rules are neutralised and the score must drop, or the
;;      test is decoration.
;;
;; No model, no network, no project directory.

(require '[clojure.edn :as edn]
         '[clojure.string :as str]
         '[grog.teach :as teach])

(def failures (atom 0))

(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

(defn- check-true! [label actual] (check! label true (boolean actual)))

(def fixture-dir "evals/fixtures")
(def calls (:calls (edn/read-string (slurp (str fixture-dir "/engage-box-4c8b5bf8-calls.edn")))))
(def labels (:calls (edn/read-string (slurp (str fixture-dir "/engage-box-4c8b5bf8-labels.edn")))))

(println (format "fixture: %d calls, %d labels" (count calls) (count labels)))

;; ---------------------------------------------------------------------------
(println "\n=== 1-3. the score against the hand labels ===")
(def predicted (teach/label-session {:calls calls} {}))
(def s (teach/score predicted labels))

(check! "every call is classified" (count calls) (count predicted))
(check! "NO MISSED STEPS (a lost step is silent)" [] (:missed-steps s))
(check! "NO FALSE STEPS (never mutate what was only inspected)" [] (:false-steps s))
(check-true! "accuracy over all calls is at least 0.75" (>= (:accuracy s) 0.75))

(def hand-steps (count (filter #(= :step (:label %)) labels)))
(def got-steps (count (filter #(= :step (:label %)) predicted)))
(check! "the draft has the same number of steps as the hand label"
        hand-steps got-steps)
(check-true! "…and it is a meaningful number, not zero" (pos? got-steps))

(println (format "     accuracy %.1f%% (%d/%d) · steps %d/%d · checks %d/%d · noise %d/%d"
                 (* 100 (:accuracy s)) (:correct s) (:n s)
                 got-steps hand-steps
                 (count (filter #(= :check (:label %)) predicted))
                 (count (filter #(= :check (:label %)) labels))
                 (count (filter #(= :noise (:label %)) predicted))
                 (count (filter #(= :noise (:label %)) labels))))

;; ---------------------------------------------------------------------------
(println "\n=== 4. the hard cases, one at a time ===")
(defn classify [tool args] (teach/classify-call {:tool tool :args args} {}))

(check! "a read-only `docker run --rm … cat` is a CHECK, not a step"
        :check (classify "shell" {:command "docker run --rm --network none --entrypoint cat img /app/x.edn"}))
(check! "…but `docker run -d` is a STEP"
        :step (classify "shell" {:command "docker run -d --name wtest img"}))
(check! "`cat Makefile` is not a build"
        :check (classify "shell" {:command "cd /d/x && cat Makefile stamp.edn"}))
(check! "`make build` IS a step"
        :step (classify "shell" {:command "cd /d/x && nohup make build IMAGE_VERSION=20261118"}))
(check! "`docker inspect` is a check"
        :check (classify "shell" {:command "docker inspect img --format '{{.Id}}'"}))
(check! "`docker tag` is a step"
        :step (classify "shell" {:command "docker tag abc img:prev"}))
(check! "a compound ssh with ONE mutation is a STEP (the mutation wins)"
        :step (classify "shell" {:command "ssh -i k engage 'docker inspect w --format x; docker tag a b'"}))
(check! "an ssh that only inspects is a CHECK"
        :check (classify "shell" {:command "ssh -i k engage 'docker ps; docker images'"}))
(check! "a file write is a step (the approval gate says so)"
        :step (classify "write_file" {:path "/x/y.md" :content "…"}))
(check! "a read_file is a check"
        :check (classify "read_file" {:path "/x/y.md"}))
(check! "a git commit is a step"
        :step (classify "git" {:args ["commit" "-m" "x"]}))
(check! "a git status is a check"
        :check (classify "git" {:args ["status" "-sb"]}))
(check! "`sqlite3 -readonly` is a check"
        :check (classify "shell" {:command "sqlite3 -readonly db 'select 1'"}))
(check! "a bare `sqlite3` read-write is a step"
        :step (classify "shell" {:command "sqlite3 db 'insert into t values (1)'"}))

;; ---------------------------------------------------------------------------
(println "\n=== 4b. superseded polls: keep the LAST of each build, not all four ===")
;; The session polls the fetch log 4 times (two killed at the tool timeout). Only the
;; final state is a fact worth recording; the killed ones encode a property of the
;; SESSION (a 60s tool limit), not of the work.
(def poll-calls
  [{:idx 0 :tool "shell" :args {:command "nohup ./fetch > /tmp/fetch.log 2>&1 &"}}
   ;; THREE polls of the same log, as the real session had (two were killed at the
   ;; 60s tool timeout). Only the last is a fact about the work.
   {:idx 1 :tool "shell" :args {:command "sleep 120; tail -25 /tmp/fetch.log"}}
   {:idx 2 :tool "shell" :args {:command "sleep 150; tail -30 /tmp/fetch.log"}}
   {:idx 3 :tool "shell" :args {:command "sleep 60; pgrep -af fetch; tail -32 /tmp/fetch.log"}}
   {:idx 4 :tool "shell" :args {:command "nohup ./ship > /tmp/ship.log 2>&1 &"}}
   {:idx 5 :tool "shell" :args {:command "sleep 90; tail -4 /tmp/ship.log"}}])
(def labelled-polls (teach/label-session {:calls poll-calls} {}))
(def noise-idx (set (map :idx (filter #(= :noise (:label %)) labelled-polls))))
(check-true! "BOTH earlier polls of the same log are dropped"
             (and (contains? noise-idx 1) (contains? noise-idx 2)))
(check! "…and the LAST poll of that log is kept" false (contains? noise-idx 3))
(check! "a poll of a DIFFERENT log is kept" false (contains? noise-idx 5))
(check-true! "the launch itself is a step" (some #(and (= 0 (:idx %)) (= :step (:label %)))
                                                labelled-polls))

;; ---------------------------------------------------------------------------
(println "\n=== 5. DISCRIMINATION — neutralise the mutation rules, the score must drop ===")
;; Re-run classification with the mutation verbs emptied. If accuracy does NOT fall,
;; the mutation rules were not carrying the decision and this whole test is decoration.
(let [mut-vars (-> (ns-resolve 'grog.teach 'mutation-verbs) deref)
      broken (with-redefs [grog.teach/mutates? (constantly false)]
               (teach/label-session {:calls calls} {}))
      broken-score (teach/score broken labels)]
  (check-true! "with mutation rules neutralised, steps are LOST"
               (pos? (count (:missed-steps broken-score))))
  (check-true! "…and accuracy falls"
               (< (:accuracy broken-score) (:accuracy s))))

(println)
(if (pos? @failures)
  (do (println (str "teach-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "teach-test: all checks passed") (System/exit 0)))
