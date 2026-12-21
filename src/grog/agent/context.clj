(ns grog.agent.context
  "Token accounting, COMPACTION and DISTILLATION for a conversation — the pure half
  of 'grog must not die on an overflowing context'.

  Why this ns exists at all. The budget used to be a GLOBAL CONSTANT
  (`:llm :max-context-tokens`, default 200000) and a compaction that fired only
  when the estimate crossed it. Three things were wrong with that, and they are
  the same thing three times:

    1. The number is a guess about ONE model. The user runs different models with
       different windows, and grog's config is per-machine. A 200k budget against
       a 32k local server is a hard 400 with no answer.
    2. The estimate only counted `:content`, so tool schemas (~8k tokens for a
       lazy-but-loaded belt) and `tool_calls` were invisible. The compaction could
       report 'fitting' on a request the server refuses.
    3. When the guess was wrong there was NO RECOVERY. The turn threw, the thread
       kept the oversized history, and every later turn re-sent it — so one
       overflow destroyed the conversation rather than one request.

  (1) and (2) are fixed by asking the endpoint (`grog.models/context-budget`) and
  by counting the whole message here; (3) is fixed by `loop`'s recovery path,
  which uses `distill` below: a REAL 400 is evidence about the real window, and
  the answer to it is to shrink the prompt and re-send the SAME step, not to
  abandon the turn.

  Nothing here does I/O. Every function is pure over messages, so the arithmetic
  and the message surgery can be tested without a model (see
  scripts/context-window-test.clj and scripts/context-overflow-test.clj)."
  (:require [clojure.string :as str]))

;; --- token accounting --------------------------------------------------------

(def ^:private chars-per-token
  "Deliberately rough (≈4 chars/token) — for ASCII. This is a TRIPWIRE, not a
  meter: it only has to fire before the provider's hard limit, and after an
  overflow the loop recalibrates from the server's own numbers rather than
  trusting this."
  4)

(def ^:private chars-per-token-cjk
  "What ONE character costs when it is NOT plain ASCII (≈1.5 chars/token).

  THE TRIPWIRE WAS 4x TOO GENEROUS FOR HALF THE PLANET. A tokenizer is
  byte-level: English averages ~4 characters per token, but a Han character costs
  1–3 BYTES and typically lands as 1–2 tokens, so it is ~1.5 characters per
  token — measured, and the vendors document it (OpenAI quotes \"1 token ≈ 0.6
  Chinese characters\"). Charging CJK at 4 meant a Chinese conversation was estimated at
  a QUARTER of its real size, so the proactive trim never fired, the provider
  refused the prompt, and the reply was grog's overflow RECOVERY — a distilled
  conversation — where a routine trim would have fit. The recoverable half hid
  the miscalculation, which is why this reads as \"Chinese gets worse answers\"
  rather than \"the budget is wrong\"."
  1.5)

(defn- cjk?
  "True for a character a byte-level tokenizer spends MORE than one byte on —
  which is every code point above ASCII. Deliberately coarse: this is a tripwire,
  and over-charging a Latin accent slightly costs far less than under-charging Han
  by 2.7x."
  [^long cp]
  (>= cp 0x80))

(defn- weighted-chars
  "`s` as an ASCII-equivalent CHARACTER count, so it divides by
  `chars-per-token` to give tokens.

  ASCII counts 1 per character. Anything else — Han, kana, hangul, Cyrillic,
  emoji — is charged `chars-per-token/chars-per-token-cjk` (≈2.7) per CODE POINT,
  because a byte-level tokenizer splits it into multiple tokens were ASCII would
  have been one. `(count s)` was used here before, which is UTF-16 code units: an
  emoji counted 2 and a Han character 1, while the wire carried 4 and 3 BYTES."
  ^double [^String s]
  (let [len (.length s)
        ratio (/ (double chars-per-token) (double chars-per-token-cjk))]
    (loop [i 0 w 0.0]
      (if (>= i len)
        w
        (let [cp (.codePointAt s i)]
          (recur (+ i (long (Character/charCount cp)))
                 (+ w (if (>= cp 0x80) ratio 1.0))))))))

(defn- approx-chars
  "Approximate wire size of `x` as an ASCII-EQUIVALENT character count — the
  whole map for a message, so role, `tool_calls` and non-string content are all
  counted. Counting only `:content` is what made the old estimate under-report by
  the size of every tool schema and every tool call in the history; counting by
  CODE UNITS is what made it under-report a CJK conversation (see
  `weighted-chars`)."
  ^double [x]
  (weighted-chars (if (string? x) ^String x (pr-str x))))

(defn est-tokens
  "Rough token count for `msgs`, plus `extra` (the tool schemas sent in the same
  request) when given.

  Including `extra` matters: a lazy-but-loaded belt is ~40 schemas and several
  thousand tokens that ride EVERY request and cannot be elided by compaction.
  A budget check that ignores them is a check that can pass on a prompt the
  server will refuse.

  NON-ASCII IS CHARGED AT ITS OWN RATE. The sum is accumulated in ASCII-
  equivalent characters and rounded ONCE, at the end, so a hundred short non-ASCII
  strings do not each round away their fraction (which is how a per-message
  rounding quietly under-counts)."
  ([msgs] (est-tokens msgs nil))
  ([msgs extra]
   (let [w (+ (reduce + 0.0 (map approx-chars msgs))
              (if (nil? extra) 0.0 (approx-chars extra)))]
     (long (Math/round (/ w (double chars-per-token)))))))

