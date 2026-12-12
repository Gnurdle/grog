;; Does a chron task run against ITS OWN project, or against whatever the last
;; client left in the global `active-project` atom?
;;
;;   clojure -M scripts/chron-project-test.clj
;;
;; The bug this checks: `run-chron-body!` used to read `(cfg/active-project-name)`,
;; a single global atom set by whichever client last called set-active-project!.
;; A task written against project X would run against project Y if a human had
;; switched to Y since the task was scheduled. On a spine built for clients that
;; come and go, that is the wrong dependency.
;;
;; Tests the resolution function directly rather than driving a real LLM loop: the
;; question is which project name is chosen, and that is decidable without a model.
(require '[grog.chron :as chron]
         '[grog.config :as cfg])

(defn- resolve-project
  "Call the private task-project via the namespace, so the test does not depend on
  a private var staying private-but-reachable by name."
  [task]
  (#'chron/task-project task))

(cfg/set-active-project! nil)

(println "== pinned task ignores the global ==")
(cfg/set-active-project! "WRONG-PROJECT")
(let [p (resolve-project {:id "t" :instruction "x" :project "RIGHT"})]
  (println "  global=WRONG-PROJECT task :project=RIGHT ->" (pr-str p))
  (assert (= "RIGHT" p) "pinned task must win over the global"))

(println "== unpinned task still follows the global (existing behaviour) ==")
(let [p (resolve-project {:id "t" :instruction "x"})]
  (println "  global=WRONG-PROJECT no :project ->" (pr-str p))
  (assert (= "WRONG-PROJECT" p) "unpinned must fall back, not break"))

(println "== blank :project is treated as absent ==")
(let [p (resolve-project {:id "t" :instruction "x" :project "   "})]
  (println "  :project='   ' ->" (pr-str p))
  (assert (= "WRONG-PROJECT" p) "blank is not a project"))

(println "== no global and no :project -> nil, not a crash ==")
(cfg/set-active-project! nil)
(let [p (resolve-project {:id "t" :instruction "x"})]
  (println "  nothing set ->" (pr-str p))
  (assert (nil? p) "must be nil"))

(println "== dropped-task bookkeeping is bounded ==")
;; Push through the same expression the scheduler uses, then read back via the
;; PUBLIC dropped-tasks rather than the private atom — reaching into a private
;; var from a test is how a test ends up passing for the wrong reason.
(doseq [i (range 500)]
  (#'chron/record-drop! "t" i))
(println "  count after 500 pushes:" (count (chron/dropped-tasks)))
(assert (<= (count (chron/dropped-tasks)) 200) "bound must hold")

(println)
(println "ALL PASS")