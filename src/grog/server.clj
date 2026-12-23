(ns grog.server
  "grog-server — headless JSON-RPC 2.0 endpoint over stdio AND a Unix-domain
  socket.

  Transport is NDJSON: one JSON object per line; requests/responses on the
  inbound/outbound channel, server-initiated notifications broadcast to every
  attached client. The server runs the FULL local stack (ECA child, MCP,
  projects, keys, locks) through `grog.client.local`; the thin clients hold
  none of it.

  Two transports, one hub:

    stdio        — a client spawns this process as a child and speaks over its
                   stdin/stdout (how the desktop app runs it).
    unix socket  — `GROG_SERVER_SOCKET` (or `$XDG_RUNTIME_DIR/grog-$USER.sock`)
                   is bound and MANY clients may attach at once. Notifications
                   fan out to all of them; responses go only to the caller.

  The socket is bound best-effort in stdio mode too, so a client that spawned a
  server can also host another. A bind failure (another server already owns the
  path) is logged, never fatal.

  Client -> server methods (params keywordized JSON objects):

    open            {:project ..}                       -> session snapshot (with :id)
    close           {:id ..}                            -> nil
    sessions        {}                                  -> [snapshot ..]
    projects        {}                                  -> [{:name .. :description ..} ..]
    session         {:id ..}                            -> snapshot | nil
    connect         {:id ..}                            -> nil  (spawns the ECA child)
    prompt          {:id .. :text ..}                   -> nil  (queued on the worker)
    steer           {:id .. :text ..}                   -> nil
    stop            {:id ..}                            -> nil
    answer          {:id .. :approval-id .. :decision ..} -> nil
    set-model       {:id .. :model .. :source? .. :global? .. :url? ..} -> nil
                                        (:source is the picker PLACE —
                                        `local`/`remote` — resolved against the
                                        transport so an id is qualified against
                                        that provider, never mistaken for a
                                        native provider of the same name.
                                        PER SESSION by default: the pick changes
                                        the session named in `:id` and nothing
                                        else. `:global true` is the make-this-
                                        the-default action and is the ONLY way
                                        a pick writes grog.edn's `:llm :model`.)
    set-trust       {:id .. :on ..}                     -> nil
    providers       {}                                  -> {:providers [catalogue ..]
                                                            :current {:url .. :provider .. :port ..}
                                                            :info {:url :model :provider
                                                                   :port :sources :recents}}
                                        the shipped provider catalogue (grog.providers)
                                        plus the current transport and recents.
    set-provider    {:id? .. :url? .. :port? .. :model? ..}
                                                        -> {:url .. :model ..
                                                            :restart-required true}
                                        write the transport url (+ sample :model)
                                        for a catalogue :id (or an explicit :url).
                                        :port repoints a LOCAL entry at the port
                                        the user runs it on (two Strata launches).
                                        GLOBAL change, applied on the NEXT start.
    recents         {}                                  -> [{:url .. :model .. :provider ..} ..]
                                        the LRU shortlist, newest first
    forget-recent   {:url .. :model ..}                 -> nil
    choices         {}                                  -> {:choices [{:name .. :url ..
                                                                        :model .. :provider ..
                                                                        :port .. :current? ..
                                                                        :label ..} ..]
                                                            :templates [baked-in ..]
                                                            :current {slot-info}}
                                        EVERY model the user can pick BY NAME:
                                        `:llm :choices` (what the dialog writes)
                                        with the legacy `:llm :profiles` folded
                                        in. No network on a plain read.
    save-choice     {:name .. :url? .. :model? .. :renamed-from? ..}
                                                        -> {:choice .. :choices [..]
                                                            :renamed-from ..}
                                        create/replace a named model. The name is
                                        the key; the url is free text the user
                                        owns. `:renamed-from` names the row this
                                        edit STARTED as, so changing a row's name
                                        retires the old row instead of leaving a
                                        duplicate behind. Validation failures come
                                        back as a server error whose MESSAGE is
                                        the sentence to show in the form.
    seed-choice     {:template <catalogue id|url> :name? ..}
                                                        -> {:choice .. :choices [..]}
                                        create one from a BAKED-IN endpoint: the
                                        template fills the URL, grog reads the
                                        model id off the running server, and the
                                        name defaults to the endpoint (port
                                        suffix when it is not the default port).
    clone-choice    {:name .. :as ..}                   -> {:choice .. :choices [..]}
                                        CLONE an existing choice under a new name:
                                        same endpoint, same model id, the new name
                                        written to `:llm :choices`. Nothing switches
                                        — the live choice is untouched — so the new
                                        name appears in the list with a NEW button
                                        rather than a Start. Refuses (server error,
                                        whose message is the sentence to show) when
                                        the name is not usable, is taken, or names
                                        no existing choice. A per-endpoint API key
                                        is deliberately not cloned: keys come from
                                        the OS keyring, so the clone authenticates
                                        identically without one.
    remove-choice   {:name ..}                          -> {:choices [..]}
    choice-probe    {:name ..}                          -> {:reachable? .. :models [..]
                                                            :context-window ..}
                                        ask that choice's endpoint what it serves
                                        (also broadcast as `choice`)
    pick-choice     {:name ..}                          -> {:url .. :model .. :name ..}
                                        resolve a NAME to the [url model] a pick
                                        needs; the caller then sends `set-model`,
                                        so the write path stays in one place
    models          {:source? .. :force? .. :url? ..}   -> {:local [..]
                                                            :remote [..]
                                                            :loading [..]}
                                                          or {:url .. :models [..]
                                                              :loading ..}
                                        the model catalogue. Answers from cache;
                                        an uncached (or :force'd) source is
                                        fetched on a BACKGROUND thread and
                                        arrives later as a `models` notification,
                                        so a slow network never blocks this
                                        request loop. `:source` is a PLACE
                                        (local or remote); `:url` browses a
                                        saved choice's OWN endpoint without
                                        repointing the live transport.
    answer-question {:question-id .. :result ..}        -> nil
    projects        {}                                  -> [{:name .. :description ..} ..]
    create-project  {:name .. :description ..}          -> nil
    delete-project  {:name .. :confirm? ..}              -> {:deleted true :name ..}
                                                           or {:deleted false :error ..}
                                        REMOVES a project's directory from disk.
                                        The ONE destructive project operation, so
                                        it is the one that needs `:confirm true`
                                        from the caller (the GUI's confirm
                                        button); without it nothing is deleted.
                                        `/project rm <name>` is the same
                                        operation from the command line.

  `open` is IDEMPOTENT PER PROJECT: if a session for that project already
  exists it is returned as-is, so every client shares the one session the server
  owns. Creating a second session for a project would double the ECA child and
  the working set for no reason.

  Server -> client notifications (broadcast):

    event    {:sessionId .. <stamped envelope keys>}  a stamped grog.chat
                                        envelope tagged with the session id
    question {:sessionId .. :question-id .. :prompt .. :options .. :allowFreeform? ..}
                                        asked via chat/askQuestion; the ECA
                                        reader waits up to `question-timeout-ms`
                                        for answer-question, then cancels — the
                                        wire version of the local wedge-safety
                                        rule (a missing client can't hang a turn)
    models   {:slot .. :source .. :models [..]}  a background model-catalogue
                                        refresh completing (see `models` above —
                                        the slot says which picker to fill)
    running  {:sessionId .. :value ..}  a turn STARTED or FINISHED. The server
                                        owns the turn lifecycle; clients use
                                        this for the busy indicator (tab dot /
                                        status bar) instead of inferring it.

  stdout is the RPC channel in stdio mode: on startup the Clojure process
  streams are redirected to stderr so no stray println can corrupt the stream.
  In socket mode stdout is free, and everything (logs included) goes to stderr."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [grog.chat :as chat]
            [grog.bootstrap :as bootstrap]
            [grog.client :as client]
            [grog.client.loop :as loop-client]
            [grog.config :as config]
            [grog.auto-park :as auto-park]
            [grog.endpoint :as endpoint]
            ;; The fan-out lives in its own namespace so a transport is a
            ;; REGISTRATION rather than a signature change. Re-exported below.
            [grog.hub :as hub]
            [grog.registry :as registry]
            [grog.docs :as docs]
            [grog.mcp-http :as mcp-http]
            [grog.mcps :as mcps]
            [grog.models :as models]
            [grog.projects :as projects]
            [grog.providers :as providers]
            [grog.reap :as reap]
            [grog.session-store :as session-store]
            [grog.soul :as soul]
            [grog.version :as version]
            [grog.wire :as wire])
  (:import (java.io BufferedReader BufferedWriter File InputStreamReader
                    OutputStreamWriter PrintWriter)
           (java.net StandardProtocolFamily UnixDomainSocketAddress)
           (java.nio.channels Channels ServerSocketChannel SocketChannel)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files Paths)
           (java.sql Connection DriverManager ResultSet)
           (com.github.javakeyring Keyring)))

(def ^:private question-timeout-ms
  "Bound on the ECA reader wait for a remote chat/askQuestion answer:
  wedge-safety over the wire."
  600000)

(defn- jni-selftest
  "Exercise the two JNI-backed libraries the server links but no normal RPC
  reaches: sqlite-jdbc (org.sqlite.JDBC loads a native lib on first connection)
  and java-keyring (com.github.javakeyring, JNA -> OS secret service).

  Exposed as the `debug/jni` method so a freshly built (native) image can prove
  its JNI works instead of failing at first real use. JSON-serialisable map.

  The sqlite check earns its place even though the store is no longer SQLite:
  the ONE thing that still reads a legacy `mem.db` is the migration
  (`grog.kv-store/legacy-rows`), and a native image whose JNI is broken would
  fail there — where it matters most, on the one upgrade that cannot be
  retried from a clean state."
  []
  {:sqlite
   (try
     (Class/forName "org.sqlite.JDBC")
     (with-open [^Connection c (DriverManager/getConnection "jdbc:sqlite::memory:")]
       (let [st (.createStatement c)]
         (.execute st "create table t(x integer)")
         (.execute st "insert into t values (42)")
         (let [^ResultSet rs (.executeQuery st "select x from t")]
           (when (.next rs) {:ok true :value (.getInt rs 1)}))))
     (catch Throwable e {:error (str (class e) ": " (.getMessage e))}))

   :keyring
   (let [f (future
             (try
               (with-open [^Keyring kr (Keyring/create)]
                 {:ok true :llm-key-present (some? (.getPassword kr "grog" "LLM_API_KEY"))})
               (catch Throwable e {:error (str (class e) ": " (.getMessage e))})))]
     (deref f 5000 {:error "timeout (keyring backend did not respond)"}))})

(defn- log! [& xs]
  (binding [*out* *err*]
    (apply println xs)))

(defn- reload-config!
  "Re-read grog.edn after a model/transport save so the change is LIVE (the next
  turn resolves the new endpoint) instead of waiting for a restart. Best
  effort — a bad config edit must not fail the RPC."
  []
  (try (config/reload!) (catch Throwable _ nil)))

