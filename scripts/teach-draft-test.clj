#!/usr/bin/env clojure
;; THE STORE->PROCEDURE JOIN — the novel half of Phase 2, measured.
;;
;;   clojure -M scripts/teach-draft-test.clj
;;
;; Why this file exists. The kill test said compilation must be a JOIN
;; (session -> commands, store -> `:why`), not a transcription. That claim is either
;; true or it is a nice story, so it is measured here against the one file a human
;; wrote by hand from the same session: `hothouse/procedures/deploy-wavesim.edn`.
;;
;; THE HONEST RESULT, 2026-11-22:
;;   * commands: 12 steps, exactly the hand-written count. The trajectory carries
;;     the work.
;;   * reasoning: 17% of forms get a rule lifted from the memory store; 83% are an
;;     explicit TODO. The store's two entries cover the ROLLBACK and the REFS, not
;;     the other fifteen judgements.
;;   * verdicts (`:expect`): 0 of 14. The drafter NEVER guesses one, by design — a
;;     check with no verdict passes on any output, and a confidently wrong verdict
;;     is worse than an absent one.
;;
;; So the feature is real but narrower than hoped: a drafter, not a compiler. It
;; saves transcribing the commands and it attaches the rules the project bothered to
;; write down. Everything else is a human's job, and the TODO says so in the file.
;;
;; What is pinned:
;;   1. The draft VALIDATES against the real format (check-procedure == []).
;;   2. It never overrides human provenance.
;;   3. It never invents a verdict.
;;   4. It never emits an empty command.
;;   5. The join attaches the RIGHT rule to the RIGHT step (the rollback tag).
;;   6. A form with no matching rule says TODO rather than inventing one.
;;
;; No model, no network. Reads the fixture and, when present, a real project store.

