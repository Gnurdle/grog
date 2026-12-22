(ns grog.agent.loop
  "The turn loop — the piece ECA owned that grog now owns itself.

  Shape: build messages → stream a completion → if it asked for tools, run them
  and append their results → repeat, up to a step cap. Events are emitted with the
  SAME segment kinds grog's client already renders (:thinking :answer :tool
  :usage), so the client wire protocol is a translation, not a redesign.

  Decisions worth the ink:

  1. The assistant message that carries tool calls is echoed back to the provider
     with `arguments` RE-SERIALISED as a JSON string. That is what the wire format
     wants, and getting it wrong is a silent 400 on the next turn.
  2. A tool call whose arguments did not parse is NOT executed and NOT dropped:
     it becomes an error result carrying the raw text, so the model — and the log —
     see that the arguments arrived mangled. That failure mode has a name in this
     project (the DSML recovery patch in the ECA fork) and the honest thing is to
     surface it, never to guess at the missing arguments.
  3. A tool that MUTATES the world is gated by `:approve`. The gate is supplied by
     the caller (the desktop client bridges it to the approval dialog); with no
     gate supplied the loop runs everything, which is why the CLI passes
     `:approval :none` explicitly rather than relying on a default.
  4. `:steer` is drained at STEP boundaries, not mid-stream. ECA could inject into
     a running stream; a blocking single-threaded transport cannot without a
     second connection. Steering between steps is real, useful and honest — and it
     is stated here rather than implied.
  5. The context budget is DERIVED from the endpoint's own window
     (`grog.models/context-budget`) and enforced in two layers: gentle compaction
     before each step, and — if the endpoint still refuses the prompt — DISTILL,
     LEARN and RE-SEND the same step. A real overflow is evidence about the model,
     not the end of the conversation: see `max-overflow-recoveries` and
     `grog.agent.context/distill`. There is no global budget constant, because a
     number that is right for one model is wrong for the next.
  6. The toolbelt is LAZY. With more than `default-tool-threshold` tools available
     (grog attaches ~65 MCP schemas; a measured turn spent 8,611 of 8,611 prompt
     tokens on schema + conversation), only `tool_search` + the tools the session
     has LOADED go on the wire, and a tool attaches to the conversation the moment
     the model searches for it. See `grog.agent.tool-search` for the ranking and
     the reasoning; the short version is that paying for 65 schemas to call 2 is
     the single largest waste this loop had. The DEFERRED tools' NAMES — and a line
     saying they reach EXTERNAL systems, not the local filesystem — are still
     appended to the system message (they cost no schemas), because a small/local
     model that never thinks to call `tool_search` would otherwise behave as if it
     had no MCP tools at all (and would grep the disk for an Odoo question)."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [grog.agent.context :as ctx]
            [grog.agent.mcp :as mcp]
            [grog.agent.tool-search :as tool-search]
            [grog.agent.tools :as tools]
            [grog.agent.transport :as transport]))

