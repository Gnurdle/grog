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

(sandbox/cleanup! sb)
(println)
(if (pos? @failures)
  (do (println (str "slash-routing-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "slash-routing-test: all checks passed") (System/exit 0)))
