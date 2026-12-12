(require 'grog.agent.tools)

;; The chron tool: agent half of scheduling, durable + per-project.
;; Run with `clojure -M -i scripts/chron-tool-smoke.clj`.

(def b (grog.agent.tools/session-tools {}))
(def names (set (map :name (:tools b))))
(def h (:handlers b))
(def chron (get h "chron"))

(println "1. in schemas:" (contains? names "chron"))
(println "2. handler present:" (contains? h "chron"))

;; The gate: no `yes`, nothing is written. Durable state needs a human ask.
(def refused ((get h "chron") {:op "add" :id "smoke" :instruction "check" :every-minutes 30}))
(println "3. add refused without yes:" (:error? refused))

;; With the gate passed, the task is written and readable back.
(def added ((get h "chron") {:op "add" :id "smoke" :instruction "check" :every-minutes 30 :yes true}))
(println "4. added:" (string? (:text added)) (not (:error? added)))

;; An unpinned task warns and falls back — visible, not silent.
(def removed ((get h "chron") {:op "remove" :id "smoke"}))
(println "5. removed:" (not (:error? removed)))

(shutdown-agents)