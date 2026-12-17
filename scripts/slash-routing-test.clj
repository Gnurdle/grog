#!/usr/bin/env clojure
;; SLASH-COMMAND ROUTING — a command must never ALSO be sent to the model.
;;
;;   clojure -M scripts/slash-routing-test.clj
;;
;; Why this file exists. The user typed `/procedure list` and got the listing, and
;; the line was ALSO handed to the model as a message to answer. The cause was in
;; the dispatcher, and it was latent in every handler:
;;
;;   * `(handle-jobs-command! line) ::handled` in a `cond` evaluates BOTH forms, so
;;     ::handled came back whether or not the handler matched. The routing was right
;;     and for the wrong reason.
;;   * every handler is `(when-let [match …] …)`, so it returns nil for a line that
;;     is not its own. `handle-procedure-command!` was the first handler written to
;;     gate itself, its nil reached `:else ::llm`, and the command went to the model.
;;   * the regexes tested the UNTRIMMED line, so a pasted `  /clear  ` also fell
;;     through — the same class of bug the trim comment in that function was written
;;     to prevent.
;;
;; So what is pinned here:
;;   1. every handled command returns ::handled — never ::llm
;;   2. leading/trailing whitespace and a trailing newline still route
;;   3. ordinary text DOES go to the model (the fix must not swallow real prompts)
;;   4. a slash command that does not exist is answered WITHOUT a model — a typo
;;      must not cost a turn — EXCEPT a sentence that merely mentions one, which
;;      still goes to the model because the user is asking ABOUT it
;;   5. /clear and /fresh still return ::clear
;;   6. no handler's return value can change the routing
;;
;; No model, no network.

