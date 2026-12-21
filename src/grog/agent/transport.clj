(ns grog.agent.transport
  "The LLM half of grog's OWN agent loop — one OpenAI-compatible chat call, streamed.

  Why this file exists: grog has been running ECA as its agent loop, which means
  the loop, the transport, the MCP client, the context budget and the coding
  tools are all somebody else's code — code we forked and patch (doc/eca-fork.md).
  This is the spike that asks what owning that loop costs instead. See
  src/grog/agent/README.md for what is built and what is not.

  STREAMING is SSE: `data: {json}` frames, `data: [DONE]` to finish, other lines
  (comments, keep-alives) ignored. Tool calls arrive the way OpenAI streams them —
  `delta.tool_calls[]` FRAGMENTS, each carrying an `index`, `function.name` only
  on the first fragment and `function.arguments` split across many — so they are
  accumulated per index here and assembled once, at the end. Reasoning models
  send their chain of thought in `delta.reasoning` (deepseek) or
  `delta.reasoning_content`; both pass through, because grog's client renders
  :thinking.

  A malformed argument fragment is NOT swallowed: the raw text is kept and
  reported, because 'tool arguments that are not what the model sent' is a
  failure this project has already paid for (see doc/eca-fork.md, the DSML
  recovery patch) and it must be visible rather than plausible.

  A STALL IS NOT A CRASH, AND IT IS NOT A MYSTERY. The read has a socket timeout
  (`:llm :socket-timeout-sec`, default 300s) so a provider that accepts the POST
  and then goes quiet cannot block a turn forever. When that fires the old
  behaviour was to let a bare `java.net.SocketTimeoutException` escape, which the
  client rendered as the seven words `[grog] loop error: Read timed out` —
  naming no endpoint, no model, no elapsed time, no way forward (seen
  2026-10-22). Now:

    * a read that fails BEFORE any data arrived is RETRIED (`:llm :stream-retries`,
      default 2) — nothing was received, so re-sending the identical body cannot
      duplicate anything, and a transient provider/network stall just works;
    * a read that fails AFTER data arrived is NOT retried, because re-sending
      would replay the answer the user already watched stream in — the partial
      text is carried out on the exception (`:partial-text`) instead of vanishing;
    * either way the failure is thrown as an `ex-info` that says what happened,
      to WHICH endpoint and model, how long it waited, and which knob to raise.

  No new dependencies: clj-http for the POST, cheshire for JSON, and the body is
  consumed on the CALLING thread so `on-delta` fires as data actually arrives."
  (:require [cheshire.core :as json]
            [clj-http.client :as http]
            [clojure.string :as str]
            [grog.agent.context :as ctx]
            [grog.agent.dsml :as dsml]
            [grog.agent.json-tool :as json-tool]
            [grog.context-debug :as context-debug])
  (:import (java.io BufferedReader IOException InputStreamReader InputStream)))

(def ^:private sse-prefix "data:")

(defn- pump-sse!
  "Read `in` line by line, calling `on-frame` with each SSE data payload.
  Blocking and eager on purpose — a lazy seq would defer the callbacks and
  defeat streaming.

  `stop?` (optional) is polled before each line: when it answers true the loop
  RETURNS, so a stop costs at most one already-buffered line. It cannot interrupt
  a BLOCKED read — that is the watchdog's job (`start-cancel-watchdog!`) — because
  a stream that has gone quiet is exactly when a user presses Stop."
  ([in on-frame] (pump-sse! in on-frame nil))
  ([^InputStream in on-frame stop?]
   (let [rdr (BufferedReader. (InputStreamReader. in "UTF-8"))]
     (loop []
       (when-not (and stop? (stop?))
         (when-let [line (.readLine rdr)]
           (let [l (str/trim line)]
             (when (str/starts-with? l sse-prefix)
               (let [payload (str/trim (subs l (count sse-prefix)))]
                 (when (and (seq payload) (not= payload "[DONE]"))
                   (on-frame payload)))))
           (recur)))))))