;; --- stdout writer ---------------------------------------------------------

(defn- out-writer
  "Buffered NDJSON writer on stdout."
  ^java.io.Writer []
  (java.io.PrintWriter. (java.io.BufferedWriter.
                         (java.io.OutputStreamWriter. System/out "UTF-8"))))

(defn- write-line!
  "Write one JSON-RPC object as a line. Locking on the writer keeps
  interleaved notifications atomic — a partial line would poison the stream."
  [^java.io.Writer w obj]
  (locking w
    (.write w ^String (json/generate-string obj))
    (.write w "\n")
    (.flush w)))

(defn- notify!
  [^java.io.Writer w method params]
  (write-line! w {:jsonrpc "2.0" :method method :params params}))

;; --- connection hub --------------------------------------------------------
;;
;; One hub per server process. Every attached transport (stdio writer, one writer
;; per socket connection, and the web client's SSE bridge) registers here.
;; Notifications broadcast to all of them; request responses are written straight
;; back to their origin.
;;
;; THE HUB LIVES IN `grog.hub`, NOT HERE. It used to be a private function in this
;; namespace, which meant `broadcast!` had to be threaded as an argument through
;; every call level that emits a notification — and that adding a transport meant
;; changing every one of those signatures. `grog.hub` makes a transport a
;; REGISTRATION instead.
;;
;; Re-exported under the same names so the existing call sites and the web layer's
;; var-derefs (`@#'grog.server/make-hub`) keep working. The var-deref is
;; deliberate: `grog.web` reaches the hub through THIS namespace rather than
;; requiring `grog.hub` directly, so there is one place the hub is named.

(def make-hub
  "A fresh fan-out hub. See `grog.hub/make-hub`."
  hub/make-hub)

(defn conn-token!
  "The token THIS connection must present, or nil when the transport is already
  authenticated by its own means.

  WHY IT IS PUBLIC. `handle-request` reads `*conn-token*`, and a dynamic var can
  only be bound by code that can SEE it. The web layer serves the same spine and
  has to bind it per request, or the var stays nil and `auth-error` returns nil —
  which admits EVERY request. That is not a hypothetical: it was the actual state
  of `grog.web` until this var was exported, and it made the token argument
  decorative."
  []
  (endpoint/static-token))

;; --- console publisher -----------------------------------------------------
(def ^:private ^Class char-array-class
  "Class of a primitive char array - `write(char[])` is the third one-arg
  overload a Writer proxy cannot tell apart from the others."
  (Class/forName "[C"))

(defn- console-publisher
  "Server-side stand-in for the GUI's console-writer: buffers *out*/*err*
  output for one turn and emits it as a `:line` event on flush/close, so slash
  command output lands in the remote transcript through the stream."
  ^java.io.Writer [state-atom]
  (let [sb (StringBuilder.)
        emit! (fn []
                (let [s (str sb)]
                  (.setLength sb 0)
                  (when-let [state @state-atom]
                    (when (seq (str/trim s))
                      (chat/publish! state {:type :line :text s})))))]
    (proxy [java.io.Writer] []
      (write
        ;; java.io.Writer has TWO one-arg overloads - write(int c) and
        ;; write(String s) - and a proxy dispatches on ARITY alone, so the int
        ;; has to be decoded by hand. Clojure's println separates its arguments
        ;; with write(32): with the naive (str x) every multi-arg println in a
        ;; slash command reached the transcript with the separator rendered as
        ;; the literal text "32" (e.g. "·  32BRAVE_SEARCH_API32— 32Brave …").
        ([x]
         (.append sb (cond
                       (integer? x) (char (int x))
                       (string? x) ^String x
                       (instance? char-array-class x) (String. ^chars x)
                       :else (str x))))
        ([x off len]
         (.append sb (if (string? x)
                       (subs ^String x (int off) (int (+ (long off) (long len))))
                       (String. ^chars x (int off) (int len))))))
      (flush [] (emit!))
      (close [] (emit!)))))

;; --- sessions --------------------------------------------------------------

(defn- session-by-project
  "The LIVE session for `project`, or nil. Sessions are server-global, so an
  attaching client finds the one already running.

  LIVE ONLY, and that is the whole correctness of this function.
  `client/sessions` returns live sessions AND parked records read off disk, so
  the original version found a PARKED session for the project and handed its
  snapshot straight back from `open` — with no session in memory and no
  subscription wired. The client got an id it could never prompt, and the tab
  looked open and died on the first message. (Caught by
  scripts/spine-bank-test.clj: `open` on a project whose previous session had
  been auto-parked returned a parked row.)

  A parked session for the project is resumed explicitly, by ID, through the
  `resume` RPC — which is what the client's own resume path already does. `open`
  means give me a working session, and a record on disk is not one."
  [project]
  (some #(when (and (= (str project) (str (:project %)))
                    ;; `:live?` is what separates an in-memory session from a
                    ;; record read off disk — see the `sessions` adapter method.
                    (true? (:live? %)))
           %)
        (client/sessions)))

(defn- live-session-ids-for
  "The ids of the LIVE sessions belonging to `project`, or [].

  Used by `delete-project`, which removes the project's directory — its session
  RECORDS with it. A live session left in the spine's registry after that is a
  conversation whose record no longer exists: it answers one more turn and then
  fails on the next resume or relaunch, which reads as a lost conversation
  rather than a deleted project. Killing them with the directory keeps memory
  and disk saying the same thing."
  [project]
  (->> (client/sessions)
       (filter #(and (= (str project) (str (:project %)))
                     (true? (:live? %))))
       (mapv :id)))

(defn- project-in-use?
  "True when someone is LOOKING at a live session in `project` — a tab has it
  open, because `watch` is how a client says which session it is showing.

  This is the spine's version of the picker's disabled ✕. The picker knows which
  project holds the tab you are typing in, but it is one of several clients and
  its db can be behind; the spine has the authoritative signal, and the two must
  agree, or a row that looks deletable fails after the click. The CLI has no
  watchers at all — there the process-global active project is the answer.

  A PARKED session is not in use: it has no tab, which is the whole point of
  parking it, and a project you have put down must still be deletable."
  [project]
  (let [p (str project)]
    (or (= p (str (projects/project-name)))
        (boolean (some #(and (= p (str (:project %)))
                             (pos? (long (or (:watchers %) 0))))
                       (loop-client/live-sessions))))))

