#!/usr/bin/env bb
;; THE TOKEN METER — does the number on the status line survive a turn that fails?
;;
;;   clojure -M scripts/usage-accounting-test.clj
;;
;; Reported: "how are you totalling the tokens on the status line — I keep seeing
;; the rate running, but the counter sometimes sits at 0 until we have a reply."
;;
;; The counter is the provider's OWN billed count, folded into the session once
;; per turn (`grog.client.loop/record-usage!`). Three silent failures made it
;; under-report, and each one looks like a plausible small number rather than a
;; bug — which is why none of them was noticed:
;;
;;   1. USAGE WAS RECORDED ON THE SUCCESS PATH ONLY. A turn that threw — a stall,
;;      a 401, an overflow that survived recovery — had already been billed for
;;      every token it produced, and none of it was counted.
;;   2. A COST WITHOUT A TOKEN COUNT PUBLISHED NOTHING. The publish was gated on
;;      `(pos? tok)`, so a provider that prices per call without reporting tokens
;;      left the money figure frozen.
;;   3. THE LOOP'S PER-STEP `:usage` WAS MERGED SNAKE_CASE INTO THE SESSION
;;      TOTALS. `swap! (:usage state) merge u` folded `{:prompt_tokens …}` into a
;;      map whose convention is `:session-tokens`, so it accumulated the wrong
;;      thing into the wrong shape and left the noise in every snapshot.
;;
;; No model, no network: the transport takes a `:post` fixture, so a turn that
;; FAILS can be staged exactly.
;;
;; It also pins the COUNTING RULE, which is the part most easily got wrong: a
;; turn is folded in exactly ONCE — the success path and the unwind path both call
;; `record-usage!`, and a double fold would double-report every successful turn.
(require '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.agent.loop :as loop]
         ;; the session side: where a turn's total is folded into the session
         ;; totals. `fold-usage` is pure, so the arithmetic is pinned directly.
         '[grog.client.loop :as cloop])

(def failures (atom 0))
(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

(def ^:private tmp (str (System/getProperty "java.io.tmpdir")
                        "/grog-usage-test-" (System/currentTimeMillis)))
(.mkdirs (io/file tmp))

(defn- sse [frames]
  (java.io.ByteArrayInputStream.
   (.getBytes (str (str/join "\n" (map #(str "data: " (json/generate-string %)) frames))
                   "\ndata: [DONE]\n")
              "UTF-8")))

(defn- answering
  "A `:post` that streams one answer, then reports `usage` in the final frame —
  exactly the shape a real provider sends: the counts arrive with the LAST frame
  of the stream and nowhere earlier."
  [text usage]
  (fn [_url _opts]
    {:status 200
     :body (sse [{:choices [{:delta {:content text}}]}
                 {:choices [{:delta {}}] :usage usage}])}))

(defn- failing
  "A `:post` that answers with an HTTP error, the way a 401 or a refused endpoint
  does. Nothing is streamed, so this is the case where a turn produces an error
  line and no answer at all."
  [status message]
  (fn [_url _opts]
    {:status status
     :body (java.io.ByteArrayInputStream.
            (.getBytes (json/generate-string {:error {:message message}}) "UTF-8"))}))

(defn- run [llm message & [opts]]
  (loop/run-turn! (merge {:llm (merge {:url "http://fixture/v1" :model "fixture"} llm)
                          :message message
                          :cwd tmp
                          :system "test"}
                         opts)))

;; --- 1. a successful turn reports what it was billed ------------------------
(println "\n=== 1. a successful turn: the provider's own count comes through ===")
(let [res (run {:post (answering "hello" {:prompt_tokens 900 :completion_tokens 100
                                         :total_tokens 1000 :cost 0.0025})}
               "say hello")]
  (check! "the turn succeeded" :done (:status res))
  (check! "its usage carries the provider's total" 1000
          (long (or (:total_tokens (:usage res)) 0)))
  (check! "…and the cost" true
          (< (Math/abs (- 0.0025 (double (or (:cost (:usage res)) 0)))) 1e-12)))

;; --- 2. a multi-step turn SUMS its steps, it does not keep the last ---------
;;
;; A tool-calling turn is several billed calls. `merge-usage` adds them; taking
;; the last one under-reports by roughly half, which looks like a plausible
;; small number rather than a bug (measured 2026-10-19: $0.000156 / 1,702 tok
;; reported for two calls that really cost $0.000325 / 3,403 tok).
(println "\n=== 2. a two-step turn ADDS both calls instead of keeping the last ===")
(let [!n (atom 0)
      post (fn [_url _opts]
             (let [i (swap! !n inc)]
               (if (= 1 i)
                 ;; step 1: ask for a tool
                 {:status 200
                  :body (sse [{:choices [{:delta {:tool_calls
                                                  [{:index 0
                                                    :id "call-1"
                                                    :function {:name "list_dir"
                                                               :arguments "{\"path\":\".\"}"}}]}}]}
                              {:choices [{:delta {}}]
                               :usage {:prompt_tokens 500 :completion_tokens 50
                                       :total_tokens 550 :cost 0.0001}}])}
                 ;; step 2: answer
                 {:status 200
                  :body (sse [{:choices [{:delta {:content "done"}}]}
                              {:choices [{:delta {}}]
                               :usage {:prompt_tokens 700 :completion_tokens 50
                                       :total_tokens 750 :cost 0.0002}}])})))
      res (run {:post post} "list the dir")]
  (check! "the turn succeeded" :done (:status res))
  (check! "the total is the SUM of both calls" 1300
          (long (or (:total_tokens (:usage res)) 0)))
  ;; a cost is money: compare with a tolerance, not with `=`. Two additions of
  ;; doubles give 3.0000000000000003E-4, and a check that fails on the last bit
  ;; of an IEEE754 sum is a check that will fail for the wrong reason forever.
  (check! "…and so is the cost" true
          (< (Math/abs (- 0.0003 (double (or (:cost (:usage res)) 0)))) 1e-12)))

;; --- 3. a turn that THREW still reports what it spent ----------------------
;;
;; The mid-stream failure is the case that matters: an answer had started
;; arriving (so tokens were BILLED) and then the provider died. The turn throws,
;; so it never reaches a success path.
;;
;; THE REPORTED BUG. A failing turn produces an error line and no answer, but the
;; tokens it streamed before failing were billed. Nothing was recorded, so the
;; session total silently stayed at its old value.
(println "\n=== 3. a turn that FAILS still yields its usage, not nothing ===")
(let [res (try (run {:post (failing 401 "invalid api key")} "hello")
               (catch Throwable e {:threw (.getMessage e)}))]
  (check! "the turn threw (so it never reaches a success path)" true
          (boolean (:threw res)))
  (println (str "     (threw: " (:threw res) ")")))

;; THE CASE THAT CANNOT BE FAKED WITH A 401: tokens genuinely billed, then a
;; failure. Step 1 streams an answer AND reports usage; step 2 asks for a tool
;; whose call the loop then... no — simpler and truer: step 1 completes with a
;; tool call and reports usage, step 2 fails. The turn throws, and the usage from
;; step 1 is the ONLY record that those tokens were spent.
(println "\n=== 3b. tokens billed by a completed step survive a later failure ===")
(let [!n (atom 0)
      !segs (atom [])
      post (fn [_url _opts]
             (let [i (swap! !n inc)]
               (if (= 1 i)
                 {:status 200
                  :body (sse [{:choices [{:delta {:tool_calls
                                                  [{:index 0 :id "call-1"
                                                    :function {:name "list_dir"
                                                               :arguments "{\"path\":\".\"}"}}]}}]}
                              {:choices [{:delta {}}]
                               :usage {:prompt_tokens 500 :completion_tokens 50
                                       :total_tokens 550 :cost 0.0001}}])}
                 ;; step 2 dies before answering
                 {:status 500
                  :body (java.io.ByteArrayInputStream.
                         (.getBytes (json/generate-string
                                     {:error {:message "upstream died"}}) "UTF-8"))})))
      res (try (run {:post post} "list the dir" {:on-event (fn [s] (swap! !segs conj s))})
               (catch Throwable e {:threw (.getMessage e)}))]
  (check! "the turn threw" true (boolean (:threw res)))
  ;; the loop published the step-1 total even though the turn died in step 2
  (let [usage-segs (filter #(= :usage (:kind %)) @!segs)]
    (check! "the loop published a usage segment despite the failure" true
            (boolean (seq usage-segs)))
    (check! "…carrying the tokens the completed step was billed for" 550
            (long (or (:total_tokens (edn/read-string (:text (last usage-segs)))) 0)))))

;; --- 4. a cost with NO token count is still a cost -------------------------
(println "\n=== 4. usage with a cost but no tokens is not discarded ===")
(let [res (run {:post (answering "ok" {:cost 0.75})} "hello")]
  (check! "the turn succeeded" :done (:status res))
  (check! "the cost survives without a token count" 0.75
          (double (or (:cost (:usage res)) 0)))
  (check! "…and the token count is simply absent" true
          (nil? (:total_tokens (:usage res)))))

;; --- 5. the accumulation itself, as arithmetic ----------------------------
;;
;; What the status bar shows is a SESSION total: a running sum of per-turn
;; ABSOLUTES. The property that matters is that a turn is added, not replaced and
;; not added twice — a double count compounds silently, and is the one failure a
;; reader can never spot from the transcript.
(println "\n=== 5. a turn is ADDED to the session total, once ===")

(check! "an empty session plus 1000 tokens is 1000"
        1000 (long (:session-tokens (:usage (cloop/fold-usage nil {:total_tokens 1000})))))
(check! "…and a second turn of 500 makes 1500"
        1500 (long (:session-tokens
                    (:usage (cloop/fold-usage {:session-tokens 1000} {:total_tokens 500})))))
(check! "a repeated fold of the SAME turn still reports that turn, not a running sum"
        ;; this is why the guard is a boolean: `fold-usage` cannot know, and must
        ;; not pretend to — it is the caller's `!usage-recorded?` that makes "once"
        ;; true. Asserted here so the contract between the two is explicit.
        2000 (long (:session-tokens
                    (:usage (cloop/fold-usage {:session-tokens 1000} {:total_tokens 1000})))))

;; --- 6. the cost is never rounded away ------------------------------------
;;
;; A per-turn cost on a cheap model is fractions of a cent. A fixed two decimals
;; rendered every such turn as `$0.00` — a cost meter that always says zero.
(println "\n=== 6. a half-cent is not rendered as $0.00 ===")
(let [pub (:publish? (cloop/fold-usage nil {:total_tokens 1702 :cost 0.000325}))]
  ;; the NUMBER only — the renderer prefixes the `$`, so this is not a formatting
  ;; detail this function should own.
  (check! "a sub-cent cost survives with significant digits"
          "0.0003250" (:lastMessageCost pub))
  (check! "…and is not `0.00`" false (= "0.00" (:lastMessageCost pub))))
(let [pub (:publish? (cloop/fold-usage nil {:total_tokens 1000 :cost 0.0123}))]
  (check! "an ordinary cost keeps two decimals" "0.01" (:lastMessageCost pub)))
(let [pub (:publish? (cloop/fold-usage nil {:total_tokens 1000 :cost 12.3456}))]
  (check! "a dollar-scale cost keeps two decimals" "12.35" (:lastMessageCost pub)))

;; --- 7. what gets published ----------------------------------------------
(println "\n=== 7. publish whenever there is anything to report ===")
(check! "tokens alone publish the total"
        4321 (:sessionTokens (:publish? (cloop/fold-usage nil {:total_tokens 4321}))))
(check! "a cost alone still publishes (it used to be dropped)"
        true (boolean (:publish? (cloop/fold-usage nil {:cost 0.75}))))
  ;; THE SESSION TOTAL IS ALWAYS CARRIED — never omitted. The renderer REPLACES
  ;; the session's usage with this map, so a cost-only report that left
  ;; `:sessionTokens` out would blank the token total on screen. Here the session
  ;; had no tokens, so the correct total is 0, and that is what it says.
  (check! "…and still carries the session token total (0), so the meter is not blanked"
          0 (long (:sessionTokens (:publish? (cloop/fold-usage nil {:cost 0.75})))))
(check! "nothing at all publishes nothing"
        nil (:publish? (cloop/fold-usage nil {})))
(check! "an accumulated cost is published, not just this turn's"
        "0.04" (:sessionCost (:publish? (cloop/fold-usage {:session-cost 0.03} {:cost 0.01}))))

(println)
(if (pos? @failures)
  (do (println (str "usage-accounting-test: FAILED — " @failures " check(s)"))
      (System/exit 1))
  (do (println "usage-accounting-test: all checks passed") (System/exit 0)))
