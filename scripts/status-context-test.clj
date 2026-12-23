#!/usr/bin/env bb
;; CONTEXT PRESSURE: the request about to be sent (the fill) and the request
;; before it (the tick on the same track).
;;
;;   GROG_MCP_ENABLED=0 clojure -M scripts/status-context-test.clj
;;
;; The renderer has checks for the bar and its tick, but those feed it
;; precomputed usage patches. That leaves the client adapter out of the proof,
;; and the client adapter is where a turn-start baseline can be frozen (or a patch
;; can replace a token/cost meter instead of merging with it). This script drives
;; the real client loop through a stubbed transport and a real tool call, so the
;; two reports come from two steps of ONE turn:
;;
;;   step 1 -> :context L/4000, no earlier request => baseline 0
;;   step 2 -> :context M/4000, previous request was L => baseline L
;;
;; It also checks that a context-only patch keeps the token and cost totals, and
;; that /clear resets all three context fields (rather than leaving a stale bar on
;; the status bar).
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.agent.transport :as transport]
         '[grog.client :as client]
         '[grog.client.loop :as loop]
         '[grog.models :as models]
         '[grog.platform :as platform]
         '[grog.projects :as projects])

(def failures (atom 0))
(defn- check!
  "A single assertion helper. `detail` is always the observed value; when a
  check also supplies a predicate, `check-same!` below reports both sides."
  ([label ok?] (check! label ok? nil))
  ([label ok? detail]
   (println (str (if ok? "  PASS  " "  FAIL  ") label
                 (when detail (str "  — " detail))))
   (when-not ok? (swap! failures inc))))

(defn- check-same! [label expected actual]
  (check! label (= expected actual) (pr-str actual)))

;; A throwaway project home and config home keep the test from opening a session
;; in the user's real project list, writing its session record or touching the
;; active-project pointer. Both are resolved through the hooks the rest of grog
;; uses, so an `alter-var-root` is the isolation boundary.
(def ^:private sandbox
  (doto (io/file (System/getProperty "java.io.tmpdir")
                 (str "grog-status-context-" (System/currentTimeMillis)))
    (.mkdirs)))

(doto sandbox
  (-> (io/file "config") .mkdirs)
  (-> (io/file "projects") .mkdirs))

(alter-var-root #'platform/config-home-dir (fn [_] (fn [] (io/file sandbox "config"))))
(alter-var-root #'projects/projects-home (fn [_] (fn [] (io/file sandbox "projects"))))

;; A known context window makes the loop emit a :context segment before every
;; request, exactly as it does for a model whose window grog has learned.
(alter-var-root #'models/context-budget-for (fn [_] (fn [& _] 4000)))

(def !step (atom 0))

(defn- text-res [text usage]
  {:text text :reasoning nil :tool-calls nil :malformed nil
   :usage usage :finish-reason "stop" :frames 1 :elapsed-ms 1 :first-frame-ms nil})

(defn- tool-res [id name args usage]
  {:text "" :reasoning nil
   :tool-calls [{:id id :name name :arguments args}]
   :malformed nil :finish-reason "tool_calls"
   :usage usage :frames 1 :elapsed-ms 1 :first-frame-ms nil})

;; Point the transport at a deterministic two-step turn instead of the network.
;; The first response asks for a real, harmless list_dir; the second answers.
;; Usage rides each step so the client's own usage fold is exercised too.
(alter-var-root #'transport/stream-chat!
                (fn [_]
                  (fn [_opts]
                    (let [n (swap! !step inc)]
                      (if (= 1 n)
                        (tool-res "ctx-call" "list_dir" {:path "."}
                                  {:prompt_tokens 800 :completion_tokens 50
                                   :total_tokens 850 :cost 0.001})
                        (text-res "done"
                                  {:prompt_tokens 1800 :completion_tokens 100
                                   :total_tokens 1900 :cost 0.001}))))))

(loop/install!)

(let [opened (client/open! {:project "status-context-test"})
      id (:id opened)
      !events (atom [])]
  (client/subscribe! id (fn [e] (swap! !events conj e)))
  (client/prompt! id "two steps with context pressure")
  (loop [n 0]
    (when (and (< n 800)
               (not (some #(and (= :line (:type %))
                                (str/includes? (str (:text %)) "context cleared"))
                          @!events)))
      (Thread/sleep 50)
      (recur (inc n))))

  (let [contexts (filterv #(and (= :content (:type %))
                                (= "usage" (get-in % [:content :type]))
                                (contains? (:content %) :contextLimit))
                          @!events)
        patches (mapv :content contexts)
        c1 (first patches)
        c2 (second patches)]
    (check-same! "two requests in one turn emitted two context reports"
                 2 (count contexts))
    (check! "the FIRST report has no baseline (no earlier request)"
            (= 0 (long (or (:contextBaselineTokens c1) 0)))
            (pr-str c1))
    (check! "the SECOND report uses the FIRST request as its baseline"
            (= (long (:contextTokens c1))
               (long (or (:contextBaselineTokens c2) 0)))
            (pr-str [c1 c2]))
    (check! "the two current bars are not the same frozen value"
            (not= (long (:contextTokens c1)) (long (:contextTokens c2)))
            (pr-str [(long (:contextTokens c1)) (long (:contextTokens c2))]))
    (check-same! "a context-only patch does not erase the measured token total"
                 2750 (long (or (:session-tokens (get-in (client/session id) [:usage])) 0))))

  ;; /clear resets the status-bar context too. A stale bar and tick after a
  ;; clear would describe the conversation that is no longer sent.
  (client/prompt! id "/clear\n")
  (loop [n 0]
    (when (and (< n 200)
               (not (some #(and (= :content (:type %))
                                (= "usage" (get-in % [:content :type]))
                                (= 0 (long (or (get-in % [:content :contextTokens]) -1))))
                          @!events)))
      (Thread/sleep 50)
      (recur (inc n))))
  (let [cleared (last (filter #(and (= :content (:type %))
                                   (= "usage" (get-in % [:content :type])))
                             @!events))]
    (check! "/clear publishes a zeroed context patch"
            (let [c (:content cleared)]
              (and (= 0 (long (or (:contextTokens c) 0)))
                   (= 0 (long (or (:contextLimit c) 0)))
                   (= 0 (long (or (:contextBaselineTokens c) 0)))))
            (pr-str (:content cleared))))

  (client/close! id))

(println)
(if (zero? @failures)
  (do (println "status-context-test: all checks passed")
      (System/exit 0))
  (do (println (str "status-context-test: " @failures " check(s) FAILED"))
      (System/exit 1)))
(shutdown-agents)
