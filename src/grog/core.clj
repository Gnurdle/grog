(ns grog.core
  (:gen-class)
  (:require [cheshire.core :as json]
            [clj-http.client :as http]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [grog.brave :as brave]
            [grog.config :as config]
            [grog.context-debug :as context-debug]
            [grog.babashka :as babashka]
            [grog.agent.context :as ctx]
            [grog.chat-context :as chat-ctx]
            [grog.chron :as chron]
            [grog.jobs :as jobs]
            [grog.tasks :as tasks]
            [grog.edn-store :as edn-store]
            [grog.md-render :as md-render]
            [grog.md-stream :as md-stream]
            [grog.mcp :as mcp]
            [grog.mcp-store :as mcp-store]
            [grog.models :as models]
            [grog.procedures :as procedures]
            [grog.procedure-history :as history]
            [grog.projects :as projects]
            [grog.providers :as providers]
            [grog.project-dialog :as project-dialog]
            [grog.readline :as gread]
            [grog.secrets :as secrets]
            [grog.skills :as skills]
            [grog.soul :as soul]
            [grog.tool-args :as tool-args]
            [grog.with-api-key :as wkey]
            [grog.appearance :as appearance]
            [grog.assoc-memory :as assoc-memory]))

(def ^:private ansi-reset "\u001B[0m")
(def ^:private ansi-hot-pink "\u001B[38;2;255;105;180m")
(def ^:private ansi-thinking "\u001B[38;2;55;165;95m")
(def ^:private ansi-answer "\u001B[38;2;100;220;255m")
(def ^:private ansi-tool-call "\u001B[38;2;255;0;255m")
(def ^:private ansi-snark "\u001B[2m\u001B[3m")

;; The file/OCR/pager tool namespaces (`grog.fs`, `grog.boofcv-pdf`,
;; `grog.pager` -> `grog.image-png`) drag in java.awt / POI / PDFBox / Tess4J /
;; BoofCV. The CLI classpath has them; the GraalVM server image omits
;; them (that reach is what made native-image unfixable). Referencing them
;; *lazily* keeps the CLI fully working while leaving the server's reach
;; AWT-free — callers degrade to nil when the namespace isn't on the classpath.
(defn- opt-var
  "Resolve `ns-str/var-str` on demand; nil if that namespace isn't present."
  [ns-str var-str]
  (try (requiring-resolve (symbol ns-str var-str))
       (catch Throwable _ nil)))

(defn- opt-call
  "Call an optional namespace's fn with `args`; nil when the namespace is absent."
  [ns-str var-str & args]
  (when-let [v (opt-var ns-str var-str)]
    (apply v args)))

(defn- tool-call-println!
  "Log a tool invocation line to stderr in magenta."
  [& args]
  (binding [*out* *err*]
    (print (appearance/ansi-tool-call))
    (apply println args)
    (print ansi-reset)
    (flush)))

(defn- debug-tool-names
  "Names of the tool definitions offered in a request `payload`."
  [payload]
  (->> (or (:tools payload) (get payload "tools") [])
       (keep (fn [spec]
               (let [n (get-in spec [:function :name])
                     n (or n (get-in spec ["function" "name"]))]
                 (when (seq (str n)) (str n)))))
       vec))

(defn- debug-tool-calls
  "Sequence of [tool-name args] for every tool_call embedded in the `messages` of a request `payload`."
  [payload]
  (let [msgs (or (:messages payload) (get payload "messages") [])]
    (mapcat (fn [msg]
              (if (map? msg)
                (let [sub (if (map? (:message msg)) (:message msg) msg)
                      tcs (or (:tool_calls sub) (get sub "tool_calls") [])]
                  (keep (fn [tc]
                          (when (map? tc)
                            (let [f (or (:function tc) (get tc "function"))
                                  nm (or (:name f) (get f "name"))
                                  args (or (:arguments f) (get f "arguments"))]
                              (when (seq (str nm)) [(str nm) args]))))
                        (vec tcs)))
                []))
            msgs)))

(defn- debug-log-tool-calls!
  "Explicit, easy-to-spot tool-call debug log to stderr, emitted when :debug-payload is on.
  Prints the tool definitions offered and any tool_calls the model made in this request."
  [payload]
  (binding [*out* *err*]
    (let [names (debug-tool-names payload)
          calls (vec (debug-tool-calls payload))]
      (println (str "grog: debug: tools offered (" (count names) "): "
                    (if (seq names) (str/join ", " names) "(none)")))
      (if (seq calls)
        (doseq [[i [nm args]] (map-indexed vector calls)]
          (println (str "grog: debug: tool_call[" i "] " nm " " (pr-str args))))
        (println "grog: debug: no tool_calls in this request's messages")))))

(def ^:private chat-initial-heading "I am Grog -- Trifle with me at your own peril.")

(def ^:private chat-startup-snark-fallback
  "Last-resort banner if the snark pool is somehow empty (should not happen)."
  "No snark pool — someone edited the wrong file. Pity.")

(defn- print-thinking! [s & {:keys [iter max]}]
  (when-not (str/blank? s)
    (print (appearance/ansi-thinking))
    (println (cond
                 (and iter max) (str "── thinking " iter "/" max " ──")
                 iter (str "── thinking " iter " ──")
                 :else "── thinking ──"))
    (println (str/trim s))
    (print ansi-reset)
    (flush)))

(defn- path-for-display [p]
  (try
    (str (-> (java.nio.file.Paths/get (str p) (into-array String []))
             .toAbsolutePath
             .normalize))
    (catch Exception _
      (str p))))

(defn- slurp-prompt-file! [raw-path]
  (let [p (str/trim (str raw-path))]
    (if (str/blank? p)
      (do (binding [*out* *err*] (println "grog: `@` needs a non-empty file path"))
          "[grog: @ path was empty]")
      (let [f (io/file p)]
        (cond
          (not (.exists f))
          (do (binding [*out* *err*] (println "grog: file not found:" (path-for-display p)))
              (str "[grog: file not found: " (path-for-display p) "]"))
          (not (.isFile f))
          (do (binding [*out* *err*] (println "grog: not a regular file:" (path-for-display p)))
              (str "[grog: not a regular file: " (path-for-display p) "]"))
          :else
          (try (slurp f :encoding "UTF-8")
               (catch Exception e
                 (binding [*out* *err*]
                   (println "grog: could not read file:" (path-for-display p) "-" (.getMessage e)))
                 (str "[grog: could not read " (path-for-display p) "]"))))))))

(defn- expand-at-token [^String token]
  (if (str/starts-with? token "@")
    (slurp-prompt-file! (subs token 1))
    token))