(defn- wire-forwarder!
  "Subscribe `id`'s event stream to `broadcast!`, so its output reaches clients.

  `questions` is the server-global registry of pending chat/askQuestion
  promises, keyed by the question id that goes out on the wire; the reader thread
  blocks (inside the subscriber) on the promise until `answer-question` arrives
  or `question-timeout-ms` elapses.

  WHY THIS IS A FUNCTION. It used to live inline in `open-session!`, so only a
  session created by `open` was ever wired. A RESUMED session — the restore path,
  and the one a relaunch takes for every tab — was left with a subscriber set of
  ZERO: its events reached no client at all, so a restored tab was connected,
  promptable, and silently mute (measured: `open` → 1 subscriber, `resume` → 0).
  Both paths must wire the same forwarder, so it lives here and both call it."
  [broadcast! questions id]
  (client/subscribe!
   id
   (fn [ev]
     (if (= :question (:type ev))
       (let [qid (str (java.util.UUID/randomUUID))
             answer-fn (:answer ev)
             p (promise)]
         (swap! questions assoc qid p)
         (broadcast! "question"
                     (assoc (dissoc ev :answer)
                            :sessionId id
                            :questionId qid))
         (let [res (deref p question-timeout-ms ::timeout)]
           (swap! questions dissoc qid)
           (answer-fn (if (= ::timeout res)
                        {:cancelled true :answer nil}
                        res))))
       (broadcast! "event" (assoc ev :sessionId id))))))

(defn- open-session!
  "open + wire the broadcast event forwarder. The console publisher resolves the
  state lazily through the :on-state hook (open! creates the state)."
  [broadcast! questions {:keys [project]}]
  (let [st (atom nil)
        opened (client/open! {:project project
                              :on-state (fn [state] (reset! st state))
                              :console (fn [] (console-publisher st))})
        id (:id opened)]
    (wire-forwarder! broadcast! questions id)
    (client/session id)))