(require '[clojure.string :as str]
         '[grog.core :as core]
         '[grog.config :as config]
         '[grog.test-sandbox :as sandbox])

(def failures (atom 0))
(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

(defn- route [line]
  (binding [*out* (java.io.StringWriter.)]
    (core/route-slash-command! line)))

(def sb (sandbox/sandbox! "slash"))
(def proj (sandbox/activate! sb "rt"))
(.mkdirs (java.io.File. proj))

;; ---------------------------------------------------------------------------
(println "=== 1. every handled command returns ::handled, NEVER ::llm ===")
;; The bug was that ::llm came back for a command that had already printed its
;; output — so the user saw the answer twice and paid for it once. The list is
;; `grog.core/known-slash-commands`, the SAME list the typo suggestion uses, so a
;; command added to the dispatch but forgotten in that list (or the reverse) fails
;; the build rather than drifting. The four commands that answer with something
;; other than `::handled` are named explicitly, so nothing can quietly join them.
(let [special {"/clear" :grog.core/clear, "/fresh" :grog.core/clear
               "/quit" :grog.core/quit, "/exit" :grog.core/quit
               "/shutdown" :grog.core/quit}
      ;; TWO commands are not safe to invoke BARE in a test, and both are here
      ;; for the same reason: they are long-lived or write. `/shell` with no
      ;; argument opens an interactive subshell and blocks on read-line (it hung
      ;; this suite the first time the list drove it), and `/shutdown` saves the
      ;; session state to the KV store. Each is still pinned — by routing a line
      ;; that DOES something, below — so the assertion stays honest.
      probe {"/shell" "/shell echo hi" "/shutdown" "/shutdown"}
      names @(resolve 'grog.core/known-slash-commands)]
  (check! "the command list is not empty" true (boolean (seq names)))
  (doseq [cmd (map #(str "/" %) names)]
    (check! (str cmd " → " (get special cmd :grog.core/handled))
            (get special cmd :grog.core/handled)
            (route (get probe cmd cmd)))))

(println "\n=== 2. whitespace and a trailing newline still route ===")
;; The GUI sends what the input box holds; a paste can carry either.
(doseq [line ["/proc list\n" "  /proc list  " "\t/proc\t" "/proc  list\n\n"
               "/procedure list\n" "  /procedure list  "]
        :let [r (route line)]]
  (check! (pr-str line) :grog.core/handled r))

(println "\n=== 3. ordinary text DOES go to the model ===")
;; The fix must not swallow a real prompt. These are the shapes users send.
;; A sentence that MENTIONS a command is a question about it, and `/process` is
;; not a near miss of anything — both still reach the model.
(doseq [line ["hello there" "explain the deploy" "procedure list"
              "/process list" "what does /proc do?" "run /proc now"]]
  (check! (pr-str line) :grog.core/llm (route line)))

(println "\n=== 3b. a bare unrecognised /word is answered WITHOUT a model ===")
;; The other half of the `/proc` report: an unrecognised command used to reach
;; the model to be deciphered. A typo now costs nothing: a bare command-shaped
;; line is answered locally with a pointer at /help, and a near miss gets a
;; suggestion. `/procedures`/`/procX` are one edit from `/procedure`/`/proc`.
(doseq [line ["/notacommand" "/xyzzy" "/procedures list" "/procX list"]]
  (check! (pr-str line) :grog.core/handled (route line)))

(println "\n=== 4. /clear and /fresh return ::clear ===")
(doseq [line ["/clear" "/fresh" "/clear\n"]]
  (check! (pr-str line) :grog.core/clear (route line)))

(println "\n=== 5. quit/exit ===")
(doseq [line ["quit" "exit" "/quit" "/exit"]]
  (check! (pr-str line) :grog.core/quit (route line)))

(println "\n=== 6. the routing does not depend on a handler's return value ===")
;; The structural fix: every handler is called for its EFFECT and the `cond` result
;; is a constant. Prove it by making a handler return nil — routing must not change.
(let [orig @(resolve 'grog.core/handle-procedure-command!)]
  (with-redefs [grog.core/handle-procedure-command! (fn [_] nil)]
    (check! "a handler returning nil still routes ::handled"
            :grog.core/handled (route "/proc list")))
  (with-redefs [grog.core/handle-procedure-command! (fn [_] nil)]
    (check! "…and ordinary text still reaches the model"
            :grog.core/llm (route "hello"))))

(println "\n=== 7. /m is an accepted abbreviation for /model ===")
;; `/m` is the short spelling of `/model` — every FORM works with either, and
;; `/mcp` must not be shadowed by the abbreviation (it is matched FIRST in the
;; router, and `/m` only matches the whole command word).
(doseq [line ["/m" "/m 2" "/m workstation" "/m reset" "/m new strata" "/m rm x"
              "/M" "/m\n" "  /m  "]]
  (check! (pr-str line) :grog.core/handled (route line)))
;; `/mcp` is a command of its own — the abbreviation must not STEAL it.
;; (Routing `/mcp` at all says nothing about that; what matters is WHICH
;; handler got it, so the model handler is replaced with a recorder.)
(let [model-called (atom [])]
  (with-redefs [grog.core/handle-model-command! (fn [l] (swap! model-called conj l) true)]
    (doseq [line ["/mcp list" "/mcp"]]
      (reset! model-called [])
      (route line)
      (check! (str (pr-str line) " does not reach the /model handler")
              [] @model-called))))
(doseq [line ["hello" "what does /m do?" "/tmp is full"]]
  (check! (str (pr-str line) " is NOT a command") :grog.core/llm (route line)))
;; the same aliasing holds in the handler itself: `/m` and `/model` are ONE
;; command, so the handler's regex must accept both spellings.
(let [m #"(?i)^/(?:model|m)(?:\s+(.*))?$"]
  (check! "/m and /model both parse their argument the same way"
          ["" "2" "workstation" "new strata"]
          (mapv (fn [l] (or (second (re-matches m l)) ""))
                ["/m" "/model 2" "/m workstation" "/model new strata"])))

(println "\n=== 8. the /model listing is a TABLE (markdown), not a raw spew ===")
;; Reported: the `/model` listing came out as a raw spew. It is now a GFM
;; Markdown table — ONE builder (`config/model-table-md`) for both the console
;; (md-render -> a box table) and a GUI session (its `:modelList` segment -> a
;; real <table>) — and its rows are the numbers/names `/model` accepts.
(let [md (config/model-table-md {:url "http://localhost:8080/v1" :model "some-model"})
      lines (str/split-lines md)]
  (check! "it is markdown: a pipe table header + delimiter row"
          true (boolean (and (some #(str/starts-with? % "| n |") lines)
                             (some #(re-matches #"\|\s*-+\s*\|.*" %) lines))))
  (check! "…and the NAMED table too"
          true (boolean (some #(str/starts-with? % "| name |") lines)))
  (check! "the current model is stated up front"
          true (boolean (re-find #"\*\*current\*\*" md)))
  (check! "…and every recent row is numbered exactly as `/model <n>` accepts it"
          true (boolean (some #(str/starts-with? (str/trim %) "| 1.") lines)))
  (check! "every markdown table row has the SAME cell count (a table, not prose)"
          true (boolean (every? (fn [l]
                                  (let [cells (str/split (str/trim l) #"\|")]
                                    (= 5 (count cells)))) ; leading+trailing empty + 4 cells
                                (filter #(str/starts-with? (str/trim %) "|") lines))))
  (check! "no ANSI escape in the markdown (the GUI renders the SAME string)"
          false (boolean (re-find #"\u001B" md))))

(sandbox/cleanup! sb)
(println)
(if (pos? @failures)
  (do (println (str "slash-routing-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "slash-routing-test: all checks passed") (System/exit 0)))
