#!/usr/bin/env bb
;; The Stop button — does a stop actually STOP anything? No model, no network.
;;
;;   clojure -M scripts/stop-cancel-test.clj
;;
;; Why this test exists. `stop` was wired end to end EXCEPT for the last link:
;; core.cljs -> server.clj "stop" -> client/stop! -> stop-fn! all set `!cancel`,
;; and the only reader was the top of `run-turn!`'s step loop. The transport
;; never received the atom, so a completion in flight ran to `[DONE]` — every
;; token generated and paid for — and only the NEXT step boundary noticed. A turn
;; that ends in plain text was therefore not interrupted at all. Measured twice
;; (2026-11-12, re-measured 2026-11-13 before the fix):
;;
;;     *** CANCEL SET at 1201 ms ***      (40 tokens dribbled at 400ms)
;;     RETURNED at 16142 ms               deltas: 35   text-len: 230
;;     >>> NOT INTERRUPTED (ran to completion)
;;
;; What it proves, in order:
;;   1. FRAMES ARRIVING: a stop mid-stream returns within a fraction of the
;;      remaining stream, with the text that had arrived so far, tagged
;;      `:cancelled?` — and it does NOT run to completion.
;;   2. NOTHING ARRIVING: a provider that has accepted the POST and gone quiet
;;      (the common case — the model is still prefilling) is closed by the
;;      watchdog. A per-line flag check alone can never fire here, because the
;;      read is parked inside `readLine`.
;;   3. A STOP IS NOT A STALL: exactly ONE attempt, no retry announced, and the
;;      partial text is kept.
;;   4. THE LOOP: `run-turn!` reports `:status :cancelled` instead of `:done`, and
;;      the truncated answer is NOT recorded as the model's finished answer.
;;   5. TOOLS ARE NOT RUN AFTER A STOP — the whole point, when the next call would
;;      have been `write_file` or a payment.
;;   6. NO STOP = NO CHANGE: an uncancelled stream still returns every token and
;;      `:status :done`, so the fix cannot be hiding a broken normal path.
(require '[clojure.string :as str]
         '[grog.agent.loop :as loop]
         '[grog.agent.transport :as transport])

(def failures (atom 0))
(defn- check!
  ([id ok?] (check! id ok? nil))
  ([id ok? detail]
   (println (str (if ok? "  PASS  " "  FAIL  ") id (when detail (str "  — " detail))))
   (when-not ok? (swap! failures inc))))

(def ^:private tmp (System/getProperty "java.io.tmpdir"))

(defn- frame [s] (str "data: {\"choices\":[{\"delta\":{\"content\":" (pr-str s) "}}]}\n"))

(defn- drizzle
  "An InputStream that yields `s` ONE BYTE AT A TIME with `ms` between reads — a
  provider streaming slowly. Real bytes and a real delay, so `pump-sse!` is
  genuinely mid-stream when the flag flips.

  THE BULK `read` MUST ALSO RETURN ONE BYTE. `BufferedReader.readLine` calls the
  array form, and an earlier version of this fixture filled the whole buffer in a
  single call with one `ms` sleep — so the entire body arrived in ~4ms, the stream
  finished before the stop was ever set, and the assertions below measured nothing
  (`:elapsed-ms 12`, all 40 frames, full text). A fixture that completes early
  cannot test cancellation; it looked like five transport failures."
  [^String s ^long ms]
  (let [bs (.getBytes s "UTF-8")
        !pos (atom 0)]
    (proxy [java.io.InputStream] []
      (read
        ([] (if (< (long @!pos) (alength bs))
              (let [b (bit-and 0xff (aget bs (int @!pos)))]
                (swap! !pos inc)
                (Thread/sleep ms)
                b)
              -1))
        ([^bytes b ^long off ^long len]
         (if (and (pos? (long len)) (< (long @!pos) (alength bs)))
           (let [n 1]                       ; ONE byte — see the docstring
             (System/arraycopy bs (int @!pos) b (int off) n)
             (swap! !pos + n)
             (Thread/sleep ms)
             n)
           -1))))))

(defn- silent
  "An InputStream that accepts the request and then says NOTHING until it is
  closed — a provider that has accepted the POST and is still prefilling. Read
  blocks on a promise; `close` delivers, which is how closing a real socket
  makes a parked read return."
  []
  (let [!gate (promise)]
    (proxy [java.io.InputStream] []
      (read
        ([] (do @!gate -1))
        ([^bytes _b ^long _off ^long _len] (do @!gate -1)))
      (close [] (deliver !gate true) nil))))

(defn- sse-response [stream] {:status 200 :body stream})

;; --- 1. frames arriving -------------------------------------------------------
(println "=== 1. a stop mid-stream returns promptly, with what had arrived ===")

(let [!cancel (atom false)
      deltas (atom 0)
      t0 (System/currentTimeMillis)
      ;; 40 tokens at 40ms, byte-dribbled: ~4-5s if allowed to finish.
      body (apply str (map #(frame (str "tok" % " ")) (range 40)))
      res (future (transport/stream-chat!
                   {:url "http://fixture/v1" :model "fixture"
                    :messages [{:role "user" :content "hi"}]
                    :stream-retries 0
                    :cancel !cancel
                    :post (fn [_ _] (sse-response (drizzle (str body "data: [DONE]\n") 1)))
                    :on-delta (fn [_] (swap! deltas inc))}))
      _ (Thread/sleep 700)
      at-stop (System/currentTimeMillis)
      _ (reset! !cancel true)
      out (try @res (catch Throwable e {:threw (.getMessage e)}))
      elapsed (- (System/currentTimeMillis) t0)
      after-stop (- (System/currentTimeMillis) at-stop)]
  (check! "it did NOT run to completion (returns well before the ~4s stream ends)"
          (< elapsed 2500) (str elapsed "ms total"))
  (check! "the stop took effect promptly, not at the next step boundary"
          (< after-stop 1200) (str after-stop "ms after the flag"))
  (check! "the result is tagged :cancelled?, not an error"
          (true? (:cancelled? out)) (pr-str (or (:threw out) (select-keys out [:cancelled? :finish-reason]))))
  (check! "finish-reason says cancelled"
          (= "cancelled" (:finish-reason out)) (pr-str (:finish-reason out)))
  (check! "the tokens that DID arrive are kept (the user watched them stream in)"
          (and (pos? (count (str (:text out)))) (str/includes? (str (:text out)) "tok0"))
          (pr-str (subs (str (:text out)) 0 (min 40 (count (str (:text out)))))))
  (check! "it is NOT the whole answer"
          (< (count (str (:text out))) 250) (str (count (str (:text out))) " chars"))
  (check! "no tool calls are invented out of a truncated stream"
          (empty? (:tool-calls out)) (pr-str (:tool-calls out))))

(println)

;; --- 2. nothing arriving ------------------------------------------------------
(println "=== 2. a provider that has gone quiet is closed by the watchdog ===")

(let [!cancel (atom false)
      t0 (System/currentTimeMillis)
      res (future (transport/stream-chat!
                   {:url "http://fixture/v1" :model "fixture"
                    :messages [{:role "user" :content "hi"}]
                    :stream-retries 0
                    :socket-timeout-ms 60000        ; the read alone would park for 60s
                    :cancel !cancel
                    :post (fn [_ _] (sse-response (silent)))}))
      _ (Thread/sleep 400)
      _ (reset! !cancel true)
      out (try @res (catch Throwable e {:threw (.getMessage e)}))
      elapsed (- (System/currentTimeMillis) t0)]
  (check! "it returned instead of parking until the socket timeout"
          (< elapsed 3000) (str elapsed "ms (timeout was 60000ms)"))
  (check! "reported as cancelled, not as a stall"
          (true? (:cancelled? out)) (pr-str (or (:threw out) (select-keys out [:cancelled? :finish-reason]))))
  (check! "no text was invented" (empty? (str (:text out))) (pr-str (:text out))))

(println)

;; --- 3. a stop is not a stall ------------------------------------------------
(println "=== 3. a stopped step is never retried ===")

(let [!cancel (atom false)
      !attempts (atom 0)
      !retries (atom 0)
      body (apply str (map #(frame (str "t" % " ")) (range 40)))
      res (future (transport/stream-chat!
                   {:url "http://fixture/v1" :model "fixture"
                    :messages [{:role "user" :content "hi"}]
                    :stream-retries 2                       ; retries ARE available
                    :cancel !cancel
                    :on-retry (fn [_] (swap! !retries inc))
                    :post (fn [_ _]
                            (swap! !attempts inc)
                            (sse-response (drizzle (str body "data: [DONE]\n") 1)))
                    :on-delta (fn [_] nil)}))
      _ (Thread/sleep 500)
      _ (reset! !cancel true)
      out (try @res (catch Throwable e {:threw (.getMessage e)}))]
  (check! "exactly ONE request was made" (= 1 (long @!attempts)) (str @!attempts " attempt(s)"))
  (check! "no retry was announced" (zero? (long @!retries)) (str @!retries " retry(ies)"))
  (check! "the step returned a cancelled result, not a thrown stall"
          (true? (:cancelled? out)) (pr-str (or (:threw out) (:cancelled? out)))))

(println)

;; --- 4. the agent loop reports a stopped turn --------------------------------
(println "=== 4. run-turn! reports :cancelled, and does not record a half answer ===")

(let [!cancel (atom false)
      !segs (atom [])
      res (future (loop/run-turn!
                   {:llm {:url "http://fixture/v1" :model "fixture"
                          :stream-retries 0
                          :post (fn [_ _]
                                  (sse-response
                                   (drizzle (str (apply str (map #(frame (str "w" % " ")) (range 40)))
                                                 "data: [DONE]\n")
                                            1)))}
                    :message "go" :cwd tmp :system "test"
                    :cancel !cancel
                    :on-event (fn [s] (swap! !segs conj s))}))
      _ (Thread/sleep 600)
      _ (reset! !cancel true)
      out (try @res (catch Throwable e {:threw (.getMessage e)}))]
  (check! "the turn's status is :cancelled (not :done)"
          (= :cancelled (:status out)) (pr-str (or (:threw out) (:status out))))
  (check! "the partial answer is NOT stored as the assistant's finished reply"
          (not-any? #(and (= "assistant" (:role %)) (seq (:content %)))
                    (:messages out))
          (pr-str (map (fn [m] [(:role m) (count (str (:content m)))]) (:messages out))))
  (check! "the tokens reached the client as they arrived"
          (let [all (apply str (map #(when (= :answer (:kind %)) (:text %)) @!segs))]
            (str/includes? all "w0"))
          (str (count @!segs) " segment(s)")))

(println)

;; --- 5. tools are not run after a stop --------------------------------------
(println "=== 5. a tool call is NOT executed once the user has stopped ===")

(let [ran (atom nil)
      tool-call {:id "c1" :name "side_effect" :arguments {}}
      !cancel (atom false)]
  ;; The transport is stubbed to return a tool call AND flip the flag, i.e. the
  ;; stop lands in the gap between the stream ending and the tools running —
  ;; the race the guard exists for. A real stream cannot be timed that precisely.
  (with-redefs [transport/stream-chat!
                (fn [_] (reset! !cancel true) {:text "" :tool-calls [tool-call] :frames 3})]
    (let [out (loop/run-turn!
               {:llm {:url "http://fixture/v1" :model "fixture"}
                :message "go" :cwd tmp :system "test"
                :cancel !cancel
                :local-handlers {"side_effect" (fn [_] (reset! ran true) {:text "RAN"})}})]
      (check! "the tool did NOT run" (nil? @ran) (pr-str @ran))
      (check! "the turn stopped after that step" (= :cancelled (:status out)) (pr-str (:status out)))
      (check! "the transcript says the call was not run"
              (boolean (some #(str/includes? (str (:text %)) "NOT RUN")
                             (:tool-log out)))
              (pr-str (map :name (:tool-log out)))))))

(println)

;; --- 6. no stop, no change ---------------------------------------------------
(println "=== 6. without a stop the stream is untouched (regression) ===")

(let [body (apply str (map #(frame (str "ok" % " ")) (range 10)))
      out (transport/stream-chat!
           {:url "http://fixture/v1" :model "fixture"
            :messages [{:role "user" :content "hi"}]
            :stream-retries 0 :cancel false          ; an inert flag, as the loop passes
            :post (fn [_ _] (sse-response (java.io.ByteArrayInputStream.
                                           (.getBytes (str body "data: [DONE]\n") "UTF-8"))))})]
  (check! "every token arrived" (= 10 (count (re-seq #"ok\d" (str (:text out)))))
          (pr-str (:text out)))
  (check! "it is not marked cancelled" (not (:cancelled? out)) (pr-str (:cancelled? out)))
  (check! "a nil :cancel (older callers) is still fine"
          (let [o (transport/stream-chat!
                   {:url "http://fixture/v1" :model "fixture"
                    :messages [{:role "user" :content "hi"}]
                    :stream-retries 0
                    :post (fn [_ _] (sse-response (java.io.ByteArrayInputStream.
                                                   (.getBytes (str body "data: [DONE]\n") "UTF-8"))))})]
            (and (= 10 (count (re-seq #"ok\d" (str (:text o))))) (not (:cancelled? o))))))

;; --- 7. the partial answer keeps every character it streamed -----------------
(println "=== 7. a stopped answer is not truncated (the DSML look-back tail is flushed) ===")

;; The transport strips DeepSeek's DSML tool markup as it streams, holding back a
;; ~32-char look-back tail so an opener split across chunks is recognised. The
;; stop check runs per LINE, so a stop almost always lands while the newest text is
;; still inside that tail — and the cancel path skipped the flush the stall path
;; already did, so `:text` came back short by up to 32 characters (measured
;; 2026-11-13: 35 deltas streamed, `:text` EMPTY). Each chunk here is shorter than
;; the tail, so with an early stop EVERY character is still held back: without the
;; flush this section fails and the user's answer silently loses its last words.
(let [!cancel (atom false)
      !deltas (atom [])
      body (apply str (map (fn [_] (frame "abc1234 ")) (range 40)))
      res (future (transport/stream-chat!
                   {:url "http://fixture/v1" :model "fixture"
                    :messages [{:role "user" :content "hi"}]
                    :stream-retries 0
                    :cancel !cancel
                    :post (fn [_ _] (sse-response (drizzle (str body "data: [DONE]\n") 1)))
                    :on-delta (fn [s] (swap! !deltas conj s))}))
      _ (Thread/sleep 600)
      _ (reset! !cancel true)
      out (try @res (catch Throwable e {:threw (.getMessage e)}))]
  (check! "the partial answer is NOT empty after several deltas arrived"
          (seq (str (:text out))) (pr-str (:text out)))
  (check! "it is exactly what the client was already shown (no truncation, no duplication)"
          (= (str (:text out)) (apply str @!deltas))
          (pr-str {:text (:text out) :deltas (apply str @!deltas)})))

(println)

;; --- 8. a stop on a tab whose session is gone is not an error ----------------
(println "=== 8. a stop on a parked/closed session succeeds quietly (no 'stop failed') ===")

;; The renderer's `:stop` marks the tab idle, then prints "[grog] stop failed" if
;; the RPC REJECTS. The session behind a tab may have been auto-parked (record on
;; disk, nothing in memory) — and a session with no turn in flight is ALREADY
;; stopped, so reporting a failure there makes a button that worked look broken.
;; `answer!` beside it was already tolerant for the same reason; `stop!` went
;; through `sess`, which THROWS. The flag was cleared by the tests above, so this
;; is the only place the adapter itself is exercised.
(require '[grog.client :as client] '[grog.client.loop :as client-loop])
(client-loop/install!)
(let [threw (try (client/stop! "no-such-session-id") nil
                 (catch Throwable e (.getMessage e)))]
  (check! "stopping an unknown/parked session does not throw"
          (nil? threw) (pr-str threw)))

(println)
(println (if (zero? @failures)
           "=== ALL PASS"
           (str "=== " @failures " FAILURE(S)")))
(when (pos? @failures) (System/exit 1))