(defn- session-reply
  "The snapshot a client gets for a session it ASKED FOR — from `open` and from
  `resume` alike, which is the point: they are one answer on the wire.

  WHY IT IS ONE FUNCTION. `open` and `resume` returned different shapes for the
  same session, and the renderer had already been bitten by that once: `resume`
  was given `:messages-count` (deliberately — the tab's replay gate needs it)
  and `open` was not. So `open` on a project whose session was already awake
  returned no count, the gate said there was nothing to paint, and `history`
  was never asked for — a blank tab over a full conversation. Measured:
  `open` on a live session → `messages-count: nil`, `history` → 4054 messages.

  `:messages-count` comes from the RECORD, not from `client/session`: that is a
  live snapshot (`chat/snapshot`) with no message list. The no-record case is
  left out rather than reported as zero — nought and unknown are different
  claims, and only the second should be silent."
  [sid]
  ;; THE RECORD SUPPLIES THE COUNT, and the LIVE conversation is the fallback.
  ;; A session in the middle of its FIRST turn has messages in memory and no
  ;; record yet — the record is written at a turn's end — so a count taken from
  ;; disk alone would call that conversation empty and the tab would open blank.
  ;; `history` is that same in-memory list for a live session (`!messages`),
  ;; and the record for a parked one, so the fallback costs nothing worth
  ;; counting: nothing here is fetched.
  (let [n (try (if-let [rec (session-store/find-record sid)]
                 (count (:messages rec))
                 (count (client/history sid)))
               (catch Throwable _ nil))]
    (merge (client/session sid) (when (number? n) {:messages-count n}))))

(defn- revive!
  "Bring an auto-parked session back, because a client just used it.

  THE BUG THIS EXISTS FOR. Auto-park unloads an idle session from memory and
  leaves its record on disk — by design, and it is a good design. What was
  missing is the OTHER half: nothing told the client. A tab left open past the
  idle threshold kept its id and its watch count for a session the spine had
  already forgotten, so the next thing typed was answered with
  `grog.client.loop: unknown session` — an internal-sounding error that reads as
  a dead conversation rather than a parked one. Measured against a real spine
  (scripts/repro-unknown-session.clj): parked at ~t+45s, prompt refused at
  t+80s, record intact, `resume` on the same id succeeds.

  So a parked session is not an error, it is ASLEEP, and using it wakes it. This
  is the one place that knows how to do that, and it reuses `resume` — the same
  path the sessions dialog and a relaunch take — rather than growing a second
  way to rebuild a session.

  It returns `{:id … :resumed? true}` on success and nil when there is no record
  at all (a genuinely unknown id must still fail: inventing a session for a typo
  would hide the real problem).

  WIRING IS NOT OPTIONAL. `resume` builds a NEW in-memory session, so it has no
  event forwarder and no client watching it; both are re-established here, or
  the revived tab would be connected, promptable and silently mute."
  [broadcast! questions id]
  (when-let [rec (try (session-store/find-record id) (catch Throwable _ nil))]
    (let [r (client/resume! id)]
      (when (:resumed? r)
        (wire-forwarder! broadcast! questions (:id r))
        ;; the client's watch was on the session that went to sleep; the reaper
        ;; reads the watch count of the LIVE session, so restore it or a revived
        ;; tab is reaped again on the next tick.
        (try (client/watch! (:id r)) (catch Throwable _ nil))
        (log! "[grog-server] revived parked session" (:id r)
              "for project" (:project rec))
        ;; SAY IT IN THE TAB. The revive is silent by design (the user's next
        ;; keystroke just works), but a conversation that was unloaded and
        ;; reloaded is a fact worth one line — otherwise the transcript has a
        ;; gap nobody can explain, and "did I lose anything?" is unanswerable.
        (try (broadcast! "revived" {:sessionId (:id r)
                                    :project (:project rec)
                                    :messages-count (count (or (:messages rec) []))})
             (catch Throwable _ nil)))
      r)))

(def ^:private session-methods
  "The methods that ACT ON a session, and so must find it awake.

  READS ARE NOT IN HERE, AND THAT IS THE POINT. `history` and `session` both
  serve an ASLEEP session perfectly well — `history` reads the record off disk
  and `session` summarizes it — so waking on a read would defeat the whole
  purpose of a COLD restore: a client that reopens its tabs on launch must be
  able to paint them from disk without turning every one of them into a live
  session. Putting `history` here made restoring ten tabs load ten sessions.

  Deliberately absent: `resume` (it is the revive path itself), `park` and
  `close` (asking to put a session down must never wake it), `destroy` (it is
  deleting the record — reviving first would be absurd), and `watch`/`unwatch`
  (a watch on a session that is asleep answers 0 by design; the client is
  switching tabs and must not be able to force a load)."
  #{"prompt" "steer" "connect" "set-model" "set-trust" "save-image"})

(defn- ensure-live!
  "If `method` acts on a session that auto-park has unloaded, wake it first.

  This is the automatic half of the fix for `unknown session`: the user does not
  have to know a session was parked, or press anything, to keep typing in a tab
  they left open. Returns the revive result (or nil when nothing was needed)."
  [broadcast! questions method params]
  (let [id (:id params)]
    (when (and (contains? session-methods (str method))
               (some? id)
               (not (loop-client/live? id)))
      (revive! broadcast! questions id))))

;; --- request handling ------------------------------------------------------

(def ^:private local-url-re
  #"(?i)(localhost|127\.0\.0\.1|\[::1\]|0\.0\.0\.0)")

(defn- grog-llm-ready?
  "True when GROG ITSELF has a usable brain: a model AND a URL are configured,
  and a key is available from something grog owns.

  A key counts if it resolves in grog's own secret store (the OS keyring), or
  the endpoint is local (no key needed). ECA's OWN config is deliberately NOT
  consulted: onboarding exists to
  set up GROG's secret store, so a fresh grog whose only key lives in ECA's
  config (which a reset or a config-home wipe does NOT touch) must still read as
  unconfigured and show the 'Job 1' steps — otherwise the user is never told
  where grog's own credentials go.

  Without a model or URL, no turn can work at all — that is the real 'Job 1'.
  Every accessor is wrapped: `llm-url`/`eca-model` THROW when unset, and
  `llm-api-key` may consult the OS keyring. This must never throw."
  []
  (let [url   (try (some-> (config/llm-url) str str/trim not-empty) (catch Throwable _ nil))
        model (try (some-> (config/eca-model) str str/trim not-empty) (catch Throwable _ nil))]
    (boolean
     (and url model
          (or (try (some-> (config/llm-api-key) str str/trim not-empty) (catch Throwable _ nil))
              (boolean (re-find local-url-re (str url))))))))

(defn- bootstrap-info
  "The `:bootstrap` block the client needs to decide between the onboarding page
  and the normal splash.

  `:needed?` is true when THIS launch wants onboarding — a fresh install (no
  projects) or an explicit request (the reset marker, or the first-run config
  seed), tracked by `grog.bootstrap/onboarding-wanted-this-session?`. It is NOT
  simply 'no LLM reachable': a returning user whose key lives only in ECA's
  config must not be re-onboarded on every launch.

  `:configured?` reports whether GROG ITSELF has a brain (a grog-side key or a
  local endpoint — see `grog-llm-ready?`), so the landing shows the real 'Job 1'
  steps when grog's own credentials are missing, even if ECA's untouched config
  could still reach a model. `:docs-dir` lets the offline page point at the
  shipped docs."
  []
  (let [configured? (grog-llm-ready?)]
    {:needed? (bootstrap/onboarding-wanted-this-session?)
     :configured? configured?
     :docs-dir (some-> (docs/docs-dir) .getPath)
     ;; the MCP servers grog ships, so the onboarding page can list what is
     ;; available and what might be worth setting up. Curated + file-checked —
     ;; see grog.mcps (no secret-store probes on this path).
     :mcps (mcps/available)}))

(defn- open-reply!
  "The snapshot `open` answers with: the session's own, plus everything a client
  needs to draw a window around it.

  `snap` is already wired for events — `session-by-project` returns a LIVE
  session (which `open-session!` wired when it made it) and `open-session!`
  wires the one it opens, so nothing here may skip that."
  [broadcast! questions project]
  (let [snap (or (session-by-project project)
                 (open-session! broadcast! questions {:project project}))]
    ;; Remember the SELECTED project as last-used — the deterministic signal
    ;; that survives a relaunch (and a crash). An explicit close refines it via
    ;; `disconnect-fn!`; a shutdown does not (see the guard).
    (when-let [p (some-> (:project snap) str str/trim not-empty)]
      (projects/note-switch! p))
    ;; Onboarding is tied to the getting-started project: opening any OTHER
    ;; project ends it for this launch (so a user who moves on, or a returning
    ;; daemon, is not dragged back to the landing). Do this BEFORE
    ;; `bootstrap-info`, so this snapshot reflects the decision.
    (bootstrap/note-opened-project! (:project snap))
    ;; banner = the startup snark line; the renderer seeds it as the first
    ;; transcript line. :version rides along so every client can show which
    ;; build it is talking to (nil when the running spine carries no build
    ;; stamp).
    (merge (session-reply (:id snap))
           snap
           {:banner (soul/startup-snark-line)
            :version (version/label)
            ;; the model picker's state: transport, model, provider, sources,
            ;; recents. `:model-slots` is kept as a key so an older client
            ;; still finds it.
            :model-slots {:big (models/slot-info :big)
                          :small (models/slot-info :small)}
            :model-info (models/slot-info nil)
            :model-sources (models/model-sources)
            :recents (try (config/recents) (catch Throwable _ []))
            ;; whether an LLM is actually reachable (else the client shows the
            ;; Job 1 onboarding page) + where the docs are.
            :bootstrap (bootstrap-info)})))

(def ^:dynamic *conn-token*
  "The token THIS connection must present, or nil when the transport is already
  authenticated by its own means (a Unix socket: mode 0600, owner-only). Bound
  by the accept loop, so the check lives in `handle-request` and every method —
  present and future — is covered by construction.

  `grog.web` binds this per request, from outside this namespace, because it
  serves the same spine over HTTP. Without that binding the var stays nil,
  `auth-error` sees no required token, and EVERY request is admitted — which
  would make the web server's token argument decorative and an open port an open
  door. THAT IS NOT HYPOTHETICAL: it was the actual state of `grog.web` until the
  binding was added, and it was found by testing an unauthenticated
  session.list. `conn-token!` is the accessor for the same value.

  (There is no `^:export` in Clojure — a dynamic var is already visible to any
  namespace that can `resolve` it. The binding has to happen in the code that
  HANDLES the request, which is why `grog.web` does it rather than a caller.)"
  nil)

(defn- auth-error
  "The JSON-RPC error for a request that did not prove it may talk to us, or nil.

  A Unix-domain socket connection is ALREADY authenticated by its filesystem
  mode, so `conn-auth` (bound per connection when it needs a token) is nil and
  nothing is checked. A TCP connection always needs one — see
  `grog.endpoint`'s docstring for why this is not optional."
  [required-token frame]
  (when (and required-token
             (not (endpoint/authorized? required-token (:token frame))))
    {:code -32001
     :message (str "unauthorized: this spine requires a token. Read it from "
                   (.getPath (endpoint/rendezvous-file))
                   " (\":token\") and send it as \"token\" on every request — "
                   "or use the Unix socket, which needs none.")}))

(defn- handle-request
  "Dispatch one JSON-RPC request. `send!` writes the response back to the
  originating connection; `broadcast!` fans notifications out to all.

  `frame` is the whole parsed request, because the AUTH TOKEN and the WIRE
  PROTOCOL VERSION ride beside `method`/`params` rather than inside them — one
  frame, self-authenticating and self-identifying, and impossible to forget when
  a method is added."
  [send! broadcast! questions {:keys [id method params] :as frame}]
  (let [params (or params {})
        ;; EVERY RESPONSE CARRIES THE SPINE'S WIRE VERSION — including a refusal.
        ;; That is what lets a NEW client talking to an OLD spine notice from its
        ;; side too: an old spine ignores the field, so its absence (or a lower
        ;; number) is a readable signal instead of a mystery.
        respond! (fn [result error]
                   (send! (cond-> {:jsonrpc "2.0" :id id :wire wire/protocol-version}
                            (some? result) (assoc :result result)
                            error (assoc :error error))))]
    (if-let [e (auth-error *conn-token* frame)]
      ;; fail CLOSED, and say how to fix it: an auth failure a user cannot act
      ;; on is indistinguishable from a broken app.
      (respond! nil e)
      ;; THE WIRE CHECK COMES BEFORE ANY DISPATCH, and it fails CLOSED for the
      ;; same reason auth does — except the stake is higher, because a protocol
      ;; mismatch does not fail, it MISLEADS. Serving a stale UI means every
      ;; request succeeds and the answers mean something else (a per-session
      ;; model pick rendered as a global one; a resumed tab painted blank over a
      ;; full conversation). Refusing is the only honest answer.
      (if-let [e (wire/refusal frame)]
        (do (log! "[grog-server] refused a client:" (get-in e [:data :stale])
                  "wire" (pr-str (get-in e [:data :your-wire]))
                  "vs" wire/protocol-version)
            (respond! nil e))
      (try
      ;; A SESSION THAT IS ONLY ASLEEP IS NOT AN ERROR. Auto-park unloads an idle
      ;; session and keeps its record; a client that still has the tab open has
      ;; no way to know. Wake it before dispatching anything that acts on it, so
      ;; the user's next keystroke just works instead of raising `unknown
      ;; session`. This runs BEFORE the case so every session method benefits,
      ;; including ones added later that are listed in `session-methods`.
      (ensure-live! broadcast! questions method params)
      ;; PERF: the SPINE'S half of a switch. The renderer measures its own side
      ;; (grog-web.perf: the resume round trip, the history reply, the render),
      ;; and a 300 ms `resume` says only that the wait was 300 ms. This says
      ;; WHICH work it was: `session-reply` reads the project's records off disk
      ;; for a message count, `find-record` reads them again to find the one
      ;; file, and a history reply is the conversation serialised to JSON.
      ;;
      ;; THE TIMING GOES TO STDERR -> the client's log file, the same file the
      ;; renderer's `[perf]` lines land in, so the two halves of one switch are
      ;; read side by side. Only the three methods a SWITCH actually calls are
      ;; measured — the others are not on this path and would be noise.
      ;;
      ;; NOT a change to what any method answers: `respond!` is called exactly
      ;; as it was.
      (let [t0 (System/nanoTime)
            result
            (case method
              "open" (open-reply! broadcast! questions (:project params))
              ;; Which project the client should OPEN at launch, resolved by the
              ;; spine (so no client hard-codes a project name — the renderer
              ;; used to open a literal "grog", which is the developer's own
              ;; project and exists on nobody else's machine). On a genuinely
              ;; fresh install this seeds the getting-started project.
              "startup" (merge (bootstrap/startup-info)
                               {:bootstrap (bootstrap-info)
                                ;; WHICH BUILD THIS IS, for the window title.
                                ;; A session snapshot carries `:version`, but the
                                ;; title is painted at LAUNCH — before any tab is
                                ;; open, and so before there is a snapshot to
                                ;; read it from. Without it here the title read
                                ;; plain "grog" until the first tab was poked,
                                ;; which is exactly the window a user looks at
                                ;; when asking "which build is this?". nil when
                                ;; the running spine carries no build stamp (a
                                ;; source tree), and the renderer then shows
                                ;; nothing rather than guessing one.
                                :version (version/label)
                                ;; the handshake's answer, in the payload as well
                                ;; as on the frame: a client that got this far is
                                ;; compatible, but it can also SEE the number it
                                ;; matched and log it.
                                :wire wire/protocol-version})
              ;; DETACH ≠ DESTROY. `close` drops the session from this spine
              ;; but KEEPS its record on disk (a closed tab is not a deleted
              ;; conversation); `destroy` is the explicit removal. Before this,
              ;; close was the only option and it quietly destroyed.
              "close" (do (client/close! (:id params)) nil)
              "destroy" (do (client/destroy! (:id params)) nil)
              ;; RESUME and OPEN ARE ONE ANSWER — `session-reply` — plus the
              ;; two facts only a resume has: whether it LOADED the record
              ;; (`:resumed?`) or found it already awake (`:reused?`), and, when
              ;; it did load it, an event forwarder. A resumed session is a NEW
              ;; in-memory session built from the record, so it has no forwarder
              ;; and its output would go nowhere: a restored tab that is
              ;; connected, promptable, and MUTE. Wiring is guarded on the
              ;; resume having actually happened, because a re-resume of a live
              ;; session adds a second identical forwarder for nothing.
              "resume" (let [r (client/resume! (:id params))]
                         (when (:resumed? r)
                           (wire-forwarder! broadcast! questions (:id r)))
                         ;; `r` IS NOT MERGED IN. It carries `:state` — the
                         ;; LIVE `grog.chat` state map, whose values are
                         ;; atoms — and a merge put them on the wire, where
                         ;; `JSON` encoding threw and the client got no answer
                         ;; at all. The wire fields come from
                         ;; `session-reply`; from `r` come only the two
                         ;; booleans and the id, which is everything the
                         ;; answer needs and nothing that cannot travel.
                         (merge (session-reply (:id r))
                                {:id (:id r) :project (:project r)
                                 :resumed? (boolean (:resumed? r))
                                 :reused? (boolean (:reused? r))
                                 :version (version/label)}))
              "park" (client/park! (:id params))
              "history" (client/history (:id params))
              ;; WATCH / UNWATCH: a client saying which session it is looking at.
              ;; This is what auto-park reads — not the subscriber count, which
              ;; the spine itself inflates for every session it opens.
              "watch" (client/watch! (:id params))
              "unwatch" (client/unwatch! (:id params))
              ;; EVERY session this spine knows about: live ones and parked
              ;; records, each with a derived `:state` (running / needs-input /
              ;; parked / interrupted). This is the sessions list the GUI shows.
              "sessions" (client/sessions)
              "projects" (let [recents (projects/recent-projects)
                               rank (into {} (map-indexed (fn [i n] [n i]) recents))]
                           (mapv (fn [n]
                                   (let [m (projects/manifest-for n)
                                         d (some-> (:description m) str str/trim not-empty)
                                         r (get rank n)]
                                     (cond-> {:name n}
                                       d (assoc :description d)
                                       ;; WHERE this project sits in the
                                       ;; shortlist, 0 = most recently
                                       ;; switched to. The rail's Recent
                                       ;; section is the LRU in this order.
                                       ;; Reporting the RANK rather than a
                                       ;; timestamp means the client does
                                       ;; not re-derive "recent" from the
                                       ;; clock — the SPINE's list is the
                                       ;; answer, and it is about switching,
                                       ;; not about working.
                                       r (assoc :recent r)
                                       ;; the rail's sections are drawn from
                                       ;; this one flag, so the spine reports
                                       ;; it rather than the client guessing
                                       ;; from localStorage — a pin is a
                                       ;; property of the PROJECT, the same
                                       ;; for every window
                                       (true? (:pinned m)) (assoc :pinned true))))
                                 (projects/list-project-names)))
              ;; PIN / UNPIN a project: the one standing preference a project
              ;; row has. Answers the new state, so the caller can set its row
              ;; from the reply rather than assuming the write landed.
              "set-pinned"
              (let [nm (some-> (:name params) str str/trim)]
                (if-not (seq nm)
                  {:pinned false :error "set-pinned needs a project name"}
                  (let [p (boolean (:pinned params))]
                    {:name nm :pinned (projects/set-pinned! nm p)})))
              "create-project" (do (projects/create-project! (:name params)
                                                             (:description params))
                                   nil)
              ;; DELETE A PROJECT — the one DESTRUCTIVE project operation, so it
              ;; is the one that asks. `:confirm?` must be true: a caller that
              ;; forgets it deletes nothing and is told why, which is the only
              ;; safe default for something that removes notes and every saved
              ;; conversation in the project.
              ;;
              ;; It is REFUSED for the project the spine is currently in
              ;; (`projects/delete-project!` own rule — grog is always in a
              ;; project) and for the getting-started project, which is the app's
              ;; documentation and the only way back to onboarding. The GUI
              ;; explains both refusals rather than hiding the button, because a
              ;; button that is missing is a question the user cannot ask.
              ;;
              ;; Sessions the deleted project owned are killed FIRST, and the
              ;; whole directory is removed second. The order is load-bearing: a
              ;; destroy PERSISTS on its way out, so destroying after the
              ;; directory was removed re-scaffolds the project through
              ;; `write-atomic!`'s `mkdirs` and the deleted project reappears,
              ;; empty (measured). `forget-writes!` closes the window on a turn
              ;; that is still winding down and persists a moment later.
              "delete-project"
              (let [nm (some-> (:name params) str str/trim)]
                (if-not (true? (:confirm? params))
                  {:deleted false :name nm
                   :error (str "delete-project needs :confirm? true — deleting "
                               (pr-str nm) " removes its notes and every saved "
                               "conversation in it, and cannot be undone")}
                  (if (projects/bootstrap-project? nm)
                    {:deleted false :name nm
                     :error (str "cannot delete " (pr-str nm) " — it is the "
                                 "getting-started project: grog's own "
                                 "documentation, and the way back to onboarding")}
                    (if (project-in-use? nm)
                      {:deleted false :name nm
                       :error (str "cannot delete " (pr-str nm) " — a tab has it "
                                   "open: switch or close that tab first, then "
                                   "delete the project")}
                      (let [ids (live-session-ids-for nm)
                            _ (doseq [id ids]
                                (try (client/destroy! id) (catch Throwable _ nil)))
                            ;; and from here on, nothing may write this project's
                            ;; records back into existence — a turn that was still
                            ;; in flight persists when it ends, and that write
                            ;; re-creates state/sessions/ under a deleted project.
                            _ (try (session-store/forget-writes! nm) (catch Throwable _ nil))
                            res (projects/delete-project! nm)]
                        res)))))
              ;; Persist an assistant image into the SESSION'S PROJECT as a real
              ;; file (projects/save-image!), so it is a durable artifact rather
              ;; than a data: URL the client can only re-materialise into temp.
              ;; Returns {:path :rel :bytes} for the renderer to caption/open.
              "save-image" (let [sid (:id params)
                                 proj (:project (client/session sid))]
                             (when (and proj (:base64 params))
                               (projects/save-image! proj (:media-type params) (:base64 params))))
              "session" (client/session (:id params))
              "connect" (do (client/connect! (:id params)) nil)
              ;; :contexts is ECA's ChatContext list (inline images as
              ;; {type image mediaType base64}, files as {type file path}, …).
              "prompt" (do (client/prompt! (:id params) (:text params) (:contexts params)) nil)
              "steer" (do (client/steer! (:id params) (:text params)) nil)
              "stop" (do (client/stop! (:id params)) nil)
              "answer" (do (client/answer! (:id params)
                                           {:approval-id (:approval-id params)
                                            :decision (keyword (:decision params))})
                           nil)
              ;; Model catalogue for the settings picker. Answers from cache and
              ;; refreshes the source on a BACKGROUND thread, because a network
              ;; fetch here would block this single request loop (and so every
              ;; other client) for up to the HTTP timeout. The refreshed list
              ;; arrives as a `models` broadcast. `:source` is a PLACE
              ;; ("local"/"remote").
              ;;
              ;; `:url` is the OTHER kind of place: a saved model choice's own
              ;; endpoint. The dialog browses any row it opens without repointing
              ;; the live transport, so a url-keyed fetch has its own cache slot
              ;; (see `models/url-catalogue`) and its broadcast carries the url.
              "models" (if-let [u (some-> (:url params) str str/trim not-empty)]
                         (let [known (models/url-catalogue u)]
                           (when (or (boolean (:force params))
                                     (nil? (:models known)))
                             (models/fetch-url-async!
                              u
                              (fn [url ms] (broadcast! "models" {:url url :models ms}))))
                           known)
                         (let [src  (keyword (or (:source params) "remote"))
                               known (models/catalogue)]
                           (when (or (boolean (:force params))
                                     (nil? (get known src)))
                             (models/fetch-async!
                              src
                              (fn [s ms]
                                (broadcast! "models" {:source (name s)
                                                      :models ms}))))
                           known))
              ;; The picker sends a PLACE ("local"/"remote"); qualification needs
              ;; a PROVIDER, resolved from the transport url. Translate here,
              ;; where the config is known — losing that signal made remote picks
              ;; fall through to the ollama catalogue whenever the id also
              ;; existed locally.
              "set-model" (let [source (str (:source params))
                                provider (models/picker-source->provider source)
                                ;; A pick from the "local" source means a model
                                ;; on THIS machine. When the transport is already
                                ;; local, that id belongs to the transport the
                                ;; user is looking at (Strata, vLLM, LM Studio…)
                                ;; and must NOT be rewritten to ollama — doing so
                                ;; repointed every local pick at port 11434,
                                ;; which is how a Strata pick ended up naming a
                                ;; model ollama does not have. ollama's endpoint
                                ;; is substituted only when the configured
                                ;; transport is REMOTE (the original intent: don't
                                ;; POST a local id to OpenRouter). An explicit
                                ;; `:url` (a recents row) always wins.
                                local-url (when (and (= source "local")
                                                     (not (models/local-transport?)))
                                            (str (str/replace (config/ollama-host) #"/+$" "")
                                                 "/v1"))
                                opts (cond-> {}
                                       local-url (assoc :url local-url)
                                       (seq (:url params)) (assoc :url (:url params)))
                                ;; NO GUESSING. The id the client sent is used
                                ;; when it actually names a model; a blank pick
                                ;; (Apply with an empty box) writes NOTHING —
                                ;; leave the configured model exactly as it was
                                ;; rather than substituting whatever the endpoint
                                ;; happens to list first. A blank is honest; a
                                ;; substituted id looks deliberate and is wrong.
                                picked (some-> (:model params) str str/trim not-empty)
                                ;; A PICK IS PER-SESSION unless the caller says
                                ;; otherwise (2026-11-10). `:global true` is the
                                ;; "make this the default" action — the Models
                                ;; dialog offers it explicitly. A plain pick
                                ;; changes ONLY the session named in `:id`, so
                                ;; switching model in one tab cannot silently move
                                ;; every other tab, every other project and every
                                ;; parked session onto it (the reported crosstalk).
                                global? (boolean (:global params))
                                opts (cond-> opts global? (assoc :global true))]
                            (when picked
                              (client/set-model! (:id params) picked provider opts)
                              ;; A GLOBAL pick writes grog.edn; reload so a NEW
                              ;; session in this process sees it. A per-session
                              ;; pick wrote nothing to the file, so there is
                              ;; nothing to reload — and reloading would only
                              ;; churn the cache for a change that did not happen.
                              (when global? (reload-config!)))
                            nil)
              "set-trust" (do (client/set-trust! (:id params) (boolean (:on params))) nil)
              ;; The settings provider picker. `providers` is the shipped
              ;; catalogue (grog.providers), plus the current transport
              ;; (`:slots`, kept as a key so an older client still finds it) and
              ;; the recents shortlist.
              ;; `set-provider` writes the transport url (+ sample model) into
              ;; grog.edn and reloads config, so the new endpoint is live for the
              ;; NEXT turn (no restart needed).
              "providers" (let [llm (models/llm-config)
                                info (models/slot-info nil)]
                            {:providers (providers/entries)
                             :slots {:big info :small info}
                             :info info
                             :recents (try (config/recents) (catch Throwable _ []))
                             :current {:url (:url llm) :model (:model llm)
                                       :port (:port info)
                                       :provider (models/provider-for-endpoint (:url llm))}})
              ;; A transport pick changes WHERE models come from. It must NOT
              ;; change WHICH model unless the catalogue entry actually names
              ;; one: several local entries ship `:sample nil` precisely because
              ;; there is no generic id for them (Strata, vLLM serve whatever the
              ;; launch loaded), and a transport pick that silently kept the OLD
              ;; remote id would point e.g. a Cerebras id at a local server. So:
              ;; with no sample, leave the model field ALONE and let the picker's
              ;; catalogue (and the user) name it — never a placeholder.
              ;;
              ;; `:port` (optional) repoints a LOCAL entry at the port the user is
              ;; actually running it on — the way to tell one Strata launch from
              ;; another. The whole pick is applied by `models/set-provider!`, the
              ;; SAME fn the CLI's `/provider` calls, so the two cannot drift.
              "set-provider"
              (do (models/set-provider! (select-keys params [:id :url :port :model]))
                  (reload-config!)
                  (assoc (models/slot-info nil) :restart-required false))

              ;; --- NAMED MODEL CHOICES ------------------------------------
              ;;
              ;; The Models dialog's list: every model the user can pick BY NAME
              ;; (`:llm :choices`, plus the legacy `:llm :profiles` folded in).
              ;; `choices` answers instantly and does NO network probing — the
              ;; dialog opens fast and says "check them" for reachability.
              ;;
              ;; `save-choice` / `remove-choice` validate in `grog.models` and
              ;; their ex-info MESSAGE is what the dialog shows, so a half-filled
              ;; form produces a sentence instead of a broken row. `pick-choice`
              ;; resolves a name to `[url model]` and lets the SAME `set-model`
              ;; path below write it — one write path, so the GUI and `/model
              ;; <name>` cannot drift.
              "choices" {:choices (models/choices-info)
                         :templates (models/choice-templates)
                         :current (models/slot-info nil)}
              "choice-probe" (let [info (models/probe-choice (:name params))]
                               (when info (broadcast! "choice" info))
                               info)
              "save-choice" (let [r (models/save-choice!
                                     {:name (:name params) :url (:url params)
                                      :model (:model params)
                                      ;; the row this edit STARTED as: a rename
                                      ;; is an edit of one row, so the old name
                                      ;; must be retired with it (see
                                      ;; `models/save-choice!`)
                                      :renamed-from (or (:renamed-from params) (:was params))})]
                              (reload-config!)
                              ;; A NAME IS NOT SESSION STATE (see
                              ;; `loop-client/refresh-model-labels!`), so a
                              ;; rename is invisible to a tab that read it when it
                              ;; opened. Tell the live ones the name they are
                              ;; running under has changed — the reported "I
                              ;; renamed it and everything still says the old
                              ;; name".
                              (try (loop-client/refresh-model-labels!)
                                   (catch Throwable e
                                     (log! "[grog-server] model label refresh failed:"
                                           (.getMessage e))))
                              (assoc r :choices (models/choices-info)))
              "seed-choice" (let [r (models/seed-choice! (:template params) (:name params))]
                              (reload-config!)
                              (assoc r :choices (models/choices-info)))
              ;; A COPY is inert: it adds a name standing on an endpoint another
              ;; name already stands on, and switches nothing. So — unlike
              ;; `save-choice` and `remove-choice`, which both change what the
              ;; live tabs' label says — there is no `refresh-model-labels!` here.
              "clone-choice" (let [r (models/clone-choice! (:name params) (:as params))]
                               (reload-config!)
                               (assoc r :choices (models/choices-info)))
              "remove-choice" (do (models/remove-choice! (:name params))
                                  (reload-config!)
                                  ;; removing a name UNNAMES the sessions that
                                  ;; were running it (they keep running the same
                                  ;; url+model, they just have no name now), so
                                  ;; the same republish as a rename
                                  (try (loop-client/refresh-model-labels!)
                                       (catch Throwable e
                                         (log! "[grog-server] model label refresh failed:"
                                               (.getMessage e))))
                                  {:choices (models/choices-info)})
              "pick-choice" (let [c (models/use-choice (:name params))]
                              {:url (:url c) :model (:model c) :name (:name c)})
              ;; Recents: the LRU shortlist the picker offers. `forget-recent`
              ;; drops one entry; the list is otherwise maintained by every
              ;; `set-model`/`set-provider` pick.
              "recents" (try (config/recents) (catch Throwable _ []))
              "forget-recent" (do (models/forget-recent! (:url params) (:model params))
                                  (reload-config!)
                                  nil)
              "answer-question"
              (do (when-let [p (get @questions (:question-id params))]
                    (deliver p (or (:result params) {:cancelled true :answer nil})))
                  nil)
              "debug/jni" (jni-selftest)
              (throw (ex-info (str "unknown method: " method) {:method method})))]
        ;; JSON-RPC: a null result is still a result — always respond.
        ;;
        ;; PERF: see the `t0` above. The RESPONSE is timed separately because
        ;; encoding it is work of its own: `respond!` builds the frame and
        ;; `cheshire` serialises it, and for a `history` answer that is the
        ;; conversation as JSON — which can be megabytes and is a candidate all
        ;; by itself. Printed only for the methods a tab switch calls, so the
        ;; log stays a log of switches and not of every RPC.
        (let [t1 (System/nanoTime)]
          (respond! (if (nil? result) nil result) nil)
          (when (contains? #{"open" "resume" "history" "session"} method)
            (log! "[grog-server] [perf]" method
                  (or (:id params) (:project params) "")
                  (str "server-ms=" (format "%.1f" (/ (- t1 t0) 1e6)))
                  (str "write-ms=" (format "%.1f" (/ (- (System/nanoTime) t1) 1e6)))
                  ;; HOW MUCH was answered, for `history` — "the RPC took 400
                  ;; ms" is only actionable if you know whether that was 40 KB
                  ;; or 3 MB.
                  (if (= "history" method)
                    (str "n=" (if (sequential? result) (count result) 0))
                    "")))))
      (catch Throwable e
        (respond! nil {:code -32603
                       :message (or (.getMessage e) (str (class e)))
                       :data {:method method}})))))))

;; --- transports ------------------------------------------------------------

(defn- serve-stdio!
  "Serve the stdio transport until stdin EOF, then detach every
  session and return. `send!` is the stdout writer; notifications go through
  the hub."
  [hub questions]
  (let [w (out-writer)
        rdr (java.io.BufferedReader. (java.io.InputStreamReader. System/in "UTF-8"))
        send! (fn [obj] (write-line! w obj))]
    ((:add! hub) w)
    (try
      (loop []
        (when-let [line (.readLine rdr)]
          (when-not (str/blank? line)
            (try
              (handle-request send! (:broadcast! hub) questions
                              (json/parse-string line true))
              (catch Throwable e
                (log! "[grog-server] bad request:" (.getMessage e)))))
          (recur)))
      (finally
        ((:remove! hub) w)))))

(defn- serve-connection!
  "Read NDJSON lines from one socket connection until it closes. The connection
  joins the hub for the whole read loop, so it receives every notification.

  `token` is what a request on this connection must present (nil for a Unix
  socket — the filesystem already decided who may connect)."
  [^SocketChannel ch hub questions token]
  (let [w (PrintWriter.
           (BufferedWriter.
            (OutputStreamWriter. (Channels/newOutputStream ch) StandardCharsets/UTF_8)))
        rdr (BufferedReader.
             (InputStreamReader. (Channels/newInputStream ch) StandardCharsets/UTF_8))
        send! (fn [obj] (write-line! w obj))]
    ((:add! hub) w)
    (try
      (loop []
        (when-let [line (.readLine rdr)]
          (when-not (str/blank? line)
            (try
              (binding [*conn-token* token]
                (handle-request send! (:broadcast! hub) questions
                                (json/parse-string line true)))
              (catch Throwable e
                (log! "[grog-server] bad request:" (.getMessage e)))))
          (recur)))
      (catch Throwable _ nil)
      (finally
        ((:remove! hub) w)
        (try (.close ch) (catch Throwable _ nil))))))

(defn- serve-socket!
  "Blocking accept loop. Each accepted connection gets its own thread, and its
  own required token (nil for a Unix socket: mode 0600 already admitted it)."
  [^ServerSocketChannel ssc hub questions token]
  (loop []
    (let [ch (.accept ssc)]
      (doto (Thread. #(serve-connection! ch hub questions token))
        (.setDaemon true)
        (.start))
      (recur))))

(defn- server-bind
  "TCP interface to bind — see `grog.endpoint/bind-address` (LOOPBACK by
  default; `GROG_SERVER_BIND` / `:server :bind` to widen it)."
  ^String []
  (endpoint/bind-address))

(defn- server-port
  "TCP port — see `grog.endpoint/port` (environment, then config, then 9640).
  `0` means 'ask the OS', which the rendezvous then publishes as the real one."
  ^long []
  (endpoint/port))

(defn- bind-tcp!
  "Open + bind the TCP listener (INET family). Returns the channel; the accept
  loop and per-connection hub are family-agnostic, so nothing else changes."
  ^ServerSocketChannel [^String host ^long port]
  (let [ssc (ServerSocketChannel/open)]
    (.bind ssc (java.net.InetSocketAddress. host (int port)))
    ssc))

(defn- bind-unix!
  "Open + bind a Unix-domain socket. This is the transport the ns docstring has
  promised since it was written and which was NEVER IMPLEMENTED — `open` uses
  that family only for reading, and every bind went through `InetSocketAddress`.
  A path that is left over from a crashed spine (no listener) is reclaimed;
  one with a live listener is left alone and reported, so two spines cannot
  silently share a name."
  ^ServerSocketChannel [^String path]
  (let [f (java.io.File. ^String path)
        _ (when (and (.exists f)
                     (try (let [probe (java.nio.channels.SocketChannel/open
                                       StandardProtocolFamily/UNIX)]
                            (.connect probe (UnixDomainSocketAddress/of path))
                            (.close probe)
                            true)
                          (catch Throwable _ false)))
            (throw (ex-info (str "another spine is already listening on " path)
                            {:socket path})))
        ;; stale socket file from a dead process: reclaim it
        _ (when (.exists f) (io/delete-file f true))
        ssc (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
    (try
      (Files/setPosixFilePermissions (.toPath f)
                                     (java.nio.file.attribute.PosixFilePermissions/fromString "rw-------"))
      (catch Throwable _ nil))
    (.bind ssc (UnixDomainSocketAddress/of path))
    ;; mode 0600 on the socket: the FILESYSTEM is the credential here
    (try
      (Files/setPosixFilePermissions (.toPath f)
                                     (java.nio.file.attribute.PosixFilePermissions/fromString "rw-------"))
      (catch Throwable _ nil))
    ssc))

;; --- main ------------------------------------------------------------------

(defn- mcp-base-port
  "The MCP endpoint base port: env override, else config, else nil."
  []
  (some-> (or (System/getenv "GROG_MCP_BASE_PORT")
              (get-in (config/grog) [:server :mcp-base-port]))
          str parse-long))

(defn- start-mcp-http! []
  ;; The Streamable-HTTP tool endpoint belongs to the standalone daemon. A
  ;; client-owned spine (the desktop app's backend) does not want it at all: its
  ;; ECA gets the tools from the generated config, which spawns the MCP jar per
  ;; server id. GROG_MCP_HTTP=0 turns it off regardless of config, so a packaged
  ;; client can be explicit instead of relying on the config file it may not own.
  (when (and (not= false (get-in (config/grog) [:server :mcp-http]))
             (not (contains? #{"0" "false" "no"} (some-> (System/getenv "GROG_MCP_HTTP")
                                                          clojure.string/lower-case))))
    (mcp-http/start! (cond-> {}
                       (mcp-base-port) (assoc :base-port (mcp-base-port))))))

(defn -main
  "Run the server.

  Two modes, chosen by whether a socket path is configured:

    socket-daemon (GROG_SERVER_SOCKET set, or GROG_SERVER_DAEMON=1)
      — bind the socket REQUIRED, no stdio, stay alive until killed.
    stdio (default) — serve stdin/stdout until EOF, and bind the socket
      best-effort so an attaching client can join the same server.

  stdin EOF in stdio mode = the spawning client is gone: detach every session
  (drop ECA children, release project locks) and exit."
  [& _]
  ;; stdout is the RPC channel in stdio mode — route the Clojure process streams
  ;; to stderr so stray printlns (Java or Clojure) can't corrupt frames.
  (alter-var-root #'*out* (constantly *err*))
  (client/set-impl! (loop-client/->LoopClient))
  ;; Reap stray grog-mcp JVMs orphaned by earlier hard deaths (force-kill, Task
  ;; Manager, a service stop that skipped shutdown hooks) — BEFORE we start our
  ;; own endpoint, so we never reap the one we are about to spawn.
  (try
    (let [{:keys [found killed]} (reap/kill-strays!)]
      (when (pos? found)
        (log! "[grog-server] stray sweep: found" found "grog-mcp process(es), killed" killed)))
    (catch Throwable e (log! "[grog-server] stray sweep failed:" (.getMessage e))))
  (try (start-mcp-http!)
       (catch Throwable e (log! "[grog-server] mcp-http start failed:" (.getMessage e))))
  (let [hub (make-hub)
        questions (atom {})
        daemon? (or (let [s (System/getenv "GROG_SERVER_SOCKET")] (not (str/blank? s)))
                    (= "1" (System/getenv "GROG_SERVER_DAEMON")))
        host (server-bind)
        port (server-port)
        ;; THE STANDING SPINE NEEDS BOTH TRANSPORTS.
        ;;
        ;;  unix socket — the LOCAL client's path: mode 0600, so the filesystem
        ;;    is the credential and no token is needed. This is what makes
        ;;    "attach to the running spine" a non-event on one machine.
        ;;  tcp — other machines and other clients (and the only thing Windows
        ;;    had). ALWAYS TOKEN-authenticated now, because a standing spine
        ;;    holds API keys and a shell.
        ;;
        ;; `GROG_SERVER_NO_SOCKET=1` disables the UNIX socket; `=tcp` disables it
        ;; alone. `GROG_SERVER_NO_TCP=1` skips the TCP listener (loopback-only
        ;; installs, and the test suite).
        no-socket? (contains? #{"1" "true" "yes" "both"}
                              (some-> (System/getenv "GROG_SERVER_NO_SOCKET")
                                      str/lower-case))
        no-tcp? (contains? #{"1" "true" "yes" "both"}
                           (some-> (System/getenv "GROG_SERVER_NO_TCP") str/lower-case))
        socket-path (when-not no-socket? (endpoint/default-socket-path))
        unix-ssc (when socket-path
                   (try
                     (let [c (bind-unix! socket-path)]
                       (log! "[grog-server] listening on unix" socket-path)
                       c)
                     (catch Throwable e
                       (if daemon?
                         (do (log! "[grog-server] FATAL: unix bind failed:" (.getMessage e))
                             (System/exit 2))
                         (do (log! "[grog-server] unix socket skipped:" (.getMessage e))
                             nil)))))
        ;; A token the OPERATOR chose, or a fresh one per start. See
        ;; `endpoint/static-token` for why the env var exists and why it is not
        ;; the default: the client has always been able to PRESENT a token, and
        ;; until now the spine could not be told to accept a known one, which
        ;; made a widened bind unreachable from any other machine.
        !token (atom (or (endpoint/static-token) (endpoint/random-token)))
        ;; THE BOUND PORT, not the requested one: `port 0` asks the OS for any
        ;; free port, and publishing the 0 we asked for instead of the one we got
        ;; makes the rendezvous file a lie a client cannot recover from. An atom
        ;; because the value is only known after the bind succeeds, and the
        ;; rendezvous (below) must read what actually happened.
        !port (atom port)
        tcp-ssc (when-not no-tcp?
                  (try
                    (let [c (bind-tcp! host port)]
                      (reset! !port (long (.getPort (.getLocalAddress ^ServerSocketChannel c))))
                      (log! "[grog-server] listening on tcp" host @!port)
                      c)
                    (catch Throwable e
                      ;; A daemon must have at least one listener; a
                      ;; client-owned spine only cares that ITS transport is up.
                      (if (and daemon? (nil? unix-ssc))
                        (do (log! "[grog-server] FATAL: tcp bind failed:" (.getMessage e))
                            (System/exit 2))
                        (do (log! "[grog-server] tcp bind skipped:" (.getMessage e))
                            nil)))))]
    (when (or unix-ssc tcp-ssc)
      (log! "[grog-server] endpoint:" (endpoint/whereami (when unix-ssc socket-path)
                                                         (boolean tcp-ssc))))
    ;; Say WHICH KIND of token this spine is running with. "Why can my client
    ;; not authenticate?" is otherwise undiagnosable from outside: the refusal
    ;; deliberately does not leak the secret, and whether the secret was MINTED
    ;; or SUPPLIED changes how you go and get it.
    (when tcp-ssc
      (let [fixed? (endpoint/static-token)]
        (if fixed?
          (do
            (log! "[grog-server] token: operator-supplied (GROG_SERVER_TOKEN)")
            (when-not (endpoint/loopback? host)
              (log! "[grog-server] WARNING: a FIXED token on a NON-loopback bind (" host
                    ") - the secret outlives this process and there is no TLS. "
                    "Prefer SSH port-forwarding; see doc/session-persistence.md 6.4.5")))
          (log! "[grog-server] token: minted at startup, published in the rendezvous file"))))
    ;; WHAT THIS SPINE IS, for a BANK: a name, a role, and what it can carry.
    ;; Read from the environment so a launcher (or systemd unit template) can
    ;; stand up N workers with no code change; all optional.
    (let [name (not-empty (or (System/getenv "GROG_SPINE_NAME")
                              (when daemon? "default")))
          role (some-> (System/getenv "GROG_SPINE_ROLE") not-empty keyword)
          labels (some->> (System/getenv "GROG_SPINE_LABELS")
                          (#(when % (str/split % #",")))
                          (mapv str/trim)
                          not-empty)
          max-sessions (some-> (System/getenv "GROG_SPINE_MAX_SESSIONS") str/trim parse-long)]
      (when (and name (or unix-ssc tcp-ssc))
        ;; THE RENDEZVOUS: how a client finds this spine without guessing a port,
        ;; and how it gets the token it must present on TCP.
        (endpoint/write-rendezvous!
         {:socket (when unix-ssc socket-path)
          :host (when tcp-ssc host)
          :port (when tcp-ssc @!port)
          :token @!token
          :name name
          :role role
          :labels labels
          :max-sessions max-sessions
          :daemon? daemon?
          :no-tcp? (boolean no-tcp?)})
        ;; AND the directory entry, for anyone asking "what spines are up?"
        ;; rather than "what is THE spine?" — a bank, a dashboard, a health check.
        (registry/register!
         name
         {:socket (when unix-ssc socket-path)
          :host (when tcp-ssc host)
          :port (when tcp-ssc @!port)
          :token @!token
          :role role
          :labels labels
          :max-sessions max-sessions
          :daemon? daemon?
          :remote? false})))
    ;; clean up the socket file + sessions on the way out
    (.addShutdownHook
     (Runtime/getRuntime)
     (Thread. (fn []
                (loop-client/mark-shutting-down!)
                (try (doseq [{:keys [id]} (client/sessions)] (client/close! id))
                     (catch Throwable _ nil))
                (try (mcp-http/stop!) (catch Throwable _ nil))
                ;; un-publish BEFORE the listener goes: a client that reads the
                ;; file in between must not find a path nobody is serving.
                (try (endpoint/remove-rendezvous!) (catch Throwable _ nil))
                (try (registry/unregister-own!) (catch Throwable _ nil))
                (when unix-ssc
                  (try (.close ^ServerSocketChannel unix-ssc) (catch Throwable _ nil))
                  (try (io/delete-file (str socket-path) true) (catch Throwable _ nil)))
                (when tcp-ssc
                  (try (.close ^ServerSocketChannel tcp-ssc) (catch Throwable _ nil))))))
    ;; AUTO-PARK. Started here rather than in an adapter so a spine that is
    ;; merely ATTACHED to still reaps: the policy belongs to the process that
    ;; owns the sessions, not to whichever client happens to be open.
    (when (auto-park/enabled?)
      (auto-park/start! loop-client/live-sessions
                        (fn [id] (loop-client/park-session! id)))
      (log! "[grog-server] auto-park on: idle" (quot (auto-park/idle-ms) 1000) "s"
            "(+" (quot (auto-park/grace-ms) 1000) "s grace for a watched session)"))

    ;; A DAEMON with no stdio channel has nothing for the main thread to do, so
    ;; ONE accept loop owns it (the first bound transport) and the other runs on
    ;; a daemon thread. A client-owned spine keeps stdin on the main thread, as
    ;; before: stdin EOF is its designed shutdown.
    (cond
      daemon?
      ;; ONE accept loop owns the main thread (there is no stdio to own it), and
      ;; whichever transport is NOT on it runs on a daemon thread. A daemon with
      ;; NO listener is an error, not a null dereference: `serve-socket!` on a
      ;; null channel is an NPE whose stack trace says nothing about the real
      ;; cause (a bind that was skipped), which is exactly what the launcher's
      ;; first run reported.
      (cond
        unix-ssc
        (do
          (when tcp-ssc
            (doto (Thread. #(serve-socket! tcp-ssc hub questions @!token))
              (.setDaemon true)
              (.start)))
          (serve-socket! unix-ssc hub questions nil))   ; filesystem-authenticated

        tcp-ssc
        (serve-socket! tcp-ssc hub questions @!token)

        :else
        (do (log! "[grog-server] FATAL: daemon mode with no listener bound (unix and tcp both skipped)")
            (System/exit 2)))

      :else
      (do
        (when tcp-ssc
          (doto (Thread. #(serve-socket! tcp-ssc hub questions @!token))
            (.setDaemon true)
            (.start)))
        (when unix-ssc
          (doto (Thread. #(serve-socket! unix-ssc hub questions nil))
            (.setDaemon true)
            (.start)))
        (try
          (serve-stdio! hub questions)
          (finally
            (loop-client/mark-shutting-down!)
            (try (doseq [{:keys [id]} (client/sessions)] (client/close! id))
                 (catch Throwable _ nil))
            (try (mcp-http/stop!) (catch Throwable _ nil))
            (try (endpoint/remove-rendezvous!) (catch Throwable _ nil))
            (when unix-ssc
              (try (io/delete-file (str socket-path) true) (catch Throwable _ nil)))
            (System/exit 0)))))))
