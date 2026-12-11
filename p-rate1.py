p='/d/gni/grog/src/grog/agent/transport.clj'
s=open(p,encoding='utf-8').read()

# --- 1a. a predicate for "this is a rate limit, and it says how long to wait" ---
old = '''(defn- http-error
  "The `ex-info` thrown for a non-2xx answer, or nil when `e` is not one."
  [e]
  (when (and (instance? clojure.lang.ExceptionInfo e)
             (contains? (ex-data e) :status))
    e))
'''
new = '''(defn- http-error
  "The `ex-info` thrown for a non-2xx answer, or nil when `e` is not one."
  [e]
  (when (and (instance? clojure.lang.ExceptionInfo e)
             (contains? (ex-data e) :status))
    e))

(def ^:private default-rate-limit-retries
  "How many times a 429 is re-sent, using the provider's own `Retry-After`.
  Two means three total tries. A token bucket refills in seconds, so two waits
  ride out a burst — and the retries stop the moment the wait would be longer
  than `rate-limit-max-wait-ms`, because waiting a minute mid-turn is a hang
  the user cannot see or stop."
  2)

(def ^:private rate-limit-max-wait-ms
  "The longest `Retry-After` grog will sit out. A 429 naming 1-2 seconds is a
  token bucket and is worth waiting for; one naming 60s or a `Retry-After` that
  is not a number at all is the provider telling us to stop, and a turn that
  sleeps for a minute with no output is indistinguishable from a hang."
  30000)

(defn- header-value
  "The value of `name` in `headers`, matched CASE-INSENSITIVELY.

  NOT `(get headers \"retry-after\")`. clj-http hands back the provider's
  spelling, and it is canonicalised, not lower-cased — measured against a real
  streamed 429 the map was `{\"Retry-After\" \"7\" \"Content-Length\" \"2\"}`,
  so a lower-case lookup finds nothing and the wait is silently lost."
  [headers name]
  (when (map? headers)
    (let [want (clojure.string/lower-case (str name))]
      (some (fn [[k v]] (when (= want (clojure.string/lower-case (str k))) (str v)))
            headers))))

(defn- retry-after-ms
  "The provider's `Retry-After` for `e` in MILLISECONDS, or nil when it says
  nothing usable.

  TWO FORMS, and both are legal HTTP: delta-seconds (`\"22\"`, which is what
  every provider seen so far sends) and an HTTP-date. A number is read as
  seconds; anything else is parsed as a date and measured from now. An
  unparseable or negative value yields nil rather than a guess, because
  inventing a wait is worse than reporting the failure."
  [^Throwable e]
  (let [d (ex-data e)
        v (or (header-value (:headers d) "retry-after")
              ;; some providers put it in the body instead of the header, and the
              ;; body is already clipped and kept on the exception
              (some-> (re-find #"(?i)retry after (\\d+) ?(?:s|sec|seconds)?" (str (:body d)))
                      second))]
    (when (and v (not (clojure.string/blank? (str v))))
      (let [s (clojure.string/trim (str v))]
        (if-let [n (re-matches #"\\d+(?:\\.\\d+)?" s)]
          (long (* 1000 (Double/parseDouble n)))
          ;; an HTTP-date, e.g. `Wed, 21 Oct 2026 07:28:00 GMT`
          (when-let [t (try (java.time.ZonedDateTime/parse
                             s (java.time.format.DateTimeFormatter/RFC_1123_DATE_TIME))
                            (catch Throwable _ nil))]
            (max 0 (- (long (.toEpochMilli t)) (System/currentTimeMillis)))))))))

(defn- rate-limited?
  "Is `e` a 429 — the ONE HTTP failure that is explicitly TRANSIENT?

  The docstring of `transient-read-failure?` says an HTTP error is never
  re-sent, and that is right for a 400 and a 401: the same request produces
  the same refusal. A 429 is different in kind — the provider says WHEN to come
  back (`Retry after 1 seconds`, measured), so re-sending it after that wait is
  the recovery the error itself describes.

  The status is checked, and NOT the message: a provider that says \"rate limit\"
  in a 500 is a failure, not a bucket."
  [^Throwable e]
  (when-let [d (ex-data (http-error e))]
    (= 429 (long (or (:status d) 0)))))
'''
assert old in s, "http-error anchor"
s = s.replace(old, new, 1)

open(p,'w',encoding='utf-8').write(s)
print("1a ok")