(defn- expand-line-at-paths
  ([line] (expand-line-at-paths line false))
  ([line echo-files?]
   (->> (str/split (str line) #"\s+")
        (remove str/blank?)
        (map (fn [token]
               (if (str/starts-with? token "@")
                 (let [path-raw (subs token 1)
                       content (slurp-prompt-file! path-raw)]
                   (when echo-files?
                     (println)
                     (println (str "── @" (str/trim path-raw) " ——"))
                     (doseq [ln (str/split-lines content)]
                       (println ln))
                     (println "——"))
                   content)
                 token)))
        (str/join " "))))


(defn- print-chat-context-line! [history]
  (let [msgs (chat-ctx/chat-context-messages history)
        ^String json (json/generate-string msgs)
        bytes (alength (.getBytes json "UTF-8"))
        kB (/ bytes 1024.0)
        ;; Rough estimate only (English-ish text; real tokenizer is model-specific).
        est-tok (max 1 (long (/ (count json) 4)))]
    (binding [*out* *err*]
      (printf "grog: chat context %.1f kB JSON, %d tok (est.)\n" kB est-tok)
      (flush))))

(defn- chat-prompt-str []
  (if-let [p (config/active-project-name)]
    (str p " > ")
    "chat> "))

(defn- chat-answer-prefix []
  (if-let [p (config/active-project-name)]
    (str "\n\n" p " > ")
    "\n\nchat> "))

(defn- read-chat-line-with-context! [history]
  (print-chat-context-line! history)
  (loop []
    (if-some [line (gread/read-prompt! (chat-prompt-str))]
      (if (str/blank? line)
        (recur)
        line)
      nil)))

(defn- read-paste-block!
  "Read a multi-line paste block. Empty line submits; Ctrl-D cancels."
  []
  (println "Paste mode: enter/paste text. Submit with a blank line; Ctrl-D to cancel.")
  (loop [lines []]
    (if-some [line (gread/read-prompt! "paste> ")]
      (if (str/blank? line)
        (str/join "\n" lines)
        (recur (conj lines line)))
      nil)))

(defn- build-message-from-stream-bufs
  [final-msg ^StringBuilder think-buf ^StringBuilder content-buf streamed-tool-calls]
  (let [from-final (when final-msg (or (:tool_calls final-msg) (:toolCalls final-msg)))
        tc (or (cond
                 (and (sequential? from-final) (seq from-final)) (vec from-final)
                 (map? from-final) [from-final]
                 :else nil)
               (when (sequential? streamed-tool-calls)
                 (vec streamed-tool-calls)))
        role (or (when final-msg (:role final-msg)) "assistant")
        content (str content-buf)]
    (cond-> {:thinking (str/trim (str think-buf))
             :content content
             :role role}
      (seq tc) (assoc :tool_calls tc))))

(defn- llm-merge-tool-call-chunks
  "Merge partial tool_call chunks from LLM SSE stream.
   Each chunk has :index; :function {:name, :arguments} arrive piecemeal.
   Returns a map of index -> complete tool_call."
  [acc new-chunks]
  (reduce (fn [m chunk]
            (let [idx (or (:index chunk) 0)
                  existing (get m idx {})
                  f (:function chunk)
                  new-name (when f (some-> (:name f) not-empty))
                  new-args (when f (some-> (:arguments f) str))
                  merged (cond-> existing
                           (:id chunk) (assoc :id (:id chunk))
                           (:type chunk) (assoc :type (:type chunk))
                           new-name (assoc-in [:function :name] new-name)
                           new-args (update-in [:function :arguments] str new-args))]
              (assoc m idx merged)))
          acc
          new-chunks))

(defn- llm-tool-calls-from-accum
  "Convert accumulated LLM tool_call map into the format execute-tool-call! expects.
   Returns vec of {:type \"function\" :id ... :function {:name ... :arguments ...}} or nil if incomplete."
  [acc]
  (when (seq acc)
    (let [sorted (sort-by key acc)
          complete (keep (fn [[_ tc]]
                           (let [f (or (:function tc) (get tc "function"))
                                 nm (some-> (or (:name f) (get f "name")) not-empty)
                                 args (some-> (or (:arguments f) (get f "arguments")) not-empty)
                                 id (or (:id tc) (get tc "id"))]
                             (when (and nm args (not (str/blank? nm)))
                               (cond-> {:type "function"
                                        :function {:name nm :arguments args}}
                                 id (assoc :id id)))))
                         sorted)]
      (when (seq complete) (vec complete)))))

(defn- sse-line->json
  "Parse an SSE line like `data: {...}` into a parsed JSON object, or nil."
  [^String line]
  (when (and line (str/starts-with? line "data:"))
    (let [payload (str/trim (subs line (count "data:")))]
      (when-not (= "[DONE]" payload)
        (try (json/parse-string payload true)
             (catch Exception _ nil))))))

(defn- line-source
  "Read lines from `rdr` on a daemon thread into an unbounded queue, so the
  streaming loop can poll with `:next` instead of blocking forever on a read
  that `cancel!` may not be able to interrupt promptly. Returns
  {:next <fn -> String-or-nil (poll 200ms)> :eof <fn -> bool when the reader has
   finished and the queue is drained> :close <fn>}.
  `:close` closes the reader, which unblocks (and terminates) the daemon thread;
  the daemon is daemon-scoped so a stray blocked read is never fatal to the app."
  [^java.io.BufferedReader rdr]
  (let [q    (java.util.concurrent.LinkedBlockingQueue.)
        done (atom false)]
    (doto (Thread.
            (fn []
              (try
                (loop []
                  (when-let [l (.readLine rdr)]
                    (.put q l)
                    (recur)))
                (catch Throwable _))
              (reset! done true))
            "grog-sse-reader")
      (.setDaemon true)
      (.start))
    {:next  (fn [] (.poll q 200 java.util.concurrent.TimeUnit/MILLISECONDS))
     :eof   (fn [] (and @done (.isEmpty q)))
     :close (fn [] (try (.close rdr) (catch Throwable _)))}))

(defn- extract-llm-delta
  "Extract content/thinking/tool_calls from an LLM SSE delta object."
  [delta]
  (let [content (some-> (:content delta) str)
        ;; OpenRouter uses :reasoning, some providers use :reasoning_content
        reasoning (or (some-> (:reasoning delta) str)
                      (some-> (:reasoning_content delta) str))
        tc (let [t (:tool_calls delta)]
             (cond (and (sequential? t) (seq t)) (vec t)
                   (map? t) [t]
                   :else nil))]
    {:content content
     :thinking reasoning
     :tool_calls tc}))

(defn- rough-token-est
  "Rough token estimate: ~4 JSON chars per token."
  [messages]
  (int (/ (count (json/generate-string messages)) 4)))

(defn- trim-messages-to-budget
  "Keep system messages; drop oldest non-system messages until the rough token estimate
   is under `max-tokens`. Prints a warning to stderr when trimming occurs."
  [messages max-tokens]
  (if-not (and max-tokens (pos? (long max-tokens)))
    messages
    (let [system-msgs (filterv #(= "system" (:role %)) messages)
          non-system (filterv #(not= "system" (:role %)) messages)
          sys-tokens (reduce + (map (comp rough-token-est vector) system-msgs))]
      (if (> sys-tokens max-tokens)
        (do
          (binding [*out* *err*]
            (println (str "grog: warning: system prompts alone exceed context budget of " max-tokens " tokens")))
          system-msgs)
        (let [non-tokens (mapv (comp rough-token-est vector) non-system)
              budget (- max-tokens sys-tokens)]
          ;; Accumulate newest messages backward until budget is full
          (loop [i (dec (count non-system))
                 used 0
                 keep-count 0]
            (if (and (>= i 0) (<= (+ used (nth non-tokens i)) budget))
              (recur (dec i) (+ used (nth non-tokens i)) (inc keep-count))
              (let [dropped (- (count non-system) keep-count)]
                (when (pos? dropped)
                  (binding [*out* *err*]
                    (println (str "grog: trimmed " dropped " old messages to fit context budget of " max-tokens " tokens"))))
                (into system-msgs (subvec non-system (- (count non-system) keep-count)))))))))))

(defn- post-chat-stream!
  "POST to OpenAI-compatible /v1/chat/completions with `stream: true`.
   Handles SSE format: `data: {...}` lines."
  [messages tools stream-opts]
  (let [answer-prefix (or (:answer-prefix stream-opts) (chat-answer-prefix))
        thinking-iter (:thinking-iter stream-opts)
        thinking-max (:thinking-max stream-opts)
        ;; Optional cancellation context (GUI Stop). `cancel-state` is a map
        ;; {:flag <atom bool> :stream <atom Closeable>}; nil = uncancellable
        ;; (headless CLI, /jobs, chron). Bound in this outer scope so the outer
        ;; catch clause can detect a user-initiated stop.
        cancel-state (:cancel-state stream-opts)
        ;; DERIVE the budget from the endpoint's own window (cached probe). There
        ;; is no configured number any more: `context-budget` returns nil when the
        ;; window cannot be learned, and nil means DO NOT TRIM — send the
        ;; conversation intact and let an actual refusal teach us the limit
        ;; (`chat-with-tools!` handles that by distilling and retrying the round).
        ;; A constant here was the bug: right for no model in particular.
        budget (models/context-budget)
        trimmed-msgs (trim-messages-to-budget messages budget)
        url (str (str/trim (config/llm-url)) "/chat/completions")
        payload (let [base {:model (config/model)
                            :messages (mapv ctx/wire-message trimmed-msgs)
                            :stream true}
                       with-tools (if (seq tools) (assoc base :tools tools) base)
                       with-tokens (if (config/llm-max-tokens)
                                     (assoc with-tools :max_tokens (config/llm-max-tokens))
                                     with-tools)
                       with-temp (if (config/llm-temperature)
                                   (assoc with-tokens :temperature (config/llm-temperature))
                                   with-tokens)]
                  (if-let [extra (config/llm-extra-payload)]
                    (config/deep-merge with-temp extra)
                    with-temp))
        headers (merge {"Content-Type" "application/json"}
                       (config/llm-auth-headers))
        json-body (json/generate-string payload)
        _ (context-debug/maybe-dump! (projects/project-dir-for-active) json-body)]
    (when (config/llm-debug-payload?)
      (binding [*out* *err*]
        (println "grog: LLM request ->" url)
        (println (json/generate-string payload {:pretty true})))
      (debug-log-tool-calls! payload))
    (try
      (let [resp (http/post url {:headers headers
                                 :content-type "application/json"
                                 :body json-body
                                 :as :stream
                                 :conn-timeout (config/llm-conn-timeout-ms)
                                 :socket-timeout (config/llm-socket-timeout-ms)
                                 :throw-exceptions false})
            status (:status resp)]
        (if-not (= 200 status)
          (let [body-str (try (slurp ^java.io.InputStream (:body resp)) (catch Exception _ nil))]
            (when (config/llm-debug-payload?)
              (binding [*out* *err*] (println "grog: LLM error response:" body-str)))
            ;; A CONTEXT OVERFLOW IS CARRIED, not just printed: the round loop
            ;; (`chat-with-tools!`) can DISTILL and re-send this round, and the
            ;; ceiling the provider names is the best evidence there is about the
            ;; real window. Every other non-200 stays a plain failure.
            (merge {:ok false :error (str "HTTP " status " " (str/trim (or body-str "")))
                    :live-thinking-printed? false :live-content-printed? false}
                   (let [o (ctx/parse-overflow status body-str)]
                     (when o
                       {:overflow? true
                        :context-limit (:context-limit o)
                        :prompt-tokens (:prompt-tokens o)}))))
          (with-open [^java.io.Closeable stream (:body resp)]
            (let [think-buf (StringBuilder.)
                  content-buf (StringBuilder.)
                  in-thinking (atom false)
                  any-live (atom false)
                  started-answer (atom false)
                  any-content-live (atom false)
                  streamed-tool-calls (atom nil)
                  streamer (atom (md-stream/empty-state))
                  cancel-flag (when cancel-state (:flag cancel-state))
                  cancelled? #(boolean (and cancel-flag @cancel-flag))
                  line-src (line-source (io/reader stream))
                  next-line (:next line-src)
                  src-eof? (:eof line-src)]
              (when cancel-state
                (reset! (:stream cancel-state) stream))
              (letfn [(finish! [last-msg last-tc]
                          (when @in-thinking
                            (print ansi-reset)
                            (println)
                            (reset! in-thinking false))
                          (let [md? (config/format-markdown?)
                                stream-live? (config/chat-stream-live-content?)
                                raw-stream-live? (and stream-live? (not md?))
                                md-stream-live? (and md? (config/chat-stream-live-markdown?))
                                ;; Convert OpenAI partial tool_call accumulator to final vec
                                final-tc (or last-tc
                                             (llm-tool-calls-from-accum @streamed-tool-calls))]
                            (when md-stream-live?
                              (let [[emitted _] (md-stream/finish @streamer)]
                                (when (seq emitted)
                                  (when-not @started-answer
                                    (reset! started-answer true)
                                    (reset! any-content-live true)
                                    (print answer-prefix))
                                  (doseq [s emitted
                                          :when (seq s)]
                                    (print s)
                                    (flush)))))
                            (let [skip-final-render? (or (and raw-stream-live? @any-content-live)
                                                         (and md-stream-live? @any-content-live))
                                  buf-len (.length content-buf)
                                  dumped-buf? (and (pos? buf-len) (not skip-final-render?))]
                              (when (config/llm-debug-response?)
                                (binding [*out* *err*]
                                  (println "grog: raw response content:")
                                  (println (str content-buf))
                                  (println "grog: end raw response content")))
                              (when dumped-buf?
                                (opt-call "grog.pager" "emit-final-reply!"
                                          {:answer-prefix answer-prefix
                                           :raw-content (str content-buf)
                                           :ansi-answer (appearance/ansi-answer)
                                           :ansi-reset ansi-reset}))
                              (print ansi-reset)
                              (cond
                                md-stream-live?
                                ;; Markdown blocks were already rendered with their own
                                ;; trailing newlines; don't double the linefeeds.
                                nil

                                raw-stream-live?
                                ;; Raw tokens may not end with a newline; keep the
                                ;; historical one blank line before the next prompt.
                                (do (println) (println))

                                :else
                                ;; Buffered markdown was already rendered with trailing
                                ;; newlines by md-render; don't add another blank line.
                                (when-not md? (println)))
                              (flush)
                              ;; Signal to the caller that the LLM produced its
                              ;; final output for this response and no more will
                              ;; come.
                              (print "<EOL>\n")
                              (flush)
                              {:ok true
                               :body {:message (build-message-from-stream-bufs last-msg think-buf content-buf final-tc)}
                               :live-thinking-printed? @any-live
                               :live-content-printed? (boolean (or skip-final-render? dumped-buf?))})))
                      (handle-delta! [delta]
                          (let [{:keys [content thinking tool_calls]} (extract-llm-delta delta)]
                            (when (and (config/chat-show-thinking?) (seq thinking))
                              (when-not @in-thinking
                                (reset! in-thinking true)
                                (reset! any-live true)
                                (print (appearance/ansi-thinking))
                                (print (cond
                                         (and thinking-iter thinking-max)
                                         (str "── thinking " thinking-iter "/" thinking-max " ──\n")
                                         thinking-iter
                                         (str "── thinking " thinking-iter " ──\n")
                                         :else "── thinking ──\n")))
                              (print thinking)
                              (flush))
                            (when (seq thinking)
                              (.append think-buf thinking))
                            (when (seq content)
                              (when @in-thinking
                                (print ansi-reset)
                                (println)
                                (reset! in-thinking false))
                              (.append content-buf content)
                              (cond
                                ;; Markdown block streaming: emit completed blocks
                                ;; as the model produces them.
                                (and (config/format-markdown?)
                                     (config/chat-stream-live-markdown?))
                                (let [[emitted new-state] (md-stream/feed @streamer content)]
                                  (reset! streamer new-state)
                                  (when (seq emitted)
                                    (when-not @started-answer
                                      (reset! started-answer true)
                                      (reset! any-content-live true)
                                      (print answer-prefix))
                                    (doseq [s emitted
                                            :when (seq s)]
                                      (print s)
                                      (flush))))
                                ;; Plain raw streaming (existing behavior).
                                (and (config/chat-stream-live-content?)
                                     (not (config/format-markdown?)))
                                (do (when-not @started-answer
                                      (reset! started-answer true)
                                      (reset! any-content-live true)
                                      (print answer-prefix)
                                      (print (appearance/ansi-answer)))
                                    (print content)
                                    (flush))))
                            (when (seq tool_calls)
                              (swap! streamed-tool-calls llm-merge-tool-call-chunks tool_calls))))]
                (loop []
                  (if (cancelled?)
                    (finish! nil nil)
                    (let [line (next-line)]
                      (cond
                        ;; poll timed out with no line yet: keep waiting for the
                        ;; daemon (this is where cancel! gets to run promptly)
                        (and (nil? line) (not (src-eof?)))
                        (recur)

                        (nil? line)
                        (finish! nil nil)

                        (str/blank? line)
                        (recur)

                        (str/starts-with? line ":")
                        (recur) ; SSE keep-alive

                        :else
                        (if-let [obj (sse-line->json line)]
                          (let [choices (:choices obj)
                                delta (some-> choices first :delta)
                                finish-reason (some-> choices first :finish_reason)]
                            (when delta (handle-delta! delta))
                            (if (some? finish-reason)
                              (finish! nil nil)
                              (recur)))
                          (recur)))))))))))
      (catch Exception e
        (if (and cancel-state @(:flag cancel-state))
          {:ok false :error "stopped" :stopped true
           :live-thinking-printed? false :live-content-printed? false}
          {:ok false :error (.getMessage e)
           :live-thinking-printed? false :live-content-printed? false})))))

(defn- chat-round!
  "Dispatch chat round to the configured provider."
  [messages tools stream-opts]
  (post-chat-stream! messages tools stream-opts))

(defn- message-thinking [body m]
  (or (some-> (:thinking body) str str/trim not-empty)
      (some-> (:thought body) str str/trim not-empty)
      (some-> (:thinking m) str str/trim not-empty)
      (some-> (:thought m) str str/trim not-empty)
      (some-> (:reasoning_content m) str str/trim not-empty)))

(defn- message-tool-calls [m]
  (let [raw (or (:tool_calls m) (:toolCalls m) [])
        tcs (vec raw)]
    (vec (filter (fn [tc]
                   (let [f (or (:function tc) (get tc "function"))
                         nm (str (or (:name f) (get f "name") ""))]
                     (when (config/llm-debug-payload?)
                       (when (str/blank? nm)
                         (binding [*out* *err*]
                           (println "grog: debug: filtering blank tool_call:" (pr-str tc)))))
                     (not (str/blank? nm))))
                 tcs))))

(defn- execute-tool-call! [tc]
  (let [f (or (:function tc) (get tc "function"))
        nm (str (or (:name f) (get f "name") ""))
        args (or (:arguments f) (get f "arguments"))]
    (if (str/blank? nm)
      (do (binding [*out* *err*]
            (println "grog: warning: received tool_call with blank name, skipping"))
          "Error: tool call missing name")
      (do
        (cond
          (= nm "brave_web_search")
          (let [q (:query (brave/parse-web-search-args args))]
            (if (str/blank? q)
              (tool-call-println! "grog: tool" nm "(query missing or empty)")
              (tool-call-println! "grog: tool" nm (pr-str q))))
          (#{"read_office_document" "read_pdf_document" "ocr_pdf_document"
             "analyze_pdf_line_drawings"} nm)
          (if-let [p (some-> (opt-call "grog.fs" "tool-log-path" args) not-empty)]
            (tool-call-println! "grog: tool" nm (pr-str p))
            (tool-call-println! "grog: tool" nm "(path missing or empty)"))
          (#{"assoc_store" "assoc_get" "assoc_keys" "assoc_search"} nm)
          (tool-call-println! "grog: tool" nm (pr-str (assoc-memory/tool-log-summary nm args)))
          (#{"list_skills" "read_skill" "save_skill" "delete_skill"} nm)
          (tool-call-println! "grog: tool" nm
                              (when (#{"read_skill" "save_skill" "delete_skill"} nm)
                                (let [m (cond (map? args) args
                                              (string? args) (try (json/parse-string args true) (catch Exception _ {}))
                                              :else {})
                                      id (or (:id m) (get m "id"))]
                                  (str " " (pr-str id)))))
          (= nm "with_api_key")
          (tool-call-println! "grog: tool" nm (wkey/tool-log-summary args))
          (= nm "run_babashka")
          (tool-call-println! "grog: tool" nm (babashka/tool-log-summary args))
          (mcp/mcp-admin-tool-name? nm)
          (when-let [s (mcp/tool-log-summary nm args)]
            (tool-call-println! "grog: tool" nm (pr-str s)))
          (mcp/tool-name-mcp? nm)
                        (when-let [s (mcp/tool-log-summary nm args)]
                      (tool-call-println! "grog: tool" nm (pr-str s)))
                    ;; no summarizer for this tool: fall back to the raw parameters, so
                    ;; the line says WHAT ran, not just which tool ran it.
                    :else (if-let [p (tool-args/preview args 200)]
                            (tool-call-println! "grog: tool" nm p)
                            (tool-call-println! "grog: tool" nm)))
        (cond
          (= nm "brave_web_search") (brave/run-web-search! args)
          (= nm "read_office_document") (opt-call "grog.fs" "run-read-office-document!" args)
          (= nm "read_pdf_document") (opt-call "grog.fs" "run-read-pdf-document!" args)
          (= nm "ocr_pdf_document") (opt-call "grog.fs" "run-ocr-pdf-document!" args)
          (= nm "analyze_pdf_line_drawings") (opt-call "grog.boofcv-pdf" "run-analyze-pdf-line-drawings!" args)
          (= nm "assoc_store") (assoc-memory/run-assoc-store! args)
          (= nm "assoc_get") (assoc-memory/run-assoc-get! args)
          (= nm "assoc_keys") (assoc-memory/run-assoc-keys! args)
          (= nm "assoc_search") (assoc-memory/run-assoc-search! args)
          (= nm "list_skills") (skills/run-list-skills! args)
          (= nm "read_skill") (skills/run-read-skill! args)
          (= nm "save_skill") (skills/run-save-skill! args)
          (= nm "delete_skill") (skills/run-delete-skill! args)
          (= nm "with_api_key") (wkey/run-with-api-key! args)
          (= nm "run_babashka") (babashka/run-babashka! args)
          (mcp/mcp-admin-tool-name? nm) (mcp/run-mcp-admin-tool! nm args)
          (mcp/tool-name-mcp? nm) (mcp/run-tool! nm args)
          :else
          (str "Unknown tool \"" nm "\". Available: read_office_document, read_pdf_document, ocr_pdf_document, analyze_pdf_line_drawings, assoc_store, assoc_get, assoc_keys, assoc_search"
               (when (config/skills-configured?) ", list_skills, read_skill, save_skill, delete_skill")
               (when (brave/brave-search-configured?) ", brave_web_search")
               (when (config/with-api-key-configured?) ", with_api_key")
               (when (config/babashka-configured?) ", run_babashka")
               (when (edn-store/configured?)
                 ", mcp_config_load, mcp_config_save, mcp_servers_set, mcp_reload; <serverId>_<toolName> from cached MCP tools/list (process starts on first call)")
               "."))))))

(defn- tool-result-messages [tool-calls]
  (mapv (fn [tc]
          (let [nm (str (or (get-in tc [:function :name])
                            (get-in tc ["function" "name"])
                            ""))
                id (or (:id tc) (get tc "id"))
                raw-result (execute-tool-call! tc)
                max-chars (config/max-tool-result-chars)
                content (if (and max-chars (> (count raw-result) max-chars))
                          (str (subs raw-result 0 max-chars)
                               "\n\n[grog: tool result truncated from " (count raw-result) " to " max-chars " chars]")
                          raw-result)]
            (if (str/blank? nm)
              {:role "tool" :tool_name "" :content "Error: tool call missing name"}
              (cond-> {:role "tool"
                       :tool_name nm
                       :content content}
                id (assoc :tool_call_id id)))))
        tool-calls))

(defn chat-tools-payload []
  (vec (concat (vec (keep identity
                          [(opt-call "grog.fs" "read-office-document-tool-spec")
                           (opt-call "grog.fs" "read-pdf-document-tool-spec")
                           (opt-call "grog.fs" "ocr-pdf-document-tool-spec")
                           (opt-call "grog.boofcv-pdf" "analyze-pdf-line-drawings-tool-spec")]))
               (assoc-memory/tool-specs)
               (when (brave/brave-search-configured?)
                 [(brave/tool-spec)])
               (when (config/skills-configured?)
                 [(skills/list-skills-tool-spec)
                  (skills/read-skill-tool-spec)
                  (skills/save-skill-tool-spec)
                  (skills/delete-skill-tool-spec)])
               (when (config/with-api-key-configured?)
                 [(wkey/tool-spec)])
               (when (config/babashka-configured?)
                 [(babashka/tool-spec)])
               (or (mcp/tool-specs-for-chat) []))))

(defn- tool-spec-name [spec]
  (str (or (get-in spec [:function :name])
           (get-in spec ["function" "name"])
           "")))

(defn- tool-spec-description [spec]
  (str (or (get-in spec [:function :description])
           (get-in spec ["function" "description"])
           "")))

(defn- description-one-liner [desc]
  (let [s (-> (str desc) str/trim (str/replace #"\s+" " "))]
    (if (str/blank? s)
      "(no description)"
      (let [by-sentence (first (str/split s #"(?<=[.!?])\s+"))
            cand (if (str/blank? by-sentence) s by-sentence)]
        (if (> (count cand) 130)
          (str (subs cand 0 127) "…")
          cand)))))

(defn- active-tool-rows []
  (->> (chat-tools-payload)
       (map (fn [spec]
              (let [n (tool-spec-name spec)]
                {:name n
                 :role (description-one-liner (tool-spec-description spec))})))
       (remove (comp str/blank? :name))
       (sort-by :name)
       vec))

(defn- print-active-tools! []
  (println "Tools in this session (same set sent to the model):")
  (doseq [{:keys [name role]} (active-tool-rows)]
    (println " " name "—" role))
  (println "Optional tools: grog.edn (:with-api-key, :edn-store, …); MCP via edn-store + /mcp or mcp_* (cached tools/list, lazy server processes); Brave/with_api_key use the OS keyring (/secret)."))

(defn- handle-tools-command! [line]
  (when (re-matches #"(?i)^/tools$" (str/trim line))
    (print-active-tools!)
    true))

(defn- handle-skills-command! [line]
  (when-let [m (re-matches #"(?i)^/skills(?:\s+(.+))?$" (str/trim line))]
    (if-let [id-raw (some-> (second m) str str/trim not-empty)]
      (skills/print-cli-skill-body! id-raw)
      (skills/print-cli-summary!))
    true))

(defn- print-buffered-reply!
  "Show full answer (markdown vs plain per config) via `grog.pager/emit-final-reply!`.
  `<image-png>path</image-png>` opens a PNG file in an image viewer window (see `grog.image-png`)."
  [content answer-prefix]
  (opt-call "grog.pager" "emit-final-reply!"
            {:answer-prefix answer-prefix
             :raw-content content
             :ansi-answer (appearance/ansi-answer)
             :ansi-reset ansi-reset}))

(defn- chat-with-tools!
  "Run /v1/chat/completions, executing `tool_calls` (Office/PDF, OCR, BoofCV lines, optional Brave,
  optional assoc_* kv-store; with active project, dialog turns append to the project home) until a text reply or error."
  ([messages] (chat-with-tools! messages {}))
  ([messages opts]
   (let [answer-prefix (or (:answer-prefix opts) (chat-answer-prefix))
         tools (chat-tools-payload)
         tool-limit (config/chat-tool-loop-limit)
         iter-max (when tool-limit (inc tool-limit))]
     (loop [msgs messages
            n 0
            last-thinking nil
            ;; how many times this ROUND has been distilled and re-sent after a
            ;; real context overflow. Bounded, and each attempt is strictly
            ;; smaller, so this cannot loop.
            recoveries 0]
       (mcp/reap-idle-servers!)
       (if (and tool-limit (> n tool-limit))
         {:ok false
          :error (str "Tool loop limit exceeded (" tool-limit " rounds). Set :cli :chat-tool-loop-limit higher or remove it for no limit.")
          :thinking last-thinking}
         (let [stream-opts (cond-> {:answer-prefix answer-prefix
                                    :thinking-iter (inc n)}
                            iter-max (assoc :thinking-max iter-max)
                            (:cancel-state opts) (assoc :cancel-state (:cancel-state opts)))
               {:keys [ok body error live-thinking-printed? live-content-printed?]
                :as round}
               (chat-round! msgs tools stream-opts)]
           (if-not ok
             (if (and (:overflow? round) (< recoveries 2))
               ;; THE PROMPT DID NOT FIT. That is evidence about the model, not the
               ;; end of the job: learn the window the provider named, distill the
               ;; conversation hard, and re-send THIS ROUND. Before this, the
               ;; overflow was returned as a string, the caller reported it, and
               ;; the job died with nothing learned.
               (let [limit (:context-limit round)
                     _ (when limit
                         (try (models/remember-context-window! (config/llm-url) (config/model) limit)
                              (catch Throwable _ nil)))
                     target (when limit
                              (max 512 (- (long limit)
                                          (long (or (try (models/completion-reserve limit)
                                                         (catch Throwable _ 2048))
                                                    2048)))))
                     smaller (ctx/distill msgs {:budget target})]
                 (binding [*out* *err*]
                   (println (str "grog: context overflow — distilled " (count msgs) " message(s) to fit "
                                 (or limit "the model's window") " and retrying this round")))
                 (if (and (= (count smaller) (count msgs))
                          (>= (ctx/est-tokens smaller) (ctx/est-tokens msgs)))
                   ;; Nothing left to shrink: a prompt this small being refused is
                   ;; not a size problem we can solve here. Report it honestly
                   ;; rather than looping.
                   {:ok false :error error :thinking last-thinking}
                   (recur smaller n last-thinking (inc recoveries))))
               {:ok false :error error :thinking last-thinking})
             (let [m (:message body)
                   thinking (message-thinking body m)
                   tcalls (message-tool-calls m)
                   content (str (or (:content m) ""))
                   ti (inc n)]
               (if (seq tcalls)
                 (recur (into (conj msgs m) (tool-result-messages tcalls))
                        (inc n)
                        (or thinking last-thinking)
                        recoveries)
                 {:ok true :content content :thinking (or thinking last-thinking)
                  :live-thinking-printed? (boolean live-thinking-printed?)
                  :live-content-printed? (boolean live-content-printed?)
                  :answer-prefix answer-prefix
                  :thinking-iter ti
                  :thinking-max iter-max})))))))))

(defn run-tool-loop-on-messages
  "Run one full LLM tool loop from initial `messages` (for `/jobs`, chron, the
  GUI, etc.). Returns same map as internal chat round. `cancel-state` (optional)
  is forwarded as the cancellation context (see `grog.cancel`)."
  [messages & {:keys [answer-prefix cancel-state] :or {answer-prefix "\n\n[grog] "}}]
  (chat-with-tools! messages (cond-> {:answer-prefix answer-prefix}
                               cancel-state (assoc :cancel-state cancel-state))))

(declare help-text handle-shell-command! handle-jobs-command! handle-chron-command!
         handle-mcp-command! handle-project-command! handle-secret-command!
         handle-doctor-command! handle-reset-command!
         handle-soul-command! handle-model-command! handle-tasks-command!
         handle-provider-command!)

(defn- kv-save-state!
  "Persist a JSON snapshot of current session state to the KV restore key
  (`grog/restore-on-start` in the per-project default store) so the next startup
  resumes with it. Returns a short status string; never throws."
  [snapshot]
  (try
    (let [payload (json/generate-string snapshot)]
      (assoc-memory/run-assoc-store! (json/encode {:key "grog/restore-on-start"
                                                   :value payload}))
      (str "kv state saved (" (count payload) " bytes)"))
    (catch Exception e
      (str "kv save failed: " (.getMessage e)))))

(defn- handle-shutdown-command!
  "Save current session state to the KV restore spot, then signal the app to quit.
  Snapshot includes active project, chat history tail, timestamps, and a note; the
  next `kv-startup-restore` will print it at boot so state is not lost."
  [history]
  (let [snapshot {:saved-at (str (java.time.Instant/now))
                  :project (config/active-project-name)
                  :hist-turns (count history)
                  :hist-tail (vec (take-last 8 (map #(if (string? %) %
                                                        (str (pr-str %))) history)))
                  :note "Saved by /shutdown. Replaced at next /shutdown."}
        status (kv-save-state! snapshot)]
    (println status)
    (println "Goodbye — state saved to grog/restore-on-start.")
    ::quit))

(defn- procedure-dir-for-active
  "The active project's `procedures/` directory, or nil when there is no project."
  []
  (some-> (projects/project-dir-for-active) procedures/procedures-dir))

(def ^:private query-history
  "The CLI's `/q` thread: `[{:user … :assistant …} …]`, newest last. Kept apart
  from the session history (`run-chat!`'s `history`) on purpose: a lookup must
  never reach a real turn's context, and a real turn must never reach a lookup's.
  `resolve`d per call so a test can replace it without recompiling."
  (atom []))

(defn- handle-query-command!
  "`/q [text]` — ask the model a question in an EMPTY context, for a look-up.

  No system prompt, no session history, no MCP tools, and only the belt's
  read-only tools (`grog.agent.tools/portable-tool?`). The answer is printed
  by the loop's `:answer` segments and appended to `query-history`, so the next
  `/q` continues the last one while the real conversation is untouched. `/q`
  alone lists the scratch thread and sends nothing."
  [line]
  (when-let [m (re-matches #"(?i)^/q(?:\s+(.*))?$" (str/trim (str line)))]
    (let [q (str/trim (str (or (second m) "")))
          !qh (resolve 'grog.core/query-history)]
      (if (str/blank? q)
        (let [qs (seq @@!qh)]
          (if qs
            (do (println (str "queries — " (count qs)
                              " question/answer pair(s) in the scratch thread; nothing sent"))
                (doseq [l qs]
                  (println (str "  " (:user l)))
                  (println (str "  -> " (:assistant l)))))
            (println "queries: none yet — /q <question> asks in an empty context")))
        (let [llm {:url (config/llm-url)
                   :model (config/model)
                   :key (config/llm-api-key)}
              res (if-let [rt (opt-var "grog.agent.loop" "run-turn!")]
                    (rt {:llm llm
                         :message q
                         :history (vec @@!qh)
                         ;; NO `:system` — an empty context is the point
                         :extra-tools (chat-tools-payload)
                         :portable-tools? true
                         :max-steps (config/chat-tool-loop-limit)
                         :on-event (fn [seg]
                                     (case (:kind seg)
                                       :answer (print (str (:text seg)))
                                       :thinking (binding [*out* *err*]
                                                   (print (str (:text seg))))
                                       nil))})
                    {:ok false :error "the agent loop is not available in this build"})]
          (println)
          (if-let [ans (not-empty (str/trim (str (or (:text res) ""))))]
            ;; `!qh` is the resolved VAR; one deref is the atom, two the value
            (swap! (deref !qh) conj {:user q :assistant ans})
            (when-let [e (:error res)]
              (binding [*out* *err*] (println (str "[grog] query failed: " e)))))
          (flush))))
    true))

(def ^:private procedure-command-pattern
  "`/proc` — the command, matched with its arguments. `/procedure` is accepted as
  an alias and nothing else is: `/project` and `/procedures` must NOT match, so the
  name is anchored and the `edure` tail is optional but the boundary is mandatory."
  #"(?i)^/proc(?:edure)?(?:\s+(.*))?$")

(defn- handle-procedure-command!
  "`/proc [list | check <id> | run <id> [k=v…]]` (`/procedure` still works).

  THE COMMAND EXISTS BECAUSE THE TOOL IS NOT ENOUGH. A procedure is the one thing in
  grog meant to run with NO model — a standing job, an overnight deploy — so it must
  be runnable by a human without a conversation. Before this, `procedure` was a
  model-only tool: you could not list, check or run one from the prompt, which made
  the whole feature unreachable unless a model decided to use it.

  WHY THE SHORT NAME. It shipped as `/procedure`, and the complaint was exact: you
  type `/proc`, nothing recognises it, and the line goes to the model to be
  *deciphered* — an LLM turn spent guessing that a typo meant a command that
  already exists. A command a user half-remembers must be cheap to spell, so
  `/proc` is the name now. `/procedure` is kept as an alias (docs, older
  transcripts, muscle memory, and the plural `/procedures` still correctly means
  nothing) — a rename that breaks a name people already type is a second bug.

  `check` before `run` is not ceremony: it is the only way to learn that a
  procedure's own inputs, `:when` targets and `(sh …)` forms are sound WITHOUT
  touching the systems it mutates.

  `run` asks before a `:mutating` step, one at a time, because a procedure is a
  bundle of shell commands and one blanket yes is not consent."
  [line]
  (when-let [[_ rest] (re-matches procedure-command-pattern (str/trim line))]
    (let [r (str/trim (or rest ""))
          dir (procedure-dir-for-active)]
      (cond
        (nil? dir) (println "No active project — a procedure belongs to a project. /project <name>")

        (str/blank? r)
        (do (println "/proc list                    — the project's procedures")
            (println "/proc check <id>              — validate, run NOTHING")
            (println "/proc run <id> [k=v …]         — run; asks before each :mutating step")
            (println "/proc run <id> yes=1           — approve ALL :mutating steps (be sure)")
            (println "/proc run <id> from=3          — resume at step 3 after a failure")
            (println "(/procedure also works.)"))

        (re-matches #"(?i)^list$" r)
        (let [rows (procedures/list-procedures dir)]
          (if (empty? rows)
            (println "No procedures in" (str dir) "— a procedure is a <name>.edn file there.")
            (doseq [row rows]
              (cond
                (:error row) (println (format "%-20s BROKEN: %s" (:id row) (:error row)))
                :else (let [p (try (procedures/load-procedure dir (:id row))
                                   (catch Throwable _ nil))
                            probs (when p (try (procedures/check-procedure p (:id row))
                                               (catch Throwable _ nil)))]
                        (if (seq probs)
                          (println (format "%-20s INVALID (%d) — /proc check %s"
                                           (:id row) (count probs) (:id row)))
                          (println (format "%-20s %s  [%d check(s), %d step(s)]  %s"
                                           (:id row) (or (:about row) "")
                                           (:checks row) (:steps row)
                                           (or (history/summarize-last (:id row)) "never run")))))))))

        (re-matches #"(?i)^check\s+\S+$" r)
        (let [id (str/trim (subs r 5))
              proc (procedures/load-procedure dir id)]
          (if-not proc
            (println "No such procedure:" (pr-str id) "— /proc list")
            (let [probs (procedures/check-procedure proc id)]
              (if (empty? probs)
                (println id "is runnable:" (or (:about proc) "")
                         (str "(" (count (:inputs proc)) " input(s), "
                              (count (:checks proc)) " check(s), "
                              (count (:steps proc)) " step(s))"))
                (do (println id "will NOT run —" (count probs) "problem(s):")
                    (doseq [p probs] (println "  " p)))))))

        (re-matches #"(?i)^run\s+\S+.*$" r)
        ;; NOT `args` — grog.core defines `args` as a FUNCTION (the parsed CLI
        ;; args), so binding a local `args` shadows it and every later call throws
        ;; ClassCastException. A name in this namespace is not free.
        (let [parts (str/split (subs r 4) #"\s+")
              id (first parts)
              ;; `(clojure.core/vec …)` EXPLICITLY: something in this namespace's
              ;; refer-clojure/`:use` makes bare `vec` a String here, and a
              ;; ClassCastException naming String is how that shows up.
              extra (clojure.core/vec (clojure.core/rest parts))
              proc (procedures/load-procedure dir id)]
          (if-not proc
            (println "No such procedure:" (pr-str id) "— /proc list")
            (let [probs (try (procedures/check-procedure proc id) (catch Throwable _ nil))]
              (if (seq probs)
                (println id "will NOT run —" (count probs)
                         "problem(s). /proc check" id)
                (let [inputs (into {} (for [a extra
                                            :when (re-matches #"[A-Za-z0-9_-]+=.*" a)
                                            :let [[k v] (str/split a #"=" 2)]]
                                        [k v]))
                      yes? (contains? (set extra) "yes=1")
                      from (some->> extra
                                    (keep #(second (re-matches #"from=(\d+)" %)))
                                    first str parse-long)
                      ;; ASK, step by step, in the terminal. A procedure is
                      ;; unattended by definition, so the approval must be an
                      ;; explicit act per step — not one word for fifteen.
                      ;; A :required input with nothing passed PROMPTS, which is
                      ;; what the format promises. Substituting a blank is how
                      ;; `rm -rf ${dir}/` becomes `rm -rf /` — a plausible
                      ;; command that does something catastrophic.
                      inputs (reduce (fn [acc i]
                                       (let [k (name (:id i))
                                             a (:attrs i)]
                                         (if (and (:required a)
                                                  (contains? acc k))
                                           acc
                                           (if (and (:required a)
                                                    (not (contains? a :default)))
                                             (do (print (str "      " k " — " (or (:desc a) "") " "))
                                                 (flush)
                                                 (let [v (str/trim (or (read-line) ""))]
                                                   (if (empty? v) acc (assoc acc k v))))
                                             acc))))
                                     inputs
                                     (:inputs proc))
                      res (procedures/run-procedure
                            proc {:inputs inputs
                                  :yes? yes?
                                  :from from
                                  :emit (fn [e]
                                          (when-let [t (not-empty (str (:text e)))]
                                            (println t))
                                          (when-let [o (not-empty (str (:out e)))]
                                            (doseq [l (str/split-lines o)]
                                              (println "        " l))))
                                  :approve (fn [step]
                                             (print (str "      about to run " (:id step)
                                                         " — this MUTATES. Run it? [y/N] "))
                                             (flush)
                                             (let [a (str/trim (or (read-line) ""))]
                                               (boolean (re-matches #"(?i)y(es)?" a))))})]
                  (println)
                  (case (:status res)
                    :refused (println "REFUSED — a check failed, so nothing ran.")
                    :failed (println "FAILED at step" (str (:stopped-at res))
                                     "— fix it, then: /proc run" id
                                     (str "from=" (:resume-from res)))
                    :ok (println "OK —" (:ran res) "step(s) in" (:duration-ms res) "ms")
                    (println (str (:status res)))))))))

        :else
        (println "Unknown /proc argument. /proc for help")))))

(def ^:private known-slash-commands
  "Every slash command the router below answers, WITHOUT its arguments. The one
  source for the suggestion when a line is not recognised.
  Kept beside the dispatch so the two cannot drift far: `scripts/slash-routing-test.clj`
  asserts each of these routes to `::handled`, and that a near miss does not."
  ["help" "paste" "shutdown" "tools" "skills" "proc" "procedure" "jobs" "tasks"
   "chron" "mcp" "secret" "doctor" "reset" "soul" "provider" "model" "shell"
   "project" "clear" "fresh" "q" "quit" "exit"])

(defn- command-distance
  "Levenshtein distance between two strings — the suggestion metric. Written out
  rather than depended on: this is the only place grog needs it, and a typo
  correction is not worth a dependency."
  [a b]
  (let [al (count a) bl (count b)]
    (if (zero? bl) al
        (loop [i 1 prev (vec (range (inc bl)))]
          (if (> i al)
            (peek prev)
            (let [row (loop [j 1 r [(inc i)]]
                        (if (> j bl)
                          r
                          (recur (inc j)
                                 (conj r (min (inc (peek r))          ; deletion
                                              (inc (nth prev j))       ; insertion
                                              (+ (nth prev (dec j))    ; substitution
                                                 (if (= (.charAt a (dec i))
                                                        (.charAt b (dec j))) 0 1)))))))]
              (recur (inc i) row)))))))

(def ^:private command-aliases
  "Canonical name for a command that has an alias, so a typo of the LONG name is
  corrected to the SHORT one. `/procedure` still works; `/proc` is what the help
  prints, and the suggestion must point at what the help prints."
  {"procedure" "proc"})

(defn- suggest-command
  "The closest known command to `typed` (lower-case, no slash), or nil.
  Only a near miss is worth naming: one edit for a short name, two for a longer
  one. `/xy` is one edit from `/mcp` by that metric, so the budget is scaled by
  the candidate's length — a confidently wrong suggestion is worse than none."
  [typed]
  (->> known-slash-commands
       (map (fn [c] [c (command-distance typed c)]))
       (filter (fn [[c d]] (<= d (if (<= (count c) 4) 1 2))))
       (sort-by (fn [[c d]] [d (count c) c]))
       ffirst
       (#(get command-aliases % %))))

(defn- handle-unknown-command!
  "A line that LOOKS like a command but is not one: say so, and suggest.
  Returns `::handled` when it answered, nil when the line was not a bare command.

  WHY THIS EXISTS. `/proc` used to be an unrecognised word, and an unrecognised
  `/word` fell through to `:else ::llm`: the user paid a model turn to be told
  that a command they half-remembered did not exist. A typo must be cheap, so a
  bare `/word` that is NOT a command is answered HERE, out of the command list,
  and never reaches the model.

  NARROW ON PURPOSE, in two ways.
  (1) It must START the line. `what does /proc do?` and `run /proc now` are
      sentences ABOUT a command and must still reach the model — swallowing them
      answers a question nobody asked.
  (2) A line WITH arguments is only answered when the first word is a near miss of
      a real command (`/procedres list`). Otherwise it is prose: `/tmp is full`
      starts with a slash and is a message, not a typo."
  [line]
  (let [lct (str/trim (str line))]
    (when-let [[_ word more] (re-matches #"/([A-Za-z][A-Za-z0-9_-]*)(?:\s+(.*))?" lct)]
      (let [w (str/lower-case word)
            args? (not (str/blank? (str more)))
            s (suggest-command w)]
        (when (or s (not args?))
          (println (str "Not a command: /" w))
          (if s
            (println (str "  Did you mean /" s "?  (/help lists every command.)"))
            (println "  /help lists every command."))
          ::handled)))))

(defn route-slash-command!
  "Route a chat line that is a slash command (or quit/exit) to its handler,
  printing any output to `*out*` (the caller should bind it to the GUI pane).
  Returns one of:
    :grog.core/quit    — the app should exit
    :grog.core/clear   — caller should clear its history
    :grog.core/handled — a command handler consumed the line
    :grog.core/llm     — not a command; send it to the LLM

  THE HANDLER'S RETURN VALUE IS NOT THE ROUTING. Every handler is written
  `(when-let [match …] …)`, so it returns nil for a line that is not its own. The
  old dispatch was `(handle-jobs-command! line) ::handled`, which a `cond`
  evaluates as BOTH forms — so ::handled came back whether or not the handler
  matched, and the routing only worked by accident. When `handle-procedure-command!`
  was written to gate itself and be reached as a TEST, its nil made the `cond` fall
  through to `:else ::llm`: `/proc list` printed its output AND was then sent
  to the model as a message to answer.

  So each branch is `(and (handler line) ::handled)`. The handler runs for its
  effect, its truthiness IS the test, and the result is a constant. A handler can
  no longer fall through to the model.

  TRIM FIRST. The GUI sends what its input box holds, and Enter (or a pasted
  command) leaves a trailing newline — so the line arrives as `\"/clear\\n\"`. The
  exact-set match below missed it, the line fell through to ::llm, and the user
  watched a 1-step LLM turn answer the WORD `/clear` while the context they asked
  to drop stayed exactly where it was (seen 2026-10-27)."
  [line]
  (let [lct (str/trim (str line))               ; the line, TRIMMED — a pasted
        ;; `/proc list ` with leading or trailing spaces must still route, and
        ;; testing the untrimmed `line` in the regexes below is how it did not.
        lc (str/lower-case lct)]
    (cond
      (contains? #{"quit" "exit" "/quit" "/exit"} lc) ::quit
      (= "/shutdown" lc) (handle-shutdown-command! [])
      (= "/paste" lc)
      (do (binding [*out* *err*]
            (println "GUI: /paste isn't needed — Enter inserts a new line, then Ctrl+Enter sends "
                     "(or the other way round: Settings has a send-key checkbox)."))
          ::handled)
      (= "/help" lc) (do (println (help-text)) (println) ::handled)

      ;; THE TEST IS THE COMMAND NAME, AND THE RESULT IS A CONSTANT.
      ;;
      ;; Every handler is `(when-let [match …] …)`, so it returns nil for a line
      ;; that is not its own — its return value must never decide anything. The old
      ;; dispatch was `(handle-jobs-command! line) ::handled`, which a `cond`
      ;; evaluates as BOTH forms: ::handled came back whether or not the handler
      ;; matched, so the routing only worked by accident. When
      ;; `handle-procedure-command!` was written to gate itself and be reached as a
      ;; TEST, its nil made the `cond` fall through to `:else ::llm` — and the
      ;; user's `/proc list` was printed as command output AND sent to the
      ;; model to answer.
      ;;
      ;; So each branch is a PAIR: the regex is the test, and `(do (handle…)
      ;; ::handled)` is the result. `cond` needs an even number of forms, and
      ;; `(and (handle… line) ::handled)` — which this replaced — is ONE form, so
      ;; fifteen of them made the count odd and `cond` refused to compile.
      (re-find #"(?i)^/tools(?:\s|$)" lct)    (do (handle-tools-command! line)    ::handled)
      (re-find #"(?i)^/skills(?:\s|$)" lct)   (do (handle-skills-command! line)   ::handled)
      (re-find #"(?i)^/shell(?:\s|$)" lct)    (do (handle-shell-command! line)    ::handled)
      (re-find #"(?i)^/project(?:\s|$)" lct)  (do (handle-project-command! line)  ::handled)
      (re-find #"(?i)^/proc(?:edure)?(?:\s|$)" lct) (do (handle-procedure-command! line) ::handled)
      (re-find #"(?i)^/jobs(?:\s|$)" lct)     (do (handle-jobs-command! line)     ::handled)
      (re-find #"(?i)^/tasks(?:\s|$)" lct)    (do (handle-tasks-command! line)    ::handled)
      (re-find #"(?i)^/chron(?:\s|$)" lct)    (do (handle-chron-command! line)    ::handled)
      (re-find #"(?i)^/mcp(?:\s|$)" lct)      (do (handle-mcp-command! line)      ::handled)
      (re-find #"(?i)^/secret(?:\s|$)" lct)   (do (handle-secret-command! line)   ::handled)
      (re-find #"(?i)^/doctor(?:\s|$)" lct)   (do (handle-doctor-command! line)   ::handled)
      (re-find #"(?i)^/reset(?:\s|$)" lct)    (do (handle-reset-command! line)    ::handled)
      (re-find #"(?i)^/soul(?:\s|$)" lct)     (do (handle-soul-command! line)     ::handled)
      (re-find #"(?i)^/provider(?:\s|$)" lct) (do (handle-provider-command! line) ::handled)
      (re-find #"(?i)^/(?:model|m)(?:\s|$)" lct) (do (handle-model-command! line) ::handled)
      ;; `/q` — a LOOKUP: a query to the model in an EMPTY context with only the
      ;; read-only tools, never added to the session's history. The CLI answers
      ;; it here; the GUI's adapter runs it (see `grog.client.loop/q-turn!`).
      (re-find #"(?i)^/q(?:\s|$)" lct) (do (handle-query-command! line) ::handled)
      (contains? #{"/clear" "/fresh"} lc) ::clear

      ;; A BARE `/word` THAT IS NOT A COMMAND IS ANSWERED HERE, NOT BY A MODEL.
      ;; It sits LAST so it can never shadow a real command, and it only fires on
      ;; a whole-line single token (`/proc`, `/modle`) — a sentence mentioning a
      ;; command still reaches the model, because `what does /proc do?` is a
      ;; question and this is a typo.
      (handle-unknown-command! line) ::handled

      :else ::llm)))

(defn- brave-status-line []
  (if (brave/brave-search-configured?)
    "Brave web search: enabled (model may call `brave_web_search`)"
    (str "Brave web search: off — store token via /secret set " secrets/brave-search-api-account
         " <value>")))

(defn- llm-status-line []
  (let [name (config/provider-name)
        url (config/llm-url)
        model (config/llm-model)]
    (str name " — " (config/model-label {:url url :model model})
         " @ " url
         (if (config/llm-api-key)
           " (auth: api-key)"
           " (auth: no key)"))))

(defn- with-api-key-status-line []
  (if (config/with-api-key-configured?)
    (str "with_api_key: enabled — allowed secret names " (pr-str (vec (config/with-api-key-allowed-accounts)))
         (if-let [ps (seq (config/with-api-key-url-prefixes))]
           (str " · URL prefix allowlist " (pr-str (vec ps)))
           ""))
    "with_api_key: off — set :with-api-key {:allowed-secrets […]} in grog.edn (legacy :allowed-accounts; /secret keys only)"))

(defn- mcp-status-line []
  (mcp/startup-status-line))

(defn help-text []
  (str/join
   \newline
   ["Grog — simple chat via OpenAI-compatible /v1/chat/completions."
    ""
    "Config merges: resources/grog.edn → user grog.edn (~/.config/grog/grog.edn or $XDG_CONFIG_HOME, Windows C:\\Users\\<you>\\.config\\grog\\grog.edn; override with $GROG_CONFIG_HOME). There is no ./grog.edn fragment."
    "Required: :llm {:url \"…/v1\" :model \"…\"}"
    "Optional: :llm {:max-context-tokens N} — an OVERRIDE that may only LOWER the context budget; there is no default: the budget is derived per model from the endpoint's own window (asked at /models, /props, or learned from a refusal). A prompt that still does not fit is distilled and re-sent, never fatal."
    "          :llm {:max-tool-result-chars N} — cap individual tool result length; default 50000 (nil to disable); longer results are truncated with a note"
    "          :llm {:extra-payload {:transforms [\"middle-out\"]} — provider-specific fields merged into every request payload"
    "          :llm {:profiles {:local {:model \"qwen2.5-coder:7b-instruct\" :url \"http://localhost:11434/v1\"} …}} — named model presets; switch with /model <profile>"
    "Optional: paths resolve against the repo root — grog.home property, GROG_HOME env, or cwd; SOUL path resolves here"
    "          :edn-store {:root \"edn-store\"} — optional .edn tree (MCP admin config); root under repo root"
    "          :soul {:path \"SOUL.md\"} — persistent instructions → model `system` message every request"
    "          :skills {:roots [\"skills\"]} — each skill is <root>/<name>/skill.edn + SKILL.md; /skills in chat; list_skills, read_skill, save_skill, delete_skill (writes use first root only); :max-body-chars, :prompt-skill-lines"
    "API keys (Brave): OS keyring only — service \"grog\", accounts BRAVE_SEARCH_API; set via /secret in chat"
    "          :with-api-key {:allowed-secrets [\"BRAVE_SEARCH_API\" …]} — tool with_api_key (HTTP + keyring secret via secret_method; legacy :allowed-accounts); each name must exist in /secret; optional :allowed-url-prefixes, :max-response-chars, :allow-insecure-http"
    "Tools: read_office_document, read_pdf_document, ocr_pdf_document, analyze_pdf_line_drawings (Office/PDF/OCR/BoofCV); list_skills/read_skill/save_skill/delete_skill if :skills :roots set; brave_web_search if configured; with_api_key if :with-api-key :allowed-secrets (or :allowed-accounts) set; run_babashka (always enabled; Babashka bb on PATH); assoc_store/get/keys/delete/search kv-store (per active project); MCP admin tools (mcp_config_load, mcp_config_save, mcp_servers_set, mcp_reload) if :edn-store is set; MCP tools use cached tools/list (tools-cache.edn); a server process starts on first tools/call for that server."
    "          MCP: servers.edn + tools-cache.edn under grog-memory/grog-mcp/ (or Projects/<project>/…) — /mcp or mcp_* tools; mcp_reload (or set/servers_set) re-probes servers and refreshes the cache without leaving subprocesses running."
    "          :chron {:enabled true :tasks [{:id \"…\" :every-minutes 30 :instruction \"…\"}]} — periodic LLM+tools while chat runs (stderr banner); optional :interval-seconds"
    "          :jobs {:max-thread-turns 40} — project dialog turns injected for /jobs and chron (default 40)"
    "          :cli {:chat-history-turns N} — 0 = no memory; omit = unlimited"
    "              {:chat-show-thinking true|false} — reasoning/thinking traces"
    "              {:chat-stream-live-thinking false} — buffer thinking; omit/true streams it live"
    "              {:chat-stream-live-content false} — always buffer the answer until the round ends"
    "              {:chat-stream-live-markdown true} — with :format-markdown true, emit blocks as they close; tables still wait for a blank line"
    "              {:format-markdown false} — plain cyan text; omit/true ANSI Markdown (buffered unless :chat-stream-live-markdown is enabled)"
    "              {:chat-tool-loop-limit N} — optional positive cap on tool round-trips; omit for no limit"
    ""
    "Thinking: dark green; assistant reply: cyan. With :format-markdown true, the answer is buffered and ANSI-rendered once by default. Set :chat-stream-live-markdown true to render paragraphs and fenced code blocks as they close; GFM tables still buffer until a blank line. With :format-markdown false and :chat-stream-live-content true, answer tokens stream in cyan."
    "Markdown in <text/markdown>…</text/markdown> or <text/markdown>…<text/markdown/> is parsed (legacy <text-markdown> still works); GFM pipe tables draw as box tables."
    "<image-png>repo-root-relative/path.png</image-png> or <image-png>…<image-png/> (case-insensitive) opens that PNG in an image window; path is absolute or repo-root relative (requires a display / non-headless JVM)."
    "Chat: prompt chat> or <project> >. Before each line, stderr reports context size (JSON kB + rough token est.). When :chat-show-thinking is true, each round opens with a thinking banner `── thinking k/n ──` if :chat-tool-loop-limit is set, else `── thinking k ──`."
    "Models must support tool calling for these tools (many recent instruct models)."
    ""
    "Usage:"
    "  clojure -M:chat                  Interactive chat (same JVM opts as :run)"
    "  clojure -M:run chat              same as -M:chat"
    "  clojure -M:run \"your message\"    One-shot reply, then exit"
    "  clojure -M:run help"
    ""
    "In chat:"
    "  /help /clear /fresh  — help; clear session history"
    "  (a bare /word that is not a command is answered here, with a suggestion — a typo costs no model turn)"
    "  /paste               — enter multi-line input mode (blank line submits; Ctrl-D cancels)"
    "  /tools — list tool names plus a one-line role from each tool’s description (reflects current grog.edn)"
    "  /skills — list skills when :skills :roots is set; /skills <id> — print SKILL.md (same as read_skill)"
    "  /project — list project dirs (active = *); /project <name> — switch; /project new <name> — create+switch; /project rm <name> — delete"
    "  /proc — list this project's procedures; /proc check <id> — validate, run NOTHING; /proc run <id> [k=v …] — run with NO model, asking before each :mutating step (alias: /procedure)"
    "  /jobs — add|list|next|status (needs :edn-store + active project); queue in memory namespace grog-jobs under the project"
    "  /chron — show chron scheduler status"
    "  /shell [command] — run one line via sh -lc under repo root cwd, or /shell alone for interactive subshell (exit to return)"
    "  /secret — list known secret keys and set/unset status (values never printed); /secret set <KEY> <value> (or /secret <KEY> <value>) stores in the OS keyring (values are NEVER written to a file); /secret rm <KEY> removes; /secret backend | status"
    "  /doctor — probe external dependencies (bash/java/bb/eca/soffice/tesseract/pdftoppm/rg/jq/node) with paths+versions, and audit config solvency with provenance (which file each effective key came from); broken EDN is reported by file"
    "  /reset — FACTORY RESET (airbag): /reset prints a plan and changes nothing; /reset --yes moves the config home + the getting-started project into a timestamped backup, removes the saved sessions, and deletes the credentials grog created (from the secret ledger). Your other projects are untouched. Restart after."
    "  /mcp — MCP in edn-store (/mcp help); add|remove|update|list|set|show|load|save|reload"
    "  /soul show|path|add <text>|reload — SOUL.md (reload re-reads grog.edn + SOUL path + MCP store file for active project); `## Startup snark` lines (optional) join a random pool for the final banner line each launch"
    "  /model — the current model + the numbered recents list  (alias: /m)"
    "  /model <n> — switch to entry <n> of that list (1 = the current model)"
    "  /model reset — clear the session model override"
    "  /model <name> — switch to a model name for this session (e.g. qwen2.5-coder:7b-instruct)"
    "  /model <profile> — switch to a named profile from :llm :profiles (can override :url, :model, etc.)"
    "           every pick is remembered in :llm :recents (LRU, :llm :recents-max, default 10)"
    "  /provider — list known providers, marking the current transport"
    "  /provider <id> — set the transport to that provider (strata, vllm, ollama, openrouter, …)"
    "  /provider <id> <port> — set it AND repoint it at <port> (a second local server, e.g. a Strata launch on 8081)"
    "  /provider url <base> — set an explicit base URL (e.g. http://localhost:8081/v1)"
    "  @path — inline a file (whitespace-separated tokens; echoed when read)"
    "  quit | exit | /quit"
    ""
    "Lines are sent as user messages; prior turns are included per :chat-history-turns."]))

(defn- chat-history-hint [cap]
  (cond
    (nil? cap) "history: all prior turns (/clear to reset)"
    (and (number? cap) (zero? (long cap))) "history: off (current line only)"
    (number? cap) (str "history: up to " (long cap) " prior user/assistant pair(s)")
    :else "history: invalid :cli :chat-history-turns"))

(defn- shell-cwd-file
  "The shell's working directory: the active project root (project-centric), or
  the repo root as a fallback when no project is active/dir."
  ^java.io.File []
  (.getCanonicalFile
   (or (projects/project-root-for-active)
       (io/file (config/repo-root)))))

(defn- run-shell-one-liner! [^String cmd]
  (try
    (let [{:keys [exit out err]} (sh/sh "sh" "-lc" cmd :dir (shell-cwd-file))]
      (when (some-> out not-empty) (print out) (flush))
      (when (some-> err not-empty)
        (binding [*out* *err*] (print err) (flush)))
      (when (not= 0 exit)
        (binding [*out* *err*] (println "Exit code:" exit))))
    (catch Exception e
      (binding [*out* *err*] (println "grog:/shell error:" (.getMessage e))))))

(defn- run-interactive-shell! []
  (try
    (let [sh-bin (config/shell-command)
          pb (doto (ProcessBuilder. [sh-bin])
               (.directory (shell-cwd-file))
               (.inheritIO))]
      (.waitFor (.start pb)))
    (catch Exception e
      (binding [*out* *err*] (println "grog:/shell error:" (.getMessage e))))))

(defn- handle-shell-command! [line]
  (when-let [[_ rest] (re-matches #"(?i)^/shell(?:\s+(.*))?$" (str/trim line))]
    (let [tail (str/trim (or rest ""))]
      (if (str/blank? tail)
        (run-interactive-shell!)
        (run-shell-one-liner! tail)))
    true))

(defn- handle-jobs-command! [line]
  (when-let [[_ rest] (re-matches #"(?i)^/jobs(?:\s+(.*))?$" (str/trim line))]
    (let [r (str/trim (or rest ""))]
      (cond
        (str/blank? r)
        (do (println "/jobs add <goal…>  — enqueue (requires active project + :edn-store)")
            (println "/jobs list   — queue items for current project")
            (println "/jobs next   — run next pending job (LLM + tools)")
            (println "/jobs status — counts"))
        (re-matches #"(?i)^add$" r)
        (println "Usage: /jobs add <goal>")
        (re-matches #"(?i)^add\s+.+" r)
        (let [goal (str/trim (subs r 3))]
          (if-let [p (config/active-project-name)]
            (let [out (jobs/add-job! p goal)]
              (println (if (:ok out) (str "Job enqueued " (:id out)) (str "Error: " (:error out)))))
            (println "Set a project first: /project <name>")))
        (re-matches #"(?i)^list$" r)
        (if-let [p (config/active-project-name)]
          (doseq [i (jobs/list-items p)]
            (println (str (or (:status i) :pending)) (:id i) "-" (str/trim (str (:goal i)))))
          (println "No active project."))
        (re-matches #"(?i)^status$" r)
        (if-let [p (config/active-project-name)]
          (let [xs (jobs/list-items p)
                pend (count (filter #(= :pending (or (:status %) :pending)) xs))]
            (println "Project" (pr-str p) "-" (count xs) "job(s)," pend "pending"))
          (println "No active project."))
        (re-matches #"(?i)^next$" r)
        (if-let [p (config/active-project-name)]
          (let [out (jobs/run-next-job! p)]
            (if (:ok out)
              (println "Job finished" (:job-id out))
              (println "Job run:" (:error out))))
          (println "No active project."))
        :else
        (println "Unknown /jobs — try /jobs with no args for help")))
    true))

(defn- handle-tasks-command! [line]
  (when-let [[_ more] (re-matches #"(?i)^/tasks(?:\s+(.*))?$" (str/trim line))]
    (let [tail (str/trim (or more ""))
          p (config/active-project-name)
          parse (fn [s] (str/lower-case (first (str/split (str/trim (or s "")) #"\s+" 2))))]
      (if (str/blank? p)
        (println "No active project. Set one first: /project <name>")
        (let [cmd (parse tail)]
          (cond
            (str/blank? tail)
            (do
              (println "Usage: /tasks [due] | add <title> [|due …] [|every …] | done <id> | rm <id>")
              (println "  add <title>      todo (default)")
              (println "  add <title> |every <Nh>    recurring check every N hours")
              (println "  add <title> |due +Nh |due +Nm |due HH:mm |due @epochms")
              (println "  Tasks are always user-instigated — nothing runs automatically.")
              (println)
              (if (seq (tasks/open-tasks p))
                (do (println "Open tasks:")
                    (doseq [t (tasks/upcoming-tasks p)]
                      (let [k (if (= :recurring (:kind t)) "rec" "todo")
                            due-flag (when (and (:due t)
                                                (<= (long (:due t)) (System/currentTimeMillis)))
                                       " [DUE]")]
                        (println (str "  [" k "]" due-flag " " (:id t) " — " (:title t))))))
                (println "No open tasks for this project.")))

            (= cmd "due")
            (let [due (tasks/due-tasks p)]
              (if (seq due)
                (do (println "Due/overdue tasks:")
                    (doseq [t due]
                      (println "  " (:id t) "—" (:title t)))
                    (println "Mark done: /tasks done <id>. Ask me 'what needs doing?' for reminders."))
                (println "No tasks are currently due.")))

            (= cmd "add")
            (let [body (str/trim (subs tail 4))
                  segs (str/split body #"(?i)\s*\|\s*")
                  title (str/trim (first segs))
                  opts (mapv #(let [sp (str/split (str/trim (or % "")) #"\s+" 2)
                                    k (str/lower-case (or (first sp) ""))
                                    v (str/join " " (rest sp))]
                                [k v])
                             (rest segs))
                  due-str (some (fn [[k v]] (when (= k "due") v)) opts)
                  every-str (some (fn [[k v]] (when (= k "every") v)) opts)
                  kind (if every-str :recurring :todo)
                  interval (when-let [es every-str]
                             (when-let [[_ h] (re-matches #"(?i)^(\d+)h$" (str/trim es))]
                               (* 3600 (Long/parseLong h))))
                  due (cond
                        (and due-str (re-matches #"(?i)^\+(\d+)h$" (str/trim due-str)))
                        (+ (System/currentTimeMillis)
                           (* 3600000 (Long/parseLong (second (re-matches #"(?i)^\+(\d+)h$" (str/trim due-str))))))

                        (and due-str (re-matches #"(?i)^\+(\d+)m$" (str/trim due-str)))
                        (+ (System/currentTimeMillis)
                           (* 60000 (Long/parseLong (second (re-matches #"(?i)^\+(\d+)m$" (str/trim due-str))))))

                        (and due-str (re-matches #"(?i)^@(\d+)$" (str/trim due-str)))
                        (Long/parseLong (second (re-matches #"(?i)^@(\d+)$" (str/trim due-str))))

                        (and due-str (re-matches #"(?i)^(\d{1,2}):(\d{2})$" (str/trim due-str)))
                        (let [[_ h m] (re-matches #"(?i)^(\d{1,2}):(\d{2})$" (str/trim due-str))
                              target (+ (* 3600000 (Long/parseLong h)) (* 60000 (Long/parseLong m)))
                              now-ms (mod (System/currentTimeMillis) 86400000)]
                          (+ (System/currentTimeMillis)
                             (if (>= target now-ms) (- target now-ms) (+ 86400000 (- target now-ms)))))

                        :else nil)]
              (if (str/blank? title)
                (println "Usage: /tasks add <title> [|due …] [|every …]")
                (let [out (tasks/add-task! p title :kind kind :due due :interval interval)]
                  (if (:ok out)
                    (let [bits (cond-> [(name kind)]
                                 due (conj "due")
                                 every-str (conj (str "every " interval "s")))]
                      (println "Task added" (:id out) "-" (str/join ", " bits)))
                    (println "Error:" (:error out))))))

            (= cmd "done")
            (let [id (str/trim (subs tail 5))]
              (if (str/blank? id)
                (println "Usage: /tasks done <id>")
                (do (tasks/mark-done! p id)
                    (println "Task marked done:" id))))

            (= cmd "rm")
            (let [id (str/trim (subs tail 3))]
              (if (str/blank? id)
                (println "Usage: /tasks rm <id>")
                (println (if (:removed (tasks/delete-task! p id))
                           (str "Removed task " id)
                           (str "No task " id)))))

            :else
            (println "Unknown /tasks — try /tasks with no args")))))
    true))

(defn- handle-chron-command! [line]
  ;; `list|add|rm|off|on` — the human half of the chron surface. The AGENT half is
  ;; the `chron` tool; both write the same per-project store, so a task a session
  ;; schedules is visible here and vice versa.
  (when-let [[_ rest] (re-matches #"(?i)^/chron(?:\s+(.*))?$" (str/trim line))]
    (let [r (str/trim (or rest ""))]
      (cond
        (str/blank? r)
        (do (println (chron/status-line))
            (let [p (config/active-project-name)]
              (println (str "Tasks for " (or p "<no active project>") ":"))
              (doseq [t (chron/tasks-for-project p)]
                (println " " (pr-str (:id t)) "every"
                         (str (or (:interval-seconds t)
                                  (* 60 (or (:every-minutes t) 0))) "s")
                         (when-let [lr (chron/last-run (:id t))]
                           (str " last-run " lr)))))
            (println "/chron add <id> <every-minutes> <instruction…> — schedule for THIS project")
            (println "/chron rm <id> | /chron off <id> — stop one")
            (println "/chron all — every task, every project"))

        (re-matches #"(?i)^all$" r)
        (doseq [t (chron/all-tasks)]
          (println " " (:project t) (pr-str (:id t)) (str (:instruction t))))

        ;; /chron add <id> <minutes> <instruction...>
        (re-find #"(?i)^add\s+" r)
        (if-let [p (config/active-project-name)]
          (when-let [[_ id mins instr]
                     (re-matches #"(?i)^add\s+(\S+)\s+(\d+)\s+(.+)$" r)]
            (chron/add-task! {:id id
                              :project p
                              :every-minutes (Long/parseLong mins)
                              :instruction (str/trim instr)})
            (println (str "Scheduled " id " for project " p))
            ;; A new task is in the store but the RUNNING scheduler only sees what
            ;; it read at start!; say so rather than implying it fires now.
            (println "(restart chat, or it takes effect on next start)"))
          (println "Set a project first: /project <name>"))

        (re-find #"(?i)^(rm|off)\s+" r)
        (when-let [[_ id] (re-matches #"(?i)^(?:rm|off)\s+(\S+)$" r)]
          (if (chron/remove-task! id)
            (println (str "Removed " id))
            (println (str "No stored task " id " (config tasks come from grog.edn)"))))

        :else
        (println "Usage: /chron | /chron all | /chron add <id> <minutes> <text> | /chron rm <id>")))))

(defn- mcp-print-mutation-summary! []
  (println "MCP updated —"
           (count (mcp/declared-servers-raw)) "server(s);"
           (count (mcp/tool-specs-from-cache)) "cached tool(s)."
           "/mcp save writes servers.edn."))

(defn- handle-mcp-command! [line]
  ;; Bind capture as `more`, not `rest` — `rest` would shadow `clojure.core/rest` and break `(rest parts)` below.
  (when-let [[_ more] (re-matches #"(?i)^/mcp(?:\s+(.*))?$" (str/trim line))]
    (let [tail (str/trim (or more ""))
          tl (str/lower-case tail)]
      (try
        (cond
          (str/blank? tail)
          (do (println "/mcp help | list | status | add | remove | update | set | show | load | save | reload")
              (when (edn-store/configured?)
                (println "Persisted:" (mcp-store/store-path-hint) "+" (mcp-store/tools-cache-path-hint)))
              (println (mcp/startup-status-line)))
          (= tl "help")
          (do (println "/mcp list | status | add <id> -- <argv…> | remove <id>")
              (println "/mcp update <id> command -- <argv…> | cwd <path|-|clear|none> | env KEY=val | env -KEY | enabled true|false")
              (println "/mcp set <edn>   (replace whole {:servers […]} — power users)")
              (println "/mcp show [memory|disk] | load | save | reload")
              (when (edn-store/configured?)
                (println "Store:" (mcp-store/store-path-hint))))
          (= tl "status")
          (println (mcp/startup-status-line))
          (= tl "list")
          (let [xs (mcp/declared-servers-raw)]
            (if (empty? xs)
              (println "No MCP servers declared.")
              (doseq [m xs]
                (let [cmd (:command m)
                      c0 (str/join " " (take 6 cmd))
                      c1 (if (> (count cmd) 6) " …" "")]
                  (println (str (:id m)
                                (cond (false? (:enabled m)) " [disabled]"
                                      (:cwd m) (str "  cwd=" (pr-str (:cwd m)))
                                      :else "")
                                "  "
                                c0 c1))))))
          :else
          (or
           (when-let [[_ id rest] (re-matches #"(?i)^add\s+(\S+)\s+--\s*(.*)$" tail)]
             (mcp/add-declared-server-with-command! id (mcp/parse-shell-ish-argv rest))
             (mcp-print-mutation-summary!)
             true)
           (when-let [[_ id] (re-matches #"(?i)^remove\s+(\S+)$" tail)]
             (mcp/remove-declared-server-by-id! id)
             (mcp-print-mutation-summary!)
             true)
           (when-let [[_ id rest] (re-matches #"(?i)^update\s+(\S+)\s+command\s+--\s*(.*)$" tail)]
             (mcp/replace-declared-server-command-by-id! id (mcp/parse-shell-ish-argv rest))
             (mcp-print-mutation-summary!)
             true)
           (when-let [[_ id path] (re-matches #"(?i)^update\s+(\S+)\s+cwd\s+(.*)$" tail)]
             (mcp/set-declared-server-cwd-by-id! id path)
             (mcp-print-mutation-summary!)
             true)
           (when-let [[_ id ev] (re-matches #"(?i)^update\s+(\S+)\s+env\s+(\S+)$" tail)]
             (if (str/starts-with? ev "-")
               (mcp/set-declared-server-env-by-id! id (subs ev 1) nil)
               (let [pair (str/split ev #"=" 2)]
                 (when (< (count pair) 2)
                   (throw (ex-info "env expects KEY=value or -KEY to unset" {:token ev})))
                 (mcp/set-declared-server-env-by-id! id (first pair) (second pair))))
             (mcp-print-mutation-summary!)
             true)
           (when-let [[_ id en] (re-matches #"(?i)^update\s+(\S+)\s+enabled\s+(true|false)$" tail)]
             (mcp/set-declared-server-enabled-by-id! id (= "true" (str/lower-case en)))
             (mcp-print-mutation-summary!)
             true)
           (when (str/starts-with? tl "set ")
             (let [s (str/trim (subs tail (count "set ")))]
               (mcp/set-declared-servers-from-edn-string! s)
               (mcp-print-mutation-summary!))
             true)
           (let [parts (str/split tail #"\s+")
                 c (str/lower-case (first parts))
                 arg (str/trim (str/join " " (rest parts)))]
             (case c
              "show" (case (str/lower-case arg)
                       "" (do (println "— in-memory —")
                              (prn (mcp/declared-servers-raw))
                              (if (edn-store/configured?)
                                (do (println "— disk —")
                                    (prn (mcp-store/read-servers-map)))
                                (println "— disk: :edn-store not set —")))
                       "memory" (do (println "— in-memory —")
                                    (prn (mcp/declared-servers-raw)))
                       "disk" (if (edn-store/configured?)
                                (do (println "— disk —")
                                    (prn (mcp-store/read-servers-map)))
                                (println ":edn-store not configured."))
                       (println "/mcp show | show memory | show disk"))
              "load" (if (edn-store/configured?)
                       (do (mcp/try-load-declared-config!)
                           (println "Loaded from store. Declared entries:"
                                    (count (mcp/declared-servers-raw))))
                       (println ":edn-store not configured — cannot load."))
              "save" (if (edn-store/configured?)
                       (do (mcp/save-declared-config-to-store!)
                           (println "Saved" (mcp-store/store-path-hint)))
                       (println ":edn-store not configured — cannot save."))
              "reload" (if-not (mcp/has-declared-servers?)
                         (println "No valid servers — /mcp add …, /mcp load, or /mcp set …")
                         (println (pr-str (mcp/reload-running-servers!))))
              (println "Unknown /mcp — try /mcp help.")))))
        (catch Exception e
          (println "grog:/mcp error:" (.getMessage e)))))
    true))

(defn- handle-project-command! [line]
  (when-let [[_ r] (re-matches #"(?i)^/project(?:\s+(.*))?$" (str/trim line))]
    (let [tail (str/trim (or r ""))]
      (cond
        ;; no arg -> list projects (always-in-a-project; no "leave" mode)
        (str/blank? tail)
        (let [names (projects/list-project-names)]
          (if (seq names)
            (do (println "Projects (under" (.getPath (projects/projects-home)) "), active ="
                         (pr-str (projects/project-name)) ":")
                (doseq [n names] (println " " n (when (= n (projects/project-name)) "(active)")))
                (println "Use /project <name> to switch; /project new <name> to create; /project rm <name> to delete."))
            (println "No projects yet (nothing under" (.getPath (projects/projects-home))
                     "). /project new <name> to start one.")))

        ;; /project rm <name> -> delete. The SAME operation the GUI's project
        ;; picker calls (`delete-project` over the wire), so the refusals are the
        ;; same ones — the active project and the getting-started project — and
        ;; both say why rather than just failing.
        (re-matches #"(?i)^rm\s+\S.*$" tail)
        (let [[_ nm] (re-matches #"(?i)^rm\s+(\S+).*$" tail)
              res (projects/delete-project! nm)]
          (if (:deleted res)
            (println "Deleted project:" (pr-str nm))
            (println "Delete failed:" (:error res))))

        ;; /project new <name> -> create + switch
        (re-matches #"(?i)^new\s+\S.*$" tail)
        (let [[_ nm] (re-matches #"(?i)^new\s+(\S+).*$" tail)]
          (projects/create-project! nm)
          (projects/set-project! nm)
          (mcp/try-load-declared-config!)
          (println "Created and switched to project:" (pr-str nm)))

        ;; /project <name> -> switch (persists last-used)
        :else
        (do (projects/set-project! tail)
            (mcp/try-load-declared-config!)
            (println "Project:" (pr-str tail)))))
        true))

(defn- parse-secret-key-value [tail]
  (when-not (str/blank? tail)
    (when-let [[_ k v] (re-matches #"(\S+)\s+([\s\S]+)" tail)]
      (let [k (str/trim k)
            v (str/trim v)]
        (when-not (or (str/blank? k) (str/blank? v))
          [k v])))))

(defn- handle-secret-command! [line]
  (when-let [[_ rest] (re-matches #"(?i)^/secret(?:\s+(.*))?$" (str/trim line))]
    (let [tail (str/trim (or rest ""))]
      (cond
        (str/blank? tail)
        (secrets/print-known-secrets-summary!)

        ;; /secret backend — which backend is active
        (re-matches #"(?i)^(backend|status)$" tail)
        (let [b (secrets/backend-status)]
          (println (str "Backend: OS keyring"
                        (when-let [r (:reason b)] (str " — " r)))))

        ;; /secret rm <KEY> | del <KEY> | delete <KEY>
        (re-matches #"(?i)^(rm|del|delete|unset)\s+\S+$" tail)
        (let [[_ _ k] (re-matches #"(?i)^(rm|del|delete|unset)\s+(\S+)$" tail)
              k (str/trim k)]
          (try
            (let [res (secrets/delete-secret! k)
                  keyring-msg (case (:keyring res)
                                :deleted "from OS keyring"
                                :absent "(was not in keyring)"
                                "(keyring unavailable)")]
              (println (str/join " " ["Removed" (pr-str k) keyring-msg])))
            (catch Exception e
              (println "grog:/secret error:" (.getMessage e)))))

        ;; /secret set <KEY> <value> — explicit set
        (re-matches #"(?i)^set\s+.+$" tail)
        (let [[_ k v] (re-matches #"(?i)^set\s+(\S+)\s+([\s\S]+)$" (str/trim tail))]
          (if (and k (not (str/blank? k)) v (not (str/blank? (str/trim v))))
            (try
              (let [_res (secrets/set-secret! (str/trim k) (str/trim v))]
                (println "Stored" (pr-str (str/trim k))
                         "in the OS keyring (service \"grog\").")
                (when (= "LLM_API_KEY" (str/trim k))
                  (println "LLM_API_KEY is set — it is used automatically by :llm requests.")))
              (catch Exception e
                (println "grog:/secret error:" (.getMessage e))))
            (println "grog:/secret: need /secret set <KEY> <value> (value may contain spaces).")))

        ;; legacy: /secret <KEY> <value>
        :else
        (if-let [[k v] (parse-secret-key-value tail)]
          (try
            (let [_res (secrets/set-secret! k v)]
              (println "Stored" (pr-str k)
                       "in the OS keyring (service \"grog\").")
              (when (= secrets/llm-api-account k)
                (println "LLM_API_KEY is set — it is used automatically by :llm requests.")))
            (catch Exception e
              (println "grog:/secret error:" (.getMessage e))))
          (println "grog:/secret: try /secret (list), /secret set <KEY> <value>, /secret rm <KEY>, /secret backend."))))
    true))

(defn- handle-doctor-command! [line]
  (when (re-matches #"(?i)^/doctor(?:\s+(.*))?$" (str/trim line))
    (try
      ;; loaded lazily: doctor probes external binaries, no need to pay for it
      ;; unless asked. `--json` prints the machine-readable report.
      ((requiring-resolve 'grog.doctor/print-human!))
      (catch Throwable e
        (println "grog:/doctor error:" (or (.getMessage e) (str (class e))))))
    true))

(defn- handle-reset-command! [line]
  (when-let [[_ args] (re-matches #"(?i)^/reset(?:\s+(.*))?$" (str/trim line))]
    (try
      ;; loaded lazily: this is destructive, so keep it off the hot path until
      ;; it is actually asked for. Dry-run by default; `--yes` performs it.
      ((requiring-resolve 'grog.reset/run-command!) args)
      (catch Throwable e
        (println "grog:/reset error:" (or (.getMessage e) (str (class e))))))
    true))

(defn- handle-soul-command! [line]
  (when (str/starts-with? line "/soul")
    (let [rest (str/trim (subs line (count "/soul")))]
      (cond
        (str/blank? rest)
        (do (println "SOUL: /soul show | path | add <markdown> | reload")
            (println "     Optional `## Startup snark` in SOUL.md — add lines or bullets; one snark picked at random each chat launch (plus built-ins)."))
        (= "reload" rest)
        (try (mcp/reap-idle-servers!)
             (mcp/stop-all!)
             (config/reload!)
             (mcp/try-load-declared-config!)
             (println "Config reloaded.")
             (println (soul/startup-status-line))
             (println (skills/startup-status-line))
             (println (config/active-project-status-line))
             (println (mcp/startup-status-line))
             (catch Exception e (println "Error:" (.getMessage e))))
        (= "show" rest)
        (try (println (or (not-empty (soul/read-text)) "(empty or missing)"))
             (catch Exception e (println "Error:" (.getMessage e))))
        (= "path" rest)
        (try (println (soul/resolved-path))
             (catch Exception e (println "Error:" (.getMessage e))))
        (str/starts-with? rest "add ")
        (let [chunk (str/trim (subs rest (count "add ")))]
          (if (str/blank? chunk)
            (println "SOUL: /soul add <text> — text was empty")
            (try (soul/append-text! chunk)
                 (println "Appended to" (soul/resolved-path))
                 (println (soul/startup-status-line))
                 (catch Exception e (println "Error:" (.getMessage e))))))
        :else
        (println "SOUL: unknown; try show | path | add … | reload")))
    true))

(defn- print-model-list!
  "Print the model list: the current model, the numbered recents and the named
  models as TABLES (GFM Markdown through `md-render`), not a raw spew.

  The rows and the numbers come from `config/model-table-md` — the same builder
  a GUI session publishes as its `:model-list` segment — so the console and the
  Models dialog cannot drift on what a row says."
  []
  (print (md-render/render-to-ansi (config/model-table-md {:url (try (config/llm-url) (catch Throwable _ nil))
                                                          :model (try (config/llm-model) (catch Throwable _ nil))})))
  (flush))

(defn- print-provider-list!
  "Print the shipped provider catalogue, marking the current transport, with a
  reminder of the port syntax for local servers."
  []
  (let [cur-url (try (config/llm-url) (catch Throwable _ nil))
        cur-prov (try (models/provider-for-endpoint cur-url) (catch Throwable _ nil))]
    (println "Providers (pick one with `/provider <id>`; add a port for a local server):")
    (doseq [{:keys [id label kind url]} (providers/entries)]
      (println (format "  %-12s %-18s %-6s %s%s"
                       id label (name kind) url
                       (if (= id cur-prov) "   <= current" ""))))
    (when (and cur-url (providers/loopback-url? cur-url))
      (println (str "  current port: " (or (providers/port-of-url cur-url) "(none)")
                    " — e.g. `/provider strata 8081` to switch launches")))
    (println "  …local servers can be repointed: /provider strata 8081")))

(defn- handle-provider-command!
  "The `/provider` command — show the catalogue, or set the transport (and,
  for a local server, the PORT).

    /provider                show the catalogue, marking the current one
    /provider <id>           set the transport to that catalogue entry
    /provider <id> <port>    set it AND repoint it at <port> (a second Strata
                             launch, a vLLM on a non-default port, …)
    /provider url <base>     set an explicit base URL

  A pick writes `:llm :url` (and the provider id) through the SAME
  `models/set-provider!` the GUI uses, so the console and the dialog cannot
  drift. Local servers serve ONE model each and it is launch-specific, so the
  model is asked from the endpoint (never a placeholder) — a transport change
  with nothing to name DROPS the old id rather than pair it with the new port."
  [line]
  (when-let [[_ rest] (re-matches #"(?i)^/provider(?:\s+(.*))?$" (str/trim line))]
    (let [tail (str/trim (or rest ""))
          toks (when-not (str/blank? tail) (str/split tail #"\s+"))]
      (cond
        (str/blank? tail)
        (print-provider-list!)

        ;; explicit url
        (and (= "url" (str/lower-case (first toks))) (second toks))
        (let [info (models/set-provider! {:url (second toks)})]
          (println (str "Transport -> " (get-in info [:url])
                        "  (" (or (get-in info [:provider]) "?") ")"))
          (when (get-in info [:model])
            (println "  live model:" (get-in info [:model]))))

        :else
        (let [id (first toks)
              port (second toks)
              entry (providers/by-id id)]
          (if (nil? entry)
            (do (println (str "No provider '" id "' in the catalogue. Run /provider to list them."))
                (println "  (…or `/provider url <base>` for an explicit endpoint.)"))
            (let [info (models/set-provider! (cond-> {:id id}
                                               port (assoc :port port)))]
              (println (str "Transport -> " (get-in info [:url])
                            "  (" (or (get-in info [:provider]) "?") ")"))
              (if (get-in info [:model])
                (println "  live model:" (get-in info [:model]))
                (println "  model: (none — the server named no id; pick one from"
                         "the catalogue, or start the launch)")))))))
    true))

(defn- handle-model-command!
  "The `/model` command — show the current model, or switch to one.

    `/m` is an accepted abbreviation for `/model` (every form below works with
    either spelling: `/m`, `/m 2`, `/m workstation`, `/m new strata`, `/m rm x`).

    /model                 current model + the numbered recents + the named list
    /model <n>             switch to entry <n> of that list
    /model <name>          switch to a NAMED model (`:llm :choices`, or the legacy
                           `:llm :profiles`) — its url AND model, together
    /model <id>            a raw model id on the configured transport
    /model new <endpoint> [name]
                           create a named model from a BAKED-IN endpoint
                           (strata, ollama, openrouter, …) — the template fills
                           the URL, grog reads the model id off the running
                           server, and the name defaults to the endpoint
    /model rm <name>       delete a named model
    /model reset           drop any session override (there is none under the loop
                           adapter; kept because older sessions and scripts use it)

  Switching records the pick in recents (LRU), so the thing you just used is
  next to you. This handles the CLI and the `:model-command!` session hook; the
  GUI's `/model` goes through the session (see `grog.chat/handle-turn!`)."
  [line]
  (when-let [[_ rest] (re-matches #"(?i)^/(?:model|m)(?:\s+(.*))?$" (str/trim line))]
    (let [tail (str/trim (or rest ""))
          toks (when-not (str/blank? tail) (str/split tail #"\s+"))
          head (some-> (first toks) str str/lower-case)]
      (cond
        (= "reset" (str/lower-case tail))
        ;; A session override is REAL and thread-scoped now (2026-11-10), so
        ;; clearing it is meaningful and stays inside this session.
        (if (thread-bound? #'config/*llm-override*)
          (do (config/clear-llm-override!)
              (println "Cleared this session's model override; now using"
                       (config/llm-model) "@" (config/llm-url)))
          (println (str "No session binding in force — nothing to clear. Bind "
                        "grog.config/*llm-override* around this session's work to "
                        "get a per-session model here.")))

        ;; create a named model from a baked-in endpoint — the same template the
        ;; dialog offers, so the console cannot drift from the GUI
        (and (= "new" head) (second toks))
        (let [template (second toks)
              name (nth toks 2 nil)]
          (try
            (let [{:keys [choice]} (models/seed-choice! template name)]
              (println (str "Added model choice " (:name choice)
                            "  " (config/model-label choice)))
              (println (str "  pick it with /model " (:name choice)
                            (when (nil? (:model choice))
                              "  (no model id yet — the endpoint named nothing; start the server and pick one)"))))
            (catch Throwable e
              (println (.getMessage e)))))

        (= "rm" head)
        (if-let [name (second toks)]
          (try
            (models/remove-choice! name)
            (println (str "Removed model choice " (models/choice-name name)))
            (catch Throwable e (println (.getMessage e))))
          (println "usage: /model rm <name>"))

        :else
        (let [c (config/resolve-model-choice tail)]
          (case (:kind c)
            :list (print-model-list!)

            :unknown
            (println "No model numbered" (:n c) "— the list has" (:max c)
                     "entries. Run /model with no argument to see them.")

            :incomplete
            (println (:msg c))

            :choice
            ;; THE OVERRIDE IS BOUND, NOT SET. `*llm-override*` is thread-scoped
            ;; (see `grog.config`), so a `/model` in this console reaches this
            ;; console's turns and no other session's — which is what "session
            ;; override" was always supposed to mean. Setting a process-wide atom
            ;; here is what let one session's switch change another's model.
            ;;
            ;; A caller with no binding in force (a script calling this directly)
            ;; gets the same per-session behaviour by binding around its own work;
            ;; `set-llm-override!` says so instead of writing a global.
            (if (thread-bound? #'config/*llm-override*)
              (do (config/set-llm-override! (cond-> {:model (:model c)}
                                              (:url c) (assoc :url (:url c))))
                  (println (str "Switched to " (:label c)
                                (when-let [n (:profile c)] (str " (named: " n ")"))))
                  (println "  " (config/llm-model) "@" (config/llm-url)))
              ;; no binding: say what to do rather than mutate a shared cell
              (println (str "Cannot switch model without a session binding — bind "
                            "grog.config/*llm-override* around this session's work. "
                            "The GUI's Models dialog does this per tab; from a script, "
                            "wrap the call in (binding [config/*llm-override* {…}] …).")))
            ;; remember the pick either way, so it shows up in the numbered list
            (try (models/push-recent! (:url c) (:model c)) (catch Throwable _ nil))))))
    true))

(defn run-once!
  "Single user message → print assistant reply (stderr on failure)."
  [user-text]
  (when (str/blank? user-text)
    (binding [*out* *err*] (println "Empty message."))
    (System/exit 1))
  (config/warn-if-model-missing!)
  (mcp/try-load-declared-config!)
  (let [user-text (if (str/includes? user-text "@")
                    (expand-line-at-paths user-text false)
                    user-text)
        msgs (conj (vec (chat-ctx/system-messages)) {:role "user" :content user-text})]
    (try
      (let [{:keys [ok content thinking error live-thinking-printed? live-content-printed? answer-prefix
                    thinking-iter thinking-max]
             :or {answer-prefix "\n"}}
            (chat-with-tools! msgs {:answer-prefix "\n"})]
        (if ok
          (do (when (and (config/chat-show-thinking?) thinking (not live-thinking-printed?))
                (print-thinking! thinking :iter thinking-iter :max thinking-max))
              (when-not live-content-printed?
                (print-buffered-reply! content answer-prefix))
              (try
                (project-dialog/append-turn! :user user-text)
                (project-dialog/append-turn! :assistant (str content))
                (catch Exception _)))
          (do (binding [*out* *err*] (println error))
              (System/exit 1))))
      (catch Exception e
        (config/print-llm-failure-hint! e)
        (System/exit 1))
      (finally
        (mcp/reap-idle-servers!)
        (mcp/stop-all!)))))

(defn- kv-startup-restore
  "On startup, read the designated KV restore key (json `:value` under
  `grog/restore-on-start` in the per-project default store) and print it so the
  session inherits saved context. No-op when absent."
  []
  (try
    (let [k "grog/restore-on-start"
          r (assoc-memory/run-assoc-get! (json/encode {:key k}))]
      (when (and (string? r) (not (str/includes? r (str "\"found\"" ":" "false"))))
        (try
          (let [parsed (json/parse-string r true)
                val (str (or (:value parsed) ""))
                obj (when (seq val) (try (json/parse-string val true) (catch Exception _ nil)))]
            (when (or (seq val) (some? obj))
              (println)
              (println (str ansi-hot-pink "kv-restore [" k "]:" ansi-reset))
              (println (if (map? obj)
                         (with-out-str
                           (doseq [[kk vv] obj]
                             (println (str "  " kk ": " vv))))
                         (str val)))
              (println)))
          (catch Exception _ nil))))
    (catch Exception e
          (binding [*out* *err*] (println "kv-restore:" (.getMessage e))))))


(defn run-chat! []
  ;; THE CONSOLE'S OWN MODEL PICK. `grog.config/*llm-override*` is
  ;; thread-scoped ON PURPOSE — one session's pick must not move another
  ;; session's model — so the console binds it for the REPL loop. Without
  ;; the binding, `/model <n>` here answers "Cannot switch model without a
  ;; session binding": a switch that cannot work in the one front end that
  ;; has a REPL.
  (binding [config/*llm-override* nil]
  (println "grog chat —" (chat-history-hint (config/chat-history-turns)))
    (println (soul/startup-status-line))
    (println (skills/startup-status-line))
    (println (secrets/startup-status-line))
    (println (brave-status-line))
    (println (llm-status-line))
    (println (with-api-key-status-line))
    (println (or (opt-call "grog.fs" "startup-status-line")
                 "grog: file tools unavailable in this build"))
    (println (edn-store/startup-status-line))
    (println (config/active-project-status-line))
    (println (or (opt-call "grog.boofcv-pdf" "startup-status-line")
                 "grog: pdf line tools unavailable in this build"))
    (println (babashka/startup-status-line))
    (mcp/try-load-declared-config!)
    (println (mcp-status-line))
    (println (chron/status-line))
    (kv-startup-restore)
    (println "grog: active :cli"
             (pr-str {:chat-history-turns (config/chat-history-turns)
                      :chat-tool-loop-limit (config/chat-tool-loop-limit)}))
    (config/warn-if-model-missing!)
    (println "Type /help, /tools, or /skills. /paste for multi-line input. /secret for OS keyring; /shell runs host commands; /jobs and /chron when :edn-store / :chron are set. quit / exit / /quit to stop. Blank line does nothing. Ctrl-D ends.")
    (println)
    (print ansi-hot-pink)
    (println chat-initial-heading)
    (print ansi-reset)
    (println (str ansi-snark
                  (or (some-> (soul/startup-snark-line) str/trim not-empty)
                      chat-startup-snark-fallback)
                  ansi-reset))
    (flush)
    (println)
    (try
      (chron/start!)
      (loop [history []]
        (if-some [line (read-chat-line-with-context! history)]
          (let [line (if (= "/paste" (str/lower-case (str/trim line)))
                       (or (read-paste-block!) ::cancel)
                       line)
                ;; TRIM FIRST — the same rule `route-slash-command!` now applies:
                ;; an exact-set match on an untrimmed line misses `/clear ` or a
                ;; pasted `/clear\n`, and the command would be sent to the model
                ;; instead of clearing.
                lct (str/trim (str line))
                lc (str/lower-case lct)]
            (if (= ::cancel line)
              (recur history)
              (cond
              ;; THE SAME ROUTING AS `route-slash-command!`, and for the same
              ;; reason: a handler is called for its EFFECT and the `cond` test is
              ;; the command NAME. `(handle-tools-command! line)` as a bare test
              ;; meant every non-matching line fell through to the model, and its
              ;; `#{"/clear" …}` set literal made the `cond` count odd.
              (contains? #{"quit" "exit" "/quit" "/exit"} lc) nil
              (= "/shutdown" lc) (handle-shutdown-command! history)
              (= "/help" lc) (do (println (help-text)) (println) (recur history))
              (re-find #"(?i)^/tools(?:\s|$)" lct) (do (handle-tools-command! line) (recur history))
              (re-find #"(?i)^/skills(?:\s|$)" lct) (do (handle-skills-command! line) (recur history))
              (re-find #"(?i)^/proc(?:edure)?(?:\s|$)" lct) (do (handle-procedure-command! line) (recur history))
              (re-find #"(?i)^/jobs(?:\s|$)" lct) (do (handle-jobs-command! line) (recur history))
              (re-find #"(?i)^/tasks(?:\s|$)" lct) (do (handle-tasks-command! line) (recur history))
              (contains? #{"/clear" "/fresh"} lc) (do (println "History cleared.") (recur []))
              (re-find #"(?i)^/shell(?:\s|$)" lct) (do (handle-shell-command! line) (recur history))
              (re-find #"(?i)^/project(?:\s|$)" lct) (do (handle-project-command! line) (recur history))
              (re-find #"(?i)^/chron(?:\s|$)" lct) (do (handle-chron-command! line) (recur history))
              (re-find #"(?i)^/mcp(?:\s|$)" lct) (do (handle-mcp-command! line) (recur history))
              (re-find #"(?i)^/secret(?:\s|$)" lct) (do (handle-secret-command! line) (recur history))
              (re-find #"(?i)^/doctor(?:\s|$)" lct) (do (handle-doctor-command! line) (recur history))
              (re-find #"(?i)^/soul(?:\s|$)" lct) (do (handle-soul-command! line) (recur history))
              (re-find #"(?i)^/provider(?:\s|$)" lct) (do (handle-provider-command! line) (recur history))
              (re-find #"(?i)^/(?:model|m)(?:\s|$)" lct) (do (handle-model-command! line) (recur history))
              (re-find #"(?i)^/reset(?:\s|$)" lct) (do (handle-reset-command! line) (recur history))
              ;; same rule as `route-slash-command!`: a bare typo is answered
              ;; here, so it costs no model turn. LAST, so nothing shadows it.
              (handle-unknown-command! line) (recur history)
            :else
            (let [prompt (if (str/includes? line "@")
                           (expand-line-at-paths line true)
                           line)
                  recent (chat-ctx/recent-history-for-cap history (config/chat-history-turns))
                  msgs (conj (chat-ctx/history->messages (chat-ctx/system-messages) recent)
                             {:role "user" :content prompt})]
              (recur
                (try
                  (let [{:keys [ok content thinking error live-thinking-printed? live-content-printed?
                                answer-prefix thinking-iter thinking-max]}
                        (chat-with-tools! msgs)]
                    (if ok
                      (do (when (and (config/chat-show-thinking?) thinking (not live-thinking-printed?))
                            (print-thinking! thinking :iter thinking-iter :max thinking-max))
                          (when-not live-content-printed?
                            (print-buffered-reply! content answer-prefix))
                          (try
                            (project-dialog/append-turn! :user prompt)
                            (project-dialog/append-turn! :assistant (str content))
                            (catch Exception _))
                          (conj history {:user line :assistant content}))
                      (do (binding [*out* *err*] (println error))
                          history)))
                  (catch Exception e
                    (do (config/print-llm-failure-hint! e)
                        history))))))))
          nil))
      (finally
        (chron/stop!)
        (mcp/stop-all!)))))

(defn- parse-chat-args [args]
  (doseq [a args]
    (when-not (#{"--verbose" "-v"} a)
      (binding [*out* *err*] (println "Unknown argument for chat:" a))
      (println (help-text))
      (System/exit 1))))

(defn -main [& args]
  (cond
    (empty? args) (println (help-text))
    (#{"help" "-h" "--help"} (first args)) (println (help-text))
    (= "chat" (first args))
    (do (binding [*out* *err*]
          (println "grog: this command line sends ONE message then exits. For an"
                   "interactive session use the desktop app; otherwise pass text:"))
        (System/exit 1))
    :else
    (run-once! (str/join " " (map expand-at-token args)))))
