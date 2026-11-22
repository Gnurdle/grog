(ns grog.client
  "The client boundary.

  Clients are written against this namespace and never call ECA/MCP directly —
  that is the whole point of the seam. Adapters implement the `Client` protocol:

    `grog.client.local`  — in-process (the desktop app's path)
    `grog.client.remote` — JSON-RPC to a server over a socket

  The UI calls only the delegating fns below, so swapping local for remote is
  an install call (`set-impl!`) instead of a rewrite. With no adapter
  installed, the first call lazily installs the local one — zero-config local
  by default; installing another adapter is an explicit choice.

  Interface notes:
    * `subscribe!`/`unsubscribe!` are SESSION-SCOPED (`id` first): events are
      per-session and the GUI paints into a per-tab stream; a global
      fan-in can be layered on top without changing this shape.
    * `answer!` takes `{:approval-id … :decision …}` — matching
      `grog.chat/answer-approval!`'s registry. Question events carry their own
      `:answer` callback (in-process); the remote adapter routes that as a
      request/response.
    * `open!` returns `{:id :project :state}` where `:state` is the local
      `grog.chat` state map (atoms the status bar renders). The remote adapter
      returns no `:state` — the UI reads `sessions`/`snapshot` + events
      instead. That is the one local-only convenience in this interface.

  Seam rule: **zero `:import` forms in this file** — it is pure delegation.
  Adapters may import transport/process classes; this boundary may not pull in
  a windowing toolkit (or anything else), or the seam is a lie."
  )

(defprotocol Client
  "One adapter's implementation of the grog client API."
  (open [this opts])
  ;; opts — local adapter:
  ;;   :project  (required) project name this session attaches to
  ;;   :console  (fn [] -> java.io.Writer) per-turn *out*/*err* sink; nil = process streams
  ;;   :quit!    (fn []) /quit handler; nil = System/exit
  ;;   :trace-fn (fn [direction frame]) ECA stdio tracer (view-owned debug)
  ;;   :on-state (fn [state]) called once with the live grog.chat state map
  ;;                (local-only escape hatch — the server uses it to wire its
  ;;                console publisher; never crosses the wire)
  ;; returns {:id .. :project .. :state <grog.chat state, local only>}
  (close [this id])       ; DETACH: drop it from the client, keep its record on disk
  (destroy [this id])     ; remove the session AND its persisted record
  (resume [this id])      ; -> {:id :project :state} loading a record back into memory
  (park [this id])        ; -> {:ok bool :id :state (string) :error (string)}
  (sessions [this])   ; -> vector of state maps, each with :id and :state (string)
  (session [this id]) ; -> snapshot map or nil
  (history [this id]) ; -> the stored conversation (vector of {:role :content})
  (connect! [this id])     ; eager ECA connect (the tab-open path does this)
  (disconnect! [this id])  ; alias of close, kept for the UI's :disconnect! slot
  (prompt! [this id text] [this id text contexts]) ; queue a prompt (optional ECA contexts: images/files/…)
  (steer! [this id text])  ; steer a running turn
  (stop! [this id])
  (answer! [this id ans])  ; ans = {:approval-id .. :decision ..}
  (set-model! [this id model] [this id model source] [this id model source opts])
  ;; opts (optional map): {:url <transport>? :global true?}
  ;;   :url    the transport the pick was made against; pinned on THIS session so
  ;;           its model and its endpoint stay one choice
  ;;   :global true = "make this the default" — the ONLY case in which a pick
  ;;           writes grog.edn's `:llm :model`/`:llm :url`. Without it a pick is
  ;;           per-session, so switching model in one tab cannot move another
  ;;           tab, another project or a parked session onto it.
  (set-trust! [this id on?])
  (subscribe! [this id f])   ; f receives stamped events, per session
  (unsubscribe! [this id f])
  ;; A WATCH is a CLIENT saying "I am looking at this session right now". It is
  ;; NOT the same as subscribing: the spine subscribes to every session it opens
  ;; (that is how events reach the hub), so a subscriber count cannot distinguish
  ;; a human's attention from the server's own bookkeeping — and auto-park must
  ;; not park a session someone is reading. Returns the new watch count.
  (watch! [this id])
  (unwatch! [this id]))

(defonce ^:private !impl (atom nil))

(defn set-impl!
  "Install the active adapter (local, remote, …). Returns it. Installing nil
  resets to lazy-local."
  [c]
  (reset! !impl c)
  c)

(defn impl
  "The active adapter, or nil when none has been installed explicitly."
  []
  @!impl)

(defn- need
  "The active adapter, lazily installing the default on first use.

  The DEFAULT IS THE LOOP (`grog.client.loop`) — grog's own agent engine. ECA is
  no longer what a grog session runs. Install another adapter explicitly
  (`grog.client.local` still exists for reference) to override."
  []
  (or @!impl
      (do ((requiring-resolve 'grog.client.loop/install!))
          @!impl)
      (throw (ex-info "grog.client: no adapter installed" {}))))

;; --- delegating fns (the API the UI calls) --------------------------------

(defn open! [opts] (open (need) opts))
(defn close! [id] (close (need) id))
(defn destroy! [id] (destroy (need) id))
(defn resume! [id] (resume (need) id))
(defn park! [id] (park (need) id))
(defn sessions [] (sessions (need)))
(defn session [id] (session (need) id))
(defn history [id] (history (need) id))
(defn connect! [id] (connect! (need) id))
(defn disconnect! [id] (disconnect! (need) id))
(defn prompt!
  ([id text] (prompt! (need) id text))
  ([id text contexts] (prompt! (need) id text contexts)))
(defn steer! [id text] (steer! (need) id text))
(defn stop! [id] (stop! (need) id))
(defn answer! [id ans] (answer! (need) id ans))
(defn set-model!
  ([id model] (set-model! (need) id model))
  ([id model source] (set-model! (need) id model source))
  ([id model source opts] (set-model! (need) id model source opts)))
(defn set-trust! [id on?] (set-trust! (need) id on?))
(defn subscribe! [id f] (subscribe! (need) id f))
(defn unsubscribe! [id f] (unsubscribe! (need) id f))
(defn watch! [id] (watch! (need) id))
(defn unwatch! [id] (unwatch! (need) id))