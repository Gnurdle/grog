(ns grog.wire
  "THE WIRE PROTOCOL VERSION — the number that makes a stale client impossible.

  grog has two halves that ship separately: the SPINE (this Clojure process) and
  a CLIENT (the Electron renderer, and `grog.client.remote`). Nothing forced them
  to match, so an old UI could attach to a new spine and be *served*. That is not
  a crash, it is worse: every request succeeds and the answers mean something
  else. A renderer that predates per-session model picks sends `set-model` with
  no `:global`, gets a per-session write back, and shows the user a model that
  'did not stick'. A renderer that predates `resume` asking for `:messages-count`
  paints a blank tab over a full conversation. Nothing errors. The user calls it
  'connection confusion' and spends a day on it.

  So compatibility is EXPLICIT, and it is ENFORCED IN BOTH DIRECTIONS:

    * the client stamps `\"wire\": N` on every frame (beside `token`, so it cannot
      be forgotten when a method is added — same trick as auth);
    * the spine REFUSES any frame whose `wire` is missing, older, or newer, with
      JSON-RPC error -32002, and serves nothing else. Failing closed is the point:
      a partial answer is what caused the confusion;
    * the spine stamps `\"wire\": N` on every response, so a NEW client talking to
      an OLD spine detects the mismatch from its side too (an old spine ignores
      the field and does not echo it, which reads as 'stale spine').

  BUMPING THIS NUMBER IS A DECISION, NOT A REFLEX. Bump it when a client that
  speaks N-1 would be given an answer it would MISREAD — a renamed/removed field,
  a changed meaning, a new required parameter, a different default. Do NOT bump
  it for purely additive, ignorable changes (a new key nobody must read): that
  would force every UI update for no safety, and a version that moves for
  cosmetics stops being trusted. `history` below is the record of what each
  number means, so the decision is written down where the next person will look.

  The two-language problem (Clojure here, JavaScript in the Electron main) is
  solved by a test, not by codegen: `scripts/wire-version-test.clj` reads BOTH
  constants and fails if they disagree, and then proves the refusal with a real
  spine over a real pipe. A number kept in two places is only safe if something
  checks it."
  (:require [clojure.string :as str]))

(def protocol-version
  "The wire protocol this build speaks. See the ns docstring before changing it."
  1)

(def history
  "What each wire version means. Append (do not rewrite) when you bump.

  1 — 2026-11-10. The first version to be ENFORCED, and the baseline that
      includes everything already shipped to a client:
        * `open`/`resume` return a session snapshot; `resume` carries
          `:messages-count` (a resumed tab needs it to know it has history);
        * `set-model` is PER-SESSION unless `:global true` is passed;
        * `set-model` takes `:id` (the session it applies to);
        * `sessions` returns `{:state … :live? …}` rows for live and parked;
        * every response carries `:wire`.

      Everything below 1 was unversioned, and is therefore indistinguishable from
      a client that is simply too old. Those are refused."
  {1 "per-session model picks; resume reports :messages-count; :wire enforced"})

;; --- reading a client's declaration -----------------------------------------

(defn declared
  "The client's wire version from `frame`, or nil when it declared none.

  JSON has one number type, so a well-formed client sends a Long. A client that
  stringifies it (`\"wire\": \"1\"`) is not lying about its version, just clumsy
  about JSON — parse it rather than punishing a cosmetic difference. Anything
  else (a map, a keyword, a float like 1.5) is not a version and reads as nil,
  i.e. refused."
  [frame]
  (let [v (:wire frame)]
    (cond
      (integer? v) (long v)
      (string? v) (try (parse-long (str/trim v)) (catch Throwable _ nil))
      :else nil)))

(defn compatible?
  "Does a client declaring `v` speak exactly this build's protocol?

  EXACT, not 'at least'. A newer client is as wrong as an older one here: it will
  send fields this spine has never heard of and then misread the answer that
  ignores them. The only supported pairing is a client and a spine of the same
  protocol, which is what 'update your UI' means when the spine is the thing that
  moved."
  [v]
  (= protocol-version v))

;; --- the refusal ------------------------------------------------------------
;;
;; One error, three cases, and each case says WHICH side is stale and WHAT to do.
;; A refusal a user cannot act on is indistinguishable from a broken app (the
;; same rule `server/auth-error` follows).

(def update-command
  "The one command that rebuilds the UI. Named in every refusal so the user does
  not have to go looking — and it is the packaged build, because that is what
  someone running a stale Electron app actually needs."
  "bb dist")

(defn- what-to-do
  [v]
  (cond
    (nil? v)
    (str "This client did not declare a wire protocol version, so it predates versioning —"
         " it is an OLD UI. Update it: run `" update-command "`, then relaunch the app.")

    (< v protocol-version)
    (str "This UI speaks wire protocol " v " but this spine speaks " protocol-version
         " — the UI is STALE. Update it: run `" update-command "`, then relaunch the app.")

    :else
    (str "This UI speaks wire protocol " v ", which is NEWER than this spine's "
         protocol-version " — the SPINE is stale. Rebuild/restart it ("
         "`" update-command "`, or restart grog-server), then reload the app.")))

(defn refusal
  "The JSON-RPC error for a frame that did not declare a compatible wire version,
  or nil when the frame is compatible.

  This is deliberately NOT a warning that lets the request through. Serving a
  client we know is from another protocol is the exact failure this exists to
  prevent: the request would 'work' and the answer would be misread."
  [frame]
  (let [v (declared frame)]
    (when-not (compatible? v)
      {:code -32002
       :message (str "wire protocol mismatch: " (what-to-do v))
       :data {:spine-wire protocol-version
              :your-wire v
              :stale (cond (nil? v) "unknown-or-unversioned"
                           (< v protocol-version) "client"
                           :else "spine")
              :update-command update-command}})))
