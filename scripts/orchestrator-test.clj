#!/usr/bin/env bb
;; THE ORCHESTRATOR — routing, with no spines, no sockets and no Slack.
;;
;;   clojure -M scripts/orchestrator-test.clj
;;
;; `grog.orchestrator/make` takes its collaborators as FUNCTIONS, so the whole
;; routing policy can be exercised against a fake bank. What matters here is not
;; "does a message get delivered" but the three decisions that are expensive to
;; get wrong once real conversations are involved:
;;
;;   1. STICKINESS — a thread maps to ONE session for its whole life. Splitting a
;;      conversation across two message lists is how a model forgets what it was
;;      told two messages ago, and no amount of retrying fixes it.
;;   2. SPREAD — new threads go to the least-loaded HEALTHY spine, deterministically
;;      (two orchestrators looking at one registry must agree without a lock).
;;   3. DEGRADATION — a dead spine is not chosen, a dead spine's thread is
;;      re-homed with a NOTICE rather than silently restarting the conversation,
;;      and a label hint that matches nothing is ignored rather than failing.
;;
;; Plus the relay half: a `:needs-input` event must reach the surface (a surface
;; that drops it hangs the turn until the question times out), and an answer must
;; go back to the spine that ASKED.
(require '[grog.orchestrator :as orch])

(def failures (atom 0))
(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

;; --- a fake bank ------------------------------------------------------------

(def ^:private !entries (atom []))
(def ^:private !emitted (atom []))
(def ^:private !opened (atom []))
(def ^:private !prompted (atom []))

(defn- fake-spine
  "A spine CLIENT. `connect` receives the registration ENTRY, so the recorded
  name comes off `:name` — a fake that assumed a bare string is exactly the bug
  `open!`'s signature had."
  [entry]
  (let [nm (:name entry)]
    {:prompt! (fn [id text contexts] (swap! !prompted conj [nm id text]))
     :answer-question! (fn [qid result] (swap! !prompted conj [nm :answer qid result]))
     :answer! (fn [id aid decision] (swap! !prompted conj [nm :approval aid decision]))}))

(defn- orch-instance []
  (orch/make {:entries (fn [] @!entries)
              :counts (fn [] {})
              :connect fake-spine
              :emit (fn [m] (swap! !emitted conj m))
              ;; `open!` takes the ENTRY (which spine) and returns the id — see
              ;; the `make` docstring.
              :open! (fn [entry project]
                       (let [nm (:name entry)
                             id (str nm "/s" (inc (count @!opened)))]
                         (swap! !opened conj [nm project id])
                         id))}))

(defn- reset!* []
  (reset! !entries [{:name "a" :alive? true} {:name "b" :alive? true}])
  (reset! !emitted [])
  (reset! !opened [])
  (reset! !prompted []))

(println "\n=== 1. a new thread gets a session on a healthy spine ===")
(reset!*)
(def o (orch-instance))
(def r1 ((:route! o) (orch/request {:surface :slack :thread "t1" :text "hello"
                                    :reply-to {:channel "C1"}})))
(check! "the request was accepted" true (:ok r1))
(check! "it went to a spine" true (contains? #{"a" "b"} (:spine r1)))
(check! "a session was opened on that spine" (:spine r1) (first (last @!opened)))
(check! "the text was prompted into THAT session" (:session r1)
        (nth (last @!prompted) 1))

(println "\n=== 2. the thread is STICKY ===")
(def r2 ((:route! o) (orch/request {:surface :slack :thread "t1" :text "and again"
                                    :reply-to {:channel "C1"}})))
(check! "the SECOND message reuses the same session" [(:spine r1) (:session r1)]
        [(:spine r2) (:session r2)])
(check! "…and is marked as reused" true (:reused? r2))
(check! "no second session was opened" 1 (count @!opened))
(check! "the second message reached the same spine" (:spine r1)
        (first (last @!prompted)))

(println "\n=== 3. a different thread spreads to the same/another spine, but a DIFFERENT session ===")
(def r3 ((:route! o) (orch/request {:surface :web :thread "t2" :text "unrelated"})))
(check! "it is a different session" false (= (:session r1) (:session r3)))
(check! "two sessions are open now" 2 (count @!opened))
(check! "and each thread knows its own assignment"
        [[(:spine r1) (:session r1)] [(:spine r3) (:session r3)]]
        (mapv (fn [t] ((juxt :spine :session) ((:thread-info o) t))) ["t1" "t2"]))

(println "\n=== 4. least-loaded, deterministically ===")
(check! "with equal load the choice is stable and deterministic"
        (:name (orch/choose [{:name "b" :alive? true} {:name "a" :alive? true}] {}))
        (:name (orch/choose [{:name "a" :alive? true} {:name "b" :alive? true}] {})))
(check! "a busier spine loses to a quieter one" "b"
        (:name (orch/choose [{:name "a" :alive? true} {:name "b" :alive? true}]
                            {"a" 5 "b" 1})))
(check! "a DEAD spine is never chosen, however empty"
        "b" (:name (orch/choose [{:name "a" :alive? false} {:name "b" :alive? true}]
                                 {"a" 0 "b" 9})))
(check! "a spine at capacity is skipped" "b"
        (:name (orch/choose [{:name "a" :alive? true :max-sessions 2}
                             {:name "b" :alive? true}] {"a" 2 "b" 0})))
(check! "a label hint narrows the candidates" "git"
        (:name (orch/choose [{:name "plain" :alive? true}
                             {:name "git" :alive? true :labels ["gitlab"]}]
                            {} "gitlab")))
(check! "a label hint that matches nothing is IGNORED, not fatal"
        true (some? (orch/choose [{:name "plain" :alive? true}] {} "nobody-has-this")))
(check! "no healthy spine at all means no choice" nil
        (orch/choose [{:name "a" :alive? false}] {}))

(println "\n=== 5. degradation: the spine holding a thread died ===")
(reset!*)
(def o2 (orch-instance))
(def a1 ((:route! o2) (orch/request {:surface :slack :thread "t9" :text "first"})))
;; its spine dies; a NEW one appears
(reset! !entries [{:name "a" :alive? false} {:name "c" :alive? true}])
(reset! !emitted [])
(def a2 ((:route! o2) (orch/request {:surface :slack :thread "t9" :text "are you there"})))
(check! "the request still succeeds (on another spine)" true (:ok a2))
(check! "…on the healthy one" "c" (:spine a2))
(check! "…as a NEW session (the old context is not on that spine)" false
        (= (:session a1) (:session a2)))
(check! "and the user is TOLD, rather than silently losing the context" true
        (boolean (some #(re-find #"not reachable" (str (:text %))) @!emitted)))

(println "\n=== 6. the relay: needs-input must reach the surface ===")
(reset!*)
(def o3 (orch-instance))
(def b1 ((:route! o3) (orch/request {:surface :slack :thread "t4" :text "do a thing"
                                     :reply-to {:channel "C4"}})))
(reset! !emitted [])
((:on-event o3) (:spine b1) (:session b1)
 {:type :question :prompt "which branch?" :options ["main" "dev"]})
(def q (last @!emitted))
(check! "a question is emitted to the surface" :question (:kind q))
(check! "…addressed to the reply-to the request carried" {:channel "C4"} (:reply-to q))
(check! "…carrying the options a surface needs to render buttons" ["main" "dev"] (:options q))
(check! "…and the thread, so the surface can correlate it" "t4" (:thread q))

;; and the answer goes back to the spine that ASKED, not to some other one
(reset! !prompted [])
((:answer-question! o3) {:spine (:spine b1) :session (:session b1)
                         :question-id "q-1" :result {:answer "main"}})
(check! "the answer is relayed to the ASKING spine" [(:spine b1) :answer "q-1" {:answer "main"}]
        (last @!prompted))

(println "\n=== 7. the relay: done, and nothing else, ends a turn ===")
(reset! !emitted [])
((:on-event o3) (:spine b1) (:session b1) {:type :status :value "streaming"})
(check! "a mid-turn status is not a done" [] @!emitted)
((:on-event o3) (:spine b1) (:session b1) {:type :status :value "idle"})
(check! "status idle emits exactly one :done" [:done] (mapv :kind @!emitted))

(println "\n=== 8. an answer to a DEAD spine is refused, not swallowed ===")
(def dead (orch/make {:entries (fn [] [{:name "gone" :alive? false}])
                      :connect fake-spine
                      :emit (fn [_] nil)
                      :open! (fn [_ _] "x")}))
(check! "it reports failure rather than pretending" false
        (:ok ((:answer-question! dead) {:spine "gone" :session "s" :question-id "q" :result {}})))

(println "\n=== 9. an empty request is refused ===")
(check! "blank text makes no request at all" nil
        (orch/request {:surface :slack :thread "t" :text "   "}))

(println)
(if (pos? @failures)
  (do (println (str "orchestrator-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "orchestrator-test: all checks passed") (System/exit 0)))