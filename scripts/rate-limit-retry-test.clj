#!/usr/bin/env bb
;; A 429 IS RETRIED, AND SAID OUT LOUD AS A RATE LIMIT — not a stall.
;;
;;   clojure -M scripts/rate-limit-retry-test.clj
;;
;; MEASURED 2026-11-27, in ~/grog.3396724.log: a turn had spent 32 minutes and
;; 239 paid calls, then died on
;;
;;   HTTP 429 … Rate limit exceeded for 'deepseek/deepseek-v4.1-flash-1017'
;;   (tokens). Retry after 1 seconds.
;;
;; A one-second token bucket. `transient-read-failure?` refused it BY DESIGN
;; ("an HTTP 400/401/429 is the request's fault"), which is right for 400 and
;; 401 and wrong for 429 — the one HTTP error whose message says WHEN to come
;; back. So `stream-chat!` now retries it with the provider's own wait.
;;
;; This pins the four things that are easy to get subtly wrong, none of which
;; the transcript would show:
;;
;;   1. the wait is READ from `Retry-After` — case-insensitively, because
;;      clj-http hands back the provider's own spelling, and in SECONDS not ms;
;;   2. the RETRIES are bounded, and a wait longer than the cap gives up at
;;      once rather than sleeping a minute mid-turn (a hang the user cannot see);
;;   3. a 400/401 is STILL NOT retried — the distinction is the whole point;
;;   4. `:on-retry` says `:rate-limited? true`, so the transcript can name a
;;      rate limit rather than the "LLM read stalled" it used to print.
;;
;; No model, no network: a `:post` fixture.
(require '[cheshire.core :as json]
         '[clojure.string :as str]
         '[grog.agent.transport :as transport])

(def failures (atom 0))
(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

(defn- sse [frames]
  (java.io.ByteArrayInputStream.
   (.getBytes (str (str/join "\n" (map #(str "data: " (json/generate-string %)) frames))
                   "\ndata: [DONE]\n")
              "UTF-8")))

(defn- ok-body [text]
  (sse [{:choices [{:delta {:content text}}]}
        {:choices [{:delta {}}]
         :usage {:prompt_tokens 10 :completion_tokens 2 :total_tokens 12}}]))

(defn- limited
  "A `:post` that answers 429 with `Retry-After: <v>` for the first `n`
  attempts, then streams `text`. Records every attempt's count and every
  `:on-retry` map it was handed."
  [n retry-after text !attempts !retries]
  (fn [_url _opts]
    (let [i (swap! !attempts inc)]
      (if (<= i n)
        {:status 429
         ;; THE PROVIDER'S OWN SPELLING — `Retry-After`, canonicalised rather
         ;; than lower-cased, which is what clj-http really returns
         :headers {"Retry-After" retry-after}
         :body (java.io.ByteArrayInputStream.
                (.getBytes (json/generate-string
                            {:error {:message (str "Rate limit exceeded (tokens). Retry after "
                                                  retry-after " seconds.")
                                     :type "rate_limit_error"}})
                           "UTF-8"))}
        {:status 200 :body (ok-body text)}))))

(defn- run [post & [extra]]
  (transport/stream-chat!
   (merge {:url "http://fixture/v1" :model "fixture" :key "k"
           :messages [{:role "user" :content "hi"}]
           :stream-retries 0
           :post post}
          extra)))

;; --- 1. a 429 is RETRIED, using the provider's own wait ---------------------
(println "\n=== 1. a 429 is retried with the provider's Retry-After ===")
(let [!attempts (atom 0) !retries (atom []) t0 (System/currentTimeMillis)
      out (run (limited 1 "1" "answered after the bucket" !attempts !retries)
               {:on-retry (fn [m] (swap! !retries conj m))})
      elapsed (- (System/currentTimeMillis) t0)]
  (check! "the request was re-sent (2 attempts)" 2 @!attempts)
  (check! "…and the answer came through" "answered after the bucket" (:text out))
  (check! "…so the step did NOT fail" nil (:error out))
  (check! "the announced wait was the provider's 1s" 1000 (:wait-ms (first @!retries)))
  (check! "…and it really waited about that long (>= 900ms)" true (>= elapsed 900))
  (check! "…and the retry said it was a RATE LIMIT, not a stall" true
          (true? (:rate-limited? (first @!retries)))))

;; --- 2. bounded: it gives up rather than retrying forever -------------------
(println "\n=== 2. the retries are BOUNDED ===")
(let [!attempts (atom 0) !retries (atom [])
      out (try (run (limited 99 "1" "never" !attempts !retries)
                    {:on-retry (fn [m] (swap! !retries conj m))})
               (catch Throwable e {:threw (.getMessage e)}))]
  ;; 1 initial + 2 retries = 3 attempts, then it throws
  (check! "it stopped after 3 attempts (1 initial + 2 retries)" 3 @!attempts)
  (check! "…and threw rather than hanging" true (boolean (:threw out)))
  (check! "…and the message names the rate limit" true
          (str/includes? (str (:threw out)) "Rate limit exceeded"))
  (check! "…and says how long the provider asked for" true
          (str/includes? (str (:threw out)) "1s"))
  (check! "…and is NOT reported as a stall" false
          (str/includes? (str (:threw out)) "stalled")))

;; --- 3. a wait longer than the cap gives up AT ONCE -------------------------
(println "\n=== 3. a long Retry-After gives up immediately, never sleeps ===")
(let [!attempts (atom 0) !retries (atom [])
      t0 (System/currentTimeMillis)
      out (try (run (limited 1 "60" "never" !attempts !retries)
                    {:on-retry (fn [m] (swap! !retries conj m))})
               (catch Throwable e {:threw (.getMessage e)}))
      elapsed (- (System/currentTimeMillis) t0)]
  (check! "it did NOT wait 60s inside the turn" true (< elapsed 5000))
  (check! "…it threw instead" true (boolean (:threw out)))
  (check! "…after ONE attempt (no retry was started)" 1 @!attempts))

;; --- 4. a 400/401 is STILL not retried ------------------------------------
(println "\n=== 4. a 400 and a 401 are still thrown at once ===")
(doseq [status [400 401]]
  (let [!attempts (atom 0)
        out (try (run (fn [_ _]
                        (swap! !attempts inc)
                        {:status status
                         :headers {"Retry-After" "1"}
                         :body (java.io.ByteArrayInputStream.
                                (.getBytes "{\"error\":\"nope\"}" "UTF-8"))}))
                 (catch Throwable e {:threw (.getMessage e)}))]
    (check! (str "HTTP " status " was NOT re-sent (1 attempt)") 1 @!attempts)
    (check! (str "…and it threw") true (boolean (:threw out)))))

;; --- 5. a bare body message works too (no header) -------------------------
(println "\n=== 5. a provider that puts the wait in the BODY still works ===")
(let [!attempts (atom 0)]
  (let [out (run (fn [_ _]
                   (if (= 1 (swap! !attempts inc))
                     {:status 429
                      :headers {}   ; no Retry-After header at all
                      :body (java.io.ByteArrayInputStream.
                             (.getBytes (json/generate-string
                                         {:error {:message "Rate limit exceeded. Retry after 1 seconds."}})
                                        "UTF-8"))}
                     {:status 200 :body (ok-body "from the body hint")})))]
    (check! "it retried using the wait named in the body" 2 @!attempts)
    (check! "…and the answer came through" "from the body hint" (:text out))))

(println)
(if (pos? @failures)
  (do (println (str "rate-limit-retry-test: FAILED — " @failures " check(s)"))
      (System/exit 1))
  (do (println "rate-limit-retry-test: all checks passed") (System/exit 0)))