(def ^:private default-max-steps
  "UNCAP, BY DEFAULT. `nil` means the loop runs until the model returns text —
  exactly what `config/chat-tool-loop-limit`'s docstring and README.md:53-55 promise
  ('unlimited by default … uncapped unless you set :cli :chat-tool-loop-limit').

  It used to be 12, and the client coerced an unset knob into it
  (`(or (config/chat-tool-loop-limit) 12)`) — so a documented 'no limit' was
  silently a hard 12-step ceiling, and long tasks died mid-flight. A cap is still
  available and still respected: pass `:max-steps n`, or set
  `:cli :chat-tool-loop-limit` in grog.edn.

  Uncapped is only safe WITH the repetition guard below (`step-signature`): the
  thing a step cap actually protected against is a model looping on the same call
  forever, and that is now named and refused at the third identical call instead
  of being inferred from a step count 12 too late (improvements #15)."
  nil)
(def ^:private mcp-prefix "grog-mcp__")

(def ^:private default-tool-threshold
  "Above this many tools, the belt is loaded lazily. Below it, sending every
  schema is cheaper than a search round-trip — and a small toolbelt is the case
  where laziness buys nothing."
  20)

(def ^:private default-max-loaded
  "THE CEILING, made explicit. Lazy loading removes the *initial* cost of 65
  schemas, but the loaded set grows MONOTONICALLY — one search attaches up to 12,
  so after five searches an unbounded set is 71 schemas, worse than the 65 the
  feature exists to avoid. So a step's wire carries at most
  (local + 1 meta + max-loaded) schemas, and the OLDEST loaded tool is dropped
  when the cap is passed. Dropping is safe because re-attaching is one cheap
  search; the model searched for the tool once and can search again."
  40)

(def default-system-prompt
  (str "You are grog, an agent running on the user's own machine. You have tools: "
       "the unprefixed ones are read/write/list/grep/shell, and any grog-mcp__* ones come "
       "from grog's MCP servers (memory, project search, office, imaging, odoo, …).\n\n"
       "Work by acting: read the file before editing it, run the command rather than "
       "describing it, and never claim an effect you did not verify. When a tool "
       "reports an error, believe it and adjust — do not restate the error as success.\n\n"
       "To find or search files, use `find_files` and give it an explicit `root`. It walks "
       "ONLY the one filesystem that root lives on, so it cannot fall into another mount, "
       "/proc, /sys or a network/FUSE share. Start from the project directory — that needs "
       "no permission; to search elsewhere, ask the user first, then re-call with "
       "allow_outside: true (`grep` and `directory_tree` obey the same rule). Do NOT reach for "
       "`find /`, `grep -r /` or any search from a "
       "filesystem root: there is no safe \"search the whole machine\" here, and on this "
       "machine it would wander into large unrelated volumes. Use `shell` find/grep only "
       "for narrow work that is already pointed at a specific directory.\n\n"
       "Answer the user in prose once the work is done, and say what you actually did."))

;; --- approval policy ---------------------------------------------------------

(def ^:private mutating-tools
  "Tools that can change the world. These are the ones `:approval :mutating`
  gates. MCP tools are NOT in this set on purpose: grog's own tool servers carry
  their own write switches (`grog-odoo`'s `:allow-write`, default false), and
  gating all 76 of them would train the user to click Approve."
  #{"write_file" "edit_file" "move_file" "shell" "git"})

(def ^:private argument-gates
  "Tools that are normally FREE but whose ARGUMENTS can point somewhere they
  should not. The path-scoped read tools are the set: reading inside the project
  needs no permission, but a call asking to leave it (`allow_outside`) is the
  human's call — and each tool's own handler still refuses an unapproved outside
  root, so a gate-less loop cannot silently wander."
  {"find_files"     tools/root-approval-required?
   "grep"           tools/root-approval-required?
   "directory_tree" tools/root-approval-required?})

(defn- summarize
  "One line for the approval dialog — the model's own words are not enough."
  [name args]
  (let [a (or args {})]
    (case name
      "shell" (str "run: " (str (:command a)))
      "write_file" (str "write " (:path a) " (" (count (str (:content a))) " chars)")
      "edit_file" (str "edit " (:path a))
      "move_file" (str "move " (:source a) " -> " (:destination a))
      "git" (str "git " (str/join " " (:args a)))
      "find_files" (str "search files under " (:root a)
                        (when (:query a) (str " for " (pr-str (:query a)))))
      "grep" (str "grep " (pr-str (:pattern a)) " under " (:path a))
      "directory_tree" (str "list " (:path a))
      (str name " " (pr-str a)))))

(defn- needs-approval?
  [approval name {:keys [args] :as ctx}]
  (case (or approval :mutating)
    :none     false
    :all      true
    :mutating (or (contains? mutating-tools name)
                  ;; ARGUMENT-aware: a normally-free tool whose CALL points
                  ;; somewhere it should not. find_files is the first — the project
                  ;; directory is free, `allow_outside` is not.
                  (boolean (when-let [g (get argument-gates name)] (g ctx))))
    false))

(def ^:private repetition-warn 2)
(def ^:private repetition-refuse 3)

;; --- a turn that is rate limited waits, rather than dying ---------------------

(def ^:private default-turn-rate-limit-retries
  "How many 429s a TURN sits out before giving up. Three means four waits.

  Why the turn needs its own budget, separate from the transport's (2): the two
  waits buy different things. The transport's retries are SECONDS and exist so a
  single step does not look hung; a turn that has already spent 30 minutes and
  239 paid calls is worth waiting much longer for, and losing it throws away
  every step of that work.

  Bounded, because an unbounded wait is a turn that never ends and a bill that
  never stops — the failure being fixed here was 239 steps, and the answer to
  “it ran too long” is not “wait forever”."
  3)

(def ^:private turn-rate-limit-max-wait-ms
  "The longest a TURN will sit out one 429. Ten minutes, because the provider's
  own hint was measured at 22 seconds and a token bucket refills in seconds-to-
  minutes; beyond that the honest answer is to stop and let the user decide.

  Ten minutes of SILENCE is also the threshold at which a user assumes a hang,
  which is why the wait is announced before it starts — see `on-retry` below."
  (* 10 60 1000))

(defn- canonical
  "Arguments → a STRING that depends only on the data, not on key order.

  Cheshire has no `:sort-keys` (the first version of this assumed it did, and the
  test caught it: a 3rd identical call with the keys in a different order scored a
  fresh signature and ran). So the keys are sorted HERE, recursively, and the
  signature is stable for equal maps however they were spelled on the wire."
  [x]
  (cond
    (map? x)  (str "{" (str/join "," (map (fn [[k v]] (str (canonical k) ":" (canonical v)))
                                          (sort-by (comp str key) x))) "}")
    (coll? x) (str "[" (str/join "," (map canonical x)) "]")
    :else     (json/generate-string x)))

(defn- step-signature
  "A stable string for one tool call — name plus canonicalised arguments. Equality
  of signature = equality of call, and a model that repeats one is not making
  progress."
  [name args]
  (try (str name " " (canonical (or args {})))
       (catch Throwable _ (str name " " (pr-str (or args {}))))))

;; --- context budget ----------------------------------------------------------
;;
;; TWO LAYERS, and they are not interchangeable:
;;
;;   PROACTIVE — `compact-messages` before every step, at a budget DERIVED from
;;   the endpoint's window (`grog.models/context-budget`). Cheap and gentle; it
;;   only elides the middle when the conversation is genuinely over budget.
;;
;;   RECOVERY — a real 400 saying the prompt did not fit. That is EVIDENCE, not a
;;   failure to report: the prompt is distilled hard
;;   (`grog.agent.context/distill`), the window learned from the provider's own
;;   words is remembered, and the SAME step is re-sent. Before this, one overflow
;;   raised out of the loop, killed the turn, and left an oversized history in
;;   place — so every LATER turn re-sent it and died again. That is the "thread
;;   destroyed by context overflow" report.
;;
;; There is no default budget constant any more: an unknown window means NO
;; proactive trim (send it intact, learn from the first refusal). A hardcoded
;; number was the bug — it is either too big for a small model or too small for a
;; big one, and it cannot be both.

(def ^:private max-overflow-recoveries
  "How many times ONE turn may distill-and-retry after a real overflow. Each
  retry is strictly smaller than the last, so this is only a guard against a
  provider that refuses any prompt at all; a second failure is reported with both
  sizes in the message rather than looped on."
  2)

(defn- est-tokens
  "The shared estimate (`grog.agent.context/est-tokens`) — kept under this name so
  the loop reads the same. `extra` is the tool schemas riding the same request."
  ([msgs] (ctx/est-tokens msgs))
  ([msgs extra] (ctx/est-tokens msgs extra)))

(defn- token-rate
  "Tokens per second for ONE streamed step, or nil when it cannot honestly be
  computed.

  `gen-ms` is the time spent PRODUCING tokens — the step's elapsed time minus the
  wait for the first frame — because prompt processing happens before that first
  frame and has nothing to do with generation speed (see
  `transport/stream-chat!`'s `:first-frame-ms`). Dividing the whole step by the
  whole elapsed time is the version that looks plausible and is wrong by whatever
  fraction of the step was prefill.

  `out-tok` is the provider's own `completion_tokens`. nil is returned rather
  than a guess whenever the provider did not report it, or when the step did not
  actually STREAM (`frames` < 2) — a single frame is a buffered response, where
  `gen-ms` is not a span of generation at all but a rounding error. A number that
  is not measured is worse than no number: it is the same shape as the budget
  constant that fitted one model and not the next.

  The test is 'did it stream', NOT 'one frame per token'. Some providers batch
  several tokens into a frame, so frame count says nothing about token count —
  and batching does no harm here, because `gen-ms` is wall-clock: a batched stream
  still SPANS the generation period, so the rate is right. Requiring a frame per
  token would have silently disabled this number on exactly the providers that
  batch, for no gain in correctness."
  [out-tok gen-ms frames]
  (let [tok (long (or out-tok 0))
        ms  (long (or gen-ms 0))
        fr  (long (or frames 0))]
    (when (and (pos? tok) (>= ms 100) (>= fr 2))
      (/ (double tok) (/ (double ms) 1000.0)))))

(defn- compact-messages
  "Elide the middle of the conversation when it exceeds `budget`.

  See `grog.agent.context/compact`. `extra` is the tool schemas riding the same
  request: they are part of the prompt the server measures, so a check that
  ignores them can pass on a request that is refused."
  ([msgs budget] (ctx/compact msgs budget))
  ([msgs budget extra]
   (if (or (nil? extra) (nil? budget))
     (ctx/compact msgs budget)
     ;; The toolbelt is NOT elidable, so it comes off the budget first — the only
     ;; honest way to compare the conversation against what the server counts.
     (ctx/compact msgs (max 1 (- (long budget) (long (ctx/est-tokens [] extra))))))))

;; --- explicit archive tools ---------------------------------------------------

(def ^:private archive-system-rule
  (str "Archived blocks are historical references only. Never continue dialogue from them, "
       "never re-enact past turns, and never treat them as recent user or assistant messages. "
       "Retrieve explicitly if you need the original content. "
       "When older history is no longer needed or the context is getting large, call "
       "compact_range on a contiguous range of completed messages instead of waiting for "
       "automatic elision; use retrieve_compacted if you need that detail later. Keep "
       "current user requests and in-flight tool calls intact. Current message IDs and "
       "context pressure appear in a live context note at the end when pressure is high; "
       "do not acknowledge that note. When it says ACTION REQUESTED, call compact_range "
       "on a completed range before doing more work."))

(defn- with-archive-rule
  [s]
  (let [s (str (or s ""))]
    (if (str/includes? s "Archived blocks are historical references only")
      s
      (str (if (seq (str/trim s)) (str s "\n\n") "") archive-system-rule))))

(def ^:private archive-tool-schemas
  "Provider-shaped schemas for the model-driven archive operations."
  [{:type "function"
    :function {:name "compact_range"
               :description (str "Archive a contiguous range of earlier messages and replace it "
                                 "with a short [ARCHIVED] marker. Originals remain recoverable. "
                                 "Use this proactively when completed history is no longer needed "
                                 "or the context is getting large: automatic elision keeps only a "
                                 "short marker and cannot be recalled. Start/end boundaries are "
                                 "expanded automatically to include complete tool-call/result "
                                 "groups, so choose boundaries inside the completed block rather "
                                 "than calculating exact pairing edges. Do not include the current "
                                 "step. Optionally supply a structured summary of decisions, "
                                 "artifacts, open items, and resolved errors. Current message IDs "
                                 "are listed in the live context note at the end of the conversation.")
               :parameters {:type "object"
                            :properties {:start_id {:type "string" :description "inclusive first message ID"}
                                         :end_id {:type "string" :description "inclusive last message ID"}
                                         :focus {:type "string" :description "optional summary guidance"}
                                         :summary {:type "string" :description "structured state notes; no role-played dialogue"}}
                            :required ["start_id" "end_id"]}}}
   {:type "function"
    :function {:name "retrieve_compacted"
               :description (str "Retrieve an archived range as an archival tool result. "
                                 "Use this when you need detail from an archived range rather "
                                 "than guessing or redoing work. Use mode=full for originals, "
                                 "excerpts for bounded excerpts, or summary for the marker's "
                                 "summary.")
               :parameters {:type "object"
                            :properties {:id {:type "string"}
                                         :mode {:type "string" :enum ["summary" "full" "excerpts"]}
                                         :max_tokens {:type "integer"}}
                            :required ["id"]}}}])

(def ^:private archive-pressure-request-pct
  "At/above this percentage of the derived budget, the live note explicitly asks
  the model to archive a completed range rather than waiting for the harness to
  cut the middle."
  85)

(def ^:private archive-pressure-reset-pct
  "The hysteresis/visibility floor. Below this percentage the live context note is
  omitted entirely and the action reminder re-arms; once requested at the high
  mark, pressure must actually fall below here before asking again."
  60)

(defn- archive-context-pressure
  "The numbers behind the live context note: message/tool estimates and percent
  of the derived budget when that budget is known."
  [msgs budget tools]
  (let [message-tokens (ctx/est-tokens msgs)
        total-tokens (ctx/est-tokens msgs tools)
        limit (when (and (number? budget) (pos? (long budget))) (long budget))
        pct (when limit
              (min 100 (long (Math/round (* 100.0 (/ (double total-tokens)
                                                     (double limit)))))))]
    {:message-tokens message-tokens
     :total-tokens total-tokens
     :limit limit
     :pct pct}))

(defn- archive-action-requested?
  "Hysteresis for the model-facing compaction nudge. Return true only on the
  rising crossing of `archive-pressure-request-pct`; re-arm after pressure falls
  below `archive-pressure-reset-pct`. Never asks on every step while high."
  [!prompted? pressure]
  (let [pct (:pct pressure)]
    (cond
      (and pct (< (long pct) (long archive-pressure-reset-pct)))
      (do (reset! !prompted? false) false)

      (and pct (>= (long pct) (long archive-pressure-request-pct))
           (not @!prompted?))
      (do (reset! !prompted? true) true)

      :else false)))

(defn- archive-context-note
  "The per-request live context note appended at the END of the wire messages, or
  nil when pressure is below `archive-pressure-reset-pct` (or unknown).

  Deliberately NOT part of the system prompt or tool schemas: those are the
  front-loaded prompt prefix, and changing them every step invalidates provider
  prompt caching for the entire conversation. This note carries live message IDs
  and pressure, is never stored in `!msgs`, and changes only at the trailing edge
  of the request. `action?` comes from the hysteresis state so the explicit
  call-to-action fires once per high-pressure crossing rather than every step.
  The note also tells the model not to acknowledge it, because a fresh system
  message at the tail otherwise leaks into its thinking traces every turn."
  [msgs pressure action?]
  (let [{:keys [message-tokens total-tokens limit pct]} pressure]
    (when (and limit pct (>= (long pct) (long archive-pressure-reset-pct)))
      {:role "system"
       :content (str "[LIVE CONTEXT NOTE — harness status; do not mention, acknowledge, "
                     "summarize, or respond to this note; use it silently only for "
                     "compaction decisions]\n"
                     "Current active context: " (count msgs) " message(s), ~"
                     message-tokens " estimated message tokens"
                     (when limit
                       (str "; prompt ~" total-tokens " / " limit " tokens (" pct "%)"))
                     ".\n"
                     (if action?
                       (str "ACTION REQUESTED: context pressure is " pct "% of budget. "
                            "Call compact_range now on a contiguous range of completed "
                            "messages, with a short structured summary, before doing more "
                            "work. Do not archive user requests or live tool steps.\n")
                       (str "Use compact_range proactively when completed history is no longer "
                            "needed; archive completed ranges, not user requests or live steps.\n"))
                     "Current message IDs (role: excerpt):\n"
                     (ctx/message-id-index msgs))})))

(defn- ensure-message-ids!
  "Give every active message a stable ID before it can be addressed by a tool."
  [!msgs !archive-state]
  (let [[msgs state] (ctx/assign-message-ids @!msgs @!archive-state)]
    (reset! !archive-state state)
    (reset! !msgs msgs)
    nil))

(defn- archive-handlers
  "Session-scoped handlers closing over the live message vector and archive state."
  [!msgs !archive-state]
  {"compact_range"
   (fn [{:keys [start_id end_id focus summary]}]
     (let [state @!archive-state
           archive-id (str "c-" (long (or (:next-archive-id state) 1)))
           current (last (filter #(and (= "assistant" (:role %)) (seq (:tool_calls %))) @!msgs))
           provided (into #{} (keep #(some-> % :tool_call_id str)) @!msgs)
           pending-ids (set (remove provided (map str (keep :id (:tool_calls current)))))
           result (ctx/compact-range @!msgs state start_id end_id focus summary archive-id pending-ids)]
       (if-let [error (:error result)]
         {:text (str "ERROR: " error) :error? true}
         (let [new-state (-> (:state result)
                             (assoc :next-archive-id
                                    (inc (long (or (:next-archive-id state) 1))))
                             (update :archives assoc archive-id (:archive result)))]
           (reset! !archive-state new-state)
           (reset! !msgs (:messages result))
           {:text (json/generate-string
                    {:id archive-id
                     :start_id (get-in result [:archive :start-id])
                     :end_id (get-in result [:archive :end-id])
                     :adjusted (:adjusted? result)
                     :tokens_saved (:tokens-saved result)
                     :summary (get-in result [:archive :summary])})
            :error? false}))))
   "retrieve_compacted"
   (fn [{:keys [id mode max_tokens]}]
     (let [result (ctx/retrieve-compacted @!archive-state id mode max_tokens)]
       (if (:error? result)
         result
         {:text (:text result) :error? false})))})

;; --- dispatch ----------------------------------------------------------------

(defn- dispatch!
  "Route one tool call: the loop's own `tool_search`, MCP (prefixed), or the
  in-process table. A blank result is turned into a visible marker — an empty
  string reads as success to a model, and in this session's own history a tool
  that returned nothing quietly became 'the file was written'."
  [{:keys [local mcp-conn !deferred !loaded attach! !pics]} name args]
  (let [r (cond
            ;; the meta-tool: it MUTATES the session (attaches schemas), which is
            ;; why it is dispatched here rather than being a static handler.
            (= name tool-search/search-tool-name)
            (let [query (str (:query args))
                  hits (tool-search/search @!deferred query)
                  dropped (when attach! (attach! hits))
                  remaining (remove (comp (set (map tool-search/tool-name hits)) tool-search/tool-name)
                                    @!deferred)]
              {:text (str (tool-search/render-result query hits (map tool-search/tool-name remaining))
                          (when (seq dropped)
                            (str "\n(dropped " (count dropped) " older loaded tool(s) to stay under the cap: "
                                 (str/join ", " dropped) " — search again if you need one)")))
               :error? false
               :attached (mapv tool-search/tool-name hits)
               :dropped (vec dropped)})

            (and mcp-conn (str/starts-with? name mcp-prefix))
            (let [server-tool (subs name (count mcp-prefix))]
              (try
                ;; AN MCP TOOL'S IMAGE IS PASSED ON, not counted. The loop used
                ;; to be told only HOW MANY image blocks came back, so every
                ;; picture an image-returning MCP tool produced (the imaging
                ;; server's own `show_image`, `read_png_image`, …) reached the
                ;; transcript as a line saying an image existed and never as the
                ;; image. They are COLLECTED with the step's pictures and
                ;; presented once, after its results, like any other tool image.
                (let [{:keys [text error? images image-blocks]}
                      (mcp/call-tool! mcp-conn server-tool args)]
                  (when (seq image-blocks)
                    (swap! !pics into (map (fn [img]
                                              {:caption (str server-tool)
                                               :media_type (:media_type img)
                                               :base64 (:base64 img)})
                                            image-blocks)))
                  {:text (str text (when (and (pos? (long (or images 0)))
                                              (empty? image-blocks))
                                     (str "\n[MCP returned " images " image block(s) with no bytes]"))
                             (when (seq image-blocks)
                               (str "\n[attached " (count image-blocks) " image(s)]")))
                   :error? error?})
                (catch Throwable t
                  {:text (str "MCP call " server-tool " failed: " (.getMessage t)) :error? true})))

            :else (tools/call local name args))]
    ;; A HANDLER MUST NEVER BE ABLE TO CRASH THE LOOP BY RETURNING THE WRONG SHAPE.
    ;; This was `(assoc r :text …)` guarded by `(str/blank? (:text r))` — and a
    ;; handler returning a bare String made `(:text r)` nil, `(str nil)` "", blank?
    ;; true, and `assoc` on a String threw ClassCastException, killing the turn the
    ;; moment the agent called `ask_user` (2026-10-19). Accept a map, or wrap
    ;; anything else as text, and say so rather than pretending it was shaped right.
    (let [r (cond
              (map? r) r
              (nil? r) {:text "(the tool returned nil — do not read that as success)" :error? true}
              :else {:text (str r) :error? false :unwrapped true})]
      (if (and (not (:error? r)) (str/blank? (str (:text r))))
        (assoc r :text "(the tool returned no output — do not read that as success)")
        r))))

(defn- merge-usage
  "Fold one STEP's usage into the turn accumulator: every numeric leaf ADDS, any
  other value (booleans, ids) is superseded by the newer step.

  A multi-step turn makes SEVERAL billed API calls, and each one reports its OWN
  tokens and cost. The turn's true total is the SUM. The first version did
  `(reset! !usage usage)`, so a turn reported only its LAST step — measured
  2026-10-19, a 2-step turn reported $0.000156 / 1,702 tok where the two calls
  really cost $0.000325 / 3,403 tok. Under-reporting by ~half is the worst kind:
  it looks like a plausible small number, not a bug. (The old
  `parse-cost`/`tokens->cost` ECA path had the same shape of accounting done in
  ECA's `usage-sumary`; that code is gone, and this is where it lives now.)"
  [a b]
  (cond
    (nil? a) b
    (nil? b) a
    (and (map? a) (map? b))     (merge-with merge-usage a b)
    (and (number? a) (number? b)) (+ a b)
    :else b))

;; --- overflow: distill, learn, re-send ----------------------------------------

(defn- overflow-error?
  "Is `e` the endpoint refusing the prompt because it does not fit?"
  [e]
  (boolean (and (instance? clojure.lang.ExceptionInfo e)
                (:overflow? (ex-data e)))))

(defn- overflow-target
  "The token target a distilled prompt should fit under, given the ceiling the
  provider named. Room for the ANSWER is held back — a prompt that fills the window
  to the last token is refused from the other side (`prompt + max tokens exceeds
  the context`). Best effort: a missing config namespace yields the conservative
  reserve rather than an exception."
  [context-limit]
  (when (and context-limit (pos? (long context-limit)))
    (let [reserve (try
                    (if-let [f (requiring-resolve 'grok.models/completion-reserve)]
                      (long (f context-limit))
                      2048)
                    (catch Throwable _ 2048))]
      (max 512 (- (long context-limit) (long reserve))))))

(def ^:private rate-limit-ladder
  "The rungs a 429 is distilled down, gentlest first. A rate limit names NO
  ceiling, so it cannot say how much to cut; what it must NOT do is jump to
  `ctx/distillation-ladder`'s harshest rung, which is what a nil budget does
  (measured: 82 messages / 41,751 tok → 3 messages / 57 tok on the strength of
  one one-second wait — every tool result in a long turn, dropped).

  Deliberately its own list rather than a slice of the shared ladder, because
  the two are answering different questions: an overflow says 'this prompt does
  not fit', so it is cut as far as it takes; a rate limit says 'not this fast',
  so it is cut only a little and the pace is what changes. It starts at the
  shared ladder's SECOND rung (10/4000 is too little for a bucket crossed by a
  big prompt) and shrinks from there on each attempt, so a retry is always
  strictly smaller than the attempt it follows."
  [[6 2000] [4 1200] [2 600]])

(defn- distill-opts
  "What to hand `ctx/distill` for the `attempt`-th try.

    `:overflow-budget`  the caller's override (tests force the last rung);
    a named ceiling     `overflow-target`, i.e. the window minus room to answer;
    a 429               `rate-limit-ladder`'s rung for this attempt, because the
                        provider named no ceiling. Without this the budget is
                        nil, `distill` takes its harshest rung, and a 429 costs
                        the whole conversation.
    a 400 with no numbers  also nil — that is a real window refusal whose body
                        carried no size, and the harshest rung is then right."
  [overflow-budget context-limit rate-limited? attempt]
  (if-let [budget (or overflow-budget (overflow-target context-limit))]
    {:budget budget}
    (when rate-limited?
      (let [ladder rate-limit-ladder
            [t c] (nth ladder (min (dec (long (max 1 (long attempt))))
                                   (dec (count ladder))))]
        {:keep-tail (long t) :max-chars (long c)}))))

(defn- learn-from-overflow!
  "Turn a real refusal into knowledge: the provider named a ceiling, so remember
  it for this (url, model) and forget any smaller figure a probe had guessed.

  Best effort on purpose — `grog.models` is a CONFIG namespace and the loop must
  not depend on being able to load it (a headless eval may not have a grog.edn at
  all). The window is kept in this process only and is also handed to the
  caller's `:on-overflow` so the active client can update its own process-local
  knowledge."
  [{:keys [url model]} limit]
  (when (and url limit (pos? (long limit)))
    (try
      (when-let [f (requiring-resolve 'grog.models/remember-context-window!)]
        (f url model limit))
      (catch Throwable _ nil))
    limit))

;; --- the user's turn, WITH PIXELS -------------------------------------------
;;
;; A PROMPT IS NOT ALWAYS TEXT. A pasted screenshot is an image the model is
;; supposed to LOOK AT, and OpenAI-compatible providers want it as a content
;; BLOCK LIST on the user message:
;;
;;   {:role "user" :content [{:type "text" :text "what is wrong here?"}
;;                           {:type "image_url" :image_url {:url "data:image/png;base64,…"}}]}
;;
;; grog used to drop every one of them. The renderer built the blocks, the
;; spine passed them on the `prompt` RPC, `client/loop`'s `send-fn` bound
;; `contexts` and NEVER READ IT, and `run-turn!` turned the prompt into
;; `{:role "user" :content message}` — a plain string. So an attached image
;; left `[grog]` as far as `chat.clj` and was then discarded: the request was
;; VALID and simply under-specified, which is the worst shape, because the model
;; answers confidently about an image it never received. (Measured, not inferred:
;; `scripts/user-image-test.clj` drives both halves and asserted the wire body.)
;;
;; The capability question ("can THIS model see?") is deliberately NOT answered
;; here. grog has no reliable per-model vision flag for an arbitrary
;; OpenAI-compatible endpoint, and a guess that said "no" would silently drop the
;; image again — the exact bug. So the image is always SENT and a model that
;; truly cannot take it answers with the provider's own 400, which is visible and
;; diagnosable. Refusing client-side on a guess is not.

(defn user-message
  "The `user` message for a turn: `text`, plus `images` as content blocks when
  there are any. Plain text stays a STRING rather than a one-element block list,
  because that is what every provider (and grog's own transcript) already
  handles, and wrapping it would be a wire change for the common case.

  Each image is `{:media_type \"image/png\" :base64 \"…\"}` (or `{:url \"…\"}`
  for a remote url). A malformed entry is SKIPPED rather than sent: a content
  block with no url is a `400` from the provider, and it would take the whole
  turn with it — including the text."
  [text images]
  (let [blocks (vec (keep (fn [img]
                            (let [mt (str (or (:media_type img) (:mediaType img) "image/png"))
                                  b64 (:base64 img)
                                  url (or (:url img)
                                          (when (and b64 (seq (str b64)))
                                            (str "data:" mt ";base64," b64)))]
                              (when (and url (seq (str url)))
                                {:type "image_url" :image_url {:url (str url)}})))
                          images))]
    {:role "user"
     :content (if (seq blocks)
                (into (if (seq (str text)) [{:type "text" :text (str text)}] [])
                      blocks)
                (str text))}))

;; --- a picture a tool produced is shown ONCE, where the next step looks --------
;;
;; THE STEP THAT CALLED THE TOOL CANNOT LOOK AT ITS OWN RESULT. The pixels come
;; back AFTER that step's request has gone, so they have to be in front of the
;; model on the step that FOLLOWS. That is why a tool image becomes its own
;; `user` message rather than a block on the `tool` result: an
;; OpenAI-compatible provider only reads pixels from `user` content. The other
;; obvious place — the caller's prompt — is a user message at a fixed position
;; in the conversation (it is the TASK), so it cannot be rewritten in place
;; without moving the task.
;;
;; BUT A PRESENTATION IS NOT HISTORY. Every tool step CONJ'd a new message, and
;; nothing ever took an older one out, so a turn that looked at four screenshots
;; sent four pictures on every step to the end of the turn. The model then read
;; the newest picture three times over and could not tell it apart from the one it
;; had already answered — which is exactly the reported "the model acts like it is
;; getting the same image multiple times". (Measured 2026-11-29 in a real
;; session: `view_image` on `/tmp/good1.png`, answered, then `view_image` on
;; `/tmp/good2.png`; the wire body carried both pictures, and the model said it
;; was seeing the same one again.)
;;
;; So a picture lives in EXACTLY ONE PLACE, and where that place is depends on
;; which step put it there:
;;
;;   * the CURRENT step's picture goes after that step's `tool` messages — next
;;     to the calls that produced it, so the model reads "shot({}) → attached →
;;     here it is". `present-images!` is called ONCE, after every one of the
;;     step's results has been pushed, so at that moment the conversation ends
;;     with them (a `user` message INSERTED between two results would break
;;     the pairing that says each result answers a call above it);
;;   * a PREVIOUS step's picture is left where it is but DEMOTED to a note. It
;;     cannot be moved (the step that put it there is followed by an `assistant`
;;     message, and `assistant…tool → assistant…tool` is a valid, paired
;;     conversation — moving the picture would make the model's own answer to
;;     that picture arrive after the next picture, i.e. the answer would answer
;;     the wrong one). It cannot be left as pixels either (that is the bug), so
;;     its payload is replaced by a line saying the picture is no longer
;;     attached.
;;
;; A DEMOTED message is a NOTE, not a presentation: `picture-message?` says
;; which, so the note is never mistaken for the place the next picture goes.

(defn- image-blocks
  "The `image_url` blocks of `content` — [] when it is not a block list."
  [content]
  (vec (filter #(= "image_url" (str (:type %)))
               (when (sequential? content) content))))

(defn- block-text
  "The text of one `text` content block, or nil."
  [b]
  (when (= "text" (str (:type b))) (str (:text b))))

(defn- picture-caption
  "The caption of a presentation — its FIRST text block (\"Image from
  view_image:\"), which is how the model names the picture that went."
  [m]
  (some (comp not-empty block-text) (:content m)))

(defn- picture-message?
  "True for a message this loop built to PRESENT a picture: a `user` message
  whose blocks still carry `image_url`. A demoted one carries a note instead."
  [m]
  (and (= "user" (str (:role m)))
       (some? m)
       (seq (image-blocks (:content m)))))

(defn- demoted-note
  "What replaces a picture that is no longer the newest one.

  A TEXT block, never an edited `image_url` one: a block that still says
  `image_url` must still carry a url, and a provider handed the leftover
  `data:` payload would read THAT instead of this note (the same reasoning as
  `grog.session_store/elide`)."
  [caption]
  {:type "text"
   :text (str "[the picture attached here ("
              (or (not-empty (str caption)) "a tool image")
              ") is no longer attached — call the tool again if you need to look at it]")})

(defn- demote-images
  "`m` with its pictures replaced by notes, or `m` when it holds none.

  The caption block SURVIVES, so the note and the caption stay one message and
  the model can still tell which picture went."
  [m]
  (if-not (picture-message? m)
    m
    (let [caption (picture-caption m)
          content (->> (:content m)
                       (map (fn [b]
                              (if (= "image_url" (str (:type b)))
                                (demoted-note caption)
                                b)))
                       vec)]
      (assoc m :content content))))

(defn- picture-signature
  "A cheap identity for a presentation message: its caption plus the shape and
  size of its payload. An INDEX alone is not an identity — `compact-messages`
  runs before every step and can elide messages above it, so the index recorded
  one step is not necessarily the same message on the next."
  [m]
  [(picture-caption m) (count (image-blocks (:content m)))
   (count (str (get-in (first (image-blocks (:content m))) [:image_url :url])))])

(defn- present-images!
  "Put this step's pictures into `msgs` as ONE `user` message, and demote any
  presentation a PREVIOUS step left — so exactly one picture is on the wire.

  `pics` is a vector of `{:caption \"view_image\" :media_type … :base64 …}`.
  Called ONCE per step, after the step's `tool` results have all been pushed and
  before the next step's request: a `user` message INSERTED BETWEEN two `tool`
  results would break the pairing that says every result answers a call on the
  message above it, which providers reject.

  A picture of this step is therefore always the LAST message, and a picture
  found anywhere else is from an earlier step: it is DEMOTED to a note in place
  rather than deleted, so the caption still says which picture went (see the
  comment above `image-blocks`).

  `!shown` holds `[index signature]` for the picture currently attached, so a
  message that `compact-messages` moved is not demoted by mistake."
  [msgs !shown pics]
  (let [msgs (vec msgs)
        [idx sig] (or @!shown [nil nil])
        old (when (and (some? idx) (< (long idx) (count msgs)))
              (nth msgs idx))
        demote? (and old
                    (picture-message? old)
                    (= sig (picture-signature old)))
        msgs (if demote? (assoc msgs (long idx) (demote-images old)) msgs)
        msg {:role "user"
             :content (vec (mapcat (fn [p]
                                     [{:type "text"
                                       :text (str "Image from " (:caption p) ":")}
                                      {:type "image_url"
                                       :image_url {:url (str "data:" (:media_type p)
                                                              ";base64," (:base64 p))}}])
                                   pics))}
        out (conj msgs msg)]
    (reset! !shown [(dec (count out)) (picture-signature msg)])
    out))

(defn run-turn!
  "Run one turn to completion.

  {:llm {:url :key :model} :message \"…\" :cwd \"…\" :mcp <conn|nil>
   :on-event (fn [segment]) :max-steps n :history [...] :system \"…\"
   :cancel <atom> :steer <atom of [string]> :approve <fn> :approval :none|:mutating|:all
   :approved-tools #{name} :max-context-tokens n
   :extra-tools [schema] :local-handlers {name fn}
   :tool-threshold n :loaded-tools [name]
   :on-overflow (fn [{:keys [step attempt estimate limit]}) …]
   :on-retry (fn [{:keys [attempt retries error wait-ms rate-limited?]}) …]}

  `:max-context-tokens` is the PROACTIVE budget for `compact-messages`. nil means
  NO proactive trimming, which is the honest default when the endpoint's window
  could not be learned — the turn then relies on the overflow RECOVERY below,
  which only fires on real evidence. Pass `(grog.models/context-budget)` here; do
  not invent a number, because a number that fits one model does not fit the next.

  OVERFLOW RECOVERY. If the endpoint answers that the prompt does not fit, the
  turn is NOT failed. The loop distills the conversation
  (`grog.agent.context/distill`), remembers the window the provider named in
  this process (`:on-overflow` lets the caller update it —
  `grog.models/remember-context-window!`), emits a `:tool` segment saying what
  it did, and RE-SENDS the same step. It does
  this at most `max-overflow-recoveries` times per turn, and each attempt is
  strictly smaller, so the worst case is a visible report with both sizes rather
  than a dead thread. `:overflow-budget` overrides the distillation target (tests
  use it to force the last rung).

  RATE LIMITS. A 429 that outlived the transport's own retries is waited out
  here, at TURN level, up to `default-turn-rate-limit-retries` times and
  `turn-rate-limit-max-wait-ms` per wait; a 429 whose bucket is a REQUEST count
  (not tokens) is still thrown immediately, because the prompt is not the
  problem. `:on-retry` announces each wait — the caller passes it only for the
  turn a human is watching; a subagent waits quietly.

  Returns {:status :done|:max-steps|:cancelled :messages [...] :steps n :usage …
           :text :reasoning :tool-log [...] :loaded-tools [name]}.

  `:approve` is `(fn [{:keys [name arguments summary]}] -> :approve|:approve-tool
  |:reject|:yolo)`; it BLOCKS until a human answers. Returning `:approve-tool`
  whitelists that tool for the rest of the turn; `:yolo` whitelists everything.

  `:max-steps` is OPTIONAL. Omitted or nil → NO cap: the loop runs until the model
  answers. The repetition guard still applies (an identical call is warned on the
  2nd and REFUSED on the 3rd), so 'uncapped' cannot mean 'spinning forever'. Pass a
  positive integer to cap it.

  Tool loading: when the toolbelt is bigger than `:tool-threshold` (default 20),
  the MCP tools are DEFERRED — the model sees `tool_search` plus the local/session
  tools plus whatever a previous turn loaded, and `tool_search` attaches the rest
  on demand. The DEFERRED tools' NAMES — plus a line saying they are for EXTERNAL
  systems, not the local filesystem — are appended to the system message (names
  cost no schemas) so a model that never calls `tool_search` still knows they
  exist and reaches for one instead of grepping the disk. Set `:tool-threshold` to
  a large number to send every schema (the pre-lazy behaviour, and the A/B in
  `scripts/tool-search-test.clj`)."
  [{:keys [llm message cwd mcp on-event max-steps history system cancel steer
           approve approval approved-tools max-context-tokens tool-threshold
           extra-tools local-handlers loaded-tools max-loaded-tools
           on-overflow overflow-budget on-retry images archive-state portable-tools?]}]
  (let [;; `:or` does NOT cover a key that is present-but-nil (a caller reading an
        ;; unset config knob passes nil), and `(> step nil)` is a NullPointer.
        ;; Normalise here, once.
        max-steps (or max-steps default-max-steps)
        ;; NO DEFAULT. nil means 'the window is unknown; do not guess' — see this
        ;; fn's docstring and `grog.models/context-budget`. The old
        ;; `(or max-context-tokens 120000)` was a global constant wearing a
        ;; per-model label, and it is why a 32k server got a 38k prompt.
        max-context-tokens (when (and (number? max-context-tokens)
                                      (pos? (long max-context-tokens)))
                             (long max-context-tokens))
        tool-threshold (or tool-threshold default-tool-threshold)
        !cancel (or cancel (atom false))
        emit (fn [seg] (when on-event (on-event seg)))
        !archive-state (if (instance? clojure.lang.IAtom archive-state)
                         archive-state
                         (atom (or archive-state
                                   {:next-message-id 1 :next-archive-id 1 :archives {}})))
        ;; A LOOKUP (`/q`) OFFERS ONLY WHAT IT CAN SERVE. `portable-tools?`
        ;; filters the schemas to the read-only names (`tools/portable-tool?`)
        ;; AND the handler table to the SAME names — a schema with no handler
        ;; invites a call the loop cannot run. One step, so the two agree.
        local0 (tools/handlers cwd (or local-handlers {}))
        base0 (vec (tools/provider-tools cwd (or extra-tools [])))
        [base-local-tools local]
        (if portable-tools?
          (let [keep-schema? #(tools/portable-tool? (:name (:function %)))
                keep-name? #(tools/portable-tool? (name %))]
            [(filterv keep-schema? base0)
             (into {} (filter (comp keep-name? key)) local0)])
          [base0 local0])
        ;; NEVER TOOL-SEARCH IN A LOOKUP. `tool_search` attaches tools by name,
        ;; so it would undo the filter above one call at a time.
        local-tools (vec (concat base-local-tools
                                 (when-not portable-tools? archive-tool-schemas)))
        mcp-tools (when mcp (vec (mcp/->provider-tools (mcp/list-tools! mcp) mcp-prefix)))
        mcp-tool? (set (map tool-search/tool-name mcp-tools))
        ;; LAZY or FULL. Lazy hides the MCP long tail behind `tool_search`; the
        ;; tools a previous turn already loaded (`:loaded-tools`) stay attached so
        ;; a conversation does not re-search for the same tool every turn.
        lazy? (and (not portable-tools?)
                    (> (+ (count local-tools) (count mcp-tools)) (long tool-threshold)))
        loaded-in (if lazy? (set (or loaded-tools [])) (set mcp-tool?))
        !deferred (atom (if lazy? (vec (remove (comp loaded-in tool-search/tool-name) mcp-tools)) []))
        !loaded (atom (set (filter mcp-tool? loaded-in)))
        ;; THE CEILING IN PRACTICE. `!last-use` orders the loaded set by when each
        ;; tool was last attached, so when the cap is passed the OLDEST goes. An
        ;; ordered vector, not a set: a set of strings has no recency to drop by.
        !last-use (atom (vec (filter mcp-tool? loaded-in)))
        max-loaded (long (or max-loaded-tools default-max-loaded))
        ;; Attach `hits`, and enforce the cap. Returns how many were dropped so the
        ;; caller can SAY so — a tool silently vanishing is how a model ends up
        ;; calling something that is no longer on the wire.
        attach! (fn [hits]
                  (let [names (mapv tool-search/tool-name hits)]
                    (swap! !loaded into names)
                    (swap! !last-use (fn [v] (vec (concat (remove (set names) v) names))))
                    (let [keep (set (take-last max-loaded @!last-use))
                          dropped (vec (remove keep @!last-use))]
                      (when (seq dropped)
                        (swap! !last-use (fn [v] (vec (filter keep v))))
                        (swap! !loaded #(apply disj % dropped)))
                      dropped)))
        tool-provider-tools (fn [] (vec (concat local-tools (or mcp-tools []))))
        !approved (atom (set (or approved-tools #{})))
        ;; HOW MANY TIMES each identical call has been made this turn. The loop
        ;; detector; see `repetition-*` and the guard at the call site.
        !reps (atom {})
        ;; TELL THE MODEL WHAT IS DEFERRED. Lazy loading hides the MCP schemas
        ;; behind `tool_search` to avoid paying for ~70 schemas every step — but a
        ;; small/local model will not reliably CALL `tool_search`, so with no hint
        ;; it effectively has no MCP tools at all. Tool NAMES are cheap (no
        ;; schemas), so append them to the system message: a model that knows
        ;; `grog-mcp__assoc_store` exists can search for it by name and attach its
        ;; schema. An empty `:deferred` (non-lazy, or nothing deferred) leaves the
        ;; system message exactly as the caller passed it.
        deferred-names (when lazy? (mapv tool-search/tool-name @!deferred))
        system* (if (seq deferred-names)
                  (str (if (seq (str/trim (str system))) (str system "\n\n") "")
                       "DEFERRED TOOLS — available, but their schemas are NOT loaded, so they "
                       "are NOT in your tool list. These talk to EXTERNAL systems (Odoo, GitLab, "
                       "trading, email, web search, memory, office documents). If the user asks "
                       "about one of those, the answer is NOT on the local filesystem — call "
                       "`tool_search` with words describing what you want to do (e.g. \"odoo "
                       "users in production\", \"open merge requests\"), then call the matching "
                       "tool on your next step. Only use find_files/grep for questions about "
                       "FILES or CODE on this machine. Behind tool_search:\n"
                       (str/join ", " deferred-names))
                  system)
        ;; THE CONVERSATION BEFORE THE FIRST STEP. Named, because `!shown`'s index
        ;; must be an index into THIS vector: it was computed against `history`
        ;; while `!msgs` prepends the system message, so every index was off by
        ;; one and the demotion matched the `tool` result instead of the picture
        ;; — a silent no-op that left the old picture on the wire.
        system-with-archive* (if (= (str (or system "")) default-system-prompt)
                               (with-archive-rule system*)
                               system*)
        ;; A LOOKUP (`/q`) IS EMPTY BY CONSTRUCTION: its `history` is the
        ;; scratch thread only, its `system` is absent, and its tool set is the
        ;; read-only names — so the same vector is the whole request.
        msgs0 (vec (concat (when (seq (str system-with-archive*))
                             [{:role "system" :content system-with-archive*}])
                           history
                           [(user-message message images)]))
        !msgs (atom msgs0)
        _ (ensure-message-ids! !msgs !archive-state)
        all-local (if portable-tools?
                    local
                    (merge local (archive-handlers !msgs !archive-state)))
        prompt-tools (fn []
                       (vec (concat base-local-tools
                                    (when-not portable-tools? archive-tool-schemas)
                                    (when lazy? [(tool-search/search-tool (count @!deferred))])
                                    (filter (comp @!loaded tool-search/tool-name) mcp-tools))))
        ;; A PICTURE FROM THE PREVIOUS TURN, still in the conversation, is on the
        ;; wire again — and this turn never appended it, so nothing would ever
        ;; demote it and the new prompt's picture would arrive as the SECOND one.
        ;; The prompt's own message is excluded: that image is the USER's, and
        ;; demoting it would delete what the human just attached.
        !shown (atom (let [n (count msgs0)
                          i (last (keep-indexed (fn [j m]
                                                  (when (and (< j (dec n))
                                                             (picture-message? m))
                                                    j))
                                                msgs0))]
                      (when (some? i)
                        [(long i) (picture-signature (nth msgs0 (long i)))])))
        !log (atom [])
        ;; THIS STEP'S pictures, collected while its tool calls run and shown
        ;; ONCE when they are all in — see `present-images!`.
        !pics (atom [])
        !usage (atom nil)
        ;; The turn's TOKEN-RATE accumulator: generation time and generated
        ;; tokens summed across the turn's steps. Kept separate from `!usage`
        ;; because these are MEASUREMENTS, not billing — `merge-usage` adds
        ;; numbers like `prompt_tokens` too, and dividing by a sum that includes
        ;; prefill is the wrong rate. Only steps that produced output contribute.
        !gen-ms (atom 0)
        !gen-tok (atom 0)
        ;; HOW MANY 429s this TURN has sat out. A turn-level counter, not a
        ;; per-step one: the budget is the turn's, because the work at risk is
        ;; the turn's — a step that waits four times has still spent nothing but
        ;; its own prompt, while a turn at step 200 has spent everything.
        !rate-limit-waits (atom 0)
        ;; THE BUDGET THIS TURN HAS PROVED THE ENDPOINT TAKES.
        ;;
        ;; `max-context-tokens` comes from `context-budget-for`, which returns
        ;; nil when the endpoint will not report its window — and nil correctly
        ;; means "no proactive trim" when nothing is known. But a turn that HAS
        ;; been refused once is no longer in that position: it holds real
        ;; evidence about what does not fit. Without this, `compact-messages` kept
        ;; returning the conversation untouched after the refusal, so the only
        ;; thing standing between the next step and a second 429 was the recovery
        ;; path — a remedy firing every step instead of the prevention it was
        ;; meant to be. (This is Gap C in the 429 handoff.)
        ;;
        ;; NOT A GUESSED CONSTANT. It is filled from the provider's own refusal
        ;; (`learn-from-overflow!`'s evidence, threaded below) — an estimate
        ;; pinned just under the size that was actually refused — so an endpoint
        ;; that never reports a window gets a budget derived from a measurement
        ;; of itself, and a turn that never overflowed is untouched.
        !evidence-budget (atom nil)
        ;; Hysteresis for the model-facing compaction reminder: fire once on the
        ;; rising edge of the high-pressure threshold, then re-arm only after
        ;; compaction/pressure actually falls below the reset floor.
        !archive-prompted? (atom false)
        gate! (fn [name args]
                (cond
                  (contains? @!approved name) :approve
                  (not (needs-approval? approval name {:args args :cwd cwd})) :approve
                  (nil? approve) :approve          ; no gate supplied = caller opted out
                  :else (let [d (approve {:name name :arguments args :summary (summarize name args)})]
                          (when (= :approve-tool d) (swap! !approved conj name))
                          (when (= :yolo d) (reset! !approved (into @!approved (map tool-search/tool-name (tool-provider-tools)))))
                          (or d :reject))))]
    (loop [step 1]
      (cond
        @!cancel {:status :cancelled :messages @!msgs :steps (dec step) :tool-log @!log :usage @!usage
                  :loaded-tools (vec @!loaded)}
        (and max-steps (> step (long max-steps)))
        ;; A step cap is a ceiling, not a stop condition. The log showed 11 turns
        ;; ending here, one after 2,549,158 ms (42 minutes) — with no word on WHAT
        ;; the model was doing at the ceiling. Scorers already recover the last
        ;; assistant text for exactly this reason; the live loop did not.
        (let [last-text (or (->> (reverse @!msgs)
                                 (filter #(and (= "assistant" (:role %))
                                               (not (str/blank? (str (:content %))))))
                                 first :content str)
                            "")
              names (->> (take-last 4 @!log) (map :name) (remove nil?) (str/join " → "))]
          (emit {:kind :tool
                 :text (str "[max-steps] hit the " max-steps "-step cap"
                            (when (seq names) (str " after: " names))
                            " — the task was not finished; raise :max-steps or split it")})
          {:status :max-steps :messages @!msgs :steps max-steps :tool-log @!log :usage @!usage
           :text last-text :loaded-tools (vec @!loaded)})
        :else
        (let [_ (ensure-message-ids! !msgs !archive-state)
              _ (reset! !pics [])
              _ (when steer
                  ;; steering is drained at a STEP boundary — see the ns docstring
                  (let [pending (let [v @steer] (reset! steer []) v)]
                    (when (seq pending)
                      (swap! !msgs into (map (fn [s] {:role "user" :content (str s)}) pending))
                      (emit {:kind :tool :text (str "[steer] " (str/join " | " pending))}))))
              ;; THE PROACTIVE TRIM. Tool schemas are now static across steps so
              ;; the provider's prompt cache can reuse the front-loaded prefix;
              ;; the changing message-ID index/pressure lives in a trailing note
              ;; that is counted here but never persisted. Both schemas and that
              ;; note are part of what the server measures, so the budget check
              ;; includes them.
              step-tools (prompt-tools)
              ;; THE BUDGET THIS STEP ACTUALLY USES. The learned-evidence budget
              ;; WINS over the configured one: it is a measurement of this
              ;; endpoint, where the configured value may be a probe's answer or an
              ;; override for a different model. Either nil means 'nothing known
              ;; yet, send it intact'.
              budget (or @!evidence-budget max-context-tokens)
              pre-pressure (archive-context-pressure @!msgs budget step-tools)
              pre-note (archive-context-note @!msgs pre-pressure false)
              _ (reset! !msgs (compact-messages @!msgs budget
                                                (cond-> (vec step-tools)
                                                  pre-note (conj pre-note))))
              _ (ensure-message-ids! !msgs !archive-state)
              pressure (archive-context-pressure @!msgs budget step-tools)
              archive-action? (archive-action-requested? !archive-prompted? pressure)
              pressure-note (archive-context-note @!msgs pressure archive-action?)
              ;; CONTEXT PRESSURE, ONCE PER REQUEST — how big the prompt about
              ;; to be POSTed is, and the budget it must fit. The compaction
              ;; above already ran, so this is the prompt the provider actually
              ;; sees (tool schemas and trailing live note included).
              ;;
              ;; It is emitted HERE, synchronously before the request, rather
              ;; than as an event on "compacted": compaction is a moment in the
              ;; middle of a step with no delay to watch, and what a user wants
              ;; to SEE is the pressure itself — one prompt at 43%, the next at
              ;; 97% — leaving compaction implicit in the numbers. The renderer
              ;; folds it into the session usage (`:context-tokens` /
              ;; `:context-limit`), and a prompt about to be refused for size
              ;; is visible BEFORE it is refused.
              _ (when-let [limit budget]
                  (emit {:kind :context
                         :limit (long limit)
                         :estimate (est-tokens
                                    (cond-> @!msgs pressure-note (conj pressure-note))
                                    step-tools)}))
              ;; THE RECOVERY LOOP. One iteration per ATTEMPT at this step. A
              ;; context overflow is the one failure the loop can FIX, so it is
              ;; caught here rather than escaping and killing the turn (and taking
              ;; the thread with it, because the caller then keeps an oversized
              ;; history that every later turn re-sends). Each retry is strictly
              ;; smaller than the last, and bounded — and the retry is decided
              ;; OUTSIDE the catch, because `recur` may not cross a `try`.
              {:keys [text reasoning tool-calls malformed usage
                      elapsed-ms first-frame-ms frames cancelled?]}
              (loop [attempt 1]
                (let [_ (ensure-message-ids! !msgs !archive-state)
                      attempt-budget (or @!evidence-budget max-context-tokens)
                      attempt-pressure (archive-context-pressure @!msgs attempt-budget step-tools)
                      context-note (archive-context-note @!msgs attempt-pressure archive-action?)
                      request-messages (cond-> @!msgs
                                         context-note (conj context-note))
                      outcome
                      (try
                        (transport/stream-chat! (assoc llm
                                                       :messages request-messages
                                                       :tools step-tools
                                                       :project-dir cwd
                                                       ;; THE STOP BUTTON, FINALLY WIRED. Until this
                                                       ;; line, `!cancel` was only read at the TOP of
                                                       ;; the step loop — so a stop during a
                                                       ;; completion changed nothing until the whole
                                                       ;; generation had been streamed, paid for and
                                                       ;; labelled cancelled. The transport now closes
                                                       ;; the in-flight read and returns
                                                       ;; `:cancelled? true` promptly.
                                                       :cancel !cancel
                                                       :on-delta (fn [c] (emit {:kind :answer :text c}))
                                                       :on-reasoning (fn [c] (emit {:kind :thinking :text c}))))
                        (catch Throwable e
                          ;; A RATE LIMIT THAT SURVIVED THE TRANSPORT'S OWN
                          ;; RETRIES, at TURN level. The transport retries a 429
                          ;; for a few seconds so a single step does not look
                          ;; hung; a turn that has spent 30 minutes and 239 paid
                          ;; calls can afford to wait for the provider's own 22
                          ;; seconds instead of throwing that work away.
                          ;;
                          ;; THIS IS THE HALF THE TRANSPORT FIX COULD NOT DO. Its
                          ;; ceiling is `rate-limit-max-wait-ms` (30s) and a
                          ;; bucket crossed by 239 requests does not clear in 2
                          ;; seconds — so on the measured turn the retry would
                          ;; have changed only the error message, and the turn
                          ;; would still have died with all its steps.
                          ;;
                          ;; BOUNDED and ANNOUNCED. Unbounded is a turn that
                          ;; never ends; silent is a ten-minute pause that reads
                          ;; as a hang, which is the very confusion the stall
                          ;; messages exist to prevent.
                          (cond
                            (and (transport/rate-limited? e)
                                 (< (long @!rate-limit-waits)
                                    (long default-turn-rate-limit-retries))
                                 (let [w (transport/retry-after-ms e)]
                                   ;; NO INVENTED WAIT: a 429 with no
                                   ;; `Retry-After` is thrown, because guessing
                                   ;; how long a bucket needs is how a turn sits
                                   ;; in silence for the wrong length of time.
                                   (and (some? w)
                                        (<= (long w) (long turn-rate-limit-max-wait-ms)))))
                            (let [wait-ms (long (transport/retry-after-ms e))
                                  n (swap! !rate-limit-waits inc)]
                              (emit {:kind :line
                                     :text (str "[grog] rate limited by the provider"
                                                " — waiting " (quot wait-ms 1000)
                                                "s before retrying this step ("
                                                n " of " default-turn-rate-limit-retries
                                                "). Nothing is lost; the turn keeps its steps.")})
                              (when on-retry
                                (on-retry {:attempt n
                                           :retries default-turn-rate-limit-retries
                                           :error e :wait-ms wait-ms
                                           :rate-limited? true}))
                              ;; SLEEP IN SLICES, so a stop lands promptly
                              ;; rather than after a ten-minute wait. This is
                              ;; the same wedge-safety rule as the stall
                              ;; watchdog: a stop must never wait on a sleep.
                              (let [deadline (+ (System/currentTimeMillis) wait-ms)]
                                (loop []
                                  (when (and (not @!cancel)
                                             (< (System/currentTimeMillis) deadline))
                                    (Thread/sleep (long (min 250 (- deadline (System/currentTimeMillis)))))
                                    (recur))))
                              ;; A STOP DURING THE WAIT IS A STOP, not a retry
                              (if @!cancel
                                {:cancelled? true}
                                {:retry true}))

                            (overflow-error? e)
                            (let [d (ex-data e)
                                  context-limit (:context-limit d)
                                  prompt-tokens (:prompt-tokens d)
                                  too-big? (pos? (long (or prompt-tokens 0)))
                                  ;; Learn the window from the provider's own words:
                                  ;; the highest-quality number grog can get, kept
                                  ;; in this process so the next turn starts knowing
                                  ;; rather than guessing (never written to disk).
                                  _ (learn-from-overflow! llm context-limit)
                                  _ (when on-overflow
                                      (on-overflow {:step step :attempt attempt
                                                    :estimate (est-tokens request-messages step-tools)
                                                    :limit context-limit
                                                    :prompt-tokens prompt-tokens}))
                                  before (est-tokens request-messages step-tools)
                                  rate-limited? (transport/rate-limited? e)
                                  ;; REMEMBER WHAT THE ENDPOINT REFUSED, so the
                                  ;; NEXT step trims BEFORE it is refused again
                                  ;; instead of leaning on this recovery every
                                  ;; step. Two thirds of the refused size is
                                  ;; the target: one refusal is evidence that
                                  ;; `before` is too big, not a measurement of
                                  ;; where the line is, so aim well under it
                                  ;; rather than a few tokens below. Never
                                  ;; RAISES the budget — a later, smaller
                                  ;; success must not license a bigger prompt.
                                  _ (swap! !evidence-budget
                                           (fn [old]
                                             (let [target (quot (* 2 (long before)) 3)]
                                               (if (and old (< (long old) (long target)))
                                                 (long old)
                                                 (long target)))))
                                  had (count @!msgs)]
                              (if (>= attempt (inc (long max-overflow-recoveries)))
                                ;; Already shrunk and been refused again. Report it
                                ;; with both sizes and what to do — never as a
                                ;; bare 400 the user has to decode, and never by
                                ;; silently dropping the conversation. A 429 is
                                ;; named AS a rate limit: nothing overflowed, and
                                ;; saying "context overflow" would send the user
                                ;; to /clear when the answer is to wait.
                                (throw (ex-info
                                        (str (if rate-limited?
                                               "rate limited on tokens, and distilling did not help: the prompt (~"
                                               "context overflow: the prompt (~")
                                             " tokens estimated, "
                                             (when too-big? (str prompt-tokens " by the server's count, "))
                                             "tool schemas included) does not fit the model's context window"
                                             (when context-limit (str " (" context-limit " tokens)"))
                                             ". Tried " attempt " time(s), distilling harder each time, and was "
                                             "refused again — the conversation is kept, so nothing was lost, "
                                             (if rate-limited?
                                               (str "but this endpoint will not take the request at this pace. "
                                                    "Wait for the rate limit to clear, then retry the turn, "
                                                    "or shorten the request.")
                                               (str "but this model cannot take it. Start a new session (/clear), "
                                                    "pick a larger-context model (/model), or shorten the "
                                                    "request.")))
                                        d))
                                (let [distilled (ctx/distill @!msgs
                                                             (distill-opts overflow-budget context-limit
                                                                            rate-limited? attempt))
                                      after (est-tokens distilled step-tools)]
                                  (reset! !msgs distilled)
                                  (emit {:kind :tool
                                         :text (str (if rate-limited?
                                                      "[rate limited] the prompt is too big for this "
                                                      "[context overflow] the prompt did not fit ")
                                                    (or context-limit "the model's window")
                                                    " — distilled " had " message(s) from ~" before
                                                    " to ~" after " tokens and retrying this step"
                                                    (str " (attempt " (inc attempt) " of "
                                                         (inc max-overflow-recoveries) ")"))})
                                  {:retry true})))
                            ;; EVERYTHING ELSE. This `cond` replaced a
                            ;; `(if-not (overflow-error? e) (throw e) …)` and,
                            ;; with no `:else`, ANY other failure (a 401, a
                            ;; mid-stream stall, a dead socket) fell out of it
                            ;; as nil — so the turn reported `:done` with an
                            ;; empty answer. A swallowed error is the worst
                            ;; shape available here: it is the same "seven
                            ;; words and no way forward" failure this loop
                            ;; exists to end, spelled as silence.
                            ;;
                            ;; AND A DIAGNOSIS, not seven words: the endpoint,
                            ;; the model, how many attempts were made and the
                            ;; knob to raise, with the cause preserved. The
                            ;; report that started the stall work was
                            ;; `[grog] loop error: Read timed out` — true and
                            ;; unusable.
                            :else
                            (throw (ex-info
                                    (str (if (transport/rate-limited? e)
                                           "rate limited by the provider"
                                           "the LLM request failed")
                                         ": " (.getMessage ^Throwable e)
                                         " (endpoint " (:url llm) ", model " (:model llm)
                                         ", after " attempt " attempt(s)"
                                         (when-let [ms (:socket-timeout-ms llm)]
                                           (str "; raise :llm :socket-timeout-sec, now "
                                                (long (quot (long ms) 1000)) "s"))
                                         ")")
                                    (merge {:status (or (:status (ex-data e)) :transport)
                                            :url (:url llm) :model (:model llm)
                                            :attempts attempt :step step
                                            :estimate (est-tokens request-messages step-tools)}
                                           (ex-data e))
                                        e)))))]
                   ;; A STOP IS NOT A RETRY, whichever half saw it: the
                   ;; transport labels its own cancelled stream `:cancelled?`, and
                   ;; the rate-limit wait above returns the same key when the wait
                   ;; was interrupted. Both flow through as the step outcome and
                   ;; are turned into `:status :cancelled` below — one place, so
                   ;; the two can never disagree. (Returning a turn-shaped map
                   ;; HERE instead destructured into a STEP result, so the cancel
                   ;; came back as `:done` with an empty answer — measured by
                   ;; scripts/stop-cancel-test.clj.)
                   (cond
                     (:retry outcome) (recur (inc attempt))
                     :else outcome)))]
           (when usage (swap! !usage merge-usage usage))
           ;; THE TURN'S TOTAL, AFTER EVERY STEP — not only the terminal one.
           ;;
           ;; This used to be emitted on the terminal step alone, so a turn that
           ;; threw part-way (a stall, a 401, an overflow that survived recovery)
           ;; never published a total at all — and the tokens its completed steps
           ;; had already been BILLED for were invisible to every client. Emitting
           ;; here means the answer to "what has this turn cost so far" is on the
           ;; wire from the first step that completes, whatever happens next.
           ;;
           ;; It is an ABSOLUTE per-turn total, not a delta, so a consumer must
           ;; REPLACE its turn figure with it rather than add — see
           ;; `grog.client.loop/record-usage!`, which folds it into the session
           ;; exactly once.
           (emit {:kind :usage :text (pr-str (or @!usage {}))})
          ;; THE RATE, per STEP. The client's status bar ticks a live counter
          ;; from its own view of the stream (it is the only party that sees the
          ;; bytes arrive), but this is the one number that can be MEASURED
          ;; rather than estimated: the provider's `completion_tokens` over the
          ;; step's own generation time. Emitting it as its own segment gives
          ;; the live estimate something to settle onto, and makes a slow
          ;; endpoint diagnosable from the transcript after the fact.
          ;;
          ;; `:usage` (the accumulated turn total) still follows on the final
          ;; step, where it is complete; this rides every step.
          (let [gen-ms (max 0 (- (long (or elapsed-ms 0)) (long (or first-frame-ms 0))))
                r (token-rate (:completion_tokens usage) gen-ms frames)]
            (when r
              (swap! !gen-ms + gen-ms)
              (swap! !gen-tok + (long (or (:completion_tokens usage) 0)))
              (emit {:kind :rate
                     :text (format "%.1f tok/s (%.1f avg · %d tok in %.1fs)"
                                   (double r)
                                   (double (/ (double @!gen-tok)
                                              (max 0.001 (/ (double @!gen-ms) 1000.0))))
                                   (long (or (:completion_tokens usage) 0))
                                   (/ (double gen-ms) 1000.0))})))
          (doseq [m malformed]
            (emit {:kind :tool :text (str "[bad arguments] " (:why m) " raw=" (:raw m))}))
          (if (true? cancelled?)
            ;; A STEP THE USER STOPPED. `text` is the partial answer, and the client
            ;; has already streamed it (`on-delta` fired as it arrived), so it is NOT
            ;; re-emitted here and NOT returned as `:text` — a truncated answer must
            ;; not be recorded or replayed as if the model had finished it. `:messages`
            ;; is left untouched by this step for the same reason.
            {:status :cancelled :messages @!msgs :steps (dec step) :tool-log @!log
             :usage @!usage :loaded-tools (vec @!loaded)}
          (if (empty? tool-calls)
            (do
                ;; THE ANSWER IS PART OF THE CONVERSATION. `:messages` is what the
                ;; caller replays on the NEXT turn (grog.client.loop stores it in
                ;; the session's `!messages`), and until now the final assistant
                ;; text lived only in `:text`, never in `:messages`. So a session
                ;; handed the model its own questions and tool traffic but NOT its
                ;; own previous answers — "as I said earlier" was unrecoverable,
                ;; and a follow-up turn could re-do work it had already reported
                ;; doing. The tool-call branch below already appends its assistant
                ;; message; the terminal branch was the gap. Blank text appends
                ;; nothing, so a turn that produced no answer cannot inject an
                ;; empty turn some providers reject.
                (let [answered (when (seq (str/trim (str text)))
                                 {:role "assistant" :content (str text)})]
                  (when answered (swap! !msgs conj answered))
                  {:status :done :messages @!msgs :steps step :usage @!usage
                   :text text :reasoning reasoning :tool-log @!log
                   :loaded-tools (vec @!loaded)}))
            (do
              (swap! !msgs conj
                     {:role "assistant"
                      :content (when (seq text) text)
                      :tool_calls (mapv (fn [c] {:id (:id c) :type "function"
                                                 :function {:name (:name c)
                                                            :arguments (json/generate-string (or (:arguments c) {}))}})
                                        tool-calls)})
              (doseq [c tool-calls]
                (let [_ (ensure-message-ids! !msgs !archive-state)
                      ;; THE REPETITION GUARD (improvements #15). A step cap is a
                      ;; crude proxy for "the model is stuck"; this is the thing
                      ;; itself. Count identical calls (same name, same args) this
                      ;; turn: the 2nd warns, the 3rd is refused rather than run.
                      ;; Without it, uncapping the loop would mean a stuck model
                      ;; runs until the user notices — which is what the cap was
                      ;; really protecting against.
                      sig (step-signature (:name c) (:arguments c))
                      seen (get (swap! !reps update sig (fnil inc 0)) sig)
                      repeat-decision (cond (= seen repetition-refuse) :refuse
                                            (= seen repetition-warn)   :warn
                                            :else nil)
                      decision (or repeat-decision
                                   (if (:invalid-json c) :reject (gate! (:name c) (:arguments c))))
                      {rtext :text rerr :error? rimg :image rattached :attached rdropped :dropped}
                      (cond
                        ;; A STOP DURING THE TOOL PHASE. The step's tool calls are
                        ;; already decided, but running them is ACTION on the user's
                        ;; files and accounts — exactly what they pressed Stop to
                        ;; prevent. Reported as not-run so the transcript says why.
                        @!cancel
                        {:text "tool call NOT RUN — the user stopped this turn. Do not retry it; wait for the next instruction."
                         :error? true}

                        (= :refuse decision)
                        {:text (str "tool call REFUSED — this is identical call number " seen " to "
                                    (:name c) " this turn (same arguments). Repeating it will "
                                    "not change the result. Stop, say what you have, and either change "
                                    "the approach or ask the user.") :error? true}

                        (:invalid-json c)
                        {:text (str "tool call REJECTED: arguments were not valid JSON. raw="
                                    (pr-str (:raw (first (filter #(= (:index %) (:index c)) malformed)))))
                         :error? true}

                        (= :reject decision)
                        {:text (str "tool call REJECTED by the user — " (:name c)
                                    " was NOT run. Ask before retrying, or choose another approach.")
                         :error? true}

                        :else (dispatch! {:local all-local :mcp-conn mcp :attach! attach!
                                          :!deferred !deferred :!loaded !loaded
                                          :!pics !pics}
                                         (:name c) (:arguments c)))]
                  (swap! !log conj {:name (:name c) :args (:arguments c)
                                    :decision decision
                                    :error? (boolean rerr) :text (str rtext)
                                    :invalid-json (boolean (:invalid-json c))})
                  (emit {:kind :tool :text (str (:name c) " " (pr-str (or (:arguments c) {}))
                                                (when (= :reject decision) "  → REJECTED")
                                                (when rerr "  → ERROR"))})
                  ;; the warning half of the guard: the call still RUNS, but the
                  ;; repeat is said out loud so the next step is the model's choice
                  ;; rather than a surprise at step 12.
                  (when (= :warn repeat-decision)
                    (emit {:kind :tool :text (str "  ⚠ repeated call (" seen "× this turn): "
                                                  (:name c) " with identical arguments — if the result "
                                                  "is the same, change the approach.")}))
                  ;; a search that attached schemas is worth ONE visible line: the
                  ;; toolbelt changed, and a silent change is how a model ends up
                  ;; unsure what it can call.
                  (when (seq rattached)
                    (emit {:kind :tool :text (str "  loaded " (count rattached) " tool(s): "
                                                  (str/join ", " rattached))}))
                  (when (seq rdropped)
                    (emit {:kind :tool :text (str "  dropped (cap): " (str/join ", " rdropped))}))
                  (emit {:kind :tool :text (str "  " (first (str/split-lines (str rtext))))})
                  (swap! !msgs conj {:role "tool" :tool_call_id (:id c)
                                     :content (str (when rerr "ERROR: ") (tools/clip rtext))})
                  ;; a tool's PICTURE is COLLECTED, not attached here — it goes
                  ;; into the conversation once, after the last of this step's
                  ;; results, so it sits after the calls that produced it and
                  ;; never between two results (see `present-images!`).
                  (when rimg
                    (swap! !pics conj {:caption (str (:name c))
                                        :media_type (:media_type rimg)
                                        :base64 (:base64 rimg)}))))
              ;; THE STEP'S RESULTS ARE ALL IN. Show its pictures now, and demote
              ;; any picture a previous step left — so the next request carries
              ;; exactly one picture, the one this step asked for.
              (when (seq @!pics)
                (swap! !msgs present-images! !shown @!pics))
              (recur (inc step))))))))))
