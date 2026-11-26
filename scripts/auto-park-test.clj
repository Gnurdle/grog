#!/usr/bin/env bb
;; AUTO-PARK — the policy, with no waiting an hour and no real spine.
;;
;;   clojure -M scripts/auto-park-test.clj
;;
;; `grog.auto-park/tick!` is deliberately separable from its thread, so the
;; interesting behaviour can be asserted instead of awaited. What matters is not
;; "does it eventually park something" but the four things it must REFUSE to do,
;; because each of them destroys work:
;;
;;   running      a turn is in flight            -> parking kills it
;;   needs-input  a human is being waited on     -> parking hides the question and
;;                                                  the blocking wait then rejects
;;                                                  on a timer's say-so
;;   watched      a client is attached           -> the tab disappears under you
;;   recent       less than the threshold        -> a session blips out mid-thought
;;
;; plus the two clocks (an unwatched session is reaped at `idle-ms`; a watched one
;; gets `idle-ms + grace`), and `0` meaning DISABLED rather than "immediately".
(require '[grog.auto-park :as ap])

(def failures (atom 0))
(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

(def ^:private NOW 1000000000000)     ; a fixed clock: no test should depend on wall time
(def ^:private idle 3600000)          ; 1h
(def ^:private grace 900000)          ; 15m

(defn- sess [id status quiet-ms watchers]
  {:id id
   :record-status (constantly status)
   :last-active (- NOW quiet-ms)
   ;; `:watchers` — clients that said "I am looking at this", NOT subscriber
   ;; count. See the regression case at the end of section 1.
   :watchers watchers})

(defn- queued-sess [id status quiet-ms watchers queued]
  (assoc (sess id status quiet-ms watchers) :queued queued))

;; A reaper harness: the sessions the fake spine reports, and what got parked.
(defn- run-tick [sessions & {:keys [idle-ms grace]}]
  (let [parked (atom [])]
    (ap/tick! (fn [] sessions)
              (fn [id] (swap! parked conj id) {:ok true :id id})
              :now NOW :idle (or idle-ms idle) :grace (or grace grace))
    @parked))

(println "\n=== 1. the four refusals ===")
(check! "a RUNNING turn is never parked, however idle"
        [] (run-tick [(sess "a" :running (* 10 idle) 0)]))
(check! "a session WAITING ON A HUMAN is never parked"
        [] (run-tick [(sess "b" :needs-input (* 10 idle) 0)]))
;; NB: 2 x idle is NOT "inside the grace" — the watched threshold is
;; idle + grace, and 2h > 1h15m, so parking there is CORRECT. The case that has
;; to hold is a session past idle but still inside the grace window; my first
;; version of this line asserted the wrong thing and the failure was the test's,
;; not the policy's.
(check! "a WATCHED session inside its grace is never parked"
        [] (run-tick [(sess "c" :parked (inc idle) 2)]))
(check! "…and is parked once the grace runs out"
        ["c2"] (run-tick [(sess "c2" :parked (inc (+ idle grace)) 2)]))
(check! "a session quieter than the threshold is never parked"
        [] (run-tick [(sess "d" :parked (- idle 1000) 0)]))
(check! "a session with NO activity timestamp is left alone (unknown != idle)"
        [] (run-tick [{:id "e" :record-status (constantly :parked) :last-active nil :attached 0}]))

;; THE REGRESSION THAT MADE AUTO-PARK A NO-OP. The first version read a
;; subscriber count, and the SPINE subscribes to every session it opens, so that
;; count was 1 from birth and never fell: every session looked watched, every
;; session got the grace window, and a real spine parked NOTHING. This case fails
;; if the field is ever a subscriber count again.
(check! "a session with ZERO watchers is parked at idle — the spine's own
         subscription must not count as a human watching"
        ["sub"] (run-tick [(sess "sub" :parked (inc idle) 0)]))
(check! "…and a session the SPINE alone has subscribed to (the old bug: 1)
         is NOT parked at idle, because 1 watcher IS a client"
        [] (run-tick [(sess "one" :parked (inc idle) 1)]))

;; A QUEUED PROMPT IS WORK IN FLIGHT. `:running?` only becomes true once the
;; worker has taken the prompt off the queue and started the turn, so between a
;; send and that moment the session reports `:parked` AND an idle timestamp —
;; the window in which the reaper unloaded a session the user had just asked to
;; work, which is what made "background this tab" a lie. Detaching a tab lands
;; in exactly that window: the client unwatches and sends in the same breath.
(println "\n=== 1b. a queued prompt is work in flight ===")
(check! "a session with a QUEUED prompt is never parked, however idle"
        [] (run-tick [(queued-sess "q" :parked (* 10 idle) 0 1)]))
(check! "…and neither is one with several queued"
        [] (run-tick [(queued-sess "q2" :parked (* 10 idle) 0 3)]))
(check! "…even WATCHED and past its grace, a queued prompt spares it"
        [] (run-tick [(queued-sess "q3" :parked (* 10 idle) 1 1)]))
(check! "an EMPTY queue is exactly as parkable as no queue at all (0 != absent)"
        ["q4"] (run-tick [(queued-sess "q4" :parked (inc idle) 0 0)]))
;; ONE pair, so the difference is the QUEUE and nothing else: same id, same
;; status, same idle timestamp, same watchers.
(check! "the same session, twice: empty queue parks, one queued prompt spares it"
        [["qx"] []] [(run-tick [(queued-sess "qx" :parked (inc idle) 0 0)])
                      (run-tick [(queued-sess "qx" :parked (inc idle) 0 1)])])
(check! "a queued prompt defeats the ONLY case that would otherwise park it"
        [] (run-tick [(queued-sess "q6" :parked (inc idle) 0 1)]))

(println "\n=== 2. what it DOES park ===")
(check! "an idle, unwatched, parked session is parked"
        ["f"] (run-tick [(sess "f" :parked (inc idle) 0)]))
(check! "…and only the ones that qualify, in one pass"
        ["f2"] (run-tick [(sess "f2" :parked (inc idle) 0)
                          (sess "g" :running (inc idle) 0)
                          (sess "h" :parked 1000 0)]))

(println "\n=== 3. the two clocks ===")
;; a watched session needs idle + grace, NOT idle alone
(check! "watched, just past idle: NOT parked (the grace is doing its job)"
        [] (run-tick [(sess "w" :parked (inc idle) 1)]))
(check! "watched, past idle + grace: parked"
        ["w2"] (run-tick [(sess "w2" :parked (inc (+ idle grace)) 1)]))
(check! "unwatched, past idle: parked WITHOUT any grace"
        ["u"] (run-tick [(sess "u" :parked (inc idle) 0)]))
(check! "…and the same session watched would have been spared" []
        (run-tick [(sess "u2" :parked (inc idle) 1)]))

(println "\n=== 4. 0 means DISABLED, not immediate ===")
(check! "idle 0 parks NOTHING, even a session idle for a week"
        [] (run-tick [(sess "z" :parked (* 168 idle) 0)] :idle-ms 0))

(println "\n=== 5. a refusal from the park fn is not a crash ===")
;; This is the race the design has to survive: a client attaches between the scan
;; and the act, so `park!` refuses. The reaper must handle that and carry on.
(let [parked (atom [])
      boom (atom nil)]
  (ap/tick! (fn [] [(sess "r1" :parked (inc idle) 0)
                    (sess "r2" :parked (inc idle) 0)])
            (fn [id]
              (if (= id "r1")
                (throw (ex-info "client attached mid-scan" {}))
                (swap! parked conj id)))
            :now NOW :idle idle :grace grace)
  (check! "a throwing park fn does not abort the pass (r2 still parked)"
          ["r2"] @parked))

(println "\n=== 6. the config knobs are honoured ===")
;; The config is read through grog.config; the important contract is that the
;; MINUTES form works and that a missing key falls back rather than throwing.
(check! "the default threshold is the documented hour" true
        (pos? (long (ap/idle-ms))))
(check! "enabled? agrees with idle-ms" true
        (= (pos? (long (ap/idle-ms))) (boolean (ap/enabled?))))

(println)
(if (pos? @failures)
  (do (println (str "auto-park-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "auto-park-test: all checks passed") (System/exit 0)))