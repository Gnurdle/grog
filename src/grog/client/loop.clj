(ns grog.client.loop
  "`grog.client` adapter backed by grog's OWN agent loop (`grog.agent.loop`).

  This is the adapter that replaces `grog.client.local`'s ECA dependency: same
  `Client` protocol, same `grog.chat` event stream, same client wire protocol —
  but the engine is `grog.agent.*` instead of an `eca server` child process.

  What the loop supplies that ECA used to: the turn loop, the streaming
  transport, the MCP client, the coding toolbelt, the approval gate and the
  question channel. What this namespace supplies: the SESSION — per-session
  state, the prompt queue + worker, provider-shaped history, cancel, steer,
  model/trust, and the two blocking bridges (approve, ask) that turn an
  engine callback into a wire event and wait for the human.

  Blocking is the point, not a wart: the loop runs on the session's WORKER
  thread, so a `deref` on a question or an approval parks that turn without
  touching the UI thread. The timeout is the wedge guard — an unanswered
  question rejects rather than hanging forever."
  (:require [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [grog.agent.context :as ctx]
            [grog.agent.loop :as loop]
            [grog.agent.mcp :as mcp]
            [grog.agent.tools :as tools]
            [grog.chat :as chat]
            [grog.client :as client]
            [grog.config :as config]
            [grog.eca-config :as ecacfg]
            [grog.models :as models]
            [grog.project-dialog :as project-dialog]
            [grog.projects :as projects]
            [grog.providers :as providers]
            [grog.secrets :as secrets]
            [grog.session :as session]
            [grog.session-store :as session-store]
            [grog.procedures :as procedures])
  (:import (java.io File)
           (java.util Base64)
           (java.util.concurrent LinkedBlockingQueue)))

(def ^:private answer-timeout-ms 600000)   ; 10 minutes, then reject — never wedge

;; Defined far below (it walks the whole live-session registry), but the session's
;; `/model rm` handler up here also has to tell the live tabs a name is gone.
(declare refresh-model-labels!)

(defn- pending-approval
  "The approval session map `s` is BLOCKED on, or nil — the shape a re-attaching
  tab needs to offer the dialog.

  Read from the live `!approvals` atom, which is keyed by id and holds the
  promise (and, so the answer can whitelist the right tool, the tool's name).
  The ARGUMENTS and the SUMMARY are not kept in that map, so they are absent
  here: the tab can still say which tool is waiting, and answering it is what
  unblocks the turn. Details the user would have seen live are in the
  transcript's approval event, not in this summary."
  [s]
  (when-let [[aid {:keys [name]}] (first (sort-by key @(:approvals s)))]
    {:id aid :name (str name)}))

(defn- pending-question
  "The question session map `s` is BLOCKED on, or nil.

  A question keeps no side table (unlike `!approvals`): `!questions` maps id ->
  promise, and the PROMPT, the OPTIONS and `allowFreeform?` are carried by the
  published `:question` event only. So a re-attached tab learns that a question
  is pending and which id answers it, and answering it is what unblocks the
  turn; the wording is in the transcript the tab replays."
  [s]
  (when-let [qid (first (sort (keys @(:questions s))))]
    {:questionId qid}))

(defn- dbg! [& xs]
  (.println System/err (str "[grog-debug] " (apply str (interpose " " (map str xs))))))

(defn- queue-depth-of
  "How many prompts are QUEUED on `queue` and not yet taken by the worker.

  Defined here, beside `dbg!` and long before `live-sessions`, because
  `detach-fn!` needs it: the two ask the same question of the same kind of
  queue, so they must not be two implementations of it."
  [^java.util.concurrent.LinkedBlockingQueue queue]
  (try
    (long (or (.size queue) 0))
    (catch Throwable _ 0)))

(defn- sdbg!
  "`dbg!` for a line that belongs to ONE session, so it carries the session tag
  the log pane filters on. Without it, `loop turn:` from four tabs is four
  identical-looking lines in one file — which is how a hang took an hour to
  attribute. Keeps the `[grog-debug]` marker, so existing greps still work."
  [state & xs]
  (chat/tagged! state "[grog-debug]" (apply str (interpose " " (map str xs)))))

(def ^:private !sessions (atom {}))

(defonce ^:private !shutting-down (atom false))

(defn mark-shutting-down! []
  (reset! !shutting-down true))

(defn- sess [id]
  (or (get @!sessions id)
      (throw (ex-info "grog.client.loop: unknown session" {:id id}))))

(defn- line! [state text]
  (chat/publish! state {:type :line :text (str text)}))

(def ^:private default-subagent-max-steps
  "A hard step ceiling for `spawn_agent` even when the main conversation is
  uncapped.

  `:cli :chat-tool-loop-limit` is nil by default and documented as 'no limit',
  which is defensible for the turn the user is watching: they can press Stop or
  steer it. A subagent is different — it is a second model loop with no transcript
  of its own, blocking the parent while it runs, and in the observed failure it
  stayed in a read/review loop for 39+ steps without returning an answer. So the
  child always has a bound; an explicitly lower chat limit still tightens it."
  20)

(def ^:private subagent-progress-min-ms
  "Minimum gap between child tool-activity lines shown in the parent transcript.
  A step can emit several tool calls in a burst; without this the parent would get
  a flood of lines for one step while the child's own output stays isolated."
  1500)

(defn- one-line
  "Collapse whitespace in `text` and clip it to at most `limit` characters, for a
  compact progress line."
  [text limit]
  (let [s (-> (str text) (str/replace #"\s+" " ") str/trim)
        limit (long limit)]
    (if (> (count s) limit)
      (str (subs s 0 (max 1 (dec limit))) "…")
      s)))

(defn- subagent-max-steps
  "The step bound a spawned subagent receives. Always positive; an explicit
  `:cli :chat-tool-loop-limit` can only lower it."
  []
  (let [configured (try (config/chat-tool-loop-limit)
                        (catch Throwable _ nil))]
    (if (and (number? configured) (pos? (long configured)))
      (min (long default-subagent-max-steps) (long configured))
      (long default-subagent-max-steps))))

;; --- provider resolution -----------------------------------------------------

(defn- provider-key
  "The API key to send to `prov` on `url`.

  A KEY BELONGS TO A HOST. `LLM_API_KEY` is one machine-wide secret — in practice
  the account for whatever the user signed up with (here: OpenRouter) — and it
  used to be the unconditional fallback for EVERY endpoint. So a session pinned
  to a different host (a runpod proxy, a vendor gateway) POSTed the OpenRouter
  key there: the provider rejected it with 401 \"missing or wrong API key\", the
  right key sat unused in `STRATA_API_KEY`, and the failure blamed the
  credential. It was also a real leak — a secret handed to a host it was never
  issued for (seen 2026-11-10).

  Order, and it is now host-aware:
    1. `<PROVIDER>_API_KEY` — a secret named after the provider this transport
       actually is, which is how a per-host key gets picked up at all.
    2. `LLM_API_KEY` — ONLY when this transport really is the one that secret is
       for. The configured `:llm :url` is that transport; a url on the same host
       shares its account. A DIFFERENT host gets no key rather than the wrong
       one, and the session says `[NO KEY]` so the user can add `<PROVIDER>_API_KEY`
       instead of watching a 401 lie about the key being wrong.
  `url` is optional: a caller that has only a provider name (no endpoint yet)
  keeps the old behaviour, because there is no host to contradict."
  ([prov] (provider-key prov nil))
  ([prov url]
   (let [named (when prov
                 (try (secrets/get-secret (str (str/upper-case (str prov)) "_API_KEY"))
                      (catch Throwable _ nil)))
         machine (try (config/llm-api-key) (catch Throwable _ nil))
         cfg-url (try (config/llm-url) (catch Throwable _ nil))
         same-host? (fn []
                      (let [a (providers/host-of-url cfg-url)
                            b (providers/host-of-url url)]
                        (boolean (and a b (= a b)))))]
     (or named
         (when (or (nil? url) (same-host?)) machine)))))


(defn- resolve-llm
  "`provider/model` (or a bare model id) -> `{:url :key :model}`.

  This is what makes `set-model!` REAL under this adapter: the id selects the
  provider (its url from grog's catalogue, its key through `provider-key`), so a
  model pick changes the endpoint a turn actually calls rather than only the
  text in the status bar.

  THE CONFIGURED ENDPOINT WINS. `:llm :url` is the url a turn will really call and
  the source of its key, so when it is set, an id whose first segment names some
  OTHER provider is a model id from the configured provider's own catalogue —
  OpenRouter's list contains `deepseek/deepseek-v4.1-flash`, a first segment that
  names the NATIVE deepseek provider — and NOT a routing instruction. Reading it
  as one sent turns to api.deepseek.com with an OpenRouter key: a 401 that blames
  the key and names the wrong provider. Seen 2026-10-19.

  `models/qualify-eca-model` is deliberately NOT used here: it resolves against
  ECA's catalogue (so it depends on that having arrived, and trusts any segment
  ECA knows), which is right for the ECA model and unpredictable for this one.

  With no `:llm :url` and no explicit source, the id's own segment is the only
  hint available, and an unresolvable one is REFUSED rather than sent somewhere
  merely plausible — a wrong endpoint is worse than a missing one.

  `pinned-url` IS THE SESSION'S OWN ENDPOINT, and it outranks the config. A
  session PINS the transport it was started on (see `session-llm`), so resolving
  its model against the machine-wide `:llm :url` is what made a RESUMED session
  come back advertising its parked model id against whatever endpoint the config
  happened to name by then — the reported crosstalk. A session's model belongs to
  the session's endpoint; the config is only the seed for a session that has no
  transport of its own yet. An explicit `source` (the picker's PLACE) still wins,
  because that is the user naming a transport for THIS pick."
  [model-id & [source _slot pinned-url]]
  (let [mid (some-> model-id str str/trim not-empty)
        src (when source (-> source str str/lower-case str/trim not-empty))
        pin (some-> pinned-url str str/trim not-empty)
        entry (when src (try (providers/by-id src) (catch Throwable _ nil)))
        src-url (when entry (:url entry))
        cfg-url (try (config/llm-url) (catch Throwable _ nil))
        cfg-key (try (config/llm-api-key) (catch Throwable _ nil))
        cfg-prov (when cfg-url (try (models/provider-prefix-for-url cfg-url)
                                    (catch Throwable _ nil)))
        i (when mid (str/index-of mid "/"))
        seg (when i (subs mid 0 i))
        rest-of (when i (subs mid (inc i)))]
    (cond
      ;; Explicit source (from the picker): use that provider's own URL. A
      ;; local model (ollama) must hit localhost:11434, not the configured
      ;; remote endpoint (OpenRouter, etc.).
      src-url
      (let [prefixed? (= seg src)]
        {:url src-url
         :model (or (when prefixed? rest-of) mid)
         :key (provider-key src src-url)})

      ;; THE SESSION'S PINNED ENDPOINT. Set once from the pick that started the
      ;; session and only changed by a later pick in the SAME session, so it is
      ;; the transport this session's model actually belongs to. The key is still
      ;; read live (`provider-key`), so a secret added later takes effect.
      pin
      (let [pin-prov (try (models/provider-prefix-for-url pin)
                          (catch Throwable _ nil))
            prefixed? (= seg pin-prov)]
        {:url pin
         :model (or (when prefixed? rest-of) mid)
         :key (provider-key pin-prov pin)})

      ;; No explicit source and no pin: the configured endpoint is the only hint.
      cfg-prov
      (let [prefixed? (= seg cfg-prov)]
        {:url cfg-url
         :model (or (when prefixed? rest-of) mid)
         :key cfg-key})

      :else
      (let [entry (when seg (try (providers/by-id seg) (catch Throwable _ nil)))]
        (when (and seg (nil? entry))
          (throw (ex-info (str "model '" (str model-id) "' names provider '" seg
                               "', which is not in grog's provider catalogue, and no :llm :url is set."
                               " Pick a provider-qualified model, or set :llm :url in grog.edn.")
                          {:model model-id :provider seg})))
        {:url (:url entry)
         :model (or rest-of mid)
         :key (provider-key seg (:url entry))}))))

;; --- the model --------------------------------------------------------------
;;
;; ONE model (2026-10-26). This used to resolve a big/small SLOT pair — the
;; project manifest's `:small-model`, the global `:small-model`, the `/big`
;; `/small` switch and the `/relay` cascade — and the resolver below is all that
;; is left of it.
;;
;; And ONE model for the whole MACHINE (2026-11-09): the project manifest used to
;; be consulted first, which made `project.edn` `:model` a PIN that outranked the
;; global default — and a pin the Models dialog could not move, because the dialog
;; writes the global. A project that had one lost every pick ("always loses the
;; model selection"). There is no per-project model any more; the global is the
;; only source, for every project.

(defn- session-model
  "The model id a session runs — the machine-wide default (`config/eca-model`)."
  [_project]
  (some-> (config/eca-model) str str/trim not-empty))

(defn- model-status
  "The `:model` event payload — the model id AND where it runs.

  The status line needs the provider beside the model: `qwen3.8-…` on its own
  does not say it is a local Strata server, and `aion-2.0` does not say
  openrouter. Both come from the resolved transport, so they are correct even
  when the model id carries no provider prefix of its own.

  `:choice` is the NAME the user gave this url+model pair, when they gave one.
  It is reported separately from `:label` rather than folded into it: the label is
  also what logs and old clients read, and the name is only worth showing to a
  client that knows what a choice is.

  `pinned-url` is the SESSION's own transport (see `resolve-llm`): passing it here
  is what makes a resumed session's status line describe the endpoint it actually
  runs on instead of the machine-wide default."
  [model-id source & [pinned-url]]
  (let [r (try (resolve-llm model-id source nil pinned-url) (catch Throwable _ nil))
        url (:url r)
        prov (or (some-> source str str/trim not-empty)
                 (try (models/provider-for-endpoint url) (catch Throwable _ nil)))
        label (try (config/model-label {:provider prov :url url :model (or (:model r) model-id)})
                   (catch Throwable _ (str model-id)))]
    {:value (or (:model r) model-id)
     :model (or (:model r) model-id)
     :url url
     :provider prov
     :label label
     :choice (try (models/choice-for url (:model r)) (catch Throwable _ nil))
     :text (str "model: " label)}))

(defn- choice-of
  "The NAME the user gave the `[url model]` a snapshot runs, or nil.

  Read at the EDGE (this is what `session` and `sessions` report), not stored on
  the session, because a name is a fact about the CONFIG: rename a row and every
  session already running it has a new name without anything being told. Deriving
  here is what makes `session` honest right after a rename, even for a client that
  has not painted the pushed `model` event yet.

  A snapshot with no ENDPOINT (url) or no model id has nothing to match, and
  matching on the url alone would claim a name for a pair the user never saved.
  Never throws."
  [snapshot]
  (let [u (some-> (:url snapshot) str str/trim not-empty)
        m (some-> (:model snapshot) str str/trim not-empty)]
    (when (and u m)
      (try (models/choice-for u m) (catch Throwable _ nil)))))

(defn- snapshot+
  "A session snapshot with the model NAME derived — what every client reads.

  `chat/snapshot` is the observability map and knows nothing about named rows;
  a NAME is a config fact (see `choice-of`), so it is added here, at the one
  place a snapshot leaves this adapter. `:choice` is nil when the pair is
  unnamed, which is the ordinary case for a model tried from recents."
  [snapshot]
  (assoc snapshot :choice (choice-of snapshot)))

(defn- session-llm
  "The transport a turn must ACTUALLY call, taken from the SESSION's own state —
  the same url/provider/model the status line shows.

  This is the fix for 'grog routes to a model other than the status line'.
  A turn used to re-resolve its endpoint from the live config on every call
  (`resolve-llm @:model nil`), while the status line was computed — once — from
  the transport the PICK resolved to. The two are the same only by luck, and they
  disagree the moment they can: a pick whose `source` named a provider other than
  `:llm :url` (the status line says `strata · …` and the turn POSTs to
  `:llm :url`), or a project pick that rewrote the GLOBAL `:llm :url` under a
  session that is already running (the status line keeps the old endpoint, the
  turn silently follows the new one). Either way the user is told one endpoint
  and billed against another — the reported symptom.

  Pinning is the honest rule: whatever the session advertises is what it runs.
  `:url` is set once from the resolved pick and only changes when THIS session's
  model is set again (see `make-session!` and `set-model-fn`), so a config write
  from another project can no longer move a running session out from under its
  own status line. The KEY is deliberately re-read here rather than pinned, so a
  key added with `/secret` takes effect on the next turn; the URL is what must
  not drift."
  [state]
  (let [url (some-> @(:url state) str str/trim not-empty)
        model (some-> @(:model state) str str/trim not-empty)
        prov (some-> @(:provider state) str str/trim not-empty)]
    (if (nil? url)
      ;; No transport was ever resolved for this session (an unconfigured model,
      ;; or an id that named no known provider). Fall back to the config — the
      ;; same resolution `model-status` would have recorded — rather than
      ;; POSTing to a blank endpoint.
      (resolve-llm model nil nil)
      {:url url
       :model model
       :key (provider-key prov url)})))


(defn- fmt-cost
  "A cost as the status bar shows it: enough decimal places to be non-zero.

  A per-turn cost on a cheap model is fractions of a cent ($0.000156 was a real
  measured value), and a fixed two decimals rendered every one of those as
  `$0.00` — a cost meter that always says zero is worse than no meter. The scale
  is chosen by MAGNITUDE so the significant digits survive."
  [d]
  (let [a (Math/abs (double d))]
    (cond
      (>= a 0.01)   (format "%.2f" d)
      (>= a 0.001)  (format "%.5f" d)
      (>= a 1e-4)   (format "%.7f" d)
      :else         (format "%.9f" d))))          ; $0.000000001+

(defn fold-usage
  "Fold ONE TURN's usage `u` into the session's accumulated `prev`, returning
  `{:usage <new session usage> :publish? <content map or nil>}`.

  PURE AND PUBLIC ON PURPOSE. This is the arithmetic the status bar's number comes
  from, and the two ways it can be wrong are both silent: counting a turn twice
  (a double count that grows every turn) and dropping a turn that failed. A
  reader cannot see either from the transcript, so it is pinned by a test
  (`scripts/usage-accounting-test.clj`) rather than only by reading the code.

  `u` is the provider's own report for the turn — snake_case, an ABSOLUTE total
  for the turn, not a delta. `prev` is the session's running totals, whose keys are
  the kebab-case spelling every other reader of that map expects. The translation
  happens HERE and only here, at the boundary: the loop's snake_case map must never
  be merged into the session totals directly (that was the old bug — it accumulated
  the wrong thing, in the wrong spelling, and left the noise in every snapshot and
  every session record).

  A COST WITH NO TOKEN COUNT IS STILL A COST, so `publish?` is non-nil when either
  arrived. The publish used to be gated on a positive token count, which silenced
  the money figure for any provider that prices per call without reporting tokens."
  [prev u]
  (let [tok (long (or (:total_tokens u) (:totalTokens u) (:total-tokens u) 0))
        cost (some-> (or (:cost u) (:total_cost u) (:cost_usd u)) double)
        prev (or prev {})
        sess-tok (+ (long (or (:session-tokens prev) 0)) tok)
        sess-cost (when (or cost (:session-cost prev))
                    (+ (double (or (:session-cost prev) 0.0))
                       (double (or cost 0.0))))
        sess (assoc prev
                    :turn-tokens tok
                    :turn-cost (or cost 0.0)
                    :session-tokens sess-tok
                    :session-cost sess-cost)]
    {:usage sess
     :publish? (when (or (pos? tok) cost)
                 (cond-> {:type "usage" :sessionTokens sess-tok}
                   cost (assoc :lastMessageCost (fmt-cost cost))
                   sess-cost (assoc :sessionCost (fmt-cost sess-cost))))}))

(defn- abs-path
  "~ and relative paths resolve against `cwd` — the same rule the tools use."
  [cwd p]
  (let [p (str p)
        p (cond (= p "~") (System/getProperty "user.home")
                (str/starts-with? p "~/") (str (System/getProperty "user.home") "/" (subs p 2))
                :else p)]
    (-> (if (.isAbsolute (io/file p)) (io/file p) (io/file (or cwd ".") p))
        (.getCanonicalFile))))

;; --- session -----------------------------------------------------------------

(defn- tool-threshold
  "How big the toolbelt may be before the loop hides the MCP long tail behind
  `tool_search`. `:llm :tool-search-threshold` in grog.edn, else nil (the loop's
  own default). A LARGE value disables lazy loading, which is the A/B switch."
  []
  (try (config/tool-search-threshold) (catch Throwable _ nil)))

(defn- mcp-enabled?
  "`GROG_MCP_ENABLED=0` runs the loop with the in-process toolbelt only — the
  headless/offline case (and a much smaller tool list for a small local model)."
  []
  (not= "0" (System/getenv "GROG_MCP_ENABLED")))

(defn user-images
  "ECA `contexts` → `[{:media_type … :base64 …}]`, dropping anything that is not
  an image with bytes.

  Kept here rather than inline in `send-fn` so it can be tested directly; the
  drop it used to suffer was invisible for exactly that reason."
  [contexts]
  (vec (keep (fn [c]
               (when (and (map? c) (= "image" (str (:type c))))
                 (let [mt (or (:mediaType c) (:media_type c) "image/png")
                       b64 (or (:base64 c) (:data c))]
                   (when (and b64 (seq (str b64)))
                     {:media_type (str mt) :base64 (str b64)}))))
             (or contexts []))))

(defn- make-session!
  [{:keys [project console quit! on-state resume-record]}]
  (let [project (or project "default")
        ;; A SESSION ID IS STABLE NOW. It used to be `<project>#<nanoTime>`,
        ;; which named an OPEN, not a session — so nothing could ever be
        ;; resumed, and a reconnecting client got a *different* session for the
        ;; same project. A UUID rides on the prefix the log pane already reads
        ;; (`grog.chat/session-tag`), so attribution is unchanged.
        id (or (:id resume-record) (session-store/new-id project))
        queue (LinkedBlockingQueue.)
        ;; tools `tool_search` attached in this session, carried turn to turn.
        ;; An atom of a VECTOR, not a bare vector: the turn's reset must be a
        ;; mutation the send fn can see, since it closes over the atom.
        !loaded-tools (atom (vec (or (:loaded-tools resume-record) [])))
        model (or (:model resume-record) (session-model project))
        ;; THE PARKED ENDPOINT COMES BACK WITH THE PARKED MODEL. A record stores
        ;; both halves of the choice (`:model` AND `:url`), and resolving the id
        ;; against the machine-wide config instead — which is what this used to
        ;; do — handed a resumed session its old model id pointed at whatever
        ;; endpoint grog.edn named by then. That is the crosstalk a user sees as
        ;; "my parked tab came back on someone else's model": the id was right and
        ;; the transport was wrong, so the turn ran a model the endpoint does not
        ;; serve. A resume passes the record's url as the PIN; a fresh session has
        ;; no record and falls through to the config seed.
        pin-url (:url resume-record)
        mstatus (model-status model nil pin-url)
        state (chat/make-state {:project project
                                ;; the same id the server stamps on the wire —
                                ;; see `chat/session-tag` for why the log needs it
                                :session-id id
                                ;; THIS SESSION'S PROJECT's chat id, not the
                                ;; process-global active project's. The global
                                ;; resolves whatever tab the user looked at last,
                                ;; so two sessions on different projects were
                                ;; handed the SAME chat id — two conversations
                                ;; claiming one identity. A chat id identifies a
                                ;; conversation, so it must come from the project
                                ;; the session actually belongs to.
                                :chat-id (or (:chat-id resume-record)
                                             (projects/project-chat-id project))
                                ;; a RESUMED session keeps the model it parked
                                ;; with: the choice is part of what a park
                                ;; preserves, not a fresh default.
                                :model (or (:model mstatus) (:model resume-record))
                                :model-label (:label mstatus)
                                :provider (:provider mstatus)
                                :url (:url mstatus)})
        {:keys [connected running? trust]} state
        cwd (or (some-> (projects/project-dir project) str) (System/getProperty "user.dir"))
        ;; THE CONVERSATION COMES BACK. This atom IS what makes a parked session
        ;; worth parking: the next `run-turn!` replays it.
        !messages (atom (session-store/messages resume-record))
        ;; THE `/q` CONVERSATION. A SEPARATE message list with no system
        ;; message, no session history and no MCP tools: a `/q` asks the model
        ;; in an EMPTY context, and a turn that follows it never sees the
        ;; question or the answer. It is its own thread — the next `/q` replays
        ;; THIS list — and it is deliberately NOT in the session record, so a
        ;; scratch lookup does not come back after a park.
        !queries (atom [])
        ;; the `!queries` atom a `/q` turn was handed, so a second `/q` typed
        ;; mid-answer is REFUSED instead of forking the thread it continues.
        !q-sent (atom nil)
        !archive-state (atom (or (:archive-state resume-record)
                                 {:next-message-id 1 :next-archive-id 1 :archives {}}))
        !mcp (atom nil)
        !cancel (atom false)
        !steer (atom [])
        !tasks (atom [])
        !approvals (atom {})
        !questions (atom {})
        ;; trust rides in the record too — a resumed session comes back as it was
        ;; left. Only ever restored to what the file says; a park never turns
        ;; auto-approve ON by accident.
        _ (when resume-record (reset! trust (boolean (:trust resume-record))))
        ;; THE AUTO-PARK CLOCK. Separate from `:updated-at` on the record on
        ;; purpose: the record is written at every turn end, so deriving idleness
        ;; from it would make a session look freshly used every time it finished
        ;; a turn. This is touched only by things that mean someone is engaged.
        !last-active (atom (System/currentTimeMillis))
        ;; HOW MANY CLIENTS ARE LOOKING AT THIS SESSION RIGHT NOW.
        ;;
        ;; This is a WATCH count, not a subscriber count, and the distinction is
        ;; load-bearing. The spine itself subscribes to every session it opens (it
        ;; has to: that is how events reach the broadcast hub), so a subscriber
        ;; count is 1 from birth and never falls — which made auto-park see every
        ;; session as watched and park NONE of them. A watch is a CLIENT saying
        ;; "this one is mine at the moment", over the wire, and it is the only
        ;; signal that actually tracks a human's attention.
        !watchers (atom 0)
        touch! (fn [] (reset! !last-active (System/currentTimeMillis)))
        ;; CLAIM THE PROJECT LOCK. A project's state — memory db, dialog,
        ;; per-project server configs, generated rules — is a shared-on-disk
        ;; resource, and two writers corrupt each other. `grog.session` has
        ;; implemented this lock all along (`claim!`/`holder`), but nothing in the
        ;; loop adapter ever CALLED it: only `release!` ran, on detach. So the lock
        ;; file was never written, `holder` never reported anything, and two
        ;; sessions could work one project's state dir concurrently with nothing
        ;; noticing. Claiming here (the one place a session is born) and releasing
        ;; in `detach-fn!` makes the pair symmetric and the protection real.
        ;;
        ;; A FOREIGN HOLDER IS REPORTED, NOT FATAL: the user may well have meant to
        ;; open the same project twice (two tabs on one repo is a normal way to
        ;; work), and killing the open would be a worse failure than the risk it
        ;; avoids. `claim!` takes the lock over a stale/foreign one either way, so
        ;; the LAST opener owns it — the honest resolution for two tabs in one
        ;; process, and a loud line in the transcript for two grog processes.
        _ (let [held (try (session/holder project) (catch Throwable _ nil))]
            (when held
              (line! state (str "[grog] this project is also open in "
                                (session/holder-desc held)
                                " — two sessions writing one project's state can "
                                "corrupt it; close the other one if you did not mean this")))
            (try (session/claim! project) (catch Throwable _ nil)))
        ;; metadata for the park list: turns + the last thing said each way
        !turns (atom (long (or (:turns resume-record) 0)))
        !last-user (atom (:last-user resume-record))
        !last-assistant (atom (:last-assistant resume-record))
        !created-at (atom (long (or (:created-at resume-record)
                                    (System/currentTimeMillis))))
        _ (when on-state (on-state state))

        ;; --- the record: park, resume, destroy ----------------------------
        ;;
        ;; A PARKED session is a FILE, not a thread. What a park keeps lives in
        ;; `grok.session-store`; what is closed here (the MCP transport, the
        ;; worker) is plumbing a resume rebuilds from the record. DESTROY is the
        ;; separate, explicit operation — a park must never be a quiet delete.

        pending-kind
        (fn []
          (cond (seq @!approvals) :approval
                (seq @!questions) :question
                :else nil))

        ;; WHERE the record says this session is, derived from the live atoms so
        ;; there is exactly one answer. The FILE is a view of these, never a
        ;; second source of truth.
        record-status
        (fn []
          (cond
            @running?      :running
            (pending-kind) :needs-input
            :else          :parked))

        snapshot-record
        (fn []
          (session-store/record
           {:id id :project project
            :snapshot (chat/snapshot state)
            :messages @!messages
            :archive-state @!archive-state
            :loaded-tools @!loaded-tools
            :turns @!turns
            :last-user @!last-user
            :last-assistant @!last-assistant
            :status (record-status)
            :pending (pending-kind)
            :created-at @!created-at}))

        ;; ------------------------------------------------------------------
        ;; USAGE — accumulated ONCE per turn, folded into the session totals.
        ;;
        ;; A turn makes SEVERAL billed calls (one per tool step) and `run-turn!`
        ;; already sums them (`merge-usage`) into its `:usage`. Everything here is
        ;; about folding THAT per-turn total into the SESSION, which is what the
        ;; status bar shows — so the number is a measurement, never a guess.
        ;;
        ;; `!turn-usage` holds the turn's total while it is in flight, written by
        ;; `on-event` from the loop's own `:usage` segment. The loop emits that on
        ;; every step it COMPLETES, terminal or not, which is what makes a turn
        ;; that then THROWS countable: the success path has `res :usage`, and the
        ;; failure path has whatever the last completed step reported.
        ;;
        ;; `!usage-recorded?` IS A BOOLEAN, deliberately not "the value I
        ;; recorded". Both paths carry an ABSOLUTE per-turn total rather than a
        ;; delta, so comparing values cannot tell "already folded in" from "a
        ;; different total" — and a turn that both succeeded and unwound would be
        ;; counted twice. Reset at turn start, set on the first fold.
        !turn-usage (atom nil)
        !usage-recorded? (atom false)
        record-usage!
        (fn [u]
          (when (and (map? u) (seq u) (not @!usage-recorded?))
            (reset! !usage-recorded? true)
            (let [{:keys [usage publish?]} (fold-usage @(:usage state) u)]
              (reset! (:usage state) usage)
              ;; PUBLISH WHENEVER THERE IS ANYTHING TO SAY. It used to be gated on
              ;; `(pos? tok)`, so a provider that prices per call without
              ;; reporting tokens (some gateways do) left the money figure frozen
              ;; — the one number a user watching spend is looking for.
              (when publish? (chat/publish! state {:type :content :content publish?})))))

        persist!
        (fn []
          (try (session-store/save! (snapshot-record))
               (catch Throwable e
                 (sdbg! state "session record write failed:" (.getMessage e))
                 ;; SAY IT IN THE TRANSCRIPT. A session that silently cannot be
                 ;; resumed is a promise the app is not keeping, and the user
                 ;; would find out by losing a conversation.
                 (line! state (str "[grog] could not save this session's state ("
                                   (.getMessage e) ") — it will not survive a restart")))))

        ;; DETACH — "I am done looking at this tab", not "throw this away".
        ;; Side effects only; the CALLER decides whether this process drops it
        ;; from its registry (`close` does, a mid-turn park does not).
        ;;
        ;; A DETACH DOES NOT KILL A RUNNING TURN. It used to stop the MCP child
        ;; unconditionally, so closing the tab of a session mid-turn destroyed the
        ;; tool server the turn was talking to: the turn then failed on its next
        ;; tool call, and the record — written at TURN END — had nothing from the
        ;; turn at all. That made "background a tab and come back to it" a story
        ;; about a feature that is nearly there, and the nearly is the whole
        ;; problem: from the outside, a killed turn and an aborted one look the
        ;; same, so the tab's state would claim a turn is in flight that has in
        ;; fact been dead for a minute.
        ;;
        ;; So a DETACHED session with a turn in flight KEEPS ITS WORKER and its
        ;; MCP child, and gives back the project lock — the lock is a claim about
        ;; who may write, and a parked-but-running session is still writing. The
        ;; turn ends on its own, writes its record, and the session then goes
        ;; quiet. A destroy, a shutdown, or an explicit stop still ends it at
        ;; once: those are all "stop", and this is "look away".
        detach-fn!
        (fn [reason]
          ;; …UNLESS THE TURN HAS BEEN CALLED OFF. "Look away" keeps the work
          ;; running; a STOP, a DESTROY, or a SHUTDOWN is the other word
          ;; entirely, and keeping a child alive for a turn nobody wants would
          ;; leak an MCP process past the app. `!cancel` is set by both stop
          ;; paths, and `!shutting-down` by the server's teardown, which closes
          ;; every session on the way out.
          (let [busy? (and (not @!cancel) (not @!shutting-down)
                           (boolean (or @running? (pos? (queue-depth-of queue)))))]
            (if busy?
              (sdbg! state "detached:" (name (or reason :client))
                      "with a turn in flight — keeping the worker and the MCP child")
              (do
                (when-let [c @!mcp] (try (mcp/stop! c) (catch Throwable _ nil)))
                (reset! !mcp nil)
                (reset! connected false)
                (session/release! project))))
          ;; THE RECORD, ALWAYS, AND BEFORE ANYTHING ELSE. A detach is the last
          ;; moment this process is guaranteed to be alive (a client-close may be
          ;; followed by the window going away), so the conversation is written
          ;; here whether or not a turn is in flight. `persist!` records `:running`
          ;; as the status when it is set, and `session-store/observed-state`
          ;; derives `:interrupted` for a record whose writer is gone — so a
          ;; mid-turn record is resumable rather than a tombstone, and a turn that
          ;; finishes after the detach writes the completed one over it.
          (persist!)
          ;; THE LAST CHILD IS STOPPED FOR EVERY REASON THAT ENDS A SESSION.
          ;; The busy branch above skipped the stop for "look away"; a destroy,
          ;; a park, a shutdown and a client-close all end it, and a parked
          ;; session must not hold an MCP process at all (that is what a park
          ;; is for). Closing the tab is `:client-close`, which is a detach, not
          ;; a park — the session stays live in the spine and keeps working.
          (when-not (= :client-close reason)
            (when-let [c @!mcp] (try (mcp/stop! c) (catch Throwable _ nil)))
            (reset! !mcp nil)
            (reset! connected false))
          (sdbg! state "detached:" (name (or reason :client)) "status=" (name (record-status)))
          nil)

        ;; DESTROY — the only path that removes the record.
        destroy-fn!
        (fn []
          ;; inline the stop (stop-fn! is bound further down): a destroy must
          ;; not leave a turn running against a conversation that is about to go
          (reset! !cancel true)
          (doseq [[_ {:keys [p]}] @!approvals] (deliver p :reject))
          (doseq [[_ p] @!questions] (deliver p {:cancelled true :answer nil}))
          (detach-fn! :destroy)
          (try (session-store/delete! project id) (catch Throwable _ nil))
          (sdbg! state "session record deleted")
          nil)

        ;; --- the two blocking bridges -------------------------------------
        approve!
        (fn [{:keys [name arguments summary]}]
          (if @(:trust state)
            :approve
            (let [aid (str (random-uuid))
                  p (promise)]
              ;; keep the NAME with the promise: answering :approve-tool must
              ;; whitelist THIS tool, and :yolo has to flip session trust.
              (swap! !approvals assoc aid {:p p :name (str name)})
              (chat/publish! state {:type :approval
                                    :id aid
                                    :name (str name)
                                    :args arguments
                                    :summary (str summary)})
              ;; TELL A TAB THAT COMES BACK. `:approval` above is a LIVE event,
              ;; and the spine's stream has no replay: a tab detached when the
              ;; turn asked kept nothing, so re-attaching showed a turn
              ;; "running" with no dialog while the wait below was on its way to
              ;; rejecting ten minutes later on a timer's say-so. The record is
              ;; written HERE, at the ask, so `session` can say what it is
              ;; waiting on and the tab can offer it — see
              ;; `:session-attach`'s re-run of `:pending-approval`.
              (persist!)
              (let [d (deref p answer-timeout-ms ::timeout)]
                (swap! !approvals dissoc aid)
                (case d
                  ::timeout
                  (do (line! state (str "[grog] approval for " name " timed out — rejected"))
                      :reject)

                  ;; YOLO is a MODE, not a one-off: it has to flip session trust
                  ;; (which the status bar and every later gate read) — the bug
                  ;; was delivering :yolo to the loop and stopping there.
                  :yolo
                  (do (reset! (:trust state) true)
                      (chat/publish! state {:type :trust :value true})
                      (line! state "trust (yolo) mode: ON — tool calls auto-approved")
                      :approve)

                  ;; "approve tool" persists the name so later sessions skip it
                  :approve-tool
                  (do (try (ecacfg/approve-tool! (str name)) (catch Throwable _ nil))
                      :approve)

                  ;; THE ASK IS OVER, so the record must stop claiming it is
                  ;; waiting on one: a resumed tab that showed the dialog for an
                  ;; approval that was answered an hour ago is a dead control.
                  (let [v (or d :reject)]
                    (persist!)
                    v))))))

        ask-user!
        (fn [{:keys [prompt options allow-freeform?]}]
          (let [qid (str (random-uuid))
                p (promise)]
            (swap! !questions assoc qid p)
            (touch!)
            ;; `:answer` is a local callback: it cannot ride in a record, so a
            ;; resumed tab gets the real one from the SPINE (`:question`), and
            ;; this one only serves the live stream.
            (chat/publish! state {:type :question
                                  :prompt (str prompt)
                                  :options (when (seq options) (vec options))
                                  :allowFreeform? (not (false? allow-freeform?))
                                  :answer (fn [res] (deliver p res))})
            ;; SEE `approve!`: the live `:question` has no replay, so a tab
            ;; detached while the model was waiting kept nothing. This records
            ;; `:needs-input` AT THE ASK, so re-attaching can offer it.
            (persist!)
            (let [r (deref p answer-timeout-ms ::timeout)]
              (swap! !questions dissoc qid)
              ;; the ask is over, so the record must stop claiming it is waiting
              ;; on one — same reasoning as the approval's `persist!`
              (persist!)
              (if (= r ::timeout)
                "[no answer — the user did not respond]"
                (if (:cancelled r)
                  "[the user cancelled the question]"
                  (str (:answer r)))))))

        load-skill!
        (fn [skill-id]
          (let [f (try (requiring-resolve 'grog.skills/render-skill-for-prompt)
                       (catch Throwable _ nil))]
            (if f
              (f (str skill-id))
              (let [d (try (requiring-resolve 'grog.skills/discover-skill-records!)
                           (catch Throwable _ nil))
                    recs (when d (try (d) (catch Throwable _ nil)))]
                (if (and (nil? skill-id) (seq recs))
                  (str "available skills: " (str/join ", " (map :id (vals (:by-id recs)))))
                  (str "no skill loader available for " (pr-str skill-id)
                       " (grog.skills exposes no renderer)"))))))

        view-image!
        (fn [{:keys [path]}]
          (let [f (abs-path cwd path)]
            (when-not (.exists ^File f) (throw (ex-info (str "no such image: " f) {})))
            (let [name (str/lower-case (str (.getName ^File f)))
                  mt (cond (str/ends-with? name ".png") "image/png"
                           (or (str/ends-with? name ".jpg") (str/ends-with? name ".jpeg")) "image/jpeg"
                           (str/ends-with? name ".gif") "image/gif"
                           (str/ends-with? name ".webp") "image/webp"
                           :else (throw (ex-info (str "unsupported image type: " name) {})))
                  b64 (.encodeToString (Base64/getEncoder) (java.nio.file.Files/readAllBytes (.toPath ^File f)))]
              {:text (str "attached " f " (" mt ")")
               :error? false
               :image {:media_type mt :base64 b64}})))

        ;; THE STALL KNOBS, resolved once per session: `:llm :socket-timeout-sec`
        ;; (how long a silent provider is tolerated per attempt) and `:llm
        ;; :stream-retries` (how many times an attempt that received NOTHING is
        ;; re-sent). Both were hard-coded in the transport (300s / no retry), so a
        ;; transient stall killed the turn with a bare `Read timed out` and there
        ;; was nothing to tune. Every run-turn! in this session — main and
        ;; subagent — merges these, so a subagent cannot silently keep the old
        ;; behaviour. `:on-retry` is supplied per call site: only the turn the user
        ;; is watching should announce its retries.
        stall-opts
        (fn [& [overrides]]
          (merge {:socket-timeout-ms (try (config/llm-socket-timeout-ms)
                                          (catch Throwable _ 300000))
                  :stream-retries (try (config/llm-stream-retries)
                                       (catch Throwable _ 2))}
                 overrides))

        spawn-agent!
          ;; a nested loop: isolated message list, the SAME approval gate — a
          ;; subagent must not be a way to run a shell command the user would have
          ;; refused.
          ;;
          ;; VISIBLE PROGRESS, NOT A SECOND TRANSCRIPT. Child answers and tool
          ;; output still do not fan out into the parent's transcript (the parent
          ;; gets the final answer as the tool result); what DOES appear is
          ;; `[subagent] started…`, a bounded/step progress line, and
          ;; `[subagent] finished…`. Without these, the parent blocked inside
          ;; `spawn_agent` with no event fanned out at all, so a long review looked
          ;; exactly like a hung window.
          ;;
          ;; BOUNDED AND STOPPABLE. A subagent is a second model loop the user
          ;; cannot see or steer directly, so it has a hard step cap and receives
          ;; the parent's `:cancel` atom: pressing Stop cuts the child's stream
          ;; instead of waiting for the child to finish first.
          ;;
          ;; SUBS RUN THE SESSION'S MODEL. This used to pick the SMALL slot (and
          ;; before that, resolve the ACTIVE id against the small transport,
          ;; which 404'd). There is one model now, so a subagent runs the same
          ;; one the session does.
          (fn [{:keys [prompt] :as args}]
            (let [prompt (str prompt)
                  child-cwd (or (:cwd args) cwd)
                  child-llm (merge (session-llm state)
                                   (stall-opts {:on-retry nil}))
                  child-budget (try (models/context-budget-for (:url child-llm)
                                                               (:model child-llm))
                                    (catch Throwable _ nil))
                  !steps (atom 0)
                  !last-tool-line-ms (atom 0)
                  child-on-event
                  (fn [seg]
                    (case (:kind seg)
                      :context
                      (let [n (swap! !steps inc)
                            est (:estimate seg)
                            lim (:limit seg)
                            pct (when (and (number? est) (number? lim) (pos? (long lim)))
                                  (long (Math/round (* 100.0 (/ (double est) (double lim))))))]
                        (when (and (number? est) (number? lim) (pos? (long lim)))
                          (line! state (str "[subagent] step " n " — prompt ~" (long est)
                                            " / " (long lim) " tokens"
                                            (when pct (str " (" pct "%)"))))))
                      :tool
                      (let [raw (str (:text seg))
                            now (System/currentTimeMillis)]
                        (when (and (not (str/starts-with? raw "  "))
                                   (seq (str/trim raw))
                                   (> (- now (long @!last-tool-line-ms))
                                      (long subagent-progress-min-ms)))
                          (reset! !last-tool-line-ms now)
                          (line! state (str "[subagent] tool: " (one-line raw 180)))))
                      :line
                      (let [txt (one-line (:text seg) 240)]
                        (when (seq txt) (line! state (str "[subagent] " txt))))
                      nil))
                  child-max-steps (subagent-max-steps)]
              (line! state (str "[subagent] started — " (one-line prompt 180)))
              (try
                (let [res (loop/run-turn! {:llm child-llm
                                         :message prompt
                                         :cwd child-cwd
                                         :mcp @!mcp
                                         :max-steps child-max-steps
                                         :max-context-tokens child-budget
                                         :system loop/default-system-prompt
                                         :cancel !cancel
                                         :approve approve!
                                         :approval :mutating
                                         :on-event child-on-event})
                      st (:status res)
                      steps (long (or (:steps res) @!steps 0))]
                  (line! state (str "[subagent] finished — " (name (or st :done))
                                    ", " steps " step(s)"
                                    (when (= :cancelled st) " (stopped by you)")))
                  (or (not-empty (str/trim (str (:text res))))
                      (str "[subagent finished with status " st " and no answer]")))
                (catch Throwable e
                  (line! state (str "[subagent] failed — " (.getMessage e)))
                  (throw e)))))

        ;; PROCEDURES live under the ACTIVE PROJECT (`<proj>/procedures/`), and the
        ;; tool exists only when there is a project to read them from — a tool that
        ;; can only explain its own absence is a lie (`grog.agent.tools` header).
        ;;
        ;; RESOLVED PER CALL, NOT CAPTURED HERE. This used to be a `File` computed
        ;; once and closed over for the life of the session, so a session kept the
        ;; directory of whichever project was active AT CREATION TIME. `/project`
        ;; changed the global atom without re-resolving it, and on a spine serving
        ;; several projects at once the atom is shared — so the tool read a stale,
        ;; possibly other-project's `procedures/`. A file present and valid in the
        ;; conversation's own project was reported absent. Resolve at call time and
        ;; the staleness and the bleed both go away.
        procedure-dir-fn
        (fn []
          (when-let [d (projects/project-dir (config/active-project-name))]
            (procedures/procedures-dir (str d))))
        st (tools/session-tools {:ask-user! ask-user!
                                 :load-skill! load-skill!
                                 :spawn-agent! spawn-agent!
                                 :view-image! view-image!
                                 :procedure-dir procedure-dir-fn
                                 :!procedure-run procedures/run-procedure
                                 :!tasks !tasks})
        connect-fn!
        (fn []
          (when-not @connected
            (when (mcp-enabled?)
              (try
                (let [conn (mcp/start! (mcp/server-spec project))]
                  (mcp/handshake! conn)
                  (reset! !mcp conn)
                  (sdbg! state "loop: MCP up," (count (mcp/list-tools! conn)) "tools"))
                (catch Throwable e
                  (sdbg! state "loop: MCP unavailable:" (.getMessage e))
                  (line! state (str "[grog] MCP unavailable — local tools only: " (.getMessage e))))))
            (reset! connected true)))

        on-event
        (fn [seg]
          (case (:kind seg)
            :answer   (chat/publish! state {:type :content
                                            :content {:type "text" :text (str (:text seg))}})
            :thinking (chat/publish! state {:type :content
                                            :content {:type "thinking" :text (str (:text seg))}})
            :tool     (chat/publish! state {:type :content
                                            :content {:type "toolCallRun" :summary (str (:text seg))}})
            ;; THE RATE, as a line in the transcript. It is not a status-bar
            ;; field: the live number there is ticked by the CLIENT (the only
            ;; party that sees deltas arrive), and this is the MEASURED value it
            ;; settles onto. Don't put the same quantity in two places and let
            ;; them disagree.
            ;;
            ;; The `:usage` branch used to be a bare `nil` with no explanation —
            ;; the loop emits `{:kind :usage :text (pr-str @!usage)}` on every
            ;; terminal step and it was thrown away here. That was survivable
            ;; while the loop's own result was folded in below (the meter got
            ;; its number either way), but it is exactly the wrong default for a
            ;; wire protocol: a segment the loop took the trouble to emit, and
            ;; which a REMOTE client would need, silently disappearing because
            ;; this client happened to have a faster path.
            ;;
            ;; ITS OWN CONTENT TYPE, NOT "text". The measured rate is a DIAGNOSTIC
            ;; that happens to ride the content channel, not part of the answer —
            ;; and sending it as "text" said the opposite. The renderer maps
            ;; "text" -> :answer, so the line was painted in the ANSWER colour and
            ;; arrived as another :answer chunk, which the transcript's
            ;; consecutive-run coalescing merged straight INTO the answer blob.
            ;; That is where "no newline before the score" came from: it was never
            ;; a separate segment, so there was no boundary to space. `"rate"` gets
            ;; its own kind on the renderer side and is styled and spaced as the
            ;; aside it is.
            :rate     (chat/publish! state {:type :content
                                            :content {:type "rate" :text (str (:text seg))}})
            ;; THE LOOP'S OWN RUNNING TOTAL FOR THIS TURN. It is emitted on every
            ;; step the loop COMPLETES — terminal or not — which is what makes a
            ;; turn that subsequently throws countable (see `record-usage!`).
            ;;
            ;; DELIBERATELY NOT `swap! (:usage state) merge u`. That was the old
            ;; branch, and it was wrong twice over: it merged a SNAKE_CASE
            ;; per-turn map (`:prompt_tokens`, `:total_tokens`) straight into the
            ;; session's SESSION totals, so it neither accumulated correctly nor
            ;; used the one spelling every reader of that atom expects — and it
            ;; left the noise in every snapshot and every session record. The
            ;; session totals are written in exactly one place, from a translated
            ;; number: `record-usage!`.
            :usage    (when-let [u (try (edn/read-string (str (:text seg)))
                                        (catch Throwable _ nil))]
                        (when (map? u) (reset! !turn-usage u)))
            ;; CONTEXT PRESSURE, ONCE PER REQUEST. The loop emits this right
            ;; before it POSTs a step, so the status bar can show how FULL the
            ;; window is: `55K / 128K · 43%`.
            ;;
            ;; IT IS NOT A TRANSCRIPT SEGMENT. A segment landing mid-step
            ;; would split a running answer or thinking block in two (see
            ;; `line-of`), so it is folded into the session's usage map and
            ;; published as one `usage` content event: the status bar's number
            ;; is a property of the SESSION, like the token total it sits beside.
            ;;
            ;; STORED IN THE USAGE ATOM because that is the one map the
            ;; status bar renders AND every session record/snapshot carries —
            ;; a field of its own would have to be plumbed through the
            ;; server's snapshots, the shadow state and the record format by
            ;; hand. The three keys are ABSOLUTE, like the token totals: a
            ;; replace, never a sum, so a number cannot accumulate.
            ;;
            ;; `contextBaselineTokens` is ALWAYS published, even as 0: the
            ;; renderer merges usage patches, so omitting the key on the first
            ;; report (or after `/clear`) would leave a stale baseline on screen.
            ;; Each report advances the baseline to the preceding report, so two
            ;; consecutive steps show their own current and previous context sizes.
            :context  (let [limit (:limit seg)
                            limit (when (and (number? limit) (pos? (long limit)))
                                    (long limit))
                            tokens (when limit (long (or (:estimate seg) 0)))]
                        (when limit
                          (let [[_ new] (swap-vals! (:usage state)
                                                    (fn [usage]
                                                      (assoc usage
                                                             :context-limit limit
                                                             :context-tokens tokens
                                                             :context-baseline-tokens
                                                             (long (or (:context-tokens usage) 0)))))]
                            (chat/publish! state
                                           {:type :content
                                            :content {:type "usage"
                                                      :contextTokens tokens
                                                      :contextLimit limit
                                                      :contextBaselineTokens
                                                      (:context-baseline-tokens new)}}))))
            nil))

        q-turn!
        ;; "A `/q` RANDOM LOOKUP: the model as a search box, for `q-text`.
        ;;
        ;; Its context is `@!queries` ONLY — no system prompt, no session history,
        ;; no tool SCHEMAS (the toolbelt is still supplied, so a lookup that needs
        ;; `brave_web_search` or `run_bash` can use one, and the loop attaches a
        ;; schema on demand through `tool_search`), and no MCP tools. MCP is
        ;; deliberately absent: `:mcp` nil starts no server and sends no tool,
        ;; because a lookup must not reach an external system. What comes back is
        ;; RENDERED into the transcript (through `on-event`) and nothing else:
        ;; `!messages`, `!last-user`, `!last-assistant`, the project dialog and
        ;; `!turns` are NOT touched, so the next real turn carries no trace of
        ;; it. The next `/q` replays `@!queries`, so successive lookups continue
        ;; each other. Typing `/q` alone shows the scratch thread and sends
        ;; nothing. One `/q` at a time: a second typed mid-answer is refused,
        ;; because it would fork the thread the first one continues."
        (fn [state text cwd]
          (let [qtxt (str/trim (str (or (:query text) "")))]
            (cond
              (str/blank? qtxt)
              (do (let [qs (seq (filter #(:query %) @(:history state)))]
                    (if qs
                      (do (line! state (str "queries — " (count qs)
                                            " question/answer pair(s) in the scratch thread; nothing sent"))
                          (doseq [l qs] (println (str "  " (:user l))))
                          (doseq [l qs] (println (str "  -> " (:assistant l)))))
                      (do (line! state "queries: none yet — /q <question> asks in an empty context")
                          (println "queries: none yet — /q <question> asks in an empty context"))))
                  {:status :done :messages @!messages :steps 0 :usage nil
                   :text "" :loaded-tools (vec @!loaded-tools)})

              (not (identical? !queries @!q-sent))
              (do (line! state "[grog] a query is still answering — wait for it, or stop it first")
                  {:status :done :messages @!messages :steps 0 :usage nil
                   :text "" :loaded-tools (vec @!loaded-tools)})

              :else
              (do
                (line! state (str "query: " qtxt))
                (reset! !q-sent !queries)
                (let [qres
                      (loop/run-turn!
                       {:llm (merge (session-llm state) (stall-opts {:on-retry nil}))
                        ;; the session's toolbelt, but NO schemas on the wire
                        :extra-tools (:tools st)
                        :local-handlers (:handlers st)
                        :cwd cwd
                        ;; THE READ-ONLY BELT: `portable-tools?` keeps only the
                        ;; names in `tools/portable-tool?` (read_file, find_files,
                        ;; grep, list_dir, directory_tree) — no write_file,
                        ;; edit_file, shell, ask_user, spawn_agent, procedure,
                        ;; task, skill, view_image, git, move_file, chron — and no
                        ;; `tool_search`, which would attach them one call at a
                        ;; time. The handler table is filtered to the SAME names.
                        :portable-tools? true
                        :history @!queries
                        :message qtxt
                        :on-event on-event
                        ;; the REAL archive state, deliberately: archive ids must
                        ;; stay unique against the ids of the real messages
                        :archive-state !archive-state
                        :cancel !cancel
                        :max-steps (try (config/chat-tool-loop-limit)
                                        (catch Throwable _ nil))
                        ;; the session's model and window, so a `/q` obeys the
                        ;; same preferences as everything else
                        :max-context-tokens (try (models/context-budget-for
                                                  (:url (session-llm state))
                                                  (:model (session-llm state)))
                                                 (catch Throwable _ nil))
                        ;; nothing is loaded or searched, so neither the cap
                        ;; nor the threshold applies to a lookup
                        :tool-threshold (try (config/tool-search-threshold)
                                             (catch Throwable _ nil))
                        :on-overflow (fn [{:keys [limit attempt]}]
                                       (when limit
                                         (try (models/remember-context-window!
                                               (:url (session-llm state))
                                               (:model (session-llm state))
                                               limit)
                                              (catch Throwable _ nil)))
                                       (line! state (str "[grog] query context overflow — "
                                                         (if limit
                                                           (str "the model's window is " limit " tokens")
                                                           "the model's window is unknown")
                                                         "; distilling the query thread and retrying"
                                                         (when (> (long (or attempt 1)) 1)
                                                           (str " (attempt " attempt ")")))))
                        :on-retry (fn [{:keys [attempt retries error wait-ms rate-limited?]}]
                                    (when (pos? (long (or attempt 0)))
                                      (line! state (str "[grog] query: "
                                                        (if rate-limited? "rate limited" "stalled")
                                                        " (" (.getMessage ^Throwable error)
                                                        ") — retrying in "
                                                        (long (/ (long wait-ms) 1000))
                                                        "s (attempt " (long attempt)
                                                        " of " (long retries) ")"))))})]
                  ;; ONE usage record per finished `/q`: it runs at most one step
                  ;; (no tools), and `record-usage!` records once per turn.
                  (when (and (= :done (:status qres)) (> (long (or (:steps qres) 0)) 0))
                    (record-usage! (:usage qres)))
                  (when (= :done (:status qres))
                    ;; the thread ADVANCES only on a finished query, and a system
                    ;; message is dropped: `/q` has none.
                    (reset! !queries (vec (filter #(not= "system" (:role %))
                                                  (:messages qres)))))
                  (if-let [qa (and (= :done (:status qres))
                                   (not-empty (str/trim (str (:text qres)))))]
                    ;; the TRANSCRIPT shows the question and its answer; the
                    ;; engine's `:history` carries the pair so that `/q` alone can
                    ;; list it. The next real turn reads `:history` for /jobs and
                    ;; the dialog — never for its context.
                    (do (reset! (:history state)
                                (conj (vec @(:history state))
                                      {:user (str text) :query true :assistant qa}))
                        (sdbg! state "query turn: done steps=" (:steps qres))
                        (assoc qres :text ""))
                    (do (when-not (= :done (:status qres))
                          (line! state (str "[grog] the query did not complete ("
                                            (name (or (:status qres) :failed))
                                            ") — the query thread is unchanged")))
                        (assoc qres :text ""))))))))
        send-fn
        (fn [_history text contexts]
          (connect-fn!)
          (reset! running? true)
          (reset! !cancel false)
          (reset! !steer [])
          (swap! (:usage state) assoc :turn-tokens 0 :turn-cost 0.0)
          ;; a NEW turn: forget the previous turn's totals and let it be counted
          (reset! !turn-usage nil)
          (reset! !usage-recorded? false)
          (reset! (:last-sent state) (str text))
          (touch!)
          ;; the park list's one-line memory of what this session is about. Short
          ;; on purpose: a list of sessions has room for a glance, not a prompt.
          (reset! !last-user (let [t (str/trim (str text))]
                               (when (seq t) (subs t 0 (min 200 (count t))))))
          ;; THIS SESSION'S project, named explicitly — not the process-global
          ;; active one. See `project-dialog/append-turn!`: resolving the global
          ;; is how a BETA session's turn landed in ALPHA's dialog file.
          (try (project-dialog/append-turn! :user (str text) project) (catch Throwable _ nil))
          (try
            (let [t0 (System/currentTimeMillis)
                  ;; SAY SO when a retry happens — a five-minute silence followed by
                  ;; an error is the thing that made the original failure
                  ;; unreadable. Only THIS call site announces: it is the turn the
                  ;; user is watching. A subagent retries quietly and reports once.
                  turn-stall-opts
                  (stall-opts
                   {:on-retry
                    (fn [{:keys [attempt retries error wait-ms rate-limited?]}]
                      ;; A 429 IS NOT A STALL, and saying it is would name the
                      ;; wrong culprit — the same class of error the stall
                      ;; message exists to avoid. The transport marks the two
                      ;; apart (`:rate-limited?`), so this says which happened:
                      ;; a bucket refilling, or the wire going quiet.
                      (line! state
                             (if rate-limited?
                               (str "[grog] rate limited by the provider ("
                                    (.getMessage ^Throwable error)
                                    ") — retrying in " (long (/ (long wait-ms) 1000))
                                    "s (attempt " (inc (long attempt)) " of "
                                    (inc (long retries)) ")")
                               (str "[grog] LLM read stalled ("
                                    (.getMessage ^Throwable error)
                                    ") — retrying in " (long (/ (long wait-ms) 1000))
                                    "s (attempt " (inc (long attempt)) " of "
                                    (inc (long retries)) ")"))))})
                  ;; THE IMAGES THE USER ATTACHED. `contexts` is ECA's
                  ;; ChatContext list — `{:type "image" :mediaType … :base64 …}`
                  ;; for a pasted image, `{:type "file" :path …}` for a picked
                  ;; or dropped file. It reached this fn correctly shaped and
                  ;; was then DISCARDED, so a pasted screenshot never left the
                  ;; machine: the prompt went as bare text and the model answered
                  ;; about an image it had not been given (see
                  ;; `grog.agent.loop/user-message`).
                  ;;
                  ;; Only IMAGE contexts go to the model. A `file` context is a
                  ;; PATH, not pixels — the spine's own `read-file` tool is how
                  ;; grog reads a file, and inventing an inline block for a path
                  ;; would send the provider a string where it expects bytes.
                  turn-images (user-images contexts)
                  ;; SAY SO when an image could not be attached. A silently
                  ;; dropped image is the bug being fixed, so the ONE case that
                  ;; still drops — an image context with no bytes — is a visible
                  ;; line rather than an empty turn.
                  _ (when (and (seq contexts) (empty? turn-images))
                      (line! state (str "[grog] " (count contexts) " attachment(s) could not be "
                                        "attached — no image bytes were in the prompt")))
                  ;; `/q [text]` — the LOOKUP thread (see `q-turn!`). The
                  ;; `else` is the ordinary turn, unchanged.
                  q? (boolean (re-matches #"(?i)^/q(?:\s.*)?$" (str/trim (str text))))
                  res (if q?
                        (q-turn! state {:query (str/trim (str (or (second (re-matches
                                                                           #"(?i)^/q(?:\s+(.*))?$"
                                                                           (str/trim (str text))))
                                                               "")))} cwd)
                        (loop/run-turn! {:llm (merge (session-llm state) turn-stall-opts)
                                       :message (str text)
                                       :images turn-images
                                       :cwd cwd
                                       :mcp @!mcp
                                       :archive-state !archive-state
                                       :history (let [h @!messages]
                                                  ;; ONE system message, always. The loop
                                                  ;; prepends `:system` itself, so replaying
                                                  ;; the previous turn's list verbatim added a
                                                  ;; SECOND copy of the ~1.6k-token prompt
                                                  ;; every turn — and `compact-messages`
                                                  ;; refuses to elide a leading system
                                                  ;; message, so they accumulated until a long
                                                  ;; session hit the context wall for no
                                                  ;; visible reason. `run-turn!` now returns
                                                  ;; `:messages` with its system message at
                                                  ;; the head; the session owns the
                                                  ;; CONVERSATION, the loop owns the SYSTEM.
                                                  ;; (Roles seen on the wire 2026-10-27:
                                                  ;; turn 2 sent ["system" "system" "user"
                                                  ;; "user" "assistant".])
                                                  (if (= "system" (:role (first h)))
                                                    (vec (next h))
                                                    h))
                                       :system loop/default-system-prompt
                                       :cancel !cancel
                                       :steer !steer
                                       :approve approve!
                                       :approval :mutating
                                       :approved-tools (try (set (ecacfg/read-approved-tools))
                                                            (catch Throwable _ #{}))
                                       ;; UNCAP BY DEFAULT. `chat-tool-loop-limit`
                                       ;; is nil when unset and its docstring says
                                       ;; nil = no limit — so pass nil, NOT a
                                       ;; coerced 12. `(or … 12)` is exactly what
                                       ;; made a documented "unlimited" a hard cap.
                                       :max-steps (try (config/chat-tool-loop-limit)
                                                       (catch Throwable _ nil))
                                       ;; THE CONTEXT BUDGET IS DERIVED FROM THIS
                                       ;; SESSION'S OWN MODEL. Not a global constant:
                                       ;; the user switches between a 32k local server
                                       ;; and a 1M remote one, and one number cannot
                                       ;; be right for both (too big = a hard 400
                                       ;; with no answer; too small = a long
                                       ;; conversation needlessly truncated).
                                       ;; `context-budget` probes the endpoint that
                                       ;; the STATUS LINE shows — the same url and
                                       ;; model this turn POSTs to — and returns nil
                                       ;; when it cannot learn the window. nil is
                                       ;; deliberate: no proactive trim, send the
                                       ;; conversation intact, and let the loop's
                                       ;; overflow recovery learn the real limit from
                                       ;; the first refusal. There is NO hardcoded
                                       ;; fallback here any more: a constant arriving
                                       ;; as a default IS the bug.
                                       :max-context-tokens (try (models/context-budget-for
                                                                 (:url (session-llm state))
                                                                 (:model (session-llm state)))
                                                                (catch Throwable _ nil))
                                       ;; a REAL overflow teaches grog the window.
                                       ;; The loop hands every refusal here so it can
                                       ;; be persisted per (url, model) — the
                                       ;; provider's own ceiling beats any probe, and
                                       ;; the next turn then starts knowing.
                                       ;; A RATE LIMIT THAT SURVIVED THE TRANSPORT'S
                                       ;; OWN RETRIES. That is the loop's other branch:
                                       ;; the transport's ceiling is SECONDS, so a bucket
                                       ;; crossed by a long turn needed a turn-level wait.
                                       ;; It is ANNOUNCED for the same reason a stall is —
                                       ;; a silent multi-minute pause reads as a hang —
                                       ;; and it is the same `:on-retry` shape, so the
                                       ;; caller needs no second callback.
                                       :on-retry (fn [{:keys [attempt retries error
                                                                wait-ms rate-limited?]}]
                                                   (line! state
                                                          (if rate-limited?
                                                            (str "[grog] still rate limited after the transport's retries ("
                                                                 (.getMessage ^Throwable error)
                                                                 ") — waiting " (long (/ (long wait-ms) 1000))
                                                                 "s at turn level, then retrying this step (attempt "
                                                                 (long attempt) " of " (long retries)
                                                                 "). Nothing is lost; the turn keeps its steps.")
                                                            (str "[grog] stalled again (" (.getMessage ^Throwable error)
                                                                 ") — retrying this step in "
                                                                 (long (/ (long wait-ms) 1000)) "s (attempt "
                                                                 (long attempt) " of " (long retries) ")"))))
                                       :on-overflow (fn [{:keys [limit attempt]}]
                                                      (when limit
                                                        (try
                                                          (models/remember-context-window!
                                                           (:url (session-llm state))
                                                           (:model (session-llm state))
                                                           limit)
                                                          (catch Throwable _ nil)))
                                                      (line! state
                                                             (str "[grog] context overflow — "
                                                                  (if limit
                                                                    (str "the model's window is " limit
                                                                         " tokens (learned from the provider)")
                                                                    "the model's window is unknown")
                                                                  "; distilling the conversation and retrying"
                                                                  (when (> (long (or attempt 1)) 1)
                                                                    (str " (attempt " attempt ")")))))
                                       ;; lazy tool loading: keep the session's
                                       ;; loaded set across turns (and let the
                                       ;; threshold be raised to disable laziness)
                                       :loaded-tools @!loaded-tools
                                       :tool-threshold (or (try (config/tool-search-threshold)
                                                                (catch Throwable _ nil))
                                                           nil)
                                       :extra-tools (:tools st)
                                       :local-handlers (:handlers st)
                                       :on-event on-event}))]
              ;; A `/q` TURN IS NOT THE CONVERSATION. `!messages` and the loaded
              ;; tool set belong to the real thread; `q-turn!` already advanced
              ;; its own and returned `:text ""`, so the bookkeeping below is
              ;; skipped entirely — nothing of a lookup is recorded, counted or
              ;; folded into the session's cost.
              (when-not q?
                ;; A `/q` TURN IS NOT THE CONVERSATION. `!messages` and the loaded
                ;; tool set belong to the real thread; `q-turn!` already advanced
                ;; its own and returned `:text ""`, so the bookkeeping below is
                ;; skipped entirely.
                (reset! !messages (:messages res))
                ;; remember which tools `tool_search` attached, for the NEXT turn
                (when (seq (:loaded-tools res)) (reset! !loaded-tools (vec (:loaded-tools res)))))
              ;; A STOPPED TURN SAYS SO, AND SAYS WHERE. Without this the turn ended
              ;; identically to a finished one: no line, no marker, `running?` cleared
              ;; — so a user who pressed Stop could not tell whether it had been
              ;; honoured or whether the answer they then saw was the model's last
              ;; word. The partial answer already streamed to the transcript (it
              ;; arrived live), and this line draws the cut line under it.
              (when (and (not q?) (= :cancelled (:status res)))
                (line! state (str "[grog] stopped by you after " (:steps res) " step(s)"
                                  " — the answer above is partial, and nothing else was run.")))
              ;; USAGE / the cost meter — ONE function, called on EVERY path out
              ;; of a turn (see `record-usage!`, and the `finally` below).
              ;;
              ;; The status bar renders an ECA-shaped content map with CAMELCASE
              ;; keys, and the loop's provider usage is snake_case
              ;; (`{:prompt_tokens … :total_tokens …}`). Translate, accumulate,
              ;; publish — the first version read the wrong key AND published
              ;; `pr-str` of a map the client ignores, so the meter vanished.
              ;;
              ;; IT USED TO LIVE INLINE HERE, i.e. only on the SUCCESS path. A
              ;; turn that then threw — a stall, a 401, an overflow that survived
              ;; recovery — skipped it entirely, so every token it had already
              ;; been billed for was dropped from the session total. That
              ;; under-reported exactly the turns a user looks at hardest (the
              ;; ones that failed), and it looked like a plausible small number
              ;; rather than a bug.
              ;; NOT for a `/q`: `q-turn!` has ALREADY folded its own usage
              ;; into the meter and counted nothing else, and a lookup must not
              ;; touch the turn count, the park list's last answer or the
              ;; project dialog.
              (when-not q?
                (record-usage! (:usage res))
                (swap! !turns inc)
                (when-let [reply (not-empty (str/trim (str (:text res))))]
                  (reset! !last-assistant (subs reply 0 (min 200 (count reply))))
                  (try (project-dialog/append-turn! :assistant reply project) (catch Throwable _ nil)))
                (sdbg! state "loop turn:" (:status res) "steps=" (:steps res)
                       "ms=" (- (System/currentTimeMillis) t0))))
            (catch Throwable e
              ;; a one-line message is not a diagnosis — the crash that killed a
              ;; real bb-dev turn ("String cannot be cast to Associative") named
              ;; no frame at all. Print the stack into the per-instance log.
              (.printStackTrace e)
              (sdbg! state "loop turn failed:" (.getMessage e))
              (let [d (ex-data e)]
                (cond
                  ;; A CONTEXT OVERFLOW THAT SURVIVED THE LOOP'S OWN RECOVERY.
                  ;; The loop already distilled twice before giving up, so this is
                  ;; a model that cannot take the conversation at all. The one
                  ;; thing that must NOT happen is leaving `!messages` as it was:
                  ;; the thread survives (nothing is deleted without the user
                  ;; asking) but the SAME oversized prompt is not re-sent on the
                  ;; next turn to fail identically. Distil what is stored, SAY so,
                  ;; and let the user decide whether to continue, switch model or
                  ;; /clear.
                  (:overflow? d)
                  (let [saved (count @!messages)
                        _ (reset! !messages (ctx/distill @!messages {}))]
                    (line! state (str "[grog] context overflow: " (.getMessage e)))
                    (line! state (str "[grog] the conversation is kept — " saved " message(s) were "
                                      "distilled in place so the next turn can proceed. "
                                      "Pick a larger-context model with /model, or /clear to start over.")))

                  (:stalled? d)
                  ;; A STALL IS ITS OWN KIND OF FAILURE and it gets its own line.
                  ;; `[grog] loop error: Read timed out` (2026-10-22) named no
                  ;; endpoint, no model, no duration and no next step — the user's
                  ;; bug report was the exception text, because that was all there
                  ;; was. The transport now supplies a full sentence; keep the
                  ;; partial answer if the stall happened mid-stream, since the
                  ;; user watched it arrive and it should not be thrown away.
                  (do
                    (line! state (str "[grog] " (.getMessage e)))
                    (when-let [p (not-empty (str/trim (str (:partial-text d))))]
                      (chat/publish! state {:type :content
                                            :content {:type "text"
                                                      :text (str p "\n\n*[cut off by the stall above — "
                                                                   "this is the partial answer]*")}})
                      (try (project-dialog/append-turn! :assistant p project) (catch Throwable _ nil))))

                  ;; A 401 IS ALMOST NEVER "THE KEY IS WRONG". Saying only that
                  ;; sent a user hunting a credential that was fine, while the
                  ;; real faults were a dashboard URL and a key belonging to
                  ;; another host (2026-11-10). The transport knows WHICH endpoint
                  ;; and model it called; name them, then name the two things
                  ;; worth checking in the order they actually cause this.
                  (= 401 (:status d))
                  (let [ep (:endpoint d)
                        mdl (:model d)
                        sent (provider-key (some-> @(:provider state))
                                           (some-> @(:url state)))]
                    (line! state (str "[grog] the endpoint REFUSED the request (HTTP 401): "
                                      ep (when mdl (str " (model " mdl ")"))))
                    (line! state (if sent
                                   (str "[grog] grog DID send a key (from the keyring). Check it is "
                                        "THIS host's key — a `<PROVIDER>_API_KEY` secret — and not "
                                        "another account's `LLM_API_KEY`. grog will not send "
                                        "`LLM_API_KEY` to a host it was not configured for.")
                                   (str "[grog] grog sent NO key: none is stored for this endpoint. "
                                        "Add one with `/secret set <PROVIDER>_API_KEY <key>`.")))
                    (line! state (str "[grog] also check the url is an API root and not a dashboard "
                                      "page: it must look like `https://host/v1`, with NO `#section` "
                                      "anchor at the end.")))

                  :else
                  (line! state (str "[grog] loop error: " (.getMessage e))))))
            (finally
              ;; TOKENS ARE SPENT BEFORE ANYTHING CAN THROW, so this is where a
              ;; FAILED turn is counted. `(:usage res)` above covers the success
              ;; path; `record-usage!` is idempotent per turn, so calling it on
              ;; both is safe, and a turn that threw still reports what it cost.
              ;; The loop hands its accumulator out on every one of its exits
              ;; (`:cancelled`, `:max-steps`, `:done`), and the transport's own
              ;; sum is what `merge-usage` folds it into.
              (record-usage! @!turn-usage)
              (reset! running? false)
              (touch!)
              (chat/publish! state {:type :status :value "idle"})
              ;; THE RECORD IS WRITTEN AT TURN END, not per token: this is the
              ;; only moment the conversation is both settled and interesting.
              ;; It runs in `finally` so a turn that FAILED is still resumable —
              ;; losing the conversation because the last turn errored is the
              ;; worst time to lose it.
              (persist!)))
          @(:history state))

        stop-fn!
        (fn []
          ;; THE FLAG IS NOW ENOUGH. `run-turn!` hands this atom to the transport,
          ;; which polls it per SSE line AND has a watchdog thread that closes the
          ;; in-flight response when the stream has gone quiet — so the stop lands
          ;; mid-completion instead of at the next step boundary. (Before that, this
          ;; fn set a flag nothing read for the length of a whole generation: stop
          ;; "worked" only in the sense that the eventual answer was labelled
          ;; cancelled.)
          (reset! !cancel true)
          ;; `!approvals` now maps id -> {:p promise :name …}; deliver the promise
          (doseq [[_ {:keys [p]}] @!approvals] (deliver p :reject))
          (doseq [[_ p] @!questions] (deliver p {:cancelled true :answer nil}))
          (reset! running? false)
          ;; SAY SO. A Stop that produces no visible line is indistinguishable from a
          ;; click that missed — which is how this bug survived being reported.
          (line! state "[grog] stopping — the answer in flight will be cut off here"))

        clear-fn!
        (fn []
          ;; `/clear` from the engine's point of view. `grog.chat` drops its
          ;; `:history` and publishes the transcript wipe; THIS is the part only
          ;; the adapter can do, because the context a turn replays lives here:
          ;;
          ;;   !messages      the conversation the next `run-turn!` prepends to —
          ;;                  left alone, a "cleared" session still sent every
          ;;                  prior turn (and every tool result) to the model,
          ;;                  which is exactly the reported "context isn't reset"
          ;;   !loaded-tools  tools `tool_search` attached FOR that conversation;
          ;;                  a fresh one re-searches rather than inheriting them
          ;;   !tasks         the todo list — a plan for a conversation that is
          ;;                  gone would otherwise keep being "resumed"
          ;;   !steer/!cancel leftovers from a stopped turn
          ;;
          ;; NOT reset: `!mcp` (a transport, not context — and restarting it per
          ;; `/clear` would be a subprocess churn the user never asked for) and
          ;; the `:usage` session totals (money already spent is not unspent;
          ;; wiping that number would understate the cost of the session).
          (reset! !messages [])
          (reset! !loaded-tools [])
          (reset! !tasks [])
          (reset! !steer [])
          (reset! !cancel false)
          (swap! (:usage state) assoc
                 :turn-tokens 0 :turn-cost 0.0
                 :context-limit 0 :context-tokens 0 :context-baseline-tokens 0)
          ;; Publish the context reset as a usage patch, so the status-bar meter
          ;; does not keep showing the cleared conversation's bars. Session
          ;; tokens and cost are deliberately NOT included — money already spent
          ;; is not unspent.
          (chat/publish! state {:type :content
                                :content {:type "usage"
                                          :contextTokens 0
                                          :contextLimit 0
                                          :contextBaselineTokens 0}})
          ;; SAY what went, so "cleared" is a checkable claim rather than a hope:
          ;; the failure mode this fixes is a wipe that looked like it worked.
          ;;
          ;; `line!` (a PUBLISHED event), not `println`. `println` only reaches the
          ;; turn's console writer — which the CLI has and a HEADLESS/remote client
          ;; does not, so the claim was invisible exactly where the state is most
          ;; hidden. It is a statement about STATE, so it belongs on the wire.
          (line! state (str "context cleared — 0 prior messages; loaded tools and the todo list "
                            "reset (MCP connection and cost totals kept)")))

        set-model-fn
        (fn [nm source & [opts]]
          (let [url (some-> (:url opts) str str/trim not-empty)
                mid (some-> nm str str/trim not-empty)
                ;; A PICK IS PER-SESSION BY DEFAULT (2026-11-10). It used to be
                ;; "one model for the whole machine": every pick wrote grog.edn's
                ;; `:llm :model`/`:llm :url`, so picking a model in ONE tab
                ;; rewrote the default that every OTHER tab — and every project,
                ;; and every parked session — starts on. That is the reported
                ;; crosstalk: tab A switched model, tab B (or a resume, or a new
                ;; project) came up on A's model. There is no honest way for one
                ;; tab's choice to be another tab's default, so the default is
                ;; now changed only when a caller ASKS for it (`:global true` —
                ;; the "make this the default" action), and a plain pick updates
                ;; THIS session's own pinned transport and nothing else.
                global? (boolean (:global opts))]
            ;; A pick made against a transport records that transport ON THE
            ;; SESSION, so the model keeps its own endpoint instead of silently
            ;; inheriting a stale one. The session is the authority here; the
            ;; config is only written when the user asks to make it the default.
            (when (and mid global?)
              ;; THE MACHINE-WIDE DEFAULT, deliberately and only on request.
              (when url
                (try (models/save-model-url! url)
                     (catch Throwable e (sdbg! state "save model url failed:" (.getMessage e)))))
              (try
                (models/save-eca-model! mid)
                (catch Throwable e (sdbg! state "save model failed:" (.getMessage e)))))
            ;; RECENTS are a per-machine SHORTLIST of what you switch between, not
            ;; a statement about what is running — so every pick lands here
            ;; whether or not it was global. `source` is the picker's PLACE, which
            ;; is not a provider — record the resolved provider instead so the
            ;; entry can be LABELLED without re-deriving it.
            (when mid
              (try
                (let [r (resolve-llm mid source nil url)]
                  (models/push-recent! (:url r) (:model r)
                                       (models/provider-prefix-for-url (:url r))))
                (catch Throwable e (sdbg! state "recents push failed:" (.getMessage e)))))
            (when mid
              ;; `url` is passed as the PIN so the resolution lands on the
              ;; transport this pick named (or the session's existing one), never
              ;; on whatever the machine-wide config says.
              (let [ms (model-status mid source url)]
                (reset! (:model state) (:model ms))
                (reset! (:model-label state) (:label ms))
                (reset! (:provider state) (:provider ms))
                (reset! (:url state) (:url ms))
                (chat/publish! state (assoc ms :type :model))
                (let [r (resolve-llm mid source nil url)]
                  (line! state (str "model set: " (:model ms)
                                    " → " (:url r) " · " (:model r)
                                    (when-not (:key r) "  [NO KEY — set one with /secret]")
                                    ;; ONE literal: two adjacent strings in
                                    ;; `str` are concatenated with nothing
                                    ;; between them, so the two halves ran
                                    ;; together as «dialog's"make default"».
                                    (when-not global?
                                      "  [this session only — use the Models dialog's \"make default\" to change it for every project]"))))))))
        set-model-1 (fn [nm] (set-model-fn nm nil))

        set-trust-fn
        (fn [on?]
          (let [next (if (nil? on?) (not @(:trust state)) on?)]
            (reset! (:trust state) next)
            (chat/publish! state {:type :trust :value next})
            (line! state (str "trust (yolo) mode: "
                              (if next "ON — tool calls auto-approved" "off")))))

        ;; `/model` inside a session: resolve what the user typed against the
        ;; numbered recents list / a NAMED model / a raw id, then switch for real
        ;; (the same path a picker click takes, recents push included).
        model-command-fn
        (fn [line]
          (let [m (re-matches #"(?i)^/(?:model|m)(?:\s+(.*))?$" (str/trim (str line)))
                tail (str/trim (str (or (second m) "")))
                toks (when-not (str/blank? tail) (str/split tail #"\s+"))
                head (some-> (first toks) str str/lower-case)]
            (cond
              (= "reset" (str/lower-case tail))
              ;; A SESSION REALLY DOES HAVE ITS OWN MODEL NOW (2026-11-10), so
              ;; "reset" has something to do: drop this tab back onto the
              ;; machine-wide default. It used to answer "no session override to
              ;; clear", which was true when every pick wrote grog.edn and false
              ;; the moment picks became per-session.
              (let [ms (model-status (session-model project) nil nil)]
                (reset! (:model state) (:model ms))
                (reset! (:model-label state) (:label ms))
                (reset! (:provider state) (:provider ms))
                (reset! (:url state) (:url ms))
                (chat/publish! state (assoc ms :type :model))
                (line! state (str "reset to the saved default: "
                                  (or (:model ms) "(none configured)")
                                  (when-let [u (:url ms)] (str " → " u)))))

              ;; the NAMED list is editable from the composer too, so the console
              ;; and the Models dialog cannot drift: `/model new <endpoint>` builds
              ;; a choice from a baked-in template, `/model rm <name>` drops one.
              (and (= "new" head) (second toks))
              (try
                (let [{:keys [choice]} (models/seed-choice! (second toks) (nth toks 2 nil))]
                  (line! state (str "added model choice " (:name choice) "  "
                                    (config/model-label choice)))
                  (line! state (str "  pick it with /model " (:name choice)
                                    (when (nil? (:model choice))
                                      "  (no model id yet — start the server and pick one)"))))
                (catch Throwable e (line! state (.getMessage e))))

              (= "rm" head)
              (if-let [name (second toks)]
                (try
                  (models/remove-choice! name)
                  ;; removing a NAME leaves the sessions running that pair with no
                  ;; name (they keep the model and the endpoint), so the tabs that
                  ;; were showing it have to be told — the server does the same
                  ;; for `remove-choice` (see `refresh-model-labels!`)
                  (refresh-model-labels!)
                  (line! state (str "removed model choice " (models/choice-name name)))
                  (catch Throwable e (line! state (.getMessage e))))
                (line! state "usage: /model rm <name>"))

              :else
              (let [c (try (config/resolve-model-choice tail) (catch Throwable _ {:kind :list}))]
                (case (:kind c)
                  ;; THE LIST: current model, then the numbered recents, then the
                  ;; NAMED rows. These are TWO independent `if`s inside one `do`,
                  ;; and the `do` MUST close after them: left open, the `case`
                  ;; reads the `do` as `:list`'s value and every clause below
                  ;; becomes a FORM INSIDE it. `:choice` then matches nothing and
                  ;; a pick dies with "No matching clause: :choice" — the report
                  ;; that `/model <n>` lists but never switches.
                  :list
                  ;; THE LIST AS A TABLE, not a raw spew. `config/model-table-md`
                  ;; is the SAME builder the CLI's `print-model-list!` renders, so
                  ;; the console and this session cannot disagree about a row —
                  ;; and the numbers/names in it are exactly what `/model <n>`
                  ;; and `/model <name>` accept.
                  ;;
                  ;; Its own content type ("modelList"), NOT "text": that is
                  ;; `:answer` here, which would paint a listing in the answer
                  ;; colour and splice it into a streaming answer block.
                  ;;
                  ;; `current?` is derived from what THIS session runs
                  ;; (`@(:url state)` / `@(:model state)`), not from the file:
                  ;; a session that has picked its own model is not running the
                  ;; file's, and the row it just left must not read `▲`.
                  (chat/publish! state
                                 {:type :content
                                  :content {:type "modelList"
                                            :text (try
                                                    (config/model-table-md
                                                     {:url @(:url state) :model @(:model state)})
                                                    (catch Throwable e
                                                      (str "could not build the model list: "
                                                           (.getMessage e))))}})

                  :unknown
                  (line! state (str "no model numbered " (:n c) " — the list has " (:max c)
                                    " entries; run /model to see them"))

                  :incomplete
                  (line! state (:msg c))

                  :choice
                  ;; set-model-fn persists the pick, updates the session state and
                  ;; pushes the recents entry. `source` is nil: the id carries its
                  ;; own provider, or keeps the configured transport.
                  ;;
                  ;; No `:global` is passed, and none is needed — the pick and the
                  ;; write are the same thing now (there is no project manifest to
                  ;; write instead).
                  (set-model-fn (:model c) nil
                                (cond-> {}
                                  (:url c) (assoc :url (:url c)))))))))

        sess-map
        {:id id :project project :state state :queue queue
         :approvals !approvals :questions !questions :steer !steer :messages !messages
         ;; the metadata the SESSIONS LIST renders. Exposed as atoms (not values)
         ;; so the list can read a live session's row without touching the file:
         ;; a live row must be at least as informative as a parked one, or the
         ;; list gets worse the more of your work is actually running.
         :last-user !last-user :last-assistant !last-assistant
         :turns !turns :created-at !created-at
         :connect! connect-fn! :detach! detach-fn! :destroy! destroy-fn!
         ;; `:stop!` IS THE STOP BUTTON. It is not bookkeeping to be tidied away:
         ;; `LoopClient.stop!` calls `((:stop! s))`, and if this key is absent that
         ;; is `(nil)` — an NPE with the message "Cannot invoke
         ;; clojure.lang.IFn.invoke()", surfaced to the user as "[grog] stop
         ;; failed" on every click. The rewrite of this map (session metadata for
         ;; the sessions list) dropped it, and no test covered the map's SHAPE —
         ;; `stop-cancel-test.clj` drives `stop-fn!` directly, which is precisely
         ;; the layer below the broken one. See section 9 of that file.
         :stop! stop-fn!
         :persist! persist! :record-status record-status :running? running?
         ;; IS THERE WORK IN FLIGHT — a turn running, or a prompt queued and not
         ;; yet taken? One predicate, so `close` and `detach!` cannot disagree
         ;; about whether the turn survives.
         :busy? (fn [] (boolean (or @running? (pos? (queue-depth-of queue)))))
         ;; the auto-park inputs — see `grog.auto-park/parkable?`
         :last-active !last-active :watchers !watchers :touch! touch!
         :set-model! set-model-fn :set-trust! set-trust-fn}]
    (.start (chat/chat-worker! state queue
                               {:send send-fn
                                :set-model! set-model-1
                                :set-yolo! set-trust-fn
                                :model-command! model-command-fn
                                :console console
                                :clear! clear-fn!
                                :quit! quit!}))
    sess-map))

(defrecord LoopClient []
  client/Client
  (open [this opts]
    ;; REUSE, DO NOT DUPLICATE. Before this, every `open` on a project already
    ;; held minted a SECOND session for it (`server.clj` had to dedupe by project
    ;; name to hide that), and a client that reconnected got a fresh, empty
    ;; conversation. A project's live session is found, not remade.
    (if-let [existing (some #(when (= (str (:project %)) (str (:project opts)))
                               %)
                            (vals @!sessions))]
      ;; `:state` COMES FROM `record-status`, NOT FROM THE CHAT STATE. The chat
      ;; state's `:status` is ECA residue and is `"idle"` for a live session
      ;; with no turn in flight, so `open` answered `"parked"` for a session the
      ;; sessions list (which reads `record-status`) called `"running"` — two
      ;; answers for one session, and a caller that believes the wrong one reaps
      ;; or waits on the wrong thing.
      {:id (:id existing) :project (:project existing)
       :state (name ((:record-status existing)))
       :reused? true}
      ;; NOTHING LIVE: THE PROJECT'S OWN CONVERSATION IS STILL ON DISK, SO
      ;; RESUME IT. This is the half that was missing, and it is what "clicking
      ;; a background project doesn't open it" is: the session had been
      ;; auto-parked (or its tab tried and dropped), `!sessions` had nothing
      ;; for the project, and this fell through to `make-session!` — a NEW,
      ;; EMPTY session beside the parked conversation, which then got persisted
      ;; as a second row saying the same project name.
      (let [rec (or (session-store/current-record (:project opts))
                    ;; NO CONVERSATION, BUT A TICKET: a session of this
                    ;; project existed, never spoke, and was parked. Resume
                    ;; THAT rather than minting a second empty session beside
                    ;; it — otherwise every open-after-park of a project that
                    ;; has never spoken leaves one more ticket on disk, and the
                    ;; tickets are exactly what the list must not show.
                    (first (session-store/list-records (:project opts))))
            ;; THE CALLER'S HOOKS GO WITH IT. `make-session!` takes
            ;; `:on-state`/`:console`/`:quit!`, and a session built without
            ;; them is one whose state nobody holds: the server's console
            ;; publisher would resolve a state that never arrives, and a
            ;; `client/open!` caller gets a map it cannot dereference. So the
            ;; resume goes through `make-session!` with the record and the
            ;; caller's opts together — ONE construction, one set of hooks, and
            ;; the record as the only difference.
            s (make-session! (if rec (assoc opts :resume-record rec) opts))]
        (swap! !sessions assoc (:id s) s)
        ;; `:state` is the LIVE state map, as `open` has always answered;
        ;; `:resumed?` says this came from the project's own record, which is
        ;; what the caller needs to know to skip an empty-tab message.
        ;;
        ;; A NEW SESSION IS ON DISK FROM THE MOMENT IT EXISTS — that is what
        ;; makes an id findable after a park, and so what makes `ensure-live!`
        ;; able to wake the tab. What it is NOT is a ROW: `blank?` keeps it out
        ;; of the sessions list and out of `current-record`, so the list cannot
        ;; collect one empty entry per (project, process).
        (try ((:persist! s)) (catch Throwable _ nil))
        {:id (:id s) :project (:project s) :state (:state s)
         :resumed? (boolean rec)})))

  ;; CLOSE = DETACH. The record stays: closing a tab is "I am done looking at
  ;; this", and until now it was a quiet destroy that also leaked the worker
  ;; thread. Removing the file is `destroy`, and only `destroy`.
  (close [_ id]
    (when-let [s (get @!sessions id)]
      ((:detach! s) :client-close)
      ;; CLOSING THE TAB OF A SESSION WITH WORK IN FLIGHT KEEPS IT IN THE SPINE.
      ;; That is the whole of "background it and come back later": the tab goes,
      ;; the turn keeps running, and the session is still findable (the sessions
      ;; list) and still stoppable (`stop`) — whereas dropping it from the
      ;; registry here would leave a turn running that nothing can reach or call
      ;; off, which is worse than killing it. When the turn ends the session is
      ;; simply idle and unwatched, so auto-park reaps it to its record on the
      ;; normal clock, and `resume` brings it back.
      (when-not ((:busy? s))
        (swap! !sessions dissoc id))
      (when-not @!shutting-down
        (try (projects/write-last-used! (:project s)) (catch Throwable _ nil))))
    nil)

  (destroy [_ id]
    (when-let [s (get @!sessions id)]
      ((:destroy! s))
      (swap! !sessions dissoc id))
    ;; a parked session has no entry in memory, so kill the file directly
    (when-not (get @!sessions id)
      (when-let [rec (session-store/find-record id)]
        (session-store/delete! (:project rec) id)))
    nil)

  (resume [_ id]
    (let [rec (session-store/find-record id)]
      (when-not rec
        (throw (ex-info (str "no saved session " id) {:id id})))
      (if-let [live (get @!sessions id)]
        ;; already awake in this process: say so rather than loading a second copy
        {:id (:id live) :project (:project live) :state (:state live) :reused? true}
        (let [s (make-session! {:project (:project rec) :resume-record rec})]
          (swap! !sessions assoc (:id s) s)
          ((:persist! s))
          {:id (:id s) :project (:project s) :state (:state s) :resumed? true}))))

  ;; EVERY session this spine knows: the live ones (state derived from the live
  ;; atoms) merged with the parked records on disk (state derived, and checked
  ;; against the writing process — see `session-store/observed-state`).
  (sessions [_]
    (let [live (into {} (map (fn [[id s]]
                               (let [snap (snapshot+ (chat/snapshot (:state s)))]
                                 [id (cond-> (select-keys snap [:model :model-label :provider
                                                                :choice :trust :usage])
                                       true       (assoc :id id
                                                         :project (:project s)
                                                         :state (name ((:record-status s)))
                                                         :live? true
                                                         ;; DETACHED IS "RUNNING, AND NOBODY IS LOOKING".
                                                         ;; A live session with no watcher is a tab that
                                                         ;; was closed (or a client that vanished) while
                                                         ;; its work carries on — the whole point of a
                                                         ;; spine that stands alone. The CLIENT cannot
                                                         ;; work this out for itself: it only knows its
                                                         ;; OWN tabs, so a session another window (or the
                                                         ;; console) is holding would look detached here
                                                         ;; and vice versa. The spine knows, so it says.
                                                         ;; `0` is the honest answer for a live session,
                                                         ;; and `:live? false` (parked, below) is a
                                                         ;; different state entirely.
                                                         :watchers (long (or (some-> (:watchers s) deref) 0))
                                                         :messages-count (count @(:messages s))
                                                         :turns (long @(:turns s))
                                                         :created-at @(:created-at s)
                                                         :updated-at (System/currentTimeMillis)
                                                         :last-user @(:last-user s)
                                                         :last-assistant @(:last-assistant s)))]))
                             @!sessions))
          parked (->> (session-store/list-all)
                      (remove (fn [r] (contains? live (str (:id r)))))
                      ;; A BLANK RECORD IS A TICKET, NOT A ROW. It exists so a
                      ;; parked id can be woken (`ensure-live!`), and it says
                      ;; nothing about a conversation: on this machine 59 of 260
                      ;; records were of that kind, each one rendering as a row
                      ;; with only its project's name and "0 msg" — which reads
                      ;; as a duplicate of the project. See
                      ;; `session-store/visible?`.
                      (filter session-store/visible?)
                      (map (fn [r] (assoc (session-store/summarize r false)
                                          :live? false
                                          ;; a parked session is not running at
                                          ;; all, so nothing can be watching it
                                          ;; — the key is present so every row
                                          ;; has the same shape and a reader
                                          ;; never has to ask whether it exists
                                          :watchers 0))))]
      (into (vec parked) (vals live))))

  (session [_ id]
    (if-let [s (get @!sessions id)]
      (assoc (snapshot+ (chat/snapshot (:state s))) :id id :state (name ((:record-status s)))
             ;; WHAT THIS SESSION IS WAITING ON, if anything. The spine's
             ;; `:approval` / `:question` events are a LIVE stream with no
             ;; replay, so a tab detached when the turn asked kept nothing and
             ;; re-attached to a turn that looked merely busy — the dialog was
             ;; gone, and the wait was on its way to rejecting on a timer.
             ;; `:pending-approval` and `:pending-question` are read straight
             ;; out of the live atoms, so they are true whenever the turn really
             ;; is blocked, and they are the same data the tab needs to offer.
             ;;
             ;; `:answer` is deliberately NOT sent: it is a local callback into
             ;; this process, and a client answers by a separate RPC (which is
             ;; what `chat/publish!` does for the live stream too — see the
             ;; `:answer` key there).
             :pending-approval (pending-approval s)
             :pending-question (pending-question s))
      (when-let [rec (session-store/find-record id)]
        (let [sum (session-store/summarize rec false)]
          ;; A PARKED record carries the model it parked with, so a rename must be
          ;; visible on it too — otherwise the sessions list shows the old name
          ;; for every session that is asleep, which is most of them.
          (assoc sum :choice (choice-of sum))))))

  ;; the conversation of a session that is NOT awake — what a fresh client needs
  ;; to paint a tab it just attached to (an asleep session cannot be
  ;; subscribed to: there is no subscriber set until it is resumed).
  (history [_ id]
    (if-let [s (get @!sessions id)]
      (vec @(:messages s))
      (some-> (session-store/find-record id) session-store/messages)))

  ;; PARK: a session that is not doing anything can be unloaded from memory.
  ;; Refused (not silently ignored) while a turn runs or a human is being waited
  ;; on — parking those would either kill work in flight or lose the question.
  (park [_ id]
    (if-let [s (get @!sessions id)]
      (let [st ((:record-status s))]
        (if (or (= :running st) (= :needs-input st))
          {:ok false :id id :state (name st)
           :error (if (= :running st)
                    "a turn is running in this session — stop it, or wait"
                    "this session is waiting on an answer — answer it, or stop the turn")}
          (do ((:detach! s) :park)
              (swap! !sessions dissoc id)
              {:ok true :id id :state "parked"})))
      ;; already parked: idle re-park, not an error
      {:ok true :id id :state "parked" :already? true}))

  (connect! [_ id] ((:connect! (sess id))))
  (disconnect! [this id] (client/close this id))
  (prompt! [_ id text]
    (.put ^LinkedBlockingQueue (:queue (sess id)) {:text (str text)}))
  (prompt! [_ id text contexts]
    (.put ^LinkedBlockingQueue (:queue (sess id)) {:text (str text) :contexts (vec contexts)}))
  (steer! [_ id text]
    ;; REAL steering: queued into the turn's `:steer` atom and drained at the
    ;; next step boundary by `grog.agent.loop/run-turn!`.
    (let [s (sess id)]
      (swap! (:steer s) conj (str text))
      (line! (:state s) (str "[steer] " (str text)))))
  ;; TOLERANT, like `answer!` below and for the same reason: a Stop is a human
  ;; pressing a button on a tab, and the session behind that tab may be gone —
  ;; auto-parked down to a record on disk, or closed by another client. `sess`
  ;; THROWS ("unknown session") on exactly that, which the renderer turns into
  ;; "stop failed" on the status line. But there is nothing to fail: a session
  ;; that is not in memory has no turn in flight, so it is already stopped. A
  ;; stop that reports an error when it has in fact succeeded is how the button
  ;; earned its reputation.
  (stop! [_ id]
    (when-let [s (get @!sessions id)]
      ((:stop! s))))
  (answer! [_ id {:keys [approval-id decision]}]
    (when-let [s (get @!sessions id)]
      ;; tolerant: a closed tab or a double click must never blow up a turn
      (when-let [{:keys [p]} (get @(:approvals s) approval-id)]
        (deliver p decision))))
  (set-model! [_ id model] ((:set-model! (sess id)) model nil))
  (set-model! [_ id model source] ((:set-model! (sess id)) model source))
  (set-model! [_ id model source opts] ((:set-model! (sess id)) model source opts))
  (set-trust! [_ id on?] ((:set-trust! (sess id)) on?))
  ;; A SUBSCRIBER IS NOT A WATCHER — see `!watchers`. The spine subscribes to
  ;; every session it opens, so counting subscribers here would report a
  ;; permanently-watched session and disable auto-park entirely (which is exactly
  ;; what the first version did). Watching is its own RPC.
  (subscribe! [_ id f] (chat/subscribe! (:state (sess id)) f))
  (unsubscribe! [_ id f]
    (when-let [s (get @!sessions id)]
      (chat/unsubscribe! (:state s) f)))

  ;; A PARKED SESSION CANNOT BE WATCHED — there is no live state to watch, and the
  ;; conversation is on disk. `watch` on an unknown id therefore says 0 rather
  ;; than throwing: a client switching tabs while the reaper is parking must not
  ;; take the UI down over a race it cannot lose gracefully.
  (watch! [_ id]
    (if-let [s (get @!sessions id)]
      (do (swap! (:watchers s) inc)
          (when-let [t (:touch! s)] (t))
          (long @(:watchers s)))
      0))

  (unwatch! [_ id]
    (if-let [s (get @!sessions id)]
      (do (swap! (:watchers s) (fn [n] (max 0 (dec (long (or n 0))))))
          (long @(:watchers s)))
      0)))

(defn install!
  "Install this adapter as the active `grog.client` implementation."
  []
  (client/set-impl! (->LoopClient)))

(defn refresh-model-labels!
  "Re-derive every live session's model NAME and push it, returning how many
  sessions were told.

  A model's name is DERIVED, not stored: it is the row the user named that
  matches the `[url model]` a session runs (`models/choice-for`). That is the
  right shape (one reader, so nothing can go stale), but it means a rename is
  invisible to a RUNNING tab — the name was read when the tab opened, so the
  toolbar and the status line keep showing the old one. The reported bug,
  \"if I edit a model, and change its name, it doesn't update things with the new
  name\", is exactly that: the list says the new name, the tab still says the old.

  So a rename (`save-choice`) and a `remove-choice` republish the `model` event
  the session already understands, carrying the freshly derived `:choice`. Nothing
  else moves: the id, the endpoint, the provider and the running turn are all
  unchanged, because renaming a row renames it; it does not re-point a session.
  A session that is ASLEEP needs nothing: it is not live, and its name is derived
  again when it wakes."
  []
  (let [n (count (filter (fn [[_ s]]
                           (try
                             (let [st (:state s)
                                   snap (chat/snapshot st)
                                   url (some-> (:url snap) str str/trim not-empty)
                                   mid (some-> (:model snap) str str/trim not-empty)]
                               ;; a session with NO model (a fresh one before its
                               ;; first pick) has no name to re-derive, and
                               ;; publishing an empty `model` event would only
                               ;; overwrite what the tab already shows with nothing
                               (when mid
                                 (chat/publish! st {:type :model
                                                    :value (:model snap)
                                                    :choice (when url
                                                              (models/choice-for url mid))
                                                    :label (or (:model-label snap) "")
                                                    :provider (or (:provider snap) "")
                                                    :url (or url "")}))
                               (boolean mid))
                             (catch Throwable e
                               (sdbg! (:state s) "refresh model label failed:"
                                       (.getMessage e))
                               false)))
                         @!sessions))]
    (long n)))

(defn live?
  "Is `id` an AWAKE session in this process? The question `revive!` needs to ask
  before deciding a session is only asleep.

  A parked session has a record on disk and no entry in `!sessions`, so this is
  exactly the live/parked distinction — the same one `:live?` reports in
  `sessions`, read directly instead of by scanning the whole list."
  [id]
  (contains? @!sessions id))

(defn- queue-depth
  "How many prompts are QUEUED on session map `s` — see `queue-depth-of`, which
  is the one implementation. A session map holds its queue under `:queue`.

  Kept as a separate name so `grog.auto-park/parkable?` can stay a pure decision
  over plain numbers: the caller summarises the depth, and the policy never reads
  a live queue. It is a `.size` and not a `.peek` — a prompt counts from the
  moment it is queued, whether or not a turn has started."
  [s]
  (queue-depth-of (:queue s)))

(defn live-sessions
  "Every live session in this spine, as the maps the auto-park reaper reads
  (`:id :record-status :last-active :watchers :queued`). A snapshot copy, so a
  reaper tick cannot hold a lock while a turn runs.

  Deliberately NOT `client/sessions`: that one merges in the parked records from
  disk, which the reaper has no business walking on every tick."
  []
  (mapv (fn [[id s]]
          {:id id
           :project (:project s)
           :record-status (:record-status s)
           :last-active (some-> (:last-active s) deref)
           :watchers (long (or (some-> (:watchers s) deref) 0))
           ;; WORK IN FLIGHT INCLUDES WORK NOT YET STARTED. `:running?` is only
           ;; true once the turn has begun, so a prompt still sitting on the
           ;; queue reads as `:parked` and idle — and the reaper would unload a
           ;; session the user just asked to work. See
           ;; `grog.auto-park/parkable?`.
           :queued (queue-depth s)
           :running? (some-> (:running? s) deref boolean)})
        @!sessions))

(defn park-session!
  "Park one session by id — the seam the auto-park reaper calls. Returns the
  same shape `client/park!` does, so a refusal is visible rather than assumed.

  It must NOT construct a fresh `LoopClient` and call through it: the record
  delegates to `(park (need) id)`, `need` installs/returns the ACTIVE adapter,
  and a reaper running inside a spine that installed a different one would take
  a different path (and, when it is the same, the extra indirection is pure
  risk). Hit the session map directly — this fn is IN the adapter.

  A QUEUED PROMPT IS ALSO A REFUSAL, for the same reason it is one in
  `grog.auto-park/parkable?`: the reaper decides on a snapshot and then has to
  act, and a prompt can be queued in between. Parking a session with work
  waiting on it silently drops that work."
  [id]
  (let [s (get @!sessions id)]
    (cond
      (nil? s) {:ok true :id id :state "parked" :already? true}

      (let [st ((:record-status s))] (or (= :running st) (= :needs-input st)))
      (let [st ((:record-status s))]
        {:ok false :id id :state (name st)
         :error (if (= :running st)
                  "a turn is running in this session — stop it, or wait"
                  "this session is waiting on an answer — answer it, or stop the turn")})

      (pos? (queue-depth s))
      {:ok false :id id :state "queued"
       :error "a prompt is queued in this session — it is about to run"}

      :else
      (do ((:detach! s) :auto-park)
          (swap! !sessions dissoc id)
          {:ok true :id id :state "parked"}))))

