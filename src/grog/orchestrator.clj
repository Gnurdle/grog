(ns grog.orchestrator
  "THE FRONT DOOR — one place that accepts work and routes it to a spine.

  WHY THIS EXISTS. Every chat surface so far has been a CLIENT of one spine: the
  desktop app dials a socket and drives the sessions it can see. That is the
  wrong shape once you have a bank of spines and more than one way in, because it
  would mean a Slack connection, a web form and a CLI each holding their own
  socket, their own knowledge of which spine is where, and their own idea of what
  is already running. N spines x M surfaces is N*M sockets, and every one of them
  repeats the same routing logic badly.

      WITHOUT                                WITH
      slack ──┐                              slack ──┐
      web   ──┼──> spine 1 … spine N         web   ──┼──> ORCHESTRATOR ──> spine 1 … N
      cli   ──┘     (N*M sockets,            cli   ──┘    (one hop per surface,
                     each holding routing)                routing in one place)

  So the orchestrator is a PROCESS, not a client: it holds no conversation and no
  model. It owns exactly three things.

  1. INTAKE — take a request from any surface as plain data
     (`grog.orchestrator/intake`): who asked, where to reply, what they said.

  2. ROUTING — pick a spine for it (`choose`). A conversation is STICKY: a thread
     id (a Slack thread, a web session, a job id) maps to ONE session on ONE
     spine for its whole life, because a conversation's context lives in one
     message list. New work for a known thread is delivered to the session it
     already owns; new work with no thread picks a spine with capacity.

  3. THE RELAY — a spine's events go back out to the surface that asked, and a
     human's answer comes back in. That is the whole of it: `route!` in, `emit!`
     out, and a `:needs-input` in the middle.

  WHAT IT IS NOT. It does not run an agent loop, spawn MCP servers, hold API keys,
  or decide policy. Those belong to the spine. Keeping the split this sharp is
  what makes the orchestrator cheap enough to be stateless-ish and safe to
  restart: its only durable state is a map of thread -> session id, which is
  small, and losing it costs a new session, not a lost conversation (the session
  records on disk are still there).

  TRANSPORTS ARE PLUGGABLE ON PURPOSE. The orchestrator never touches Slack. It
  hands outbound messages to an `emit` fn and takes inbound ones as maps, so a
  Slack adapter, a web socket, an HTTP callback and a CLI are all the same shape
  from here and none of them is privileged. `grog.orchestrator.http` is one such
  face; a Slack bot would be another with no change to this namespace."
  (:require [clojure.string :as str]))

;; --- what a request looks like ----------------------------------------------