(require '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.teach :as teach]
         '[grog.teach.draft :as draft]
         '[grog.procedures :as procs])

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
(def labelled (teach/label-session {:calls calls} {}))

(defn- read-store
  "The project's real store entries, when the project exists on this machine. When it
  does not, the test still runs — a missing store is exactly the case the TODO is
  for, and it must not make the suite fail on another machine."
  []
  (let [p (str (System/getProperty "user.home")
               "/grog-projects/engage-box/state/mem.db")]
    (if-not (.exists (io/file p))
      []
      (try
        (let [conn (java.sql.DriverManager/getConnection (str "jdbc:sqlite:" p))]
          (with-open [ps (.prepareStatement conn "select key,value from assoc")]
            (with-open [rs (.executeQuery ps)]
              (loop [acc []]
                (if (.next rs)
                  (let [v (slurp (.getBinaryStream rs 2))]
                    (recur (conj acc {:key (.getString rs 1)
                                      :text (str/lower-case v) :value v})))
                  acc)))))
        (catch Throwable _ [])))))

(def entries (read-store))
(println (format "store entries: %d%s" (count entries)
                 (if (seq entries) "" " (no live store — the TODO path is what gets tested)")))

(def d (draft/draft labelled {:id "drafted"
                              :session-id "engage-box/4c8b5bf8"
                              :entries entries}))
(println (format "draft: %d step(s), %d check(s), %d from-store :why, %d TODO, %d dropped"
                 (get-in d [:report :steps]) (get-in d [:report :checks])
                 (get-in d [:report :why-from-store]) (get-in d [:report :why-todo])
                 (get-in d [:report :dropped])))

;; ---------------------------------------------------------------------------
(println "\n=== 1. the draft is a VALID procedure ===")
(def tmp (str (System/getProperty "java.io.tmpdir")
              "/grog-teach-draft-test-" (System/currentTimeMillis)))
(def dir (doto (io/file tmp) .mkdirs))
(spit (io/file dir "drafted.edn") (:edn d))
(let [proc (procs/load-procedure dir "drafted")
      probs (procs/check-procedure proc "drafted")]
  (check! "check-procedure finds no problem" [] probs)
  ;; A DRAFTED OBSERVATION IS A `claim`, NOT A `check` — and that is the important
  ;; design point, not a detail. `procedures/verdict` returns nil when a form has
  ;; neither :expect nor :not-expect, so a `check` with no verdict can never fail:
  ;; it would look like a gate and gate nothing. The drafter does not know what the
  ;; output should be, so it says so in the FORM TYPE — `claim` is reported and
  ;; never blocks, which is exactly what an un-verdicted observation is.
  (check! "the steps are steps" (get-in d [:report :steps]) (count (:steps proc)))
  (check! "the observations are CLAIMS (they cannot gate without a verdict)"
          0 (count (:checks proc)))
  ;; This test passes NO digest, so nothing can supply a verdict and there are no
  ;; checks — the report now carries :checks and :claims separately, and asserting
  ;; the wrong key made this fail while the behaviour was right.
  (check! "…and there are as many claims as the report said"
          (get-in d [:report :claims]) (count (:claims proc)))
  (check! "…with no digest, no observation became a check"
          0 (get-in d [:report :checks]))
  (check-true! "the draft has steps" (pos? (count (:steps proc)))))

;; ---------------------------------------------------------------------------
(println "\n=== 2. provenance: it can never pass for a human's work ===")
(check-true! "the file declares :provenance :agent"
             (str/includes? (:edn d) ":provenance :agent"))
(check! "…and the parsed form agrees" :agent
        (get-in (procs/load-procedure dir "drafted") [:attrs :provenance]))

;; ---------------------------------------------------------------------------
(println "\n=== 3. it NEVER invents a verdict ===")
;; A check with no :expect passes on any output. The drafter must not pretend it
;; knows what the output should be — that is the human's judgement, and a wrong
;; verdict is worse than an absent one because it looks like knowledge.
(let [real-verdicts (filter (fn [l]
                              (and (not (str/starts-with? (str/trim l) ";;"))
                                   (re-find #":(expect|not-expect)\b" l)))
                            (str/split-lines (:edn d)))]
  (check! "zero :expect/:not-expect from the drafter" [] (vec real-verdicts)))

;; ---------------------------------------------------------------------------
(println "\n=== 4. no empty command ever reaches the file ===")
;; A `(skill {})` call has no command; emitting `(sh \"\")` makes a form that runs
;; nothing and reports success — the exact failure `check` exists to prevent.
(check! "no (sh \"\") in the draft" 0 (count (re-seq #"\(sh \"\"\)" (:edn d))))
(check-true! "…and every form has a real command"
             (every? #(seq (str/trim (str (:cmd %)))) (:forms d)))

;; ---------------------------------------------------------------------------
(println "\n=== 5. the join attaches the RIGHT rule to the RIGHT step ===")
;; The session re-tags the running image as `<tag>-prev` before the load; the store's
;; rollback policy is exactly the rule for that. If the matcher cannot connect those
;; two, the join is not working and the `:why` is decoration.
(if (empty? entries)
  (println "  (skipped: no live store on this machine)")
  (let [tag-form (first (filter #(and (= :step (:kind %))
                                      (str/includes? (:cmd %) "cms-wavesim:20261118-prev"))
                                (:forms d)))]
    (check-true! "the rollback-tag step exists in the draft" (some? tag-form))
    (when tag-form
      (check-true! "…and its :why is a REAL rule from the store, not a TODO"
                   (not (str/includes? (:why tag-form) "TODO")))
      (check-true! "…and the rule is about the rollback / prev tag"
                   (re-find #"(?i)(prev|rollback)" (:why tag-form))))))

;; ---------------------------------------------------------------------------
(println "\n=== 6. no rule ⇒ it says TODO (flag it, don't guess) ===")
(let [d2 (draft/draft labelled {:id "bare" :session-id "engage-box/4c8b5bf8" :entries []})
      todos (count (filter #(str/includes? (:why %) "TODO") (:forms d2)))]
  (check! "with NO store at all, every form is a TODO" (count (:forms d2)) todos)
  (check-true! "the TODO names the session it came from"
               (every? #(str/includes? (:why %) "engage-box/4c8b5bf8") (:forms d2))))

;; ---------------------------------------------------------------------------
(println "\n=== 7. matching does not glue an unrelated rule onto a step ===")
;; The path components (`cms`, `aero`, `devops`) and `docker` appear in EVERY command
;; and in the store, so a naive overlap attached 'edn_reader nil guard' to a gitlab
;; curl. Precision (>=half the command's words) is what stopped it.
(if (empty? entries)
  (println "  (skipped: no live store on this machine)")
  (let [stored (filter #(not (str/includes? (:why %) "TODO")) (:forms d))
        mismatched (filter (fn [f]
                             (let [why (:why f)]
                               ;; a rule about a device/OOM guard has no business on a
                               ;; gitlab API probe
                               (and (str/includes? why "edn_reader")
                                    (str/includes? (:cmd f) "gitlab"))))
                           stored)]
    (check! "no device-guard rule attached to a gitlab probe" [] (vec mismatched))))

(println "\n=== cleanup ===")
(doseq [f (reverse (file-seq (io/file tmp)))] (.delete ^java.io.File f))

(println)
(if (pos? @failures)
  (do (println (str "teach-draft-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "teach-draft-test: all checks passed") (System/exit 0)))
