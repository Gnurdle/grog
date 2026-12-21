#!/usr/bin/env bb
;; SUBAGENTS — visible, bounded, and stoppable.
;;
;;   GROG_MCP_ENABLED=0 clojure -M scripts/subagent-test.clj
;;
;; Why this test exists. A grog session blocked inside `spawn_agent` showed
;; "running" in the window with NO output at all: the child had no event fan-out
;; (the parent only gets its final answer), so its progress was invisible; it had
;; no step cap of its own (the parent is uncapped by default), so a stuck model
;; could loop reading files for 39+ steps; and it did not receive the parent's
;; `:cancel` atom, so Stop could not interrupt it. This script drives the real
;; client adapter with a stubbed transport and pins all three fixes:
;;
;;   1. start / progress / finish lines reach the parent transcript;
;;   2. the child stops at its own bounded step count and reports `max-steps`;
;;   3. `client/stop!` while the child is in flight reaches the child's transport
;;      and ends both turns as `:cancelled`.
(require '[clojure.string :as str]
         '[grog.agent.transport :as transport]
         '[grog.client :as client]
         '[grog.client.loop :as cloop]
         '[grog.models :as models])

(def failures (atom 0))
(defn- check!
  ([label ok?] (check! label ok? nil))
  ([label ok? detail]
   (println (str (if ok? "  PASS  " "  FAIL  ") label (when detail (str "  — " detail))))
   (when-not ok? (swap! failures inc))))

;; Keep this test offline: the session's normal `send-fn` asks the endpoint for
;; its context window; a fixture transport has no endpoint to ask. A known budget
;; also gives the child a `:context` segment per request, so the parent's progress
;; line can be asserted.
(alter-var-root #'models/context-budget-for (fn [_] (fn [& _] 100000)))

(def !events (atom []))
(def !requests (atom []))
(def !child-cancel-requests (atom 0))
(def !child-saw-cancel (atom false))

(defn- latest-user-content
  "The newest REAL user message — not a synthetic live-context note."
  [messages]
  (->> messages
       (filter #(and (= "user" (:role %))
                     (string? (:content %))
                     (not (str/starts-with? (:content %) "[LIVE CONTEXT NOTE"))))
       last
       :content))

(defn- tool-call-res [id name args]
  {:text "" :reasoning nil
   :tool-calls [{:id id :name name :arguments args}]
   :malformed nil :finish-reason "tool_calls"
   :frames 1 :elapsed-ms 1 :first-frame-ms nil :usage nil})

(defn- text-res [text]
  {:text text :reasoning nil
   :tool-calls nil :malformed nil
   :finish-reason "stop"
   :frames 1 :elapsed-ms 1 :first-frame-ms nil :usage nil})

(defn- spawn-request? [messages id]
  (some #(and (= "tool" (:role %)) (= id (:tool_call_id %))) messages))

(defn- install-stub! []
  (alter-var-root #'transport/stream-chat!
    (fn [_]
      (fn [{:keys [messages cancel on-delta]}]
        (let [user (latest-user-content messages)]
          (swap! !requests conj {:user user})
          (cond
            (= user "child cancel task")
            (do
              (swap! !child-cancel-requests inc)
              ;; This stub IS the transport: it waits for the cancel flag the
              ;; child loop was given. If `spawn_agent` forgot to pass the parent's
              ;; atom, this never fires (and the deadline below lets the test fail
              ;; instead of hanging forever).
              (let [deadline (+ (System/currentTimeMillis) 3000)]
                (loop []
                  (when (and cancel (not @cancel)
                             (< (System/currentTimeMillis) deadline))
                    (Thread/sleep 10)
                    (recur))))
              (if (and cancel @cancel)
                (do (reset! !child-saw-cancel true)
                    (assoc (text-res "") :finish-reason "cancelled" :cancelled? true))
                (tool-call-res "child-cancel-call" "list_dir" {:path "."})))

            (= user "child bounded task")
            (tool-call-res "child-call" "list_dir" {:path "."})

            (and (= user "please review") (spawn-request? messages "spawn-1"))
            (do (when on-delta (on-delta "parent final answer"))
                (text-res "parent final answer"))

            (and (= user "please cancel") (spawn-request? messages "spawn-2"))
            (do (when on-delta (on-delta "parent cancelled answer"))
                (text-res "parent cancelled answer"))

            (= user "please review")
            (tool-call-res "spawn-1" "spawn_agent" {:prompt "child bounded task"})

            (= user "please cancel")
            (tool-call-res "spawn-2" "spawn_agent" {:prompt "child cancel task"})

            :else
            (text-res "unexpected fixture request")))))))

(defn- wait-until! [pred timeout-ms]
  (loop [n 0]
    (if (pred)
      true
      (when (< n (/ timeout-ms 50))
        (Thread/sleep 50)
        (recur (inc n))))))

(defn- lines []
  (->> @!events
       (filter #(= :line (:type %)))
       (mapv :text)))

(defn- has-line? [re]
  (boolean (some #(re-find re %) (lines))))

(install-stub!)
(cloop/install!)

(let [project (str "subagent-test-" (System/currentTimeMillis))
      opened (client/open! {:project project})
      id (:id opened)]
  (client/subscribe! id (fn [e] (swap! !events conj e)))

  ;; --- 1. bounded child, visible progress -----------------------------------
  (println "=== 1. a subagent reports progress and stops at its step cap ===")
  (client/prompt! id "please review")
  (check! "the parent turn completed"
          (wait-until! #(some (fn [e]
                               (and (= :content (:type e))
                                    (= "parent final answer"
                                       (get-in e [:content :text]))))
                             @!events)
                       120000)
          (str "events=" (count @!events)))
  (wait-until! #(false? (:running? (client/session id))) 5000)

  (let [cap (long (#'cloop/subagent-max-steps))
        child-requests (count (filter #(= "child bounded task" (:user %)) @!requests))]
    (check! "the parent transcript says the subagent STARTED"
            true (has-line? #"\[subagent\] started — child bounded task"))
    (check! "…shows a per-step context progress line"
            true (has-line? #"\[subagent\] step 1 — prompt ~\d+ / 100000 tokens"))
    (check! "…shows at least one child tool-progress line"
            true (has-line? #"\[subagent\] tool: list_dir"))
    (check! "…and says how it finished"
            true (has-line? (re-pattern (str "\\[subagent\\] finished — max-steps, "
                                              cap " step\\(s\\)"))))
    (check! "the child request count is the bounded cap"
            cap child-requests)
    (check! "…and the child's repeated loop really ended (not unbounded)"
            true (<= child-requests cap))
    (println (str "     cap=" cap " child-requests=" child-requests)))

  ;; --- 2. Stop must reach the child -----------------------------------------
  (println "\n=== 2. Stop reaches an in-flight subagent ===")
  (reset! !events [])
  (reset! !child-cancel-requests 0)
  (reset! !child-saw-cancel false)
  (client/prompt! id "please cancel")
  (check! "the child request reached the stubbed transport"
          (wait-until! #(pos? @!child-cancel-requests) 30000)
          (str "child-cancel-requests=" @!child-cancel-requests))
  (client/stop! id)
  (check! "the child transport saw the parent's cancel flag"
          (wait-until! #(true? @!child-saw-cancel) 10000)
          (str "saw-cancel=" @!child-saw-cancel))
  (check! "the parent reports the subagent finished as cancelled"
          (wait-until! #(has-line? #"\[subagent\] finished — cancelled,\s*\d+\s+step\(s\) \(stopped by you\)")
                       10000)
          (pr-str (lines)))
  (check! "the parent turn itself finishes cancelled, not hung"
          (wait-until! #(has-line? #"\[grog\] stopped by you after") 10000)
          (pr-str (lines)))
  (client/close! id))

(println)
(if (zero? @failures)
  (do (println "subagent-test: all checks passed")
      ;; The session worker is a blocking `.take` thread (non-daemon) by design;
      ;; exit explicitly once every check has been reported.
      (System/exit 0))
  (do (println (str "subagent-test: FAILED — " @failures " check(s)"))
      (System/exit 1)))