(defn request
  "Normalise anything an adapter can hand us into one shape.

    {:surface   :slack | :web | :cli | …   which front door it came in by
     :thread    \"…\"                        the surface's conversation id
     :user      \"…\"                        who said it (for logs and routing)
     :text      \"…\"                        what they said
     :reply-to  …                          adapter-opaque: a channel, a socket, a url
     :project   \"…\"                        optional: force a project
     :spine     \"…\"                        optional: force a spine by name}

  `:thread` is the only field with real semantics: it is what makes a
  conversation sticky to one session. An adapter that HAS no thread concept
  should invent a stable one per conversation (a Slack thread_ts, a web session
  cookie, a job id) — an unthreaded request gets a fresh session every time,
  which is correct for one-shot work and wrong for a chat."
  [m]
  (let [t (str/trim (str (:text m)))]
    (when (seq t)
      {:surface (keyword (or (:surface m) :unknown))
       :thread (some-> (:thread m) str)
       :user (some-> (:user m) str)
       :text t
       :reply-to (:reply-to m)
       :project (some-> (:project m) str not-empty)
       :spine (some-> (:spine m) str not-empty)
       :contexts (vec (or (:contexts m) []))
       :at (System/currentTimeMillis)})))

;; --- routing ----------------------------------------------------------------

(defn healthy?
  "Can this spine take work? A registration entry is a CLAIM, so the answer is
  the derived one (`:alive?`), never the file's existence."
  [entry]
  (true? (:alive? entry)))

(defn room?
  "Does this spine have capacity? `:max-sessions` is optional — a spine that does
  not declare one is unbounded (the default for a lone desktop spine)."
  [entry session-count]
  (let [cap (:max-sessions entry)]
    (or (nil? cap)
        (< (long (or session-count 0)) (long cap)))))

(defn choose
  "Pick a spine for NEW work.

  `entries` are registration maps (`grog.registry/entries`), `counts` is
  spine-name -> how many live sessions it has, `label` is an optional hint (a
  spine whose `:labels` contain it wins).

  Deterministic, and that matters: the least-loaded healthy spine, ties broken by
  name, means a bank spreads work evenly and two orchestrators looking at the same
  registry make the SAME choice — no coordination needed, no lock, no election.
  A label hint narrows the candidates first (route git work to the worker that
  declares `gitlab`), and a hint that matches nothing is IGNORED rather than
  failing the request: a mislabelled request should still run somewhere."
  ([entries] (choose entries {} nil))
  ([entries counts] (choose entries counts nil))
  ([entries counts label]
   (let [usable (filterv healthy? entries)
         labelled (if label
                    (filterv (fn [e] (some #(= label %) (:labels e))) usable)
                    usable)
         pool (if (seq labelled) labelled usable)
         with-room (filterv #(room? % (get counts (:name %))) pool)]
     (->> (or (seq with-room) nil)
          (sort-by (fn [e] [(long (or (get counts (:name e)) 0)) (str (:name e))]))
          first))))

;; --- the orchestrator -------------------------------------------------------

(defn make
  "Build an orchestrator.

    `:entries`   (fn [] registration maps)        — a fn, so a live copy is read
                                                    on every route (spines come
                                                    and go)
    `:counts`    (fn [] {spine-name n})           — live session counts, optional
    `:connect`   (fn [entry] -> spine-client)     — dial a spine; the client is a
                                                    map of fns ({:prompt! :answer!
                                                    :answer-question! :answer!}).
                                                    Per call, not held: the
                                                    orchestrator keeps no socket,
                                                    which is what makes it safe to
                                                    restart.
    `:emit`      (fn [m] …)                       — send a message OUT to a
                                                    surface: {:reply-to :text :kind}
    `:open!`     (fn [entry project] -> session-id) — create a session ON that
                                                    spine
    `:resume!`   (fn [spine-client id] -> …)      — wake a parked session
    `:park!`     (fn [spine-client id] …)
    `:store`     (fn [thread -> {:spine :session}] / (fn [thread v])) — the thread
                                                    map (default: in-memory)

  Only `:entries`, `:connect`, `:emit`, `:open!` are required. Everything else
  degrades: no `:counts` means every healthy spine looks equally loaded, which is
  fine for a small bank."
  [{:keys [entries counts connect emit open! resume! park! store]}]
  (let [!threads (atom {})                       ; thread -> {:spine "…" :session "…"}
        !by-session (atom {})                    ; [spine session] -> thread
        put! (or store
                 (fn [k v] (swap! !threads assoc k v)))]
    {:threads !threads
     :by-session !by-session

     ;; --- inbound ---------------------------------------------------------
     :route!
     (fn [req]
       ;; A LOOP, not a bare `cond`: the "the spine holding this thread died"
       ;; branch has to RE-DECIDE, and `recur` from inside a `cond` inside a
       ;; `let` cannot re-enter it (it is not a recursion point at all) — the
       ;; first version threw ArityException for exactly that reason.
       (loop [req req attempt 0]
         (let [{:keys [thread spine project text contexts]} req]
           (cond
             (nil? req)
             {:ok false :error "empty request"}

             ;; never bounce forever between dead spines
             (> attempt 3)
             {:ok false :error "no spine could take this request (each candidate failed)"}

             ;; A THREAD IS STICKY. If this conversation already owns a session,
             ;; the new message goes THERE — a bank must never split one
             ;; conversation across two message lists, because that is how a
             ;; model forgets what it was told two messages ago.
             (and thread (get @!threads thread))
             (let [{spine :spine session :session} (get @!threads thread)
                   e (first (filter #(= spine (:name %)) (entries)))]
               (if (healthy? e)
                 (let [c (connect e)]
                   ((:prompt! c) session text contexts)
                   {:ok true :spine spine :session session :reused? true})
                 ;; ITS SPINE IS GONE. Drop the assignment, TELL the user (rather
                 ;; than silently starting a contextless conversation), and
                 ;; re-route so the message still lands somewhere sensible.
                 (do (swap! !threads dissoc thread)
                     (swap! !by-session dissoc [spine session])
                     (emit {:reply-to (:reply-to req) :kind :notice
                            :text (str "the spine that held this conversation (" spine
                                       ") is not reachable — starting a new session here")})
                     (recur (assoc req :thread thread :spine nil) (inc attempt)))))

             :else
             (let [e (or (when spine (first (filter #(= spine (:name %)) (entries))))
                         (choose (entries) (if counts (counts) {}) project))]
               (if-not (healthy? e)
                 {:ok false :error "no spine is available to take this request"}
                 (let [id (open! e project)
                       c (connect e)]
                   (when thread
                     (put! thread {:spine (:name e) :session id
                                   :reply-to (:reply-to req)}))
                   (swap! !by-session assoc [(:name e) id] thread)
                   ((:prompt! c) id text contexts)
                   ;; SAY WHERE IT WENT. An orchestrator that swallows this makes
                   ;; "which machine is my work on?" unanswerable.
                   (when (:async-notice? req)
                     (emit {:reply-to (:reply-to req) :kind :notice
                            :text (str "→ " (:name e))}))
                   {:ok true :spine (:name e) :session id :reused? false})))))))

     ;; --- outbound --------------------------------------------------------
     ;; A spine emits an event; the orchestrator decides which surface cares.
     ;; `:needs-input` is the one that must NOT be dropped: it is a question the
     ;; whole pipeline is blocked on, and a surface that ignores it hangs a turn
     ;; until the question times out.
     :on-event
     (fn [spine-name session ev]
       (let [thread (get @!by-session [spine-name session])
             ;; thread -> the adapter's opaque reply address. Kept on the entry
             ;; so a relay can address a message without the orchestrator knowing
             ;; what a channel or a socket is.
             reply-to (:reply-to (get @!threads thread))]
         (case (:type ev)
           :content ;; streamed text/tool/usage — a chat surface wants `text` only;
                    ;; a web client may want all of it. Pass the whole event and
                    ;; let `emit` decide.
           (emit {:reply-to reply-to :kind :content :thread thread
                    :spine spine-name :session session :event ev})

           :question
           (emit {:reply-to reply-to :kind :question :thread thread
                    :spine spine-name :session session
                    :question-id (:questionId (meta ev))
                    :text (:prompt ev)
                    :options (:options ev)
                    :freeform? (not (false? (:allowFreeform? ev)))})

           :approval
           (emit {:reply-to reply-to :kind :approval :thread thread
                    :spine spine-name :session session
                    :approval-id (:id ev) :tool (:name ev) :summary (:summary ev)})

           :status
           ;; "idle" is the one every surface needs: it means the turn is DONE and
           ;; the human is up. That is the difference between a chat bot that
           ;; replies and one that types forever.
           (when (= "idle" (str (:value ev)))
             (emit {:reply-to reply-to :kind :done :thread thread
                      :spine spine-name :session session}))

           nil)))

     ;; --- a human answers -------------------------------------------------
     ;; Answering routes BACK to the spine that asked. This is the piece that
     ;; makes N spines x M surfaces work: the answer goes to the one session that
     ;; is blocked, not to whichever client the user happens to be using.
     :answer-question!
     (fn [{:keys [spine session question-id result]}]
       (let [e (first (filter #(= spine (:name %)) (entries)))]
         (if-not (healthy? e)
           {:ok false :error (str "spine " spine " is not reachable")}
           (let [c (connect e)]
             ((:answer-question! c) question-id result)
             {:ok true}))))

     :answer-approval!
     (fn [{:keys [spine session approval-id decision]}]
       (let [e (first (filter #(= spine (:name %)) (entries)))]
         (if-not (healthy? e)
           {:ok false :error (str "spine " spine " is not reachable")}
           (let [c (connect e)]
             ((:answer! c) session approval-id decision)
             {:ok true}))))

     ;; --- the surface went away -------------------------------------------
     ;; A surface closing is NOT a session ending: that is the whole point of
     ;; parked sessions. The orchestrator only forgets the reply ADDRESS.
     :surface-gone!

     (fn [thread]
       (when thread
         (swap! !threads update thread dissoc :reply-to))
       {:ok true})

     ;; --- introspection ---------------------------------------------------
     ;; "where is this conversation?" has to be answerable by an operator, or a
     ;; bank becomes unexplainable the moment it has more than three spines.
     :thread-info
     (fn [thread] (get @!threads thread))

     :assignments
     (fn [] @!threads)}))

(defn describe
  "A one-line routing table, for a log line or a status page."
  [{:keys [assignments]}]
  (->> (assignments)
       (map (fn [[t {:keys [spine session]}]]
              (str (or t "-") " -> " spine "/" (or session "-"))))
       (str/join "\n")))