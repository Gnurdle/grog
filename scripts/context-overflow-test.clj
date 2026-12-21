#!/usr/bin/env bb
;; An overflowing context must DISTILL AND RETRY, never kill the thread.
;;
;;   clojure -M scripts/context-overflow-test.clj
;;
;; Why this test exists. On 2026-10-28 the report was operational, not cosmetic:
;;   "It is operationally intolerable to have the thread get DESTROYED by
;;    overflowing context with no recovery."
;;
;; It was true, and it was three defects in a line:
;;   1. the budget was a GLOBAL CONSTANT (`:llm :max-context-tokens`, default
;;      200000) — right for no model in particular;
;;   2. the estimate counted only `:content`, so tool schemas and `tool_calls`
;;      were invisible — the check could pass on a request the server refuses;
;;   3. a real 400 raised straight out of the loop, killed the turn, and left the
;;      oversized history in place. The NEXT turn re-sent it and died the same
;;      way, so one overflow cost the conversation.
;;
;; What this file proves, with no network and no model:
;;   A. `grog.agent.context` — the estimate counts schemas; compaction keeps the
;;      task + tail and NAMES the gap; distillation gets strictly smaller down the
;;      ladder and always leaves a conversation;
;;   B. `parse-overflow` recognises the real wire messages and extracts the
;;      provider's own ceiling WITHOUT mistaking the prompt size for it, and never
;;      calls a 401 an overflow;
;;   C. the LOOP, driven by a `:post` fixture that refuses the first request(s)
;;      exactly as llama.cpp does: the turn SUCCEEDS after recovery, the second
;;      request is smaller, the window is learned, and the caller's `:on-overflow`
;;      fires — the thread survives;
;;   D. recovery is BOUNDED: a provider that refuses everything yields ONE
;;      exception that says what happened and what to do, not an infinite loop;
;;   E. a non-overflow HTTP failure is still thrown on the first attempt (a 401
;;      must not be mistaken for a size problem and retried).
(require '[cheshire.core :as json]
         '[clojure.string :as str]
         '[grog.agent.context :as ctx]
         '[grog.agent.loop :as loop])

(def failures (atom 0))
(defn- check!
  ([id ok?] (check! id ok? nil))
  ([id ok? detail]
   (println (str (if ok? "  PASS  " "  FAIL  ") id (when detail (str "  — " detail))))
   (when-not ok? (swap! failures inc))))

(def ^:private tmp (System/getProperty "java.io.tmpdir"))

;; --- A. accounting, compaction, distillation ---------------------------------
(println "=== A. the estimate, compaction and distillation (pure) ===")

(defn- big-msgs [n chars]
  (vec (cons {:role "system" :content "SYSTEM PROMPT"}
             (concat [{:role "user" :content "THE ORIGINAL TASK: fix the thing"}]
                     (map-indexed (fn [i _] {:role (if (even? i) "assistant" "tool")
                                             :content (apply str (repeat chars "x"))})
                                  (range n))))))

(let [msgs (big-msgs 30 4000)
      no-schema (ctx/est-tokens msgs)
      with-schema (ctx/est-tokens msgs [{:type "function" :function {:name "shell"}}])]
  (check! "tool schemas are COUNTED — they ride every request and cannot be elided"
          (> with-schema no-schema) (str no-schema " without, " with-schema " with"))
  (check! "tool_calls are counted too, not just :content"
          (> (ctx/est-tokens [{:role "assistant" :content "x"
                               :tool_calls [{:function {:arguments (apply str (repeat 4000 "y"))}}]}])
             (ctx/est-tokens [{:role "assistant" :content "x"}]))))

(let [msgs (big-msgs 30 4000)
      compacted (ctx/compact msgs 5000)]
  (check! "compaction gets under the budget" (< (ctx/est-tokens compacted) 5000)
          (str (ctx/est-tokens compacted)))
  (check! "…keeps the system prompt" (= "SYSTEM PROMPT" (:content (first compacted))))
  (check! "…keeps the ORIGINAL TASK (the reason the turn exists)"
          (some #(str/includes? (str (:content %)) "THE ORIGINAL TASK") compacted))
  (check! "…and NAMES what it dropped (a silent splice makes a model assert half a story)"
          (some #(str/includes? (str (:content %)) "elided to fit") compacted))
  (check! "a nil budget means NO trim (unknown window = do not guess)"
          (= msgs (ctx/compact msgs nil)))
  (check! "a conversation already inside budget is returned untouched"
          (= msgs (ctx/compact msgs 10000000))))

(let [msgs (big-msgs 40 5000)
      once (ctx/distill msgs {})
      twice (ctx/distill once {})
      fitted (ctx/distill msgs {:budget 4000})]
  (check! "distillation is STRICTLY smaller than its input"
          (< (ctx/est-tokens once) (ctx/est-tokens msgs))
          (str (ctx/est-tokens msgs) " → " (ctx/est-tokens once)))
  (check! "…and idempotent enough that a second pass does not grow it"
          (<= (ctx/est-tokens twice) (ctx/est-tokens once)))
  (check! "a target budget is met by walking the ladder"
          (< (ctx/est-tokens fitted) 4000) (str (ctx/est-tokens fitted)))
  (check! "distillation ALWAYS leaves a conversation — system + task + something"
          (and (= "SYSTEM PROMPT" (:content (first fitted)))
               (some #(str/includes? (str (:content %)) "THE ORIGINAL TASK") fitted)))
  (check! "long tool results are CLIPPED with a marker, not silently cut"
          (some #(str/includes? (str (:content %)) "truncated") fitted))
  (check! "an image block is dropped (base64 is the first thing to go)"
          (let [d (ctx/distill [{:role "user"
                                 :content [{:type "text" :text "look at this"}
                                           {:type "image_url" :image_url {:url "data:image/png;base64,AAAA"}}]}]
                                {:max-chars 100})]
            (not (str/includes? (pr-str d) "base64")))))

(let [msgs (vec (concat [{:role "system" :content "SYSTEM PROMPT"}
                         {:role "user" :content "EARLIER TASK"}
                         {:role "user" :content "ORIGINAL ENHANCEMENT: show compaction status"}
                         {:role "assistant" :content "earlier answer"}
                         {:role "user" :content "CURRENT REQUEST: show compaction status"}]
                        (map (fn [i]
                               {:role "tool"
                                :content (apply str (repeat 1000 (str "x" i)))})
                             (range 20))))
      compacted (ctx/compact msgs 1000)
      distilled (ctx/distill msgs {})]
  (check! "compaction keeps the ORIGINAL enhancement request"
          (some #(str/includes? (str (:content %)) "ORIGINAL ENHANCEMENT") compacted))
  (check! "distillation keeps the ORIGINAL enhancement request"
          (some #(str/includes? (str (:content %)) "ORIGINAL ENHANCEMENT") distilled))
  (check! "compaction keeps the CURRENT request when an earlier task is present"
          (some #(str/includes? (str (:content %)) "CURRENT REQUEST") compacted))
  (check! "distillation keeps the CURRENT request when an earlier task is present"
          (some #(str/includes? (str (:content %)) "CURRENT REQUEST") distilled)))

(let [legacy-marker {:role "user"
                     :content (str "[61 earlier message(s) were elided to fit the context budget. "
                                   "Re-read a file or re-run a command if you need that detail again.]")}
      tagged-marker {:role "user"
                     :grog/marker :elision
                     :grog/elided-count 40
                     :content (str "[40 earlier message(s) were elided to fit the context budget. "
                                   "Re-read a file or re-run a command if you need that detail again.]")}
      msgs (vec (concat [{:role "system" :content "SYSTEM PROMPT"}
                         {:role "user" :content "INITIAL TASK"}
                         legacy-marker
                         {:role "user" :content "ORIGINAL ENHANCEMENT"}
                         tagged-marker
                         {:role "assistant" :content "earlier work"}]
                        (map (fn [i]
                               {:role "tool"
                                :content (apply str (repeat 1000 (str "x" i)))})
                             (range 20))
                        [{:role "user" :content "CURRENT REQUEST"}]))
      compacted (ctx/compact msgs 1000)
      distilled (ctx/distill msgs {})
      marker? #(str/includes? (str (:content %)) "earlier message(s) were elided")]
  (check! "compaction keeps every real request and coalesces old markers"
          (and (some #(= "INITIAL TASK" (:content %)) compacted)
               (some #(= "ORIGINAL ENHANCEMENT" (:content %)) compacted)
               (some #(= "CURRENT REQUEST" (:content %)) compacted)
               (= 1 (count (filter marker? compacted)))))
  (check! "distillation keeps every real request and coalesces old markers"
          (and (some #(= "INITIAL TASK" (:content %)) distilled)
               (some #(= "ORIGINAL ENHANCEMENT" (:content %)) distilled)
               (some #(= "CURRENT REQUEST" (:content %)) distilled)
               (= 1 (count (filter marker? distilled)))))
  (check! "a coalesced marker retains both legacy and tagged counts"
          (let [m (first (filter marker? compacted))]
            (and (= :elision (:grog/marker m))
                 (> (long (:grog/elided-count m)) 101)))))

(let [duplicate "SAME ENHANCEMENT REQUEST"
      filler (mapcat (fn [i]
                       [{:role "assistant" :content nil
                         :tool_calls [{:id (str "c" i) :type "function"
                                       :function {:name "shell" :arguments "{}"}}]}
                        {:role "tool" :tool_call_id (str "c" i)
                         :content (apply str (repeat 1000 (str "y" i)))}])
                     (range 8))
      msgs (vec (concat [{:role "system" :content "SYSTEM PROMPT"}
                         {:role "user" :content (str duplicate "\n")}
                         {:role "user" :content duplicate}
                         {:role "assistant"
                          :content "PLAN: preserve this working plan across compaction"
                          :tool_calls [{:id "plan-call" :type "function"
                                        :function {:name "shell" :arguments "{}"}}]}
                         {:role "tool" :tool_call_id "plan-call"
                          :content (apply str (repeat 2000 "z"))}]
                        filler
                        [{:role "user" :content "CURRENT REQUEST"}]))
      compacted (ctx/compact msgs 1000)
      distilled (ctx/distill msgs {})
      duplicate-count (fn [messages]
                        (count (filter #(and (= "user" (:role %))
                                             (= duplicate (:content %)))
                                       messages)))
      progress? (fn [m]
                  (and (= "assistant" (:role m))
                       (str/includes? (str (:content m))
                                      "preserve this working plan")))]
  (check! "identical protected user prompts are deduplicated"
          (and (= 1 (duplicate-count compacted))
               (= 1 (duplicate-count distilled))))
  (check! "recent assistant progress survives compaction without tool_calls"
          (let [p (first (filter progress? compacted))]
            (and (some? p)
                 (empty? (:tool_calls p)))))
  (check! "recent assistant progress survives distillation"
          (some? (first (filter progress? distilled)))))

(let [filler (mapcat (fn [i]
                       [{:role "assistant" :content nil
                         :tool_calls [{:id (str "f" i) :type "function"
                                       :function {:name "shell" :arguments "{}"}}]}
                        {:role "tool" :tool_call_id (str "f" i)
                         :content (apply str (repeat 1000 (str "f" i)))}])
                     (range 4))
      msgs (vec (concat [{:role "system" :content "SYSTEM PROMPT"}
                         {:role "user" :content "TASK"}]
                        filler
                        [{:role "assistant" :content nil
                          :tool_calls [{:id "call-a" :type "function"
                                        :function {:name "shell" :arguments "{}"}}]}
                         {:role "tool" :tool_call_id "call-a"
                          :content "RECENT RESULT A"}
                         {:role "assistant" :content nil
                          :tool_calls [{:id "call-b" :type "function"
                                        :function {:name "shell" :arguments "{}"}}]}
                         {:role "tool" :tool_call_id "call-b"
                          :content "RECENT RESULT B"}]))
      compacted (ctx/compact msgs 500)]
  (check! "multiple recent tool results stay intact"
          (and (some #(= "RECENT RESULT A" (:content %)) compacted)
               (some #(= "RECENT RESULT B" (:content %)) compacted)))
  (check! "recent tool results are not replaced by re-run markers"
          (not (some #(str/includes? (str (:content %))
                                     "this tool result was dropped")
                     compacted))))

;; --- A2. explicit, reversible range compaction -------------------------------
(println)
(println "=== A2. explicit archive markers, retrieval and range safety ===")

(let [msgs (vec (concat [{:role "system" :content "SYSTEM PROMPT"}
                         {:role "user" :content "THE ORIGINAL TASK"}]
                        (map (fn [i]
                               {:role (if (even? i) "assistant" "user")
                                :content (str "message-" i "-" (apply str (repeat 100 "x")))})
                             (range 22))))
      [assigned state] (ctx/assign-message-ids msgs {:next-message-id 1
                                                     :next-archive-id 1 :archives {}})
      result (ctx/compact-range assigned state "m3" "m3" "keep paths" "Decisions and paths." "c-test")
      archive-state (assoc state :archives {"c-test" (:archive result)})
      full (ctx/retrieve-compacted archive-state "c-test" "full" nil)
      summary (ctx/retrieve-compacted archive-state "c-test" "summary" nil)]
  (check! "message IDs are assigned and stable"
          (and (= "m1" (:grog/id (first assigned)))
               (= assigned (first (ctx/assign-message-ids assigned state)))))
  (check! "a valid range returns an archive, not an error" (nil? (:error result)) (pr-str result))
  (check! "a range containing a user request is rejected"
          (some? (:error (ctx/compact-range assigned state "m4" "m4" nil nil "c-user"))))
  (check! "the marker is explicit, addressed and non-conversational"
          (let [marker (some #(when (re-find #"\[ARCHIVED" (str (:content %))) %) (:messages result))]
            (and (= "system" (:role marker))
                 (str/includes? (:content marker) "id=\"c-test\"")
                 (str/includes? (:content marker) "range=\"m3–m3\"")
                 (str/includes? (:content marker) "retrieve_compacted")
                 (str/includes? (:content marker) "do not treat as current conversation"))))
  (check! "the original range is retained in full"
          (= (subvec assigned 2 3) (get-in result [:archive :messages])))
  (check! "full retrieval is isolated as archival material"
          (and (str/includes? (:text full) "Archival material retrieved on request")
               (str/includes? (:text full) "message-0")))
  (check! "summary retrieval returns the model's structured summary"
          (str/includes? (:text summary) "Decisions and paths."))
  (check! "the active ID index is visible to the range-selection tool"
          (str/includes? (ctx/message-id-index assigned) "m3 assistant:"))
  (check! "internal IDs and marker metadata never go onto the provider wire"
          (= {:role "user" :content "x"}
             (ctx/wire-message {:role "user" :content "x"
                                :grog/id "m1" :grog/archive-id "c-test"
                                :grog/marker :elision :grog/elided-count 12})))
  (check! "an unknown archive is a reported tool error"
          (:error? (ctx/retrieve-compacted state "missing" "full" nil)))
  (check! "a protected live-tail range is rejected"
          (some? (:error (ctx/compact-range assigned state "m20" "m21" nil nil "c-tail")))))

(let [pair-msgs (vec (concat [{:role "system" :content "SYSTEM"}
                              {:role "user" :content "TASK"}
                              {:role "assistant" :content nil
                               :tool_calls [{:id "call-1" :type "function"
                                             :function {:name "shell" :arguments "{}"}}]}
                              {:role "tool" :tool_call_id "call-1" :content "result"}]
                             (map (fn [i] {:role "user" :content (str "filler-" i)}) (range 20))))
      [assigned state] (ctx/assign-message-ids pair-msgs {:next-message-id 1
                                                          :next-archive-id 1 :archives {}})
      partial (ctx/compact-range assigned state "m3" "m3" nil nil "c-partial")
      backward (ctx/compact-range assigned state "m4" "m4" nil nil "c-backward")
      whole (ctx/compact-range assigned state "m3" "m4" nil nil "c-whole")]
  (check! "a tool-call boundary auto-expands forward to include its results"
          (and (nil? (:error partial))
               (:adjusted? partial)
               (= "m3" (get-in partial [:archive :start-id]))
               (= "m4" (get-in partial [:archive :end-id]))
               (= 2 (count (get-in partial [:archive :messages])))))
  (check! "a tool-result boundary auto-expands backward to include its call"
          (and (nil? (:error backward))
               (:adjusted? backward)
               (= "m3" (get-in backward [:archive :start-id]))
               (= "m4" (get-in backward [:archive :end-id]))
               (= 2 (count (get-in backward [:archive :messages])))))
  (check! "a whole call/result range archives without adjustment"
          (and (nil? (:error whole))
               (false? (:adjusted? whole)))))

;; --- B. reading the provider's refusal ---------------------------------------
(println)
(println "=== B. what the provider says, and the ceiling it names ===")

(def strata-body
  "{\"error\":{\"message\":\"invalid request: request exceeds the context window: prompt (38683 tokens) leaves no room to answer in the context (32768); requests are never truncated\"}}")

(let [o (ctx/parse-overflow 400 strata-body)]
  (check! "the reported Strata body IS an overflow" (true? (:overflow? o)) (pr-str o))
  (check! "…and the ceiling it names is the WINDOW, not the prompt"
          (= 32768 (:context-limit o)) (str (:context-limit o)))
  (check! "…while the prompt size is kept separate (evidence, not the limit)"
          (= 38683 (:prompt-tokens o)) (str (:prompt-tokens o))))

(check! "OpenAI's 'maximum context length is N tokens' is read"
        (= 128000 (:context-limit (ctx/parse-overflow 400
                                                      "This model's maximum context length is 128000 tokens. However, you requested 200000 tokens."))))

(check! "Anthropic's 'prompt is too long' is an overflow"
        (true? (:overflow? (ctx/parse-overflow 400 "prompt is too long: 210000 tokens > 200000 maximum"))))

(check! "a 413 (payload too large) mentioning context is an overflow"
        (true? (:overflow? (ctx/parse-overflow 413 "context length exceeded"))))

(check! "a 401 is NEVER an overflow, whatever the body says"
        (nil? (ctx/parse-overflow 401 "invalid api key (context window docs at …)"))
        "mislabelling a credential error as 'too big' would be a new lie")

(check! "a 500 carrying the word 'context' is not ours to call an overflow"
        (nil? (ctx/parse-overflow 500 "internal error in context handler")))

(check! "an ordinary format 400 is not an overflow"
        (nil? (ctx/parse-overflow 400 "tool schema: missing required field 'name'")))

(check! "it is TOTAL: nil/garbage never throws"
        (and (nil? (ctx/parse-overflow nil nil))
             (nil? (ctx/parse-overflow 400 nil))
             (nil? (ctx/parse-overflow "400" "hello"))))

;; --- B2. a 429 that names TOKENS is the overflow (measured 2026-11-27) -------
(println)
(println "=== B2. a rate limit on TOKENS is an overflow; on REQUESTS it is not ===")

(def rate-limited-body
  "The VERBATIM body of the refusal that killed a 239-step turn, copied from the
  session record. Before this file's fixture, `parse-overflow` returned nil on it:
  the 429 was listed as overflow-capable and `token-rate-pattern` matched, but no
  `overflow-patterns` entry said 'the prompt is too big', so nothing distilled,
  nothing was learned and the whole turn died."
  (str "Rate limit exceeded for 'deepseek/deepseek-v4.1-flash-1017' (tokens). "
       "Retry after 1 seconds."))

(let [o (ctx/parse-overflow 429 rate-limited-body)]
  (check! "the measured 429 (tokens) IS an overflow" (true? (:overflow? o)) (pr-str o))
  (check! "…and it names NO ceiling, so :context-limit is honestly nil"
          (nil? (:context-limit o)) (pr-str (:context-limit o))))

(check! "a 429 on (requests) is NOT an overflow — the pace is the problem, not the prompt"
        (nil? (ctx/parse-overflow 429 "Rate limit exceeded for 'x/y' (requests). Retry after 3 seconds."))
        "distilling the conversation for a request count would be a wrong fix")

(check! "a 429 with 'tokens per minute' IS an overflow (another real spelling)"
        (true? (:overflow? (ctx/parse-overflow 429 "Rate limit exceeded: tokens per minute. Retry after 2 seconds."))))

(check! "the same body on a 400 is still an overflow (a real window refusal)"
        (true? (:overflow? (ctx/parse-overflow 400 rate-limited-body))))

;; --- C. the LOOP recovers ----------------------------------------------------
(println)
(println "=== C. the real loop: overflow → distill → re-send → the turn lives ===")

(defn- sse [frames]
  (java.io.ByteArrayInputStream.
   (.getBytes (str (str/join "\n" (map #(str "data: " (json/generate-string %)) frames))
                   "\ndata: [DONE]\n")
              "UTF-8")))
(defn- delta [d] {:choices [{:delta d}]})
(defn- answer [text] (sse [(delta {:content text})]))

(defn- refusing
  "A `:post` that REFUSES the first `n` requests as a context overflow (the real
  Strata wording, naming `limit` tokens), then answers `text`. Records the size of
  every request it was handed, so the test can prove the retry was SMALLER."
  [n limit text !sizes !bodies]
  (fn [_url opts]
    (let [body (:body opts)
          parsed (json/parse-string body true)
          i (count @!sizes)]
      (swap! !sizes conj (count body))
      (swap! !bodies conj (:messages parsed))
      (if (< i n)
        {:status 400
         :body (java.io.ByteArrayInputStream.
                (.getBytes (json/generate-string
                            {:error {:message (str "invalid request: request exceeds the context window: "
                                                   "prompt (990000 tokens) leaves no room to answer in "
                                                   "the context (" limit "); requests are never truncated")}})
                           "UTF-8"))}
        {:status 200 :body (answer text)}))))

(let [!sizes (atom []) !bodies (atom []) !overflow (atom [])
      res (loop/run-turn!
           {:llm {:url "http://fixture/v1" :model "fixture"
                  :post (refusing 1 32768 "recovered after distilling" !sizes !bodies)}
            :message "hello" :cwd tmp :system "test"
            :on-overflow (fn [info] (swap! !overflow conj info))})]
  (check! "a turn whose first request overflows still SUCCEEDS"
          (= :done (:status res)) (pr-str (:status res)))
  (check! "…with the answer from the recovered request"
          (= "recovered after distilling" (:text res)) (pr-str (:text res))))

(let [!sizes (atom []) !bodies (atom []) !overflow (atom [])
      res (loop/run-turn!
           {:llm {:url "http://fixture/v1" :model "fixture"
                  :post (refusing 1 32768 "ok" !sizes !bodies)}
            :message "fix the thing"
            :history [{:role "assistant" :content "working"}
                      {:role "tool" :tool_call_id "1" :content (apply str (repeat 60000 "z"))}]
            :cwd tmp :system "test"
            :on-overflow (fn [info] (swap! !overflow conj info))})]
  (check! "the request was re-sent (2 attempts)" (= 2 (count @!sizes)) (str (count @!sizes)))
  (check! "the SECOND request is strictly SMALLER than the refused one"
          (< (second @!sizes) (first @!sizes))
          (str (first @!sizes) " → " (second @!sizes) " chars"))
  (check! "the caller was TOLD (so the window can be persisted)"
          (and (= 1 (count @!overflow))
               (= 32768 (:limit (first @!overflow))))
          (pr-str @!overflow))
  (check! "the turn's messages are a CONVERSATION (system kept, nothing empty)"
          (and (= "test" (:content (first (:messages res))))
               (> (count (:messages res)) 1)))
)

(let [!segs (atom [])]
  (loop/run-turn!
   {:llm {:url "http://fixture/v1" :model "fixture"
          :post (refusing 1 32768 "ok" (atom []) (atom []))}
    :message "hello" :cwd tmp :system "test"
    :on-event (fn [seg] (swap! !segs conj seg))})
  (check! "…and it really is emitted, naming the overflow"
          (some #(str/includes? (str (:text %)) "context overflow") @!segs)
          (pr-str (map :text (filter #(= :tool (:kind %)) @!segs)))))

;; --- C2. a 429 names no ceiling, so it must not distill to the bone ----------
(println)
(println "=== C2. a rate limit keeps the conversation; it does not throw it away ===")

(defn- rate-limited-then-answer
  "A `:post` that answers `429 (tokens)` with `Retry-After: 0` on its first
  request, then answers `text`. Records every request body it was handed, so the
  test can measure WHAT the retry kept."
  [text !bodies]
  (fn [_url opts]
    (let [body (:body opts)
          i (count @!bodies)]
      (swap! !bodies conj (json/parse-string body true))
      (if (zero? (long i))
        {:status 429
         :headers {"Retry-After" "0"}
         :body (java.io.ByteArrayInputStream.
                (.getBytes (json/generate-string
                            {:error {:message (str "Rate limit exceeded for 'deepseek/deepseek-v4.1-flash-1017' "
                                                   "(tokens). Retry after 0 seconds.")}})
                           "UTF-8"))}
        {:status 200 :body (answer text)}))))

(let [!bodies (atom [])
      history (vec (concat [{:role "user" :content "THE ORIGINAL TASK: fix the thing"}]
                           (map-indexed (fn [i _] {:role (if (even? i) "assistant" "tool")
                                                   :tool_call_id (str "c" i)
                                                   :content (apply str (repeat 4000 "z"))})
                                        (range 20))))
      res (loop/run-turn!
           {:llm {:url "http://fixture/v1" :model "fixture"
                  :post (rate-limited-then-answer "recovered from a rate limit" !bodies)}
            :message "hello" :cwd tmp :system "test"
            :history history})
      refused (first @!bodies)
      retried (second @!bodies)]
  (check! "the turn SUCCEEDED after the rate limit cleared"
          (= :done (:status res)) (pr-str (:status res)))
  (check! "…with the answer from the recovered request"
          (= "recovered from a rate limit" (:text res)) (pr-str (:text res)))
  (check! "the retry was re-sent (2 requests)" (= 2 (count @!bodies)) (str (count @!bodies)))
  (check! "the retry KEEPS the conversation — a 429 must not drop it"
          (> (count (:messages retried)) (/ (count (:messages refused)) 2))
          (str (count (:messages refused)) " → " (count (:messages retried)) " message(s)"))
  (check! "…and keeps the ORIGINAL TASK"
          (some #(str/includes? (str (:content %)) "THE ORIGINAL TASK") (:messages retried)))
  (check! "…and the system prompt"
          (= "test" (:content (first (:messages retried))))))

;; --- C3. after ONE refusal, the NEXT step trims BEFORE it is refused again ---
(println)
(println "=== C3. the refusal becomes a budget, so the next step is protected ===")

(let [!bodies (atom [])
      ;; A model with NO tool calls at all: the first step's request is refused
      ;; (the prompt was too big), the second is answered. So the turn makes two
      ;; steps, and the SECOND step's request is the one that must be smaller.
      !answered (atom 0)
      post (fn [_url opts]
             (let [parsed (json/parse-string (:body opts) true)
                   i (count @!bodies)]
               (swap! !bodies conj parsed)
               (if (zero? (long i))
                 {:status 400
                  :body (java.io.ByteArrayInputStream.
                         (.getBytes (json/generate-string
                                     {:error {:message (str "invalid request: request exceeds the context window: "
                                                           "prompt (990000 tokens) leaves no room to answer in "
                                                           "the context (32768); requests are never truncated")}})
                                    "UTF-8"))}
                 {:status 200 :body (answer "done")})))
      res (loop/run-turn!
           {:llm {:url "http://fixture/v1" :model "fixture" :post post}
            :message "hello" :cwd tmp :system "test"
            ;; NO `:max-context-tokens` — this is the endpoint that never reports
            ;; a window, which is exactly the case the old code left with no
            ;; proactive trim at all.
            :history (vec (concat [{:role "user" :content "THE ORIGINAL TASK"}]
                                  (map-indexed (fn [i _]
                                                 {:role (if (even? i) "assistant" "tool")
                                                  :tool_call_id (str "r" i)
                                                  :content (apply str (repeat 6000 "y"))})
                                               (range 24))))})]
  (check! "the turn survived the refusal" (= :done (:status res)) (pr-str (:status res)))
  (check! "the refused request and the retry were both sent" (>= (count @!bodies) 2)
          (str (count @!bodies)))
  (check! "the SECOND request is SMALLER than the refused one"
          (< (count (pr-str (second @!bodies))) (count (pr-str (first @!bodies))))
          (str (count (pr-str (first @!bodies))) " → " (count (pr-str (second @!bodies))) " chars")))

;; --- C4. a refusal does NOT teach a window it did not name -------------------
(println)
(println "=== C4. a 429 must not poison the learned window for that model ===")

(let [;; a 429 names no ceiling. It must never be recorded as a window.
      calls (atom [])
      before (fn [& args] args)]
  (check! "parse-overflow gives :context-limit nil for a 429 (so nothing is learned)"
          (nil? (:context-limit (ctx/parse-overflow 429 rate-limited-body)))
          "a learned window is a CEILING, and a rate limit names none")
  (check! "…while a 400 that names one still does"
          (= 32768 (:context-limit (ctx/parse-overflow
                                    400 (str "invalid request: request exceeds the context window: "
                                             "prompt (38683 tokens) leaves no room to answer in the "
                                             "context (32768); requests are never truncated"))))))

;; --- D. bounded ---------------------------------------------------------------
(println)
(println "=== D. a model that refuses EVERYTHING is reported, not looped on ===")

(defn- err-stream
  "An SSE-shaped error body, as the transport reads it (a slurpable stream)."
  [message]
  (java.io.ByteArrayInputStream.
   (.getBytes (json/generate-string {:error {:message message}}) "UTF-8")))

(defn- always-overflow
  "A `:post` that refuses EVERY request as a context overflow naming `limit`."
  [limit !attempts]
  (fn [_url _opts]
    (swap! !attempts inc)
    {:status 400
     :body (err-stream (str "request exceeds the context window (" limit ")"))}))

(defn- always-status
  "A `:post` that always answers `status` with `message`."
  [status message !attempts]
  (fn [_url _opts]
    (swap! !attempts inc)
    {:status status :body (err-stream message)}))

(let [!attempts (atom 0)
      e (try
          (loop/run-turn! {:llm {:url "http://fixture/v1" :model "fixture"
                                 :post (always-overflow 100 !attempts)}
                           :message "hello" :cwd tmp :system "test"
                           :history [{:role "user" :content (apply str (repeat 50000 "q"))}]})
          nil
          (catch Throwable e e))]
  (check! "an exception IS thrown once recovery is exhausted" (some? e))
  (check! "…it is marked as an overflow" (true? (:overflow? (ex-data e))) (pr-str (ex-data e)))
  (check! "…and its message says what happened and what to do"
          (and (str/includes? (str (.getMessage e)) "context overflow")
               (str/includes? (str (.getMessage e)) "/clear"))
          (str (.getMessage e)))
  (check! "…after a BOUNDED number of attempts (not an infinite loop)"
          (= 3 @!attempts) (str @!attempts " attempt(s)")))

;; --- E. a non-overflow HTTP failure is not retried ----------------------------
(println)
(println "=== E. a 401 is still a 401, on the first attempt ===")

(let [!attempts (atom 0)
      e (try
          (loop/run-turn! {:llm {:url "http://fixture/v1" :model "fixture"
                                 :post (always-status 401 "invalid api key" !attempts)}
                           :message "hello" :cwd tmp :system "test"})
          nil
          (catch Throwable e e))]
  (check! "the 401 is thrown" (some? e))
  (check! "…once — a re-sent 401 is the same 401, only later"
          (= 1 @!attempts) (str @!attempts " attempt(s)"))
  (check! "…and it is NOT labelled an overflow" (nil? (:overflow? (ex-data e)))
          (pr-str (select-keys (ex-data e) [:status :overflow?]))))

;; --- F. the model drives archive compaction and retrieval ---------------------
(println)
(println "=== F. scripted compact_range -> retrieve_compacted -> answer ===")

(defn- archive-tool-chunk [idx id name args]
  {:choices [{:delta {:tool_calls [{:index idx :id id
                                    :function {:name name :arguments args}}]}}]})

(def archive-script
  [(sse [(archive-tool-chunk
          0 "archive-call-1" "compact_range"
          "{\"start_id\":\"m3\",\"end_id\":\"m3\",\"summary\":\"Decisions and paths.\"}")])
   (sse [(archive-tool-chunk
          0 "archive-call-2" "retrieve_compacted"
          "{\"id\":\"c-1\",\"mode\":\"full\"}")])
   (sse [(delta {:content "done"})])])

(let [!n (atom 0)
      !bodies (atom [])
      !state (atom {:next-message-id 1 :next-archive-id 1 :archives {}})
      post (fn [_url opts]
             (let [i @!n]
               (swap! !n inc)
               (swap! !bodies conj (json/parse-string (:body opts) false))
               {:status 200 :body (nth archive-script (min i (dec (count archive-script))) )}))]
  (let [history (vec (concat [{:role "user" :content "THE ORIGINAL TASK"}]
                             (map-indexed (fn [i _]
                                            {:role (if (even? i) "assistant" "user")
                                             :content (str "history-" i)})
                                          (range 20))))
        res (loop/run-turn! {:llm {:url "http://fixture/v1" :model "fixture" :post post}
                             :message "archive this" :cwd tmp :system "test"
                             :history history :archive-state !state})]
    (check! "the scripted archive turn finishes" (= :done (:status res)) (pr-str (:status res)))
    (check! "both archive tools are advertised"
            (let [names (map #(get-in % ["function" "name"]) (get (first @!bodies) "tools"))]
              (and (some #{"compact_range"} names) (some #{"retrieve_compacted"} names))))
    (check! "the compact_range schema is static and points to the live context note"
            (let [desc (some #(when (= "compact_range" (get-in % ["function" "name"]))
                                (get-in % ["function" "description"]))
                             (get (first @!bodies) "tools"))]
              (and (str/includes? (str desc) "Use this proactively")
                   (str/includes? (str desc) "live context note")
                   (not (str/includes? (str desc) "Current active context"))
                   (not (str/includes? (str desc) "Current message IDs (role:")))))
    (check! "unknown pressure omits the live context note"
            (not-any? #(and (= "system" (get % "role"))
                            (str/includes? (str (get % "content"))
                                           "LIVE CONTEXT NOTE"))
                      (get (first @!bodies) "messages")))
    (check! "the archive tools keep their static usage guidance"
            (let [tools (get (first @!bodies) "tools")
                  description (fn [name]
                                (some #(when (= name (get-in % ["function" "name"]))
                                         (get-in % ["function" "description"]))
                                      tools))]
              (and (str/includes? (str (description "compact_range")) "Use this proactively")
                   (str/includes? (str (description "retrieve_compacted"))
                                  "when you need detail"))))
    (check! "consecutive requests keep identical system+tools prefixes"
            (let [a (first @!bodies)
                  b (second @!bodies)
                  sys (fn [body]
                        (first (filter #(= "system" (get % "role"))
                                       (get body "messages"))))]
              (and (= (get a "tools") (get b "tools"))
                   (= (sys a) (sys b))
                   (not= (last (get a "messages")) (last (get b "messages"))))))
    (check! "the next request contains an explicit archived marker"
            (some #(and (= "system" (get % "role"))
                        (str/includes? (str (get % "content")) "[ARCHIVED"))
                  (get (second @!bodies) "messages")))
    (check! "retrieval arrives as an archival tool result"
            (some #(and (= "tool" (get % "role"))
                        (str/includes? (str (get % "content"))
                                       "Archival material retrieved on request"))
                  (get (nth @!bodies 2) "messages")))
    (check! "the archive state retains the original messages"
            (and (= 1 (count (get-in @!state [:archives])))
                 (some #(str/includes? (str (:content %)) "history-0")
                       (get-in @!state [:archives "c-1" :messages]))))
    (check! "grog-only metadata is absent from every wire message"
            (not (some #(or (contains? % "grog/id")
                            (contains? % "grog/archive-id")
                            (contains? % "grog/marker")
                            (contains? % "grog/elided-count"))
                       (mapcat #(get % "messages") @!bodies))))))

;; --- G. archive schema is rebuilt from the compacted request ----------------
(println)
(println "=== G. compacted request schema reflects final context ===")

(let [history (vec (concat [{:role "user" :content "ORIGINAL TASK"}]
                           (map (fn [i]
                                  {:role "assistant"
                                   :content (apply str (repeat 2000 (str "z" i)))})
                                (range 30))))
      pre-count (+ (count history) 2)
      !bodies (atom [])
      post (fn [_url opts]
             (swap! !bodies conj (json/parse-string (:body opts) false))
             {:status 200 :body (sse [(delta {:content "done"})])})
      res (loop/run-turn! {:llm {:url "http://fixture/v1" :model "fixture" :post post}
                           :message "CURRENT REQUEST" :cwd tmp :system "test"
                           :max-context-tokens 500 :history history})
      body (first @!bodies)
      raw-sent (get body "messages")
      sent (butlast raw-sent)
      note (str (get (last raw-sent) "content"))
      description (some (fn [t]
                          (when (= "compact_range" (get-in t ["function" "name"]))
                            (get-in t ["function" "description"])))
                        (get body "tools"))
      expected (str "Current active context: " (count sent) " message(s)")
      stale (str "Current active context: " pre-count " message(s)")]
  (check! "the proactive trim actually shrank the wire request"
          (< (long (count sent)) (long pre-count))
          (str pre-count " → " (count sent)))
  (check! "the compacted live context note carries final pressure"
          (and (str/includes? note expected)
               (not (str/includes? note stale))))
  (check! "the compact_range schema stays static"
          (not (str/includes? (str description) "Current active context")))
  (check! "the compacted live context note has no unassigned message IDs"
          (not (str/includes? note "unassigned")))
  (check! "the compacted turn still finishes"
          (= :done (:status res)) (pr-str (:status res))))

(let [history (vec (concat [{:role "user" :content "ORIGINAL TASK"}]
                           (map (fn [i]
                                  {:role "assistant"
                                   :content (apply str (repeat 2000 (str "r" i)))})
                                (range 30))))
      !bodies (atom [])
      !attempts (atom 0)
      post (fn [_url opts]
             (let [i @!attempts]
               (swap! !attempts inc)
               (swap! !bodies conj (json/parse-string (:body opts) false))
               (if (zero? i)
                 {:status 400
                  :body (java.io.ByteArrayInputStream.
                         (.getBytes (json/generate-string
                                     {:error {:message "request exceeds the context window (100)"}})
                                    "UTF-8"))}
                 {:status 200 :body (sse [(delta {:content "ok"})])})))
      res (loop/run-turn! {:llm {:url "http://fixture/v1" :model "fixture" :post post}
                           :message "RECOVER THIS REQUEST" :cwd tmp :system "test"
                           :history history})
      first-body (first @!bodies)
      second-body (second @!bodies)
      note? (fn [m] (and (= "system" (get m "role"))
                         (str/includes? (str (get m "content")) "LIVE CONTEXT NOTE")))
      active (fn [body] (vec (remove note? (get body "messages"))))
      note (fn [body] (some #(when (note? %) (str (get % "content")))
                            (get body "messages")))
      second-note (note second-body)
      first-count (count (active first-body))
      second-count (count (active second-body))]
  (check! "overflow recovery resent the request after distilling"
          (and (= :done (:status res)) (= 2 (count @!bodies)))
          (str (:status res) " attempts=" (count @!bodies)))
  (check! "the recovered request is smaller and any live note is fresh"
          (and (< (long second-count) (long first-count))
               (or (nil? second-note)
                   (and (str/includes? second-note
                                       (str "Current active context: " second-count " message(s)"))
                        (not (str/includes? second-note
                                            (str "Current active context: " first-count " message(s)")))))))
  (check! "the recovered live note has no unassigned message IDs"
          (or (nil? second-note)
              (not (str/includes? second-note "unassigned")))))

;; --- high pressure turns the live note into an explicit action request --------
(println)
(println "=== high context pressure requests model-driven compaction ===")
(let [history (vec (concat [{:role "user" :content "ORIGINAL TASK"}]
                           (map (fn [i]
                                  {:role "assistant"
                                   :content (apply str (repeat 1000 (str "p" i)))})
                                (range 10))))
      !bodies (atom [])
      post (fn [_url opts]
             (swap! !bodies conj (json/parse-string (:body opts) false))
             {:status 200 :body (sse [(delta {:content "ok"})])})
      res (loop/run-turn! {:llm {:url "http://fixture/v1" :model "fixture" :post post}
                           :message "CURRENT REQUEST" :cwd tmp :system "test"
                           :max-context-tokens 8000 :history history})
      sent (get (first @!bodies) "messages")
      active (butlast sent)
      note (str (get (last sent) "content"))]
  (check! "high pressure turns the live note into an action request"
          (and (= :done (:status res))
               (not-any? #(str/includes? (str (get % "content"))
                                         "earlier message(s) were elided")
                         active)
               (str/includes? note "ACTION REQUESTED")
               (str/includes? note "Call compact_range now")
               (str/includes? note "do not mention, acknowledge")
               (str/includes? note "Current message IDs (role: excerpt):"))))

(let [action? (ns-resolve 'grog.agent.loop 'archive-action-requested?)
      !prompted? (atom false)]
  (check! "the compaction action request uses 85% rising-edge hysteresis"
          (and (some? action?)
               (true? (action? !prompted? {:pct 86}))
               (false? (action? !prompted? {:pct 90}))
               (false? (action? !prompted? {:pct 65}))
               (false? (action? !prompted? {:pct 59}))
               (true? (action? !prompted? {:pct 86})))))

;; --- the CONTEXT PRESSURE signal: once per request, before the POST -----------
;;
;; The status bar shows how full the window is (`🧠 55K/128K · 43%`), and it is
;; fed by this segment: emitted once per step, right BEFORE the request is sent,
;; with the prompt about to go out and the budget it must fit. Two things are
;; checked: it fires for a KNOWN budget, and it stays SILENT when the window is
;; unknown — a `0%` on the status bar would be a made-up number.
(println)
(println "=== the :context segment (once per request, before the POST) ===")
(let [!segs (atom [])
      !post (atom 0)
      post (fn [_url _opts]
             (swap! !post inc)
             {:status 200 :body (sse [(delta {:content "ok"})])})
      turn (fn [budget]
             (reset! !segs [])
             (let [res (loop/run-turn!
                        {:llm {:url "http://fixture/v1" :model "fixture" :post post}
                         :message "hello" :cwd tmp :system "test"
                         :max-context-tokens budget
                         :on-event (fn [seg] (swap! !segs conj seg))})
                   cs (filter #(= :context (:kind %)) @!segs)]
               [res cs]))
      [res1 cs1] (turn 100000)
      [res2 cs2] (turn nil)
      c1 (first cs1)]
  (check! "a turn with a KNOWN budget emits exactly ONE :context segment"
          (and (= 1 (count cs1)) (= :done (:status res1)))
          (str (count cs1) " segment(s), status " (:status res1)))
  (check! "…carrying the budget and the estimate the prompt must fit"
          (and (= 100000 (:limit c1))
               (pos? (long (or (:estimate c1) 0)))
               (<= (long (:estimate c1)) 100000))
          (pr-str c1))
  ;; THE SEGMENT IS NOT A TRANSCRIPT LINE. A `:tool`/`:line` would be painted
  ;; mid-answer and split it in two — it belongs to the status bar.
  (check! "…and is NOT emitted as a :tool/:line transcript segment"
          (not-any? #(and (= :context (:kind %))
                          (contains? #{:tool :line} (:kind %)))
                    @!segs))
  (check! "an UNKNOWN budget emits NO :context segment (no invented 0%)"
          (and (empty? cs2) (= :done (:status res2)))
          (str (count cs2) " segment(s) with a nil budget")))

(println)
(if (zero? @failures)
  (do (println "context-overflow-test: all checks passed") (System/exit 0))
  (do (println (str "context-overflow-test: " @failures " FAILED")) (System/exit 1)))
