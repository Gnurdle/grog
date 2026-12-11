p='/d/gni/grog/src/grog/agent/transport.clj'
s=open(p,encoding='utf-8').read()

old = '''          (and (< n (inc retries))
               (zero? (long (or frames 0)))
               (transient-read-failure? error))
          (let [wait-ms (* 1000 n)]              ; 1s, then 2s — backoff, no jitter needed
            (when on-retry
              (on-retry {:attempt n :retries retries :error error :wait-ms wait-ms}))
            (Thread/sleep (long wait-ms))
            (recur (inc n)))
          :else
          (throw (stall-error endpoint model error
                              {:attempts n :retries retries
                               :frames (long (or frames 0))
                               :partial-text (str partial-text)
                               :started? (boolean started?)
                               :elapsed-ms (long (or elapsed-ms 0))
                               :socket-timeout-ms (long socket-timeout-ms)})))))'''

new = '''          ;; A 429 IS THE ONE HTTP ERROR THAT IS EXPLICITLY TRANSIENT. Every
          ;; other status is thrown: a 400 or a 401 re-sent is the same refusal,
          ;; only later. A rate limit is different in KIND — the provider says
          ;; WHEN to come back ("Retry after 1 seconds", measured 2026-11-27), so
          ;; the error already describes the recovery. It used to be thrown with
          ;; the rest, which is why a turn that had spent 32 minutes and 239 paid
          ;; calls died on a one-second token bucket.
          ;;
          ;; THE WAIT IS THE PROVIDER'S, and the retries are bounded. It gives up
          ;; rather than waiting when the provider names a wait longer than
          ;; `rate-limit-max-wait-ms` — a turn that sleeps for a minute with no
          ;; output is indistinguishable from a hang. And `Retry-After` absent or
          ;; unparseable means no wait is invented: the failure is reported.
          ;;
          ;; IT IS THROWN AS ITSELF, not through `stall-error`: nothing stalled,
          ;; and "LLM stream stalled" over a rate limit would name the wrong
          ;; culprit — the same class of error the stall message exists to avoid.
          (and (rate-limited? error)
               (< n (inc (long (or rate-limit-retries default-rate-limit-retries))))
               (let [w (retry-after-ms error)]
                 (and (some? w) (<= (long w) (long rate-limit-max-wait-ms)))))
          (let [wait-ms (long (retry-after-ms error))]
            (when on-retry
              (on-retry {:attempt n
                         :retries (long (or rate-limit-retries default-rate-limit-retries))
                         :error error :wait-ms wait-ms :rate-limited? true}))
            (Thread/sleep wait-ms)
            (recur (inc n)))

          (and (< n (inc retries))
               (zero? (long (or frames 0)))
               (transient-read-failure? error))
          (let [wait-ms (* 1000 n)]              ; 1s, then 2s — backoff, no jitter needed
            (when on-retry
              (on-retry {:attempt n :retries retries :error error :wait-ms wait-ms}))
            (Thread/sleep (long wait-ms))
            (recur (inc n)))
          :else
          ;; A RATE LIMIT THAT RUNS OUT OF RETRIES, OR NAMES A LONG WAIT, is
          ;; thrown as itself with the wait it asked for — so the user is told
          ;; "rate limited, come back in 22s" rather than "the stream stalled".
          (throw (if (rate-limited? error)
                   (ex-info (str (.getMessage ^Throwable error)
                                 (when-let [w (retry-after-ms error)]
                                   (str " — still rate limited after " n
                                        " attempt(s); the provider asked for "
                                        (long (/ (long w) 1000)) "s. Wait, or"
                                        " switch model with /model.")))
                            (ex-data error))
                   (stall-error endpoint model error
                                {:attempts n :retries retries
                                 :frames (long (or frames 0))
                                 :partial-text (str partial-text)
                                 :started? (boolean started?)
                                 :elapsed-ms (long (or elapsed-ms 0))
                                 :socket-timeout-ms (long socket-timeout-ms)}))))))'''

assert old in s, "retry loop anchor"
s = s.replace(old, new, 1)

# --- declare the new option in the destructuring + docstring ------------------
old2 = '''  `:on-retry` is called with `{:attempt :retries :error :wait-ms}` so the caller
  can say out loud that a stall happened instead of the user seeing a 5-minute
  pause with no explanation.'''
new2 = '''  `:on-retry` is called with `{:attempt :retries :error :wait-ms}` so the caller
  can say out loud that a stall happened instead of the user seeing a 5-minute
  pause with no explanation — and `:rate-limited? true` when the wait was a 429's
  own `Retry-After`, which is a different thing to say.

  `:rate-limit-retries` (default 2) bounds how many times a 429 is re-sent using
  the provider's `Retry-After`. A 429 is the ONE HTTP error that is explicitly
  transient; every other non-2xx is thrown at once.'''
assert old2 in s, "docstring anchor"
s = s.replace(old2, new2, 1)

open(p,'w',encoding='utf-8').write(s)
print("ok")
