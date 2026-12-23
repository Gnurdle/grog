(ns grog-web.core
  "grog web client renderer: tabs, status bar, trust/model, tool-approval
  and LLM-question dialogs. Transport lives in Electron main; this ns only sees
  window.grogAPI (see doc/clients/web-client-plan.md).

  The renderer is THIN: no ECA/MCP/native deps. ECA's raw `:content` is
  normalized into the role vocabulary here."
  (:require [clojure.string :as str]
            [reagent.core :as r]
            [reagent.dom :as rdom]
            [re-frame.core :as rf]
            [grog-web.voice :as voice]
            [grog-web.export :as export]
            [grog-web.md :as md]
            [grog-web.perf :as perf]))

;; --- helpers ---------------------------------------------------------------

;; Forward declaration: `!follow?` is defined with the transcript further down,
;; but the `:send` handler above uses it (sending re-pins to the bottom).
;; `overlay` is likewise defined with the dialogs, but the wire-refusal sheet is
;; declared earlier (it is not a dialog — it is a hard stop) and uses it.
(declare !follow? overlay)

(defn human-number
  "A count as the reader would say it: `0`, `947`, `4.1K`, `432K`, `12.2M`.

  THE POINT IS THE ROW, NOT THE PRECISION. The token total is a glance, and six
  and seven-digit integers (`432100`, `12250134`) are read digit by digit — they
  cost the reader work and stop the eye. Thousands stay exact (`947`), because a
  conversation under 1000 tokens is one a reader still counts in ones.

  ONE DECIMAL, ROUNDED — not truncated — below 100K: `4150` must read `4.2K`, or
  the number sits still for a while and then jumps two. From 100K up the decimal
  is DROPPED, because `412.3K` is more digits than `412K` for no information, and
  the difference between 412K and 413K has never changed anyone's decision.

  THE SCALE IS CHOSEN AFTER ROUNDING, which is the only way the boundaries hold:
  choosing it from the raw value renders 999999 as `1000K` (three digits plus a
  unit, when `1.0M` is what anyone would say) and 99999 as `100.0K` (a decimal
  that the 100K rule exists to remove).

  A NEGATIVE or non-numeric value is `0`, never NaN: this feeds a status bar, and
  `NaN tok` in a status bar looks like a crash.

  PUBLIC so the offline renderer test calls the REAL formatter: a test that
  re-derived these boundaries would keep passing after the formatter changed."
  [n]
  (let [n (double (or (when (number? n) n) 0))
        a (Math/abs n)]
    (if (or (js/isNaN a) (not (js/isFinite a)))
      "0"
      (let [sign (if (neg? n) "-" "")]
        (cond
          (< a 1000) (str sign (long a))
          ;; ROUND FIRST, then decide the unit — see the docstring. `scale` is the
          ;; rounded value in units, so the boundary tests read the number the
          ;; reader will actually see.
          :else
          (let [k (/ a 1000)
                k-r (Math/round k)]
            (cond
              ;; under 100K: one decimal, in thousands
              (< (Math/round (* k 10)) 1000)
              (str sign (.toFixed k 1) "K")

              ;; 100K–1M: whole thousands
              (< k-r 1000) (str sign k-r "K")

              ;; 1M and above: one decimal, in millions
              :else (str sign (.toFixed (/ a 1000000) 1) "M"))))))))

(defn- usage-text
  "Compact one-line summary of a usage map: the session total, cost, and — while
  a turn is in flight — the in-flight estimate folded into it.

  `est` is the RENDERER'S OWN estimate for the turn being generated (chars/4, see
  `live-rate`). It is ADDED to the measured total rather than shown beside it, and
  that is a deliberate correction: the number on the left answers what this
  conversation has cost so far, and while the model is talking the honest answer
  is the measured total PLUS what this turn has produced. Two numbers on a
  crowded row, differing only by a `~`, made the reader do the addition — and made
  a fresh session read `0 tok` while 1200 tokens were visibly flowing out of the
  model.

  THE DEFINITIVE FIGURE REPLACES THE ESTIMATE, never adds to it: `est` is nil the
  moment the turn ends (`:running?` false), so the spine's measured total is then
  the whole number. Nothing here accumulates, so re-rendering cannot double-count.

  ALWAYS yields a token count (`0 tok` when `c` is nil). The status bar renders
  this unconditionally — see `status-bar` — so returning an empty string for a
  session that has not finished a step yet would blank the one number the reader
  is watching."
  [c est]
  (let [measured (long (or (:sessionTokens c) 0))
        est (long (or est 0))
        total (+ measured est)]
    (str (human-number total) " tok"
         ;; the `~` says part of this total is an estimate. Without it the number
         ;; silently changes size when the turn ends and the real figure lands.
         (when (pos? est) "~")
         (when (:lastMessageCost c) (str " · msg $" (:lastMessageCost c)))
         (when (:sessionCost c) (str " · $" (:sessionCost c))))))

(defn- context-graph
  "Measurements for the one-bar context widget, or nil when the budget is unknown.

  The bar is the prompt about to be sent. The immediately preceding request's
  context size is NOT a second bar any more: it is a vertical tick drawn on
  the same track at its own fraction of the budget, so current and previous
  read off one scale and the direction (up / down / same) is the tick's
  position relative to the fill's edge. Widths are fractions of the known
  budget."
  [c]
  (let [limit (long (or (:contextLimit c) 0))
        tokens (long (or (:contextTokens c) 0))
        baseline (long (or (:contextBaselineTokens c) 0))]
    (when (pos? limit)
      (let [pct (fn [n] (if (pos? n)
                          (max 1 (min 100 (js/Math.round (* 100.0 (/ (double n) limit)))))
                          0))
            direction (when (pos? baseline)
                        (cond (< tokens baseline) :down
                              (> tokens baseline) :up
                              :else :same))]
        {:limit limit :tokens tokens :baseline baseline
         :current-pct (pct tokens) :baseline-pct (pct baseline)
         :direction direction}))))

;; THE TWO SPELLINGS OF USAGE, AND WHY THIS EXISTS. There genuinely are two, and
;; they meet in this file:
;;
;;   * the EVENT stream (`usage` content) is camelCase — `:sessionTokens`,
;;     `:sessionCost` — modelled on ECA's wire shape;
;;   * the SPINE's own state (`chat/snapshot`, and so the session RECORD on disk)
;;     is kebab-case — `:session-tokens`, `:session-cost` — because it is Clojure
;;     data end to end.
;;
;; `usage-text` reads the camelCase keys, which is right for a live event. But a
;; tab that is OPENED or RESUMED is built from a SNAPSHOT, not from an event, so
;; its usage arrives kebab-case and every lookup missed: the total rendered
;; `0 tok` for a conversation that had spent half a million tokens — and it stayed
;; that way until the next turn end, when an event finally arrived. That is
;; precisely the number this figure exists to answer, so the gap is closed at the
;; boundary instead of teaching every reader both shapes.
(defn- normalize-usage
  "Coerce a usage map from EITHER spelling into the camelCase shape `usage-text`
  and the status bar read. Unknown extra keys pass through untouched, so a future
  field is not silently dropped; a nil / non-map value is nil."
  [u]
  (when (map? u)
    (cond-> u
      (and (nil? (:sessionTokens u)) (some? (:session-tokens u)))
      (assoc :sessionTokens (:session-tokens u))

      (and (nil? (:sessionCost u)) (some? (:session-cost u)))
      (assoc :sessionCost (:session-cost u))

      (and (nil? (:lastMessageCost u)) (some? (:turn-cost u)))
      (assoc :lastMessageCost (:turn-cost u))

      ;; the context meter's three numbers, from a session RECORD / snapshot
      ;; (kebab-case) — the live event path sends them camelCase already.
      (and (nil? (:contextTokens u)) (some? (:context-tokens u)))
      (assoc :contextTokens (:context-tokens u))

      (and (nil? (:contextLimit u)) (some? (:context-limit u)))
      (assoc :contextLimit (:context-limit u))

      (and (nil? (:contextBaselineTokens u))
           (some? (:context-baseline-tokens u)))
      (assoc :contextBaselineTokens (:context-baseline-tokens u)))))

;; --- tok/s: the LIVE counter -------------------------------------------------
;;
;; WHERE THE LIVE NUMBER COMES FROM, and why it cannot come from the spine. A
;; provider reports `usage` — and therefore its own `completion_tokens` — in the
;; FINAL frame of a stream, so a number derived from it can only ever be an
;; AFTER-THE-FACT average. The renderer is the only party that watches the answer
;; ARRIVE, delta by delta, so it is the only party that can show a rate WHILE the
;; model is still talking. That is the whole reason this counter exists here and
;; not in the status line's token meter.
;;
;; IT IS AN ESTIMATE, AND IT SAYS SO. Deltas are characters, and grog's own
;; convention (`grog.agent.context/chars-per-token`) is ~4 chars per token, so the
;; count is approximate — deliberately the SAME constant the spine uses for its
;; budget arithmetic, so the two numbers at least agree about what a token is. The
;; measured value arrives with the turn (see the loop's `:rate` segment, which
;; the client draws as a transcript line); this is what you watch in the meantime.
;;
;; ON TIMERS. The status bar's "no JS, no timers" comment below is about the TOKEN
;; METER, and it is right there: a timer per update would be pure waste, because
;; that number only changes when a report arrives. This counter is the opposite
;; case — it must keep ticking while NOTHING arrives, since a rate that freezes
;; whenever the model pauses is how a stall goes unnoticed. So there is exactly
;; ONE timer per streaming session (4 Hz, not 60), it starts on the first delta,
;; it stops itself the moment the session is no longer running, and it exists only
;; while a turn streams. Reagent re-renders on the atom it writes.

(def ^:private chars-per-token
  "≈4 chars/token, the SAME convention the spine uses for its budget arithmetic
  (`grog.agent.context/chars-per-token`). It is a rough factor either way — the
  point of using the same one is that the status bar and the context meter at
  least agree about what a token is."
  4.0)

(def ^:private rate-window-ms
  "How far back the rate looks. A whole-turn average is dominated by the opening
  burst and a per-delta rate is unreadable noise, so this is a short trailing
  window — long enough to be steady, short enough that a model which has slowed
  down stops looking fast."
  2000)

(def ^:private rate-render-ms
  "How often the counter is recomputed and repainted. 4 Hz reads as live without
  re-rendering the status bar 60 times a second."
  250)

(def ^:private generation-pause-ms
  "An inter-delta gap longer than this is a PAUSE, not generation: the wait for
  the first token, a tool call between steps, or the model thinking before it
  speaks. Those gaps are excluded from the rate's denominator. This is the live
  counter's equivalent of the loop's `:first-frame-ms` subtraction — without it a
  local model that spends 15s prefilling reads as 2 tok/s when it is producing
  60."
  1000)

(def ^:private rate-stale-ms
  "Stop the ticking timer once nothing has arrived for this long. The turn may
  still be alive (a tool call, a long prefill) — the counter just stops claiming
  to measure something, and restarts on the next delta. This is how the timer
  ends without the tick having to ask re-frame whether the session is running,
  which it cannot do from outside a reactive context anyway."
  2500)

;; One counter per session — two tabs can stream at once and each has its own
;; rate. `r/atom`, NOT a plain atom: the status bar derefs this while rendering,
;; and reagent only re-renders a component that derefs a REACTIVE atom.
;;
;; `id -> {:samples [{:at ms :chars n :gen-gap ms}]  ; trailing window
;;         :est-tok n                                ; this turn, chars/4
;;         :last-at ms :timer id :tick n}`
(defonce ^:private !rates (r/atom {}))

(defn- now-ms [] (.now js/Date))

(def ^:private max-samples
  "Hard cap on retained deltas, independent of the time window: a model emitting
  one character per chunk would otherwise put thousands of samples in the vector
  between two prunes."
  400)

(defn- prune-samples!
  "Drop samples older than the window from `samples` (oldest first)."
  [samples cutoff]
  (let [kept (vec (drop-while #(< (:at %) cutoff) samples))]
    (if (> (count kept) max-samples) (vec (take-last max-samples kept)) kept)))

(defn- rate-of
  "The live rate for `st` as `[tok-per-sec est-tokens]`, or nil when it cannot be
  computed without dividing by nearly nothing.

  Numerator: the characters in the trailing window, over the chars-per-token
  factor. Denominator: the GENERATION time in that same window — the sum of the
  per-sample gaps that were not pauses. Under ~250ms of generation time the
  divisor is too small to mean anything (the first delta or two would read as
  thousands of tok/s), so nil is returned and the bar stays quiet."
  [{:keys [samples est-tok]}]
  (let [cutoff (- (now-ms) rate-window-ms)
        win (prune-samples! samples cutoff)]
    (when (seq win)
      (let [chars (reduce + 0 (map :chars win))
            gen   (reduce + 0 (map :gen-gap win))]
        (when (>= (long gen) 250)
          [(/ (/ (double chars) chars-per-token) (/ (double gen) 1000.0))
           (long (or est-tok 0))])))))

(defn live-rate
  "The live generation rate for `sid` as `[tok-per-sec est-tokens]`, or nil when
  there is not yet enough measured generation time to say.

  PUBLIC on purpose: the status bar and the offline renderer tests must read the
  SAME function. A test that re-implemented the window arithmetic would keep
  passing after the real one broke."
  [sid]
  (rate-of (get @!rates sid)))

(defn- stop-rate!
  "Stop the ticking timer for `sid` and forget its samples."
  [sid]
  (when-let [id (:timer (get @!rates sid))]
    (js/clearInterval id))
  (swap! !rates dissoc sid)
  nil)

(defn- tick-rate!
  "Record one delta of `chars` characters for `sid`, now.

  Generation time is accumulated HERE, per delta, from the gap since the previous
  one — a gap longer than `generation-pause-ms` contributes ZERO, so prefill and
  tool pauses never enter the denominator. The first delta also contributes zero:
  everything before it was the wait for the first token."
  [sid chars]
  (let [t (now-ms)
        {:keys [timer] :as st} (get @!rates sid)
        last-at (:last-at st)
        gap (when last-at (- t (long last-at)))
        gen-gap (if (and gap (<= (long gap) (long generation-pause-ms))) (long gap) 0)
        est (+ (long (or (:est-tok st) 0))
               (long (Math/round (/ (double chars) chars-per-token))))]
    (swap! !rates assoc sid
           {:samples (conj (vec (:samples st)) {:at t :chars (long chars) :gen-gap gen-gap})
            :est-tok est
            :last-at t
            :timer timer})))

(defn- start-rate!
  "Start the repaint timer for `sid` if it is not already running. The tick only
  re-renders (and stops itself once the stream has gone quiet for
  `rate-stale-ms`) — `rate-of` reads the window, so nothing is recomputed here."
  [sid]
  (when-not (:timer (get @!rates sid))
    (let [id (js/setInterval
              (fn []
                (let [{:keys [last-at] :as st} (get @!rates sid)
                      idle (when last-at (- (now-ms) (long last-at)))]
                  (if (and idle (> (long idle) (long rate-stale-ms)))
                    (stop-rate! sid)
                    ;; writing the atom is what repaints the status bar
                    (when st (swap! !rates update sid assoc :tick (inc (long (or (:tick st) 0))))))))
              rate-render-ms)]
      (swap! !rates update sid assoc :timer id))))

(defn- line-of
  "Map one raw content to a transcript segment, or nil to skip it.

  The agent loop streams many content types in a turn: reasoning (`reasonText` wrapped in
  `reasonStarted`/`reasonFinished`), tool lifecycle (`toolCallPrepare` →
  `toolCallRunning` → `toolCalled`/`toolCallRun`), plus `progress`/`metadata`
  chatter. Only the ones with user-meaningful payload are painted; the rest are
  dropped so they can't pollute the transcript (or fragment the answer stream)."
  [content]
  (let [{:keys [type text name summary]} content]
    (case type
      "text"            {:kind :answer   :text (str (or text ""))}
      "thinking"        {:kind :thinking :text (str (or text ""))}
      "reasonText"      {:kind :thinking :text (str (or text ""))}
      "toolCalled"      {:kind :tool     :text (str "⚙ " (or summary name "tool"))}
      "toolCallRun"     {:kind :tool     :text (str "⚙ " (or summary name "tool"))}
      ;; THE MEASURED RATE IS NOT PART OF THE ANSWER. It is a per-step diagnostic
      ;; the loop publishes for the reader (and for a remote client), and it used
      ;; to arrive as `"text"` — which is `:answer`: painted in the answer colour,
      ;; and coalesced INTO the answer blob, so the prose ran straight into
      ;; "(1.2 tok/s …)" with no line break. Its own kind gives it its own
      ;; segment, which is what supplies the newline above it (the transcript's
      ;; `space-y-3`) and the thinking colour below.
      "rate"            {:kind :rate     :text (str (or text ""))}
      ;; THE `/model` LISTING — a GFM Markdown table from the spine
      ;; (`config/model-table-md`), rendered as a REAL <table>.
      ;;
      ;; Its own kind (`:table`) rather than `:answer`, because it is not part of
      ;; the conversation: it must not be coalesced into a streaming answer blob
      ;; or painted as one. `:answer` would do both (`append-segment` merges
      ;; consecutive `:answer` runs).
      ;;
      ;; A plain `:line` (what this used to be — the spine's `line!`d text) is
      ;; rendered VERBATIM, so the table's pipes and dashes came out as exactly
      ;; the raw spew this replaces. Only Markdown gets a <table>.
      "modelList"       {:kind :table    :text (str (or text ""))}
      ;; "usage" is deliberately NOT a segment here. It arrives mid-stream, and a
      ;; segment landing between two :answer/:thinking chunks BREAKS the
      ;; consecutive-run coalescing in `append-segment` — the answer gets split in
      ;; half every time usage updates. It belongs in the status bar; see `:ev`.
      ;; an assistant image (from an MCP tool's image content block or image
      ;; generation) — ECA sends it inline as base64; render it, don't text it.
      "image"           {:kind :image    :media_type (str (or (:mediaType content) "image/png"))
                         :base64 (str (:base64 content))}
      ;; lifecycle / noise — deliberately not painted
      ("reasonStarted" "reasonFinished" "progress" "metadata"
       "toolCallPrepare" "toolCallRunning") nil
      ;; UNKNOWN — now PAINTED, not merely logged. This branch used to return nil,
      ;; which is how the agent loop's `tool-call-dropped` notice ("the model
      ;; emitted a DSML tool call that could not be parsed … the call was
      ;; dropped") became invisible in the UI: a real diagnostic, discarded for
      ;; not appearing in the list above. Any unknown type carrying text is shown
      ;; as a diagnostic line, so the next notice the loop invents is visible
      ;; without anyone remembering to add it here — a hard-coded list is a thing
      ;; that goes stale.
      (let [msg (str (or text summary name ""))]
        (if (str/blank? msg)
          (do (.log js/console "[grog-web] unhandled content type (no text):" (pr-str type))
              nil)
          (do (.log js/console "[grog-web] unhandled content type:" (pr-str type) msg)
              {:kind :line :text (str "⚠ " (or name type) ": " msg)}))))))

;; The project the client opens is decided by the SPINE (`startup`), never
;; hard-coded here. It used to be a literal "grog" — the developer's own
;; project, which exists on nobody else's machine. On a fresh install the spine
;; seeds the getting-started project (`ouroboros`); see the :startup-ok event.

(defn- opt-label
  "Render one option from a question, tolerating ECA sending strings or maps."
  [o]
  (cond
    (string? o) o
    (map? o)    (str (or (:label o) (:value o) (:text o) (pr-str o)))
    :else       (str o)))

;; --- the command reference (ONE source of truth) ---------------------------
;;
;; Both the onboarding panel AND `/help` render from this, so they can never
;; drift. `[command description trigger]`; `trigger` is the UI/keyboard
;; equivalent where one exists ("—" = command line only). The renderer answers
;; `/help` LOCALLY from this, instead of round-tripping the spine's text dump.
(def ^:private help-rows
  [["/help"    "this list — everything grog can be told to do"           "—"]
   ["/project" "list · switch · create (/project new <name>) · delete (/project rm <name>, or ✕ in the picker)"
    "Ctrl+T projects · Ctrl+W close tab (last one exits) · Ctrl+Shift+T all tabs · Ctrl+Tab next (working set) · Ctrl+1‑9 jump (working set)"]
   ;; the discoverable half of parked sessions: a user who never learns this
   ;; exists cannot tell the difference between "parked" and "lost".
   ["sessions" "everything running AND everything parked — pick one back up"
    "the Sessions dialog (Ctrl+Shift+S) — a closed tab is kept, not deleted"]
   ;; `/proc`, not `/procedure`: the long name was the reported dead end — you
   ;; type what you remember, nothing recognises it, and the line goes to the
   ;; model to be deciphered. `/procedure` still routes, but this table shows the
   ;; short one because this table is what a user copies.
   ["/proc"    "list · check <id> · run <id> [k=v …] — a procedure runs with NO model; `check` before `run` is free"
    "—"]
   ["/model"   "show the current model + recents, or switch: /model <n> / <name>  (alias: /m)" "the Models dialog (Ctrl+M) — and the status bar's model line"]
   ["/provider"
    "list the transport catalogue, or set it: /provider <id> · add a port for a LOCAL server (/provider strata 8081 — a second launch)"
    "the Models dialog (Ctrl+M) — a model's URL holds its host and port"]
   ["/secret"  "store or remove a key — values are never printed"        "—"]
   ["/clear"   "start a fresh conversation"                              "—"]
   ["/doctor"  "check what is installed and whether it holds together"   "—"]
   ["/reset"   "factory reset, if things get too wonky"                  "—"]])

;; --- the SEND KEY: Enter, or Ctrl+Enter -------------------------------------
;;
;; A one-line chat box wants Enter-to-send. A box people paste stack traces and
;; multi-paragraph prompts into does not — there Enter must be a newline, and
;; Ctrl+Enter sends. Which one a user wants is a matter of what they type into
;; grog, and there is no right answer for everyone, so it is a setting.
;;
;; Stored like the font size and the per-kind styles: renderer-local in
;; `localStorage`, because it is a property of how THIS client's keyboard behaves,
;; not of the spine's configuration — two windows with different habits are not a
;; contradiction. The default is Ctrl+Enter, which is what grog has always done;
;; flipping the setting must therefore never change behaviour for anyone who never
;; opens Settings.
;;
;; ONE predicate (`send-key?`) decides, and `send-key-label` names it — every
;; surface that shows the binding (the composer placeholder, the hint line under
;; it, `/help`, the onboarding step) reads the LABEL rather than hard-coding
;; "Ctrl+Enter". That is the whole bug this feature otherwise creates: a hint
;; that says "Ctrl+Enter sends" while Enter sends is worse than no hint, because
;; the user believes it and blames the app when their newline vanishes.

(def ^:private send-key-local-storage-key "grog-web.enter-sends")

(defn send-key?
  "Should THIS keydown event send? `enter-sends?` is the setting:
    false (default) — Enter is a newline, Ctrl+Enter (or Cmd+Enter) sends;
    true            — Enter sends, Ctrl+Enter is a newline.

  Shift+Enter is ALWAYS a newline, in both modes. That is not a third setting:
  it is the escape hatch that makes either choice safe to hold down, and people
  reach for it by reflex in every chat box they have ever used."
  [enter-sends? e]
  (let [k (.-key e)
        mod? (boolean (or (.-ctrlKey e) (.-metaKey e)))]
    (and (= "Enter" k)
         (not (.-shiftKey e))
         (if enter-sends? (not mod?) mod?))))

(defn send-key-label
  "What sends, as the user reads it: \"Enter\" or \"Ctrl+Enter\". Used by every
  hint in the UI so none of them can drift from the actual binding."
  [enter-sends?]
  (if enter-sends? "Enter" "Ctrl+Enter"))

(defn- save-enter-sends! [on?]
  (try (.setItem (.-localStorage js/window) send-key-local-storage-key (if on? "1" "0"))
       (catch :default _ nil)))

(rf/reg-event-fx :set-enter-sends
  (fn [{:keys [db]} [_ on?]]
    (let [on? (boolean on?)]
      (save-enter-sends! on?)
      {:db (assoc db :enter-sends? on?)})))

(rf/reg-event-db :load-enter-sends
  (fn [db [_ on?]] (assoc db :enter-sends? (boolean on?))))

(rf/reg-sub :enter-sends? (fn [db _] (boolean (:enter-sends? db))))

;; Pure UI — no slash command, just a control or a key.
;;
;; A FUNCTION, not a def, because one row depends on the send-key setting: the
;; help text must name the key that actually sends. A static list would keep
;; promising "Ctrl+Enter" after the user flipped Enter-to-send — the exact stale
;; hint this feature has to avoid, in the one place a user goes to check.
(defn- ui-shortcuts [enter-sends?]
  [[(send-key-label enter-sends?)
    (str "send (" (if enter-sends? "Ctrl+Enter" "Enter") " is a newline; "
         "Shift+Enter is always a newline)")]
   ["Ctrl+E" "copy the whole transcript"]
   ["Ctrl+Shift+E" "export the session to a standalone HTML file"]
   ["Ctrl+= / Ctrl+- / Ctrl+0" "transcript font size"]
   ["Ctrl+B" "fold the projects rail (give the conversation the width)"]
   ["Ctrl+Shift+Space" "voice input (local speech-to-text)"]
   ["📎 / paste / drop" "attach a file or an image"]])

(defn- help-markdown
  "The `/help` reply — built from `help-rows`+`ui-shortcuts` so it matches the
  onboarding panel exactly. Markdown (the transcript renders it)."
  [enter-sends?]
  (str "**Commands** — anything starting with `/` is a command, not a message to "
       "the model. Most also have a UI trigger. A bare `/word` that is not a command "
       "is answered here with a suggestion — a typo costs no model turn.\n\n"
       "| Command | Does | Also via |\n|---|---|---|\n"
       (apply str (for [[c d t] help-rows] (str "| `" c "` | " d " | " t " |\n")))
       "\n**Keys / controls with no command:**\n\n"
       (apply str (for [[k d] (ui-shortcuts enter-sends?)] (str "- `" k "` — " d "\n")))))

;; --- db / events -----------------------------------------------------------

;; --- the tab set survives a restart ----------------------------------------
;;
;; WHAT IS PERSISTED, AND WHAT IS DELIBERATELY NOT. Only the tab ORDER and which
;; one was active — ids and a position, nothing more. No transcript, no model
;; state, no session data: the record on disk is the truth for all of that, and a
;; second copy in localStorage would be a cache that goes stale silently.
;;
;; COLD, NOT LIVE. Restoring tabs must NOT reconnect them. The user was explicit:
;; "they should just be ready to go, not live connections." So a restored tab is
;; painted from its record (`history`, which reads the file) and left ASLEEP — no
;; `resume`, no `watch`, no session in the spine's memory. It wakes on first use,
;; through the same `ensure-live!` path any parked session takes.
;;
;; That is why the spine keeps `history` OUT of `session-methods`: a read must
;; never wake a session, or restoring ten tabs would load ten of them.

(def ^:private tabs-key "grog-web.tabs")

(defn- save-tabs!
  "Persist `{:order [...] :active id}`. Never throws: a browser with storage
  disabled must not take the app down over a convenience."
  [order active]
  (try (.setItem (.-localStorage js/window) tabs-key
                 (js/JSON.stringify (clj->js {:order (vec order) :active active})))
       (catch :default _ nil)))

(defn- load-tabs
  "The persisted tab set, or nil. Shape-checked: a hand-edited or truncated value
  must yield nothing rather than a half-built tab strip."
  []
  (try
    (when-let [s (.getItem (.-localStorage js/window) tabs-key)]
      (let [m (js->clj (js/JSON.parse s) :keywordize-keys true)
            order (vec (filter string? (:order m)))]
        (when (seq order)
          {:order order
           :active (when (some #{(:active m)} order) (:active m))})))
    (catch :default _ nil)))

(defn- forget-tabs! []
  (try (.removeItem (.-localStorage js/window) tabs-key) (catch :default _ nil)))

;; A GLOBAL INTERCEPTOR, so the tab set is saved on EVERY change without threading
;; a save through nine events. It compares the two fields it cares about and
;; writes only when one of them actually moved — re-frame events fire constantly
;; (every streamed token), and writing localStorage at that rate would be a
;; stutter for no benefit.
;;
;; IT MUST NOT WRITE DURING STARTUP, and that is not a detail. `:init` runs with
;; an empty `:order`, and `:restore-tabs` runs with one too (the tabs arrive
;; asynchronously, one `:restore-tab` at a time). Saving in either window would
;; overwrite the very tab set we are about to read — the feature would delete
;; itself on first launch and there would be nothing to restore next time.
;;
;; So it holds off while a restore is in flight (`:restoring` > 0) and while the
;; app is still pristine (nothing opened, nothing restored). Once tabs exist, or
;; the user has opened something, every change is saved — including closing the
;; last tab, which is a real state and must survive a restart.
(defonce ^:private !last-tabs (atom nil))

(defn- persistable-tabs
  "The `[order active]` worth writing, or nil to skip this event."
  [db]
  (when db
    (let [order (:order db)]
      (when (and (not (pos? (long (or (:restoring db) 0))))
                 (or (seq order) (:opened? db)))
        [order (:active db)]))))

(rf/reg-global-interceptor
 (rf/->interceptor
  :id :persist-tabs
  :after (fn [ctx]
           (when-let [cur (persistable-tabs (-> ctx :effects :db))]
             (when (not= cur @!last-tabs)
               (reset! !last-tabs cur)
               (save-tabs! (first cur) (second cur))))
           ctx)))

;; THE WORKING SET IS PERSISTED LIKE THE TAB SET, and by the same shape: a
;; global interceptor that writes only when the list actually MOVED. The shortlist
;; is the one thing that must survive a relaunch — "where was I?" is answered by
;; it — and a set that resets on every launch is a set you have to rebuild by
;; hand every morning.
(def ^:private working-set-key "grog-web.working-set")

(defn- save-working-set! [ids]
  (try (.setItem (.-localStorage js/window) working-set-key
                 (js/JSON.stringify (clj->js (vec ids))))
       (catch :default _ nil)))

(defn- load-working-set []
  (try
    (when-let [s (.getItem (.-localStorage js/window) working-set-key)]
      (let [xs (js->clj (js/JSON.parse s))]
        (when (sequential? xs) (vec (filter string? xs)))))
    (catch :default _ [])))

(defonce ^:private !last-working-set (atom nil))

(rf/reg-global-interceptor
 (rf/->interceptor
  :id :persist-working-set
  :after (fn [ctx]
           (let [db (-> ctx :effects :db)
                 cur (when db (vec (:working-set db)))]
             (when (and cur (not= cur @!last-working-set))
               (reset! !last-working-set cur)
               (save-working-set! cur)))
           ctx)))

;; `:load-working-set` — restore the working set from localStorage on init.
;; Filtered to sessions the spine knows: a session that was deleted or parked
;; away must not be a row the strip cannot open.
;;
;; A COMMENT, not a docstring: `reg-event-db` takes `[id fn]` and has no
;; docstring slot (a docstring is read as the INTERCEPTORS — see the re-frame
;; warning this produced while it was written as one).
(rf/reg-event-db :load-working-set
  (fn [db [_ ids]] (assoc db :working-set (vec (or ids [])))))

;; --- the rail folded -------------------------------------------------------
;;
;; A FOLD, NOT A RESIZE: the projects column is either there or it is not. A
;; drag handle is a width to maintain and to find again, and a rail that is
;; mostly its own furniture at the width you left it is the thing folding is
;; for. Folded, the column is a narrow strip of its own controls (`rail-spine`
;; and the fold itself), and the conversation takes the rest — the transcript
;; is the thing that needs the width.
;;
;; IT IS PERSISTED (`localStorage`), like the font size and the working set:
;; folding the rail is how someone works, and a fold that resets on every
;; launch is one you have to make every morning.
;;
;; A COMMENT, not a docstring: `reg-event-db` takes `[id fn]` (a docstring is
;; read as the INTERCEPTORS — the re-frame warning that produced).
(def ^:private rail-folded-key "grog-web.rail-folded")

(defn- save-rail-folded! [on?]
  (try (.setItem (.-localStorage js/window) rail-folded-key (if on? "1" "0"))
       (catch :default _ nil)))

(rf/reg-event-db :load-rail-folded
  (fn [db [_ on?]] (assoc db :rail-folded? (boolean on?))))

(rf/reg-event-fx :toggle-rail
  (fn [{:keys [db]} _]
    (let [on? (not (:rail-folded? db))]
      (save-rail-folded! on?)
      {:db (assoc db :rail-folded? on?)})))

(rf/reg-sub :rail-folded? (fn [db _] (boolean (:rail-folded? db))))

(rf/reg-event-db :init
  (fn [_ _]
    {:sessions {} :order [] :active nil :focused? true
     :connected? false :socket-path "" :opened? false :font-size 16
     ;; THE SPINE CONTROL: `:detached?` is the USER's choice ("this window was
     ;; un-hooked on purpose") — not "the spine is unreachable". `:spine-info`
     ;; is what `server-status` last said about the transport this window is
     ;; attached to: {mode path attempts nextRetryAt retrying}.
     :detached? false :spine-info nil
     ;; per-kind transcript overrides (font/size/colour); {} = all defaults
     :seg-styles {}
     ;; the log pane (off unless the user turns it on; persisted like font-size).
     ;; `:log-lines` is a bounded TAIL — the file is the record, this is a viewer.
     ;; `:log-scope` :project keeps this session's lines plus everything
     ;; unattributed (client/global) — see `log-foreign?`.
     :log-open? false :log-lines [] :log-path nil :log-scope :project
     ;; THE WORKING SET — the shortlist of sessions you are switching between,
     ;; newest look first (see `touch-working-set`). Restored from localStorage
     ;; by `:load-working-set` on init, so it survives a relaunch.
     :working-set []
     ;; THE RAIL FOLDED — the projects column collapsed to a strip of its own
     ;; controls, so the conversation gets the width (see `sidebar`). Persisted
     ;; in localStorage like the font size, because a folded rail is how SOMEONE
     ;; WORKS, not a state to be reset on every launch.
     :rail-folded? false
     :dialog nil :dialog-input "" :q-input "" :projects []
     ;; startup (from the spine's `startup` call): which project to open, and
     ;; whether an LLM is even reachable — if not, the client shows the "Job 1"
     ;; onboarding page instead of a transcript.
     :home-project nil :bootstrap-needed? false :bootstrap-configured? false
     :bootstrap-dismissed? false :bootstrap-mcps nil :docs-dir nil :first-run? false
     ;; COLD RESTORE: how many tabs are still being rebuilt from disk, and which
     ;; one to focus when they are done. See `:restore-tabs`.
     :restoring 0 :restore-active nil
     ;; THE MODELS DIALOG's whole state (it is a self-contained dialog now — see
     ;; `models-dialog`). A model is a NAMED CHOICE: {name url model}, picked by
     ;; name. `:choices` is the list from the spine (`choices` RPC), `:templates`
     ;; the baked-in endpoints a new row starts from, `:model-info` the live
     ;; transport (what a session runs right now), `:recents` the LRU shortlist
     ;; for anything that is NOT a named choice.
     :choices [] :templates [] :model-info nil :model-sources [["local" "Local"]]
     :recents []
     ;; the editor form. `:choice-edit` is the name being edited, or "new".
     ;; nil = the dialog is showing only the list. The draft fields are the
     ;; user's text and are NEVER overwritten by a refresh while editing.
     :choice-edit nil :choice-name "" :choice-url "" :choice-model ""
     ;; a per-choice browse list: the endpoint of the row being edited, keyed by
     ;; url in `:choice-catalogue` (the spine caches per url, see the `models` RPC)
     :choice-browse nil :choice-catalogue {} :choice-query ""
     ;; the "start from a baked-in endpoint" list's search box
     :template-query ""
     ;; what the last save/probe/remove said, shown IN the form rather than only
     ;; in the status line — a validation failure must appear beside the field
     ;; that caused it.
     :choice-msg nil :choice-busy? false
     ;; what a row's `clone` button has asked for: a name awaiting confirmation.
     ;; A clone is written under a NEW name, so the user gets to see and edit that
     ;; name before it lands in grog.edn; nil means no clone is in flight.
     :choice-clone nil
     ;; the composer draft and its attachments are PER SESSION
     ;; ([:sessions sid :input] / [:sessions sid :attachments]) so swapping
     ;; projects cannot leak one project's text or image into another — they are
     ;; not top-level keys. See the :input / :attach-* events and their subs.
     :voice nil :recording? false :transcribing? false
     ;; THE PROJECT TREE'S OWN UI STATE: which projects the user has FLIPPED away
     ;; from their default (a set of names), and the open context menu
     ;; ({:x :y :id :project :confirm?}).
     ;;
     ;; The DEFAULT is not uniform — a project this window holds a session in
     ;; starts EXPANDED, every other project starts collapsed. So what is stored
     ;; is the FLIP, not "expanded" or "collapsed" alone: either of those would
     ;; need a second set to say "the user has not touched this one yet".
     :tree-flipped #{} :ctx-menu nil}))

(rf/reg-sub :db (fn [db _] db))
(defn- sess-of [db id] (get-in db [:sessions id]))

(defn- append-segment
  "Append a transcript segment. `nil` seg = nothing to paint (skipped). Consecutive
  :answer/:thinking runs coalesce into one growing blob; consecutive identical
  :tool/:line segments (lifecycle duplicates) are deduped."
  [db sid seg]
  (if (nil? seg)
    db
    (update-in db [:sessions sid :transcript]
               (fn [t]
                 (let [t (or t []) last-seg (peek t)]
                   (cond
                     (and last-seg
                          (= (:kind last-seg) (:kind seg))
                          (contains? #{:answer :thinking} (:kind seg)))
                     (conj (pop t) (update last-seg :text str (:text seg)))

                     (and last-seg
                          (= (:text last-seg) (:text seg))
                          (contains? #{:tool :line} (:kind seg)))
                     t

                     :else (conj t seg)))))))

(rf/reg-event-fx :startup-ok
  "The spine told us which project to open, and whether grog can talk at all.
  Store it, and decide what the window shows first.

  A LAUNCH OPENS NOTHING. It shows the matrix splash, with no session selected
  — the project rail is there with your projects and their sessions under them,
  but none of them is on screen until you poke one. `:open-ok` is what selects a
  session, and it runs from a pick (`:pick-project`), from a click on a session
  in the rail, from the sessions/tabs dialogs; none of those can happen before
  the window paints.

  THAT IS WHY THE PROJECT IS NOT AUTO-OPENED ANY MORE. It used to be, and the
  splash was the thing that suffered: a tab became active a few hundred
  milliseconds after the first paint, `shell` took the `active` branch, and the
  matrix rain was replaced by a transcript before it had drawn a frame. The
  splash was visible only on the paths where `open` FAILED — which is why the
  screen a user saw on a good launch was never the screen that was designed.

  THE TAB SET STILL COMES BACK, as TABS NAMED BY THEIR PROJECT, off to the side
  (`:restore-tabs`). What is gone is the automatic SELECTION: it is called with
  `:active nil`, so each restored tab is built and its conversation loaded, and
  none of them is opened. A restored tab shows its project's name from the
  snapshot rather than from an open session, and it says so honestly
  (`:asleep?`) until you poke it — at which point the ordinary select path
  makes it live.

  ONBOARDING STILL WINS, and it is the one case that DOES put something on
  screen: a fresh install (or a reset) has no tabs to restore, and the
  getting-started landing is the page that explains the app. It is not a
  conversation, and it is not what \"no tabs selected\" is about — sending the
  first message dismisses it to the transcript, which is the same \"poke it\"
  rule one level down."
  (fn [{:keys [db]} [_ s]]
    (let [db (-> db
                 (assoc :home-project (:project s)
                        :first-run? (boolean (:first-run? s))
                        ;; THE BUILD, FOR THE WINDOW TITLE. It is the one thing
                        ;; here that is not about a project. A session snapshot
                        ;; carries `:version` too (`:open-ok` stores it), but
                        ;; the title is painted at LAUNCH, before any tab
                        ;; exists, so this is where the launch title gets it.
                        ;; nil on an unstamped source tree, and `title-of` then
                        ;; leaves the version OUT rather than printing "nil".
                        :version (:version s)
                        :bootstrap-needed? (and (not (:bootstrap-dismissed? db))
                                                (boolean (get-in s [:bootstrap :needed?])))
                        :bootstrap-configured? (boolean (get-in s [:bootstrap :configured?]))
                        :bootstrap-mcps (vec (or (get-in s [:bootstrap :mcps]) []))
                        :docs-dir (get-in s [:bootstrap :docs-dir])))
          saved (when-not (:bootstrap-needed? db) (load-tabs))]
      (cond
        saved
        ;; RESTORE THE TABS, SELECT NONE. `:active` stays nil, so `shell` keeps
        ;; the splash up until the user pokes a tab; `:opened?` still goes true
        ;; (in `:restore-tabs`), which is what tells `shell` the spine is up.
        ;;
        ;; THE TITLE IS PUSHED HERE, not only from the tab events. It used to be
        ;; retitled only when a tab was selected, so a LAUNCH — the one moment
        ;; the window is called plain "grog", with no build number — was the one
        ;; moment the title could not yet say which build it was. The version
        ;; arrives with this same answer, so this is the first instant it CAN.
        ;; THE RAIL IS FILLED HERE TOO: `:restore-tabs` rebuilds this
        ;; window's own sessions, and `:tree-refresh` re-reads the SPINE's lists
        ;; (every project and every session, parked ones included) so the tree
        ;; has rows on the first paint rather than only once a dialog is opened.
        {:db db,
         :dispatch-n [[:restore-tabs (assoc saved :active nil)]
                      [:tree-refresh]
                      [:title-sync]]}

        ;; the landing is the whole point of a first run, and `shell` paints
        ;; `bootstrap-panel` for it; nothing is opened either way.
        ;;
        ;; BUT THE SPINE IS UP, SO THE BOOT CARD MUST GO. There is a THIRD case
        ;; here, and leaving it out is what hung the window: a configured install
        ;; with NO saved tabs (every tab closed, or a restore that found no
        ;; records). `:opened?` stayed false, `boot?` was false, `refused` was
        ;; false — so `shell`'s `(or opened? boot? refused)` gate never tripped and
        ;; the user stared at the boot card forever with a perfectly healthy
        ;; spine behind it. `:opened?` means "the spine answered", which is why
        ;; `:restore-tabs` sets it; this branch must set it too, or "no tabs" is
        ;; indistinguishable from "still booting". `shell` then paints the splash.
        ;;
        ;; BOTH EMPTY CASES PUSH THE TITLE, for the same reason as `saved`: the
        ;; spine has just said which build it is, and the window is called plain
        ;; "grog" until something carries it to the main process.
        :else
        ;; the same rail fill, in the branch with no saved tabs (a configured
        ;; install whose tabs were all closed): `:tree-refresh` re-reads the
        ;; spine's lists, so the tree is drawn rather than empty.
        {:db (assoc db :opened? true), :dispatch-n [[:title-sync] [:tree-refresh]]}))))

;; --- the conversation of a session this window was not holding ------------
;;
;; A resumed or re-opened session arrives with its history on disk and nothing
;; on screen: the spine's events are a LIVE stream with no replay (there is no
;; backlog in the hub), so a tab attached to an old conversation would otherwise
;; open blank and look like the conversation was lost. So the renderer ASKS for
;; the stored messages and paints them.
;;
;; The mapping is deliberately lossy in the same way a park is: the record keeps
;; `{:role :content}` pairs, not the tool calls, thinking blocks and streamed
;; deltas that produced them. A replayed turn therefore reads as what was SAID,
;; which is what someone coming back to a session needs — and it is marked with
;; a snark line so nobody mistakes it for a live transcript that happens to be
;; quiet.
(defn- history->segments
  "Stored messages → transcript segments. Roles other than user/assistant
  (`system`, `tool`) are dropped: the system prompt is the loop's business and a
  tool result replayed without its call is noise."
  [msgs]
  (vec (keep (fn [{:keys [role content]}]
               (let [t (str/trim (str content))
                     k (cond
                         (= role "user") :user
                         (= role "assistant") :answer
                         :else nil)]
                 (when (and k (seq t) (not (str/starts-with? t "<elided")))
                   {:kind k :text t})))
             msgs)))

(rf/reg-event-fx :history-load
  (fn [{:keys [db]} [_ id]]
    ;; PERF: the replay a resumed/poked tab waits on. The spine sends the RAW
    ;; stored messages — tool results and tool_calls included, which
    ;; `history->segments` then drops — so this span and the `history-js->clj`
    ;; one beside it are where "the history is 3 MB" shows up as time.
    (let [t0 (perf/now)]
      (perf/ensure! :history id)
      (perf/mark! "history-sent")
      (perf/waiting-for! :history)
      (-> (.call js/window.grogAPI "history" (clj->js {:id id}))
          (.then (fn [msgs]
                   (perf/mark! "history-reply" (- (perf/now) t0))
                   (perf/got! :history)
                   (let [t1 (perf/now)
                         m (js->clj (or msgs #js []) :keywordize-keys true)]
                     (perf/mark! "history-js->clj" (- (perf/now) t1))
                     (rf/dispatch [:history-loaded id m]))))
          (.catch (fn [_] (perf/got! :history) nil))))
    {:db db}))

(rf/reg-event-db :history-loaded
  (fn [db [_ id msgs]]
    ;; PERF: the projection off the wire into segments — the point where the
    ;; tool results and tool_calls the spine sent are thrown away.
    (let [t0 (perf/now)
          segs (history->segments msgs)
          _ (perf/mark! (str "history->segments n=" (count segs)) (- (perf/now) t0))
          ;; A SNARK BANNER IS NOT OUTPUT. A fresh tab is seeded with the startup
          ;; greeting, so "transcript is non-empty" cannot be the test for "this
          ;; tab already has something to lose" — it would block the replay on
          ;; exactly the tabs that got a banner.
          live? (some #(#{:user :answer :thinking :tool :line} (:kind %))
                      (get-in db [:sessions id :transcript]))]
      ;; only ever REPLACE a transcript with no real content: if the tab already
      ;; has live output (a turn ran while the history was in flight) that is the
      ;; fresher truth, and pasting the file over it would rewind the screen.
      (if (or (empty? segs) live?)
        db
        (assoc-in db [:sessions id :transcript]
                  (into [{:kind :snark
                          :text (str "— resumed: " (count segs) " message(s) from this session's "
                                     "saved conversation —")}]
                        segs))))))

;; --- the WORKING SET: the handful you are switching between ------------------
;;
;; A long-running workflow is a handful of sessions you bounce between for an
;; hour — a build streaming in one, a review in another, a question waiting in a
;; third — and the rail is a TREE, so switching meant finding a row again every
;; time: scroll, read, pick. This is the shortlist that answers "where was I?":
;; the last N sessions you LOOKED at, in the order you last looked, one key to
;; cycle and one digit to jump straight there.
;;
;; IT IS BY LOOKING, NOT BY ACTIVITY, for the same reason the project recent
;; shortlist is by switching (see `projects-tree`): the session you glanced at
;; two minutes ago is the one you want to get back to, whatever it did while
;; you were away. And it is DELIBERATELY NOT the tab order — a tab you closed
;; two hours ago is not still in the shortlist, because the moment you close it
;; it stops being a place you were.
;;
;; WHAT COUNTS AS A LOOK (one hook, `:select-tab`): the rail's session click
;; (`:tree-open-session` → `:select-tab`/`:open-ok`), a pick from the sessions
;; or tabs dialog, a keyboard cycle or jump, and a restored tab being opened.
;; Every one of those ends in `:select-tab` or `:open-ok`, and touching the set
;; from THOSE TWO is what makes "the session I am looking at" and "the last
;; position in the set" the same fact — a third call site is a switch that
;; forgot to be recent.

(def ^:private working-set-max
  "How many sessions the shortlist holds: 8 — the same size as the project
  recent shortlist, because they answer the same question one level down."
  8)

(defn- touch-working-set
  "Move `id` to the FRONT of the working set, de-duplicated and capped.

  Re-looking at a session that is already in the set MOVES it to the front
  rather than adding a second copy — that is what makes the set an LRU bound
  and not a first-in-first-out one, the same rule `projects/push-recent-project!`
  has. Returns the new set."
  [set-ids id]
  (let [id (str id)]
    (if (str/blank? id)
      (vec set-ids)
      (vec (take working-set-max (into [id] (remove #(= id %) set-ids)))))))

;; A COMMENT, not a docstring: `reg-sub` takes `[id :<- … fn]`.
(rf/reg-sub :working-set (fn [db _] (vec (:working-set db))))

(defn- move-watch!
  "Tell the spine WHICH session this window is looking at — one watch, one
  unwatch, always as a PAIR.

  THE PAIR IS THE WHOLE POINT. `:select-tab` did both and `:open-ok` did only
  the watch, so a session opened from the rail, a dialog or the working set kept
  its watcher count for good — and the rail's open badge is `watchers > 0`, so
  EVERY session you had ever opened showed open (the report). The two are one
  function now, so no path can add a watch without removing the last one.

  `prev` is unwatched only when it is a real, AWAKE tab: an asleep tab has no
  live session to stop watching (auto-park cannot see it anyway), and an id this
  window does not hold was never watched by it.
  An asleep `id` is not watched either: a restored tab has no live session, and
  the spine re-watches it when it revives.
  Both calls are fire-and-forget: a spine that is down must not stop a switch.

  Not when `prev` is `id` — re-selecting the tab you are on is not a move, and
  unwatching then watching the same id is a needless pair on every click.

  `prev` IS PASSED IN, not read from `db`: `:open-ok` calls this AFTER
  building the new db (so `db`'s `:active` is already `id`), and reading it
  here made `prev` equal `id` and the unwatch never ran — which is how the
  first version of this fix left the leak in place."
  [db prev id]
  (let [asleep? #(get-in db [:sessions % :asleep?])]
    (when (and prev (not= prev id) (get-in db [:sessions prev]) (not (asleep? prev)))
      (-> (.call js/window.grogAPI "unwatch" (clj->js {:id prev}))
          (.catch (fn [_] nil))))
    (when (and id (get-in db [:sessions id]) (not (asleep? id)))
      (-> (.call js/window.grogAPI "watch" (clj->js {:id id}))
          (.catch (fn [_] nil))))))

(rf/reg-event-fx :open-ok
  (fn [{:keys [db]} [_ snap]]
    (perf/mark! "open-ok")
    (let [id (:id snap)
          ;; THE ACTIVE BEFORE THIS OPEN — what `move-watch!` unwatches. Read
          ;; it here: `db` below has `:active` already set to `id`.
          was (:active db)
          ;; the picker's sources ride along on every open (config-derived), so
          ;; keep the last good list if this snapshot somehow lacks one; same for
          ;; the bootstrap/doc-dir hints.
          db (-> db
                 (assoc :model-sources (or (seq (:model-sources snap))
                                           (:model-sources db)))
                 (assoc :model-info (or (:model-info snap) (:model-info db)))
                 (assoc :recents (or (seq (:recents snap)) (:recents db)))
                 (assoc :bootstrap-needed? (if (:bootstrap-dismissed? db)
                                             false
                                             (boolean (get-in snap [:bootstrap :needed?])))
                        :bootstrap-configured? (boolean (get-in snap [:bootstrap :configured?]))
                        :bootstrap-mcps (or (seq (get-in snap [:bootstrap :mcps]))
                                            (:bootstrap-mcps db))
                        :docs-dir (or (get-in snap [:bootstrap :docs-dir])
                                      (:docs-dir db))))]
      (if (contains? (:sessions db) id)
        ;; already-open project: the server returns the existing session id.
        ;; THE WATCH MOVES HERE TOO: this is a switch (the `:active` changes)
        ;; and it changes `:active` without going through `:select-tab`, so it
        ;; must move the pair as well — a third path that set `:active` and
        ;; forgot the watch is how a session stays "open" forever.
        (let [_ (move-watch! db was id)]
        {:db (cond-> (-> db
                         (assoc :active id :opened? true)
                         ;; THE WORKING SET follows this LOOK too: an `open`
                         ;; on a session that is already a tab here is a switch
                         ;; (`:open-ok` is what a rail click and a dialog pick
                         ;; both land on), so it must move that session to
                         ;; the front — otherwise the session you just picked
                         ;; is not the one `Ctrl+Tab` goes back to.
                         (assoc :working-set (touch-working-set (:working-set db) id)))
               (get-in db [:sessions id :asleep?])
               (-> (assoc-in [:sessions id :asleep?] false)
                   (assoc-in [:sessions id :status] (or (:status snap) "idle"))
                   (assoc-in [:sessions id :running?] (boolean (:running? snap)))
                   (assoc-in [:sessions id :trust] (boolean (:trust snap)))
                   (assoc-in [:sessions id :pending-approval] (:pending-approval snap))
                   (assoc-in [:sessions id :pending-question] (:pending-question snap))
                   (assoc-in [:sessions id :usage] (normalize-usage (:usage snap)))))
         ;; A restored tab is a VIEW of a record, so a poke must also CLEAR
         ;; `:asleep?` (above) and PAINT its history — otherwise the tab looks
         ;; open with an empty transcript and every send fails.
         :dispatch-n (cond-> [[:title-sync]]
                       (and (get-in db [:sessions id :asleep?])
                            (pos? (long (or (:messages-count snap) 0))))
                       (conj [:history-load id]))})
        (let [db (-> db
            (assoc-in [:sessions id]
                      {:id id :project (:project snap)
                       :model (:model snap) :status (or (:status snap) "idle")
                       :version (:version snap)
                       ;; WHERE the model runs — the status line shows the
                       ;; provider beside the id.
                       :model-label (:model-label snap)
                       :provider (:provider snap)
                       :url (:url snap)
                       ;; the NAME the user gave that url+model pair. The spine
                       ;; DERIVES it on every snapshot (see `loop/snapshot+`), so
                       ;; a rename is already correct here and no push is needed.
                       :model-choice (:choice snap)
                       :trust (boolean (:trust snap))
                       :running? (boolean (:running? snap))
                       ;; WHAT IT IS WAITING ON. The spine's `:approval` and
                       ;; `:question` events are a LIVE stream with no replay, so
                       ;; a tab detached when the turn asked kept nothing:
                       ;; re-attaching showed a turn that looked merely busy,
                       ;; with the dialog gone and the wait on its way to
                       ;; rejecting on a timer. `session` now reports these out
                       ;; of the live atoms, so the tab can offer them again —
                       ;; which is most of what "background a tab" has to mean.
                       ;;
                       ;; `:answer` is absent on purpose: it is a callback into
                       ;; the SPINE's process, so answering stays a separate RPC
                       ;; (`:answer-approval` / `:answer-question`), exactly as
                       ;; the live event's `:answer` is for the live stream.
                       :pending-approval (:pending-approval snap)
                       :pending-question (:pending-question snap)
                       ;; THE CONVERSATION'S RUNNING TOTAL COMES WITH THE SNAPSHOT.
                       ;; It was DROPPED here, so every opened or resumed tab showed
                       ;; `0 tok` until its next turn finished — the tab forgot what
                       ;; the conversation had already spent, which is the one thing
                       ;; a "total for the entire conversation" must not do. The
                       ;; snapshot spells it kebab-case; `normalize-usage` reconciles
                       ;; that with what `usage-text` reads.
                       :usage (normalize-usage (:usage snap))
                       :transcript (if (:banner snap)
                                     [{:kind :snark :text (str (:banner snap))}]
                                     [])})
            (update :order (fnil conj []) id)
            (assoc :active id :opened? true)
            ;; THE WORKING SET follows the LOOK here too: opening or resuming a
            ;; session from the rail or a dialog pick lands on this branch (the
            ;; tab did not exist), so the set must be touched here as well as in
            ;; `:select-tab` — otherwise the session you just opened is not the
            ;; front of the shortlist you switch with.
            (assoc :working-set (touch-working-set (:working-set db) id)))]
          ;; THE WATCH MOVES WITH THE TAB (see `move-watch!`) — the same pair
          ;; `:select-tab` makes. This path used to watch and never unwatch.
          (move-watch! db was id)
          ;; A TAB WITH A CONVERSATION NEEDS IT PAINTED. The spine's events are a
          ;; LIVE stream with no replay, so a tab attached to an existing
          ;; conversation would otherwise open blank and read as "the conversation
          ;; was lost".
          ;;
          ;; THE GATE IS THE MESSAGE COUNT, AND ONLY THE MESSAGE COUNT. It used to
          ;; also require `:resumed?`, which the spine sets only when it loads a
          ;; session FROM DISK — so the one case that matters most was excluded:
          ;; re-attaching to a session that is still LIVE in the spine (a
          ;; reconnect after the transport dropped, the sessions dialog opening a
          ;; running session, `open` on a project whose session is awake). Those
          ;; reported `messages-count 3` and the gate still said no, because
          ;; `:resumed?` was nil. Measured: resume-parked → gate passes;
          ;; resume-live and open-live → gate fails, yet `history` returns the
          ;; messages in all three.
          ;;
          ;; `:resumed?` was a proxy for "this is not a brand-new session", and a
          ;; bad one: the count says that directly, and a brand-new session has
          ;; none. We are also already inside the "this tab does not exist yet"
          ;; branch, so there is nothing on screen to protect.
          ;; ONE EFFECT MAP, and `cond->` inside it: a second `:dispatch-n` key
          ;; would REPLACE the first (the same trap as above). The tree refresh
          ;; is always in it — the rail is drawn from the spine's own lists, so
          ;; opening a session is also the moment to re-read them.
          {:db db
           :dispatch-n (cond-> [[:title-sync] [:tree-refresh]]
                         (pos? (long (or (:messages-count snap) 0)))
                         (conj [:history-load id]))})))))

(rf/reg-event-db :dismiss-bootstrap
  "Leave the getting-started landing for the transcript. Sticky for the session,
  and it also stops `:open-ok` (another tab's snapshot) from bringing the page
  back."
  (fn [db _] (assoc db :bootstrap-needed? false :bootstrap-dismissed? true)))

(rf/reg-event-fx :show-bootstrap
  "Bring the getting-started landing back — the counterpart to `:dismiss-bootstrap`,
  asked for from the toolbar so the onboarding prose is not lost once you have
  typed anything.

  It sets BOTH keys, and that is the whole subtlety: `:bootstrap-dismissed?` is
  the latch that stops `:startup-ok`/`:open-ok` (another tab's snapshot) from
  re-showing the page, so raising `:bootstrap-needed?` alone would be undone by
  the next snapshot and read as a dead button."
  (fn [{:keys [db]} _]
    (if (:home-project db)
      {:db (assoc db :bootstrap-needed? true :bootstrap-dismissed? false)}
      ;; No startup answer yet ⇒ there is no landing to show (the page is
      ;; rendered per-project, from what `startup`/`open` reported). Say so
      ;; rather than flip a flag that draws nothing.
      {:dispatch [:status-line nil "[grog] no getting-started page this launch"]})))

(rf/reg-event-fx :select-tab
  (fn [{:keys [db]} [_ id opts]]
    ;; LOOKING AT A TAB ANSWERS IT. `nil` is not a tab (`:active` is temporarily
    ;; cleared on some paths), and a tab that is not open has nothing to answer.
    ;;
    ;; AND IT IS HOW THE SPINE LEARNS SOMEONE IS WATCHING. Auto-park uses this to
    ;; leave a long-idle tab alone; without it the spine cannot tell a tab you
    ;; have open from a session nobody has touched since yesterday, and it parks
    ;; the one you are reading. Both calls are fire-and-forget: a spine that is
    ;; down must not stop a tab switch.
    ;;
    ;; AN ASLEEP TAB IS NOT WATCHED. A restored tab has no session in the spine,
    ;; so there is nothing to protect from the reaper — and claiming to watch one
    ;; would be a lie about a connection that does not exist. The spine re-watches
    ;; a session when it revives it (`revive!`), which is the moment it becomes
    ;; real, so nothing is lost by staying quiet here.
    (let [prev (:active db)
          asleep? #(get-in db [:sessions % :asleep?])]
      ;; PERF TRACE: a switch OPENS a trace (see grog-web.perf). A switch to an
      ;; AWAKE tab is the render-only case; an ASLEEP tab also waits on the
      ;; spine's `resume`, so it is named apart.
      ;;
      ;; A TURN RUNNING IN EITHER TAB MAKES THE SAMPLE A DIFFERENT EXPERIMENT.
      ;; A streaming turn re-renders the transcript on every delta, so this
      ;; switch shares the main thread with the widget trying to keep up — and
      ;; a number taken then is not the cost of a quiet switch. `streaming?`
      ;; goes into the trace so the printed line says `STREAMING`, which is
      ;; what keeps a contaminated sample from being read as the plain price.
      ;; Both tabs count: the one being LEFT is still streaming into its own
      ;; transcript's state, and the one being ENTERED is the one that will
      ;; paint the turn.
      (perf/begin! (if (and id (asleep? id)) :switch/asleep :switch/awake)
                   (str (or prev "none") " -> " (or id "none"))
                   (boolean (or (get-in db [:sessions prev :running?])
                                (get-in db [:sessions id :running?]))))
      (perf/mark! "select-tab")
      ;; AN ASLEEP TAB HAS NOTHING TO PAINT YET. Claimed BEFORE the `:reopen`
      ;; dispatch below, because the empty transcript renders first and would
      ;; otherwise close the trace on a paint that is not the switch's end.
      (when (and id (asleep? id)) (perf/waiting-for! :resume))
      ;; ONE PAIR, shared with `:open-ok` (see `move-watch!`): that path used
      ;; to watch without ever unwatching, so every session it opened showed
      ;; "open" in the rail for good.
      (move-watch! db prev id)
      {:db (cond-> (assoc db :active id)
             ;; THE WORKING SET follows the LOOK: every switch to a real tab
             ;; (a rail click, a dialog pick, a cycle, a jump) lands here, so
             ;; the set is the last sessions you looked at, in that order.
             ;; `:keep-order?` is how a WALK of the set stays a walk: `:cycle`
             ;; and `:jump` pass it, so stepping through the ring does not
             ;; reorder it on every step (an LRU that re-fronts on every cycle
             ;; alternates between two sessions forever — Ctrl+Tab goes A, B,
             ;; A, B and never reaches C). A CLICK (the rail, a chip, a dialog)
             ;; still re-fronts: that is the look that means "I am working
             ;; here now".
             (and id (get-in db [:sessions id]) (not (:keep-order? opts)))
             (assoc :working-set (touch-working-set (:working-set db) id))
             (get-in db [:sessions id]) (assoc-in [:sessions id :your-turn?] false)
             ;; PICKING A TAB FROM THE TAB LIST IS A NAVIGATION, so the list gets
             ;; out of the way. Only when the list is what is open — a tab switch
             ;; from the strip must not close some unrelated dialog.
             (= :tabs (:dialog db)) (assoc :dialog nil))
       ;; TWO dispatches, in order: the title follows the tab (it must run AFTER
       ;; the `:active` change above, or it would name the tab you just left),
       ;; and POKING AN ASLEEP TAB WAKES IT.
       ;;
       ;; A restored tab is a VIEW of a record. Selecting one used to set
       ;; `:active` and leave `:asleep? true`, so the transcript stayed empty,
       ;; nothing was watched, and every send failed — the worst of both. A
       ;; restored tab is never loaded until something pokes it, which is what
       ;; keeps the cold restore free. THIS IS THE POKE: `:reopen` resumes it,
       ;; and `:open-ok` then clears `:asleep?` and paints the history.
       :dispatch-n (cond-> [[:title-sync]]
                     (and id (asleep? id)) (conj [:reopen id]))})))
(rf/reg-event-db :focus     (fn [db [_ f]] (assoc db :focused? f)))
(rf/reg-event-db :input     (fn [db [_ s]] (assoc-in db [:sessions (:active db) :input] s)))

;; --- attachments (images pasted, files picked/dropped) ---------------------
;;
;; Attachments ride to ECA as `contexts` on the prompt: a pasted image becomes
;; an ImageContext (inline base64 — no path needed), a picked/dropped file a
;; FileContext (a path the ECA server reads; a .png path counts as an image).
;; Nothing is uploaded anywhere — the bytes go only to the local ECA.

(defn- bytes->base64
  "Uint8Array → base64 in 32 KiB chunks. `String.fromCharCode.apply` over a
  whole multi-MB image would overflow the call stack."
  [^js u8]
  (let [n (.-length u8) chunk 0x8000]
    (loop [i 0 parts (js/Array.)]
      (if (< i n)
        (do (.push parts (js/String.fromCharCode.apply nil (.subarray u8 i (min n (+ i chunk)))))
            (recur (+ i chunk) parts))
        (js/btoa (.join parts ""))))))

(defn- attach-image-bytes!
  "Read a Blob's bytes and dispatch them as an image attachment (async)."
  [blob]
  (-> (.arrayBuffer blob)
      (.then (fn [buf]
               (rf/dispatch [:attach-image (str (.-type blob))
                             (bytes->base64 (js/Uint8Array. buf))])))
      (.catch (fn [_] nil))))

;; Attachments are PER SESSION: swapping projects must not carry a pasted image
;; or a picked file into the other project's composer.
(rf/reg-event-db :attach-image
  (fn [db [_ media-type base64]]
    (update-in db [:sessions (:active db) :attachments] (fnil conj [])
               {:kind :image :media_type (or media-type "image/png") :base64 base64})))

(rf/reg-event-db :attach-files
  (fn [db [_ paths]]
    (update-in db [:sessions (:active db) :attachments] (fnil into [])
               (map (fn [p] {:kind :file :path (str p)})) paths)))

(rf/reg-event-db :attach-remove
  (fn [db [_ i]]
    (update-in db [:sessions (:active db) :attachments]
               (fn [xs] (vec (keep-indexed (fn [j x] (when (not= j i) x)) (or xs [])))))))

(rf/reg-event-db :attach-clear
  (fn [db _] (assoc-in db [:sessions (:active db) :attachments] [])))

(rf/reg-event-fx :attach-pick
  (fn [_ _]
    (-> (.pickFiles js/window.grogAPI)
        (.then (fn [paths] (when (seq paths) (rf/dispatch [:attach-files (js->clj paths)]))))
        (.catch (fn [_] nil)))
    {}))

;; An assistant image: open it FULL SIZE externally (OS viewer / browser — the
;; in-app <img> is capped so it can't swallow the transcript) or save it to the
;; Downloads folder. Both take the image's own bytes from the event.
(rf/reg-event-fx :open-image
  (fn [_ [_ media-type base64]]
    (-> (.openImage js/window.grogAPI (or media-type "image/png") base64)
        (.catch (fn [e] (rf/dispatch [:status-line nil (str "[grog] open image failed: " (.-message e))]))))
    {}))

(rf/reg-event-fx :save-image
  (fn [_ [_ media-type base64]]
    (-> (.saveImage js/window.grogAPI (or media-type "image/png") base64)
        (.then (fn [p] (rf/dispatch [:status-line nil (str "[grog] saved image to " p)])))
        (.catch (fn [e] (rf/dispatch [:status-line nil (str "[grog] save image failed: " (.-message e))]))))
    {}))

;; --- assistant images: persisted INTO THE PROJECT ---------------------------
;;
;; An image arrives as base64 with no path. We write it into the SESSION'S
;; PROJECT (images/, via the spine's `save-image` RPC) so it becomes a durable
;; artifact that travels with the project — then show a SMALL inline thumbnail
;; and let a click open the full-size project file in the OS viewer.
;;
;; Persisting is idempotent, keyed by the image bytes, so re-rendering the
;; transcript never writes a second copy.

(defn- img-key
  "Stable key for one assistant image (media type + byte count + content hash)."
  [media-type base64]
  (str (or media-type "image/png") ":" (count (str base64)) ":" (hash (str base64))))

(rf/reg-event-db :image-saved
  (fn [db [_ sid k info]]
    (assoc-in db [:sessions sid :image-paths k] info)))

(rf/reg-event-fx :persist-image
  "Write the image into the project's images/ dir once. No-op when it is already
  there (idempotent by byte key)."
  (fn [{:keys [db]} [_ sid media-type base64]]
    (let [k (img-key media-type base64)]
      (if (or (nil? sid) (nil? base64) (get-in db [:sessions sid :image-paths k]))
        {}
        (do
          (-> (.call js/window.grogAPI "save-image"
                     (clj->js {:id sid :media-type (or media-type "image/png") :base64 base64}))
              (.then (fn [r] (when r (rf/dispatch [:image-saved sid k (js->clj r :keywordize-keys true)]))))
              (.catch (fn [_] nil)))
          {})))))

(rf/reg-event-fx :open-image-file
  "Open an assistant image FULL SIZE: the copy written into the project if it is
  there, otherwise persist it first and then open."
  (fn [{:keys [db]} [_ sid media-type base64]]
    (let [k (img-key media-type base64)
          saved (get-in db [:sessions sid :image-paths k])]
      (if-let [p (:path saved)]
        (-> (.openPath js/window.grogAPI p)
            (.catch (fn [e] (rf/dispatch [:status-line sid (str "[grog] open failed: " (.-message e))]))))
        (-> (.call js/window.grogAPI "save-image"
                   (clj->js {:id sid :media-type (or media-type "image/png") :base64 base64}))
            (.then (fn [r] (when r
                             (rf/dispatch [:image-saved sid k (js->clj r :keywordize-keys true)])
                             (rf/dispatch [:open-image-file sid media-type base64]))))
            (.catch (fn [e] (rf/dispatch [:status-line sid (str "[grog] image failed: " (.-message e))])))))
      {})))
(rf/reg-event-db :q-input   (fn [db [_ s]] (assoc db :q-input s)))
(rf/reg-event-db
 :connected
 (fn [db [_ on? path]]
   (cond-> (assoc db :connected? on? :socket-path (or path (:socket-path db)))
     ;; LOSING THE TRANSPORT MUST RE-ARM THE OPEN. `:opened?` is the latch that
     ;; says "this window has already attached what it needed"; it used to be set
     ;; and NEVER CLEARED, so after a spine restart the window reconnected to a
     ;; live transport and then never re-opened its tabs — a blank app with its
     ;; sessions still running on the other side. Clearing it on disconnect is
     ;; what makes `[:retry-open]` fire again when the spine comes back.
     (not on?) (assoc :opened? false))))
(rf/reg-event-db :retry-status (fn [db [_ r]] (assoc db :retry r)))

;; --- the spine control: this WINDOW's attachment ----------------------------
;;
;; NOT the spine's lifecycle. A window is a view; the spine is the agent that
;; owns sessions and turns, and it is a singleton. So the two things offered
;; here are: pull this window off it (the spine and its turns keep going), and
;; hook it back. Nothing here parks, stops, starts or kills a spine.
;;
;; `:detached?` is the whole distinction: `connected? false` cannot tell "the
;; user un-hooked this window" from "the spine went away", and the wrong wording
;; for the first is a banner telling the user to start a spine that is running.
(rf/reg-event-db
 :server-status
 (fn [db [_ p]]
   (assoc db
          :spine-info (select-keys p [:mode :path :attempts :nextRetryAt :retrying])
          :detached? (boolean (:detached p)))))

(rf/reg-event-fx
 :spine-detach
 "Un-hook THIS WINDOW from the spine. The spine keeps its sessions and its
 turns: this is a view closing its connection, not the spine stopping."
 (fn [_ _]
   (-> (.spineDetach js/window.grogAPI)
       (.then (fn [r] (rf/dispatch [:server-status (js->clj r :keywordize-keys true)])))
       (.catch (fn [e] (rf/dispatch [:status-line nil (str "[grog] detach failed: " (.-message e))]))))
   {}))

(rf/reg-event-fx
 :spine-reattach
 "Hook THIS WINDOW back to the spine (or, with none listening, the ladder spawns
 one — the same path a dropped transport takes). Reopens this window's tabs on
 the way the reconnect does, because a detached window was still holding them."
 (fn [_ _]
   (-> (.spineReattach js/window.grogAPI)
       (.then (fn [r] (rf/dispatch [:server-status (js->clj r :keywordize-keys true)])))
       (.catch (fn [e] (rf/dispatch [:status-line nil (str "[grog] reattach failed: " (.-message e))]))))
   {}))

;; --- voice (client-side STT: capture here, transcribe locally) --------------

(defonce ^:private voice-timer (atom nil))

(defn- focus-composer! []
  ;; let re-frame paint the new :input before focusing the textarea
  (js/setTimeout (fn [] (when-let [el (.getElementById js/document "grog-composer")]
                          (.focus el)))
                 0))

(defn- clear-voice-timer! []
  (when-let [t @voice-timer] (js/clearTimeout t))
  (reset! voice-timer nil))

(rf/reg-event-db :voice-status  (fn [db [_ s]] (assoc db :voice s)))
(rf/reg-event-db :recording     (fn [db [_ on?]] (assoc db :recording? (boolean on?))))
(rf/reg-event-db :transcribing  (fn [db [_ on?]] (assoc db :transcribing? (boolean on?))))

(rf/reg-event-db :insert-transcript
  (fn [db [_ text]]
    (let [cur (str (get-in db [:sessions (:active db) :input]))
          sep (if (and (seq cur) (not (str/ends-with? cur " "))) " " "")]
      (assoc-in db [:sessions (:active db) :input] (str cur sep text)))))

;; auto-stop: a forgotten recording shouldn't run forever
(rf/reg-event-fx :voice-auto-stop
  (fn [{:keys [db]} _]
    (if (:recording? db) {:dispatch [:toggle-voice]} {})))

(rf/reg-event-fx :toggle-voice
  (fn [{:keys [db]} _]
    (let [st (:voice db) enabled? (and st (:enabled st))]
      (cond
        ;; ignore clicks while a transcription is already in flight
        (:transcribing? db) {}

        ;; click #2 → stop, transcribe locally, insert into the prompt
        (:recording? db)
        (do
          (clear-voice-timer!)
          (rf/dispatch [:recording false])
          (rf/dispatch [:transcribing true])
          (-> (voice/stop!)
              (.then (fn [res]
                       (-> (.voiceTranscribe js/window.grogAPI (:wav res))
                           (.then (fn [r]
                                    (rf/dispatch [:transcribing false])
                                    (let [txt (str (:text (js->clj r :keywordize-keys true)))]
                                      (if (seq (str/trim txt))
                                        (do (rf/dispatch [:insert-transcript txt])
                                            (focus-composer!)
                                            (rf/dispatch [:status-line nil "[grog] voice: inserted transcript"]))
                                        (rf/dispatch [:status-line nil "[grog] voice: no transcript"])))))
                           (.catch (fn [e]
                                     (rf/dispatch [:transcribing false])
                                     (rf/dispatch [:status-line nil (str "[grog] voice failed: " (.-message e))]))))))
              (.catch (fn [e]
                        (rf/dispatch [:transcribing false])
                        (rf/dispatch [:status-line nil (str "[grog] voice capture failed: " (.-message e))]))))
          {})

        (not enabled?)
        {:dispatch [:status-line nil (str "[grog] voice off — "
                                          (or (:reason st) "set GROG_VOICE_COMMAND"))]}

        (not (voice/supported?))
        {:dispatch [:status-line nil "[grog] microphone unavailable in this window"]}

        ;; click #1 → start recording
        :else
        (do
          (-> (voice/start!)
              (.then (fn [_]
                       (rf/dispatch [:recording true])
                       (rf/dispatch [:status-line nil "[grog] recording… click the mic again to stop"])
                       (clear-voice-timer!)
                       (reset! voice-timer
                               (js/setTimeout #(rf/dispatch [:voice-auto-stop])
                                              (* 1000 (or (:maxSeconds st) 60))))))
              (.catch (fn [e]
                        (rf/dispatch [:status-line nil (str "[grog] mic error: " (.-message e))]))))
          {})))))

;; --- font size (font-zoom) -------------------------------------------------

(def ^:private min-font 11)
(def ^:private max-font 30)
(def ^:private default-font 16)

(defn- clamp-font [n] (-> (int n) (max min-font) (min max-font)))

(defn- apply-font! [n]
  (try (set! (.. js/document -documentElement -style -fontSize) (str n "px"))
       (catch :default _ nil))
  (try (.setItem (.-localStorage js/window) "grog-web.font-size" (str n))
       (catch :default _ nil)))

(rf/reg-event-fx :set-font-size
  (fn [{:keys [db]} [_ n]]
    (let [n (clamp-font n)]
      (apply-font! n)
      {:db (assoc db :font-size n)})))

(rf/reg-event-fx :bump-font
  (fn [{:keys [db]} [_ d]]
    {:dispatch [:set-font-size (+ (or (:font-size db) default-font) d)]}))



;; --- per-kind transcript styling --------------------------------------------
;; Every segment kind (user prompt, answer, thinking, tool output, status line,
;; startup snark) can carry its OWN font family, size and colour. Stored like the
;; font size: renderer-local (`localStorage`), because it is presentation, not
;; configuration — and applied as an inline override on top of the CSS classes,
;; so an unset field falls back to the stylesheet exactly as before.

(def ^:private seg-kinds [:user :answer :thinking :tool :line :snark :table])

(def ^:private seg-kind-labels
  {:user "prompt (your message)" :answer "answer" :thinking "thinking"
   :tool "tool output" :line "status line" :snark "startup snark"
   :table "listing / table"})

(defn- seg-style-css
  "The inline style map for `kind`, from the user's overrides. Absent fields are
  simply not emitted, so the CSS class keeps winning."
  [styles kind]
  (let [s (get styles kind)]
    (when (seq s)
      (cond-> {}
        (:font s)  (assoc :font-family (case (:font s)
                                         :mono "var(--grog-mono)"
                                         :serif "Georgia, 'Times New Roman', serif"
                                         nil))
        (:size s)  (assoc :font-size (str (:size s) "px"))
        (:color s) (assoc :color (:color s))))))

(defn- save-seg-styles! [styles]
  (try (.setItem (.-localStorage js/window) "grog-web.seg-styles"
                 (js/JSON.stringify (clj->js styles)))
       (catch :default _ nil)))

(rf/reg-event-fx :set-seg-style
  (fn [{:keys [db]} [_ kind field value]]
    (let [kind (keyword kind)
          field (keyword field)
          styles (if (or (nil? value) (= "" value))
                   (update-in (:seg-styles db) [kind] dissoc field)
                   (assoc-in (:seg-styles db) [kind field] value))
          ;; drop kinds that no longer override anything, so the stored map stays
          ;; a description of the DIFFERENCE from the defaults
          styles (into {} (remove (fn [[_ v]] (empty? v)) styles))]
      (save-seg-styles! styles)
      {:db (assoc db :seg-styles styles)})))

(rf/reg-event-fx :load-seg-styles
  (fn [{:keys [db]} [_ styles]]
    {:db (assoc db :seg-styles (or styles {}))}))

(rf/reg-event-fx :reset-seg-styles
  (fn [{:keys [db]} _]
    (save-seg-styles! {})
    {:db (assoc db :seg-styles {})}))

(rf/reg-event-fx :reset-seg-style
  (fn [{:keys [db]} [_ kind]]
    (let [styles (dissoc (:seg-styles db) (keyword kind))]
      (save-seg-styles! styles)
      {:db (assoc db :seg-styles styles)})))

(rf/reg-sub :seg-styles (fn [db _] (:seg-styles db)))

(rf/reg-event-fx :dialog-open
  (fn [{:keys [db]} [_ kind initial]]
    (cond-> {:db (assoc db :dialog kind :dialog-input (or initial ""))}
      ;; the project picker needs the live list from the server
      (= kind :projects) (assoc :dispatch-n [[:fetch-projects] [:sessions-load]])
      ;; Settings is appearance + voice ONLY. Model selection is NOT in here —
      ;; it is a dialog of its own (see `:models`), because cramming a transport
      ;; combo, a port box, a catalogue list and a raw model id into the same
      ;; panel as the font size is what made it unusable. Settings keeps a
      ;; read-only "current model" line and the button that opens the real one.
      (= kind :settings) (assoc :dispatch [:choices-load])
      ;; THE SESSIONS DIALOG is the "what am I running, and what is parked?"
      ;; surface: it loads the spine's live+parked list, not just the tabs I have
      ;; open. That is the point of parked sessions — they exist whether or not
      ;; a tab is holding them.
      ;; NB: `cond->` threads the map in as the FIRST argument, so this must be
      ;; a plain `assoc` — a `->` here silently becomes `(:dispatch m [...])`,
      ;; a vector-as-function lookup that does nothing at all (caught by the
      ;; renderer test: the dialog opened and never asked the spine for its list).
      (= kind :sessions) (assoc :db (assoc db :dialog :sessions :sessions-msg nil)
                                :dispatch [:sessions-load])
      ;; THE TAB LIST. Not a second Sessions dialog: that one is the SPINE's view
      ;; (everything live and parked, whether or not a tab holds it) and this one
      ;; is THIS WINDOW's ordered tab set. They answer different questions — "what
      ;; exists?" versus "what do I have open, in what order?" — and the overflow
      ;; control needs the second one. It reads state the renderer already holds,
      ;; so it opens instantly with no round trip.
      (= kind :tabs) (assoc :db (assoc db :dialog :tabs))
      ;; THE SPINE CONTROL — the WINDOW's attachment to the spine, nothing else.
      ;; It reads what server-status and the live session list already hold, so
      ;; it has nothing to fetch: it opens instantly, including while detached.
      (= kind :spine) (assoc :db (assoc db :dialog :spine))
      ;; THE MODELS DIALOG. Self-contained: it loads its own list (named choices
      ;; + baked-in templates) and the recents shortlist, and it starts with the
      ;; editor CLOSED — the list is the front door, because picking a model you
      ;; already set up is the common case. The per-endpoint browse cache is
      ;; dropped with the last dialog: a list fetched for another endpoint would
      ;; be shown as if it were this row's.
      (= kind :models)
      (assoc :db (assoc db :dialog :models
                           :choice-edit nil :choice-name "" :choice-url ""
                           :choice-model "" :choice-browse nil :choice-query ""
                           :choice-msg nil :choice-busy? false :choice-clone nil
                           :choice-catalogue {})
             :dispatch-n [[:choices-load] [:recents-fetch]]))))

;; --- project list (server `projects` method) -------------------------------

(rf/reg-event-db :projects-loaded
  (fn [db [_ xs]] (assoc db :projects (vec xs))))

(rf/reg-event-fx :fetch-projects
  (fn [_ _]
    (-> (.call js/window.grogAPI "projects" (clj->js {}))
        (.then (fn [xs] (rf/dispatch [:projects-loaded (js->clj xs :keywordize-keys true)])))
        (.catch (fn [e] (rf/dispatch [:status-line nil (str "[grog] projects failed: " (.-message e))]))))
    {}))
(rf/reg-event-db :dialog-input (fn [db [_ s]] (assoc db :dialog-input s)))
(rf/reg-event-db :dialog-close (fn [db _] (assoc db :dialog nil)))

;; --- deleting a project -----------------------------------------------------
;;
;; WHY THIS EXISTS. `/project rm <name>` could delete a project from the command
;; line, and the project picker — the surface a GUI user actually has — could
;; list, switch and create but not remove. So the one place a user chooses
;; between projects was the one place they could not get rid of one, and the
;; projects home only ever grew.
;;
;; DELETE IS THE ONLY DESTRUCTIVE ACTION HERE, so it is the only one that asks —
;; the same rule the Sessions dialog follows. It also says WHICH project it is
;; about to remove AND everything that goes with it (notes, saved conversations),
;; because "delete" on a row of near-identical names is exactly the click that
;; must not be a guess.
;;
;; The refusals (the active project, the getting-started project) are explained
;; in the row instead of the button being hidden: a control that is missing is a
;; question the user cannot ask, and the explanation is the answer they need.

(rf/reg-event-db :project-ask-delete
  (fn [db [_ nm]] (assoc db :project-confirm-delete (when nm (str nm)))))

(rf/reg-event-db :projects-msg
  (fn [db [_ m]] (assoc db :projects-msg (when (seq (str m)) (str m)))))

(rf/reg-event-fx :project-delete
  (fn [_ [_ nm confirmed?]]
    (if-not confirmed?
      {:db nil, :dispatch [:project-ask-delete nm]}
      (do
        (-> (.call js/window.grogAPI "delete-project"
                   (clj->js {:name nm :confirm? true}))
            (.then (fn [res]
                     (let [res (js->clj res :keywordize-keys true)]
                       (if (:deleted res)
                         (rf/dispatch [:project-destroyed nm])
                         (rf/dispatch [:projects-msg
                                       (str "[grog] delete refused: " (:error res))])))))
            (.catch (fn [e] (rf/dispatch [:projects-msg
                                          (str "[grog] delete failed: " (.-message e))]))))
        {:db nil}))))

(rf/reg-event-fx :pin-project
  "Pin or unpin a project — the one standing preference a rail row has.

  The write goes to the SPINE (`set-pinned`), not to this window's state or
  its localStorage: a pin is a property of the PROJECT, so every window that
  opens the rail must see the same one. The reply carries the new state, and
  the row is set from the REPLY rather than from what we asked for — a write
  that did not land must not paint a star the spine will not agree with on
  the next refresh.

  After a successful write the projects list is re-read, so the rail's
  sections are rebuilt from the spine's own answer (and not from a local
  optimistic patch that could disagree with it)."
  (fn [_ [_ nm pinned?]]
    (-> (.call js/window.grogAPI "set-pinned"
               (clj->js {:name nm :pinned (boolean pinned?)}))
        (.then (fn [res]
                 (let [res (js->clj res :keywordize-keys true)]
                   (if (:error res)
                     (rf/dispatch [:status-line nil (str "[grog] pin failed: " (:error res))])
                     (rf/dispatch [:fetch-projects])))))
        (.catch (fn [e]
                  (rf/dispatch [:status-line nil
                                (str "[grog] pin failed: " (.-message e))]))))
    {}))

(rf/reg-event-fx :project-destroyed
  "A project is gone: drop its row, and any TAB that was holding a session in it.

  The spine kills those sessions with the directory (their records went with it),
  so keeping the tabs would leave conversations open on a project that no longer
  exists — the tab is a view of something that is gone, not a place to be told
  about it."
  (fn [{:keys [db]} [_ nm]]
    (let [nm (str nm)
          gone (vec (for [id (:order db)
                          :let [p (get-in db [:sessions id :project])]
                          :when (= nm (str p))]
                      id))
          order (vec (remove (set gone) (:order db)))
          db' (-> db
                  (update :projects (fn [xs]
                                      (vec (remove #(= nm (str (if (map? %) (:name %) %)))
                                                   (or xs [])))))
                  (assoc :project-confirm-delete nil
                         :projects-msg (str "deleted project “" nm "”"
                                            (when (seq gone)
                                              (str " + " (count gone)
                                                   " closed conversation"
                                                   (when (not= 1 (count gone)) "s")))))
                  (assoc :order order)
                  (update :sessions #(apply dissoc % gone)))]
      {:db (cond-> db'
             ;; THE ACTIVE TAB WENT WITH THE PROJECT. Fall back to what is left,
             ;; and when nothing is left, ask the spine which project to open —
             ;; an empty window on a project that no longer exists is the one
             ;; state this fix must not create.
             (contains? (set gone) (:active db))
             (assoc :active (first order))
             (and (contains? (set gone) (:active db))
                  (empty? order)
                  (:home-project db))
             (assoc :home-project nil :opened? false))
       :dispatch [:fetch-projects]})))

;; --- sessions: what the SPINE knows, not just what I have open --------------
;;
;; The tab strip can only show sessions this window is holding. A parked session
;; has no tab — that is the entire point of parking it — so the list has to come
;; from the spine, which merges the live sessions with the records on disk and
;; derives each one's state (`running` / `needs-input` / `parked` /
;; `interrupted`). An `interrupted` row is the one a user cannot get from
;; anywhere else: a turn was in flight when that process died.

(rf/reg-event-db :sessions-loaded
  (fn [db [_ xs]]
    (assoc db :session-list (vec xs) :sessions-msg nil)))

(rf/reg-event-db :sessions-msg
  (fn [db [_ m]] (assoc db :sessions-msg (when (seq (str m)) (str m)))))

(rf/reg-event-fx :sessions-load
  (fn [_ _]
    (-> (.call js/window.grogAPI "sessions" (clj->js {}))
        (.then (fn [xs] (rf/dispatch [:sessions-loaded (js->clj xs :keywordize-keys true)])))
        (.catch (fn [e] (rf/dispatch [:sessions-msg (str "[grog] sessions failed: " (.-message e))]))))
    {}))

;; OPEN/RESUME a row, and the RPC follows the BUTTON, not the row's liveness.
;;
;; A `background` row is a LIVE session nobody is looking at, and this used to
;; send `resume` for it — the load path — because the button was chosen by
;; `:live?` on the row while this chose by whether THIS WINDOW holds a tab.
;; The two disagreed exactly where it matters: a live session with no tab here
;; is resumed, `resume` answers `:reused?` (it is not loaded from disk), and
;; what came back was a session the client treated as newly opened. `open` is
;; the call that means "attach me to this project's session, awake or asleep" —
;; it answers with the same snapshot either way (`session-reply` in the spine),
;; and it is the call the picker's own row makes.
;;
;; `:open` takes a PROJECT (`open` in the spine is by project, not by id), so
;; a row that has no project falls back to the id path.
(rf/reg-event-fx :session-attach
  (fn [{:keys [db]} [_ id project live?]]
    (if (contains? (:sessions db) id)
      ;; already a tab: this is a switch, not a load
      {:db db, :dispatch [:dialog-close]}
      (do
        ;; A LIVE ROW IS ATTACHED BY PROJECT, a parked one RESUMED by id.
        ;; `open` finds the live session or wakes the project's newest
        ;; conversation and answers with `messages-count` either way, so the tab
        ;; is painted; `resume` means "load THAT record", which is what a
        ;; parked row is. A row with no project (an older spine, or a caller
        ;; that only knows the id) still resumes by id — that path needs
        ;; nothing else.
        (-> (if (and live? (seq (str project)))
              (.call js/window.grogAPI "open" (clj->js {:project (str project)}))
              (.call js/window.grogAPI "resume" (clj->js {:id id})))
            (.then (fn [snap] (rf/dispatch [:open-ok (js->clj snap :keywordize-keys true)])))
            (.catch (fn [e] (rf/dispatch [:sessions-msg (str "[grog] could not open that session: " (.-message e))]))))
        {:db db}))))

;; DESTROY is the only non-recoverable action in this dialog, so it is the only
;; one that asks. A park is undoable by resuming; a destroy is not.
(rf/reg-event-fx :session-destroy
  (fn [_ [_ id confirmed?]]
    (if-not confirmed?
      {:db nil, :dispatch [:session-ask-destroy id]}
      (do
        (-> (.call js/window.grogAPI "destroy" (clj->js {:id id}))
            (.then (fn [_]
                     (rf/dispatch [:session-destroyed id])
                     (rf/dispatch [:sessions-load])))
            (.catch (fn [e] (rf/dispatch [:sessions-msg (str "[grog] destroy failed: " (.-message e))]))))
        {:db nil}))))

(rf/reg-event-db :session-ask-destroy
  (fn [db [_ id]] (assoc db :session-confirm-destroy id)))

;; WHICH ROWS ARE OPEN. A session list row is a GLANCE, and a glance that is
;; ellipsised is not a glance — "too much truncation of the text, impossible to
;; see what's going on". So the row WRAPS instead of truncating, and clicking it
;; opens it into the full exchange plus the metadata that only matters when you
;; are looking for a specific session (endpoint, age, turns, where it ran).
(rf/reg-event-db :session-expand-toggle
  (fn [db [_ id]]
    (update db :session-expanded
            (fn [s] (let [s (or s #{})]
                      (if (contains? s id) (disj s id) (conj s id)))))))

(rf/reg-event-db :session-expand-all
  (fn [db [_ ids]]
    (assoc db :session-expanded (set (or ids [])))))

;; `:session-destroyed` — drop the departed session's tab, if this window held
;; one. It also leaves the WORKING SET: a destroyed session has no row to switch
;; to, and a chip for it would be a key that cannot do anything (a comment, not
;; a docstring — see `:load-working-set`).
(rf/reg-event-db :session-destroyed
  (fn [db [_ id]]
    (let [order (vec (remove #{id} (:order db)))]
      (cond-> (-> db
                  (assoc :order order)
                  (update :sessions dissoc id)
                  (update :working-set (fn [ws] (vec (remove #{id} (or ws [])))))
                  (assoc :session-confirm-destroy nil))
        (= id (:active db)) (assoc :active (first order))))))

;; PARK = "put it down without losing it". Refused by the spine while a turn runs
;; or a question is pending, and the refusal is shown rather than swallowed —
;; silently doing nothing would read as a dead button.
(rf/reg-event-fx :session-park
  (fn [{:keys [db]} [_ id]]
    (-> (.call js/window.grogAPI "park" (clj->js {:id id}))
        (.then (fn [r]
                 (let [m (js->clj r :keywordize-keys true)]
                   (if (:ok m)
                     (rf/dispatch [:session-parked id])
                     (rf/dispatch [:sessions-msg (or (:error m) "could not park that session")])))))
        (.catch (fn [e] (rf/dispatch [:sessions-msg (str "[grog] park failed: " (.-message e))]))))
    {:db db}))

(rf/reg-event-fx :session-parked
  "A session was parked: drop this window's tab for it, and re-read the spine's
  session list — the tree is drawn from that list, so the row still has to be
  there (now parked) rather than disappearing until the next refresh."
  (fn [{:keys [db]} [_ id]]
    ;; a parked session cannot be watched: tell the spine, or auto-park will keep
    ;; giving its grace to a session that no longer exists in this window
    (-> (.call js/window.grogAPI "unwatch" (clj->js {:id id})) (.catch (fn [_] nil)))
    (let [order (vec (remove #{id} (:order db)))]
      ;; PARKED IS PUT DOWN: it leaves the WORKING SET too, for the same reason
      ;; it leaves the tab set — the chips are the sessions you are LOOKING at,
      ;; and a session you just put down is not one you are looking at.
      {:db (cond-> (-> db (assoc :order order) (update :sessions dissoc id)
                       (update :working-set (fn [ws] (vec (remove #{id} (or ws []))))))
             (= id (:active db)) (assoc :active (first order)))
       ;; the spine's list still has the row — NOW PARKED — and that list is what
       ;; the tree draws, so re-read it rather than let the row vanish.
       :dispatch [:sessions-load]})))

;; --- the PROJECTS TREE: a slack-like left rail -------------------------------
;;
;; A two-level tree, not a strip of tabs: the project is the row, and the
;; sessions it holds hang under it. That is the SPINE's own shape — a project has
;; several sessions (a parked one from last week, a live one now), so a flat tab
;; strip could only ever show the one this window happens to hold, and every
;; session with no tab was reachable only through a dialog.
(rf/reg-event-db
 :tree-collapse-toggle
 (fn [db [_ project]]
   (update db :tree-flipped
           (fn [s] (let [s (or s #{})]
                     (if (contains? s project) (disj s project) (conj s project)))))))

;; THE CONTEXT MENU IS UI STATE: where it is on screen, which session it is for,
;; and whether its one destructive item is waiting for a second press. Nothing
;; here is a session's own state.
(rf/reg-event-db
 :ctx-menu-open
 "`live?` rides along because the menu's `open` has to pick ATTACH (`open` by
 project) or RESUME (by id), the same choice the session row makes — a parked
 session resumed by a bare `select-tab` would set `:active` to an id with no
 session behind it.

 `:kind` is WHICH MENU: `:session` (the default — a session row's actions) or
 `:project` (a project row's: open, pin, DELETE THE PROJECT). It was one menu
 for both rows and the PROJECT row opened the SESSION menu on its first session
 — so 'delete…' on a PROJECT deleted a conversation, and the project was never
 actually deleted from the rail at all (the report). A project with no sessions
 could not be right-clicked either (the old handler returned early)."
 (fn [db [_ {:keys [x y id project live? kind pinned?]}]]
   (assoc db :ctx-menu {:x x :y y :id id :project project
                        :kind (or kind :session)
                        :pinned? (boolean pinned?)
                        :live? (boolean live?) :confirm? false})))

(rf/reg-event-db :ctx-menu-close (fn [db _] (assoc db :ctx-menu nil)))

(rf/reg-event-fx
 :tree-open-session
 "Clicking a session in the rail: SWITCH when this window already holds it,
 else LOAD it (`:session-attach`). A parked session has no tab — the whole
 point of parking — so `:select-tab` alone would set `:active` to an id with no
 session behind it."
 (fn [{:keys [db]} [_ id project live?]]
   (if (contains? (:sessions db) id)
     {:dispatch [:select-tab id]}
     {:dispatch [:session-attach id project live?]})))

(rf/reg-event-fx :tree-refresh
  "Re-read both lists the tree is drawn from: the project names, and the spine's
  own session list (live + parked). Two calls, one gesture."
  (fn [_ _]
    {:dispatch-n [[:fetch-projects] [:sessions-load]]}))

(rf/reg-event-db
 :ctx-menu-confirm
 "The second press of the one destructive item. `nil` backs out (the menu stays
 open, the question goes away): a delete must not be one slip of the mouse.
  `:close-all` has no destructive item, so it has no second press.

  `key` is what is being confirmed — a session's ID for `:session`, a project's
  NAME for `:project` — so the same second press works for the project menu
  (whose destructive item is the project, not a conversation)."
 (fn [db [_ key]]
   (let [m (:ctx-menu db)
         mine (if (= :project (:kind m)) (:project m) (:id m))]
     (cond-> db m (assoc-in [:ctx-menu :confirm?] (= mine key))))))

(rf/reg-sub :tree-flipped
  (fn [db _] (or (:tree-flipped db) #{})))
(rf/reg-sub :ctx-menu (fn [db _] (:ctx-menu db)))

;; The left rail's rows: one entry per project, its sessions newest first. A
;; project with a session in THIS window is open; every other project is
;; collapsed unless the user toggled it open. Row shape: {:project :sessions
;; :collapsed? :open? :kind} — `:open?` is the window holding a tab for it,
;; `:kind` the most urgent state any of its sessions is in.
;;
;; THE ROW ALSO CARRIES ITS SECTION (`:section`) AND ITS RECENCY (`:fresh`).
;; The rail is drawn in THREE parts, top to bottom:
;;
;;   1. `:pinned`   — the projects you keep in place. ALWAYS IN THAT SPOT,
;;                    whatever else happens, and ALPHABETICAL inside the
;;                    section: "always go in that spot" is the promise, so a
;;                    pinned project is never moved by recency, and there is
;;                    no second "last pinned at" timestamp to keep in sync.
;;   2. `:recent`   — the LRU SHORTLIST: the projects you are switching
;;                    between right now, most recently switched to first.
;;                    Its members come from the SPINE (`:recent` rank on each
;;                    row of `projects`), not from a clock.
;;   3. `:other`    — everything else, ALPHABETICAL. "Those not accounted
;;                    for in alpha order" is the whole rule: a project not on
;;                    the shortlist and not pinned lands here, by name.
;;
;; A project is in EXACTLY ONE section, in that order of precedence: a pinned
;; project is pinned (never recent too), and everything unpinned is recent or
;; other. The sections are a PARTITION, not overlapping filters, or a pinned
;; project would appear twice.
;;
;; A COMMENT, not a docstring: `reg-sub` takes `[id :<- … fn]` and has no
;; docstring slot (see `:choice-clone` for the failure that causes).
;;
;; THE SHORTLIST REPLACED A 14-DAY TIME WINDOW (`:updated-at`), and the
;; difference is what the section MEANS. A time window is ACTIVITY: a project
;; you worked in for an hour and had not switched to since stayed in "recent"
;; for two weeks, and a project you switched to and glanced at without
;; running a turn was not in it at all. The shortlist is SWITCHING: it moves
;; when you switch, is eight long, and is the same LRU idea the models
;; `:recents` list uses.

(defn- project-recent-rank
  "The shortlist position of `nm`, or nil when it is not on it.

  The SPINE owns the list (`grog.projects/recent-projects`, fed from
  `write-last-used!` — the one hook every switch ends in) and reports each
  project's rank on the `projects` answer. This does NOT fall back to a
  timestamp: the old `:updated-at` window is gone on purpose, because it
  answered a different question (what did I work in?) than the one the
  section asks (what am I switching between?). A project the spine has not
  ranked is simply not on the shortlist yet."
  [p]
  (when (map? p)
    (let [r (:recent p)]
      (when (integer? r) (long r)))))

(rf/reg-sub
 :projects-tree
 :<- [:session-list]
 :<- [:projects]
 :<- [:sessions]
 :<- [:order]
 :<- [:tree-flipped]
 (fn [[session-list projects sessions order flipped] _]
   (let [cur (filter #(= "needs-input" (str (:state %))) session-list)
         run (filter #(= "running" (str (:state %))) session-list)
         live (filter :live? session-list)
         rows
         (vec
          (keep
           (fn [p]
             (let [nm (str (if (map? p) (:name p) p))
                   rows (->> session-list
                             (filter #(= nm (str (:project %))))
                             (sort-by #(- (long (or (:updated-at %) 0))))
                             vec)
                   ;; a project with nothing in it is not a row in the rail: it
                   ;; is a directory, and slack shows you what you have, not a
                   ;; list of everything you made
                   open? (boolean (some #(= nm (get-in sessions [% :project])) order))]
               (when (or (seq rows) open?)
                 (let [has-live? (boolean (some #(= nm (str (:project %))) live))
                       has-ask? (boolean (some #(= nm (str (:project %))) cur))
                       has-run? (boolean (some #(= nm (str (:project %))) run))
                       pinned? (true? (if (map? p) (:pinned p) nil))
                       ;; THE SHORTLIST RANK comes from the spine, and it is
                       ;; the whole test for the Recent section: a project is
                       ;; recent because you SWITCHED to it lately, not because
                       ;; something happened in it. A pinned project is never
                       ;; also recent — the sections are a partition.
                       rank (project-recent-rank p)
                       recent? (and (not pinned?) (some? rank))]
                   {:project nm
                    :sessions rows
                    :open? open?
                    :pinned? pinned?
                    :recent-rank rank
                    :section (cond pinned? :pinned
                                   recent? :recent
                                   :else :other)
                    ;; DEFAULT: expanded when this window holds a session in the
                    ;; project, collapsed otherwise. Toggling flips it.
                    :collapsed? (if open?
                                  (contains? flipped nm)
                                  (not (contains? flipped nm)))
                    :kind (cond has-ask? :asking has-run? :running has-live? :live
                                (seq rows) :parked :else nil)}))))
           projects))]
     ;; SORTED BEFORE IT IS DRAWN, so every consumer of the rail sees the same
     ;; order: NAME inside `:pinned` (at the top, always in that spot),
     ;; recency inside `:recent` (newest first), and NAME inside `:other`.
     ;; `sort-by` with a vector key is lexicographic: the section index first,
     ;; so it is a stable three-part partition rather than three sorts glued
     ;; together.
     (vec
      (sort-by (fn [r]
                 (let [nm (str/lower-case (:project r))]
                   (case (:section r)
                     ;; PINNED: at the top, alphabetically. "these projects
                     ;; always go in that spot" is the promise — a pinned
                     ;; project is never moved by recency, and is always in
                     ;; the Pinned section.
                     :pinned [0 0 nm]
                     ;; RECENT: the LRU shortlist order — most recently
                     ;; SWITCHED to first, which is the spine's own rank (0
                     ;; is the top). Not a timestamp and not a name.
                     :recent [1 (long (or (:recent-rank r) 0)) nm]
                     ;; OTHER: the ones accounted for by neither rule, in
                     ;; ALPHABETICAL order — which is what "not accounted
                     ;; for in alpha order" asks for.
                     [2 0 nm])))
               rows)))))

;; =============================================================================
;; THE MODELS DIALOG — one self-contained selection layer
;; =============================================================================
;;
;; A model, as the user knows it, is a NAME: `workstation` means "that qwen on
;; port 8081". Everything here exists to make NAME the unit of every operation —
;; pick one, add one, edit one, remove one, each one click from the list — and to
;; keep the three fields a name stands for (`name`, `url`, `model`) in ONE form
;; that is written in ONE call.
;;
;; What this replaces, and why: the panel used to spread one decision across a
;; provider combo, a separate port box, a raw model-id box and a catalogue list —
;; four controls that only make sense together, with three separate RPCs to land
;; one change. That shape produced the reported bugs one after another (the port
;; that would not stick, the bogus model, the recents row that switched the id but
;; not the endpoint), and each fix added another field to keep in sync. There is
;; no separate port field here: the URL is a text field the user owns, port
;; included, so there is nothing left to desync.
;;
;; The spine owns the state (`choices` / `save-choice` / `remove-choice`); this
;; side holds only what is on screen. A validation failure comes back as an error
;; whose MESSAGE is the sentence to show, and it is shown IN THE FORM
;; (`:choice-msg`), not only in the status line — a user who mistyped a URL needs
;; the reason beside the field they mistyped.

(defn- choices-load-failure [e what]
  (rf/dispatch [:status-line nil (str "[grog] " what " failed: " (.-message e))]))

(rf/reg-event-fx :choices-load
  "Read the named models + the baked-in templates. Cheap and network-free on the
  spine (it answers from the config), so this runs every time the dialog opens
  and after every write — the list the user sees is always the file."
  (fn [_ _]
    (-> (.call js/window.grogAPI "choices" (clj->js {}))
        (.then (fn [m] (rf/dispatch [:choices-loaded m])))
        (.catch (fn [e] (choices-load-failure e "choices"))))
    {}))

(rf/reg-event-db :choices-loaded
  (fn [db [_ m]]
    (let [m (js->clj m :keywordize-keys true)]
      (-> db
          (assoc :choices (vec (:choices m)))
          ;; the baked-in endpoints, kept for the "start from one" picker
          (assoc :templates (vec (:templates m)))
          ;; the LIVE transport (what a session actually runs) rides along, so
          ;; the dialog can mark the row that is in force without a second call
          (assoc :model-info (or (:current m) (:model-info db)))
          (assoc :model-sources (or (seq (get-in m [:current :sources]))
                                    (:model-sources db)))))))

;; --- the editor form --------------------------------------------------------
;;
;; One form, three fields, opened from a row (edit) or from a baked-in template
;; (add). The drafts are the user's text: nothing a refresh returns may overwrite
;; them while the form is open.

(defn- choice-row
  "The stored choice with this name, or nil (case-insensitive — the spine folds
  every name to lower case)."
  [db name]
  (let [n (some-> name str str/trim str/lower-case not-empty)]
    (when n (first (filter #(= n (:name %)) (:choices db))))))

(rf/reg-event-fx :choice-edit
  "Open the form on an existing row: its name (shown, and used as the key), its
  url and its model id, and start browsing ITS endpoint — not the configured
  transport's. Opening a row and seeing some other server's model list is how a
  user ends up saving a model id that endpoint has never heard of."
  (fn [{:keys [db]} [_ name]]
    (let [c (choice-row db name)]
      {:db (assoc db :choice-edit (:name c)
                     :choice-name (str (:name c))
                     :choice-url (str (or (:url c) ""))
                     :choice-model (str (or (:model c) ""))
                     :choice-query "" :choice-msg nil :choice-busy? false
                     :choice-browse (some-> (:url c) str str/trim (str/replace #"/+$" "") not-empty))
       :dispatch (when-let [u (:url c)] [:choice-catalogue-fetch u nil])})))

(rf/reg-event-fx :choice-new
  "Open a blank form, optionally PRE-FILLED from a baked-in endpoint
  (`{:template {:id \"strata\" :url \"…\" :sample \"…\"}}`). The template is a
  starting point the user then edits — the baked-in list is a template, not a
  cage."
  (fn [{:keys [db]} [_ {:keys [template]}]]
    (let [t (or template {})
          url (str (or (:url t) ""))]
      {:db (assoc db :choice-edit "new"
                     :choice-name (str (or (:id t) ""))
                     ;; the sample is a SUGGESTION, so it lands in a field the
                     ;; user can clear — not in a locked value
                     :choice-url url
                     :choice-model (str (or (:sample t) ""))
                     :choice-query "" :choice-msg nil :choice-busy? false
                     :choice-browse (some-> url str/trim (str/replace #"/+$" "") not-empty))
       :dispatch (when (seq url) [:choice-catalogue-fetch url nil])})))

(rf/reg-event-db :choice-cancel
  (fn [db _]
    (-> db (assoc :choice-edit nil :choice-msg nil :choice-busy? false
                  :choice-query "" :choice-browse nil :choice-clone nil))))

(rf/reg-event-db :choice-field
  "One field of the form. `k` is :name / :url / :model."
  (fn [db [_ k v]]
    (assoc db (case k :name :choice-name :url :choice-url :model :choice-model)
              (str (or v "")))))

(rf/reg-event-db :choice-msg
  (fn [db [_ m]] (assoc db :choice-msg (some-> m str not-empty))))

(rf/reg-event-fx :choice-save
  "Save the form. ONE call, THREE fields — name, URL (port included, because it
  is part of the URL the user typed) and model id — plus the row this edit
  STARTED as, when it is an edit and the name changed.

  `:renamed-from` is what makes a rename an EDIT rather than a second row: the
  spine retires the old name in the same write (see `models/save-choice!`). Without
  it, editing `workstation` to `desk` left BOTH rows in grog.edn with the same url
  and model id, so the list showed a duplicate, `/model workstation` still picked
  the row the user had just renamed away from, and the status line kept the old
  name — which is only some of the \"it doesn't use the new name\" report: the spine
  also REPUBLISHES it to the live tabs.

  On a validation failure the spine's message goes into `:choice-msg`, i.e. into
  the form itself; the list is NOT re-read, because the file did not change and
  re-reading would blow away the half-typed fields the user still needs to fix."
  (fn [{:keys [db]} _]
    (let [editing (:choice-edit db)
          new? (= "new" editing)
          nm (if new? (:choice-name db) (or (:choice-name db) editing))
          ;; the row this form was OPENED on — nil for a new row, and nil when
          ;; the name was not touched, which is the ordinary replace by name
          was (when-not new?
                (let [w (some-> db :choice-edit str str/trim str/lower-case not-empty)
                      n (some-> nm str str/trim str/lower-case not-empty)]
                  (when (and w n (not= w n)) w)))]
      (if (and new? (str/blank? (str nm)))
        ;; the message is shown in the form, not the status line: the field the
        ;; user has to fix is right there on screen
        {:db (assoc db :choice-msg "give it a NAME — that is what you pick a model with (/model <name>)")}
        (do
          (-> (.call js/window.grogAPI "save-choice"
                     (clj->js (cond-> {:name nm :url (:choice-url db) :model (:choice-model db)}
                                 was (assoc :renamed-from was))))
              (.then (fn [_]
                       ;; landed: the form closes, the list re-reads, and the
                       ;; status line says what happened
                       (rf/dispatch [:choice-cancel])
                       (rf/dispatch [:choices-load])
                       (rf/dispatch [:status-line nil
                                     (str "[grog] " (if was "renamed" "saved")
                                          " model " (str/lower-case (str nm))
                                          (when was (str " (was " was ")"))
                                          " — pick it with /model " (str/lower-case (str nm)))])))
              (.catch (fn [e] (rf/dispatch [:choice-msg (.-message e)]))))
          {:db (assoc db :choice-busy? true)})))))

(rf/reg-event-fx :choice-remove
  "Delete a named model. It is removed from the FILE (the spine also drops the
  legacy :profiles key it came from), so it cannot reappear on the next read —
  and the row that is currently IN FORCE stays in force: removing a name does not
  stop a session that is running it."
  (fn [{:keys [db]} [_ name]]
    (-> (.call js/window.grogAPI "remove-choice" (clj->js {:name name}))
        (.then (fn [_]
                 (rf/dispatch [:choices-load])
                 (rf/dispatch [:status-line nil (str "[grog] removed model " name)])))
        (.catch (fn [e] (choices-load-failure e (str "remove-choice " name)))))
    {:db (cond-> db
           (= name (:choice-edit db)) (assoc :choice-edit nil :choice-msg nil :choice-clone nil))}))

(defn- clone-of-name
  "The name a CLONE of `name` starts out as: `<name>-2`, normalized the SAME way the
  spine normalizes a name it will accept.

  The spine (`models/choice-name`) trims, lower-cases, folds inner whitespace to
  `-`, and requires `[a-z][a-z0-9._-]{0,63}`. So a suggestion that is going to be
  edited by hand has to be a string the spine would accept on the way in — otherwise
  the user clones, sees `work mac-2`, and the first thing they type is a fix for a
  problem the pre-fill caused. This does the normalization here so the field opens
  already valid.

  The `-2` suffix is deliberate: it is the smallest change that is NOT the parent's
  name (a clone over the parent's own name is a refusal, not an overwrite — see
  `models/clone-choice!`), and it reads as the second of the two the clone is for.
  It is a SUGGESTION, not a decision: the field is focused with the text selected so
  the user can retype it, and nothing is written until they press clone. If `-2` is
  taken the spine says so and the field stays open to fix.

  Returns a string; never nil. An empty name (a row that arrived with no name) gets
  the bare `clone-2` rather than a leading `-`, which the spine would reject."
  [name]
  (let [raw  (some-> name str str/trim)
        norm (when (and raw (not (str/blank? raw)))
               (-> raw str/lower-case (str/replace #"\s+" "-")))
        base (cond
               ;; no usable base: a plain `clone` rather than `-2`
               (nil? norm) "clone"
               ;; already ends in -N (another clone of the same thing): next number
               (re-find #"-[0-9]+$" norm) (str (str/replace norm #"-[0-9]+$" "") "-2")
               :else (str norm "-2"))]
    ;; the spine's own length cap: truncate rather than hand over something it will
    ;; refuse. The suffix survives — it is the part that makes the name not the parent's.
    (if (> (count base) 64)
      (str (subs base 0 62) "-2")
      base)))

(rf/reg-event-fx :choice-clone-start
  "CLONE a row under a new name — the row's `clone` button.

  A clone is INERT, and that is the point: the new name stands on the endpoint and
  the model id the parent already stands on, and NOTHING switches. The parent stays
  the model in force; the new name simply appears in the list with a `new` button
  rather than being started for the user. (Cloning is how one endpoint serves two
  names — a fast and a slow alias of the same server, say — without the user
  retyping a URL and silently landing on a different endpoint.)

  The name is ASKED FOR, not invented: the row's button opens the confirm strip
  with `<parent>-2` pre-filled, and `:choice-clone-confirm` is what writes. Inventing
  a name would put a row in grog.edn under a name the user never chose, and then
  has to go looking for to remove."
  (fn [{:keys [db]} [_ name]]
    {:db (assoc db :choice-clone {:name (str name) :as (clone-of-name name)}
                ;; a fresh strip clears the previous failure, so an old "already
                ;; exists" is not read as a verdict on THIS name
                :choice-msg nil)}))

(rf/reg-event-fx :choice-clone-confirm
  "Do the clone the strip was showing. `:as` is the new name the user settled on."
  (fn [{:keys [db]} [_ name as]]
    (let [as (str (or as ""))]
      (if (str/blank? as)
        ;; shown in the strip itself, not the status line: the field to fix is there
        {:db (assoc db :choice-msg "give the clone a NAME — that is what you pick it with (/model <name>)")}
        (do
          (-> (.call js/window.grogAPI "clone-choice" (clj->js {:name name :as as}))
              (.then (fn [_]
                       ;; landed: the strip closes, the list re-reads, and the status
                       ;; line says what happened WITHOUT implying it is running
                       (rf/dispatch [:choice-clone-cancel])
                       (rf/dispatch [:choices-load])
                       (rf/dispatch [:status-line nil
                                     (str "[grog] cloned " name " to " (str/lower-case as)
                                          " — same endpoint, same model id, not started")]))
              ;; a refusal (no such name / name taken / not a usable name) is the
              ;; spine's sentence, and it belongs beside the name field
              (.catch (fn [e] (rf/dispatch [:choice-msg (.-message e)]))))
          {:db (assoc db :choice-clone {:name name :as as} :choice-busy? true)}))))))

(rf/reg-event-db :choice-clone-cancel
  (fn [db _] (assoc db :choice-clone nil :choice-msg nil :choice-busy? false)))

(rf/reg-event-db :choice-clone-as
  "The user is still typing the new name. Nothing is written; the strip only shows
  what `clone` would do."
  (fn [db [_ as]]
    (update db :choice-clone assoc :as as)))

;; The pending clone (`{:name … :as …}`) or nil.
;;
;; NB: a COMMENT, not a docstring. re-frame's `reg-sub` takes `[id fn]` or
;; `[id :<- signals fn]` — it has no docstring slot. A string there is read as
;; the `op` of a sugar pair, fails the `:->`/`:=>` case in `sugar`, and
;; registers NO computation fn: the very first subscription deref throws
;; "Cannot read properties of null (reading 'cljs$c…IFn$_invoke$arity$2')" and
;; the whole Models dialog dies. (`reg-event-db`/`reg-event-fx` DO tolerate a
;; docstring — they take it as an interceptor and only log an error — which is
;; why every other handler here has one and this one did not show up sooner.)
(rf/reg-sub :choice-clone
  (fn [db _] (:choice-clone db)))
;; --- picking ---------------------------------------------------------------

(rf/reg-event-fx :choice-pick
  "PICK a named model — the button on the row, and the whole point of the dialog.

  The spine resolves the NAME to the `[url model]` pair it stands for
  (`pick-choice`), and the pair is then written through the SAME `set-model` call
  every other pick uses: one write path for the transport, the model and the
  session's pinned endpoint.

  THE PICK IS PER-SESSION (2026-11-10). It changes the tab named by `sid` and
  nothing else, and it takes effect on that tab's NEXT turn — the running session
  re-reads its pinned transport when the spine pushes the `model` event back.
  `force-default?` is the dialog's \"make default\" action: it is the only version
  that also writes grog.edn's `:llm :model`/`:llm :url`, i.e. what every future tab,
  every project and every parked session will start on.

  Before this, EVERY pick was machine-wide — so choosing a model in one tab moved
  all the others onto it. That is the crosstalk this split exists to end; the
  default is still changeable, it just has to be asked for."
  (fn [{:keys [db]} [_ sid name force-default?]]
    ;; the spine resolves the name, THEN the client writes the pair it stands for
    ;; through set-model. One write path, so the dialog, /model and the config do
    ;; the same thing.
    (-> (.call js/window.grogAPI "pick-choice" (clj->js {:name name}))
        (.then (fn [c]
                 (let [c (js->clj c :keywordize-keys true)]
                   (.call js/window.grogAPI "set-model"
                          (clj->js (cond-> {:id sid :model (:model c) :url (:url c)}
                                     force-default? (assoc :global true)))))))
        (.then (fn [_]
                 (rf/dispatch [:choices-load])
                 (rf/dispatch [:recents-fetch])
                 (when force-default?
                   (rf/dispatch [:choice-msg (str name " is now the default for new sessions")]))))
        ;; a name that cannot be picked (no model id yet) says why, in the dialog
        (.catch (fn [e]
                  (rf/dispatch [:choice-msg (.-message e)])
                  (rf/dispatch [:choices-load]))))
    {:db db}))

;; --- what an endpoint actually serves --------------------------------------

(rf/reg-event-fx :choice-catalogue-fetch
  "The model list for ONE endpoint url — the row being edited, which need not be
  the transport grog currently runs. Keyed by url on the spine (it caches per
  endpoint), answered from cache instantly, and a slow endpoint is fetched on a
  background thread and arrives as a `models` broadcast carrying that url."
  (fn [{:keys [db]} [_ url force]]
    (let [u (some-> url str str/trim (str/replace #"/+$" "") not-empty)]
      (if (nil? u)
        {}
        (do
          (-> (.call js/window.grogAPI "models" (clj->js (cond-> {:url u} force (assoc :force true))))
              (.then (fn [cat] (rf/dispatch [:choice-catalogue-loaded cat])))
              (.catch (fn [_] nil)))
          ;; the browse box follows the endpoint the form is pointed at, even
          ;; before the fetch lands — so it can say "loading…" for the RIGHT url
          {:db (assoc db :choice-browse u)
           :dispatch-n [(when (= u (:choice-browse db)) [:choice-catalogue-loaded
                                                        {:url u :models (get-in db [:choice-catalogue u])}])]})))))

(rf/reg-event-db :choice-catalogue-loaded
  "Fill the browse box of ONE endpoint. TWO shapes arrive here: the RPC response
  (a raw JS object) and the spine's `models` broadcast (already CLJS, converted in
  `:notify`). Accepting only one is how a list that WAS fetched never shows up —
  the box says 'ask this URL what it serves' forever, which reads as a dead
  button."
  (fn [db [_ m]]
    (let [m (cond (nil? m) {}
                  (map? m) m
                  :else (js->clj m :keywordize-keys true))
          u (some-> (:url m) str str/trim (str/replace #"/+$" "") not-empty)]
      (if (nil? u)
        db
        (assoc-in db [:choice-catalogue u]
                  ;; nil models = never fetched (keep whatever was there);
                  ;; a list = what that endpoint says it serves
                  (if-let [ms (:models m)] (vec ms) (get-in db [:choice-catalogue u])))))))

(rf/reg-event-db :choice-query
  (fn [db [_ q]] (assoc db :choice-query (or q ""))))

(rf/reg-event-db :template-query
  (fn [db [_ q]] (assoc db :template-query (or q ""))))

(rf/reg-event-fx :choice-probe
  "\"What is actually there\" for one row: does the endpoint answer, what does it
  serve, what window does it accept. Network, so it is a button the user presses,
  never part of a plain list read."
  (fn [{:keys [db]} [_ name]]
    (-> (.call js/window.grogAPI "choice-probe" (clj->js {:name name}))
        (.then (fn [r]
                 (rf/dispatch [:choice-probed (js->clj r :keywordize-keys true)])))
        (.catch (fn [e]
                  (rf/dispatch [:choice-msg (str "could not reach " name ": " (.-message e))]))))
    {:db db}))

(rf/reg-event-db :choice-probed
  "Merge one probed row into the list — the answer arrives from the spine both as
  this call's result (a JS object) and (for other clients) as a `choice`
  broadcast (already CLJS). Both shapes are accepted, for the reason given on
  `:choice-catalogue-loaded`."
  (fn [db [_ r]]
    (let [r (cond (nil? r) {}
                  (map? r) r
                  :else (js->clj r :keywordize-keys true))
          n (:name r)]
      (if (nil? n)
        db
        (update db :choices
                (fn [xs]
                  (mapv (fn [c] (if (= (:name c) n)
                                  (merge c (select-keys r [:reachable? :models :context-window :port :provider]))
                                  c))
                        xs)))))))

;; --- recents (the LRU shortlist) -------------------------------------------
;;
;; Recents is the shortlist for anything that is NOT a named choice — a model id
;; tried once, an endpoint nothing was saved for. Named choices are the durable
;; list; this is the scratch pad, and it is kept short on purpose.

(rf/reg-event-fx :recents-fetch
  (fn [_ _]
    (-> (.call js/window.grogAPI "recents" (clj->js {}))
        (.then (fn [xs] (rf/dispatch [:recents-loaded xs])))
        (.catch (fn [_] nil)))
    {}))

(rf/reg-event-db :recents-loaded
  (fn [db [_ xs]]
    (assoc db :recents (vec (js->clj (or xs []) :keywordize-keys true)))))

(rf/reg-event-fx :recents-forget
  (fn [_ [_ url model]]
    (-> (.call js/window.grogAPI "forget-recent" (clj->js {:url url :model model}))
        (.then (fn [_] (rf/dispatch [:recents-fetch])))
        (.catch (fn [e] (choices-load-failure e "forget-recent"))))
    {}))

;; --- picking a raw model id / a recent --------------------------------------
;;
;; A named choice is the front door, but a user must still be able to run a model
;; they never saved: a row from recents (which carries its OWN url, so it switches
;; the transport too) or an id typed into the dialog. Both go through `set-model`
;; — the same single write path. There is one model per machine, so the pick is
;; machine-wide.

(rf/reg-event-fx :pick-url-model
  (fn [{:keys [db]} [_ sid model url]]
    (let [m (some-> model str str/trim not-empty)]
      (if (nil? m)
        ;; an empty pick says so, in the dialog, rather than doing nothing
        {:db (assoc db :choice-msg "no model picked — click one from the list, or type an id")}
        (do
          (-> (.call js/window.grogAPI "set-model"
                     (clj->js (cond-> {:id sid :model m}
                                (seq (str (or url ""))) (assoc :url (str url)))))
              (.then (fn [_]
                       (rf/dispatch [:choices-load])
                       (rf/dispatch [:recents-fetch])))
              (.catch (fn [e] (choices-load-failure e "set-model"))))
          {:db db})))))

(rf/reg-event-db :session-revived
  "The spine woke a session that auto-park had unloaded, because the user just
  used it. Record it as a transcript line in THAT session (not whichever tab is
  active — the revive belongs to the tab it happened to), and clear any stale
  'parked' marking so the tab stops looking asleep.

  Deliberately NOT an error path: nothing failed, the conversation is intact,
  and the user does not have to do anything. The line exists so the transcript
  explains itself."
  (fn [db [_ m]]
    (let [sid (or (:sessionId m) (:session-id m))
          n (:messages-count m)]
      (if (or (nil? sid) (not (get-in db [:sessions sid])))
        ;; the tab is not open in this window (another client owns it): nothing
        ;; to paint, and inventing a tab for it would be a surprise.
        db
        (-> db
            (assoc-in [:sessions sid :parked?] false)
            (append-segment sid
                            {:kind :line
                             :text (str "⏸ this session was parked while idle — "
                                        "woke it back up"
                                        (when (number? n)
                                          (str " (" n " message" (when (not= 1 n) "s")
                                               " restored)")))}))))))

(rf/reg-event-db :status-line
  (fn [db [_ sid text]]
    (let [sid (or sid (:active db))]
      (cond-> db
        sid (update-in [:sessions sid :transcript]
                       (fnil conj []) {:kind :line :text (str text)})))))

(def ^:private model-output-types
  "ECA content types that mean the MODEL has started producing output — the
  moment a turn stops being 'waiting on the model' and becomes 'streaming'.
  `usage`/`progress`/`metadata`/lifecycle chatter do not count."
  #{"text" "thinking" "reasonText" "toolCalled" "toolCallRun" "image"})

(defn- set-running
  "Set a session's busy flag, keeping `:waiting?` and `:your-turn?` consistent
  with it: a NEW turn (false -> true) begins in the waiting state and answers any
  earlier question of whose turn it is (you cannot still owe the model a reply
  once it is off doing something for you), and any end of turn CLEARS that and
  then raises `:your-turn?` — the tab now wants a human.

  THIS is where `:your-turn?` is decided, and the `:running` event is its only
  writer (`status idle` used to end a turn too — ECA residue — and is ignored
  now, see `:ev`), so that the tab wanting a human is raised by exactly one
  thing: a turn really finishing."
  [db sid on?]
  (let [on? (boolean on?)
        was? (boolean (get-in db [:sessions sid :running?]))
        active? (= sid (:active db))
        pending? (or (get-in db [:sessions sid :pending-question])
                     (get-in db [:sessions sid :pending-approval]))]
    (cond-> (assoc-in db [:sessions sid :running?] on?)
      ;; A RESTORED TAB IS ASLEEP UNTIL IT IS USED, and starting a turn is the
      ;; use. Clearing the flag here (not in `:send`) covers every way a turn can
      ;; begin — a prompt, a steer, a queued prompt from another client — so the
      ;; tab cannot stay labelled "asleep" while it is visibly streaming.
      (and on? (not was?)) (-> (assoc-in [:sessions sid :asleep?] false)
                               (assoc-in [:sessions sid :waiting?] true)
                               (assoc-in [:sessions sid :your-turn?] false))
      (not on?)            (-> (assoc-in [:sessions sid :waiting?] false)
                               ;; a question/approval has its own (brown) indicator
                               ;; and is the model WAITING, not finished
                               (assoc-in [:sessions sid :your-turn?]
                                         (and (not active?) (not pending?)))))))

(rf/reg-event-db :ev
  (fn [db [_ wire]]
    (let [sid  (:sessionId wire)
          ev   (cond-> wire (string? (:type wire)) (update :type keyword))
          kind (:type ev)]
      (cond
        (= :content kind)
        (let [c (:content ev)
              usage? (= "usage" (:type c))
              ;; THE LIVE tok/s COUNTER. A reasoning chunk is counted the same as
              ;; an answer chunk: both are the model producing tokens, and on a
              ;; thinking model most of the wall-clock is spent there — a counter
              ;; that ignored it would read "0 tok/s" through the longest part of
              ;; the turn. Tool lifecycle and `usage` are not generation.
              gen-chars (when (contains? #{"text" "thinking" "reasonText"} (str (:type c)))
                          (count (str (:text c))))
              db2 (cond-> db
                    ;; NOT a transcript segment (see `line-of`): appending it would
                    ;; split a running answer or thinking block in two.
                    (not usage?) (append-segment sid (line-of c))
                    ;; output is flowing now, so it is no longer "waiting on the model"
                    (contains? model-output-types (str (:type c)))
                    (assoc-in [:sessions sid :waiting?] false))]
          ;; side effect, not db state: the counter lives in its own atom (it is
          ;; written 4× a second by its timer, and putting that in the re-frame db
          ;; would push a whole-db event through every subscriber at that rate).
          (when (and sid gen-chars (pos? (long gen-chars)))
            (tick-rate! sid gen-chars)
            (start-rate! sid))
          (if usage?
            (-> db2
                ;; Usage events are patches, not replacement snapshots: the
                ;; client publishes a context-only update before a request, and
                ;; a token/cost update later in the turn. Merge each normalised
                ;; patch into the session's existing usage so one kind of meter
                ;; cannot erase another.
                (update-in [:sessions sid :usage]
                           (fn [usage] (merge usage (normalize-usage c))))
                ;; a tick per update, so the status bar can flash (its span is
                ;; keyed on this — a changed key remounts it and replays the CSS)
                (update-in [:sessions sid :usage-tick] (fnil inc 0)))
            db2))
        (= :user kind)     (append-segment db sid {:kind :user :text (str (:text ev))})
        (= :line kind)     (append-segment db sid {:kind :line :text (str (:text ev))})
        (= :status kind)   ;; `:status` is ECA residue and says NOTHING about a
                           ;; turn: the old "idle means done" rule ended turns that
                           ;; never ran (a fresh session's snapshot carries the
                           ;; spine's `:status`). Kept for the status line only.
                           (assoc-in db [:sessions sid :status] (str (:value ev)))
        (= :running kind)  (do (when-not (:value ev) (stop-rate! sid))
                               (set-running db sid (boolean (:value ev))))
        (= :trust kind)    (assoc-in db [:sessions sid :trust] (boolean (:value ev)))
        (= :model kind)    (cond-> (assoc-in db [:sessions sid :model] (:value ev))
                             ;; the `model` event also carries WHERE it runs — the
                             ;; provider and label the status line shows, and the
                             ;; NAME the user gave that url+model pair when they
                             ;; gave one (the spine matches it, so the label can
                             ;; say `workstation` instead of a url nobody chose).
                             (contains? ev :label)
                             (assoc-in [:sessions sid :model-label] (:label ev))
                             (contains? ev :provider)
                             (assoc-in [:sessions sid :provider] (:provider ev))
                             (contains? ev :url)
                             (assoc-in [:sessions sid :url] (:url ev))
                             (contains? ev :choice)
                             (assoc-in [:sessions sid :model-choice] (:choice ev)))
        (= :vision kind)   (assoc-in db [:sessions sid :vision?] (:value ev))
        (= :clear kind)    (do (stop-rate! sid)
                               (assoc-in db [:sessions sid :transcript] []))
        (= :approval kind) (assoc-in db [:sessions sid :pending-approval] (dissoc ev :answer))
        (= :question kind)
        (let [q (dissoc ev :answer)
              opts (:options q)]
          ;; Echo the question INTO the transcript so it lands in the chat log
          ;; (not only in a transient popup). No focus/window change here — the
          ;; tab turns brown and `question-panel` offers the controls.
          (-> db
              (assoc-in [:sessions sid :pending-question] q)
              ;; a NEW ask is never pre-armed for a refusal
              (assoc :question-confirm-refuse nil)
              (update-in [:sessions sid :transcript] (fnil conj [])
                         {:kind :line
                          :text (str "❓ " (or (:prompt q) "the model is asking")
                                     (when (seq opts)
                                       (str "   [" (str/join " / " (map opt-label opts)) "]")))})))
        :else db))))

(rf/reg-event-db :running
  (fn [db [_ sid on?]] (set-running db sid on?)))

;; keyboard: CYCLE AND JUMP WALK THE WORKING SET, NOT THE TAB ORDER.
;;
;; This is the whole point of the shortlist: a handful of sessions bouncing for
;; an hour, one key to go to the next and one digit to jump straight there.
;; Walking the TAB order meant the gaps — every session you are not working on,
;; in the order you happened to open them — were steps in the cycle, so "next"
;; was a guess. The working set is the ones you actually looked at, newest
;; first, and that is the order a cycle should walk.
;;
;; It falls back to the tab order when the set is empty (nothing has been
;; looked at yet — a fresh window), so the keys are never dead.
;; `:working-set-goto` — a chip in the working set.
;;
;; IT GOES THROUGH `:tree-open-session`, NOT `:select-tab`, and that is the
;; whole point: a chip can be a session with NO tab in this window (the set
;; survives a close, and the spine knows every parked session). `:select-tab`
;; would set `:active` to an id with no tab behind it — an empty transcript
;; and every prompt failing. `:tree-open-session` switches when the tab is
;; here and LOADS it when it is not; both end in the one switch path.
(rf/reg-event-fx :working-set-goto
  (fn [_ [_ id project live?]]
    {:dispatch [:tree-open-session id project (boolean live?)]}))

;; `:jump` — Ctrl+1…9, the nth session of the WORKING SET. ONE SWITCH PATH:
;; it dispatches `:select-tab` rather than setting `:active` itself. A second
;; writer is how `:active` ends up changed without the watch / unwatch calls —
;; a session "looking at" but with the spine never told anyone is watching.
;;
;; `:keep-order?` — a JUMP is a WALK of the ring, not a re-front. An LRU that
;; re-fronts on every step alternates A, B, A, B forever and never reaches C,
;; which is the one thing the ring is for.
(rf/reg-event-fx :jump
  (fn [{:keys [db]} [_ n]]
    (let [ws (:working-set db)
          ids (if (seq ws) ws (:order db))]
      (if-let [id (nth ids (dec n) nil)]
        ;; :keep-order? — a JUMP is a walk of the ring, not a re-front
        {:dispatch [:select-tab id {:keep-order? true}]}
        {}))))

;; `:cycle` — Ctrl+Tab / Ctrl+Shift+Tab: step through the WORKING SET, wrapping.
;; ONE SWITCH PATH (`:select-tab`, like `:jump`). The set is the ring it walks
;; (not the tab order, whose gaps are sessions you are not working on), and it
;; falls back to the tab order while the set is empty.
(rf/reg-event-fx :cycle
  (fn [{:keys [db]} [_ dir]]
    (let [ws (:working-set db)
          ids (if (seq ws) ws (:order db))
          n (count ids) active (:active db)]
      (if (> n 1)
        (let [i (.indexOf (to-array (or ids [])) active)
              ;; the active session may not be in the set any more (the set was
              ;; capped). `indexOf` then gives -1, and stepping from -1 lands
              ;; on the FIRST (or last) rather than doing nothing.
              i (if (neg? i) (if (pos? dir) -1 n) i)]
          ;; :keep-order? — a WALK of the ring (see `:jump`)
          {:dispatch [:select-tab (nth ids (mod (+ i dir) n)) {:keep-order? true}]})
        {}))))

;; --- quit, as an effect ------------------------------------------------------
;;
;; ONE way out. The renderer asks the main process to close the WINDOW, and lets
;; the ordinary `window-all-closed` path run `shutdown()` — the single teardown
;; that knows the spine ownership rule (detach always; kill only a spine this
;; client spawned, or its MCP grandchildren would outlive it). A renderer-side
;; `app.quit()` or a private teardown would be a second exit, and the second one
;; is always the one that leaks or kills somebody else's spine.
;;
;; Absent is fine: `grogAPI.quit` exists in the real preload; a test harness or
;; an older preload may not have it, and asking to quit must never throw inside
;; an event handler (that would strand the user in a tab-less window with a
;; broken UI instead of a closed one).
(rf/reg-fx :quit-client
  (fn [_]
    (try
      (when-let [q (.-quit js/window.grogAPI)] (.call q js/window.grogAPI))
      (catch :default _ nil))))

;; --- the window title, as an effect -----------------------------------------
;;
;; The OS title is "grog - <the focused tab's name>", so the taskbar, alt-tab and
;; window switcher say which conversation you are looking at. Until now the static
;; `<title>grog</title>` in index.html was the only title anywhere, and it was
;; never replaced — so every window was "grog", and two windows were
;; indistinguishable.
;;
;; THE RENDERER DECIDES THE TEXT, in ONE place (`:title`), because it is the only
;; party that knows which tab is active. This effect only carries it.
;;
;; ABSENT IS FINE, for the same reason `:quit-client` tolerates it: an older
;; preload or a bare test harness has no `setTitle`, and a title that throws
;; inside an event handler would take the whole event's `:db` change with it.
(rf/reg-fx :title
  (fn [text]
    (try
      (when-let [f (.-setTitle js/window.grogAPI)] (.call f js/window.grogAPI (str text)))
      (catch :default _ nil))))

(defn- title-of
  "The window title for `db`: `grog 0.4.15 - <the focused tab's name>`, or just
  `grog 0.4.15` when no tab is selected.

  Read from the DB and nothing else, deliberately. A subscription would have to
  come from a mounted component (`rf/subscribe` OUTSIDE a reactive context is
  what the console fills with warnings about), and a title is not a rendering
  concern — so this reads the same maps the tab strip reads, in one place, and
  the events below are the one list of things that can change it.

  THE VERSION IS IN THE TITLE because the title bar is the OS chrome a user
  looks at when asking which build they are running. The splash shows it too,
  but the splash is gone the moment a tab is open. It comes from the spine's
  `startup` answer (`:version`, stamped into the jar by scripts/build_dist.clj)
  and is LEFT OUT when the spine carries no stamp: a source tree has no build
  number, and `grog nil` in a title bar is worse than no number at all.

  THE NAME IS NOT `:project`. The tab label and the title are the same idea (see
  `tab-view`), so a conversation gets a real name the moment `/rename` exists,
  and the title follows it for free. Today both fall back to the project.

  A TAB WITH NO NAME FALLS BACK TO `grog <version>`, never to `grog - `. A
  restored (`:asleep?`) tab has no `:project` in the db — the name is on the
  spine's `:session-list` row instead — so this prefers that, and only then
  gives up. A trailing dash is a title that looks like a bug, which is worse
  than the generic name it already had."
  [db]
  (let [id (:active db)
        sess (get-in db [:sessions id])
        nm (or (some-> (:name sess) str str/trim not-empty)
               (some-> (:project sess) str str/trim not-empty)
               (some->> (:session-list db)
                        (some #(when (= id (:id %)) %))
                        :project str str/trim not-empty))
        ver (some-> (:version db) str str/trim not-empty)
        ;; The spine's label already reads "grog 0.4.15" — the family name is
        ;; part of it, so this is the whole prefix and the name follows a space.
        app (str (or ver "grog") " ")]
    (if nm (str app "- " nm) (str/trim app))))

(rf/reg-event-fx :title-sync
  "Push the window title if it CHANGED. `:db` carries nothing, so this can be an
  `:fx` from any event without touching that event's state.

  Idempotent on purpose: it is dispatched from every path that can change the
  active tab, which means many of them are no-ops. Comparing against what was
  last sent keeps the redundant ones off the IPC channel — `setTitle` on every
  keystroke's status line would be a syscall per keystroke for a title that is
  already correct."
  (fn [{:keys [db]} _]
    (let [want (title-of db)]
      (if (= want (:title-sent db))
        {}
        {:db (assoc db :title-sent want)
         :fx [[:title want]]}))))

(rf/reg-event-fx :close-active
  "Close a tab. `id` defaults to the active one (Ctrl+W, and each tab's ✕).

  CLOSING THE LAST TAB EXITS THE APP. It used to answer `[grog] can't close the
  last tab`, which is an error message about a perfectly ordinary intention: a
  user who closes their last window expects the window to go away, exactly as it
  does in every other tabbed application. The old behaviour also had no exit at
  all — `Ctrl+W` on the last tab was the only way out that LOOKED like a close,
  so the app's answer to `I'm done` was to refuse and stay open. Refusing is not
  a safety property here, because nothing is lost: `close` is a DETACH on the
  spine and the conversation record stays on disk, which the exiting path also
  prints — the tabs are restored cold on next launch anyway.

  So: close the tab, then ask the client to quit. The quit is a real window
  close (`grogAPI.quit`), which runs the SAME teardown as clicking the titlebar
  ✕ — the one path that already knows the spine ownership rule (detach always,
  kill only a spine we spawned). Exiting through a second, private teardown would
  be a way to leak (or kill) the wrong process, so there is exactly one."
  (fn [{:keys [db]} [_ id]]
    (let [id (or id (:active db)) order (:order db)]
      (if-not (some #{id} order)
        ;; A tab that is not open has nothing to close. This is reachable via
        ;; `:session-park` (which may target an id the window does not hold) and
        ;; it must not answer with a status line about the LAST tab, which is
        ;; what the old single-branch version did for every miss.
        {}
        (do
          (-> (.call js/window.grogAPI "close" (clj->js {:id id}))
              (.catch (fn [_] nil)))
          ;; CLOSING A TAB IS NOT DELETING A CONVERSATION: `close` is a detach on
          ;; the spine and the record stays. Silent retention reads as "the
          ;; conversation is gone" until you find the sessions list, so say it.
          (rf/dispatch [:status-line
                        nil
                        "[grog] tab closed — the conversation is saved. Ctrl+Shift+S to reopen it, or ✕ there to delete it."])
          (let [new-order (vec (remove #{id} order))
                nxt (if (= id (:active db)) (first new-order) (:active db))]
            (-> (.call js/window.grogAPI "unwatch" (clj->js {:id id})) (.catch (fn [_] nil)))
            (when (and nxt (get-in db [:sessions nxt]))
              (-> (.call js/window.grogAPI "watch" (clj->js {:id nxt})) (.catch (fn [_] nil))))
            {:db (-> db
                     (assoc :order new-order)
                     (assoc :active nxt)
                     (update :sessions dissoc id)
                     ;; CLOSED IS PUT DOWN: it leaves the WORKING SET, the
                     ;; same way it leaves the tab set. The chips are the
                     ;; sessions you are looking at, and a tab you just closed
                     ;; is not one you are looking at — a chip for it would be
                     ;; a key that reopens something you just put down.
                     (update :working-set
                             (fn [ws] (vec (remove #{id} (or ws []))))))
             ;; THE LAST TAB IS THE WAY OUT. `:fx` so the db change above lands
             ;; first (the strip briefly paints empty, which is honest) and the
             ;; window then closes on the ordinary teardown.
             ;;
             ;; …AND THE TITLE IS RE-SYNCED FIRST, because closing the ACTIVE tab
             ;; makes another one active: a title still naming the tab you just
             ;; closed is the same bug the tab strip would have if it kept
             ;; painting the closed tab. A title left alone on the way out does
             ;; not matter — the window is going.
             :fx (if (empty? new-order)
                   [[:quit-client]]
                   [[:dispatch [:title-sync]]])}))))))

(rf/reg-event-fx :key-escape
  (fn [{:keys [db]} _]
    (let [sid (:active db) sess (sess-of db sid)]
      (cond
        ;; Escape in the Models dialog steps OUT one level: the editor closes
        ;; first, the dialog second. A user who hits Escape expecting to back out
        ;; of a form must not lose the list they came from.
        (and (= :models (:dialog db)) (:choice-edit db))
        {:db (-> db (assoc :choice-edit nil :choice-msg nil))}

        (:dialog db)            {:db (assoc db :dialog nil)}
        ;; ESCAPE NEITHER ANSWERS A QUESTION NOR REJECTS A TOOL CALL.
        ;;
        ;; Escape used to REFUSE both, which made "no" the default of a
        ;; keystroke people press to make things go away. That is fine for a
        ;; panel you want gone; it is wrong for the one panel that MUST NOT go
        ;; away on a reflex, because a refusal is a DECISION about the turn —
        ;; the model is told the user cancelled or that the tool call was
        ;; refused, and what it does next changes. So both now need their own
        ;; deliberate press ("Refuse…" / "Reject…" and then a second press),
        ;; and Escape is a no-op while either is pending.
        ;;
        ;; So Escape LOOPS HERE: it does not close the dialog, it does not
        ;; drop the ask, and it does not leave the transcript. The only things
        ;; that end an ask are the explicit buttons, or a timeout in the spine
        ;; (`answer-timeout-ms`, and the approval's own). An Escape that
        ;; silently cancelled a 40-minute turn would be a keystroke costing the
        ;; user the answer, and nothing on screen would have said so.
        (and (:focused? db)
             (or (:pending-approval sess) (:pending-question sess)))
        {:db db}
        :else {}))))

;; server notification router
(rf/reg-event-fx :notify
  (fn [_ [_ msg]]
    (case (:method msg)
      "event"         {:dispatch [:ev (:params msg)]}
      "question"      {:dispatch [:ev (assoc (:params msg) :type "question")]}
      "server-status" {:dispatch-n [[:connected (:connected (:params msg)) (:path (:params msg))]
                                    [:server-status (:params msg)]
                                    [:retry-status (select-keys (:params msg) [:attempts :nextRetryAt :retrying])]
                                    [:retry-open]]}
      "server-down"   {:dispatch [:status-line nil (:text (:params msg))]}
      ;; A SESSION THAT WAS AUTO-PARKED AND HAS JUST BEEN WOKEN. The revive is
      ;; automatic (the user's next keystroke works), so this is not an error —
      ;; but a conversation that was unloaded and reloaded is worth one line, or
      ;; the transcript has a gap nobody can explain.
      "revived"       {:dispatch [:session-revived (:params msg)]}
      ;; A WIRE PROTOCOL REFUSAL from Electron main, which detected it either
      ;; from the spine's -32002 or from a response stamped with another number.
      ;; It is a HARD STOP, not a status line: see `wire-refused-dialog`.
      "wire-refused"  {:dispatch [:wire-refused (:params msg)]}
      ;; a per-endpoint model list landed from the spine's background fetch. It
      ;; carries the URL it belongs to, so it can only fill the browse box of the
      ;; row that asked for it — a list from another endpoint showing up under
      ;; this one is how a model id nobody serves gets saved.
      "models"        {:dispatch [:choice-catalogue-loaded (:params msg)]}
      ;; a probe of one choice's endpoint landed (server `choice-probe`): merge
      ;; the answer into that row rather than re-reading the whole list
      "choice"        {:dispatch [:choice-probed (:params msg)]}
      nil)))

;; --- wire protocol refusal -------------------------------------------------
;;
;; A STALE UI IS NOT A CONNECTION PROBLEM, and the difference matters to the
;; person looking at the screen: "reconnecting…" says wait, and waiting never
;; fixes this. A renderer older than its spine is refused BY DESIGN (grog.wire),
;; because the alternative — being served answers in a dialect the UI misreads —
;; is the "connection confusion" this replaces. So the client says exactly which
;; half is stale, gives the one command that updates it, and does not offer a
;; button that pretends to retry something that cannot recover.
;;
;; The facts come from Electron main (`grog:wire-refused`), which detected it
;; either from the spine's -32002 refusal or from a response stamped with a
;; different number.
(rf/reg-event-db :wire-refused
  (fn [db [_ m]]
    ;; The payload comes from Electron main as JSON keys (`spineWire`,
    ;; `clientWire`). Normalize to kebab HERE rather than in the dialog, so the
    ;; view has one shape to read and a typo in a property name is caught in one
    ;; place instead of silently rendering `nil`.
    (assoc db :wire-refused
           (when m
             {:message (:message m)
              :spine-wire (or (:spineWire m) (:spine-wire m))
              :client-wire (or (:clientWire m) (:client-wire m))}))))

(rf/reg-sub :wire-refused (fn [db _] (:wire-refused db)))

(defn- wire-refused-dialog
  "A blocking sheet: not dismissible, because there is nothing behind it that
  works. A user who closes it is back on a UI whose every request fails."
  []
  (let [m @(rf/subscribe [:wire-refused])
        message (:message m)
        spine-wire (:spine-wire m)
        client-wire (:client-wire m)
        stale-spine? (nil? spine-wire)
        cmd "bb dist"]
    [overlay
     [:div {:class "card rounded-xl shadow-2xl p-6 space-y-4 w-[640px] border-2 border-rose-500/60"}

      [:div {:class "flex items-baseline gap-3"}
       [:div {:class "text-rose-300 text-lg font-semibold"} "This UI is out of date"]
       [:div {:class "ml-auto font-mono text-[0.7rem] text-slate-500"}
        (str "ui wire " (or client-wire "?") " \u00b7 spine wire " (or spine-wire "unversioned"))]]

      [:div {:class "text-slate-200 text-sm leading-relaxed"} message]

      [:div {:class "rounded-md border border-slate-700 bg-[#121212] px-3 py-2.5 text-[0.8rem] space-y-2"}
       [:div {:class "text-slate-400"}
        (if stale-spine?
          "The grog spine this window attached to is older than the UI. Restart it on the new build:"
          "Rebuild the desktop UI, then relaunch the app:")]
       [:pre {:class "font-mono text-emerald-300 select-all"} cmd]]

      [:div {:class "text-[0.72rem] text-slate-500 leading-relaxed"}
       (str "grog refuses to serve a UI that speaks a different wire protocol. A mismatch does not "
            "crash \u2014 every request would succeed and the answers would mean something else, "
            "which is the confusion this check exists to prevent. Each half declares its protocol "
            "version; only a matching pair will run.")]

      [:div {:class "flex gap-2 pt-1"}
       [:button {:class "px-3 py-1.5 rounded-md bg-slate-700 hover:bg-slate-600 text-slate-100 text-xs"
                 :on-click #(rf/dispatch [:write-clipboard cmd "[grog] update command copied"])}
        "copy command"]
       [:button {:class "px-3 py-1.5 rounded-md bg-slate-800 hover:bg-slate-700 text-slate-300 text-xs"
                 :on-click #(.reload js/location)}
        "reload UI"]]]]))


(rf/reg-event-fx :open
  (fn [_ [_ project]]
    (-> (.call js/window.grogAPI "open" (clj->js {:project project}))
        (.then (fn [snap]
                 (let [snap (js->clj snap :keywordize-keys true)]
                   (rf/dispatch [:open-ok snap])
                   (rf/dispatch [:connect (:id snap)]))))
        (.catch (fn [e] (rf/dispatch [:status-line nil (str "[grog] open failed: " (.-message e))]))))
    {}))

(rf/reg-event-fx :open-new
  (fn [{:keys [db]} _]
    (let [nm (str/trim (str (:dialog-input db)))]
      (if (seq nm)
        (do
          ;; scaffold first (idempotent), then open — so a brand-new name lands
          ;; in a real project dir with notes/state/dialog/scripts.
          (-> (.call js/window.grogAPI "create-project" (clj->js {:name nm}))
              (.then (fn [_] (rf/dispatch [:open nm])))
              (.catch (fn [_] (rf/dispatch [:open nm]))))
          {:db (assoc db :dialog nil)})
        {}))))

(rf/reg-event-fx :pick-project
  (fn [_ [_ nm]]
    {:dispatch-n [[:dialog-close] [:open nm]]}))

(rf/reg-event-fx :connect
  (fn [_ [_ id]]
    (-> (.call js/window.grogAPI "connect" (clj->js {:id id}))
        (.catch (fn [e] (rf/dispatch [:status-line id (str "[grog] connect failed: " (.-message e))]))))
    {}))

(rf/reg-event-fx :send
  "Send the composer's text (and attachments) for the active session.

  A send also dismisses the getting-started landing, which is the fix for the
  reported bug: that landing REPLACES the transcript (`shell` renders
  `bootstrap-panel` in its place) and has no output surface of its own, while
  `/secret set …` — the command the landing itself tells you to type — publishes
  its confirmation AND its errors as `:line` segments INTO the transcript. The
  page asked for a command and then swallowed the answer: success and failure
  looked identical, and nothing scrolled, because no visible component read those
  segments. `/help` and `/big`/`/small` are handled client-side and were
  invisible on that page for the same reason. The toolbar's \"getting started\"
  button (`:show-bootstrap`) brings the page back."
  (fn [{:keys [db]} _]
    (let [id (:active db)
          txt  (or (get-in db [:sessions id :input]) "")
          atts (or (get-in db [:sessions id :attachments]) [])
          ;; ECA ChatContext: {type image mediaType base64} | {type file path}
          contexts (mapv (fn [{:keys [kind media_type base64 path]}]
                           (if (= kind :file)
                             {:type "file" :path path}
                             {:type "image" :mediaType media_type :base64 base64}))
                         atts)
          sending? (and id (or (seq (str/trim txt)) (seq atts)))
          ;; Dismiss the getting-started landing on any send — but ONLY if it is
          ;; actually up. Without the `:bootstrap-needed?` guard this fires on a
          ;; NORMAL launch too (where the landing was never shown), and setting
          ;; the latch there would make `:bootstrap-leavable?` true and offer an
          ;; onboarding page over unrelated work.
          db   (if (and sending? (:bootstrap-needed? db))
                 (assoc db :bootstrap-needed? false :bootstrap-dismissed? true)
                 db)]
      (cond
        ;; `/help` is answered LOCALLY — the same table as the onboarding panel,
        ;; UI triggers and all — instead of the spine's long text dump.
        (and id (empty? atts) (= "/help" (str/lower-case (str/trim txt))))
        (do (reset! !follow? true)
            (rf/dispatch [:help id])
            {:db (assoc-in db [:sessions id :input] "")})

        ;; `/model` goes to the SPINE, which owns the recents list and the
        ;; grog.edn write. Handled here only so the input clears and the reply
        ;; (the numbered list, or the confirmation) lands in the transcript
        ;; through the normal `:line` events.
        (and id (empty? atts) (re-matches #"(?i)/(?:model|m)(?:\s+.*)?$" (str/trim txt)))
        (do (reset! !follow? true)
            (-> (.call js/window.grogAPI "prompt"
                       (clj->js {:id id :text txt}))
                (.catch (fn [e]
                          (rf/dispatch [:status-line id (str "[grog] prompt failed: " (.-message e))]))))
            {:db (assoc-in db [:sessions id :input] "")})

        sending?
        (do
          ;; sending is an explicit "take me to the latest" — re-pin even if the
          ;; reader had scrolled up
          (reset! !follow? true)
          (rf/dispatch [:running id true])
          (-> (.call js/window.grogAPI "prompt"
                     (clj->js (cond-> {:id id :text txt}
                                (seq contexts) (assoc :contexts contexts))))
              (.catch (fn [e]
                        (rf/dispatch [:running id false])
                        (rf/dispatch [:status-line id (str "[grog] prompt failed: " (.-message e))]))))
          {:db (-> db (assoc-in [:sessions id :input] "")
                    (assoc-in [:sessions id :attachments] []))})

        :else {}))))

(rf/reg-event-db :help
  "Render the command reference (`help-rows`) into the transcript, locally."
  (fn [db [_ sid]]
    (let [sid (or sid (:active db))]
      (-> db
          (append-segment sid {:kind :user   :text "/help"})
          ;; `/help` shows the key that ACTUALLY sends, read from the setting
          ;; rather than assumed — a help page that lies about the send key is
          ;; how a user loses a paragraph they meant to keep.
          (append-segment sid {:kind :answer :text (help-markdown (:enter-sends? db))})))))

(rf/reg-event-fx :stop
  (fn [{:keys [db]} _]
    (when-let [id (:active db)]
      (-> (.call js/window.grogAPI "stop" (clj->js {:id id}))
          (.catch #(rf/dispatch [:status-line id "[grog] stop failed"])))
      (rf/dispatch [:running id false]))
    {}))

(rf/reg-event-fx :toggle-trust
  (fn [{:keys [db]} [_ id]]
    (let [on (not (get-in db [:sessions id :trust]))]
      (-> (.call js/window.grogAPI "set-trust" (clj->js {:id id :on on}))
          (.catch (fn [e] (rf/dispatch [:status-line id (str "[grog] set-trust failed: " (.-message e))]))))
      {:db (assoc-in db [:sessions id :trust] on)})))

;; (The model-selection events this file used to carry — `:set-model`,
;; `:models-apply`, `:settings-save`, and the port-draft pairing between them —
;; are gone. They were the old three-RPC dance: set the transport, then the port,
;; then the model, chaining dispatches so the writes would not race, and
;; reconciling the field each one had touched. The Models dialog writes a NAMED
;; model in ONE call (`:choice-pick`, `:choice-save`, `:pick-url-model` above), so
;; there is nothing left to order or reconcile. The composer's `/model` goes to
;; the spine, which owns the config; it never used these.)

(rf/reg-event-fx :answer-approval
  (fn [{:keys [db]} [_ sid approval-id decision]]
    (-> (.call js/window.grogAPI "answer"
               (clj->js {:id sid :approval-id approval-id :decision (name decision)}))
        (.catch (fn [e] (rf/dispatch [:status-line sid (str "[grog] answer failed: " (.-message e))]))))
    {:db (-> db (update-in [:sessions sid] dissoc :pending-approval)
                (assoc :approval-confirm-reject nil))}))

(rf/reg-event-db :approval-confirm-reject
  "Arm (or disarm) the REJECT button for one approval, by its id.

  Same reasoning as `:question-confirm-refuse`: a rejection CHANGES what the turn
  does next, so it must not be one accidental press (or one Escape) away. `nil`
  disarms it."
  (fn [db [_ aid]]
    (assoc db :approval-confirm-reject (when aid (str aid)))))

(rf/reg-event-db :question-confirm-refuse
  "Arm (or disarm) the REFUSE button for one question, by its id.

  WHY THIS EXISTS. Refusing ENDS the turn - the model is told the user cancelled
  - while not answering merely costs time, so the two are not symmetric and must
  not be one accidental press apart. `nil` (the no button, or a new question
  arriving) disarms it."
  (fn [db [_ qid]]
    (assoc db :question-confirm-refuse (when qid (str qid)))))

(rf/reg-event-fx :answer-question
  (fn [{:keys [db]} [_ sid result]]
    (let [qid (get-in db [:sessions sid :pending-question :questionId])]
      (-> (.call js/window.grogAPI "answer-question" (clj->js {:question-id qid :result result}))
          (.catch (fn [e] (rf/dispatch [:status-line sid (str "[grog] answer-question failed: " (.-message e))]))))
      ;; THE ARMING IS CLEARED WITH THE ASK, or a second question could arrive
      ;; pre-armed with the first one's confirmation - one press away from a
      ;; refusal the user never intended.
      {:db (-> db (update-in [:sessions sid] dissoc :pending-question)
                  (assoc :q-input "" :question-confirm-refuse nil))})))

(rf/reg-event-fx :write-clipboard
  (fn [{:keys [db]} [_ text ok-msg]]
    (let [cb (.-clipboard js/navigator)]
      (if (and cb (.-writeText cb))
        (-> (.writeText cb text)
            (.then (fn [_] (rf/dispatch [:status-line nil ok-msg])))
            (.catch (fn [_] (rf/dispatch [:status-line nil "[grog] clipboard write failed"]))))
        (rf/dispatch [:status-line nil "[grog] clipboard unavailable"])))
    {}))

(rf/reg-event-fx :copy-transcript
  (fn [{:keys [db]} _]
    (let [sid (:active db)
          segs (get-in db [:sessions sid :transcript])
          txt (str/join "\n\n" (map (fn [s] (str (name (:kind s)) ": " (:text s))) segs))]
      (if (seq (str/trim (str txt)))
        {:dispatch [:write-clipboard txt "[grog] transcript copied to clipboard"]}
        {}))))

(rf/reg-event-fx :export-html
  "Dump the WHOLE session to a standalone .html and open it — something you can
  hand to somebody, including another grog.

  The HTML is built here (pure: `grog-web.export`) and WRITTEN by the main
  process, which owns the filesystem and the browser. No dialog: main picks
  ~/grog-sessions/<project>-<yyyyMMdd-HHmm>.html."
  (fn [{:keys [db]} [_ sid]]
    (let [sid (or sid (:active db))
          s (get-in db [:sessions sid])]
      (if (seq (:transcript s))
        (let [html (export/->standalone-html
                    {:project   (:project s)
                     :session-id sid
                     :model     (:model s)
                     :version   (:version s)
                     :segments  (:transcript s)
                     :usage     (:usage s)
                     :exported-at (.toLocaleString (js/Date.))})]
          (-> (.exportHtml js/window.grogAPI (clj->js {:project (:project s) :html html}))
              (.then (fn [p] (rf/dispatch [:status-line sid (str "[grog] session dumped to " p)])))
              (.catch (fn [e] (rf/dispatch [:status-line sid (str "[grog] export failed: " (.-message e))])))))
        (rf/dispatch [:status-line sid "[grog] nothing to export yet"]))
      {})))

(rf/reg-event-fx :open-doc
  "Open a shipped documentation file (docs-relative) in the OS handler — or the
  docs folder itself when `rel` is blank. Confined to the docs dir in main."
  (fn [_ [_ rel]]
    (-> (.openDoc js/window.grogAPI rel)
        (.then (fn [err]
                 (when (and err (string? err) (seq err))
                   (rf/dispatch [:status-line nil (str "[grog] could not open docs: " err)]))))
        (.catch (fn [e] (rf/dispatch [:status-line nil (str "[grog] open doc failed: " (.-message e))]))))
    {}))

(rf/reg-event-fx :request-startup
  "Ask the spine which project to open, and whether an LLM is reachable. Retried
  on every (re)attach until it lands, so it is safe before the server is up."
  (fn [_ _]
    (-> (.call js/window.grogAPI "startup" (clj->js {}))
        (.then (fn [s] (rf/dispatch [:startup-ok (js->clj s :keywordize-keys true)])))
        (.catch (fn [e] (.log js/console "[grog-web] startup call failed (will retry):" (.-message e)))))
    {}))

(rf/reg-event-fx :retry-open
  (fn [{:keys [db]} [_ project]]
    ;; A USER DETACH IS NOT A RECONNECT. The detach clears `:connected?`, which
    ;; clears `:opened?`, which is exactly what re-arms this — so without the
    ;; guard a detach would `resume` every tab over a transport the user just
    ;; asked to be off (`"detached from the spine"` per tab). Reattach clears
    ;; `:detached?` and the next `server-status` runs this for real.
    (when (and (not (:detached? db))
               (not (:opened? db)))
      (cond
        ;; A RECONNECT AFTER A RESTART: the tabs this window had are known by
        ;; SESSION id, and the spine still has them (sessions outlive a client).
        ;; Re-opening each id is what brings back the tab AND its conversation;
        ;; re-opening by PROJECT name would work too but would lose the mapping
        ;; for two tabs on the same project.
        (seq (:order db))
        {:dispatch-n (mapv (fn [id] [:reopen id]) (:order db))}

        (some? (or project (:home-project db)))
        {:dispatch [:open (or project (:home-project db))]}

        ;; we never got a startup answer (server was down at launch) — ask again
        :else
        {:dispatch [:request-startup]}))
    {}))

;; --- COLD RESTORE ----------------------------------------------------------
;;
;; Rebuild the tabs this window had last time, WITHOUT reconnecting any of them.
;;
;; The distinction that matters: `:reopen` (below) is the RECONNECT path — the
;; transport dropped and the spine is still running, so the sessions are alive and
;; re-attaching to them is right. This is the LAUNCH path: a new process, a new
;; spine, and the user wants their tabs back in the state they left them, ready
;; but not running.
;;
;; So a restored tab is built from the RECORD, not from a session:
;;
;;   * `session`  — a summary read off disk (no wake: it is not a session method)
;;   * `history`  — the conversation read off disk (likewise)
;;
;; and NOTHING else. No `resume`, no `watch`, no `connect`. The tab is asleep, and
;; the first prompt wakes it through `ensure-live!` — the same path any parked
;; session takes, so there is one wake mechanism and not two.
;;
;; A tab whose record is GONE (destroyed elsewhere, or pruned) is dropped rather
;; than restored blank: a tab you cannot type into is worse than no tab.

(rf/reg-event-fx :restore-tabs
  (fn [{:keys [db]} [_ {:keys [order active]}]]
    (let [ids (vec (take 20 (filter string? order)))]   ; a sane cap; a corrupt value cannot flood the strip
      (doseq [id ids]
        (-> (.call js/window.grogAPI "session" (clj->js {:id id}))
            (.then (fn [snap]
                     (when snap
                       (rf/dispatch [:restore-tab id (js->clj snap :keywordize-keys true)]))))
            ;; no record: drop it from the saved set so it is not retried forever
            (.catch (fn [_] (rf/dispatch [:forget-tab id])))))
      ;; `:opened? true` IS PART OF THE COLD RESTORE, not an accident: it is the
      ;; latch that tells `shell` the spine is up, so the splash replaces the
      ;; boot card. (`:retry-open` checks it, but a cold restore must not look
      ;; like "nothing is open" and get woken with `resume` — the tab set is
      ;; restored as RECORDS, and stays asleep until a user pokes one.)
      ;;
      ;; `:restore-active` IS NIL ON THIS PATH BY CONSTRUCTION: `:startup-ok`
      ;; passes the saved `:active` as nil, so no restored tab is SELECTED. It
      ;; used to be passed through, which brought the last-looked-at tab back
      ;; open — the one thing "no tabs selected" is about.
      {:db (assoc db :restoring (count ids) :restore-active active :opened? true)})))

(rf/reg-event-fx :restore-tab
  (fn [{:keys [db]} [_ id snap]]
    (if (contains? (:sessions db) id)
      {:db db}                                   ; already open (a race with :open-ok)
      (let [db (-> db
                   (assoc-in [:sessions id]
                             {:id id :project (:project snap)
                              :model (:model snap)
                              :model-label (:model-label snap)
                              :provider (:provider snap)
                              :url (:url snap)
                              ;; see `:open-ok`: the spine derives the name on
                              ;; the snapshot, so a parked tab restored after a
                              ;; rename already reads the new one
                              :model-choice (:choice snap)
                              :status (or (:state snap) (:status snap) "parked")
                              :trust (boolean (:trust snap))
                              ;; ASLEEP. Not "running?", not connected — the tab is
                              ;; a view of a record until the user touches it.
                              :running? false
                              :asleep? true
                              :transcript []})
                   (update :order (fnil conj []) id)
                   (update :restoring (fnil dec 0)))]
        ;; paint the conversation from disk, then settle the active tab
        {:db db
         :dispatch-n (cond-> [[:history-load id]]
                       (and (:restore-active db) (= id (:restore-active db)))
                       (conj [:select-tab id]))}))))

(rf/reg-event-db :forget-tab
  (fn [db [_ id]]
    (-> db
        (update :order (fn [o] (vec (remove #{id} o))))
        (update :restoring (fnil dec 0)))))

;; One tab, re-attached by id. A parked session is resumed (which loads its
;; conversation back into memory); a live one is simply found. Either way the
;; same `:open-ok` path creates the tab, so there is one way a tab is born.
(rf/reg-event-fx :reopen
  (fn [{:keys [db]} [_ id]]
    (when-not (contains? (:sessions db) id)
      ;; PERF: an asleep tab's switch waits on this `resume` round trip — the
      ;; spine reads and parses the record, and `session-reply` reads it AGAIN
      ;; for the message count. Both halves are on the wire, so the span is what
      ;; says which one the wait was. `ensure!` because a resume from the
      ;; sessions dialog has no `:select-tab`.
      (let [t0 (perf/now)]
        ;; `ensure!`, NOT `begin!`: a switch to an asleep tab has ALREADY opened
        ;; its trace in `:select-tab`, and opening a second one here would
        ;; preempt it — losing the switch's own marks and printing the first
        ;; trace as `preempted`. A resume from the sessions dialog has no
        ;; switch trace, so this opens one.
        (perf/ensure! :resume id)
        (perf/mark! "reopen")
        (perf/waiting-for! :resume)
        (-> (.call js/window.grogAPI "resume" (clj->js {:id id}))
            (.then (fn [snap]
                     (perf/mark! "resume-reply" (- (perf/now) t0))
                     (perf/got! :resume)
                     (let [t1 (perf/now)
                           m (js->clj snap :keywordize-keys true)]
                       (perf/mark! "resume-js->clj" (- (perf/now) t1))
                       ;; AND THE REPLAY IS STILL TO COME: `:open-ok` will
                       ;; dispatch `:history-load` (same test: a non-zero
                       ;; message count), so `:history` is claimed HERE, in the
                       ;; same tick as `:resume` was released. Left to
                       ;; `:history-load` it would be claimed a dispatch too
                       ;; late — the empty transcript in between would paint and
                       ;; close the trace on a switch that is half done.
                       (when (pos? (long (or (:messages-count m) 0)))
                         (perf/waiting-for! :history))
                       (rf/dispatch [:open-ok m]))))
            ;; the session is GONE (destroyed elsewhere, or its record pruned): say
            ;; so once rather than retrying a dead id on every reconnect
            (.catch (fn [e]
                      (perf/mark! "resume-error" (- (perf/now) t0))
                      (perf/got! :resume)
                      (rf/dispatch [:status-line
                                    nil
                                    (str "[grog] could not re-open that tab: " (.-message e))]))))))
    {}))

;; --- subs ------------------------------------------------------------------

(rf/reg-sub :order   (fn [db _] (:order db)))
(rf/reg-sub :active  (fn [db _] (:active db)))
(rf/reg-sub :focused (fn [db _] (:focused? db)))
;; composer draft + attachments live on the ACTIVE session, so swapping projects
;; does not carry one project's text/image into another.
(rf/reg-sub :input   (fn [db _] (get-in db [:sessions (:active db) :input] "")))
(rf/reg-sub :attachments (fn [db _] (get-in db [:sessions (:active db) :attachments] [])))
(rf/reg-sub :q-input (fn [db _] (:q-input db)))
(rf/reg-sub :connected? (fn [db _] (:connected? db)))
(rf/reg-sub :detached? (fn [db _] (boolean (:detached? db))))
(rf/reg-sub :spine-info (fn [db _] (:spine-info db)))
(rf/reg-sub :voice (fn [db _] (:voice db)))
(rf/reg-sub :recording? (fn [db _] (:recording? db)))
(rf/reg-sub :transcribing? (fn [db _] (:transcribing? db)))
(rf/reg-sub :font-size (fn [db _] (or (:font-size db) 16)))
(rf/reg-sub :socket-path (fn [db _] (:socket-path db)))
(rf/reg-sub :retry (fn [db _] (:retry db)))
(rf/reg-sub :bootstrap-needed? (fn [db _] (:bootstrap-needed? db)))
;; The toolbar's way BACK to the landing. Shown only when there is something to go
;; back to: the landing was left this session (`:bootstrap-dismissed?`, set by
;; "Start chatting" or by sending anything) AND we are on the project the landing
;; belongs to. Without that gate the button would sit on every project's toolbar
;; forever and offer to show ouroboros prose over unrelated work.
(rf/reg-sub :bootstrap-leavable?
            (fn [db _] (boolean (and (:bootstrap-dismissed? db)
                                     (let [p (:project (sess-of db (:active db)))]
                                       (and p (= p (:home-project db))))))))
(rf/reg-sub :opened? (fn [db _] (boolean (:opened? db))))
(rf/reg-sub :bootstrap-configured? (fn [db _] (:bootstrap-configured? db)))
(rf/reg-sub :bootstrap-mcps (fn [db _] (:bootstrap-mcps db)))
(rf/reg-sub :docs-dir (fn [db _] (:docs-dir db)))
(rf/reg-sub :sessions (fn [db _] (:sessions db)))
(rf/reg-sub :sess (fn [db [_ id]] (get-in db [:sessions id])))
(rf/reg-sub :ui-dialog (fn [db _] (:dialog db)))
(rf/reg-sub :dialog-input (fn [db _] (:dialog-input db)))
(rf/reg-sub :projects (fn [db _] (:projects db)))
;; the project DELETE confirmation (the name being confirmed), and why a delete
;; was refused — both read by the project picker
(rf/reg-sub :project-confirm-delete (fn [db _] (:project-confirm-delete db)))
(rf/reg-sub :projects-msg (fn [db _] (:projects-msg db)))
;; The SPINE's session list (live + parked), and the in-flight destroy confirm.
(rf/reg-sub :session-list (fn [db _] (:session-list db)))
(rf/reg-sub :sessions-msg (fn [db _] (:sessions-msg db)))
(rf/reg-sub :session-confirm-destroy (fn [db _] (:session-confirm-destroy db)))
(rf/reg-sub :session-expanded (fn [db _] (or (:session-expanded db) #{})))

;; --- the Models dialog's subscriptions --------------------------------------
;; the named list, the baked-in templates, the live transport, the shortlist
(rf/reg-sub :choices (fn [db _] (:choices db)))
(rf/reg-sub :templates (fn [db _] (:templates db)))
(rf/reg-sub :model-info (fn [db _] (:model-info db)))
(rf/reg-sub :recents (fn [db _] (:recents db)))
;; the editor form
(rf/reg-sub :choice-edit (fn [db _] (:choice-edit db)))
(rf/reg-sub :choice-name (fn [db _] (:choice-name db)))
(rf/reg-sub :choice-url (fn [db _] (:choice-url db)))
(rf/reg-sub :choice-model (fn [db _] (:choice-model db)))
(rf/reg-sub :choice-msg (fn [db _] (:choice-msg db)))
(rf/reg-sub :choice-busy? (fn [db _] (boolean (:choice-busy? db))))
(rf/reg-sub :choice-browse (fn [db _] (:choice-browse db)))
(rf/reg-sub :choice-query (fn [db _] (:choice-query db)))
(rf/reg-sub :choice-catalogue (fn [db _] (:choice-catalogue db)))
;; the baked-in template picker's search box
(rf/reg-sub :template-query (fn [db _] (:template-query db)))
(rf/reg-sub :pending-questions
  (fn [db _] (->> (:sessions db) (keep (fn [[id s]] (when (:pending-question s) id))) set)))

;; A TAB THAT IS BLOCKED ON A TOOL APPROVAL. A second set rather than one
;; "blocked" set, because the two are different dialogs and `tab-dot-class`
;; colours them differently — an amber pulse for a question, the approval's own
;; colour for a tool. Both exist because the spine now reports the LIVE atoms on
;; `session`, so a tab that was detached when the turn asked still knows.
(rf/reg-sub :pending-approvals
  (fn [db _] (->> (:sessions db) (keep (fn [[id s]] (when (:pending-approval s) id))) set)))

;; --- views -----------------------------------------------------------------

(defn- role-label [kind]
  (case kind :answer "answer" :thinking "think" :tool "tool"
        :user "user" :usage "usage" :rate "rate" :table "" "·"))

;; THE MARKDOWN PARSE IS MEMOISED, AND THAT IS THE ANSWER TO "THE WIDGET KEEPS
;; UP WHILE YOU ARE BUILDING TEXT".
;;
;; The transcript is ONE FLAT VECTOR of segments, rebuilt from the top on every
;; re-render: a tab switch remounts it, and a streaming turn re-renders it on
;; every delta (one per animation frame, because reagent batches). So the SAME
;; hundreds of completed segments were re-parsed by `md/->hiccup`/`md/linkify`
;; on each frame, for a text that had not changed a byte — measured at ~3.5 ms
;; per 3 KB answer, so a 700-segment transcript paid that hundreds of times to
;; produce the identical hiccup.
;;
;; Memoising by the text makes the unchanged segments a map hit and leaves the
;; ONE segment that is actually growing as the only parse per frame — which is
;; the honest cost of showing text as it arrives. It also makes a switch cost
;; the parse only of segments this window has never painted, instead of all of
;; them.
;;
;; BOUNDED ON PURPOSE. The key is the segment's whole text, so an unbounded
;; cache would hold every answer ever displayed (that is the transcript's own
;; memory, twice). The value is a pure function of the key — the parses read no
;; other input (styles are applied in `segment-view`, NOT inside them) — so
;; evicting an entry can only cost a re-parse, never a wrong answer. Oldest out
;; is enough: a conversation paints its recent segments and a switch reads the
;; ones in the tab being opened.
;;
;; THE TREE-SHAKE WARNING THIS INVITES: hiccup vectors are shared by every
;; paint. That is safe because they are VALUES — nothing mutates them, and
;; reagent only reads them — and it is the same sharing a `:key`ed child
;; already relies on.
(def ^:private md-cache-max 2048)

(defonce ^:private !md-cache (atom {}))

(defn- memo-parse
  "`(f text)` memoised in `!md-cache` under `[tag text]`, bounded to
  `md-cache-max`.

  A HIT RETURNS THE VERY VECTOR LAST PAINTED, so nothing is re-parsed for a
  text that has not changed. On overflow HALF THE MAP GOES in one step, then
  `k` is put back: a cache that evicted one entry per insert would scan the
  whole map on every frame at the cap, which is the cost it exists to remove,
  and re-inserting `k` keeps the entry just parsed — the one segment that IS
  streaming — from being the one evicted.

  WHICH half goes is arbitrary, and that is stated rather than implied: a
  ClojureScript map has no insertion order (and `rseq` would THROW on it —
  `IReversible` is vectors and sorted maps only), so there is no oldest to
  evict. The only cost of evicting an entry is one re-parse the next time that
  text is painted, never a wrong answer, because the parse is a pure function
  of the key.

  `perf` (optional) is the accumulator key: on a MISS the parse is timed into
  the open trace under it. A HIT is not timed — it costs no parse, and timing
  one would put the cache's own speed into a number that is supposed to be the
  cost of parsing. `perf/active?` is checked before reading the clock, so a
  delta with no trace open pays one nil check."
  ([tag f text] (memo-parse tag f text nil))
  ([tag f text perf]
   (let [k [tag text]
         hit (get @!md-cache k ::miss)]
     (if-not (= hit ::miss)
       hit
       (let [t0 (when (and perf (perf/active?)) (perf/now))
             r (f text)]
         (when t0 (perf/add! perf (- (perf/now) t0)))
         (swap! !md-cache
                (fn [m]
                  (let [m (assoc m k r)]
                    (if (> (count m) md-cache-max)
                      (assoc (into {} (take (quot md-cache-max 2) (seq m))) k r)
                      m))))
         r)))))

(defn md->hiccup
  "PUBLIC so the MEMOISATION can be proved rather than believed: the second call
  for the same text returns the IDENTICAL vector (no parse), which a test can
  assert with `identical?` — a claim about the effect, not about the code. See
  `grog-web.renderer-test`."
  [text]
  (memo-parse ::hiccup md/->hiccup text :md->hiccup))

(defn md-linkify
  "PUBLIC for the same reason as `md->hiccup`: `identical?` on a second call is
  the proof that the text was not parsed again."
  [text]
  (memo-parse ::linkify md/linkify text :md-linkify))

(defn- segment-view
  "One transcript segment."
  [sid {:keys [kind text media_type base64]}]
  (let [styles @(rf/subscribe [:seg-styles])
        st (seg-style-css styles kind)]
  (cond
    (= :snark kind)
    [:div {:class "text-center seg-snark italic text-sm py-1" :style st} text]

    ;; THE MEASURED RATE — a diagnostic aside, so it is rendered in the THINKING
    ;; colour and as its OWN block. Both halves come from being a segment of its
    ;; own kind: the block gives it the transcript's `space-y-3` gap (the newline
    ;; above it that it never had while it was coalesced into the answer), and
    ;; the colour comes from `:thinking`.
    ;;
    ;; THE COLOUR IS RESOLVED FROM `:thinking`, not hard-coded to the `seg-think`
    ;; class. A user who restyles thinking in the Styles dialog sets an INLINE
    ;; override keyed by kind, and that inline value is what actually paints
    ;; thinking text — so a rate line that only carried the class would drift to
    ;; the stylesheet default the moment anyone customised thinking, which is the
    ;; one thing "put it in the thinking colour" cannot mean. Not Markdown: this
    ;; is one generated line, not prose.
    (= :rate kind)
    [:div {:class "flex gap-2 text-sm"}
     [:span {:class "flex-none pt-0.5 text-[0.7rem] role-think"} (role-label kind)]
     [:div {:class "flex-1 min-w-0 seg-think text-[0.8rem]"
            :style (merge {:white-space "pre-wrap"} (seg-style-css styles :thinking))}
      (md-linkify text)]]

    ;; A GENERATED TABLE (the `/model` listing): Markdown with real <table>s, and
    ;; NO role label — it is a listing the user asked for, not a message from the
    ;; model or from them. `md` gives the table the stylesheet's `.md table`
    ;; rules (borders, header tint), which is why this is Markdown and not a
    ;; `white-space: pre-wrap` line (that is what made it a raw spew).
    (= :table kind)
    ;; `into` the ONE div: `md->hiccup` returns a VECTOR OF BLOCKS, and handing
    ;; that vector to the div as a single child would put it in as one opaque
    ;; node — the same mistake `overlay` documents at the top of the dialogs.
    (into [:div {:class "md text-sm seg-answer overflow-x-auto" :style st}]
          (md->hiccup text))

    ;; assistant answer / reasoning render as Markdown — real <table>s and
    ;; monospace <pre>/<code>.
    ;; The role label sits in a fixed column so blocks indent under it.
    (contains? #{:answer :thinking} kind)
    [:div {:class "flex gap-2 text-sm"}
     [:span {:class (str "flex-none pt-0.5 text-[0.7rem] "
                         (if (= :thinking kind) "role-think" "role-answer"))}
      (role-label kind)]
     (into [:div {:class (str "flex-1 min-w-0 md "
                              (if (= :thinking kind) "seg-think" "seg-answer"))
                    :style st}]
           (md->hiccup text))]

    ;; an assistant image: shown SMALL inline (a preview — it must not swallow
    ;; the transcript), captioned with the copy the SPINE writes into the
    ;; project's images/ dir. Clicking opens that full-size PROJECT file in the
    ;; OS viewer (real pan + zoom). Persisting happens on load, so the file is
    ;; there "right then".
    (= :image kind)
    (let [k (img-key media_type base64)
          saved (get-in @(rf/subscribe [:sess sid]) [:image-paths k])]
      [:div {:class "py-1 space-y-1"}
       [:img {:src (str "data:" (or media_type "image/png") ";base64," base64)
              :alt "image"
              :title "click to open full size (pan/zoom)"
              :on-load #(rf/dispatch [:persist-image sid media_type base64])
              :on-click #(rf/dispatch [:open-image-file sid media_type base64])
              :class "max-h-40 max-w-[22rem] w-auto rounded-md border border-slate-700 bg-[#121212] cursor-zoom-in"}]
       [:div {:class "flex items-center gap-3 text-[0.7rem]"}
        [:button {:class "text-sky-300 hover:underline"
                  :on-click #(rf/dispatch [:open-image-file sid media_type base64])} "↗ open full size"]
        (if-let [rel (:rel saved)]
          [:span {:class "text-slate-500 font-mono truncate max-w-[16rem]"} (str "grog: " rel)]
          [:span {:class "text-slate-500"} "saving into the project…"])
        [:button {:class "text-slate-400 hover:underline"
                  :on-click #(rf/dispatch [:save-image media_type base64])} "↓ Downloads"]]])

    :else
    ;; :user / :tool / :usage are NOT Markdown — they render verbatim, so a URL
    ;; in a tool result (a run page, a docs link) used to be dead text.
    ;; `md/linkify` only turns bare http(s) URLs into links; every other byte,
    ;; whitespace included, is left exactly as it is.
    [:div {:class (str "text-sm " (if (= :user kind) "text-right" ""))}
     [:span {:class (str (case kind :tool "role-tool" :user "role-user" "role-snark")
                         " text-[0.7rem] mr-2 align-top")}
      (role-label kind)]
     [:span {:class (case kind :user "seg-user" :tool "seg-tool" "seg-answer")
             :style (merge {:white-space "pre-wrap"} st)}
      (md-linkify text)]])))

(defonce ^:private !scroll-el (atom nil))

;; FOLLOWING? — is the view pinned to the bottom? A reagent atom (not a plain
;; one) so the "jump to latest" chip re-renders the instant the user scrolls
;; away or returns. TRUE = keep pinning to new output; FALSE = the user scrolled
;; up to read, so we must NOT yank them down when more arrives.
(defonce ^:private !follow? (r/atom true))

;; How close to the bottom still counts as "at the bottom" (px) — a little slack
;; so sub-pixel / rounding gaps never flip following off spuriously.
(def ^:private scroll-slack-px 48)

;; SMOOTH PINS — a JUMP-sized gap (a whole message, tool result or code block
;; landed, or the reader came back to the bottom) is animated; the per-token
;; deltas of a stream stay INSTANT, because a smooth scroll restarted on every
;; delta never catches up and leaves the newest line below the fold. Honours
;; prefers-reduced-motion.
(def ^:private smooth-gap-px 320)

;; Our own animation fires scroll events with `scrollTop < max`, which
;; `on-scroll!` would read as "the reader scrolled up" — flipping `!follow?` off
;; and stranding the view mid-scroll. So an animated pin is MARKED and its events
;; are ignored until it lands. A pin that outlives the deadline was interrupted
;; (the reader took over, or the tab was hidden), so at that point the position
;; is believed and following switches off.
(defonce ^:private !pin-anim? (atom false))
(defonce ^:private !pin-deadline (atom 0))
(defonce ^:private !pin-raf (atom nil))
;; Start of the in-flight pin, on the SAME clock `requestAnimationFrame` reports
;; (a DOMHighResTimeStamp, ms since page load). Captured from the first frame so
;; the two can never disagree.
(defonce ^:private !pin-t0 (atom nil))

;; PACE OF THE SMOOTH PIN. A FIXED, short duration — the same shape as the
;; browser's own `behavior:"smooth"`, which is what a smooth scroll should feel
;; like. Deliberately NOT scaled by distance: that made a jump-sized gap crawl
;; (up to 8s), which read as "slow", not "smooth". Still eased out, so it arrives
;; and STOPS.
(def ^:private smooth-ms 220)

(def ^:private reduced-motion?
  (boolean (and (exists? js/window)
                (fn? (.-matchMedia js/window))
                (.-matches (.matchMedia js/window "(prefers-reduced-motion: reduce)")))))

(defn- stop-pin!
  "Cancel an in-flight animated pin: it landed, the reader took over (a wheel,
  a touch, a click), or a newer pin replaced it. Idempotent."
  []
  (when-let [id @!pin-raf]
    (.cancelAnimationFrame js/window id)
    (reset! !pin-raf nil))
  (reset! !pin-anim? false)
  (reset! !pin-deadline 0)
  (reset! !pin-t0 nil))

(defn- animate-pin!
  "Ease `n` to the bottom over our own requestAnimationFrame loop — a FIXED
  `smooth-ms`, eased out — and mark the pin as ours so `on-scroll!` ignores the
  events it fires. Each frame interpolates from the position the pin started at
  toward the CURRENT bottom, so a transcript that keeps growing is chased and the
  finish is still exactly the bottom.

  The clock is taken FROM THE FRAME CALLBACK itself. `requestAnimationFrame`
  reports a DOMHighResTimeStamp (ms since page load), NOT the epoch `Date.now()`
  uses; mixing the two made the progress ratio hugely negative, which pinned
  `scrollTop` at 0 (a jump to the TOP) and never let the loop finish."
  [^js n]
  (stop-pin!)
  (let [start (.-scrollTop n)
        bottom (fn [] (max 0 (- (.-scrollHeight n) (.-clientHeight n))))]
    (reset! !pin-t0 nil)
    (reset! !pin-anim? true)
    (reset! !pin-deadline (+ (.now js/Date) smooth-ms 1500))
    (letfn [(step [now]
              (when-not @!pin-t0 (reset! !pin-t0 now))
              (let [p (js/Math.min 1.0 (/ (- now @!pin-t0) smooth-ms))
                    ;; easeOutCubic: quick to leave, gentle to arrive
                    eased (- 1 (js/Math.pow (- 1 p) 3))]
                (set! (.-scrollTop n) (+ start (* (- (bottom) start) eased)))
                (if (< p 1.0)
                  (reset! !pin-raf (.requestAnimationFrame js/window step))
                  (do (set! (.-scrollTop n) (bottom))
                      (stop-pin!)))))]
      (reset! !pin-raf (.requestAnimationFrame js/window step)))))

(defn- pin!
  "Scroll `n` to the bottom. `smooth?` animates it (our own tween) and marks the
  pin as ours; anything else is an instant write, which is what a streaming pin
  must be."
  [^js n smooth?]
  (if (and smooth? (fn? (.-requestAnimationFrame js/window)))
    (animate-pin! n)
    (do (stop-pin!) (set! (.-scrollTop n) (.-scrollHeight n)))))

(defn- at-bottom?
  "True when `n` is scrolled to (or within `scroll-slack-px` of) the bottom."
  [^js n]
  (boolean
   (and n
        (<= (- (.-scrollHeight n) (.-scrollTop n) (.-clientHeight n))
            scroll-slack-px))))

(defn- scroll-end! []
  ;; Pin to the bottom ONLY while following. This is the whole fix: a render
  ;; no longer drags the reader back down if they have scrolled up.
  (when (and @!follow? (some? @!scroll-el))
    (let [n @!scroll-el]
      (if @!pin-anim?
        ;; Our animation is still travelling: let it finish. Past the deadline it
        ;; was interrupted, so believe the position rather than the flag.
        (when (> (.now js/Date) @!pin-deadline)
          (reset! !pin-anim? false)
          (when-not (at-bottom? n) (reset! !follow? false)))
        (let [gap (- (.-scrollHeight n) (.-scrollTop n) (.-clientHeight n))]
          (pin! n (and (not reduced-motion?) (> gap smooth-gap-px))))))))

(defn- on-scroll! [e]
  ;; Called on every scroll, including our own programmatic ones. While a smooth
  ;; pin is in flight its events are OURS and must not be mistaken for the reader
  ;; scrolling up. Otherwise: setting the position to the bottom keeps
  ;; `following?` true, so there is no feedback fight, and any upward scroll
  ;; flips it off.
  (if (and @!pin-anim? (<= (.now js/Date) @!pin-deadline))
    (when (at-bottom? (.-currentTarget e)) (reset! !pin-anim? false))
    (do (reset! !pin-anim? false)
        (reset! !follow? (at-bottom? (.-currentTarget e))))))

(defn- has-messages?
  "True once a real turn has happened (the splash logo retires then, like
  client 1's :splash?)."
  [segs]
  (boolean (some #(contains? #{:user :answer :thinking :tool :image :table} (:kind %)) segs)))

;; --- matrix rain (splash background) ---------------------------------------
;;
;; The splash sits on a Matrix-style falling-glyph canvas. It lives only as long
;; as the splash does: `transcript` swaps the splash out the moment a real turn
;; exists (`has-messages?`), which unmounts the canvas and cancels the RAF loop
;; via :component-will-unmount. So the rain "comes down" when work starts.

(defonce ^:private !matrix (atom {:raf nil :resize nil}))
(defonce ^:private !splash-canvas (atom nil))


;; Milliseconds between rain steps during the intro sweep. The RAF loop runs
;; every frame (~60fps) but only paints once this much time has elapsed, so
;; the glyphs fall at a calm, readable pace instead of a frantic blur.
;; Halved from 55: the opening downpour runs at double pace (~33ms a step at
;; 60fps — the gate quantises to whole frames).
(def ^:private matrix-frame-ms 27.5)

;; After the first sweep — the leading glyphs have fallen off the bottom of
;; the canvas — the rain settles: it steps slower and only a fraction of the
;; columns keep falling, so the splash calms down behind the logo instead of
;; holding the full opening downpour. Bump the density to keep more columns.
;; No longer derived from the intro (it was `* 3`): the trickle is now half its
;; old PACE (165ms -> 330ms) while the intro went the other way, so the two
;; knobs move independently instead of fighting each other.
(def ^:private matrix-frame-ms-settled 330)
(def ^:private matrix-settled-density 0.33)

;; The rain's alphabet. Classic Matrix uses half-width katakana, but this box
;; has NO CJK font installed (katakana render blank), so we stand in with
;; Greek + Cyrillic + box-drawing/block/geometric glyphs — all present in the
;; stock monospace fonts — for that foreign, glitchy texture.
(def ^:private matrix-glyphs
  (str "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
       "АБВГДЕЖЗИКЛМНОПРСТУФХЦЧШЩЭЮЯ"
       "ΔΘΛΞΠΣΦΨΩαβγδεζηθλμπσφχψω"
       "─│┌┐└┘├┤┬┴┼╔╗╚╝╠╣╦╩╬░▒▓█◇○●□■△▲"))

(def ^:private matrix-font "16px 'Fira Code','Noto Sans Mono','DejaVu Sans Mono',monospace")

(defn- stop-matrix! []
  (let [{:keys [raf resize]} @!matrix]
    (when raf (js/cancelAnimationFrame raf))
    (when resize (.removeEventListener js/window "resize" resize))
    (reset! !matrix {:raf nil :resize nil})))

(defn- matrix-active-cols
  "Boolean array marking which columns keep raining once the splash has
  settled; guarantees at least one active column."
  [cols]
  (let [a (into-array (map (fn [_] (< (js/Math.random) matrix-settled-density))
                           (range cols)))]
    (if (some true? a)
      a
      (doto a (aset 0 true)))))

(defn- start-matrix! [canvas]
  (stop-matrix!)
  (let [ctx    (.getContext canvas "2d")
        chars  matrix-glyphs
        nchars (count chars)
        font   16
        st     (atom {:cols 1 :drops (array) :w 0 :h 0 :swept? false :active nil})
        !last  (atom 0)]
    (letfn [(fit []
              (let [w    (.-clientWidth canvas)
                    h    (.-clientHeight canvas)
                    cols (int (max 1 (js/Math.floor (/ w font))))]
                (set! (.-width canvas) w)
                (set! (.-height canvas) h)
                (swap! st (fn [s]
                            (cond-> (assoc s :cols cols :w w :h h
                                           :drops (into-array (repeat cols 1)))
                              ;; keep the settled thinning across resizes
                              (:swept? s) (assoc :active (matrix-active-cols cols)))))))
            (draw [now]
              ;; time-gated: skip frames until this phase's interval has passed
              ;; (intro sweep at full pace; the settled rain steps ~3x slower)
              (let [gate (if (:swept? @st) matrix-frame-ms-settled matrix-frame-ms)]
                (when (>= (- now (or @!last 0)) gate)
                  (reset! !last now)
                  ;; first sweep is done once the leading glyphs fall off the
                  ;; bottom — thin the rain to a subset of columns from here on
                  (let [{:keys [drops h]} @st]
                    (when (and (not (:swept? @st))
                               (some #(> (* % font) h) drops))
                      (swap! st assoc :swept? true
                                      :active (matrix-active-cols (:cols @st)))))
                  (let [{:keys [cols drops w h swept? active]} @st]
                    ;; fade the previous frame toward the page bg, then paint glyphs
                    (set! (.-fillStyle ctx) "rgba(13,14,17,0.10)")
                    (.fillRect ctx 0 0 w h)
                    ;; teal — matches the splash logo palette
                    (set! (.-fillStyle ctx) "#2ec7cd")
                    (set! (.-font ctx) matrix-font)
                    (dotimes [i cols]
                      (let [i (int i)]
                        (when (or (not swept?) (aget active i))
                          (let [ch (.charAt chars (js/Math.floor (* (js/Math.random) nchars)))
                                y  (* (aget drops i) font)]
                            (.fillText ctx ch (* i font) y)
                            (when (and (> y h) (> (js/Math.random) 0.975))
                              (aset drops i 0))
                            (aset drops i (inc (aget drops i)))))))))
              (swap! !matrix assoc :raf (js/requestAnimationFrame draw))))]
      (fit)
      (let [on-resize (fn [_] (fit))]
        (.addEventListener js/window "resize" on-resize)
        (swap! !matrix assoc :resize on-resize))
      (draw (js/performance.now)))))

(defn- splash
  "The matrix splash: rain, the logo, this build, and an optional one-line hint.

  Two call sites: an EMPTY transcript (`[splash segs version]`), and the launch
  state where no tab is selected at all (`[splash [] nil hint]`)."
  [segs version hint]
  (r/create-class
   {:component-did-mount
    (fn [_]
      (when-let [c @!splash-canvas]
        (start-matrix! c)))
    :component-will-unmount (fn [_] (stop-matrix!))
    :reagent-render
    (fn [segs version hint]
      (let [notes (filter #(contains? #{:snark :line} (:kind %)) segs)]
        [:div {:class "absolute inset-0 flex flex-col items-center justify-center gap-3 overflow-hidden p-6"}
         [:canvas {:ref (fn [el] (reset! !splash-canvas el))
                   :class "absolute inset-0 w-full h-full"}]
         [:div {:class "relative z-10 flex flex-col items-center gap-3 w-full max-h-full min-h-0"}
          ;; the logo yields space first (min-h-0 + shrink + explicit max-height)
          ;; so the snark line and hint below it are never clipped at the bottom.
          ;; logo.PNG, not the jpg: the splash floats this at opacity-50 over the
          ;; matrix canvas, and the jpg's flattened black background painted a
          ;; dark rectangle over the rain. The png's alpha lets the rain through
          ;; and gives rounded-xl/shadow-2xl the letters' silhouette to work with.
          [:img {:src "logo.png" :alt "grog"
                 :class "w-auto max-w-[70vw] min-h-0 shrink object-contain rounded-xl shadow-2xl opacity-50"
                 :style {:max-height "50vh"}}]
          ;; which build this is — the spine stamps it into the jar; nil when an
          ;; unstamped source tree is running, in which case show nothing.
          (when version
            [:div {:class "text-xs font-mono tracking-wide seg-snark opacity-70"} version])
          ;; THE HINT IS FOR THE NO-TAB SPLASH ONLY. An empty tab's splash has a
          ;; composer right below it, so the affordance is visible; the launch
          ;; splash is the whole window, and "nothing is selected" is a state a
          ;; user has never met here — so it says what to do instead of leaving
          ;; them looking at rain.
          (when (seq (str hint))
            [:div {:class "text-center text-[0.72rem] text-slate-500 max-w-md"} (str hint)])
          (when (seq notes)
            [:div {:class "flex flex-col items-center gap-1 max-w-3xl max-h-[22vh] overflow-y-auto min-h-0"}
             (for [[i s] (map-indexed vector notes)]
               ^{:key i} [:div {:class "text-center text-sm italic seg-snark"} (:text s)])])]]))}))

(defn- transcript [sid]
  (r/create-class
   {:component-did-mount
    ;; A freshly-mounted transcript (a new tab, or a switch to another project)
    ;; starts pinned to the bottom — a session you just opened should show the
    ;; latest output, not wherever the previous tab happened to be scrolled.
    (fn [_] (reset! !follow? true))
    :reagent-render
    (fn [sid]
      (r/after-render scroll-end!)
      (let [s @(rf/subscribe [:sess sid])
            segs (:transcript s)]
        ;; PERF: the WHOLE transcript is rebuilt on a switch (the shell keys it
        ;; on the active id), so this mark is WHEN the render began and `n=` is
        ;; how many segments it has to build. The Markdown half is accumulated
        ;; by `md->hiccup`/`md-linkify` (see `segment-view`), and `rendered!`
        ;; closes the trace after the browser has had the frame — so the total
        ;; includes React's commit, layout and paint, which are not in ANY span
        ;; measured here.
        ;; `active?` FIRST on both: this render runs on every streamed delta,
        ;; and an instrumentation that allocated a string and queued a callback
        ;; on every delta would be measuring its own overhead.
        (when (perf/active?)
          (perf/mark! (str "transcript-render n=" (count segs)))
          (r/after-render perf/rendered!))
        [:div {:class "relative flex-1 min-h-0"}
         [:div {:ref (fn [el] (reset! !scroll-el el))
                :on-scroll on-scroll!
                ;; the reader taking over must CANCEL our tween — the browser
                ;; used to do this for a native smooth scroll; a hand-rolled one
                ;; would otherwise fight the wheel/scrollbar for its duration.
                :on-wheel (fn [_] (stop-pin!))
                :on-mouse-down (fn [_] (stop-pin!))
                :on-touch-start (fn [_] (stop-pin!))
                :class "absolute inset-0 overflow-y-auto px-6 py-4 space-y-3"}
          (if (has-messages? segs)
            (for [[i seg] (map-indexed vector segs)]
              ^{:key i} [segment-view sid seg])
            [splash segs (:version s) nil])]
         ;; Only while the reader is scrolled away from the bottom: a one-click
         ;; way back, and a signal that new output has landed below.
         (when-not @!follow?
           [:button {:on-click (fn [_] (reset! !follow? true) (scroll-end!))
                     :title "Jump to the newest output"
                     :class "absolute bottom-4 right-4 z-10 px-3 py-1.5 rounded-full bg-sky-500 text-slate-950 text-xs font-medium shadow-lg"}
            "↓ Jump to latest"])]))}))

;; --- ONE SESSION ROW: what a tab used to be ---------------------------------
;;
;; THE STRIP IS GONE — the project rail is the navigation now (see `sidebar`),
;; and a session is a row under its project rather than a tab above the
;; transcript. What is left here is the ROW SHAPE: a state dot, a label, a state
;; word — the same vocabulary the rail's session rows use, so the two cannot say
;; different things about the same session.
;;
;; `tabs-dialog` still uses this (it is THIS WINDOW's ordered tab set, at any
;; width), and it is the one place the old "no tab may ever be unreachable"
;; promise still applies: the dialog shows every open session whatever the
;; window's width.
;;
;; `tab-max-w`/`tab-min-w` are kept for that row's bounded width — their names
;; are the tab strip's, which is where the row was drawn when it was a tab.

(def ^:private tab-max-w "max-w-[11rem]")
(def ^:private tab-min-w "min-w-[4.5rem]")

(defn- tab-state
  "The one word for a tab's dot, derived in ONE place so the strip and the tab
  list can never disagree about what a session is doing. Precedence is the order
  a human cares about: a question outranks work in flight, which outranks a
  finished turn waiting on you."
  [pending sessions id]
  (cond
    ;; `pending` is BOTH sets — questions and approvals — because either one
    ;; means "this tab is blocked on you". Which dialog it is is the dot's
    ;; colour (`tab-dot-class`), not a different state.
    (contains? pending id)              :question
    (get-in sessions [id :waiting?])    :waiting
    (get-in sessions [id :running?])    :streaming
    (get-in sessions [id :your-turn?])  :your-turn
    (get-in sessions [id :asleep?])     :asleep
    :else                               :idle))

(defn- tab-dot-class
  "Colour for a state. Kept beside `tab-state` so a new state cannot be added to
  one and forgotten in the other (which is how a tab ends up with no dot at all)."
  [state]
  (str "w-2 h-2 rounded-full shrink-0 "
       (case state
         :question  "bg-amber-600 animate-pulse"
         ;; violet = sent, but no output yet
         :waiting   "bg-fuchsia-400 animate-pulse"
         :streaming "bg-sky-400 animate-pulse"
         ;; bright, static amber = finished, needs a human. Deliberately the ONE
         ;; state that does not pulse: the blink means "still working", and a
         ;; finished turn that keeps blinking for hours is a mouse on a wheel in
         ;; an empty room.
         :your-turn "bg-amber-300"
         ;; ASLEEP = restored from disk, no live session. A hollow ring, not a
         ;; filled dot: there is nothing running to fill it. Deliberately NOT
         ;; pulsing — it is not waiting on anything.
         :asleep    "bg-transparent border border-slate-500"
         "bg-emerald-500/50")))

;; --- THE WORKING-SET STRIP ------------------------------------------------
;;
;; One row of the few sessions you are bouncing between, with the state dot on
;; each so you can MONITOR them without switching to them. Click a chip to switch,
;; a dot tells you which one is working, which wants you, which is asleep — the
;; same words the rail and the tab list use, so there is one vocabulary for
;; state and no second thing to learn.
;;
;; IT IS THE SHORTCUT, not the navigation. The rail is still the tree and still
;; the place you find things; the strip is the handful you are IN, and it is the
;; only thing that gives one key to go to the next and one digit to jump.
;; A chip for a session that is closed in this window is still a chip: `:select-tab`
;; wakes/resumes it by id, which is exactly what a click in the rail does.
;;
;; Hidden when the set has fewer than two — one chip is not a shortlist, and a
;; single chip that says the thing you are already looking at is a row of noise.

(defn working-set-strip
  "PUBLIC so the offline renderer test can render it: the strip is a claim
  about LAYOUT (a chip per session with its dot, hidden when the set has
  fewer than two), and a claim about layout cannot be made by a test on events."
  []
  (let [ws @(rf/subscribe [:working-set])
        sessions @(rf/subscribe [:sessions])
        session-list @(rf/subscribe [:session-list])
        active @(rf/subscribe [:active])
        pending (into @(rf/subscribe [:pending-questions])
                      @(rf/subscribe [:pending-approvals]))]
    (when (> (count ws) 1)
      ;; NO LABEL. "working set" was a caption for a row whose CONTENT says it
      ;; — a handful of chips with a dot and a digit each is a shortlist, and a
      ;; heading over it is a word taking the width of a chip to say what the
      ;; row obviously is. The strip is also the only thing that has one; the
      ;; rail's sections are headed and the status bar is not.
      [:div {:class "flex items-center gap-1 px-3 py-1 border-b border-slate-800 bg-slate-900/40 text-[0.7rem] overflow-x-auto shrink-0"}
       (for [[i id] (map-indexed vector ws)]
         (let [ses (or (get sessions id)
                       ;; a session with NO tab here: the spine's list is
                       ;; where its project and liveness come from, so the
                       ;; chip can still say which one it is and load it.
                       (first (filter #(= id (str (:id %))) (or session-list []))))
               st (tab-state pending sessions id)
               here? (= id active)
               ;; the label is the project's name — what the row shows — or the
               ;; id tail when neither list knows it
               label (or (:project ses) (str id))
               lu (:last-user ses)]
           ^{:key id}
           [:button {:class (str "flex items-center gap-1.5 px-2 py-0.5 rounded shrink-0 "
                                 "max-w-[12rem] "
                                 (if here?
                                   "bg-sky-500/20 text-sky-200 border border-sky-500/40"
                                   "bg-slate-800/60 text-slate-300 hover:bg-slate-800 border border-transparent"))
                     :title (str label (when lu (str " — " lu))
                                 (str " (" (inc i) ")") " — click to switch (Ctrl+" (inc i) ")")
                     :on-click #(rf/dispatch [:working-set-goto id (:project ses)
                                              (boolean (:live? ses))])}
            [:span {:class (tab-dot-class st)}]
            [:span {:class "truncate"} label]
            ;; the number is the jump key — one digit, the same fact the title
            ;; carries, so the shortcut is visible where you would use it
            (when (< i 9)
              [:span {:class "text-[0.58rem] text-slate-600 shrink-0"} (str (inc i))])]))])))

(defn- tab-title
  "The hover tooltip for a tab: what the state MEANS, not just its name."
  [state]
  (case state
    ;; A question does NOT raise or focus the window — the tab just turns BROWN,
    ;; so say that rather than implying it did.
    :question  "Answer needed — open this tab to answer (focus was not stolen)"
    :waiting   "Waiting on the model…"
    :streaming "Streaming"
    :asleep    "Restored from disk — not connected. Sending a prompt wakes it."
    :your-turn "Your turn — the model finished here and is waiting for you"
    "Idle"))

(defn- tab-view
  "ONE tab. `compact?` renders the strip form (bounded width, truncating label);
  the tab LIST renders the same component with `compact?` false so it can use the
  full width of the dialog row. Same component, so the two can never disagree
  about a colour or a dot."
  [id {:keys [active pending sessions compact?]}]
  (let [state (tab-state pending sessions id)]
    [:div {:on-click #(rf/dispatch [:select-tab id])
           :title (str (get-in sessions [id :project]) " — " (tab-title state))
           :class (str "group flex items-center gap-2 px-3 py-2 text-sm cursor-pointer "
                       (if compact?
                         (str "rounded-t-md " tab-max-w " " tab-min-w " shrink")
                         "w-full rounded-md")
                       " "
                       ;; the DONE tab is tinted like the active one (bordered,
                       ;; light text) because it asks for the same thing — look
                       ;; at me — while the DOT carries which of the two it is.
                       (cond
                         (= :question state)  "bg-amber-800/30 border border-amber-700/70 border-b-0 text-amber-100"
                         (= id active)        "bg-sky-500/15 border border-sky-500/40 border-b-0 text-sky-200"
                         (= :your-turn state) "bg-emerald-500/15 border border-emerald-500/40 border-b-0 text-emerald-200"
                         :else                "text-slate-400 hover:bg-slate-800"))}
     [:span {:class (tab-dot-class state)}]
     ;; THE LABEL TRUNCATES, and it does so with `truncate` (overflow:hidden +
     ;; text-overflow:ellipsis + nowrap) rather than by cutting the string in
     ;; CLJS: the browser knows the pixel width, we do not, and a hand-rolled
     ;; `subs` would either waste space or clip a name that just fit.
     [:span {:class "truncate"} (get-in sessions [id :project])]
     (when (= :question state)
       [:span {:class "px-1 rounded bg-amber-700/40 text-[0.64rem] text-amber-100 shrink-0"} "?"])
     ;; THE CLOSE BUTTON IS ALWAYS PRESENT, not hover-only: a touchpad user has
     ;; no hover, and `opacity-0` on a control you cannot see is the same as no
     ;; control.
     [:span {:class (str "ml-1 shrink-0 text-slate-500 hover:text-rose-300 "
                         (if compact? "opacity-40 group-hover:opacity-100" "opacity-60"))
             :title (str "Close " (get-in sessions [id :project])
                         " — the conversation is kept, Ctrl+Shift+S to reopen")
             :on-click (fn [e] (.stopPropagation e)
                         (rf/dispatch [:close-active id]))} "✕"]]))

;; --- the log pane (toolbar toggle) -------------------------------------------
;;
;; grog writes ONE log per client RUN — `~/grog.<pid>.log`, holding the client's
;; own lines, the spine's stderr and the renderer's console — so "the project's
;; log" is a FILTER over that one stream, not a different file. The spine tags
;; each session's lines `[<session-id>]` (see grog.chat/session-tag, called on
;; every per-session diagnostic), using the same id the renderer keys its
;; sessions by — the server's `:sessionId` — which is what makes the filter exact
;; rather than a guess at a project name. Anything untagged is client/global and
;; is always shown: a line we cannot place is kept, because hiding a diagnostic
;; that turns out to matter is worse than showing one that does not.
;;
;; That tag's ORIGINAL emitter was `grog.eca/connect!`; ECA was deleted when
;; grog's own agent loop replaced it, and the filter then matched nothing at all
;; (silently — a dead filter looks like a working one). scripts/session-tag-test.clj
;; pins it now.

(rf/reg-sub :log-open? (fn [db _] (:log-open? db)))
(rf/reg-sub :log-lines (fn [db _] (:log-lines db)))
(rf/reg-sub :log-path (fn [db _] (:log-path db)))
(rf/reg-sub :log-scope (fn [db _] (:log-scope db)))

(def ^:private log-max-lines 400)

(defonce ^:private !log-el (atom nil))
(defonce ^:private !log-follow? (atom true))

(defn- log-foreign?
  "True when `line` belongs to an open session that is NOT the active one — the
  only lines the project scope hides."
  [line active others]
  (boolean (some (fn [sid] (str/includes? line (str "[" sid "]")))
                 (remove #(= active %) others))))

(defn- log-on-scroll! [e]
  (let [el (.-currentTarget e)]
    ;; slack, so our own scrollTop write (rounded by the browser) cannot flip
    ;; follow off and on again on every line
    (reset! !log-follow? (>= (.-scrollTop el) (- (.-scrollHeight el) (.-clientHeight el) 24)))))

(defn- log-follow! []
  (when-let [el @!log-el]
    (when @!log-follow? (set! (.-scrollTop el) (.-scrollHeight el)))))

(defn- log-subscribe!
  "Turn the main process's log feed on/off. The invoke hands back the current
  tail, so a pane that opens never starts empty. Persisted like font-size: having
  asked for the log once, a developer expects it there next launch."
  [on?]
  (try (.setItem (.-localStorage js/window) "grog-web.log-open" (if on? "1" "0"))
       (catch :default _ nil))
  (when-let [api js/window.grogAPI]
    (-> (.logSubscribe api on?)
        (.then (fn [r]
                 (when r
                   (rf/dispatch [:log-tail (.-path r)
                                 (vec (array-seq (or (.-lines r) #js [])))])))))))

(rf/reg-event-db
 :log-tail
 (fn [db [_ path lines]]
   (assoc db :log-path path
          :log-lines (vec (take-last log-max-lines (or lines []))))))

(rf/reg-event-db
 :log-line
 (fn [db [_ line]]
   (if-not (:log-open? db)
     db  ; closed: the tail is re-fetched when it opens, so dropping is free
     (let [ls (conj (vec (:log-lines db)) line)]
       (assoc db :log-lines (if (> (count ls) log-max-lines)
                              (subvec ls (- (count ls) log-max-lines))
                              ls))))))

(rf/reg-event-db :log-clear (fn [db _] (assoc db :log-lines [])))
(rf/reg-event-db :set-log-scope (fn [db [_ scope]] (assoc db :log-scope scope)))

(rf/reg-event-fx
 :toggle-log
 (fn [{:keys [db]} _]
   (let [on? (not (:log-open? db))]
     ;; starting/stopping the feed is the main process's business — this only
     ;; flips the flag
     (log-subscribe! on?)
     {:db (assoc db :log-open? on?)})))

(defn- log-pane []
  (let [open?    @(rf/subscribe [:log-open?])
        lines    @(rf/subscribe [:log-lines])
        lpath    @(rf/subscribe [:log-path])
        scope    @(rf/subscribe [:log-scope])
        active   @(rf/subscribe [:active])
        sessions @(rf/subscribe [:sessions])
        project  (get-in sessions [active :project])
        shown    (if (= :all scope)
                   lines
                   (remove #(log-foreign? % active (keys sessions)) lines))]
    (when open?
      ;; PASS the fn, don't call it. `(r/after-render (f))` calls f immediately and
      ;; enqueues its RETURN value — nil here — which reagent asserts on
      ;; ("Enqueued function must not be nil") and which takes the whole renderer
      ;; down. The transcript's `(r/after-render scroll-end!)` next door is the
      ;; pattern; keeping the two visually identical is the point.
      (r/after-render log-follow!)
      [:div {:class "shrink-0 rounded-md border border-slate-700 bg-[#0b0c0f] overflow-hidden"}
       [:div {:class "flex items-center gap-2 px-2 py-1 border-b border-slate-800 text-[0.64rem] text-slate-500"}
        [:span {:class "font-medium text-slate-300"} "log"]
        [:button {:title (if (= :all scope)
                           "Showing every session — click for this one only"
                           "This session, plus client/global lines — click for all")
                  :class (str "px-1.5 rounded border "
                              (if (= :all scope)
                                "border-slate-700 text-slate-400"
                                "border-sky-500/50 text-sky-200"))
                  :on-click #(rf/dispatch [:set-log-scope (if (= :all scope) :project :all)])}
         (if (= :all scope) "all" (or project "this"))]
        [:span {:class "flex-1 truncate font-mono text-slate-600"} (or lpath "")]
        [:button {:title "Open the log file itself" :class "hover:text-sky-300"
                  :on-click #(when lpath (js/window.grogAPI.openPath lpath))} "↗"]
        [:button {:title "Clear this pane — the file keeps everything" :class "hover:text-sky-300"
                  :on-click #(rf/dispatch [:log-clear])} "⌫"]
        [:button {:title "Hide — the log keeps being written" :class "hover:text-rose-300"
                  :on-click #(rf/dispatch [:toggle-log])} "✕"]]
       [:div {:ref (fn [el] (reset! !log-el el))
              :on-scroll log-on-scroll!
              :class "h-40 overflow-y-auto px-2 py-1 font-mono text-[0.64rem] leading-snug text-slate-400 whitespace-pre-wrap break-all"}
        (if (seq shown)
          (for [[i l] (map-indexed vector shown)]
            ^{:key i} [:div l])
          [:div {:class "text-slate-600"} "(nothing yet — the pane follows the log as it lands)"])]])))

(defn- icon-svg
  "One icon, as an inline SVG.

  WHY A PICTURE AND NOT A WORD. A word on a button is as wide as the word,
  and three words stacked beside the box (`Send` / `Stop` / `📎`) were a column
  of text wider than the box's own left edge — which reads as a menu, not as
  the prompt's controls. An icon is the same size in every language and takes
  a third of the width, so the box gets the room the user is typing into.

  A PATH, not an image file: it inherits `currentColor`, so the button's state
  (disabled, hovered, the accent on Send) colours it without a second asset.
  `stroke-linecap`/`stroke-linejoin` round the ends — the difference between
  an icon and a diagram.

  `title` on the BUTTON still says the whole sentence and the key: an icon is
  discoverable by hover, and the word is what makes it findable by name."
  [path & {:keys [size filled?]}]
  [:svg {:viewBox "0 0 24 24" :width (or size 16) :height (or size 16)
         :fill (if filled? "currentColor" "none")
         :stroke "currentColor" :stroke-width (if filled? 0 1.8)
         :stroke-linecap "round" :stroke-linejoin "round"
         :class "shrink-0" :aria-hidden "true"}
   [:path {:d path}]])

;; The three paths: an arrow UP (send), a filled SQUARE (stop), and a
;; PAPERCLIP (attach — the one that was already a picture as the emoji).
(def ^:private icon-send-path
  "M12 19V5M5 12l7-7 7 7")

(def ^:private icon-stop-square
  "M7 7h10v10H7z")

(def ^:private icon-attach-paperclip
  "M21 12.5l-8.6 8.6a5 5 0 0 1-7.1-7.1l8.6-8.6a3.4 3.4 0 0 1 4.8 4.8l-8.6 8.6a1.8 1.8 0 0 1-2.5-2.5l7.9-7.9")

(defn- prompt-actions
  "The COMPOSER'S OWN actions: Send, Stop, attach — one row, beside the box.

  This is what is left of the toolbar. It was eight `px-3 py-1.5` buttons in a
  row above the composer, which wrapped at narrow widths and took a whole line
  of the conversation's height. Everything that was a TOOL is now a 12px glyph
  in the rail's header (`sidebar`); what remains is what belongs beside the box
  that sends: the prompt's own actions.

  THE THREE ARE PICTURES, NOT WORDS. Three stacked words beside the box were
  wider than the box's own left edge and read as a menu of text, not as the
  prompt's controls; a word is a different width in every language, and `📎`
  was already a picture while `Send` and `Stop` were not. The glyph is the
  same size in all of them, and the TITLE still says the sentence and the
  key — an icon is found by hover, the word is what makes it findable by name."
  []
  (let [active @(rf/subscribe [:active])
        sess (get-in @(rf/subscribe [:sessions]) [active])
        running? (:running? sess)]
    [:div {:class "flex flex-col gap-1 shrink-0"}
     [:button {:disabled (not active)
               :title (str "Send (" (send-key-label @(rf/subscribe [:enter-sends?])) ")")
               :aria-label "Send"
               :class "px-2 py-1 rounded-md bg-sky-500 text-slate-950 disabled:opacity-40 flex items-center justify-center"
               :on-click #(rf/dispatch [:send])}
      [icon-svg icon-send-path]]
     [:button {:disabled (not running?)
               :title "Stop the running turn"
               :aria-label "Stop"
               :class "px-2 py-1 rounded-md bg-slate-800 border border-slate-700 text-slate-300 disabled:opacity-40 flex items-center justify-center"
               :on-click #(rf/dispatch [:stop])}
      [icon-svg icon-stop-square :filled? true]]
     [:button {:disabled (not active)
               :title "Attach files — or paste / drop an image"
               :aria-label "Attach"
               :class "px-2 py-1 rounded-md bg-slate-800 border border-slate-700 text-slate-300 disabled:opacity-40 flex items-center justify-center"
               :on-click #(rf/dispatch [:attach-pick])}
      [icon-svg icon-attach-paperclip]]]))

(defn- composer []
  (let [txt @(rf/subscribe [:input]) active @(rf/subscribe [:active])
        atts (or @(rf/subscribe [:attachments]) [])
        enter-sends? @(rf/subscribe [:enter-sends?])]
    [:div {:class "border-t border-slate-700 bg-slate-900/50 p-3 space-y-2"
           ;; drop files/images anywhere on the composer: a file → its absolute
           ;; path (ECA reads it), an image with no path → inline bytes
           :on-drag-over (fn [e] (.preventDefault e))
           :on-drop
           (fn [e]
             (.preventDefault e)
             (doseq [f (array-seq (.. e -dataTransfer -files))]
               (let [p (js/window.grogAPI.pathForFile f)]
                 (if (seq (str p))
                   (rf/dispatch [:attach-files [p]])
                   (when (str/starts-with? (str (.-type f)) "image/")
                     (attach-image-bytes! f))))))}
     [log-pane]
     (when (seq atts)
       (into [:div {:class "flex flex-wrap gap-2"}]
             (for [[i a] (map-indexed vector atts)]
               ^{:key i}
               [:div {:class "flex items-center gap-1 rounded-md border border-slate-700 bg-slate-800 px-2 py-1 text-[0.7rem] text-slate-300"}
                (if (= :image (:kind a))
                  [:img {:src (str "data:" (:media_type a) ";base64," (:base64 a))
                         :alt "attachment" :class "h-8 w-8 object-cover rounded"}]
                  [:span {:class "font-mono max-w-[16rem] truncate"}
                   (str "📄 " (last (str/split (str (:path a)) #"[/\\]")) )])
                [:button {:title "remove" :class "ml-1 text-slate-400 hover:text-rose-300"
                          :on-click #(rf/dispatch [:attach-remove i])} "✕"]])))
     ;; THE IMAGE IS SENT — so say that, and do not pretend to know more.
     ;;
     ;; This used to be a VISION CAPABILITY WARNING, reading `:vision?` — which
     ;; nothing ever set once ECA was removed (`grog.models/vision-for` still has
     ;; no caller), so the check always fell to its "unknown" branch and printed
     ;; a grey "images only reach models with image input (vision)" next to an
     ;; attached image, whatever the model was. A user with a vision model read
     ;; that as grog refusing the image, which is the opposite of what happens:
     ;; the image DOES go (see `grog.agent.loop/user-message`), and a model that
     ;; cannot take it answers with its own 400 rather than silently ignoring it.
     ;;
     ;; So this is a STATEMENT OF FACT now, not a guess about the model: the
     ;; image is in the prompt. If a capability source is ever wired back, this
     ;; is where it belongs — but a warning that is always wrong is worse than
     ;; none, because it trains the reader to ignore the line.
     (when (some #(= :image (:kind %)) atts)
       [:div {:class "text-[0.7rem] text-slate-500"}
        "the image is sent with this prompt as an image block"])
     [:div {:class "flex items-stretch gap-2"}
      [:textarea {:id "grog-composer" :rows 3 :value txt
                 ;; THE PLACEHOLDER SAYS ONE THING: what you type here.
                 ;; It was `Ctrl+Enter sends · Enter newline · paste or drop
                 ;; an image` — two of those are on the line UNDER the box
                 ;; already, and a placeholder that is a keyboard reference is
                 ;; a placeholder nobody sees (it vanishes on the first
                 ;; keystroke). The binding belongs on the hint line, which
                 ;; does not vanish; this is what the empty box is for.
                 :placeholder "Ask grog anything…"
                 :disabled (not active)
                 :on-change #(rf/dispatch [:input (.. % -target -value)])
                 ;; THE SEND KEY, from the setting. `send-key?` is the single
                 ;; source of truth and Shift+Enter is always a newline, so this
                 ;; handler needs no second branch: not sending leaves the
                 ;; textarea's default behaviour (insert the newline) intact.
                 :on-key-down #(when (send-key? enter-sends? %)
                                 (.preventDefault %) (rf/dispatch [:send]))
                 ;; paste an image straight from the clipboard
                 :on-paste
                 (fn [e]
                   (let [imgs (->> (array-seq (.. e -clipboardData -items))
                                   (filter #(str/starts-with? (str (.-type %)) "image/")))]
                     (when (seq imgs)
                       (.preventDefault e)
                       (doseq [it imgs] (attach-image-bytes! (.getAsFile it))))))
                 :class "flex-1 min-w-0 rounded-md bg-[#121212] border border-slate-700 px-3 py-2 text-sm text-slate-200 outline-none focus:border-sky-500"}]
      [prompt-actions]]
     ;; THE HINT LINE IS THE ONE THING YOU CANNOT GUESS. It was nineteen
     ;; words — `/clear · /yolo · 📎 attach · paste an image · Ctrl+Shift+Space
     ;; voice` — and half of them were on a button an inch above it, in the rail,
     ;; or in `/help` where every key already has a line. A hint that repeats
     ;; the screen is a line that stops being read.
     ;;
     ;; What is left is the ONE binding that changes (the send key, which is a
     ;; setting), the one escape hatch you cannot guess (Shift+Enter is always a
     ;; newline), and a pointer to `/help` for the rest. Each appears ONCE:
     ;; the placeholder says what the box is for, this says how to drive it.
     [:div {:class "text-[0.7rem] text-slate-500"}
      (str (send-key-label enter-sends?) " sends · "
           "Shift+Enter newline · /help for every key")]]))

(defn- endpoint-short
  "The endpoint as it should be READ in a status bar: the scheme stripped, because
  `https://` is identical on every remote host and the host + path is what
  identifies the thing. `http://localhost:8081/v1` -> `localhost:8081/v1`.

  Nothing else is shortened. The whole reason this field is in the bar is
  diagnosability, and a truncated host is a URL you cannot diagnose from — the
  tooltip carries the original, scheme and all."
  [u]
  (str/replace (str u) #"(?i)^https?://" ""))

(defn status-bar
  "PUBLIC so its LAYOUT can be rendered and checked rather than believed — the
  fixed single-row shape is what stops the bar jumping between one and two lines,
  and a claim about height is not something a test on events can make.
  See `grog-web.renderer-test`."
  []
  (let [pending (into @(rf/subscribe [:pending-questions])
                     @(rf/subscribe [:pending-approvals]))
        connected? @(rf/subscribe [:connected?])
        active @(rf/subscribe [:active])
        sess (get-in @(rf/subscribe [:sessions]) [active])
        name-of (fn [id] (get-in @(rf/subscribe [:sessions]) [id :project]))]
    ;; ONE ROW, ALWAYS. It was two (identity above, numbers below) to stop the
    ;; bar changing height — and a second row is the space a bar that never
    ;; changes height should not spend. What the height needs is `truncate` on
    ;; every field and `shrink-0` on the short ones, which is what this row
    ;; carries: one line, `whitespace-nowrap`, never wrapping, and the MODEL on
    ;; the left (it is the thing you read first and the one you change) with
    ;; the numbers grouped on the right.
    ;;
    ;; A COUNT of the rows is what `grog-web.renderer-test` asserts (it must
    ;; never change between states), so nothing added here may wrap or be a
    ;; conditional second row: a field that appears mid-turn (the rate, the
    ;; estimate) changes what is ON the row, not how many there are.
    ;; `space-x-2` rather than `gap-2`: this element IS the row, not a row
    ;; INSIDE a container — the test that counts the bar's rows matches
    ;; `flex items-center gap-` and would count the bar itself as a second
    ;; one. The numbers group uses `space-x-3` for the same reason.
    [:div {:class "flex items-center space-x-2 px-4 py-1.5 bg-slate-900 border-t border-slate-700 text-[0.7rem] text-slate-400 whitespace-nowrap overflow-hidden"}

     ;; LEFT: THE MODEL — the thing you read first, and the one you change.
     ;; The endpoint is the fact that explains it (the same id on two hosts is
     ;; two models), so it is the smaller, greyer text just before the name.
     (when (and sess (:url sess))
       [:span {:class "font-mono text-slate-600 truncate max-w-[10rem] shrink min-w-0"
               :title (str (:url sess))}
        (endpoint-short (:url sess))])
     (when sess
       [:span {:class "cursor-pointer hover:underline text-sky-300 truncate shrink min-w-0 flex-1"
               :title "the model this session runs · click to choose another (Ctrl+M, or type /model)"
               :on-click #(rf/dispatch [:dialog-open :models ""])}
        (let [nm (:model-choice sess)]
          (if nm (str nm " · " (or (:model sess) "?")) (or (:model sess) "?")))])

     ;; A BLOCKED TURN is the one thing in this bar that may not be missed, so
     ;; it is amber and `shrink-0`: a question waiting is more important than
     ;; a number that can be cut off.
     (when (seq pending)
       [:span {:class "px-1.5 py-0.5 rounded bg-amber-500/20 text-amber-300 border border-amber-500/40 shrink-0 truncate"}
        (str "⚠ question pending · " (str/join ", " (map name-of pending)))])

     ;; trust is a property of what this session is ALLOWED to do, not a number.
     (when sess
       [:span {:class (str "shrink-0 " (if (:trust sess) "text-amber-300" "text-slate-500"))}
        (if (:trust sess) "YOLO ON" "trust off")])

     ;; THE RIGHT-HAND GROUP: the numbers, right-justified, and the whole group
     ;; is `ml-auto shrink-0` — the model takes the width that is left (it is
     ;; `flex-1` above), and these keep their own size, truncating nothing.
     ;; `space-x-3`, not `gap-3`: this is the numbers GROUP inside the row,
     ;; not a second row. The status bar's own class is `flex items-center
     ;; gap-2`, and a nested `flex items-center gap-` div would read as
     ;; another row in the test that counts them (it did).
     [:div {:class "ml-auto flex items-center space-x-3 shrink-0"}

      ;; STATE — the word for what the model is doing, which is what a reader
      ;; glances at to answer "is it still going?".
      (when sess
        (let [r? (:running? sess) w? (:waiting? sess)]
          [:span {:class (str "shrink-0 "
                              (cond w? "text-fuchsia-300" r? "text-sky-300" :else "text-slate-500"))}
           (cond w? "◌ waiting" r? "● streaming" :else "idle")]))

      ;; THE SESSION'S TOKEN TOTAL IS ALWAYS VISIBLE. It is a RUNNING total,
      ;; so it is meaningful in every state; the in-flight estimate is folded in
      ;; (`~` marks the estimated part) so a fresh conversation does not read
      ;; `0 tok` while 1200 tokens are streaming out of the model.
      (let [est (second (or (live-rate active) [nil nil]))]
        [:span {:key (:usage-tick sess 0)
                :class "usage-flash shrink-0"
                :title (if est
                         (str "session tokens · cost — " (:sessionTokens (:usage sess) 0)
                              " measured, plus ~" est " estimated for this turn at ~"
                              chars-per-token " chars/token; the measured figure replaces "
                              "it when the turn ends")
                         "session tokens · cost")}
         (usage-text (:usage sess) est)])

      ;; THE CONTEXT WIDGET: one bar, one scale — the prompt about to be POSTed
      ;; now, and a 1px tick at the immediately preceding request's size. Both
      ;; in the status bar's own text colour family: a change in SIZE is a
      ;; direction, not a budget state, so nothing here is red or green.
      (when-let [{:keys [limit tokens baseline current-pct baseline-pct direction]}
                 (context-graph (:usage sess))]
        [:div {:class "shrink-0 w-16"
               :title (str "context window — now ~" tokens " tokens ("
                           current-pct "% of " limit "); previous step ~"
                           baseline " tokens (" baseline-pct "%). "
                           (case direction
                             :up "increased since the previous step"
                             :down "decreased since the previous step"
                             :same "unchanged since the previous step"
                             "no previous-step baseline yet"))}
         [:div {:class "relative h-1 w-full rounded bg-slate-800 overflow-hidden"}
          [:div {:class "h-full w-full rounded bg-slate-400"
                 :style {:width (str current-pct "%")}}]
          (when (pos? baseline-pct)
            [:div {:class "absolute top-0 h-full w-px bg-slate-200 z-10"
                   :style {:left (str baseline-pct "%")
                           :transform "translateX(-50%)"}}])]])

      ;; THE LIVE RATE — only while generating (a rate left up afterwards
      ;; describes something that has stopped). `t/s`, not `tok/s`: it sits
      ;; beside the total and the unit is unambiguous there.
      (when (and sess (:running? sess))
        (let [r (live-rate active)]
          (when r
            (let [[tps _] r]
              [:span {:class "text-sky-300 shrink-0"
                      :style {:font-variant-numeric "tabular-nums"}
                      :title (str "live generation rate — estimated from streamed characters "
                                  "at ~" chars-per-token " chars/token, over the last "
                                  (quot rate-window-ms 1000) "s of GENERATION time "
                                  "(pauses and prefill excluded). The measured figure arrives "
                                  "in the transcript when the step ends.")}
               (str "⚡" (if (>= tps 100) (js/Math.round tps) (.toFixed tps 1)) " t/s")]))))]]))

(defn banner
  "PUBLIC so its WORDING can be rendered and checked rather than believed (the
  same reason `status-bar` is): 'detached' and 'not reachable' are different
  states with different advice, and only the rendered text says which one a user
  actually reads."
  []
  ;; `or`, not two `when`s: a `defn` body returns only its LAST form, so the
  ;; detached banner was rendered and then discarded (the renderer test rendered
  ;; `banner` while detached and got "").
  (or (when @(rf/subscribe [:detached?])
    ;; DETACHED, on purpose: the spine is running and this window is off it.
    ;; Saying "not reachable … start it with grog-server" here would tell the
    ;; user to start a spine that is already running.
    [:div {:class "mx-4 mt-3 px-3 py-2 rounded-md bg-sky-500/10 border border-sky-500/40 text-sky-200 text-xs flex items-center gap-3"}
     "This window is detached from the spine — your sessions and turns keep running."
     [:button {:class "ml-auto px-2 py-1 rounded bg-slate-800 border border-slate-700 text-slate-200"
               :on-click #(rf/dispatch [:spine-reattach])} "reattach"]])
  (when (and (not @(rf/subscribe [:detached?]))
             (not @(rf/subscribe [:connected?])))
    (let [r @(rf/subscribe [:retry])
          att (:attempts r)
          nra (:nextRetryAt r)
          secs (when (and nra (pos? nra))
                 (max 1 (int (/ (- nra (.now js/Date)) 1000))))]
      [:div {:class "mx-4 mt-3 px-3 py-2 rounded-md bg-rose-500/15 border border-rose-500/40 text-rose-200 text-xs"}
       (str "⚠ grog spine not reachable at " @(rf/subscribe [:socket-path])
            (when (and att (pos? att))
              (str " — reconnecting (attempt " att (when secs (str ", next in ~" secs "s")) ")…"))
            ;; THE SPINE STANDS ALONE, so "start the daemon" is now the honest
            ;; advice: the app is a client, and a client that finds no spine
            ;; says how to start one instead of silently owning a private one.
            " The spine runs on its own — start it with `grog-server` or "
            "`systemctl --user start grog-server`, and this window attaches "
            "(retries back off to 30s).")]))))

(defn- overlay [& body]
  ;; `into`, not `body`: passing the varargs SEQ as a child makes React warn
  ;; "every element in a seq should have a unique :key" on every dialog render,
  ;; for a child list that is written out longhand and can never reorder.
  ;; `into` splices the body elements in as POSITIONAL children, which is what
  ;; they already are, and the warning goes away for every dialog at once.
  (into [:div {:class "fixed inset-0 z-50 bg-black/60 flex items-center justify-center"}]
        body))

(defn- approval-dialog []
  (let [focused @(rf/subscribe [:focused]) active @(rf/subscribe [:active])
        sess (get-in @(rf/subscribe [:sessions]) [active])]
    (when (and focused active (:pending-approval sess))
      (let [a (:pending-approval sess) sid active
            confirming? (= (:approval-confirm-reject @(rf/subscribe [:db]))
                           (str (:id a)))
            ans (fn [d] (rf/dispatch [:answer-approval sid (:id a) d]))]
        [overlay
         [:div {:class "card rounded-xl shadow-2xl p-4 space-y-3 w-[620px]"}
          [:div {:class "text-slate-200 text-sm font-medium"} "🔧 Tool approval requested"]
          [:div {:class "text-slate-300 text-sm"} (str (:name a))]
          (when (:summary a) [:div {:class "text-xs text-slate-400"} (:summary a)])
          [:pre {:class "text-xs text-slate-400 bg-black/30 rounded p-2 overflow-auto max-h-40"}
           (pr-str (:args a))]
          [:div {:class "flex gap-2 justify-end text-sm"}
           ;; REJECTING IS A DELIBERATE ACT, NOT THE ABSENCE OF ONE.
           ;;
           ;; It used to be one click to the LEFT of Approve, and one Escape
           ;; away - so the DEFAULT of that row was a rejection: a mis-click or a
           ;; reflex dismissal told the model the user had refused the tool. A
           ;; refusal does not merely cost time (the way declining a question
           ;; does): it CHANGES what the turn does next, so it must not be the
           ;; easy thing to hit by accident. Escape now does nothing (see
           ;; `:key-escape`), and "Reject" asks you again first.
           [:div {:class "flex items-center gap-2"}
            (when confirming?
              [:span {:class "flex items-center gap-1 text-[0.7rem]"}
               [:span {:class "text-rose-300"} "reject the tool call:"]
               [:button {:class "px-2 py-1 rounded bg-rose-500/20 text-rose-200 hover:bg-rose-500/30"
                         :on-click #(ans :reject)
                         :title "the model is told the tool call was refused"}
                "yes, reject"]
               [:button {:class "px-2 py-1 rounded text-slate-400 hover:bg-slate-800"
                         :on-click #(rf/dispatch [:approval-confirm-reject nil])} "no"]])
            (when-not confirming?
              [:button {:class "px-3 py-1.5 rounded-md bg-slate-800/70 border border-rose-500/40 text-rose-300/90 hover:bg-rose-500/20"
                        :title "Refuse the tool call - this changes what the turn does next. Escape does nothing; this asks again first."
                        :on-click #(rf/dispatch [:approval-confirm-reject (:id a)])}
               "Reject…"])
            [:div {:class "flex gap-2 justify-end text-sm ml-auto"}
             [:button {:class "px-3 py-1.5 rounded-md bg-slate-800 border border-slate-700 text-slate-300"
                       :on-click #(ans :yolo)} "YOLO"]
             [:button {:class "px-3 py-1.5 rounded-md bg-slate-800 border border-slate-700 text-slate-300"
                       :on-click #(ans :approve-tool)} "Approve tool"]
             [:button {:autoFocus true
                       :class "px-3 py-1.5 rounded-md bg-sky-500 text-slate-950 font-medium"
                       :on-click #(ans :approve)} "Approve"]]]]]]))))

(defn- question-panel
"The model's LLM question, shown INLINE above the composer — never as a modal.

  It deliberately does NOT steal focus: there is no `:autoFocus`, and the window
  is never raised (main.js excludes `question` from `needsAttention`). The tab
  turns brown with a `?` badge, and the `:ev` `:question` branch echoes the
  prompt into the transcript, so the question lands in the chat log too.

  The panel only renders when the window IS focused (so it never grabs focus
  from another application) AND the question's tab is active — mirroring the
  approval-dialog guard."
  []
  (let [focused @(rf/subscribe [:focused])
        active @(rf/subscribe [:active])
        sess (get-in @(rf/subscribe [:sessions]) [active])
        qin @(rf/subscribe [:q-input])]
    (when (and focused active (:pending-question sess))
      (let [q (:pending-question sess) sid active
            ;; WHICH ASK IS ONE PRESS AWAY FROM A REFUSAL. Keyed by the
            ;; question's own id rather than a boolean, so a SECOND question
            ;; (after one is answered) can never arrive pre-armed with the
            ;; previous one's confirmation.
            confirming? (= (:question-confirm-refuse @(rf/subscribe [:db]))
                           (:questionId q))
            ans (fn [res] (rf/dispatch [:answer-question sid res]))]
        [:div {:class "mx-3 mb-2 rounded-lg border border-amber-700/60 bg-amber-900/20 p-3 space-y-2"}
         [:div {:class "text-amber-100 text-xs font-medium"} "❓ The model is asking"]
         [:div {:class "text-amber-50 text-sm"} (:prompt q)]
         (when (seq (:options q))
           [:div {:class "space-y-1"}
            (for [[i o] (map-indexed vector (:options q))]
              ^{:key i}
              [:button {:class "w-full text-left px-3 py-1.5 rounded-md bg-slate-800 border border-slate-700 text-slate-200 hover:border-amber-500"
                        :on-click #(ans {:cancelled false :answer (opt-label o)})}
               (opt-label o)])])
         (when (:allowFreeform? q)
           [:input {:value qin :placeholder "or type an answer…"
                    :on-change #(rf/dispatch [:q-input (.. % -target -value)])
                    :on-key-down #(when (= "Enter" (.-key %))
                                    (ans {:cancelled false :answer qin}))
                    :class "w-full rounded-md bg-[#121212] border border-slate-700 px-3 py-2 text-sm text-slate-200 outline-none focus:border-amber-500"}])
         ;; ------------------------------------------------------------------
         ;; REFUSING IS A DELIBERATE ACT, NOT THE ABSENCE OF ONE.
         ;;
         ;; It used to be a "Cancel" button sitting to the LEFT of "Answer", one
         ;; Escape away, and one timeout away — so the DEFAULT of that row was a
         ;; refusal: a mis-click, a reflex dismissal, or simply walking away
         ;; told a 40-minute turn that the user had cancelled. A refusal ends
         ;; the turn (the model is told `[the user cancelled the question]`),
         ;; while doing nothing costs ten minutes and nothing else, so the two are
         ;; not symmetric and must not share a row.
         ;;
         ;; So "Refuse" is SEPARATED on the far left, dimmer, and it ASKS AGAIN
         ;; before it takes effect: `confirming?` is a second, deliberate press.
         ;; The Answer buttons stay where they were and keep the weight.
         ;; ------------------------------------------------------------------
         [:div {:class "flex items-center gap-2"}
          (when confirming?
            [:span {:class "flex items-center gap-1 text-[0.7rem]"}
             [:span {:class "text-rose-300"}
              "refuse — the model is told you cancelled:"]
             [:button {:class "px-2 py-1 rounded bg-rose-500/20 text-rose-200 hover:bg-rose-500/30"
                       :on-click #(ans {:cancelled true :answer nil})
                       :title "this ends the turn: the model is told you cancelled, and it stops here"}
              "yes, refuse"]
             [:button {:class "px-2 py-1 rounded text-slate-400 hover:bg-slate-800"
                       :on-click #(rf/dispatch [:question-confirm-refuse nil])} "no"]])
          (when-not confirming?
            [:button {:class "px-3 py-1.5 rounded-md bg-slate-800/70 border border-rose-500/40 text-rose-300/90 hover:bg-rose-500/20"
                      :title (str "Refuse to answer — this ENDS the turn: the model is told you "
                                  "cancelled. Escape does nothing; this asks you again first.")
                      :on-click #(rf/dispatch [:question-confirm-refuse (:questionId q)])}
             "Refuse…"])
          [:div {:class "flex gap-2 justify-end text-sm ml-auto"}
           [:button {:class "px-3 py-1.5 rounded-md bg-amber-500 text-slate-950 font-medium"
                     :on-click #(ans {:cancelled false :answer qin})} "Answer"]]]]))))

(defn project-manager
  "The project picker: list, switch, create — and DELETE (see the events above).

  Public only so the offline renderer test can render it, the same way
  `status-bar` and `tabs-dialog` are: a delete control nothing ever asserts on
  is a delete control that can vanish in a refactor."
  []
  (let [in @(rf/subscribe [:dialog-input])
        projects @(rf/subscribe [:projects])
        order @(rf/subscribe [:order])
        sessions @(rf/subscribe [:sessions])
        session-list @(rf/subscribe [:session-list])
        confirming @(rf/subscribe [:project-confirm-delete])
        msg @(rf/subscribe [:projects-msg])
        q (str/lower-case (str/trim (str in)))
        names (map #(if (map? %) (:name %) (str %)) projects)
        exact? (contains? (set names) (str/trim (str in)))
        open-names (set (map #(get-in sessions [% :project]) order))
        ;; WHICH PROJECTS A TAB HAS OPEN. This is the spine's own rule for
        ;; refusing a delete (`project-in-use?`): a live session somebody is
        ;; looking at. The row disables the ✕ and says why, rather than offering
        ;; a click the spine will refuse — the project you are typing in, and any
        ;; other project with a tab, must be switched away from or closed first.
        in-use (set (keep #(get-in sessions [% :project]) order))
        ;; …and which ONE of them is the tab you are actually looking at
        ;; (`:active` is a SUBSCRIPTION, not a key of this `let` — reading
        ;; `(:active db)` here was nil and silently marked no row "current").
        current-name (get-in sessions [@(rf/subscribe [:active]) :project])
        desc-of (fn [nm] (some (fn [p] (when (= nm (if (map? p) (:name p) (str p)))
                                        (:description p)))
                               projects))
        ;; ------------------------------------------------------------------
        ;; WHAT EACH PROJECT IS DOING, FROM THE SPINE'S OWN LIST.
        ;;
        ;; The client can only see ITS OWN tabs, so it cannot answer the
        ;; question this row exists to answer: "is something still running in
        ;; there that nobody is looking at?" A tab closed mid-turn LEAVES THE
        ;; TURN RUNNING (that is the whole design — see
        ;; `doc/session-persistence.md`), so the project looks idle in this
        ;; window while a bash command is still streaming in another. The spine
        ;; reports every session with `:live?` and `:watchers`, and
        ;; `:live? true, :watchers 0` is exactly "detached".
        ;;
        ;; ONE ROW PER PROJECT: a project can hold several sessions (a parked
        ;; one from last week, a live one now) and the row must report the most
        ;; urgent thing in it, not the first thing in the list.
        state-of
        (fn [nm]
          (let [rows (filter #(= nm (str (:project %))) session-list)
                live (filter :live? rows)
                detached (filter #(and (:live? %) (zero? (long (or (:watchers %) 0)))) live)
                asking (filter #(= "needs-input" (str (:state %))) rows)
                running (filter #(= "running" (str (:state %))) live)
                fresh (apply max 0 (map #(long (or (:updated-at %) 0)) rows))]
            (cond
              ;; MORE URGENT THAN "DETACHED": something is blocked on a human.
              ;; A turn waiting on an approval or a question has a 10-minute
              ;; clock, so it outranks work that is merely progressing.
              (seq asking) {:kind :asking :count (count asking) :fresh fresh}
              (seq detached) {:kind :detached :count (count detached) :fresh fresh}
              (seq running) {:kind :running :count (count running) :fresh fresh}
              (seq live) {:kind :live :count (count live) :fresh fresh}
              (seq rows) {:kind :parked :count (count rows) :fresh fresh}
              :else nil)))
        ;; MOST RECENTLY USED FIRST. The ask: "reorder that so it is most
        ;; recently used order". Recency is the newest `:updated-at` across a
        ;; project's sessions — the spine stamps it on every turn and on every
        ;; detach, so it moves when you actually work in a project and not
        ;; merely when you look at it. A project with NO sessions at all has no
        ;; timestamp: it sorts LAST rather than first, because a directory you
        ;; created and never used is not "recent", and putting it at the top
        ;; would push the project you were in five minutes ago down the list.
        state-map (into {} (map (fn [nm] [nm (state-of nm)]) names))
        rank-of (fn [nm] (or (:fresh (state-map nm)) -1))
        ;; a filtered list is sorted the same way, so the order does not change
        ;; as you type — only the rows shown do
        all-sorted (sort-by (fn [nm] (- (rank-of nm))) names)
        shown (if (seq q)
                (sort-by (fn [nm] (- (rank-of nm)))
                         (filter #(str/includes? (str/lower-case %) q) names))
                all-sorted)]
    [overlay
     [:div {:class "card rounded-xl shadow-2xl p-4 space-y-3 w-[560px] max-h-[80vh] flex flex-col"}
      [:div {:class "flex items-baseline gap-2 flex-wrap"}
       [:div {:class "text-slate-200 text-sm font-medium"} "Open project"]
       (when (seq names)
         [:div {:class "text-[0.64rem] seg-snark"}
          (str (count names) " project" (when (not= 1 (count names)) "s")
               " — pick one to switch, ✕ to delete")])]
      [:input {:value in :autoFocus true :placeholder "filter or type a new project name…"
               :on-change #(rf/dispatch [:dialog-input (.. % -target -value)])
               :on-key-down #(when (= "Enter" (.-key %))
                               (let [v (str/trim (str in))]
                                 (when (seq v)
                                   (if (contains? (set names) v)
                                     (rf/dispatch [:pick-project v])
                                     (rf/dispatch [:open-new])))))
               :class "w-full rounded-md bg-[#121212] border border-slate-700 px-3 py-2 text-sm text-slate-200 outline-none focus:border-sky-500"}]
      [:div {:class "flex-1 min-h-0 overflow-y-auto border border-slate-700 rounded-md divide-y divide-slate-800"}
       (if (seq shown)
         (for [nm shown]
           (let [desc (desc-of nm)
                 open? (contains? open-names nm)
                 here? (contains? in-use nm)
                 current? (= nm current-name)
                 confirming? (= nm confirming)
                 kind (:kind (state-map nm))
                 ;; THE ROW IS TINTED WHEN SOMETHING IS RUNNING IN IT AND YOU
                 ;; ARE NOT LOOKING. A chip alone is easy to skim past on a row
                 ;; whose name you already know; the tint is the same "wants
                 ;; attention" language the tab strip uses, so the two need not
                 ;; be learned separately.
                 tint (case kind
                        :asking   "bg-amber-500/10"
                        :detached "bg-emerald-500/10"
                        :running  "bg-sky-500/10"
                        "")]
             ^{:key nm}
             [:div {:class (str "w-full px-3 py-2 flex items-center gap-2 "
                                (cond open? "bg-sky-500/15"
                                      (seq tint) tint
                                      :else ""))}
              ;; THE ROW BODY is the switch. It is a button of its own so the ✕
              ;; beside it can be a different target — a delete control nested
              ;; inside the pick target is a delete you hit by accident.
              [:button {:class (str "flex-1 min-w-0 text-left flex items-center gap-2 "
                                   (if open? "text-sky-200" "text-slate-200"))
                        :title (if open? "Switch to this project's tab" "Open this project")
                        :on-click #(rf/dispatch [:pick-project nm])}
               [:span {:class "flex-1 truncate"} nm]
               (when desc [:span {:class "text-[0.64rem] seg-snark truncate max-w-[45%]"} desc])
               (case kind
                 :asking
                 [:span {:class "text-[0.64rem] text-amber-300 shrink-0"
                         :title "a turn here stopped to ask something - open it to answer (it gives up after 10 minutes)"}
                  "waiting on you"]
                 :detached
                 [:span {:class "text-[0.64rem] text-emerald-300 shrink-0"
                         :title "still running with no tab attached - open it to pick the turn back up"}
                  "background"]
                 :running
                 [:span {:class "text-[0.64rem] text-sky-300 shrink-0"} "running"]
                 :live
                 [:span {:class "text-[0.64rem] text-sky-300 shrink-0"} "live"]
                 :parked
                 [:span {:class "text-[0.64rem] text-slate-500 shrink-0"} "parked"]
                 nil)
               (when open? [:span {:class "text-[0.64rem] text-sky-300 shrink-0"} "open"])
               (when current? [:span {:class "text-[0.64rem] text-slate-500 shrink-0"} "current"])]
              ;; DELETE, or the reason it cannot be deleted. `here?` is the
              ;; active project — the spine refuses it (grog is always in one),
              ;; so the row says why instead of offering a click that fails.
              (if confirming?
                [:span {:class "flex items-center gap-1 shrink-0 text-[0.68rem]"}
                 [:span {:class "text-rose-300"} "delete?"]
                 [:button {:class "px-2 py-1 rounded bg-rose-500/20 text-rose-200 hover:bg-rose-500/30"
                           :title (str "Delete “" nm "” and everything in it — cannot be undone")
                           :on-click #(rf/dispatch [:project-delete nm true])} "yes"]
                 [:button {:class "px-2 py-1 rounded text-slate-400 hover:bg-slate-800"
                           :on-click #(rf/dispatch [:project-ask-delete nil])} "no"]]
                [:button {:class (str "px-2 py-1 rounded shrink-0 text-xs "
                                      (if here?
                                        "text-slate-600 cursor-default"
                                        "text-slate-500 hover:bg-rose-500/20 hover:text-rose-200"))
                          :title (if here?
                                   (str "“" nm "” has a tab open — switch away from it "
                                        "or close that tab first, then delete the project")
                                   (str "Delete “" nm "” — its notes and every saved "
                                        "conversation in it go too"))
                          :disabled here?
                          :on-click #(rf/dispatch [:project-delete nm false])} "✕"])]))
         [:div {:class "text-xs text-slate-500 p-3"}
          (if (seq q) "no matching project" "no projects found")])]
      ;; THE ANSWER TO A ✕ — a refusal says why, and a delete says what went,
      ;; so neither is a click with no reply. `[grog]` lines are the failures.
      (when (seq (str msg))
        [:div {:class (str "text-[0.7rem] px-1 "
                           (if (str/starts-with? (str msg) "[grog]")
                             "text-rose-300" "text-emerald-300"))}
         (str msg)])
      (when (and (seq q) (not exact?))
        [:button {:class "px-3 py-2 rounded-md bg-emerald-600/20 border border-emerald-600/50 text-emerald-200 text-sm text-left hover:bg-emerald-600/30"
                  :on-click #(rf/dispatch [:open-new])}
         (str "+ create project “" (str/trim (str in)) "”")])
      [:div {:class "flex gap-2 justify-end text-sm"}
       [:button {:class "px-3 py-1.5 rounded-md bg-slate-800 border border-slate-700 text-slate-300"
                 :on-click #(rf/dispatch [:dialog-close])} "Cancel"]]]]))

;; =============================================================================
;; THE SESSIONS DIALOG — every session the spine knows, including parked ones
;; =============================================================================
;;
;; WHY THIS EXISTS. The tab strip can only show what THIS window holds. Once a
;; session can be parked — put down without being destroyed — the interesting
;; ones are exactly the ones with no tab: something that asked a question while
;; you were in another project, a turn that was still running when the app was
;; closed, a conversation from last week you want back in context. Without a
;; list, parking is a way to lose things more quietly than deleting them.
;;
;; So this is a list of every session in the spine, live and parked, with a STATE
;; each — and the state is derived, not trusted: a record that says "running"
;; from a process that is gone shows as INTERRUPTED, which is the only place a
;; user can learn their turn died. Four states, four colours, matching the tab
;; dots they came from:
;;
;;   running      sky, pulsing      a turn is in flight right now
;;   needs-input  amber              it stopped and asked something
;;   parked       dim green          idle, ready for your next prompt
;;   interrupted  rose               a turn was in flight when that process died
;;
;; Row actions are deliberately asymmetric: OPEN is free and undoable, PARK is
;; free and undoable (resume brings it back), DESTROY asks first — because it is
;; the only one that cannot be undone.

(def ^:private state-look
  {:running      {:label "running"   :dot "bg-sky-400 animate-pulse"      :text "text-sky-200"}
   :needs-input  {:label "needs you" :dot "bg-amber-500 animate-pulse"    :text "text-amber-200"}
   :parked       {:label "parked"    :dot "bg-emerald-500/50"             :text "text-slate-300"}
   :interrupted  {:label "interrupted" :dot "bg-rose-500"                 :text "text-rose-200"}})

;; --- THE PROJECT RAIL: the left-hand tree, not a strip of tabs ---------------
;;
;; THE TAB STRIP WAS THE NAVIGATION, and that made a TAB the unit of everything:
;; a session could only be seen if this window held one, so a parked session —
;; the whole point of parking — was reachable only through a dialog, and a project
;; with three sessions could only show three tabs of the same name.
;;
;; Slack's shape is the fix: a project is the ROW, and the sessions it holds hang
;; UNDER it. The spine already knows every session (live and parked) and the
;; project each one belongs to, so the tree is a projection of `sessions` and
;; `projects` rather than a new store.
;;
;; RIGHT-CLICK is where a session's actions live, because the row itself is the
;; OPEN (a click selects it). A menu that opens over the row is the one surface
;; that can grow with the actions this tree does not have yet.
(defn- sidebar-session
  "One session row, indented under its project. `active` is the session this
  window is showing; `on-ctx` opens the context menu at the pointer."
  [s {:keys [active on-ctx]}]
  (let [id (:id s)
        st (keyword (str (:state s)))
        look (get state-look st (:parked state-look))
        here? (= id active)
        lu (:last-user s)]
    [:div {:class (str "group flex items-center gap-1.5 pl-7 pr-2 py-1 cursor-pointer text-xs "
                       (if here?
                         "bg-sky-500/15 text-sky-200"
                         "text-slate-300 hover:bg-slate-800/70"))
           :title (str (:project s) " — " (:label look)
                       (when lu (str "\n" lu)))
           ;; `:tree-open-session`, not `:select-tab`: a parked session has no
           ;; tab in this window, and `:select-tab` alone would set `:active` to
           ;; an id with no session behind it.
           :on-click #(rf/dispatch [:tree-open-session id (:project s)
                                    (boolean (:live? s))])
           ;; the context key is the keyboard's right-click: Editor, Windows, and
           ;; every browser open the SAME menu for a focused row.
           :on-context-menu (fn [e]
                              (.preventDefault e)
                              (.stopPropagation e)
                              (on-ctx e s))}
     [:span {:class (str "w-1.5 h-1.5 rounded-full shrink-0 " (:dot look))}]
     [:span {:class "truncate flex-1"}
      (or (not-empty (str lu)) (not-empty (str (:last-assistant s))) id)]
     (when (:live? s)
       [:span {:class "text-[0.6rem] text-slate-500 shrink-0"} "live"])]))

(defn- sidebar-project
  "A project row and — unless collapsed — its sessions under it. The chevron is
  the collapse; the row itself opens the project (the spine's `open` by name)."
  [row {:keys [active on-ctx pending]}]
  (let [nm (:project row)
        rows (:sessions row)
        n (count rows)
        ;; a project with something blocked on a human says so on the ROW, so a
        ;; collapsed project cannot hide a question inside it
        asks (count (filter #(= "needs-input" (str (:state %))) rows))]
    [:div
     [:div {:class "flex items-center gap-1 px-1 py-1 rounded hover:bg-slate-800/70 group"
            ;; THE PROJECT'S OWN MENU. This used to open the SESSION menu on
            ;; the project's first session — so "delete…" deleted a
            ;; CONVERSATION, not the project (the report), and a project with
            ;; no sessions could not be right-clicked at all. A project row
            ;; gets the project menu: open, pin, delete the PROJECT.
            :on-context-menu (fn [e]
                               (.preventDefault e)
                               (.stopPropagation e)
                               (rf/dispatch
                                [:ctx-menu-open {:x (.-clientX e) :y (.-clientY e)
                                                  :kind :project
                                                  :project nm
                                                  :pinned? (boolean (:pinned? row))}]))}
      [:button {:class "px-1 text-slate-500 hover:text-slate-200 shrink-0"
                :title (if (:collapsed? row) "Expand" "Collapse")
                :on-click #(rf/dispatch [:tree-collapse-toggle nm])}
       (if (:collapsed? row) "▸" "▾")]
      [:button {:class "flex-1 min-w-0 text-left flex items-center gap-1.5 text-sm"
                :title (str nm " — " n " session" (when (not= 1 n) "s"))
                :on-click #(rf/dispatch [:pick-project nm])}
       [:span {:class (str "truncate " (if (:open? row) "text-sky-200" "text-slate-200"))} nm]
       (when (pos? asks)
         [:span {:class "text-[0.6rem] text-amber-300 shrink-0"} "?"])
       [:span {:class "text-[0.6rem] text-slate-600 shrink-0"} (str n)]]
      ;; THE PIN, on the row. Shown always once pinned (so its state is
      ;; visible without a hover) and only on hover otherwise — a rail of 40
      ;; project rows with 40 star glyphs is a column of noise for a gesture
      ;; the row's own menu already offers.
      [:button {:class (str "px-1 rounded text-[0.66rem] leading-none shrink-0 "
                            (if (:pinned? row)
                              "text-amber-300"
                              "text-slate-600 hover:text-slate-300 opacity-0 group-hover:opacity-100"))
                :title (if (:pinned? row)
                         (str "Unpin \u201c" nm "\u201d \u2014 it leaves the Pinned section")
                         (str "Pin \u201c" nm "\u201d \u2014 it stays at the top"))
                :on-click #(rf/dispatch [:pin-project nm (not (:pinned? row))])}
       (if (:pinned? row) "\u2605" "\u2606")]]
     (when-not (:collapsed? row)
       (if (seq rows)
         (for [s rows] ^{:key (:id s)} [sidebar-session s {:active active :on-ctx on-ctx}])
         [:div {:class "pl-7 pr-2 py-1 text-[0.66rem] text-slate-600 italic"}
          "no sessions yet"]))]))

(defn- ctx-menu
  "The right-click menu for a session OR a project (`:kind`).

  Positioned by the pointer, closed by a press anywhere (the backdrop) — a menu
  that can only be closed by picking something is a menu you cannot back out of.

  A SESSION row (`:session`): open, park, delete the conversation — the
  confirm is the second press, so one slip does not destroy a conversation.

  A PROJECT row (`:project`): open, pin/unpin, and DELETE THE PROJECT. That is
  the fix for the report: the project row opened the SESSION menu on its first
  session, so 'delete…' deleted a CONVERSATION and the project was never
  deleted from the rail at all."
  [m]
  (let [{:keys [x y id project kind pinned? live? confirm?]} m
        card [:div
              {:class "absolute z-50 min-w-[11rem] rounded-md border border-slate-700 bg-slate-900 shadow-2xl py-1 text-xs"
               :style {:left (str x "px") :top (str y "px")}
               :on-click (fn [e] (.stopPropagation e))}]]
    [:div {:class "fixed inset-0 z-40" :on-click #(rf/dispatch [:ctx-menu-close])}
     (if (= :project kind)
       ;; THE PROJECT MENU. `delete project…` is the one destructive item and
       ;; it goes through `:project-delete` (the SPINE's rule: refused for the
       ;; active project and the getting-started project, with the reason).
       (conj card
             [:div {:class "px-3 py-1 text-[0.64rem] text-slate-500 truncate max-w-[16rem]"} (str project)]
             [:button {:class "w-full text-left px-3 py-1 hover:bg-slate-800 text-slate-200"
                       :title (str "Open “" project "” — the row click is the same")
                       :on-click #(do (rf/dispatch [:ctx-menu-close])
                                      (rf/dispatch [:pick-project project]))} "open"]
             [:button {:class "w-full text-left px-3 py-1 hover:bg-slate-800 text-slate-200"
                       :title (if pinned?
                                (str "Unpin “" project "” — it leaves the Pinned section")
                                (str "Pin “" project "” — it stays at the top"))
                       :on-click #(do (rf/dispatch [:ctx-menu-close])
                                      (rf/dispatch [:pin-project project (not pinned?)]))}
              (if pinned? "unpin" "pin")]
             [:div {:class "my-1 border-t border-slate-800"}]
             (if confirm?
               [:div {:class "px-3 py-1 flex items-center gap-2"}
                [:span {:class "text-rose-300"} "delete this project?"]
                [:button {:class "px-2 py-0.5 rounded bg-rose-500/20 text-rose-200 hover:bg-rose-500/30"
                          :title (str "Delete “" project "” and everything in it — cannot be undone")
                          :on-click #(do (rf/dispatch [:ctx-menu-close])
                                         (rf/dispatch [:project-delete project true]))} "yes"]
                [:button {:class "px-2 py-0.5 rounded text-slate-400 hover:bg-slate-800"
                          :on-click #(rf/dispatch [:ctx-menu-confirm nil])} "no"]]
               [:button {:class "w-full text-left px-3 py-1 hover:bg-rose-500/20 text-rose-300"
                         :title (str "Delete “" project "” — its notes and every saved "
                                     "conversation in it go too")
                         :on-click #(rf/dispatch [:ctx-menu-confirm project])} "delete project…"]))
       ;; THE SESSION MENU (as it was).
       (conj card
             [:div {:class "px-3 py-1 text-[0.64rem] text-slate-500 truncate max-w-[16rem]"} (str project)]
             [:button {:class "w-full text-left px-3 py-1 hover:bg-slate-800 text-slate-200"
                       :on-click #(do (rf/dispatch [:ctx-menu-close])
                                      (rf/dispatch [:tree-open-session id project
                                                    (boolean live?)]))} "open"]
             [:button {:class "w-full text-left px-3 py-1 hover:bg-slate-800 text-slate-200"
                       :title "Put it down without losing it — the conversation stays on disk"
                       :on-click #(do (rf/dispatch [:ctx-menu-close])
                                      (rf/dispatch [:session-park id]))} "park"]
             [:div {:class "my-1 border-t border-slate-800"}]
             (if confirm?
               [:div {:class "px-3 py-1 flex items-center gap-2"}
                [:span {:class "text-rose-300"} "delete this conversation?"]
                [:button {:class "px-2 py-0.5 rounded bg-rose-500/20 text-rose-200 hover:bg-rose-500/30"
                          :on-click #(do (rf/dispatch [:ctx-menu-close])
                                         (rf/dispatch [:session-destroy id true]))} "yes"]
                [:button {:class "px-2 py-0.5 rounded text-slate-400 hover:bg-slate-800"
                          :on-click #(rf/dispatch [:ctx-menu-confirm nil])} "no"]]
               [:button {:class "w-full text-left px-3 py-1 hover:bg-rose-500/20 text-rose-300"
                         :title "Delete this session and its saved conversation — cannot be undone"
                         :on-click #(rf/dispatch [:ctx-menu-confirm id])} "delete…"])))]))

(defn- rail-spine
  "THE SPINE CONTROL, in the rail's header.

  It is THIS WINDOW's attachment to the spine — the control that used to be a
  2px dot in the status bar: click to open the spine dialog, which says whether
  this window is attached, detached or unreachable, how it is connected, what
  the spine knows, and offers detach / reattach.

  THREE THINGS IN ONE: a STATUS light (the colour), a CONTROL (the button), and
  a WORD (the label). The status bar's dot had only the first two — a 2px target
  with a tooltip, which is a lot to ask of a click for the one control that
  explains the whole app's connection. The word is what a status light normally
  needs a hover to say.

  `bare?` is the FOLDED strip's version: the dot alone (see `say?` below)."
  [& {:keys [bare?]}]
  (let [conn? @(rf/subscribe [:connected?])
        det? @(rf/subscribe [:detached?])
        word (cond det? "detached" conn? "attached" :else "unreachable")
        dot (cond det? "bg-sky-400" conn? "bg-emerald-400" :else "bg-rose-500")
        txt (cond det? "text-sky-300" conn? "text-emerald-300" :else "text-rose-300")
        ;; A HEALTHY SPINE IS A DOT. "attached" is the state you are in almost
        ;; always, and a word that is always the same is a word that stops being
        ;; read — it is also the widest thing in a 12px row. Detached and
        ;; unreachable are the two the user has to ACT on, so those keep the
        ;; word; the tooltip says "attached" in either case.
        ;;
        ;; IN THE FOLDED STRIP (`bare?`) IT IS A DOT ALWAYS: the strip is 36px
        ;; wide, and a word there is a word clipped to nothing — the colour and
        ;; the tooltip are what fits, and the dialog behind the click has the
        ;; whole sentence.
        say? (and (not conn?) (not bare?))]
    [:button {:class "flex items-center gap-1 rounded px-1 py-0.5 text-[0.62rem] hover:bg-slate-800 min-w-0 shrink-0"
              :title (str "grog spine — " word " · click for the spine control")
              :on-click #(rf/dispatch [:dialog-open :spine ""])}
     [:span {:class (str "w-1.5 h-1.5 rounded-full shrink-0 " dot)}]
     (when say? [:span {:class (str "truncate " txt)} word])]))

(defn- rail-btn
  "One icon control in the rail's header. `label` is a glyph; `title` is the
  whole sentence, so a 12px control still says what it does and which key does
  it. `hot?` is a latched toggle (log, voice), not a disabled state."
  [glyph title on-click & {:keys [hot? disabled?]}]
  [:button {:class (str "px-1 py-0.5 rounded text-[0.72rem] leading-none disabled:opacity-30 "
                        (if hot? "bg-sky-500/20 text-sky-200" "text-slate-400 hover:bg-slate-800"))
            :title title :disabled disabled? :on-click on-click}
   glyph])

(defn- rail-divider []
  [:span {:class "w-px h-3 bg-slate-800 shrink-0"}])

(defn sidebar
  "THE LEFT RAIL. Public so the offline renderer test can render it: a tree of
  projects and their sessions, and the right-click menu that hangs off a row.

  THE RAIL FOLDS. `:rail-folded?` collapses the column to a narrow strip of
  its OWN CONTROLS — the spine control and the fold button — and gives the
  conversation the rest of the window. The tree is not rendered while it is
  folded: a hidden `w-60` div would still take the space it was hiding in.

  A FOLD, NOT A RESIZE: the column is there or it is not. A drag handle is a
  width to maintain and to find again, and the one thing a rail mostly is at
  the width you left it is its own furniture.
  "
  []
  (let [folded? @(rf/subscribe [:rail-folded?])
        rows @(rf/subscribe [:projects-tree])
        active @(rf/subscribe [:active])
        menu @(rf/subscribe [:ctx-menu])
        sess (get-in @(rf/subscribe [:sessions]) [active])
        trust? (:trust sess)
        st @(rf/subscribe [:voice])
        recording? @(rf/subscribe [:recording?])
        transcribing? @(rf/subscribe [:transcribing?])
        log? @(rf/subscribe [:log-open?])
        leavable? @(rf/subscribe [:bootstrap-leavable?])
        on-ctx (fn [e session]
                 (rf/dispatch [:ctx-menu-open {:x (.-clientX e) :y (.-clientY e)
                                               :id (:id session) :project (:project session)
                                               :live? (:live? session)}]))]
    (if folded?
      ;; THE RAIL IN A STRIP: the spine control (the one status you must not
      ;; lose to a fold — the colour is the whole connection state) and the way
      ;; BACK. `w-9` is wide enough for the dot and the chevron.
      [:aside {:class "w-9 shrink-0 flex flex-col items-center gap-1 border-r border-slate-800 bg-slate-950/60 min-h-0 py-1.5"}
       [rail-spine :bare? true]
       [rail-btn "»" "Unfold the projects rail (Ctrl+B)"
        #(rf/dispatch [:toggle-rail])]]
      ;; ONE CONTROL ROW, at the top of the rail. It replaces the toolbar that
      ;; sat above the composer — eight `px-3 py-1.5` buttons that wrapped at
      ;; narrow widths and took a whole line of the conversation's height. The
      ;; rail's header already existed; this is where the controls belong, above
      ;; a tree that now has the height back.
      ;;
      ;; WHAT STAYS WITH THE COMPOSER: Send and Stop (the prompt's own actions
      ;; belong beside the box that sends). WHAT STAYS IN THE STATUS BAR: the
      ;; endpoint, the model, the metrics — those describe the ACTIVE session.
      [:aside {:class "w-60 shrink-0 flex flex-col border-r border-slate-800 bg-slate-950/60 min-h-0"}
       [:div {:class "flex items-center gap-0.5 px-2 py-1.5 border-b border-slate-800"}
        [rail-spine]
        [:span {:class "flex-1"}]
        [rail-btn "«" "Fold the projects rail — give the conversation the width (Ctrl+B)"
         #(rf/dispatch [:toggle-rail])]
        [rail-btn "+" "New project (Ctrl+T)"
         #(rf/dispatch [:dialog-open :projects ""])]
        [rail-btn "↻" "Re-read the projects and sessions from the spine"
         #(rf/dispatch [:tree-refresh])]
        [rail-divider]
        [rail-btn "▤" "Show the grog log — client, spine and renderer console"
         #(rf/dispatch [:toggle-log]) :hot? log?]
        [rail-btn "?" "Show the getting-started page again"
         #(rf/dispatch [:show-bootstrap]) :disabled? (not leavable?)]
        [rail-divider]
        ;; Models and Sessions are NOT gated on a session being open: a launch
        ;; with no model at all is exactly the case where a user needs Models,
        ;; and a parked session is exactly what Sessions is for.
        [rail-btn "◈" "Models — pick one, or add your own (Ctrl+M)"
         #(rf/dispatch [:dialog-open :models ""])]
        [rail-btn "≡" "Sessions — everything running and everything parked (Ctrl+Shift+S)"
         #(rf/dispatch [:dialog-open :sessions ""])]
        [rail-divider]
        ;; a session's own actions read the active id, so they are offered only
        ;; when there is one
        [rail-btn "⧉" "Copy transcript (Ctrl+E)"
         #(rf/dispatch [:copy-transcript]) :disabled? (not active)]
        [rail-btn "⤓" "Dump the session to a standalone HTML file (Ctrl+Shift+E)"
         #(rf/dispatch [:export-html]) :disabled? (not active)]
        [rail-btn "⚙" "Settings" #(rf/dispatch [:dialog-open :settings ""])
         :disabled? (not active)]
        [rail-btn "Y" (str "Trust / YOLO — auto-approve tool calls (" (if trust? "on" "off") ")")
         #(rf/dispatch [:toggle-trust active])
         :disabled? (not active) :hot? trust?]
        [rail-btn "🎤" (cond transcribing? "Transcribing…"
                           recording? "Recording — click to stop"
                           (and st (:enabled st))
                           (str "Voice input — click to record, click again to stop · "
                                (:engine st))
                           :else (str "Voice off — "
                                      (or (:reason st) "no transcription engine")))
         #(rf/dispatch [:toggle-voice])
         :disabled? (not active) :hot? (or recording? transcribing?)]]
       [:div {:class "flex-1 min-h-0 overflow-y-auto py-1"}
        (if (seq rows)
          (let [secs [[:pinned "Pinned"] [:recent "Recent"] [:other "Projects"]]
                ;; a section with nothing in it takes no room and no heading —
                ;; three empty headers would be a rail that is all furniture
                shown (for [[k label] secs
                            :let [rs (filter #(= k (:section %)) rows)]
                            :when (seq rs)]
                        ^{:key (str "sec-" (name k))}
                        [:div
                         [:div {:class "px-3 pt-2 pb-0.5 text-[0.6rem] font-medium uppercase tracking-wider text-slate-600"}
                          label]
                         (for [row rs]
                           ^{:key (:project row)}
                           [sidebar-project row {:active active :on-ctx on-ctx}])])]
            shown)
          [:div {:class "px-3 py-2 text-xs text-slate-600"}
           "no projects yet — press + to start one"])]
       (when menu [ctx-menu menu])])))

(defn- ago
  "A short 'how long ago' for a list row — the difference between 'parked' and
  'parked since March' is the whole reason someone is scrolling."
  [ms]
  (when (and ms (pos? ms))
    (let [d (- (.now js/Date) (long ms))
          s (quot d 1000) m (quot s 60) h (quot m 60) dd (quot h 24)]
      (cond
        (< d 60000) "just now"
        (< m 60)    (str m "m ago")
        (< h 24)    (str h "h ago")
        (< dd 7)    (str dd "d ago")
        :else       (let [dt (js/Date. (long ms))]
                      (str (.getFullYear dt) "-"
                           (inc (.getMonth dt)) "-" (.getDate dt)))))))

(defn- session-row [s]
  (let [id (:id s)
        st (keyword (str (:state s)))
        look (get state-look st (:parked state-look))
        live-confirm @(rf/subscribe [:session-confirm-destroy])
        expanded? (contains? @(rf/subscribe [:session-expanded]) id)
        confirming? (= live-confirm id)
        ;; `open?` = this WINDOW holds a tab for it; `live?` = awake in the
        ;; spine; `attached?` = somebody is WATCHING it, in this window or in
        ;; another one. `open?` must not be `:live?` — those are two different
        ;; questions, and answering the window's half with the spine's half is how
        ;; a button comes to say "open" about a session with no tab, and to send
        ;; `resume` for one that was never asleep.
        open? (and (boolean (:live? s)) (pos? (long (or (:watchers s) 0))))
        live? (boolean (:live? s))
        lu (:last-user s)
        la (:last-assistant s)]
    ^{:key id}
    [:div {:class (str "border-b border-slate-800 last:border-b-0 px-3 py-2 "
                       (if expanded? "bg-slate-900/40" ""))}
     [:div {:class "flex items-start gap-3"}
      ;; the dot — the same language as the tab strip, so the list does not
      ;; invent a second vocabulary for the same four states
      [:span {:class (str "w-2 h-2 rounded-full shrink-0 mt-1.5 " (:dot look))
              :title (:label look)}]
      ;; THE ROW BODY. Clicking it toggles the detail — a row is a lot easier to
      ;; hit than a 9px chevron, and the title attribute is the fallback for
      ;; anything that still clips.
      [:div {:class "flex-1 min-w-0 cursor-pointer"
             :on-click #(rf/dispatch [:session-expand-toggle id])}
       [:div {:class "flex items-baseline gap-2 flex-wrap"}
        [:span {:class "text-sm text-slate-200 break-all"} (:project s)]
        ;; WHAT the conversation is about. WRAPPED, not clipped: it was
        ;; `truncate`, so two sessions of the same project were two identical
        ;; rows and picking one was a guess.
        (when (and lu (not expanded?))
          [:span {:class "text-[0.66rem] seg-snark break-words"} "· " lu])]
       ;; the full text of BOTH sides, once the row is open. The user's last
       ;; message is already capped at 200 chars by the spine; the assistant's
       ;; reply is capped the same way, so neither can blow up the list.
       (when (and lu expanded?)
         [:div {:class "mt-1 text-[0.68rem] seg-user whitespace-pre-wrap break-words"}
          [:span {:class "text-slate-500"} "you: "] lu])
       (when (and la expanded?)
         [:div {:class "mt-0.5 text-[0.68rem] seg-answer whitespace-pre-wrap break-words"}
          [:span {:class "text-slate-500"} "grog: "] la])
       (when (and expanded? (not la))
         [:div {:class "mt-0.5 text-[0.68rem] text-slate-500 italic"}
          "no reply yet — the last turn was still running, or it errored before answering"])
       [:div {:class "flex items-center gap-2 text-[0.64rem] mt-0.5 flex-wrap"}
        [:span {:class (str "font-medium " (:text look))} (:label look)]
        ;; HOW LONG AGO, and WHICH MOMENT. The relative age alone made two
        ;; rows of one project read the same whenever both were "3d ago", which
        ;; is most of a list; the timestamp is the tie-break, and it is the same
        ;; number the row sorts by.
        [:span {:class "text-slate-500" :title (when (:updated-at s)
                                                (str "last activity: "
                                                     (.toLocaleString (js/Date. (long (:updated-at s))))))}
         (ago (:updated-at s))]
        (when-let [m (:model s)]
          [:span {:class "text-slate-500 break-all"} "· " (or (:model-label s) m)])
        (when-let [n (:messages-count s)]
          [:span {:class "text-slate-600"} "· " n " msg"])
        (when (:elided? s)
          [:span {:class "text-amber-500/80" :title "some large payloads (images) were elided when this session was saved"} "· elided"])
        (when (:trust s)
          [:span {:class "text-amber-400/80"} "· YOLO"])
        ;; the detail that only matters when hunting a specific session — kept
        ;; out of the collapsed row so it stays scannable.
        (when expanded?
          [:span {:class "text-slate-600 break-all"}
           "· id " id
           (when-let [t (:turns s)] (str " · " t " turn" (when (not= 1 t) "s")))
           (when-let [h (:host s)] (str " · " h))])]]
      [:div {:class "flex items-center gap-1 shrink-0 text-xs"}
       [:button {:class "px-2 py-1 rounded text-slate-400 hover:bg-slate-800"
                 :title (if expanded? "Collapse this row" "Show the whole last exchange")
                 :on-click #(rf/dispatch [:session-expand-toggle id])}
        (if expanded? "▾" "▸")]
       ;; OPEN, OR RESUME — and the two mean DIFFERENT things, so the label and
       ;; the call must agree. `open?` used to be the row's `:live?`, so a
       ;; `background` row (live, no tab in this window) was labelled "open" and
       ;; dispatched a `resume`; and a live session with no tab here has to be
       ;; ATTACHED (`open` by project, which answers with `messages-count`)
       ;; rather than loaded. A row that is awake is "open"; a parked one is
       ;; "resume", because that is the call that reads it off disk.
       [:button {:class "px-2 py-1 rounded text-sky-200 hover:bg-sky-500/20"
                 :title (if open? "Switch to this session's tab"
                            (if live? "Attach to this session - it is still awake"
                                "Load this session's conversation back into memory"))
                 :on-click #(rf/dispatch [:session-attach id (:project s) (boolean live?)])}
        (if open? "open" "resume")]
       (when open?
         [:button {:class "px-2 py-1 rounded text-slate-400 hover:bg-slate-800"
                   :title "Put it down without losing it — the conversation stays on disk"
                   :on-click #(rf/dispatch [:session-park id])} "park"])
       (if confirming?
         [:span {:class "flex items-center gap-1"}
          [:span {:class "text-rose-300"} "delete?"]
          [:button {:class "px-2 py-1 rounded bg-rose-500/20 text-rose-200 hover:bg-rose-500/30"
                    :on-click #(rf/dispatch [:session-destroy id true])} "yes"]
          [:button {:class "px-2 py-1 rounded text-slate-400 hover:bg-slate-800"
                    :on-click #(rf/dispatch [:session-confirm-destroy nil])} "no"]]
         [:button {:class "px-2 py-1 rounded text-slate-500 hover:bg-rose-500/20 hover:text-rose-200"
                   :title "Delete this session and its saved conversation — cannot be undone"
                   :on-click #(rf/dispatch [:session-destroy id false])} "✕"])]]]))

(defn- sessions-dialog []
  (let [xs @(rf/subscribe [:session-list])
        msg @(rf/subscribe [:sessions-msg])
        order @(rf/subscribe [:order])
        ;; group by state, worst-first: what wants a human at the top, then what
        ;; is working, then what is asleep. A list sorted by date alone buries
        ;; the one row that needs you under twelve that do not.
        rank {:needs-input 0 :interrupted 1 :running 2 :parked 3}
        sorted (sort-by (fn [s] [(get rank (keyword (str (:state s))) 4)
                                 (- (long (or (:updated-at s) 0)))]) xs)]
    [overlay
     [:div {:class "card rounded-xl shadow-2xl p-4 space-y-3 w-[860px] max-w-[94vw] max-h-[85vh] flex flex-col"}
      [:div {:class "flex items-baseline gap-2 flex-wrap"}
       [:div {:class "text-slate-200 text-sm font-medium"} "Sessions"]
       [:div {:class "text-[0.64rem] seg-snark"}
        "every session this spine knows — open tabs and parked ones"]
       ;; OPEN/CLOSE EVERYTHING. Scrolling a list of near-identical rows to find
       ;; one is the complaint this dialog earned; one click should either show
       ;; all of them in full or put them back to a scannable list.
       [:button {:class "ml-auto text-xs text-slate-400 hover:text-sky-300"
                 :title "Show the last exchange in every row"
                 :on-click #(rf/dispatch [:session-expand-all (map :id sorted)])} "expand all"]
       [:button {:class "text-xs text-slate-400 hover:text-sky-300"
                 :title "Back to one line per session"
                 :on-click #(rf/dispatch [:session-expand-all []])} "collapse all"]
       [:button {:class "text-xs text-slate-400 hover:text-sky-300"
                 :title "Re-read the list from the spine"
                 :on-click #(rf/dispatch [:sessions-load])} "refresh"]]
      (when msg
        [:div {:class "text-xs text-amber-200 bg-amber-500/10 border border-amber-500/40 rounded px-2 py-1"}
         msg])
      [:div {:class "flex-1 min-h-0 overflow-y-auto border border-slate-700 rounded-md"}
       (if (seq sorted)
         (for [s sorted] [session-row s])
         [:div {:class "text-xs text-slate-500 p-3"}
          "no sessions yet — open a project (Ctrl+T) and say something"])]
      [:div {:class "flex items-center gap-3 text-[0.64rem] seg-snark"}
       [:span "parked sessions keep their conversation on disk and cost nothing while asleep"]
       [:button {:class "ml-auto px-3 py-1.5 rounded-md bg-slate-800 border border-slate-700 text-slate-300 text-sm"
                 :on-click #(rf/dispatch [:dialog-close])} "close ✕"]]]]))

;; --- the tab list: every open tab, reachable at any width --------------------
;;
;; WHY THIS EXISTS SEPARATELY FROM THE SESSIONS DIALOG. That dialog is the
;; SPINE's view — everything live and parked, whether or not a tab holds it. This
;; is THIS WINDOW's tab set, in tab order. The overflow control on the strip needs
;; the second question answered ("what do I have open, and where is it?"), and the
;; Sessions dialog cannot answer it: two tabs can hold the same session, and a
;; session can exist with no tab at all.
;;
;; It is also the answer to the strip's core promise — no tab unreachable. At any
;; width, every tab is one click from being visible, selectable and closable.
;; Rendered with the SAME `tab-view` as the strip (non-compact), so a colour, a
;; dot or a tooltip can never drift between the two surfaces.
(defn- tabs-dialog []
  (let [order @(rf/subscribe [:order]) active @(rf/subscribe [:active])
        ;; both sets, like the strip: a tab blocked on a tool approval is as
        ;; blocked as one blocked on a question, and the list must say so.
        pending (into @(rf/subscribe [:pending-questions])
                      @(rf/subscribe [:pending-approvals]))
        sessions @(rf/subscribe [:sessions])
        ctx {:active active :pending pending :sessions sessions}]
    [overlay
     [:div {:class "card rounded-xl shadow-2xl p-4 space-y-3 w-[560px] max-w-[94vw] max-h-[85vh] flex flex-col"}
      [:div {:class "flex items-baseline gap-2 flex-wrap"}
       [:div {:class "text-slate-200 text-sm font-medium"} "Open tabs"]
       [:div {:class "text-[0.64rem] seg-snark"}
        (str (count order) (if (= 1 (count order)) " conversation" " conversations")
             " in this window")]]
      ;; Every tab in tab order. The row IS the tab component, so clicking a row
      ;; selects that tab (and closes the dialog, because you asked to go there),
      ;; and its ✕ closes it without leaving the list.
      [:div {:class "flex-1 min-h-0 overflow-y-auto border border-slate-700 rounded-md p-1 space-y-1"}
       (if (seq order)
         (for [id order] ^{:key id} [tab-view id (assoc ctx :compact? false)])
         [:div {:class "text-xs text-slate-500 p-3"}
          "no tabs open — the app closes when the last one goes"])]
      [:div {:class "flex items-center gap-3 text-[0.64rem] seg-snark"}
       [:span "closing the last tab exits grog — the conversation is kept either way"]
       [:button {:class "ml-auto px-3 py-1.5 rounded-md bg-slate-800 border border-slate-700 text-slate-300 text-sm"
                 :on-click #(rf/dispatch [:dialog-close])} "close ✕"]]]]))

;; --- the spine control: THIS WINDOW's attachment to the spine -----------------
;;
;; WINDOW-level only, never a tab, and never the spine's lifecycle. A window is a
;; view; the spine is the singleton agent that owns sessions and turns. So this
;; dialog has exactly two actions — pull this window off it, and hook it back —
;; and neither stops, starts nor kills a spine.
;;
;; It reads what the client already knows: `server-status` (mode, path, retry)
;; and the spine's live session list. No RPC is needed, so it opens instantly
;; and works while detached.
(defn- spine-dialog []
  (let [conn? @(rf/subscribe [:connected?])
        det? @(rf/subscribe [:detached?])
        info @(rf/subscribe [:spine-info])
        path @(rf/subscribe [:socket-path])
        r @(rf/subscribe [:retry])
        sessions @(rf/subscribe [:session-list])
        live (count (filter #(or (:live? %) (= "running" (str (:state %)))
                               (= "needs-input" (str (:state %)))) sessions))
        mode (:mode info)
        mode-word (case mode
                    "socket" "unix socket"
                    "tcp" "tcp"
                    "spawned" "spawned by this window"
                    "embedded" "spawned by this window"
                    (str mode))
        att (:attempts r)
        nra (:nextRetryAt r)
        secs (when (and nra (pos? nra)) (max 1 (int (/ (- nra (.now js/Date)) 1000))))
        state-word (cond det? "detached (this window)" conn? "attached" :else "unreachable")]
    [overlay
     [:div {:class "card rounded-xl shadow-2xl p-4 space-y-3 w-[560px] max-w-[94vw]"}
      [:div {:class "flex items-baseline gap-2 flex-wrap"}
       [:div {:class "text-slate-200 text-sm font-medium"} "Spine"]
       [:div {:class "text-[0.64rem] seg-snark"}
        "this window's connection — the spine and its sessions are not affected"]]
      [:div {:class "text-xs space-y-1 text-slate-300"}
       [:div {:class "flex gap-2"}
        [:span {:class "text-slate-500 w-20 shrink-0"} "this window"]
        [:span {:class (if conn? "text-emerald-300" (if det? "text-sky-300" "text-rose-300"))}
         state-word]]
       (when (seq (str (or path nil)))
         [:div {:class "flex gap-2"}
          [:span {:class "text-slate-500 w-20 shrink-0"} "transport"]
          [:span {:class "font-mono truncate"} (str (or mode-word "") " · " path)]])
       [:div {:class "flex gap-2"}
        [:span {:class "text-slate-500 w-20 shrink-0"} "sessions"]
        [:span (str (count sessions) " the spine knows, " live " live")]]
       (when (and (not conn?) (not det?) (pos? (long (or att 0))))
         [:div {:class "flex gap-2"}
          [:span {:class "text-slate-500 w-20 shrink-0"} "retrying"]
          [:span (str "attempt " att (when secs (str ", next in ~" secs "s")))]])]
      [:div {:class "flex items-center gap-2 pt-1"}
       (if det?
         [:button {:class "px-3 py-1.5 rounded-md bg-sky-500 text-slate-950 text-sm font-medium"
                   :title "Hook this window back to the spine (or spawn one if none is listening)"
                   :on-click #(rf/dispatch [:spine-reattach])} "reattach"]
         [:button {:class "px-3 py-1.5 rounded-md bg-slate-800 border border-slate-700 text-slate-300 text-sm"
                   :disabled (not conn?)
                   :title "Un-hook this window from the spine — the spine and its turns keep running"
                   :on-click #(rf/dispatch [:spine-detach])} "detach"])
       [:button {:class "ml-auto px-3 py-1.5 rounded-md bg-slate-800 border border-slate-700 text-slate-300 text-sm"
                 :on-click #(rf/dispatch [:dialog-close])} "close ✕"]]]]))

;; =============================================================================
;; THE MODELS DIALOG — one self-contained selection layer (see the events above)
;; =============================================================================
;;
;; The whole of model selection, in one place, in ONE vocabulary: a model has a
;; NAME, a URL and an id, and the dialog's only jobs are to list them, pick one,
;; and let a row be added or edited. It opens from the status bar's model line and
;; from the toolbar's `model` button — NOT from inside Settings, which is where
;; the old one hid a provider combo, a port box, a raw id box and a catalogue
;; list underneath a font-size control.
;;
;; Three states, in the order a user needs them:
;;   1. the LIST of named models, the one in force marked, each row one click from
;;      picked / edited / removed;
;;   2. the FORM — name, URL, model id — opened on a row or blank, with that row's
;;      own endpoint's model list below it to click an id from;
;;   3. the baked-in endpoints (`resources/providers.edn`, served by the spine) as
;;      TEMPLATES: one click pre-fills the form with a known base URL and, for a
;;      running server, the model id it actually answers to.
;;
;; A note on the URL field: it is a plain text field, port included. There is no
;; separate "port" control, because the port IS part of the URL — the old split
;; (catalogue entry + a port draft kept in a separate db key) is what produced
;; "I change the port and Apply doesn't stick": two fields, two writers, and a
;; button wired to only one of them.

(defn- named-model-row
  "One row of the named list. The NAME is the row's identity and the thing a
  session runs; the URL and id sit under it in mono so a wrong one is visible at a
  glance. The dot carries the probe result — nil (never asked) is grey, so a row
  never looks confirmed when it has not been checked."
  [sid c in-force?]
  (let [n (:name c)
        prov (:provider c)
        url (:url c)
        model (:model c)]
    ^{:key n}
    [:div {:class (str "rounded-md border px-2 py-1.5 space-y-1 "
                       (if in-force?
                         "border-sky-500/50 bg-sky-950/30"
                         "border-slate-700 bg-[#121212] hover:border-slate-600"))}
     [:div {:class "flex items-center gap-2"}
      [:span {:class (str "w-1.5 h-1.5 rounded-full shrink-0 "
                          (cond (nil? (:reachable? c)) "bg-slate-600"
                                (:reachable? c) "bg-emerald-400"
                                :else "bg-rose-500"))
              :title (cond (nil? (:reachable? c)) "not checked"
                           (:reachable? c) "the endpoint answers"
                           :else "nothing answered at that URL")}]
      [:button {:class "text-left flex-1 min-w-0 text-slate-100 text-xs font-medium truncate"
                :title (if sid
                         "pick this model for THIS tab — other tabs and projects keep theirs"
                         "no session open — saving it is still enough; grog runs it when a session opens")
                :on-click #(when sid (rf/dispatch [:choice-pick sid n]))}
       (str n (when in-force? "  ← in use"))]
      (when-let [w (:context-window c)]
        [:span {:class "text-[0.62rem] text-slate-500 shrink-0"
                :title "the context window this endpoint reports"}
         (str (quot w 1000) "k")])
      [:button {:class "text-[0.64rem] text-slate-400 hover:text-sky-300 shrink-0"
                :title "ask that endpoint what it serves"
                :on-click #(rf/dispatch [:choice-probe n])} "check"]
      ;; THE DEFAULT IS CHANGEABLE, BUT ONLY ON REQUEST. A plain click on the name
      ;; is per-tab; this is what makes one model the starting point for every new
      ;; tab, every project and every parked session. Without a control for it the
      ;; per-session default would be unreachable from the UI.
      (when (and sid (not in-force?))
        [:button {:class "text-[0.64rem] text-slate-400 hover:text-emerald-300 shrink-0"
                  :title "make this the DEFAULT for new sessions, every project and parked sessions"
                  :on-click #(rf/dispatch [:choice-pick sid n true])} "default"])
      [:button {:class "text-[0.64rem] text-slate-400 hover:text-slate-100 shrink-0"
                :title "edit its URL / model id"
                :on-click #(rf/dispatch [:choice-edit n])} "edit"]
      ;; CLONE: one endpoint under a second name. It writes a row, so it asks for
      ;; the new name rather than inventing one — see :choice-clone-start.
      [:button {:class "text-[0.64rem] text-slate-400 hover:text-sky-300 shrink-0"
                :title "clone this endpoint and model id under another name (it does NOT switch)"
                :on-click #(rf/dispatch [:choice-clone-start n])} "clone"]
      [:button {:class "text-[0.64rem] text-slate-500 hover:text-rose-300 shrink-0"
                :title "remove it from grog.edn"
                :on-click #(rf/dispatch [:choice-remove n])} "✕"]]
     [:div {:class "text-[0.64rem] font-mono text-slate-500 truncate"
            :title (str url)}
      (str (or prov "?") " · " (or url "(no url — the transport in force)"))]
     (if (seq model)
       [:div {:class "text-[0.64rem] font-mono text-slate-400 truncate" :title model} model]
       [:div {:class "text-[0.64rem] text-amber-300"}
         "no model id — edit it, or start the server and press check"])]))

(defn- template-picker
  "The baked-in endpoints, as TEMPLATES: pick one and the form opens pre-filled
  with its base URL (and its sample id, which the user may clear). This is the
  \"baked in models are a template\" half of the request — a starting point, not a
  menu of fixed choices."
  []
  (let [ts (or @(rf/subscribe [:templates]) [])
        q  @(rf/subscribe [:template-query])
        shown (if (str/blank? q)
                ts
                (let [qq (str/lower-case q)]
                  (filterv #(or (str/includes? (str/lower-case (str (:label %))) qq)
                                (str/includes? (str/lower-case (str (:id %))) qq)
                                (str/includes? (str/lower-case (str (:url %))) qq))
                           ts)))]
    [:div {:class "space-y-1.5"}
     [:div {:class "flex items-center gap-2"}
      [:span {:class "text-[0.7rem] text-slate-400"} "start from a known endpoint"]
      [:input {:value q :placeholder "filter (strata, ollama, openrouter…)"
               :on-change #(rf/dispatch [:template-query (.. % -target -value)])
               :class "flex-1 rounded-md bg-[#121212] border border-slate-700 px-2 py-1 text-[0.7rem] text-slate-200 outline-none focus:border-sky-500"}]]
     (into [:div {:class "grid grid-cols-2 gap-1 max-h-40 overflow-y-auto"}]
           (for [t shown]
             ^{:key (:id t)}
             [:button {:class (str "text-left rounded border border-slate-700 bg-[#121212] hover:border-sky-500/60 px-2 py-1 "
                                   (when (:current? t) "border-sky-500/40"))
                       :title (str (:url t) (when-let [nn (:note t)] (str "\n" nn)))
                       :on-click #(rf/dispatch [:choice-new {:template t}])}
              [:div {:class "text-[0.7rem] text-slate-200 truncate"}
               (str (:label t) (when (:local? t) "  · local")
                    (when (:current? t) "  ← current"))]
              [:div {:class "text-[0.62rem] font-mono text-slate-500 truncate"} (:url t)]]))
     [:div {:class "text-[0.64rem] text-slate-500"}
      "pre-fills the URL and the model id a running server answers to — then you edit it"]]))

(defn- choice-clone-strip
  "The CLONE confirmation — a name field and two buttons, not a browser prompt.

  It sits where the editor form sits and says plainly what a clone is: the parent's
  endpoint and model id, under a new name, and NOT switched to. The name starts as
  `<parent>-2` because that is nearly always what is wanted, but it is EDITABLE and
  the field is focused, so the user picks the name the row will be picked by.

  Escape and `cancel` both just close the strip: until `clone` is pressed nothing
  has been written, so there is nothing to undo."
  []
  (let [c     @(rf/subscribe [:choice-clone])
        msg   @(rf/subscribe [:choice-msg])
        busy? @(rf/subscribe [:choice-busy?])
        nm    (:as c)]
    [:div {:class "rounded-lg border border-slate-600 bg-[#121212] p-3 space-y-2"}
     [:div {:class "flex items-center gap-2"}
      [:span {:class "text-[0.7rem] text-slate-200 font-medium"}
       (str "clone: " (:name c))]
      [:button {:class "ml-auto text-[0.64rem] text-slate-400 hover:text-slate-100"
                :title "don't clone (Escape)"
                :on-click #(rf/dispatch [:choice-clone-cancel])} "close"]]

     [:div {:class "text-[0.66rem] text-slate-500"}
      "Same endpoint, same model id, under another name. The model in use does NOT change."]

     [:div {:class "flex items-center gap-2"}
      [:label {:class "text-[0.68rem] text-slate-400 w-14 shrink-0" :for "gm-clone"} "new name"]
      [:input {:id "gm-clone" :value nm :autoFocus true
               :placeholder "workstation-2"
               :on-change #(rf/dispatch [:choice-clone-as (.. % -target -value)])
               :on-key-down #(case (.-key %)
                               "Enter" (rf/dispatch [:choice-clone-confirm (:name c) nm])
                               "Escape" (rf/dispatch [:choice-clone-cancel]))
               :class "flex-1 rounded-md bg-[#121212] border border-slate-700 px-2 py-1.5 text-xs text-slate-100 outline-none focus:border-sky-500"}]
      [:span {:class "text-[0.62rem] text-slate-500 w-44 shrink-0"}
       (str "how you pick it - /model " (or (some-> nm str/lower-case) "<name>"))]]

     [:div {:class "flex items-center gap-2"}
      [:button {:class "px-2.5 py-1 rounded-md bg-sky-500/15 border border-sky-500/50 text-sky-200 text-[0.7rem]"
                :title "write the clone"
                :disabled busy?
                :on-click #(rf/dispatch [:choice-clone-confirm (:name c) nm])}
       (if busy? "cloning..." "clone")]
      (when (seq msg)
        [:span {:class "text-[0.66rem] text-rose-300"} msg])]
    ]))

(defn- choice-form
  "The editor: THREE fields, one Save. Name, URL, model id — and the model field
  comes with whatever that URL actually serves, clickable.

  One Save writes all three in a single call, so there is no ordering to get
  wrong and no second button wired to only half the form. A click on a listed id
  fills the field; it never writes, so nothing changes behind the form.

  The message line is where a validation failure lands — the spine's own
  sentence, beside the fields that caused it."
  []
  (let [editing @(rf/subscribe [:choice-edit])
        nm      @(rf/subscribe [:choice-name])
        url     @(rf/subscribe [:choice-url])
        model   @(rf/subscribe [:choice-model])
        msg     @(rf/subscribe [:choice-msg])
        busy?   @(rf/subscribe [:choice-busy?])
        browse  @(rf/subscribe [:choice-browse])
        cat     @(rf/subscribe [:choice-catalogue])
        q       @(rf/subscribe [:choice-query])
        key     (some-> browse str (str/replace #"/+$" ""))
        ids     (or (get cat key) [])
        shown   (if (str/blank? q)
                  ids
                  (filterv #(str/includes? (str/lower-case %) (str/lower-case q)) ids))
        new?    (= "new" editing)]
    [:div {:class "rounded-lg border border-sky-500/40 bg-sky-950/20 p-3 space-y-2"}
     [:div {:class "flex items-center gap-2"}
      [:span {:class "text-[0.7rem] text-slate-200 font-medium"}
       (if new? "add a model" (str "edit: " editing))]
      [:button {:class "ml-auto text-[0.64rem] text-slate-400 hover:text-slate-100"
                :title "discard this form (Escape)"
                :on-click #(rf/dispatch [:choice-cancel])} "close"]]

     [:div {:class "flex items-center gap-2"}
      [:label {:class "text-[0.68rem] text-slate-400 w-14 shrink-0" :for "gm-name"} "name"]
      [:input {:id "gm-name" :value nm :autoFocus true
               :placeholder "workstation"
               :on-change #(rf/dispatch [:choice-field :name (.. % -target -value)])
               :class "flex-1 rounded-md bg-[#121212] border border-slate-700 px-2 py-1.5 text-xs text-slate-100 outline-none focus:border-sky-500"}]
      [:span {:class "text-[0.62rem] text-slate-500 w-44 shrink-0"}
       (str "how you pick it — /model " (or (some-> nm str/lower-case) "<name>"))]]

     [:div {:class "flex items-center gap-2"}
      [:label {:class "text-[0.68rem] text-slate-400 w-14 shrink-0" :for "gm-url"} "url"]
      [:input {:id "gm-url" :value url :placeholder "http://localhost:8081/v1"
               :on-change #(rf/dispatch [:choice-field :url (.. % -target -value)])
               :on-key-down #(when (= "Enter" (.-key %))
                               (rf/dispatch [:choice-catalogue-fetch url :force]))
               :class "flex-1 rounded-md bg-[#121212] border border-slate-700 px-2 py-1.5 text-xs font-mono text-slate-200 outline-none focus:border-sky-500"}]
      [:button {:class "text-[0.64rem] text-slate-400 hover:text-slate-100 shrink-0"
                :title "ask this URL what it serves (Enter in the field does the same)"
                :on-click #(rf/dispatch [:choice-catalogue-fetch url :force])} "list ↻"]]

     [:div {:class "flex items-start gap-2"}
      [:label {:class "text-[0.68rem] text-slate-400 w-14 shrink-0 pt-1.5" :for "gm-model"} "model"]
      [:div {:class "flex-1 min-w-0 space-y-1"}
       [:input {:id "gm-model" :value model :placeholder "an id this endpoint answers to"
                :on-change #(rf/dispatch [:choice-field :model (.. % -target -value)])
                :on-key-down #(when (= "Enter" (.-key %)) (rf/dispatch [:choice-save]))
                :class "w-full rounded-md bg-[#121212] border border-slate-700 px-2 py-1.5 text-xs font-mono text-slate-200 outline-none focus:border-sky-500"}]
       (when (seq browse)
         [:div {:class "space-y-1"}
          [:input {:value q
                   :placeholder (str "filter " (count ids) " ids from " browse "…")
                   :on-change #(rf/dispatch [:choice-query (.. % -target -value)])
                   :class "w-full rounded-md bg-[#121212] border border-slate-700 px-2 py-1 text-[0.66rem] text-slate-300 outline-none focus:border-sky-500"}]
          (into [:div {:class "max-h-40 overflow-y-auto rounded-md border border-slate-700"}]
                (cond
                  ;; asked, not answered yet
                  (nil? (get cat key))
                  [[:div {:class "p-2 text-[0.68rem] text-slate-500"}
                    (str "asking " browse "…")]]

                  (empty? shown)
                  [[:div {:class "p-2 text-[0.68rem] text-slate-500"}
                    (if (seq ids)
                      (str "no id matches “" q "”")
                      (str "nothing answered at " browse " — is that server running?"))]]

                  :else
                  (for [m shown]
                    ^{:key m}
                    [:button {:class (str "block w-full text-left px-2 py-0.5 text-[0.68rem] font-mono hover:bg-slate-800 "
                                          (if (= m model) "text-sky-300" "text-slate-300"))
                              :on-click #(rf/dispatch [:choice-field :model m])}
                     m])))])
       [:div {:class "text-[0.62rem] text-slate-500"}
        (if (seq browse)
          "click an id to fill the box — Save is what writes it"
          "type the id yourself, or press list ↻ to see what this URL serves")]]]

     [:div {:class "flex items-center gap-2"}
      [:button {:class "px-3 py-1.5 rounded-md bg-sky-500 text-slate-950 text-xs font-medium"
                :disabled (boolean busy?)
                :on-click #(rf/dispatch [:choice-save])}
       (if busy? "saving…" "Save")]
      (when-not new?
        [:span {:class "text-[0.62rem] text-slate-500"}
         "saving edits the name; what is running keeps running until you pick it"])
      (when msg
        [:span {:class "text-[0.66rem] text-rose-300"} msg])]]))

(defn- recent-row
  "One row of the recents shortlist — the escape hatch for a model that was never
  saved as a name. A recent carries its OWN url, so picking one switches the
  transport with it (which is why the pair is stored)."
  [sid r]
  ^{:key (str (:url r) "|" (:model r))}
  [:div {:class "flex items-center gap-2 text-[0.68rem] font-mono rounded px-1.5 py-0.5 hover:bg-slate-800 cursor-pointer"
         :title (str (:url r))
         :on-click #(rf/dispatch [:pick-url-model sid (:model r) (:url r)])}
   [:span {:class "text-slate-500 shrink-0 w-24 truncate"} (or (:provider r) "?")]
   [:span {:class "text-slate-200 flex-1 min-w-0 truncate"} (:model r)]
   [:button {:class "text-slate-600 hover:text-rose-300 px-1 shrink-0"
             :title "forget this one"
             :on-click (fn [e] (.stopPropagation e)
                         (rf/dispatch [:recents-forget (:url r) (:model r)]))}
    "✕"]])

(defn- models-dialog
  "The model selection dialog — SELF-CONTAINED, opened by Ctrl+M, the toolbar's
  `model` button, the status bar's model line, or Settings' `change…`. It is not a
  tab inside Settings: a model is a decision of its own, and it used to be spread
  across a provider combo, a port box, an id box and a catalogue list that needed
  three RPCs to land one change.

  The shape now: the NAMED list is the front door (it loads its own data, so this
  dialog never depends on anything else having been opened), one click picks, and
  adding is either **your own URL** (the primary path — a gateway or a server on a
  port nobody has heard of has to be typeable) or a baked-in endpoint used as a
  TEMPLATE. Every change is ONE call to the spine."
  []
  (let [active  @(rf/subscribe [:active])
        sess    (get-in @(rf/subscribe [:sessions]) [active])
        db      @(rf/subscribe [:db])
        choices @(rf/subscribe [:choices])
        recents @(rf/subscribe [:recents])
        info    (:model-info db)
        editing @(rf/subscribe [:choice-edit])
        cloning @(rf/subscribe [:choice-clone])
        msg     @(rf/subscribe [:choice-msg])
        in-force (fn [c] (boolean (:current? c)))
        ;; a session can be running a model that differs from the saved default
        ;; (a parked session keeps the model it parked with), so the dialog says
        ;; so rather than marking nothing and looking broken. There is no
        ;; per-project model any more — the default is machine-wide.
        sess-model (:model sess)
        sess-url   (:url sess)]
    [overlay
     [:div {:class "card rounded-xl shadow-2xl p-4 space-y-3 w-[680px] max-h-[88vh] overflow-y-auto"}
      [:div {:class "flex items-baseline gap-3"}
       [:div {:class "text-slate-100 text-sm font-medium"} "Models"]
       [:div {:class "text-[0.68rem] text-slate-500"}
        (str "named models · pick one, or add your own (name + URL + model id)")]
       [:button {:class "ml-auto text-[0.7rem] text-slate-400 hover:text-slate-100"
                 :on-click #(rf/dispatch [:dialog-close])} "close ✕"]]

      ;; what is running NOW, in one line: the NAME when there is one, the id and
      ;; the endpoint always. This is the answer to "which of these is live?".
      [:div {:class "rounded-md border border-slate-700 bg-[#121212] px-2 py-1.5 text-[0.68rem]"}
       [:span {:class "text-slate-500"} "in use: "]
       [:span {:class "text-slate-100"}
        (or (:model-choice sess) (:choice info) "—")]
       [:span {:class "text-slate-400 font-mono"}
        (str "  " (or sess-model (:model info) "(no model)"))]
       [:span {:class "text-slate-500 font-mono"}
        (str "  @ " (or sess-url (:url info) "(no endpoint)"))]
       (when (and sess-model (:model info) (not= sess-model (:model info)))
         [:div {:class "text-[0.62rem] text-amber-300 mt-0.5"}
          (str "this tab is running its own model; the saved default is "
               (:model info)
               ". Picking below changes THIS tab — use \"make default\" to change it for every project.")])
       (when (and (nil? sess-model) (nil? (:model info)))
         [:div {:class "text-[0.62rem] text-amber-300 mt-0.5"}
          "no model is set — pick one below, or add one from a known endpoint"])]

      ;; THE LIST
      (if (seq choices)
        (into [:div {:class "space-y-1.5"}]
              (for [c choices] ^{:key (:name c)} [named-model-row active c (in-force c)]))
        [:div {:class "rounded-md border border-dashed border-slate-700 p-3 text-[0.7rem] text-slate-500"}
         "no named models yet. Add one yourself — NAME it, type its URL (port "
         "included), pick the id it answers to. Or start from a known endpoint below: "
         "grog fills in the URL and, for a running server, the id it serves. Then pick "
         "it with /model <name>, or from here."])

      ;; the editor, when open
      (when editing [choice-form])

      ;; the CLONE strip, when a row's `clone` was pressed. It replaces the add/
      ;; template area for the moment: one question at a time, and the answer is
      ;; a name beside the name it is cloned from.
      (when (and cloning (not editing)) [choice-clone-strip])

      ;; otherwise: how to ADD. YOUR OWN endpoint comes first, because that is the
      ;; case the shipped catalogue cannot cover — a gateway, a relay, a server on
      ;; a port nobody has heard of. The baked-in endpoints are the shortcut below
      ;; it, not the only door.
      (when-not (or editing cloning)
        [:div {:class "border-t border-slate-700 pt-3 space-y-2"}
         [:div {:class "flex items-center gap-2"}
          [:button {:class "px-3 py-1.5 rounded-md bg-sky-500/15 border border-sky-500/50 text-sky-200 text-[0.7rem] font-medium"
                    :title "name a model yourself: a URL and the id it answers to"
                    :on-click #(rf/dispatch [:choice-new {}])} "+ add a model (your own URL)"]
          [:span {:class "text-[0.64rem] text-slate-500"}
           "give it a NAME, type its URL (port included), pick the id it serves"]]
         (template-picker)])

      ;; recents: the shortlist of models tried but never named
      (when (seq recents)
        [:div {:class "border-t border-slate-700 pt-3 space-y-1"}
         [:div {:class "flex items-center gap-2"}
          [:span {:class "text-[0.68rem] text-slate-400"} "recently used (unnamed)"]
          [:button {:class "ml-auto text-[0.62rem] text-slate-500 hover:text-slate-300"
                    :title "re-read the list"
                    :on-click #(rf/dispatch [:recents-fetch])} "↻"]]
         (into [:div {:class "space-y-0.5"}]
               (for [r recents] ^{:key (str (:url r) "|" (:model r))} [recent-row active r]))
         [:div {:class "text-[0.62rem] text-slate-500"}
          "a pick lands here automatically; save it as a name to keep it"]])

      ;; the message line, when an action (not the form) produced one
      (when (and msg (not editing))
        [:div {:class "text-[0.68rem] text-rose-300"} msg])

      [:div {:class "text-[0.62rem] text-slate-500 border-t border-slate-700 pt-2"}
       "a named model is one record — name, URL, model id — written in one step and "
       "picked by name: here, or with " [:code "/model <name>"] " (also "
       [:code "/model new <endpoint>"] " and " [:code "/model rm <name>"] ")."]]]))

(defn- seg-style-row
  "One kind's font / size / colour controls. Empty controls mean `inherit`, so
  clearing a field restores the stylesheet default for that kind."
  [kind]
  (let [styles @(rf/subscribe [:seg-styles])
        s (get styles kind)
        put! (fn [field value] (rf/dispatch [:set-seg-style kind field value]))
        font (name (or (:font s) :sans))]
    [:div {:class "flex items-center gap-2"}
     [:span {:class "w-32 shrink-0 text-[0.7rem] text-slate-400"} (get seg-kind-labels kind (name kind))]
     [:select {:value font
               :on-change #(let [v (.. % -target -value)]
                             (put! :font (when-not (= v "sans") (keyword v))))
               :class "rounded bg-[#121212] border border-slate-700 text-[0.7rem] text-slate-200 px-1 py-1"}
      [:option {:value "sans"} "body"]
      [:option {:value "mono"} "mono"]
      [:option {:value "serif"} "serif"]]
     [:input {:type "number" :min 8 :max 40
              :value (or (:size s) "")
              :placeholder "px"
              :on-change #(let [v (.. % -target -value)
                                n (js/parseInt v)]
                            (put! :size (if (js/isNaN n) nil n)))
              :class "w-16 rounded bg-[#121212] border border-slate-700 text-[0.7rem] text-slate-200 px-1 py-1"}]
     [:input {:type "color" :value (or (:color s) "#cbd5e1") :title "colour"
              :on-change #(put! :color (.. % -target -value))
              :class "h-6 w-8 rounded border border-slate-700 bg-transparent p-0"}]
     [:button {:class "text-[0.7rem] text-slate-500 hover:text-rose-300"
               :on-click #(rf/dispatch [:reset-seg-style kind])} "reset"]]))

(defn settings-dialog []
  "Appearance and voice. Model selection is NOT here — it is its own dialog
  (`models-dialog`), opened by the button below, the status bar's model line, or
  the toolbar's `model` button.

  Settings used to carry a provider combo, a raw model-id box and a catalogue
  list, and that is where the complaint came from: a font-size control and a
  four-part model editor sharing one panel, with no way to see which of the four
  had to be touched. Settings now shows the model that IS running, one line, and
  hands the whole subject to the dialog that owns it."
  (let [active @(rf/subscribe [:active])
        sess (get-in @(rf/subscribe [:sessions]) [active])]
    [overlay
     [:div {:class "card rounded-xl shadow-2xl p-4 space-y-3 w-[520px] max-h-[85vh] overflow-y-auto"}
      [:div {:class "flex items-baseline gap-3"}
       [:div {:class "text-slate-200 text-sm font-medium"} "Settings"]
       [:div {:class "text-[0.68rem] text-slate-500"} (str "project: " (:project sess))]]
      ;; the model, READ ONLY, with the way to change it. One line the user can
      ;; verify, and one button — no half-editors in here.
      [:div {:class "flex items-center gap-2 rounded-md border border-slate-700 bg-[#121212] px-2 py-1.5"}
       [:span {:class "text-[0.68rem] text-slate-500 shrink-0"} "model"]
       [:span {:class "text-[0.7rem] text-slate-200 flex-1 min-w-0 truncate"
               :title (str (:url sess))}
        (or (:model-choice sess) (:model-label sess) (:model sess) "(none set)")]
       [:button {:class "px-2 py-1 rounded-md bg-sky-500 text-slate-950 text-[0.7rem] font-medium shrink-0"
                 :on-click #(rf/dispatch [:dialog-open :models ""])} "change…"]]
      [:div {:class "border-t border-slate-700 pt-3 space-y-1"}
       [:label {:class "text-xs text-slate-400"} "font size"]
       [:div {:class "flex items-center gap-2"}
        [:button {:class "px-3 py-1 rounded bg-slate-800 border border-slate-700 text-slate-200"
                  :on-click #(rf/dispatch [:bump-font -1])} "A−"]
        [:span {:class "w-12 text-center text-slate-200 text-sm"} (str @(rf/subscribe [:font-size]) "px")]
        [:button {:class "px-3 py-1 rounded bg-slate-800 border border-slate-700 text-slate-200"
                  :on-click #(rf/dispatch [:bump-font 1])} "A+"]
        [:button {:class "px-3 py-1 rounded bg-slate-800 border border-slate-700 text-slate-400"
                  :on-click #(rf/dispatch [:set-font-size 16])} "reset"]]
       [:div {:class "text-[0.7rem] text-slate-500"} "Ctrl+= / Ctrl+- / Ctrl+0 · saved locally"]]
      ;; THE SEND KEY. A checkbox, because the choice is genuinely binary — and
      ;; it states BOTH halfs of the swap in words, since "reverse the keys" is
      ;; easy to read backwards and the label is the only thing standing between
      ;; a user and a paragraph that sends itself.
      (let [enter-sends? @(rf/subscribe [:enter-sends?])]
        [:div {:class "border-t border-slate-700 pt-3 space-y-1"}
         [:label {:class "text-xs text-slate-400"} "send key"]
         [:label {:class "flex items-start gap-2 cursor-pointer text-xs text-slate-300"}
          [:input {:type "checkbox"
                   :checked (boolean enter-sends?)
                   :on-change #(rf/dispatch [:set-enter-sends (.. % -target -checked)])
                   :class "mt-0.5 accent-sky-500"}]
          [:span "Enter sends · Ctrl+Enter is a newline"]]
         ;; THE NOTE MUST DESCRIBE THE STATE THE USER IS IN. It used to read
         ;; "unchecked: Ctrl+Enter sends…" unconditionally, so a checked box was
         ;; explained with the unchecked rule — the renderer test caught it by
         ;; rendering the dialog in both states. Now it names what is true now.
         [:div {:class "text-[0.7rem] text-slate-500"}
          (str (send-key-label enter-sends?) " sends, "
               (if enter-sends? "Ctrl+Enter" "Enter") " is a newline · "
               "Shift+Enter is always a newline · saved locally")]])
      [:div {:class "border-t border-slate-700 pt-3 space-y-1"}
       [:label {:class "text-xs text-slate-400"} "text per message type"]
       (for [k seg-kinds] ^{:key k} [seg-style-row k])
       [:div {:class "flex justify-end"}
        [:button {:class "text-[0.7rem] text-slate-500 hover:text-rose-300"
                  :on-click #(rf/dispatch [:reset-seg-styles])} "reset all"]]
       [:div {:class "text-[0.7rem] text-slate-500"}
        "font, size and colour for each message type · saved locally"]]
      [:div {:class "border-t border-slate-700 pt-3 space-y-1"}
       [:label {:class "text-xs text-slate-400"} "voice input"]
       [:div {:class "text-xs text-slate-300"}
        (let [st @(rf/subscribe [:voice])]
          (if (and st (:enabled st))
            (str "on · " (:engine st) " · max " (:maxSeconds st) "s")
            (str "off — " (or (:reason st) "set GROG_VOICE_COMMAND"))))]
       [:div {:class "text-[0.7rem] text-slate-500"}
        "mic + transcription stay on this machine; nothing is sent to the server"]]
      ;; every section in here saves itself the moment it is touched, so the
      ;; dialog has no Save — a button implying pending changes that do not exist
      ;; is its own kind of confusion.
      [:div {:class "flex gap-2 justify-end text-sm border-t border-slate-700 pt-3"}
       [:button {:class "px-3 py-1.5 rounded-md bg-slate-800 border border-slate-700 text-slate-300"
                 :on-click #(rf/dispatch [:dialog-close])} "close ✕"]]]]))

(defn- mcp-row
  "One shipped MCP server: label, what it gives you, and either a readiness word
  or the thing it wants first. `:configured?` is true/false when the spine could
  check cheaply, nil when it would need a secret-store probe (show the hint
  instead of a status)."
  [m]
  (let [c (:configured? m)
        n (:needs m)]
    ^{:key (:id m)}
    [:div {:class "flex items-baseline gap-3 text-sm"}
     [:span {:class "font-mono text-slate-300 shrink-0 w-32 truncate"} (:label m)]
     [:span {:class "text-slate-400 flex-1 min-w-0"} (:what m)]
     (cond
       (true? c)  [:span {:class "text-teal-300 text-[0.7rem] shrink-0"} "ready"]
       (false? c) [:span {:class "text-amber-300 text-[0.7rem] shrink-0 max-w-[14rem] text-right"}
                   (or n "needs setup")]
       n          [:span {:class "text-slate-500 text-[0.7rem] shrink-0 max-w-[14rem] text-right"} n]
       :else      [:span {:class "text-slate-500 text-[0.7rem] shrink-0"} "ready"])]))

(defn- bootstrap-panel
  "The getting-started landing: shown instead of the transcript when THIS launch
  wants onboarding (a fresh install, or a config home that was just seeded or
  reset). Renders fully OFFLINE — no model, no network. The composer stays live
  underneath, because `/secret` is handled locally and needs no brain.

  `configured?` reflects whether GROG ITSELF has a brain (its own key or a local
  endpoint). When it already does — a key survived the reset — the page says so
  and offers a way through to the transcript, rather than claiming there is no
  brain."
  []
  (let [docs @(rf/subscribe [:docs-dir])
        configured? @(rf/subscribe [:bootstrap-configured?])
        ;; onboarding tells the user which key sends — so it must read the
        ;; SETTING, not assume. This is the first screen a new user meets.
        send-label (send-key-label @(rf/subscribe [:enter-sends?]))
        mcps @(rf/subscribe [:bootstrap-mcps])]
    [:div {:class "flex-1 min-h-0 overflow-y-auto px-6 py-10 flex justify-center"}
     [:div {:class "max-w-2xl w-full space-y-5"}
      ;; the ouroboros emblem — the snake eating its own tail, the loop that says
      ;; "the app bootstraps itself". Art is <repo>/snake.png, kept current in
      ;; resources/public by scripts/sync-assets.js so it actually SHIPS with the
      ;; renderer. The on-error guard keeps the page intact if the art is ever
      ;; missing, rather than showing a broken-image glyph.
      [:div {:class "flex items-center gap-4"}
       [:img {:src "snake.png" :alt "ouroboros"
              :class "h-16 sm:h-20 w-auto max-w-[10rem] shrink-0 object-contain"
              :style {:filter "drop-shadow(0 0 18px rgba(46,199,205,0.35))"}
              :on-error (fn [e] (set! (.. e -target -style -display) "none"))}]
       [:div {:class "space-y-1"}
        [:div {:class "text-[0.7rem] uppercase tracking-widest seg-snark"} "getting started"]
        [:div {:class "text-2xl font-semibold text-slate-100"} "Bootstrap grog"]]]

      ;; what this actually IS — the wider point, not a vague "walk you through it"
      [:div {:class "text-sm text-slate-300 space-y-2"}
       [:p
        "This project is " [:span {:class "font-medium text-slate-100"} "ouroboros"]
        " — the snake eating its own tail. What is happening here is grog "
        [:span {:class "font-medium text-slate-100"}
         "bootstrapping an LLM to work inside this project"]
        ": me talking to myself, reading grog's own documentation, until there is a brain living here."]
       ;; THE point, stated plainly instead of buried in prose — the whole app in
       ;; one sentence. "Project by project" is load-bearing: each project is its
       ;; own loop, its own memory, its own chance to get smarter.
       [:p {:class "rounded-lg border border-teal-800/50 bg-teal-950/30 px-4 py-3 text-slate-100"}
        "Concept of GROG: a " [:span {:class "font-medium"} "vicious, deliberate cycle"]
        " that has the LLM eat its own tail and get smarter — "
        [:span {:class "font-medium"} "project by project"] "."]
       [:p
        "A " [:span {:class "font-medium text-slate-100"} "project"]
        " is where grog keeps its memory of one thing you work on — its notes, the conversation, "
        "its workspace, and the tools it is allowed to touch. Everything grog remembers belongs to a "
        "project, so two projects never bleed into each other. Keep as many as you like and move "
        "between them with " [:code "/project"] "."]
       [:p
        "ouroboros exists to get you running — it is not where your work lives. Once the brain is "
        "online, start the project you actually care about with "
        [:code "/project new <name>"] " and get on with it. This one stays behind as your reference "
        "copy of the documentation; come back whenever you want to read it."]]

      ;; the concrete job — or the all-clear
      (if configured?
        [:div {:class "rounded-xl border border-teal-700/60 bg-teal-950/40 p-4 text-sm text-teal-200"}
         "The brain is already online — grog found a working key (or a local endpoint). Nothing to fix: "
         "ask me anything, or point me at the docs."]
        [:div {:class "card rounded-xl p-4 space-y-3"}
         [:div {:class "text-slate-200 text-sm font-medium"} "Job 1 — get the brain online"]
         [:div {:class "text-sm text-slate-400"}
          "Two things, both yours to set. Nothing here guesses on your behalf."]
         [:ol {:class "list-decimal ml-5 space-y-2 text-sm text-slate-300"}
          [:li "Open " [:span {:class "text-slate-100"} "⚙ Settings"] " and set the provider and model "
           "to match what you actually have — grog thinks with whatever model you point it at, so this "
           "is the one setting that has to be right."]
          [:li "Hand grog the key with "
           [:code "/secret set LLM_API_KEY <value>"]
           " — type it straight into the composer below. It goes to your OS keychain and stays there; "
           "grog never echoes it back."]
          [:li "Send it (" [:span {:class "text-slate-100"} send-label]
           ") and this page steps aside for the transcript, so you can read the result — "
           "\"Stored … \" or the reason it failed. Bring the page back any time with "
           [:code "?"] " at the left edge of the Projects header."]
          [:li "Restart grog. This page retires the moment the brain is reachable."]]])

      ;; slash commands + how to get help
      [:div {:class "card rounded-xl p-4 space-y-3"}
       [:div {:class "text-slate-200 text-sm font-medium"} "Commands and help"]
       ;; the onboarding panel says the same thing in one clause, because a user
       ;; who has just been told "anything starting with / is a command" needs the
       ;; corollary: a command that does not exist is answered, not sent on.
       [:div {:class "text-sm text-slate-400"}
        "Anything you type that starts with " [:code "/"] " is a command, not a message to the model. "
        "Most of them ALSO have a UI trigger — a tab, a dialog, a key. Type " [:code "/help"] " any time "
        "and this exact list prints into the conversation — the two never drift. A "
        [:code "/word"] " that is not a command is answered here with a suggestion, so a typo "
        "costs no model turn."]
       ;; rows come from `help-rows` — the SAME data `/help` renders (see help-markdown)
       (into [:div {:class "grid grid-cols-[auto_1fr] gap-x-4 gap-y-1 text-sm"}]
             (mapcat (fn [[c d t]]
                       [(with-meta [:code {:class "text-slate-300"} c] {:key (str c ":cmd")})
                        (with-meta [:span {:class "text-slate-400"}
                                    d (when-not (= "—" t)
                                        [:span {:class "text-slate-500"} (str "  ·  " t)])]
                          {:key (str c ":desc")})])
                     help-rows))
       [:div {:class "text-[0.7rem] text-slate-500"}
        "Bare UI, no command: "
        (str/join " · " (map (fn [[k d]] (str k " — " d))
                             (ui-shortcuts @(rf/subscribe [:enter-sends?]))))]]

      ;; what else you can switch on — the MCP servers grog ships
      (when (seq mcps)
        [:div {:class "card rounded-xl p-4 space-y-3"}
         [:div {:class "text-slate-200 text-sm font-medium"} "Tools you can switch on"]
         [:div {:class "text-sm text-slate-400"}
          "These are grog's own MCP servers — capabilities I can use on this machine. They are all "
          "shipped and available; the ones with a note just want something first. Nothing here is "
          "required to chat."]
         ;; `into` (not a bare vector child) — a vector ON its own line would be read as a nested
         ;; element, not a list of children. Same rule that bit the markdown renderer.
         (into [:div {:class "space-y-2"}] (map mcp-row mcps))])

      ;; the short version, stated plainly
      [:div {:class "text-sm text-slate-300"}
       "The core of it: " [:span {:class "font-medium text-slate-100"} "⚙ Settings set to match your model"]
       ", and the " [:span {:class "font-medium text-slate-100"} "/secret"] " key. Everything else is optional."]

      [:div {:class "flex flex-wrap gap-2"}
       (when configured?
         [:button {:class "px-3 py-1.5 rounded-md bg-sky-500 text-slate-950 font-medium text-sm"
                   :on-click #(rf/dispatch [:dismiss-bootstrap])} "Start chatting"])
       [:button {:class "px-3 py-1.5 rounded-md bg-sky-500 text-slate-950 font-medium text-sm"
                 :on-click #(rf/dispatch [:open-doc "README.md"])} "Open README"]
       [:button {:class "px-3 py-1.5 rounded-md bg-slate-800 border border-slate-700 text-slate-300 text-sm"
                 :on-click #(rf/dispatch [:open-doc "USERS-GUIDE.md"])} "Users guide"]
       [:button {:class "px-3 py-1.5 rounded-md bg-slate-800 border border-slate-700 text-slate-300 text-sm"
                 :on-click #(rf/dispatch [:open-doc ""])} "Docs folder"]]
      (when docs
        [:div {:class "text-[0.7rem] text-slate-500 font-mono"} (str "docs: " docs)])]]))

(defn- drop-boot-card!
  "Remove the STATIC boot card that index.html paints before any JS runs. That
  card exists so the window is never an empty rectangle while the renderer
  bundle is parsed; once the real boot screen is on screen, it has done its job."
  []
  (when-let [el (.getElementById js/document "boot")]
    (set! (.. el -style -opacity) "0")
    (js/setTimeout (fn [] (when-let [e (.getElementById js/document "boot")]
                            (.remove e)))
                   240)))

(defn- boot-screen
  "The Indian-head test card, shown from the moment the window paints until a
  session is open (or the spine has told us onboarding is due) — i.e. while the
  spine is starting up. Unmounting this is what hands the screen to the matrix
  splash, so the test card is never on screen at the same time as the rain.

  The CARD IS THE WHOLE SCREEN: no caption, no status line. There is nothing
  here to say that the outline does not already say, and the text was the one
  part of it that changed with engine state."
  []
  (r/create-class
   {:component-did-mount (fn [_] (drop-boot-card!))
    :reagent-render
    (fn []
      [:div {:class "fixed inset-0 z-40 bg-black flex items-center justify-center overflow-hidden"}
       ;; VECTOR (the 3774 paths are vector; only the portrait is an embedded
       ;; raster): white knocked out as fill-opacity, ink #20A9C4 dimmed to
       ;; #0a333b at 30% opacity (the file says so itself). Scales to any window
       ;; size without resampling.
       [:img {:src "indian-head-cyan.svg"
              :alt "RCA Indian-head test pattern"
              :class "max-h-full max-w-full object-contain"}]])}))

(defn- shell []
  (let [active @(rf/subscribe [:active]) dialog @(rf/subscribe [:ui-dialog])
        boot? @(rf/subscribe [:bootstrap-needed?])
        refused @(rf/subscribe [:wire-refused])
        opened? @(rf/subscribe [:opened?])]
    (if-not (or opened? boot? refused)
      ;; boot phase: the spine is still coming up
      [boot-screen]
      ;; boot phase is over: make sure the static card cannot outlive it (a hot
      ;; reload into an already-open session would otherwise leave it covering
      ;; the app, because `boot-screen` — which normally removes it — never mounts)
      (do
        (r/after-render (fn [] (drop-boot-card!)))
        [:div {:class "app h-screen w-screen flex flex-col overflow-hidden"}
     [banner]
     ;; THE RAIL ON THE LEFT, THE CONVERSATION ON THE RIGHT. The tab strip is
     ;; gone: a slack-like tree is the navigation, so a session is reachable
     ;; whether or not this window holds a tab for it (the spine's own list is
     ;; what the tree is drawn from — see `projects-tree`). `min-w-0` on the
     ;; right-hand column is what allows the transcript to shrink to the space
     ;; that is left instead of being pushed off the edge.
     [:div {:class "flex-1 min-h-0 flex overflow-hidden"}
      [sidebar]
      [:div {:class "flex-1 min-w-0 min-h-0 flex flex-col overflow-hidden"}
      ;; THE WORKING SET sits ABOVE the transcript, always: it is the row of the
      ;; few sessions you are bouncing between, and a row you have to scroll to
      ;; is a row you do not glance at. Hidden by itself when fewer than two.
      (when (not boot?) [working-set-strip])
      (let [sessions @(rf/subscribe [:sessions])
            order @(rf/subscribe [:order])]
        (cond
          boot? [bootstrap-panel]

          ;; NOTHING SELECTED — the launch state. The splash is the window and
          ;; the rail to its left holds your projects; no session is active
          ;; until the user pokes one. The composer is DISABLED here on purpose
          ;; (`:send` needs a session id, and inventing one would open a
          ;; project the user did not ask for), so the hint below names the
          ;; controls that DO work rather than a prompt box that would swallow
          ;; the text.
          (nil? active)
          [:div {:class "relative flex-1 min-h-0"}
           [splash
            []
            (:version (get-in sessions (first order)))
            (if (seq @(rf/subscribe [:projects-tree]))
              "no session selected — pick one in the sidebar to pick up where it left off"
              "no projects yet — press + in the sidebar to start one")]]

          ;; keyed by session so switching sessions REMOUNTS the transcript — a
          ;; session you switch to opens at the bottom, not at the previous
          ;; one's scroll.
          :else ^{:key active} [transcript active]))
      ;; the model's question sits INLINE above the composer — non-modal, no
      ;; focus steal. (approval-dialog stays modal: a blocked turn needs a yes.)
      [question-panel]
      [composer]
      [status-bar]]]
     [approval-dialog]
     (when (= :projects dialog) [project-manager])
     (when (= :settings dialog) [settings-dialog])
     ;; The Models dialog is NOT gated on a session being open, unlike Settings:
     ;; a launch with no model at all is exactly the case where the user needs it,
     ;; and the getting-started page points here. The actions inside it that need
     ;; a session (picking) read the active id and are harmless when there is
     ;; none — the list, the editor and the templates all work regardless.
     (when (= :models dialog) [models-dialog])
     (when (= :sessions dialog) [sessions-dialog])
     (when (= :tabs dialog) [tabs-dialog])
     (when (= :spine dialog) [spine-dialog])
     ;; LAST, AND ON TOP OF EVERYTHING: a wire refusal is not a dialog you can
     ;; dismiss into a working app — nothing behind it works. It covers the
     ;; session UI rather than living beside it.
     (when refused [wire-refused-dialog])]))))

;; --- init ------------------------------------------------------------------

(defn ^:export init []
  (rf/dispatch-sync [:init])
  ;; restore the saved font size (font-zoom), then apply it
  (rf/dispatch-sync
   [:set-font-size
    (let [s (try (.getItem (.-localStorage js/window) "grog-web.font-size")
                 (catch :default _ nil))
          n (js/parseInt (or s "16"))]
      (if (js/isNaN n) 16 n))])
  ;; restore the per-kind transcript styles (font/size/colour overrides)
  (rf/dispatch-sync
   [:load-seg-styles
    (let [s (try (.getItem (.-localStorage js/window) "grog-web.seg-styles")
                 (catch :default _ nil))]
      (if s
        (try (js->clj (js/JSON.parse s) :keywordize-keys true)
             (catch :default _ {}))
        {}))])
  ;; restore the send key (Enter vs Ctrl+Enter). Checked = "1", absent = the
  ;; default Ctrl+Enter — so a fresh profile behaves exactly as grog always has.
  (rf/dispatch-sync
   [:load-enter-sends
    (= "1" (try (.getItem (.-localStorage js/window) send-key-local-storage-key)
                (catch :default _ nil)))])
  ;; THE WORKING SET comes back on launch — the last sessions you looked at,
  ;; newest first — so "where was I?" is answered before you touch anything.
  (rf/dispatch-sync [:load-working-set (load-working-set)])
  ;; THE RAIL FOLDED comes back on launch too: the column was folded when you
  ;; left, and a fold that resets is one you have to make every morning.
  (rf/dispatch-sync
   [:load-rail-folded
    (= "1" (try (.getItem (.-localStorage js/window) rail-folded-key)
                (catch :default _ nil)))])
  (.onNotify js/window.grogAPI
             (fn [msg] (rf/dispatch [:notify (js->clj msg :keywordize-keys true)])))
  ;; the log pane: every line the main process writes, and — if the pane was on
  ;; last launch — turn the feed back on so it is live from the start
  (.onLogLine js/window.grogAPI (fn [line] (rf/dispatch [:log-line line])))
  (when (= "1" (try (.getItem (.-localStorage js/window) "grog-web.log-open")
                    (catch :default _ nil)))
    (rf/dispatch [:toggle-log]))
  (.onFocus js/window.grogAPI (fn [f] (rf/dispatch [:focus (boolean f)])))
  ;; global shortcuts (§3.1)
  (.addEventListener
   js/document "keydown"
   (fn [e]
     (let [ctrl (.-ctrlKey e) shift (.-shiftKey e) k (.-key e)]
       (cond
         (and ctrl (= k "t")) (do (.preventDefault e) (rf/dispatch [:dialog-open :projects ""]))
         (and ctrl (= k "w")) (do (.preventDefault e) (rf/dispatch [:close-active]))
         (and ctrl (= k "Tab")) (do (.preventDefault e) (rf/dispatch [:cycle (if shift -1 1)]))
         (and ctrl (re-matches #"[1-9]" k)) (do (.preventDefault e) (rf/dispatch [:jump (js/parseInt k)]))
         (and ctrl shift (= (str/lower-case k) "e")) (do (.preventDefault e) (rf/dispatch [:export-html]))
         (and ctrl (= k "e")) (do (.preventDefault e) (rf/dispatch [:copy-transcript]))
         ;; the Models dialog, on a key: model selection is a first-class
         ;; activity now, not something buried behind ⚙. Ctrl+M works from
         ;; anywhere, including the boot screen and the getting-started page —
         ;; which is where a user who has no model yet needs it most.
         (and (not shift) ctrl (= (str/lower-case k) "m"))
         (do (.preventDefault e) (rf/dispatch [:dialog-open :models ""]))
         ;; the sessions list, on a key — same reasoning as Ctrl+M: "what is
         ;; running?" is a first-class question, not something behind one ⚙.
         (and ctrl shift (= (str/lower-case k) "s"))
         (do (.preventDefault e) (rf/dispatch [:dialog-open :sessions ""]))
         ;; THE TAB LIST, on a key. The strip's overflow control is discoverable
         ;; by mouse, but a user who has lost a tab should not have to first find
         ;; a count badge — Ctrl+Shift+T is the conventional gesture and it works
         ;; at any width, even when nothing is overflowing.
         (and ctrl shift (= (str/lower-case k) "t"))
         (do (.preventDefault e) (rf/dispatch [:dialog-open :tabs ""]))
         (and ctrl (or (= k "=") (= k "+"))) (do (.preventDefault e) (rf/dispatch [:bump-font 1]))
         (and ctrl (= k "-")) (do (.preventDefault e) (rf/dispatch [:bump-font -1]))
         (and ctrl (= k "0")) (do (.preventDefault e) (rf/dispatch [:set-font-size 16]))
         ;; Ctrl+B folds the rail: the conventional toggle-sidebar key (VS Code,
         ;; Slack), and the one control that has to work when the rail is
         ;; folded — the fold button is inside it, so it is unreachable once
         ;; the column is a strip (the strip keeps the button; this is the
         ;; second way, for a user who never saw the button).
         (and ctrl (= k "b")) (do (.preventDefault e) (rf/dispatch [:toggle-rail]))
         (and ctrl shift (= k " ")) (do (.preventDefault e) (rf/dispatch [:toggle-voice]))
         (= k "Escape") (rf/dispatch [:key-escape])
         :else nil))))
  ;; seed the expected socket path for the "unreachable at …" banner
  (-> (.socketPath js/window.grogAPI)
      (.then (fn [p] (rf/dispatch [:connected false p]))))
  ;; voice: ask the LOCAL engine (never the server) whether input is available
  (-> (.voiceStatus js/window.grogAPI)
      (.then (fn [s] (rf/dispatch [:voice-status (js->clj s :keywordize-keys true)])))
      (.catch (fn [_] nil)))
  ;; ASK THE SPINE which project to open (it decides — and on a fresh install it
  ;; seeds the getting-started project first), then open it. `:retry-open` asks
  ;; again on (re)attach if the server was not up yet.
  (rf/dispatch [:request-startup])
  (rdom/render [shell] (.getElementById js/document "app")))