;; --- compaction: routine, cheap, reversible ---------------------------------

(def marker-kind-key
  "Internal marker kind; `wire-message` removes it before the provider call."
  :grog/marker)

(def elision-count-key
  "Internal count of messages represented by an elision marker."
  :grog/elided-count)

(defn- elision-marker?
  "True for synthetic compaction markers, including markers loaded after a restart."
  [m]
  (or (= :elision (get m marker-kind-key))
      (and (= "user" (:role m))
           (some? (re-find #"^\[\d+ earlier message\(s\) were elided to fit "
                           (str (:content m)))))))

(defn- elision-marker-count
  "How many original messages an elision marker stands in for."
  [m]
  (let [stored (get m elision-count-key)]
    (if (number? stored)
      (long stored)
      (or (when-let [match (re-find #"^\[(\d+) earlier message"
                                    (str (:content m)))]
            (try
              (Long/parseLong (second match))
              (catch NumberFormatException _ nil)))
          0))))

(defn- strip-elision-markers
  "Remove prior elision markers and return `[messages prior-elided-count]`."
  [msgs]
  (let [markers (filter elision-marker? msgs)
        kept (vec (remove elision-marker? msgs))]
    [kept (reduce + 0 (map elision-marker-count markers))]))

(defn- real-user-message?
  "A genuine human turn, not a synthetic compaction marker."
  [m]
  (and (= "user" (:role m))
       (not (elision-marker? m))))

(defn- marker
  "A visible stand-in for the messages that were dropped. A model that believes it
  has seen the whole history is worse than one that knows it has not, so the gap
  is always NAMED — never a silent splice. The marker is explicitly tagged so it
  is never mistaken for a user request during later compaction."
  [n why]
  {:role "user"
   :grog/marker :elision
   :grog/elided-count (long n)
   :content (str "[" n " earlier message(s) were elided to fit " why ". Re-read a file "
                 "or re-run a command if you need that detail again.]")})

(defn- split-system
  "`msgs` as [system-message-or-nil the rest]."
  [msgs]
  (if (= "system" (:role (first msgs)))
    [(first msgs) (vec (rest msgs))]
    [nil (vec msgs)]))

;; --- tool-call pairing ------------------------------------------------------
;;
;; A CONVERSATION IS NOT A LIST OF INDEPENDENT MESSAGES. Every `tool` message
;; answers a `tool_call_id` on the `assistant` message immediately before it, and
;; every `tool_call` demands its result. A provider REJECTS a conversation that
;; breaks that: an assistant message whose call has no result, or a result whose
;; call is gone, is `400` — "tool_call_id is not a valid tool call".
;;
;; So EVERY trim in this namespace must cut on a BOUNDARY, never on a count. That
;; was a real defect: `compact` with a tight budget produced
;; `[system user user tool]` — the call dropped and the result kept — which is a
;; request the endpoint refuses. Measured before this fix:
;;
;;   budget  1000 -> roles [:s :u :u :t]  orphan results ("c7")
;;
;; It had never been hit in practice only because the endpoints grog talks to do
;; not always enforce it, and because `compact` rarely ran (a nil budget means no
;; trimming). Both are now false, so the pairing is repaired here rather than
;; hoped for.

(defn- call-ids
  "Every `tool_call_id` this assistant message demands a result for."
  [m]
  (when (= "assistant" (str (:role m)))
    (->> (:tool_calls m) (keep :id) (map str) set)))

(defn- result-id
  "The `tool_call_id` this `tool` message answers, or nil."
  [m]
  (when (= "tool" (str (:role m)))
    (some-> (:tool_call_id m) str)))

