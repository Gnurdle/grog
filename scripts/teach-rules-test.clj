#!/usr/bin/env clojure
;; THE RULE DIGEST — the fix for the drafter's 17% recall.
;;
;;   clojure -M scripts/teach-rules-test.clj
;;
;; Why this file exists. The drafter recovered 12 of 12 commands but only 17% of the
;; reasoning, and the reason was NOT a bug in the matcher: the project's memory
;; store held two 5,000-character JSON blobs, and ANY three words from a command
;; appear somewhere in a blob that size. A haystack cannot be a lookup key.
;;
;; So a project may keep `rules.edn` — one rule per form, each declaring the
;; TRIGGERS that make a command its business:
;;
;;     (rule rollback-before-same-tag-load
;;       :why     "docker load over a colliding tag MOVES the tag ..."
;;       :matches ("docker\\s+load" "docker\\s+tag[^&|;]*-prev")
;;       :because "measured 2026-11-18")
;;
;; That inverts the search: the rule says what it is about, instead of the matcher
;; hoping a blob contains the right words. Measured on the engage-box session:
;;
;;     store only     : 17% of forms get a real rule  (11 of 64)
;;     digest added   : 38%                          (24 of 64)   <- this test
;;
;; and, for the first time, 2 real `check`s WITH verdicts (the digest supplied
;; `:expect "200"`), which the store could never do because a blob has no verdict.
;;
;; What is pinned:
;;   1. reading a digest: every `(rule …)` found, triggers COMPILED.
;;   2. a digest with problems is REFUSED with a reason, not silently used —
;;      a trigger that will not compile never fires, which looks like no rule.
;;   3. matching: an explicit trigger beats keyword guessing, and the LONGEST
;;      trigger wins, not first-in-file.
;;   4. the drafter PREFERS the digest over the store.
;;   5. a digest `:expect` is the ONLY way a drafted observation becomes a
;;      `check` — with no verdict it must stay a `claim`.
;;   6. DISCRIMINATION: without the digest the recall falls back to the store's.
;;
;; No model, no network. Fixtures are written to a temp dir.

