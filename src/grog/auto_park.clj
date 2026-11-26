(ns grog.auto-park
  "A SESSION THAT NOBODY IS USING SHOULD NOT COST A THREAD.

  Parked sessions (see `grog.session-store`) proved a conversation can live on
  disk. This is the policy that decides WHEN to put one there: auto-park when a
  request has not been touched for a while AND no LLM return is in progress.

  WHAT COUNTS AS ACTIVITY. The clock is reset by anything that means a human or a
  model is engaged with this session:

    * a prompt was queued (`.take` off the queue)
    * a turn started or ended
    * a client attached to it (`resume`, `open`)
    * an approval or a question was asked or answered

  It is NOT reset by the record being written: that happens at every turn end, so
  using it as the clock would make a session look freshly used every time it
  finished a turn. `!last-active` is a separate timestamp on purpose.

  WHAT IT WILL NOT DO. It never parks a session that

    * is running a turn (there is work in flight),
    * is waiting on a human (status `:needs-input` — parking would hide the
      question, and the turn's blocking wait would then time out and reject,
      which is a decision made by a timer on the user's behalf),
    * has a client WATCHING it right now (a tab is open on it — closing a tab is
      the user's business, not the reaper's). A watch is an explicit I-am-looking
      at this by a client, NOT a subscriber count: the spine subscribes to every
      session it opens, so subscribers are always >= 1 and cannot tell a human's
      attention from the server's own bookkeeping.
    * has been waiting less than the threshold.

  THE TWO CLOCKS. `:idle-ms` is the plain inactivity threshold. A SECOND grace
  applies only to sessions with a watching client, because an open tab is
  what makes a long-idle session legitimate — you left it there on purpose. So an
  unwatched session is reaped at `idle-ms`, and a watched one only after it has
  ALSO gone unobserved for the grace period. One number to reason about, and a
  tab you are looking at never disappears under you.

  WHERE IT RUNS. A daemon thread inside the spine (`start!`), because the policy
  belongs to the process that owns the sessions — a client should not be able to
  decide that a session it is not even connected to gets unloaded. A tick that
  throws must not kill the reaper: the whole point is that it keeps watching."
  (:require [clojure.string :as str]))

(def ^:private default-idle-ms
  "An hour. Long enough that leaving a session working while you go to lunch is
  fine, short enough that a bank of forty agents is not forty idle threads by
  evening."
  (* 60 60 1000))

(def ^:private default-grace-ms
  "How long past `idle-ms` a WATCHED session must also have been unobserved."
  (* 15 60 1000))

(def ^:private tick-ms
  "How often to look. Cheap: a scan of the live session registry's timestamps."
  30000)

(defn- sessions-cfg
  "The `:sessions` map from grog.edn, or {}. Resolved lazily through
  `requiring-resolve` so this namespace does not drag the whole config loader
  into a test that only wants `tick!`."
  []
  (try (get-in ((requiring-resolve 'grog.config/grog)) [:sessions])
       (catch Throwable _ {})))

(defn idle-ms
  "The inactivity threshold. `:sessions :auto-park-idle-ms` (or the minutes form
  `:auto-park-idle-min`). Absent → the default. **`0` disables auto-park**, which
  is how a user says NEVER park my sessions — so 0 is meaningful and must not
  be confused with absent."
  []
  (let [cfg (sessions-cfg)
        ms (:auto-park-idle-ms cfg)
        mins (:auto-park-idle-min cfg)]
    (cond
      (number? ms)  (long ms)                              ; 0 = disabled, on purpose
      (number? mins) (long (* 60 1000 (long mins)))
      :else         default-idle-ms)))

(defn grace-ms []
  (let [g (:auto-park-grace-ms (sessions-cfg))]
    (if (number? g) (long g) default-grace-ms)))

(defn enabled? [] (pos? (idle-ms)))

(defn parkable?
  "Should `s` (a session registry map from `grog.client.loop`) be parked NOW?

  Every clause here is a refusal to act on incomplete information: a turn in
  flight, a prompt queued but not yet started, a human being waited on, a client
  watching, or too little quiet.

  A QUEUED PROMPT COUNTS AS WORK IN FLIGHT, and this is the case that made
  BACKGROUNDING A TAB A LIE. `:running?` only becomes true once the worker has
  taken the prompt off the queue and started the turn (see
  `chat/chat-worker!`) — so between a send and the turn actually starting the
  session reports `:parked` and an idle timestamp, and a reaper tick inside that
  window unloads a session the user has just asked to work. Detaching a tab is
  exactly that window: the client unwatches and sends in the same breath. The
  DEPTH of the queue is the answer, and it needs no status flag to agree.

  `:queued` is that depth, summarised by the caller rather than handed over as a
  queue: nothing here reads a session's live state, which keeps this a pure
  decision a test can state outright."
  [{:keys [record-status last-active watchers queued] :as s} now idle-ms* grace-ms*]
  (let [status (when record-status (record-status))
        ;; WATCHERS, not subscribers: see `grog.client.loop`'s `!watchers`.
        watched? (pos? (long (or watchers 0)))
        quiet-for (when-let [la last-active] (- (long now) (long la)))
        threshold (+ (long idle-ms*) (if watched? (long grace-ms*) 0))]
    (cond
      (nil? quiet-for) false                       ; unknown → do nothing
      (= :running status) false                    ; work in flight
      (pos? (long (or queued 0))) false            ; a prompt queued, not yet started
      (= :needs-input status) false                ; a human is being waited on
      (< quiet-for threshold) false                ; not quiet long enough
      :else true)))

(defn tick!
  "One pass. `sessions` is a fn returning the live registry maps; `park!` is a fn
  of one id. Returns the ids parked.

  Split out from the thread so it can be tested without waiting an hour."
  [sessions park! & {:keys [now idle grace] :or {now (System/currentTimeMillis)}}]
  (let [idle* (or idle (idle-ms))
        grace* (or grace (grace-ms))]
    (if-not (pos? (long idle*))
      []
      (->> (sessions)
           (filter #(parkable? % now idle* grace*))
           (keep (fn [s]
                   (let [id (:id s)]
                     (try (park! id)
                          ;; the park fn returns {:ok …}; a refusal (someone
                          ;; attached between the scan and the act) is not an
                          ;; error, just not-this-time
                          id
                          (catch Throwable e
                            (.println System/err (str "[grog-auto-park] " id ": "
                                                      (.getMessage e)))
                            nil)))))
           vec))))

(defn start!
  "Run the reaper on a daemon thread. Returns the Thread.

  `poll-ms` exists for tests and for an operator who wants a tighter loop; the
  default is cheap. Every failure is swallowed and logged — a reaper that dies
  on one bad session stops reaping the other thirty-nine, silently."
  [sessions park! & {:keys [poll-ms] :or {poll-ms tick-ms}}]
  (doto (Thread.
         (fn []
           (loop []
             ;; re-read the thresholds every tick: a user editing grog.edn to
             ;; turn this off should not have to restart the spine.
             (try (tick! sessions park!)
                  (catch Throwable e
                    (.println System/err (str "[grog-auto-park] tick failed: "
                                              (.getMessage e)))))
             (Thread/sleep (long poll-ms))
             (recur))))
    (.setName "grog-auto-park")
    (.setDaemon true)
    (.start)))