(defn- assemble-tool-calls
  "The accumulated fragments → [{:id :name :arguments}] with arguments PARSED.
  `:malformed` carries any call whose argument text is not valid JSON, raw and
  labelled, instead of vanishing into a silently empty argument map."
  [acc]
  (reduce (fn [out [idx tc]]
            (let [raw (get-in tc [:function :arguments] "")
                  name (get-in tc [:function :name])]
              (if (str/blank? raw)
                (update out :calls conj {:id (:id tc) :name name :arguments {}})
                (try
                  (update out :calls conj {:id (:id tc) :name name
                                           :arguments (json/parse-string raw true)})
                  (catch Throwable e
                    (-> out
                        (update :calls conj {:id (:id tc) :name name :arguments {} :invalid-json true})
                        (update :malformed conj
                                {:index idx :name name :raw raw
                                 :why (str "tool call arguments are not valid JSON: "
                                           (.getMessage e))})))))))
          {:calls [] :malformed []}
          (sort-by key acc)))

;; --- cancellation -------------------------------------------------------------
;;
;; THE BUG THIS FIXES (measured 2026-11-12, re-measured 2026-11-13). Stop set the
;; loop's `!cancel` atom and nothing ever looked at it: `stream-chat!` did not
;; receive a cancel at all, so a turn in flight ran to `[DONE]` — every token
;; generated and paid for — and only the NEXT step boundary noticed. A turn that
;; ends in plain text was therefore not interrupted at all, and the button looked
;; dead. `grog.cancel/cancel!` had the right mechanism (close the live stream so
;; the blocking read throws) but was wired only into the OLD ECA path, so it was
;; orphaned against dead code.
;;
;; Cancellation needs TWO mechanisms, because a stop has two shapes:
;;   * frames are ARRIVING — `pump-sse!` polls the flag between lines;
;;   * NOTHING is arriving — the read is parked inside `.readLine` and no per-line
;;     check will ever run, so a watchdog closes the response from another thread.
;;     That is the common case (a stop pressed while the model is still
;;     prefilling), and it is the one a naive implementation silently misses.
;;
;; BEWARE: either mechanism alone LOOKS like it works. Both defects below were
;; live with a passing "stop is wired" story around them:
;;   * the watchdog fire hid a per-line check that was a discarded form — one
;;     missing `)` in the frame callback made `(fn [] (cancelled? flag))` an extra
;;     argument to a 1-arity callback instead of `pump-sse!`'s `stop?`, so frames
;;     kept arriving for ~1.5s after the flag until the watchdog closed the body;
;;   * the cancel path returned `{:ok result}` instead of `result`, so a stop that
;;     arrived through the retry loop's branch destructured to nil everywhere and
;;     read as an empty answer.
;; `scripts/stop-cancel-test.clj` measures the per-line path SEPARATELY (a stop
;; whose elapsed-after-flag is milliseconds, not the watchdog's poll) and pins the
;; result shape, so neither can come back.

(def ^:private cancel-poll-ms
  "How often the watchdog looks at the cancel flag. Stop is a human action on a
  turn that is visibly running, so 50ms is imperceptible; the cost is one deref."
  50)

(defn- cancel-flag
  "The boolean-flag ATOM inside `cancel`, or nil when there is no cancellation.

  Accepts the two shapes grog has, so a caller does not have to care:
    * an atom of boolean — what `run-turn!` / the client pass (`!cancel`);
    * `{:flag <atom> :stream <atom>}` — `grog.cancel/cancel-state`."
  [cancel]
  (cond
    (instance? clojure.lang.IAtom cancel) cancel
    (instance? clojure.lang.IAtom (:flag cancel)) (:flag cancel)
    :else nil))

(defn- cancelled?
  "Has the user asked this step to stop? nil `flag` means 'nobody can cancel'."
  [flag]
  (boolean (when flag @flag)))

(defn- start-cancel-watchdog!
  "Close `!live` (the response in flight) as soon as the cancel flag goes true.
  Returns a `(fn [])` that stops the watchdog; safe to call twice.

  WHY A THREAD. A stop is most often pressed while NOTHING is arriving — the
  model is still prefilling, or the provider is quiet — so a flag checked per SSE
  line is never reached and the read stays parked until the socket timeout (300s
  by default). Closing the response from another thread makes the blocked
  `readLine` throw immediately. `grok.cancel/cancel!` was written around exactly
  that trick; this is the same mechanism without a global singleton.

  `!live` may still be nil when this starts (the POST has not returned yet). That
  is not a gap: the flag is then seen by `pump-sse!` on its first check and by the
  explicit pre-read check in `stream-chat!`, so the stop is still honoured."
  [flag !live]
  (if-not flag
    (fn [] nil)
    (let [!stop (atom false)
          t (future
              (try
                (while (and (not @!stop) (not (cancelled? flag)))
                  (Thread/sleep (long cancel-poll-ms)))
                (when (cancelled? flag)
                  (when-let [c @!live]
                    (when (instance? java.io.Closeable c)
                      (try (.close ^java.io.Closeable c) (catch Throwable _ nil)))))
                (catch InterruptedException _)
                (catch Throwable _)))]
      (fn [] (reset! !stop true) (future-cancel t) nil))))

(defn- cancelled-result
  "What a STOPPED step returns: what actually arrived, labelled as the user's
  doing. Not an error — nothing failed — and never retried."
  [{:keys [text reasoning frames elapsed-ms]}]
  {:text (str text) :reasoning (str reasoning)
   :tool-calls [] :malformed [] :usage nil
   :finish-reason "cancelled"
   :frames (long (or frames 0)) :elapsed-ms (long (or elapsed-ms 0))
   :first-frame-ms nil :cancelled? true})

;; --- a stalled read: retry it if nothing arrived, explain it if it did ---------

(def ^:private default-socket-timeout-ms
  "How long a silent provider is tolerated on one attempt. 300s matches the
  historical hard-coded value and `:llm :socket-timeout-sec`'s default."
  300000)

(def ^:private default-stream-retries
  "Attempts BEYOND the first, for a stall that received nothing. Two means three
  total tries — enough to ride out a dropped connection or a cold model endpoint
  without turning a dead provider into a five-minute hang."
  2)

(defn- http-error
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

  NOT a plain lower-case map lookup. clj-http hands back the provider's own
  spelling, canonicalised rather than lower-cased — measured against a real
  streamed 429, the map was `{\"Retry-After\" \"7\", \"Content-Length\" \"2\"}`,
  so a lower-case lookup finds nothing and the wait is silently lost."
  [headers name]
  (when (map? headers)
    (let [want (clojure.string/lower-case (str name))]
      (some (fn [[k v]] (when (= want (clojure.string/lower-case (str k))) (str v)))
            headers))))

(defn retry-after-ms
  "The provider's `Retry-After` for `e` in MILLISECONDS, or nil when it says
  nothing usable.

  PUBLIC because the LOOP needs it too, and for a different decision: this
  namespace retries a 429 for a few SECONDS (a step must not look hung), while a
  TURN that has spent 30 minutes and 239 paid calls can afford to wait for the
  provider's 22 seconds. One parser, so the two cannot read the header
  differently — and reading a header is not a policy.

  TWO FORMS, and both are legal HTTP: delta-seconds (a bare number, which is
  what every provider seen so far sends) and an HTTP-date. A number is read as
  seconds; anything else is parsed as a date and measured from now. An
  unparseable or negative value yields nil rather than a guess, because
  inventing a wait is worse than reporting the failure."
  [^Throwable e]
  (let [d (ex-data e)
        v (or (header-value (:headers d) "retry-after")
              ;; some providers put it in the body instead of the header, and the
              ;; body is already clipped and kept on the exception
              (some-> (re-find #"(?i)retry after (\d+) ?(?:s|sec|seconds)?" (str (:body d)))
                      second))]
    (when (and v (not (clojure.string/blank? (str v))))
      (let [s (clojure.string/trim (str v))]
        (if-let [n (re-matches #"\d+(?:\.\d+)?" s)]
          (long (* 1000 (Double/parseDouble n)))
          ;; an HTTP-date, e.g. `Wed, 21 Oct 2026 07:28:00 GMT`
          (when-let [t (try (java.time.ZonedDateTime/parse
                             s (java.time.format.DateTimeFormatter/RFC_1123_DATE_TIME))
                            (catch Throwable _ nil))]
            (max 0 (- (long (.toEpochMilli t)) (System/currentTimeMillis)))))))))

(defn rate-limited?
  "Is `e` a 429 — the ONE HTTP failure that is explicitly TRANSIENT?

  PUBLIC for the same reason as `retry-after-ms`: the loop's turn-level recovery
  asks this question too, and two spellings of “is it a 429” would drift.

  The docstring of `transient-read-failure?` says an HTTP error is never
  re-sent, and that is right for a 400 and a 401: the same request produces
  the same refusal. A 429 is different in kind — the provider says WHEN to come
  back (`Retry after 1 seconds`, measured), so re-sending it after that wait is
  the recovery the error itself describes.

  The status is checked, and NOT the message: a provider whose body mentions a
  rate limit inside a 500 is a failure, not a bucket."
  [^Throwable e]
  (when-let [d (ex-data (http-error e))]
    (= 429 (long (or (:status d) 0)))))

(defn- transient-read-failure?
  "Is `e` the kind of failure a RE-SEND of the same request can plausibly fix?

  True for a socket/read timeout, a connection reset or a broken pipe — the wire
  gave up, nothing was received. False for everything else, and deliberately so:
  an HTTP 400/401/429 is the request's fault (or the account's), and re-sending it
  produces the same answer more slowly.

  `http-error` is checked FIRST and answers false unconditionally: an HTTP failure
  is a refusal by the provider, and the request should not be re-sent."
  [^Throwable e]
  (let [msg (str (.getMessage e))]
    (boolean
     (and (not (http-error e))
          (or (instance? java.net.SocketTimeoutException e)
              (instance? java.net.ConnectException e)
              (instance? java.io.InterruptedIOException e) ; SocketTimeoutException's parent
              (instance? java.net.SocketException e)
              (instance? IOException e)
              (re-find #"(?i)read timed out|timed out|connection reset|broken pipe|connection closed"
                       msg))))))

(defn- stall-error
  "The diagnosable replacement for a bare `Read timed out`.

  The old message was seven words with no endpoint, no model, no elapsed time and
  no way forward, so the user's report was literally the text of the exception
  (`[grog] loop error: Read timed out`, 2026-10-22). Say what happened, where,
  for how long, and what to raise.

  An HTTP failure is NOT a stall and is passed through untouched — it already
  carries the provider's own words, and calling a 400 a timeout would be a new lie
  in place of the old one."
  [endpoint model ^Throwable cause {:keys [attempts retries frames partial-text
                                           started? elapsed-ms socket-timeout-ms]}]
  (if (http-error cause)
    cause
    (let [secs (fn [ms] (format "%.1fs" (/ (double (or ms 0)) 1000.0)))
          where (str endpoint " (model " (str model) ")")
          what (if started?
                 (str "the stream stalled MID-ANSWER — " frames " frame(s) arrived, then "
                      "the provider went quiet for " (secs socket-timeout-ms))
                 (str "the provider accepted the request but sent nothing for "
                      (secs socket-timeout-ms) " — a stall before the first token"))]
      (ex-info
       (str "LLM stream stalled: " what ", at " where ". "
            "Tried " attempts " time(s)" (when (pos? (long (or retries 0)))
                                            (str " (:llm :stream-retries " retries ")"))
            ", " (secs elapsed-ms) " elapsed. "
            (if (and started? (seq (str partial-text)))
              (str "The partial answer WAS kept — it is attached to this error as "
                   ":partial-text, so it is not lost.")
              "No answer text was received.")
            " To ride out a slow or flaky provider, raise :llm :socket-timeout-sec "
            "(currently " (long (/ (long (or socket-timeout-ms 0)) 1000)) "s) "
            "or :llm :stream-retries in grog.edn.")
       {:stalled? true
        :endpoint endpoint :model model
        :attempts attempts :retries retries
        :frames (long (or frames 0)) :started? (boolean started?)
        :partial-text (str partial-text)
        :elapsed-ms (long (or elapsed-ms 0))
        :socket-timeout-ms (long (or socket-timeout-ms 0))
        :cause-message (str (.getMessage cause))}
       cause))))

(defn stream-chat!
  "Run one chat completion with `messages`, streaming.

  Returns {:text :reasoning :tool-calls :malformed :usage :finish-reason}.
  Throws on a non-2xx answer, carrying the provider's own message — a failure
  must never look like an empty success.

  `:post` overrides the HTTP call (a fixture transport for tests/evals: hand it
  a canned SSE stream and the whole loop can run with no network).

  `:project-dir` is the project whose `context-debug/` directory receives a
  dump when `GROG_CONTEXT_DEBUG` is enabled. The dump is the exact JSON body
  sent to the provider, after compaction and tool schemas are included.

  `:socket-timeout-ms` (default 300s) is the READ timeout — how long a silent
  provider is tolerated before the attempt is abandoned. `:stream-retries`
  (default 2) is how many times an attempt that received NOTHING is re-sent.
  `:on-retry` is called with `{:attempt :retries :error :wait-ms}` so the caller
  can say out loud that a stall happened instead of the user seeing a 5-minute
  pause with no explanation — and `:rate-limited? true` when the wait was a 429's
  own `Retry-After`, which is a different thing to say.

  `:rate-limit-retries` (default 2) bounds how many times a 429 is re-sent using
  the provider's `Retry-After`. A 429 is the ONE HTTP error that is explicitly
  transient; every other non-2xx is thrown at once.

  `:cancel` (an atom of boolean, or `grok.cancel`'s `{:flag :stream}` map) makes
  the step STOPPABLE: when it goes true the in-flight read is closed, whatever
  arrived is returned with `:cancelled? true` / `:finish-reason cancelled`, and
  nothing is retried — a stop the user asked for is not a transient failure. See
  the cancellation section above `pump-sse!` for why this needs BOTH a per-line
  check and a watchdog thread."
  [{:keys [url key model messages tools temperature max-tokens
           on-delta on-reasoning post stream-usage? project-dir
           socket-timeout-ms stream-retries on-retry cancel rate-limit-retries]
    :or {stream-usage? true
         socket-timeout-ms default-socket-timeout-ms
         stream-retries default-stream-retries
         rate-limit-retries default-rate-limit-retries}}]
  ;; A NIL/blank url used to become the string "" here, so the endpoint was
  ;; "/chat/completions" and the provider call died with `no protocol:
  ;; /chat/completions` — a crash that names neither the missing config nor the
  ;; model. Fail loudly, at the top, naming the knobs (seen 2026-10-18).
  (when (str/blank? (str url))
    (throw (ex-info (str "no LLM url configured: the model '" (str model) "' has no provider endpoint. "
                         "Set :llm :url in grog.edn, pass --url, or pick a provider-qualified model "
                         "(e.g. \"openai/gpt-…\") so the provider catalogue supplies the url.")
                    {:model model :url url})))
  ;; A FRAGMENT IN THE BASE URL IS A WEB PAGE, NOT AN ENDPOINT. `#monitor` on a
  ;; provider host is a dashboard anchor; it is dropped when the request is sent,
  ;; so appending "/chat/completions" lands the POST on the BARE HOST — which
  ;; authenticates a logged-in browser, not an API key, and answers 401 "missing
  ;; or wrong API key". The key gets the blame and is never the problem. Say
  ;; WHERE the fragment came from before the endpoint is built, because once it
  ;; is built neither the url nor the error mentions it (seen 2026-11-10).
  (when-let [frag (try (some-> (java.net.URI. (str url)) .getRawFragment)
                       (catch Throwable _ nil))]
    (when (seq frag)
      (throw (ex-info (str "the LLM base url " (pr-str (str url)) " ends in \"#" frag "\", which is a "
                           "browser section anchor — not part of an API. The request would be sent to "
                           "the bare host and fail with 'missing or wrong API key' no matter how right "
                           "the key is. Use the endpoint root instead, e.g. "
                           "\"https://host/v1\" (drop the \"#" frag "\").")
                      {:model model :url (str url) :fragment frag
                       :reason :url-fragment}))))
  (let [endpoint (str (str/replace (str url) #"/+$" "") "/chat/completions")
        body (cond-> {:model model :messages (mapv ctx/wire-message messages) :stream true}
               (seq tools) (assoc :tools tools)
               temperature (assoc :temperature temperature)
               max-tokens (assoc :max-tokens max-tokens)
               stream-usage? (assoc :stream_options {:include_usage true}))
        retries (max 0 (long (or stream-retries 0)))
        ;; The cancel flag (nil when nobody can cancel this step) and the RESPONSE
        ;; CURRENTLY IN FLIGHT — the thing the watchdog closes. An atom because the
        ;; watchdog is another thread: the POST returns and `!live` is set while a
        ;; stop may land in either order.
        flag (cancel-flag cancel)
        !live (atom nil)
        ;; ONE ATTEMPT. Returns {:ok result} on success; on failure returns
        ;; {:error e :frames n :partial-text s :started? bool} — it does NOT
        ;; throw, because the retry decision needs to know WHETHER ANYTHING
        ;; ARRIVED, and an exception cannot carry that.
        attempt
        (fn []
          (let [!text (atom []) !reason (atom []) !tools (atom {})
                !usage (atom nil) !finish (atom nil)
                ;; FRAMES SEEN, and when the first one landed. This is the whole
                ;; retry policy in two atoms: 0 frames = nothing was received, so
                ;; re-sending the identical body cannot duplicate anything;
                ;; >0 frames = the user already watched an answer arrive, so a
                ;; retry would replay it.
                !frames (atom 0)
                !first-frame-ms (atom nil)
                t0 (System/currentTimeMillis)
                ;; DSML (DeepSeek) tool-call markup is stripped from the stream as
                ;; it arrives, so raw markup never reaches the client; captured
                ;; blocks are recovered into tool calls below if the provider sent
                ;; none.
                dsml-filt (dsml/make-filter)
                emit-text! (fn [s]
                             (when (seq s)
                               (swap! !text conj s)
                               (when on-delta (on-delta s))))
                fail (fn [e]
                       ;; FLUSH THE STRIPPER BEFORE REPORTING. The DSML filter holds
                       ;; back a short tail so an opening tag split across chunks is
                       ;; recognised — so at the moment of a stall up to ~32 chars of
                       ;; real answer are still inside it. Without this the partial
                       ;; text handed back on the error is silently short (measured:
                       ;; "the answer so far" came back as "the ans").
                       (let [tail (try ((:finish! dsml-filt))
                                       (catch Throwable _ ""))]
                         (when (seq tail) (emit-text! tail)))
                       {:error e
                        :frames (long @!frames)
                        :partial-text (apply str @!text)
                        :started? (some? @!first-frame-ms)
                        :elapsed-ms (- (System/currentTimeMillis) t0)})]
            (try
              (let [json-body (json/generate-string body)
                    _ (context-debug/maybe-dump! project-dir json-body)
                    resp ((or post http/post)
                          endpoint
                          {:headers (cond-> {"Content-Type" "application/json"}
                                      (seq key) (assoc "Authorization" (str "Bearer " key)))
                           :body json-body
                           :as :stream
                           :throw-exceptions false
                           :connection-timeout 15000
                           :socket-timeout socket-timeout-ms})
                    status (:status resp)
                    ;; PUBLISH THE LIVE RESPONSE so the watchdog can close it. Set
                    ;; before the first read: a stop that lands between the POST
                    ;; returning and this line is still caught, because `pump-sse!`
                    ;; checks the flag before its first read and because of the
                    ;; explicit check just below.
                    _ (reset! !live (:body resp))
                    ;; A STOP THAT ARRIVED DURING THE POST. The POST can return
                    ;; after the user pressed Stop (a slow connect), and then the
                    ;; watchdog has already closed the body — every read below
                    ;; would throw an IOException and be reported as a STALL,
                    ;; naming the wrong culprit. Stop wins over everything.
                    _ (when (cancelled? flag) (throw (ex-info "stopped" {:reason :cancelled})))]
                (if-not (and status (<= 200 status 299))
                  ;; An HTTP status is the REQUEST's fault, not the wire's: a 400
                  ;; or a 401 re-sent is the same 400 or 401, only later. Not
                  ;; retried — thrown with the provider's own words, as before.
                  ;;
                  ;; Those words go IN THE MESSAGE, not only in the ex-data. The
                  ;; client renders `(.getMessage e)`, so a 400 whose message was
                  ;; just "HTTP 400 from <url>" put the useful part — the provider
                  ;; saying WHICH tool schema it rejected — somewhere the user
                  ;; never sees. The body is already clipped to 2000 chars for
                  ;; exactly this purpose.
                  (let [raw (try (slurp (:body resp)) (catch Throwable _ "<body unreadable>"))
                        text (str raw)
                        ;; OpenAI-shaped errors carry the human sentence in
                        ;; error.message; prefer it when the body parses, else use
                        ;; the body itself. Clipped, because this goes in a line.
                        msg-detail (try (not-empty (str/trim (str (:message (:error (json/parse-string text true))))))
                                        (catch Throwable _ nil))
                        detail (subs (or msg-detail (str/trim text) "")
                                     0 (min 500 (count (or msg-detail (str/trim text) ""))))
                        ;; IS THIS A CONTEXT OVERFLOW? The one HTTP failure the
                        ;; loop can FIX rather than report: the prompt was too big
                        ;; for the model's window. It is parsed here, where the
                        ;; body and the status are both in hand, and carried on
                        ;; the exception so the loop can distill and re-send the
                        ;; SAME step instead of killing the turn. The provider's
                        ;; own ceiling, when it names one, is the best evidence
                        ;; about the real window that grog will ever get.
                        overflow (ctx/parse-overflow status (or detail text))]
                    (throw (ex-info (str "LLM call failed: HTTP " status " from " endpoint
                                         (when (seq detail) (str " — " detail)))
                                    (cond-> {:status status :endpoint endpoint :model model
                                             :body (subs text 0 (min 2000 (count text)))
                                             ;; THE PROVIDER'S HEADERS, so a 429's
                                             ;; `Retry-After` survives to the
                                             ;; retry loop. Without them the one
                                             ;; HTTP error that says WHEN to
                                             ;; come back is thrown away with
                                             ;; the response it arrived on.
                                             :headers (:headers resp)}
                                      overflow (assoc :overflow? true
                                                      :context-limit (:context-limit overflow)
                                                      :prompt-tokens (:prompt-tokens overflow))))))
                  (do
                    (pump-sse! (:body resp)
                               (fn [payload]
                                 (let [frame (try (json/parse-string payload true)
                                                  (catch Throwable _ nil))]
                                   (when frame
                                     ;; record WHEN the first frame landed; this
                                     ;; is what distinguishes a stall before any
                                     ;; output from one mid-answer, and only the
                                     ;; former may be retried.
                                     (compare-and-set! !first-frame-ms nil t0)
                                     (swap! !frames inc)
                                     (when-let [u (:usage frame)] (reset! !usage u))
                                     (when-let [ch (first (:choices frame))]
                                       (when-let [fr (:finish_reason ch)] (reset! !finish fr))
                                       (let [d (:delta ch)]
                                         (when-let [c (:content d)]
                                           (when (seq c)
                                             (emit-text! ((:push! dsml-filt) c))))
                                         (let [r (or (:reasoning d) (:reasoning_content d))]
                                           (when (seq r)
                                             (swap! !reason conj r)
                                             (when on-reasoning (on-reasoning r))))
                                         (doseq [tc (:tool_calls d)]
                                           (let [idx (:index tc)]
                                             (swap! !tools update idx
                                                    (fn [cur]
                                                      (-> (or cur {})
                                                          (cond-> (:id tc) (assoc :id (:id tc)))
                                                          (update :function
                                                                  (fn [f]
                                                                    (let [f (or f {})]
                                                                      (-> f
                                                                          (cond-> (get-in tc [:function :name])
                                                                            (assoc :name (get-in tc [:function :name])))
                                                                          (update :arguments
                                                                                  (fn [a] (str (or a "")
                                                                                               (or (get-in tc [:function :arguments]) ""))))))))))))))))))
                                         ;; THE PER-LINE STOP. One deref per line, and it is
                                         ;; what makes a stop take effect while frames ARE
                                         ;; arriving — no waiting for the watchdog to close
                                         ;; anything.
                                         (fn [] (cancelled? flag)))
                    ;; STOPPED? Return what arrived, labelled as the user's doing.
                    ;; BEFORE the tool-call assembly, on purpose: a half-received
                    ;; tool-call fragment is not a call the model made, and running
                    ;; it would act on truncated argument JSON. A stopped step
                    ;; therefore carries text only.
                    ;;
                    ;; BUT FLUSH THE STRIPPER FIRST, exactly as `fail` does. The DSML
                    ;; filter holds back a ~32-char look-back tail so an opener split
                    ;; across chunks is recognised — and the stop check runs on every
                    ;; line, so a stop almost always lands while the newest text is
                    ;; still inside that tail. Skipping the flush silently truncated
                    ;; the partial answer by up to 32 characters (measured
                    ;; 2026-11-13: 35 deltas streamed, `:text` came back EMPTY).
                    ;; The tail is real answer text, not markup, unless it opens a
                    ;; block — in which case `:finish!` files it as a block and
                    ;; returns nothing, which is right: half a tool call is not
                    ;; something to show or run.
                    (if (cancelled? flag)
                      (let [tail (try ((:finish! dsml-filt)) (catch Throwable _ ""))]
                        (when (seq tail) (emit-text! tail))
                        {:ok (cancelled-result {:text (apply str @!text)
                                                :reasoning (apply str @!reason)
                                                :frames @!frames
                                                :elapsed-ms (- (System/currentTimeMillis) t0)})})
                      (do
                    ;; flush whatever the stripper still holds (its look-back tail,
                    ;; and a block cut off mid-stream), then recover DSML if no
                    ;; STRUCTURED calls arrived.
                    (emit-text! ((:finish! dsml-filt)))
                    (let [{:keys [calls malformed]} (assemble-tool-calls @!tools)
                          text (apply str @!text)
                          ;; No STRUCTURED calls? Two text fallbacks, in order:
                          ;; DeepSeek's DSML markup (stripped from the stream
                          ;; above, captured here), then a bare JSON tool call —
                          ;; a weak model answering with literal
                          ;; `{"name": …, "arguments": …}` text. The last one is
                          ;; the reported failure: the JSON would otherwise be
                          ;; shown to the user AS the answer and nothing would run.
                          dsml-calls (let [blocks ((:blocks dsml-filt))]
                                       (when (dsml/dsml? blocks) (dsml/recover blocks)))
                          json-extract (when (and (empty? calls) (empty? dsml-calls))
                                         (json-tool/extract text))
                          calls (cond
                                  (seq calls) calls
                                  (seq dsml-calls) dsml-calls
                                  :else (:tool-calls json-extract))
                          ;; a recovered call IS the whole message — strip it from
                          ;; the text so the transcript shows the tool run, not the
                          ;; wire format.
                          text (if (seq (:tool-calls json-extract)) (:text json-extract) text)]
                      {:ok {:text text
                            :reasoning (apply str @!reason)
                            :tool-calls calls
                            :malformed malformed
                            :usage @!usage
                            :finish-reason @!finish
                            :frames (long @!frames)
                            :elapsed-ms (- (System/currentTimeMillis) t0)
                            ;; WHEN the first frame landed, measured from the
                            ;; request — not a flag but a DURATION, because the
                            ;; only way to report a token RATE that is not a lie
                            ;; is to subtract the wait for the first token from
                            ;; the total. Prompt processing is exactly that wait:
                            ;; a big prompt on a local server can spend 20s there,
                            ;; and counting it as "time spent producing tokens"
                            ;; makes a fast model look slow by an order of
                            ;; magnitude. nil when nothing arrived at all.
                            :first-frame-ms (some-> @!first-frame-ms (- t0))}}))))))
              (catch Throwable e (fail e)))))]
    (let [stop-watchdog (start-cancel-watchdog! flag !live)]
      (try
    (loop [n 1]
      (let [{:keys [ok error frames partial-text started? elapsed-ms]} (attempt)]
        (cond
          ok ok
          ;; RETRY ONLY WHAT A RETRY CAN FIX: a transient read/connection failure
          ;; that received NOTHING. Anything else is thrown immediately — a
          ;; retried 400 is still a 400, and a retried mid-stream stall would
          ;; re-send the answer the user already saw arrive.
          ;; A STOPPED STEP IS NEVER RETRIED, whatever the wire did on the way
          ;; out: closing the body ourselves makes it look exactly like a broken
          ;; pipe, and re-sending would ignore the stop and pay for the answer
          ;; again. The check is first for that reason.
          (cancelled? flag)
          ;; UNWRAPPED, like the `ok` branch above. `attempt` returns
          ;; `{:ok result}`, so a cancel observed HERE must return `result`
          ;; itself — returning `{:ok result}` gave every caller a map whose
          ;; `:text`, `:cancelled?` and `:finish-reason` were all nil, so a
          ;; stopped step arriving through this path (the blocked-read case,
          ;; which is the common one) reported itself as a nameless empty
          ;; answer instead of a cancel. Caught by scripts/cancel-test.clj.
          (cancelled-result {:text (str partial-text)
                             :frames (long (or frames 0))
                             :elapsed-ms (long (or elapsed-ms 0))})
          ;; A 429 IS THE ONE HTTP ERROR THAT IS EXPLICITLY TRANSIENT. Every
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
                                 :socket-timeout-ms (long socket-timeout-ms)}))))))
        (finally
          ;; ORDER MATTERS: stop the watchdog first (so it cannot close a body of
          ;; ours after we have moved on), then clear the slot. A stop that arrived
          ;; DURING this step was already reported by `attempt`/the loop above.
          (stop-watchdog)
          (reset! !live nil))))))