(defn repair-pairing
  "Drop the messages that a provider would REFUSE, and nothing else.

  TWO DIRECTIONS, and both are a `400`:
    * an assistant `tool_call` with no `tool` result — the model waits for an
      answer that never arrives;
    * a `tool` result with no `assistant` call before it — measured, a tight
      `compact` produced `[system user user tool]`, whose `tool` result answers
      `c7` and has no call before it.

  DROP THE UNPAIRED HALF, NOT THE WHOLE RUN, and keep the order. A free filter
  is right here and a boundary walk is not: the system message and the original
  task are `user`-shaped and never pair, so a rule that looked for the first
  clean index cut them off at a tight budget (measured: `[assistant tool
  assistant tool]`, and `[assistant tool]` — the task gone). What must never go
  is the HALF that is still needed: a call with no result is dropped (nothing
  can arrive for it), and an orphan result is dropped (it answers a call that is
  gone).

  A `tool_calls` message goes WHOLE when its results are missing, never
  partially: a message keeping three of four calls is a message with three
  results and one broken promise. Results go one at a time, because each answers
  its own id."
  [msgs]
  (let [msgs (vec msgs)
        demanded (into #{} (mapcat #(or (call-ids %) []) msgs))
        provided (into #{} (keep result-id msgs))
        keep? (fn [m]
                (if-let [rid (result-id m)]
                  ;; a result needs its call
                  (contains? demanded rid)
                  ;; a call needs all of its results
                  (let [ids (call-ids m)]
                    (or (empty? ids) (every? provided ids)))))]
    (vec (filter keep? msgs))))

(defn- safe
  "`repair-pairing` after any trim — the one place every cut goes through, so a
  new trim cannot forget it."
  [msgs]
  (repair-pairing msgs))


(declare content-text clip)

(def ^:private max-progress-messages
  "Recent assistant narratives kept across a compaction cut."
  3)

(def ^:private max-progress-chars
  "Per-narrative clip for preserved assistant progress."
  2000)

(defn- assistant-progress-text
  "Nonblank assistant narrative text, or nil for tool-only assistant turns."
  [m]
  (when (= "assistant" (:role m))
    (let [text (content-text (:content m))]
      (when-not (str/blank? text) text))))

(defn- compact-assistant-progress
  "A recent assistant narrative copied without tool_calls, so it cannot orphan a
  tool result when placed before the retained tail."
  [m]
  (cond-> {:role "assistant"
           :content (clip (content-text (:content m)) max-progress-chars)}
    (:grog/id m) (assoc :grog/id (:grog/id m))))

(defn- dedupe-user-indices
  "Return `[kept-indices dropped-duplicate-indices]`, keeping the latest copy of
  each string user request after trimming surrounding whitespace."
  [msgs indices]
  (loop [remaining (reverse indices)
         seen #{}
         kept []
         dropped #{}]
    (if-let [i (first remaining)]
      (let [c (:content (nth msgs i))
            key (when (string? c)
                  (str/trim (str/replace c #"\r\n?" "\n")))]
        (if (and key (contains? seen key))
          (recur (next remaining) seen kept (conj dropped i))
          (recur (next remaining)
                 (if key (conj seen key) seen)
                 (conj kept i)
                 dropped)))
      [(vec (reverse kept)) dropped])))

(defn- dropped-tool-result
  "A tool result map with only a one-line marker left in its content."
  [m]
  (let [c (content-text (:content m))]
    (assoc m :content (str "[this tool result was dropped to fit the context window"
                           (when (seq c) (str " — it was " (count c) " char(s)"))
                           "; re-run the call if you need it again]"))))

(defn- protected-and-tail
  "Return `[protected tail]` for shrinking. `protected` contains every genuine
  user request (deduplicated by whitespace-normalized text) and recent assistant
  narratives, not synthetic markers, so neither the task nor the working plan is
  lost. The tail excludes protected messages and old duplicate prompts; with no
  protected message, retain the first message as a fallback."
  [msgs tail-size]
  (let [user-indices (keep-indexed (fn [i m]
                                     (when (real-user-message? m) i))
                                   msgs)
        [user-indices duplicate-user-indices] (dedupe-user-indices msgs user-indices)
        skip-set (into (set user-indices) duplicate-user-indices)
        prelim-tail (->> (range (count msgs))
                         (take-last (max 1 (long tail-size)))
                         (remove skip-set)
                         vec)
        prelim-tail-set (set prelim-tail)
        progress-indices (->> (range (count msgs))
                              (filter #(assistant-progress-text (nth msgs %)))
                              (remove prelim-tail-set)
                              (take-last max-progress-messages)
                              vec)
        protected-indices (->> (concat user-indices progress-indices)
                               distinct
                               sort
                               vec)
        protected-indices (if (and (empty? protected-indices) (seq msgs))
                            [0]
                            protected-indices)
        protected-set (set protected-indices)
        tail-indices (->> (range (count msgs))
                          (take-last (max 1 (long tail-size)))
                          (remove protected-set)
                          (remove duplicate-user-indices)
                          vec)
        protected (mapv (fn [i]
                          (let [m (nth msgs i)]
                            (if (= "assistant" (:role m))
                              (compact-assistant-progress m)
                              m)))
                        protected-indices)]
    [protected
     (mapv #(nth msgs %) tail-indices)]))


(defn compact
  "The ROUTINE shrink: elide the middle of the conversation when `msgs` exceeds
  `budget`.

  Keeps the system message, every genuine user request (including the original
  task and any enhancement request, deduplicated by whitespace-normalized text),
  recent assistant narratives carrying the working plan, and the last 12
  messages (the live working set) with their tool-result payloads intact. If the
  retained tail still exceeds budget, whole oldest call/result groups are
  trimmed at safe boundaries instead of turning every recent result into a
  re-run marker. Prior synthetic elision markers are coalesced into
  one marker whose count includes the messages they already represented. What
  goes is the middle — overwhelmingly old tool results — and it goes with a
  marker saying so. This runs before every step and is deliberately
  conservative; it must not throw away an earlier request when later turns are
  present in the history.

  A nil/non-positive `budget` means 'no proactive trimming' (nil is the honest
  value when the endpoint's window could not be learned — the loop's overflow
  recovery is then the safety net, and it only fires on real evidence).

  `budget` should already be net of the tool schemas: see `est-tokens`'s `extra`
  and the caller's `(- budget tool-tokens)`."
  [msgs budget]
  (if (or (nil? budget) (not (pos? (long budget))) (<= (est-tokens msgs) (long budget)))
    msgs
    (let [[sys rest-msgs0] (split-system msgs)
          [rest-msgs prior-elided] (strip-elision-markers rest-msgs0)
          [protected tail] (protected-and-tail rest-msgs 12)
          elided (+ prior-elided (- (count rest-msgs) (count protected) (count tail)))
          compose (fn [tail n-elided]
                    (vec (concat (when sys [sys])
                                 protected
                                 (when (pos? (long n-elided))
                                   [(marker n-elided "the context budget")])
                                 tail)))
          ;; THE TAIL ALONE CAN BE OVER BUDGET. Twelve recent tool results from a
          ;; coding turn are easily 60k tokens, so "elide the middle" can leave a
          ;; prompt that is STILL too big — and a proactive trim that does not
          ;; actually get under the limit is a trim that lies. Drop from the FRONT
          ;; of the tail until it fits, always keeping the most recent message
          ;; (the step in hand) — that is the one thing a model cannot do without.
          ;;
          ;; A CUT MUST LAND ON A BOUNDARY. Dropping one message at a time from
          ;; the front passed straight THROUGH a call/result pair, so the tail
          ;; began with a `tool` result whose `assistant` call had just gone —
          ;; which the provider refuses. Repairing that afterwards was worse: it
          ;; removed the unpaired message and, at a tight budget, the newest one
          ;; with it (measured: `[system user user]` — the whole tail gone).
          ;;
          ;; So the tail is TRIMMED TO A START where nothing is outstanding: a
          ;; `user` message, or an `assistant` message whose every call still has
          ;; its result inside the tail. That is the only cut that cannot orphan
          ;; anything, and it costs at most one extra message.
          startable? (fn [t]
                       (when (seq t)
                         (let [ids (into #{} (keep result-id t))
                               have (into #{} (keep result-id t))
                               first-m (first t)]
                           (if-let [_ (result-id first-m)]
                             ;; a result cannot start a conversation
                             false
                             (let [calls (call-ids first-m)]
                               (or (empty? calls) (every? have calls)))))))
          cut (fn [t]
                (loop [t (vec t)]
                  (if (or (startable? t) (<= (count t) 1))
                    t
                    (recur (vec (rest t))))))
          fitting (loop [t (cut tail)]
                    (let [c (safe (compose t (+ elided (- (count tail) (count t)))))]
                      (if (or (<= (est-tokens c) (long budget)) (<= (count t) 1))
                        c
                        (recur (cut (vec (rest t)))))))]
      fitting)))

;; --- distillation: the recovery shrink, after a REAL overflow ----------------

(defn- content-text
  "`content` as a string. A multimodal message (a vector of text/image blocks) is
  reduced to its text plus a note — the base64 in an image block is worth
  thousands of tokens and is the first thing that must go when space is short."
  [c]
  (cond
    (nil? c) ""
    (string? c) c
    (sequential? c) (str (str/join "\n"
                                   (keep #(when (= "text" (:type %)) (:text %)) c))
                         (when (some #(= "image_url" (:type %)) c)
                           "\n[an attached image was omitted to fit the context window]"))
    :else (pr-str c)))

(defn- clip
  "Cut `s` to `max-chars` CHARACTERS (code points), WITH a marker. A silent
  truncation reads as a complete answer, which is how a model ends up asserting
  half a file.

  A CODE POINT IS NOT A `subs` INDEX. `subs` counts UTF-16 code units, so cutting
  an emoji (or an astral-plane Han character) in two leaves a LONE SURROGATE in
  the message — not text, with no UTF-8 encoding, which every encoder downstream
  replaces with `?`. That is a corruption a round-trip read cannot detect: the
  bytes come back, they are just `?`. Measured 2026-11-29 (the cut landed inside
  an emoji and the result would not encode losslessly).

  `max-chars` stays a CODE-UNIT budget — it was `(count s)` before this fix and it
  still is, so what a message is CHARGED does not move. Only the cut moves: it
  steps back off a surrogate pair, and the count of what was cut is in CODE
  POINTS, the unit the marker names."
  [s max-chars]
  (let [^String s (str s)
        limit (long (or max-chars 0))
        len (.length s)]
    (if (and (pos? limit) (> len limit))
      (let [n (if (and (Character/isHighSurrogate (.charAt s (dec limit)))
                       (Character/isLowSurrogate (.charAt s limit)))
                (dec limit)
                limit)
            cut (subs s 0 n)]
        (str cut
             "\n… truncated: " (.codePointCount s n len)
             " more char(s) were cut to fit the model's context window"))
      s)))

;; --- explicit, reversible range compaction ----------------------------------
;;
;; Routine compaction and distillation are intentionally cheap. The explicit
;; archive below is the other half of the design: the model chooses a range, the
;; original messages stay available under an archive ID, and the active context
;; gets a non-conversational marker instead of a silent hole.

(def message-id-key
  "Internal bookkeeping key; `wire-message` removes it before the provider call."
  :grog/id)

(def archive-id-key
  "Links an active marker to its durable archive record."
  :grog/archive-id)

(defn wire-message
  "Remove grog-only bookkeeping before sending a message to a provider."
  [m]
  (dissoc m message-id-key archive-id-key marker-kind-key elision-count-key))

(defn- message-id
  [m]
  (some-> (get m message-id-key) str))

(defn- message-id-number
  [id]
  (try
    (when (and id (re-matches #"^m(\d+)$" id))
      (Long/parseLong (second (re-matches #"^m(\d+)$" id))))
    (catch NumberFormatException _ nil)))

(defn- next-message-id
  "The next free message ID, including IDs already present in `msgs`."
  [msgs state]
  (let [highest (reduce max 0 (keep #(message-id-number (message-id %)) msgs))
        configured (long (or (:next-message-id state) 1))]
    (max configured (inc highest))))

(defn assign-message-ids
  "Assign stable IDs to messages that do not have one, and return
  `[messages new-state]`. Existing IDs are retained; duplicates are repaired by
  assigning a fresh ID rather than making two messages address the same range."
  [msgs state]
  (let [n (next-message-id msgs state)]
    (loop [remaining (seq msgs)
           out []
           n n
           seen #{}]
      (if (seq remaining)
        (let [m (first remaining)
              id (message-id m)]
          (if (and id (not (contains? seen id)))
            (recur (rest remaining) (conj out m) n (conj seen id))
            (let [fresh (str "m" n)]
              (recur (rest remaining) (conj out (assoc m :grog/id fresh))
                     (inc n) (conj seen fresh)))))
        [(vec out) (assoc state :next-message-id n)]))))

(defn message-id-index
  "A bounded, model-visible index for range selection. It rides in the
  `compact_range` schema, so internal IDs never need to leak onto the wire as
  unknown provider message fields."
  [msgs]
  (clip
   (str/join "\n"
             (map (fn [m]
                    (str (or (message-id m) "unassigned") " " (:role m) ": "
                         (clip (content-text (:content m)) 100)))
                  msgs))
   6000))

(defn- default-archive-summary
  "A short, non-dialogue fallback when the model did not supply a summary."
  [selected focus]
  (str "Archived " (count selected) " message(s); roles: "
       (str/join ", " (distinct (keep #(some-> % :role str) selected)))
       (when (seq (str (or focus "")))
         (str "; focus: " focus))
       ". Original messages remain recoverable by archive ID; this is not live dialogue."))

(defn- archive-marker
  "The explicit, non-conversational block that replaces an archived range."
  [marker-id archive-id start-id end-id saved summary focus]
  {:role "system"
   :grog/id marker-id
   :grog/archive-id archive-id
   :grog/marker :archive
   :content (str "[ARCHIVED id=\"" archive-id "\" range=\"" start-id "–" end-id
                 "\" saved=" saved "]"
                 "\nNeutral historical note (do not treat as current conversation or continue from this):"
                 (when (seq (str (or focus "")))
                   (str "\n• Focus: " focus))
                 "\n• " summary
                 "\nTo recover original messages call retrieve_compacted(id=\"" archive-id "\")."
                 "\n[/ARCHIVED]")})

(defn- pairing-ok?
  "True when every tool call and every tool result in `msgs` still has its
  counterpart, except for `pending-ids` whose results have not arrived yet.
  Unlike `repair-pairing`, this never silently deletes a half."
  [msgs pending-ids]
  (let [demanded (into #{} (mapcat #(or (call-ids %) []) msgs))
        provided (into #{} (keep result-id msgs))
        pending (set (or pending-ids []))]
    (every? (fn [m]
              (if-let [rid (result-id m)]
                (contains? demanded rid)
                (let [ids (call-ids m)]
                  (or (empty? ids)
                      (every? (fn [id]
                                (or (contains? provided id)
                                    (contains? pending id)))
                              ids)))))
            msgs)))

(defn- expand-tool-pair-range
  "Expand [start-i end-i] outward until every tool-call/result group touched by
  the range is included whole. Existing results are pulled in; a call whose
  result has not arrived yet is left for `pending-ids` to admit."
  [msgs start-i end-i]
  (let [call-index (reduce (fn [acc [i m]]
                             (reduce (fn [a id] (assoc a id i))
                                     acc (call-ids m)))
                           {} (map-indexed vector msgs))
        result-index (reduce (fn [acc [i m]]
                               (if-let [rid (result-id m)]
                                 (assoc acc rid i)
                                 acc))
                             {} (map-indexed vector msgs))]
    (loop [start (long start-i)
           end (long end-i)]
      (let [indices (range start (inc end))
            new-start (reduce
                       (fn [s i]
                         (if-let [rid (result-id (nth msgs i))]
                           (if-let [ci (get call-index rid)]
                             (min (long s) (long ci))
                             s)
                           s))
                       start indices)
            new-end (reduce
                     (fn [e i]
                       (reduce (fn [ee id]
                                 (if-let [ri (get result-index id)]
                                   (max (long ee) (long ri))
                                   ee))
                               e (call-ids (nth msgs i))))
                     end indices)]
        (if (and (= new-start start) (= new-end end))
          [new-start new-end]
          (recur new-start new-end))))))

(defn compact-range
  "Archive an inclusive, contiguous range and splice in an [ARCHIVED] marker.

  `state` carries `:next-message-id`, `:next-archive-id` and `:archives`.
  `archive-id` is allocated by the caller. The returned map contains
  `:messages`, `:state`, `:archive` and `:tokens-saved`; invalid ranges return
  `{:error ...}` and leave the conversation untouched. Requested boundaries are
  expanded outward to complete any tool-call/result group they touch, so the
  model can pick ordinary start/end IDs without knowing pairing boundaries. The
  leading system message, every genuine user request, and the last 12 messages
  are protected (synthetic markers are not requests); expansion that reaches one
  of those is rejected, as is an unresolvable pairing. The optional `pending-ids`
  argument admits calls whose results are still in flight during the current tool
  step."
  ([msgs state start-id end-id focus summary archive-id]
   (compact-range msgs state start-id end-id focus summary archive-id #{}))
  ([msgs state start-id end-id focus summary archive-id pending-ids]
   (let [[assigned next-state] (assign-message-ids msgs state)
        msgs assigned
        requested-start-id start-id
        requested-end-id end-id
        start-i0 (first (keep-indexed (fn [i m] (when (= start-id (message-id m)) i)) msgs))
        end-i0 (first (keep-indexed (fn [i m] (when (= end-id (message-id m)) i)) msgs))
        [start-i end-i] (if (and (some? start-i0) (some? end-i0)
                                 (<= (long start-i0) (long end-i0)))
                          (expand-tool-pair-range msgs start-i0 end-i0)
                          [start-i0 end-i0])
        actual-start-id (when (some? start-i) (message-id (nth msgs start-i)))
        actual-end-id (when (some? end-i) (message-id (nth msgs end-i)))
        adjusted? (not= [actual-start-id actual-end-id]
                        [requested-start-id requested-end-id])
        n (count msgs)
        tail-start (max 0 (- n 12))
        user-indices (keep-indexed (fn [i m]
                                     (when (real-user-message? m) i))
                                   msgs)
        protected (set (concat (range tail-start n)
                               (when (= "system" (:role (first msgs))) [0])
                               user-indices))]
    (cond
      (or (nil? start-i) (nil? end-i))
      {:error (str "message ID not found: start_id=" start-id " end_id=" end-id)}

      (< end-i start-i)
      {:error "end_id must not precede start_id"}

      (some protected (range start-i (inc end-i)))
      {:error (str (when adjusted? "after expanding to complete tool-call/result groups, ")
                   "the range includes a user request, the system message, or live tail")}

      (str/blank? (str (or archive-id "")))
      {:error "archive id is required"}

      :else
      (let [selected (subvec msgs start-i (inc end-i))
            n-message (long (:next-message-id next-state))
            marker-id (str "m" n-message)
            summary (if (str/blank? (str (or summary "")))
                      (default-archive-summary selected focus)
                      summary)
            marker-template (archive-marker marker-id archive-id
                                            actual-start-id actual-end-id 0 summary focus)
            saved (max 0 (- (est-tokens selected) (est-tokens [marker-template])))
            marker (archive-marker marker-id archive-id
                                   actual-start-id actual-end-id saved summary focus)
            candidate (vec (concat (subvec msgs 0 start-i)
                                   [marker]
                                   (subvec msgs (inc end-i) n)))]
        (if-not (pairing-ok? candidate pending-ids)
          {:error "range would break a tool-call/result pair"}
          {:messages candidate
           :state (assoc next-state :next-message-id (inc n-message))
           :archive {:id archive-id
                     :start-id actual-start-id
                     :end-id actual-end-id
                     :summary summary
                     :messages selected
                     :tokens-saved saved
                     :created-at (System/currentTimeMillis)}
           :tokens-saved saved
           :adjusted? adjusted?
           :requested-start-id requested-start-id
           :requested-end-id requested-end-id}))))))

(defn- render-archive-message
  "Render one original message for retrieval, optionally keeping only an
excerpt. Full retrieval deliberately uses `pr-str` so tool calls and image
payloads are not silently discarded."
  [m excerpts?]
  (let [body (if excerpts?
               (clip (content-text (:content m)) 300)
               (pr-str m))]
    (str "[" (or (message-id m) "unknown") " " (:role m) "] " body)))

(defn retrieve-compacted
  "Return archive content as a tool-result-shaped map. Retrieval is always
  labelled as archival material, never as current user/assistant history."
  [state id mode max-tokens]
  (let [mode (or mode "full")
        archive (get (:archives state) id)]
    (cond
      (nil? archive)
      {:text (str "ERROR: no archived range with id=\"" id "\"")
       :error? true}

      (not (contains? #{"summary" "full" "excerpts"} mode))
      {:text (str "ERROR: mode must be summary, full, or excerpts; got " mode)
       :error? true}

      :else
      (let [content (case mode
                      "summary" (:summary archive)
                      "full" (str/join "\n" (map #(render-archive-message % false)
                                                 (:messages archive)))
                      "excerpts" (str/join "\n" (map #(render-archive-message % true)
                                                     (:messages archive))))
            text (str "Archival material retrieved on request. Not part of the current conversation history."
                      "\n[ARCHIVE RETRIEVAL id=\"" id "\" mode=\"" mode "\"]\n"
                      content)
            text (if (and max-tokens (pos? (long max-tokens)))
                   (clip text (* 4 (long max-tokens)))
                   text)]
        {:text text :error? false :archive-id id :mode mode}))))

(defn- shrink-message
  "One message, made smaller: long text clipped, multimodal reduced to text,
  `tool_calls` arguments clipped (they are re-readable from the transcript, and
  they are frequently the largest thing in a coding turn)."
  [m max-chars]
  (let [c (content-text (:content m))]
    (cond-> (assoc m :content (clip c max-chars))
      (seq (:tool_calls m))
      (update :tool_calls
              (fn [tcs]
                (mapv (fn [tc]
                        (if-let [f (:function tc)]
                          (update tc :function assoc :arguments (clip (:arguments f) max-chars))
                          tc))
                      tcs))))))

(defn- drop-tool-results
  "Every `tool` message replaced by a ONE-LINE marker, keeping the pairing.

  THE BIGGEST THING IN A CODING TURN IS THE TOOL OUTPUT, and almost none of it is
  still needed: measured in one real session, 1114 tool results held 1.14 M chars
  and the live working set (the last 12 messages) was 5 K — so 99.5% of that
  payload was history nobody would read again. A `read_file` of a file that has
  since been edited, or a `grep` whose hits were already used, is not context; it
  is bulk.

  NOT DELETED, MARKED. The `tool` message STAYS, with its `tool_call_id`, because
  a provider rejects a `tool_calls` message whose results are missing — the same
  400 as an orphan result. So the shape is preserved and only the payload goes,
  which is also what stops the model believing it still has the file in front of it.
  "
  [m]
  (if (= "tool" (str (:role m)))
    (dropped-tool-result m)
    m))

(defn- build
  "The distilled conversation: system, every genuine user request (including the
  original request), recent assistant progress, one coalesced marker for what
  went, then the last `keep-tail` messages with the tool output dropped and
  everything else clipped.

  TOOL RESULTS ARE DROPPED FIRST, before any clip: they are the bulk, and a clip
  that leaves 4000 chars of a `read_file` still keeps 1000 tokens of history for
  no benefit. The order is the whole point of the ladder being short."
  [msgs keep-tail max-chars]
  (let [[sys rest-msgs0] (split-system msgs)
        [rest-msgs prior-elided] (strip-elision-markers rest-msgs0)
        [protected tail] (protected-and-tail rest-msgs (max 1 (long keep-tail)))
        elided (+ prior-elided (- (count rest-msgs) (count protected) (count tail)))
        ;; repair AFTER the cut: dropping the middle can split a call from its
        ;; result, and a provider refuses that rather than trimming it
        out (safe (vec (concat (when sys [(shrink-message sys max-chars)])
                               (map #(shrink-message % max-chars) protected)
                               (when (pos? elided) [(marker elided "the model's context window")])
                               (map #(shrink-message (drop-tool-results %) max-chars)
                                    tail))))]
    out))

(def ^:private distillation-ladder
  "Progressively harsher (keep-tail, max-chars) pairs. A real overflow is EVIDENCE,
  so the first rung is already much tighter than `compact`; the later rungs exist
  because a coding turn's tool results can be huge and the first clip may still
  be too big. The last rung keeps only the task and the most recent message —
  which is still a CONVERSATION, so the thread survives even in the worst case."
  [[10 4000] [6 2000] [3 1000] [2 400] [1 200]])

(defn distill
  "The RECOVERY shrink, used after the endpoint has actually refused the prompt.

  Unlike `compact`, this does not try to be gentle: it keeps the system prompt,
  every genuine user request (including the original task), recent assistant
  progress, and a short tail, coalescing prior elision markers into one, clips
  every long message, drops images,
  and — when `:budget` is given — walks a ladder of harsher settings until the
  estimate fits. Returns messages, never nil, and always reaches a state that is
  smaller than its input (or the input, when it was already tiny).

  :budget      target token estimate for messages alone (nil = no target, take rung 1)
  :keep-tail   override the tail length of the first rung
  :max-chars   override the clip size of the first rung"
  ([msgs] (distill msgs {}))
  ([msgs {:keys [budget keep-tail max-chars]}]
   (let [ladder (cond-> (vec distillation-ladder)
                  (and keep-tail max-chars) (assoc 0 [(long keep-tail) (long max-chars)])
                  (and keep-tail (not max-chars)) (assoc-in [0 0] (long keep-tail))
                  (and max-chars (not keep-tail)) (assoc-in [0 1] (long max-chars)))
         fitted (when (and budget (pos? (long budget)))
                  (first (filter (fn [[t c]] (<= (est-tokens (build msgs t c)) (long budget)))
                                 ladder)))]
     (if fitted
       (apply build msgs fitted)
       ;; No target, or nothing on the ladder fits: take the harshest rung. It is
       ;; still a conversation (system + task + last message), so "we could not
       ;; fit" can never mean "we threw the thread away".
       (apply build msgs (last ladder))))))

;; --- what the provider says when the prompt is too big -----------------------

(def ^:private overflow-capable-statuses
  "Statuses on which a body is worth reading for a context overflow. Everything
  else is somebody else's failure mode (a 401, an overloaded 503) and must not be
  called an overflow — mislabelling those would trade one wrong diagnosis for
  another.

  A 429 IS HERE, and only for the `(tokens)` case below. Measured 2026-11-27: a
  turn with 239 completed steps was refused with `429 … Rate limit exceeded for
  'deepseek/…' (tokens). Retry after 1 seconds.` — which is the provider saying
  the request is too big for its tokens-per-minute bucket, i.e. exactly the
  evidence the overflow recovery exists to act on, in a different spelling. It
  used to be excluded, so nothing distilled, nothing was learned, and the turn
  died with 239 steps of paid work."
  #{400 413 422 429})

(def ^:private token-rate-pattern
  "A 429 names WHAT was limited. `(tokens)` is the prompt being too big for the
  bucket, which is an overflow in the only sense that matters here. A rate limit
  on `(requests)` is a request COUNT, and distilling the prompt for it would be
  a wrong fix: the conversation is not the problem, the pace is."
  #"(?i)\((?:tokens|tokens per minute|tpm)\)|per[- ]minute tokens?|tokens per minute")

(def ^:private overflow-patterns
  "How providers SAY 'the prompt did not fit'. Every one of these has been seen in
  the wild; the list is long on purpose, because the cost of a miss is the very
  failure this whole change exists to prevent — a dead thread."
  [#"(?i)exceeds? the (?:model'?s )?(?:context|available|maximum)"
   #"(?i)context[ _]length[ _]exceeded"
   #"(?i)context window"
   #"(?i)maximum context"
   #"(?i)exceeds the (?:maximum )?context"
   #"(?i)prompt is too long"
   #"(?i)(?:input|prompt)[^.\n]{0,40}too (?:long|large|big)"
   #"(?i)too many tokens"
   #"(?i)reduce the length"
   #"(?i)context size"
   #"(?i)request exceeds"
   ;; A RATE LIMIT THAT NAMES TOKENS. This is the verbatim body of the refusal
   ;; this whole change exists for (measured 2026-11-27, from the session
   ;; record) and it matched NOT ONE pattern above:
   ;;
   ;;   Rate limit exceeded for 'deepseek/deepseek-v4.1-flash-1017' (tokens).
   ;;   Retry after 1 seconds.
   ;;
   ;; `parse-overflow` therefore returned nil, the loop's recovery branch never
   ;; fired, and the turn died with 239 steps of paid work — the exact failure
   ;; the `429` in `overflow-capable-statuses` was added to catch. The status
   ;; and the token-rate pattern were both already right; the only thing missing
   ;; was a phrase saying the prompt is too big, which is what this says in the
   ;; provider's own spelling. Anchored on `(tokens)` so a `(requests)` limit
   ;; still matches nothing — the pace is not the prompt, and shortening the
   ;; conversation for it would be a wrong fix.
   ;; The gap between the two anchors must NOT exclude `.`: the model name in
   ;; the measured body is `deepseek-v4.1-flash-1017`, and a `[^.]` gap stopped
   ;; at that dot and matched nothing (the first version of this pattern did
   ;; exactly that, and the fixture caught it).
   #"(?i)rate limit[^\n]{0,160}\(tokens\)"
   ;; The SAME fact in the other two spellings `token-rate-pattern` already
   ;; accepts — a tokens-per-minute bucket is the identical refusal, and leaving
   ;; these out would classify one spelling as an overflow and not the other.
   #"(?i)rate limit[^\n]{0,160}tokens? per minute"
   #"(?i)rate limit[^\n]{0,160}\btpm\b"])

(def ^:private limit-patterns
  "Where providers put the CEILING. First match wins, so the more specific shapes
  come first: llama.cpp's `context (32768)` must beat the generic
  `…(\\d+) tokens` trap — note the prompt count in the same sentence
  (`prompt (38683 tokens)`) is MATCHED SEPARATELY below, never as the limit."
  [#"(?i)context\s*\((\d{3,})\)"
   #"(?i)maximum context length is\s*(\d{2,9})"
   #"(?i)maximum number of tokens allowed\s*\(?(\d{2,9})\)?"
   #"(?i)context (?:window|length|size)[^0-9\n]{0,40}(\d{3,})"
   #"(?i)max(?:imum)?[^0-9\n]{0,40}(\d{3,})\s*tokens"
   #"(?i)allowed\D{0,20}(\d{3,})"])

(def ^:private prompt-patterns
  "Where providers put WHAT WE SENT — useful evidence (it calibrates the estimate
  and proves the refusal is about size) but never the limit."
  [#"(?i)prompt\s*\((\d{3,})\s*tokens\)"
   #"(?i)resulted in\s*(\d{3,})\s*tokens"
   #"(?i)(?:input token count|prompt tokens?)\D{0,20}(\d{3,})"
   #"(?i)(\d{3,})\s*tokens?\s*(?:>|exceeds)"
   #"(?i)contains\s*(\d{3,})\s*tokens"])

(defn- first-int [patterns s]
  (some (fn [re] (when-let [m (re-find re (str s))] (parse-long (second m)))) patterns))

(defn parse-overflow
  "Classify an HTTP FAILURE BODY as a context overflow, or nil.

  Pure and total: takes the status and the body text, returns
    {:overflow? true :context-limit n-or-nil :prompt-tokens n-or-nil}
  or nil. `:context-limit` is the provider's own ceiling when it names one — that
  number is the best evidence grog will ever get about the real window, so it is
  returned rather than thrown away.

  Statuses other than 400/413/422 are never called an overflow: a 401 that
  happens to mention 'context' is a credential problem, and naming it an overflow
  would replace one wrong diagnosis with another."
  [status text]
  (let [s (str text)
        status (when (number? status) (long status))
        status (long (or status 0))
        ;; a 429 must name TOKENS. A `(requests)` limit distilling the prompt
        ;; would be a wrong fix — the conversation is not the problem there.
        rate-ok? (or (not= 429 status)
                     (boolean (re-find token-rate-pattern s)))]
    (when (and (contains? overflow-capable-statuses status)
               rate-ok?
               (some #(re-find % s) overflow-patterns))
      {:overflow? true
       :status status
       ;; A 429 NAMES NO CEILING, so `context-limit` is nil — and that is
       ;; honest: `learn-from-overflow!` must not remember a window from a rate
       ;; limit, because the rate limit says nothing about the window size.
       :context-limit (first-int limit-patterns s)
       :prompt-tokens (first-int prompt-patterns s)})))