(require '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.teach :as teach]
         '[grog.teach.draft :as draft]
         '[grog.teach.rules :as rules])

(def failures (atom 0))

(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

(defn- check-true! [label actual] (check! label true (boolean actual)))

(def tmp (str (System/getProperty "java.io.tmpdir")
              "/grog-teach-rules-test-" (System/currentTimeMillis)))
(def dir (doto (io/file tmp "proj") .mkdirs))

(defn- write-digest! [text]
  (spit (io/file dir "rules.edn") text))

;; ---------------------------------------------------------------------------
(println "=== 1. reading and validating a digest ===")
(write-digest! "{:rules
 [(rule rollback-tag
    :about \"re-tag before a same-tag load\"
    :why \"docker load over a colliding tag MOVES the tag\"
    :matches (\"docker\\\\s+load\" \"-prev\")
    :because \"2026-11-18\")
  (rule peers
    :about \"three peers\"
    :why \"one leader and two relays\"
    :matches (\"peer\" \"raft\")
    :expect \"3\")]}")

(def rs (rules/read-rules dir))
(check! "both rules are read" 2 (count rs))
(check! "…with their triggers COMPILED, not as strings" 2
        (count (filter #(every? (fn [p] (instance? java.util.regex.Pattern p)) (:matches %)) rs)))
(check! "…and the verdict is kept only where given" ["3"]
        (vec (keep :expect rs)))
(check! "a clean digest validates" [] (rules/check-digest dir))

(println "\n=== 2. a broken digest is REFUSED, not silently used ===")
(write-digest! "{:rules
 [(rule no-triggers :about \"a\" :why \"b\")
  (rule bad-regex :about \"a\" :why \"b\" :matches (\"([unclosed\"))
  (rule no-why :about \"a\" :matches (\"x\"))]}")
(let [probs (rules/check-digest dir)
      txt (str/join "\n" probs)]
  (check-true! "a rule with no :matches is a problem"
               (str/includes? txt "can never fire"))
  (check-true! "a trigger that will not compile is a problem"
               (str/includes? txt "will not compile"))
  (check-true! "a rule with no :why is a problem" (str/includes? txt "needs :why"))
  (check-true! "and the uncompilable trigger was DROPPED, not kept"
               (empty? (:matches (first (filter #(= "bad-regex" (:id %))
                                               (rules/read-rules dir)))))))

(println "\n=== 3. matching: explicit trigger beats guesswork ===")
(def match-rules
  [{:id "general" :why "a general docker rule" :matches [(re-pattern "docker")]}
   {:id "specific" :why "the rollback rule" :matches [(re-pattern "docker\\s+load")
                                                      (re-pattern "-prev")]}])
;; ORDER IN THE FILE MUST NOT DECIDE MEANING: "general" is first, and a
;; first-match-wins matcher would return it.
(check! "the LONGEST trigger wins, not first-in-file" "specific"
        (:id (rules/match match-rules "docker load x | ssh 'gunzip | docker' && docker tag a b-prev")))
(check! "a command only the general rule matches still gets it" "general"
        (:id (rules/match match-rules "docker images")))
(check! "a command nothing matches gets nil" nil
        (rules/match match-rules "ls -la"))

;; ---------------------------------------------------------------------------
(println "\n=== 4-5. the drafter PREFERS the digest, and its :expect makes a check ===")
(def calls (:calls (edn/read-string (slurp "evals/fixtures/engage-box-4c8b5bf8-calls.edn"))))
(def labelled (teach/label-session {:calls calls} {}))
;; a store that WOULD match badly (the real failure: a 5,000-char blob matching
;; everything) — one blob mentioning many words, as the real store did
(def bad-store [{:key "engage-box:wavesim-deploy"
                 :text (str/lower-case "docker image tag load build nodes raft peer devices edn file read curl 4444")
                 :value "docker tag load build nodes raft peer devices edn file read curl 4444"}])

(def no-digest (draft/draft labelled {:id "drafted" :session-id "s" :entries bad-store}))
(def with-digest (draft/draft labelled {:id "drafted" :session-id "s" :entries bad-store
                                        :rules rs}))

(println (format "     without a digest: %d of 64 forms get a real rule"
                 (get-in no-digest [:report :why-from-digest])))
(println (format "     with a digest:    %d of 64"
                 (get-in with-digest [:report :why-from-digest])))
(check-true! "the digest supplies MORE real rules than the store alone"
             (> (get-in with-digest [:report :why-from-digest])
                (get-in no-digest [:report :why-from-digest])))
(check-true! "and it supplies several, not one by luck"
             (>= (get-in with-digest [:report :why-from-digest]) 5))

;; an observation with NO verdict must stay a claim — a check that cannot fail is
;; worse than a claim that never blocks, because it looks like a gate.
(def no-verdict (draft/draft labelled {:id "drafted" :session-id "s" :rules []}))
(check! "with no rule at all: zero checks (they stay claims)" 0
        (get-in no-verdict [:report :checks]))
(check-true! "…and the claims are still reported"
             (pos? (get-in no-verdict [:report :claims])))

;; ---------------------------------------------------------------------------
(println "\n=== 6. the draft from a digest still VALIDATES as a procedure ===")
(spit (io/file dir "drafted.edn") (:edn with-digest))
(require '[grog.procedures :as procs])
(let [proc (procs/load-procedure dir "drafted")
      probs (procs/check-procedure proc "drafted")]
  (check! "check-procedure finds no problem" [] probs)
  (check-true! "it has steps" (pos? (count (:steps proc))))
  ;; A verdict may only come from a digest rule — never invented. So every check's
  ;; :expect must be one a digest rule declares; anything else is a guess.
  (let [declared (set (keep :expect rs))
        invented (remove declared (keep #(get-in % [:attrs :expect]) (:all proc)))]
    (check! "every :expect came from the digest, none invented" [] (vec invented))))

(println "\n=== cleanup ===")
(doseq [f (reverse (file-seq (io/file tmp)))] (.delete ^java.io.File f))

(println)
(if (pos? @failures)
  (do (println (str "teach-rules-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "teach-rules-test: all checks passed") (System/exit 0)))
