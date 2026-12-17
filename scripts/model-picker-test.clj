#!/usr/bin/env bb
;; model-picker-test.clj — what a PICK actually writes.
;;
;;   scripts/model-picker-test.sh    (isolated config home; use the wrapper)
;;
;; Why this exists. Two reports about the SAME panel:
;;
;;   1. "picking one from the history list doesn't set it correctly"
;;   2. "when picking the strata transport, the model is BOGUS — I'd prefer it
;;      blank to being wrong"
;;
;; Both are about what lands in the CONFIG after a pick. The picker sends a
;; PLACE (`local`/`remote`) or a recents row's own `[url model]`, and the server
;; turns that into the `:llm :url` and `:llm :model` a session then runs. Nothing
;; in this repo asserted on that outcome — `recents-test.clj` covers the LRU
;; order, `providers-test.clj` the catalogue — so a wiring bug here (a placeholder
;; id saved as the live model, a recent that switches the id but not the
;; endpoint) was invisible to every existing test and to any screenshot.
;;
;; This drives the REAL `grog.server/handle-request` over a REAL session, so what
;; is measured is the code path the renderer calls, not a re-implementation.
;;
;; DETERMINISM: every endpoint used here is one NOTHING is listening on, so the
;; result never depends on whether the developer happens to have Strata or ollama
;; running. The "server is up" halves of the same rules (read the live id; fall
;; back to the hint only for a remote) are covered in context-window-test.clj.
;;
;; ISOLATION: writes grog.edn, so it REFUSES to run without an isolated
;; GROG_CONFIG_HOME (same guard as recents-test.clj).

(require '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.pprint :as pp]
         '[clojure.string :as str])

(def fails (atom 0))
(defn- check!
  ([id ok?] (check! id ok? nil))
  ([id ok? detail]
   (println (str (if ok? "  PASS  " "  FAIL  ") id (when detail (str "  — " detail))))
   (when-not ok? (swap! fails inc))))

(defn- eq! [id expected actual]
  (check! id (= expected actual) (str "expected " (pr-str expected) ", got " (pr-str actual))))

(def tmp-home (System/getenv "GROG_CONFIG_HOME"))

(when (str/blank? tmp-home)
  (println "REFUSING TO RUN: GROG_CONFIG_HOME is unset.")
  (println "  This test writes grog.edn; with no GROG_CONFIG_HOME it would write")
  (println "  the REAL one. Use: scripts/model-picker-test.sh")
  (System/exit 2))

(when (= (str tmp-home) (str (io/file (System/getProperty "user.home") ".config" "grog")))
  (println "REFUSING TO RUN: GROG_CONFIG_HOME points at the real config home:" tmp-home)
  (System/exit 2))

(println (str "(isolated config home: " tmp-home ")"))
(.mkdirs (io/file tmp-home))

(require '[grog.config :as config]
         '[grog.client.loop :as loop]
         '[grog.models :as models]
         '[grog.projects :as projects]
         '[grog.providers :as providers]
         '[grog.server :as server]
         '[grog.wire :as wire])

(def ^:private home (io/file tmp-home "grog.edn"))
(def ^:private projects-dir (io/file tmp-home "projects"))

(defn- write-config! [m]
  ;; `:projects :dir` is pinned inside the scratch home too: a non-global pick
  ;; writes the PROJECT manifest, so without this the test would write into the
  ;; developer's real ~/grog-projects.
  (spit home (with-out-str (pp/pprint (assoc m :projects {:dir (str projects-dir)})))
        :encoding "UTF-8")
  (config/reload!))

(defn- cfg [] (edn/read-string (slurp home)))
(defn- cfg-llm [] (:llm (cfg)))

;; A port nothing listens on: the endpoint is unreachable by construction, which
;; is exactly the state "I picked a local transport and have not launched it yet".
(def ^:private dead-local "http://127.0.0.1:59321/v1")

(defn- rpc
  "Drive the real server handler (reached through its var — it is private, an
  implementation detail of the server loop). Answers are captured so a pick that
  errors is SEEN rather than silently absent."
  [method params]
  (let [handle @#'server/handle-request
        out (atom [])]
    (handle
     (fn [msg] (swap! out conj msg))
     (fn [_kind _payload] nil)
     (atom {})
     {:jsonrpc "2.0" :id 1 :method method :params params
      :wire wire/protocol-version})
    (first @out)))

(defn- result-of
  "The `:result` of a real request, failing the check if it errored."
  [method params]
  (let [r (rpc method params)]
    (when-let [e (:error r)]
      (check! (str method " did not error") false (str "error: " (:message e))))
    (:result r)))

;; --- the session the picks are made through ---------------------------------
;;
;; `set-model` writes through the LOOP adapter, keyed by session — so the test
;; needs a real one. `set-provider` writes the config directly.

(write-config! {:llm {:url "https://openrouter.ai/api/v1"
                      :model "aion-labs/aion-2.0"}})

(def ^:private sid (:id (result-of "open" {:project "grog"})))
(check! "a session was opened for the picks" (some? sid) (str "id=" (pr-str sid)))

;; --- 1. the recents pick: the WHOLE pair, url included ----------------------
;;
;; The report: "picking one from the history list doesn't set it correctly".
;;
;; A recents row is a `[url model]` PAIR — storing the url beside the id is the
;; entire point. Clicking one must switch BOTH, or "switch back to the local one
;; I used last week" points the restored id at whatever endpoint happens to be
;; configured now.

(println "\n== a recents pick switches the MODEL and the TRANSPORT ==")

(write-config! {:llm {:url "https://openrouter.ai/api/v1"
                      :model "aion-labs/aion-2.0"
                      :recents [{:url dead-local
                                 :model "some-local-model"
                                 :provider "strata"}]}})

(let [row (first (config/recents))]
  ;; what the renderer sends for a click on that row — the row's url, no source
  (result-of "set-model" {:id sid :model (:model row) :url (:url row) :global true})
  (eq! "the recents pick writes the model"
       "some-local-model" (get-in (cfg) [:llm :model]))
  (eq! "…and the transport it was remembered with"
       dead-local (get-in (cfg) [:llm :url]))
  (eq! "…and the config agrees on both after a reload"
       [dead-local "some-local-model"]
       [(config/llm-url) (config/eca-model)]))

;; --- 2. a transport pick must never INVENT a model --------------------------
;;
;; The report: "picking the strata transport, the model is BOGUS". Strata's
;; catalogue entry ships `:sample nil` (no generic Strata id exists — see
;; resources/providers.edn), so there is nothing to name. The old code called
;; `live-model-id`, which fell back to the hint — and other local entries shipped
;; the placeholder "local-model", which no launch answers to. Worse, when the
;; transport changed and no model could be resolved, the PREVIOUS model was left
;; in place, pairing a foreign id with the new endpoint.

(println "\n== a transport pick never invents or inherits a model ==")

(check! "the strata entry ships no :sample (the premise this rests on)"
        (nil? (:sample (providers/by-id "strata")))
        (str "sample=" (pr-str (:sample (providers/by-id "strata")))))

(write-config! {:llm {:url "https://openrouter.ai/api/v1"
                      :model "aion-labs/aion-2.0"}})

;; An EXPLICIT dead url, so the outcome cannot depend on whether the real Strata
;; happens to be running on this machine (it usually is — and when it is, reading
;; the served id is exactly right, see the direct checks below).
(result-of "set-provider" {:url dead-local})
(let [c (cfg-llm)]
  (eq! "the transport url was written" dead-local (:url c))
  (check! "NO placeholder was invented"
          (not (models/placeholder-model-id? (:model c)))
          (str "model=" (pr-str (:model c))))
  (check! "and the OLD transport's model was NOT left behind"
          (nil? (:model c))
          (str "model=" (pr-str (:model c)))))

;; and the real catalogue entry, whose url is the SHARED local port: whatever the
;; live server answers is what must be recorded — never the shipped placeholder.
(result-of "set-provider" {:id "strata"})
(let [c (cfg-llm)]
  (eq! "picking strata writes its url"
       "http://localhost:8080/v1" (:url c))
  (check! "and NEVER the \"local-model\" placeholder"
          (not (models/placeholder-model-id? (:model c)))
          (str "model=" (pr-str (:model c)))))

;; the rule, stated directly and without a server:
(eq! "a DEAD local endpoint + a placeholder hint yields NO model (not the hint)"
     nil (models/live-model-id dead-local "local-model"))
(eq! "a DEAD local endpoint + a real-looking hint still yields NO model"
     nil (models/live-model-id dead-local "llama-3.3-70b"))
(check! "a dead REMOTE endpoint may keep the catalogue hint (a real catalog id)"
        (= "some-real-catalog-id"
           (models/live-model-id "https://not-local.example/v1" "some-real-catalog-id")))

;; --- 3. A PICK IS PER-SESSION; only :global changes the default ------------
;;
;; History, because this flips twice and the reason matters. A pick used to branch
;; on `:global`: globally it wrote grog.edn, otherwise it wrote a `project.edn`
;; `:model` pin. That pin outranked the global and could not be cleared, so a
;; pinned project ignored every later pick. The fix then over-corrected into "one
;; model for the whole MACHINE" — every pick wrote grog.edn — which is the
;; crosstalk: switching model in ONE tab moved every other tab, every project and
;; every parked session onto it.
;;
;; Now (2026-11-10) a plain pick is PER SESSION: it updates the session it names
;; and writes NO config. `:global true` — the dialog's "make this the default" —
;; is the only thing that touches grog.edn. So the two regressions guarded here
;; are opposite, and both matter:
;;   * a plain pick must NOT silently change the machine-wide model, and
;;   * a `:global` pick must actually persist it.

(println "\n== a plain pick stays in its session; :global changes the default ==")

(write-config! {:llm {:url dead-local :model ""}})

(result-of "set-model" {:id sid :model "the-clicked-model" :source "local"})
(eq! "a plain pick does NOT write the machine-wide model"
     "" (or (get-in (cfg) [:llm :model]) ""))
(eq! "…and does not persist it on disk either"
     "" (or (get-in (cfg) [:llm :model]) ""))
(check! "…and creates NO per-project pin"
        (nil? (:model (projects/manifest-for "grog")))
        (str "manifest=" (pr-str (projects/manifest-for "grog"))))
(eq! "the endpoint is NOT rewritten to ollama's port"
     dead-local (get-in (cfg) [:llm :url]))
(check! "the endpoint is not ollama's"
        (not= "http://localhost:11434/v1" (get-in (cfg) [:llm :url])))

;; …while `:global true` IS the one way to make it the default for everything.
(write-config! {:llm {:url dead-local :model ""}})
(result-of "set-model" {:id sid :model "the-clicked-model" :source "local" :global true})
(eq! ":global writes the machine-wide model"
     "the-clicked-model" (get-in (cfg) [:llm :model]))
(check! "…and still creates no per-project pin"
        (nil? (:model (projects/manifest-for "grog"))))

;; A stale pin left in a manifest by an older grog must be IGNORED, not honoured —
;; that is what makes this safe on a box whose projects were never cleaned up.
;;
;; The check must OPEN the pinned project: an already-open session runs the model
;; it was opened with and cannot discriminate. (This is exactly how the first
;; version of this test passed under mutation while asserting nothing — it read a
;; session that was opened before the pin was written.) The project name is used
;; nowhere else here, so no live session can be reused.
(println "\n== a stale project.edn :model is ignored ==")

(let [mf (io/file projects-dir "stale-pin-proj" "project.edn")]
  (.mkdirs (.getParentFile mf))
  (spit mf (with-out-str (pp/pprint {:name "stale-pin-proj" :model "an-old-pinned-model"})))
  (config/reload!)
  (let [fresh-sid (:id (:result (rpc "open" {:project "stale-pin-proj"})))]
    (eq! "a NEW session in the pinned project runs the configured model, not the pin"
         "the-clicked-model" (:model (result-of "session" {:id fresh-sid})))
    (check! "…and the stale pin is simply not what the resolver read"
            (not= "an-old-pinned-model" (:model (result-of "session" {:id fresh-sid}))))))

(eq! "a local pick is labelled with the CONFIGURED local provider, not ollama"
     "strata"
     (do (write-config! {:llm {:url "http://localhost:8080/v1" :model "x"}})
         (models/picker-source->provider "local")))

(eq! "…and with a remote transport, \"local\" still means ollama"
     "ollama"
     (do (write-config! {:llm {:url "https://openrouter.ai/api/v1" :model "x"}})
         (models/picker-source->provider "local")))

;; --- 4. a BLANK pick writes nothing ----------------------------------------
;;
;; The dialog's Apply with an empty box and no url. There is no model to name, so
;; the honest outcome is to leave the config alone — never a guess.

(println "\n== a blank pick writes no model ==")

(write-config! {:llm {:url "https://openrouter.ai/api/v1"
                      :model "aion-labs/aion-2.0"}})

(result-of "set-model" {:id sid :model "" :global true})
(eq! "the configured model was left exactly as it was"
     "aion-labs/aion-2.0" (get-in (cfg) [:llm :model]))

;; --- 5. the panel and the config agree -------------------------------------
;;
;; The dialog's transport label / endpoint line come from `providers`' `:current`
;; and `:info`. If those disagree with the config, the panel shows one thing and
;; writes another — the "not wired together" complaint.

(println "\n== the panel reads the SAME state the picks write ==")

(write-config! {:llm {:url "https://openrouter.ai/api/v1"
                      :model "aion-labs/aion-2.0"}})

(let [p (result-of "providers" {})]
  (eq! "providers reports the configured url"
       "https://openrouter.ai/api/v1" (get-in p [:current :url]))
  (eq! "…the configured model"
       "aion-labs/aion-2.0" (get-in p [:current :model]))
  (eq! "…and names the provider the panel shows"
       "openrouter" (get-in p [:current :provider])))

(check! "the catalogue is keyed by PLACE (local/remote), matching the tabs"
        (contains? (result-of "models" {}) :local))

(eq! "a remote transport offers BOTH tabs"
     [["local" "Local"] ["remote" "Remote"]]
     (do (write-config! {:llm {:url "https://openrouter.ai/api/v1" :model "x"}})
         (models/model-sources)))

(eq! "a LOCAL transport offers only Local (a Remote tab would list the same server)"
     [["local" "Local"]]
     (do (write-config! {:llm {:url "http://localhost:8080/v1" :model "x"}})
         (models/model-sources)))

;; --- 6. the config CACHE must not outlive the file ---------------------------
;;
;; THE ROOT CAUSE of "picking one from the history list doesn't set it
;; correctly". `save-model-url!` wrote `[:llm :url]` but did not refresh the
;; cached config, so the NEXT step of the same pick — resolving the model
;; (`resolve-llm`, which reads `config/llm-url`) to push the recents row and label
;; the status line — used the transport the user had just replaced. The file said
;; the new endpoint; the session still acted on the old one.
(println)
(println "=== 6. a write is visible to the config immediately ===")

(write-config! {:llm {:url "https://openrouter.ai/api/v1"
                      :model "aion-labs/aion-2.0"}})

(models/save-model-url! dead-local)
(eq! "after saving a url, config/llm-url ALREADY reports it"
     dead-local (config/llm-url))
(check! "…so a later resolution is no longer pointed at the REPLACED transport"
        (not= "https://openrouter.ai/api/v1" (config/llm-url))
        (str "url=" (config/llm-url)))

(println "  (a recents row pushed during that pick records the transport just saved)")
(write-config! {:llm {:url "https://openrouter.ai/api/v1" :model "aion-labs/aion-2.0"}})
(models/save-model-url! dead-local)
(models/push-recent! (config/llm-url) "chosen-on-the-new-transport")
(eq! "the recents row carries the url that was JUST saved, not the previous one"
     dead-local (:url (first (config/recents))))

;; --- 7. a model never gets grafted onto a transport that cannot run it -------
;;
;; The "BOGUS model" report has THREE sources, and the third is a merge rather
;; than a pick: `:llm :url` and `:llm :model` are one choice, but the legacy
;; `:big-model` and `:eca :model` fallbacks were merged KEY BY KEY, so a perfectly
;; ordinary config grew a cross-transport pairing on its own — `:url` from `:llm`,
;; `:model` from a leftover elsewhere. The result is a config that names a model
;; on an endpoint that has never heard of it: confident, and wrong. A blank is
;; honest, so that is what a mismatched leftover must produce.
(println)
(println "=== 7. no model is grafted onto a transport that cannot run it ===")

;; (a) the legacy :big-model pair is only taken WHOLE, and only when :llm names
;;     no transport of its own.
(write-config! {:llm {:url "http://localhost:11434/v1"}
                :big-model {:url "https://openrouter.ai/api/v1"
                            :model "aion-labs/aion-2.0"}})
(eq! "an :llm with a url does not inherit :big-model's model"
     nil (config/eca-model))
(eq! "…nor its url (the :llm url stands)"
     "http://localhost:11434/v1" (config/llm-url))

(write-config! {:big-model {:url "https://openrouter.ai/api/v1"
                            :model "aion-labs/aion-2.0"}})
(eq! "but a config with ONLY :big-model keeps its pair (nothing to conflict with)"
     "aion-labs/aion-2.0" (config/eca-model))
(eq! "…url and all"
     "https://openrouter.ai/api/v1" (config/llm-url))

;; (b) the :eca :model fallback is provider-QUALIFIED and belongs to another
;;     transport — the exact leftover in the reported config.
(write-config! {:llm {:url "http://localhost:11434/v1"}
                :eca {:model "openrouter/deepseek/deepseek-v4.1-flash"}})
(eq! "a foreign-qualified :eca model is NOT grafted onto the local transport"
     nil (config/eca-model))

;; …while the same fallback is honoured when it FITS the transport.
(write-config! {:llm {:url "https://openrouter.ai/api/v1"}
                :eca {:model "openrouter/deepseek/deepseek-v4.1-flash"}})
(eq! "the same id IS used when the transport is the one it names"
     "openrouter/deepseek/deepseek-v4.1-flash" (config/eca-model))

;; …and a BARE id stays transport-relative, which is the normal shape of
;; `:llm :model` — it must still be accepted.
(write-config! {:llm {:url "http://localhost:8080/v1"} :eca {:model "deepseek-v4.1-flash"}})
(eq! "an unqualified id is transport-relative and is accepted"
     "deepseek-v4.1-flash" (config/eca-model))

;; and a properly paired :llm is always used as-is.
(write-config! {:llm {:url "http://localhost:8080/v1" :model "the-real-one"}
                :big-model {:url "https://openrouter.ai/api/v1" :model "aion-labs/aion-2.0"}})
(eq! "a complete :llm pair wins outright"
     "the-real-one" (config/eca-model))

;; (c) the same rule reaches the panel, which reads its state from the config.
(write-config! {:llm {:url "http://localhost:11434/v1"}
                :eca {:model "openrouter/deepseek/deepseek-v4.1-flash"}})
(eq! "the picker reports a BLANK model rather than the mismatched one"
     nil (:model (models/slot-info nil)))

;; --- 8. the STATUS LINE and the TURN must name the same endpoint -------------
;;
;; The report: "grog seems to be routing things to models other than what is
;; shown on the status line."
;;
;; That is a DIVERGENCE between two computations of the same choice:
;;
;;   * the status line is built ONCE, when the model is set, from the transport
;;     the PICK resolved to (`model-status`, over `resolve-llm`); and
;;   * the turn used to RE-RESOLVE its endpoint from the live config on every
;;     call, with no source (`resolve-llm @:model nil`).
;;
;; Those agree only by luck. They part wherever the pick's transport is not the
;; one `:llm :url` currently holds — a pick whose SOURCE named another provider
;; (status says `strata`, turn posts to `:llm :url`), or a project pick that
;; rewrote the GLOBAL `:llm :url` underneath an ALREADY-RUNNING session (the
;; session keeps advertising the old endpoint while silently posting to the new
;; one). Either way the user is told one endpoint and billed against another.
;;
;; The fix pins the session's transport: the url the status line shows is the url
;; a turn sends to. What is asserted here is the INVARIANT, not the mechanism —
;; whatever the snapshot advertises, `session-llm` must resolve to.

(println)
(println "=== 8. the status line and the turn name the same endpoint ===")

(defn- session-state
  "The live `grog.chat` state map for a session id (through the loop's private
  registry — this test drives the real adapter)."
  [sid]
  (:state (get @@#'loop/!sessions sid)))

(defn- turn-url
  "The endpoint a TURN would actually post to — `session-llm` is exactly what
  both `send-fn` and the subagent pass to `run-turn!`."
  [sid]
  (:url (#'loop/session-llm (session-state sid))))

(defn- agree!
  "Assert the snapshot's endpoint and the turn's endpoint are the same."
  [id sid]
  (let [snap (result-of "session" {:id sid})]
    (eq! (str id " — status line and turn agree")
         (:url snap) (turn-url sid))))

;; (a) the plain case: a configured remote transport.
(write-config! {:llm {:url "https://openrouter.ai/api/v1"
                      :model "aion-labs/aion-2.0"}})
(def ^:private sid2 (:id (result-of "open" {:project "agree"})))
(agree! "at open" sid2)

;; (b) a pick whose SOURCE names a provider OTHER than the configured transport.
;; This is the discriminating case: BEFORE the fix the snapshot said
;; `…:8080/v1` (strata) while the turn posted to `:llm :url`.
(result-of "set-model" {:id sid2 :model "llama-3.3-70b" :source "strata" :global true})
(agree! "after a source=strata pick" sid2)
(eq! "…and that endpoint really is strata's"
     "http://localhost:8080/v1" (turn-url sid2))

;; (c) A pick in ONE project must not drag a session in ANOTHER project onto it.
;;     This is the cross-project form of the crosstalk, and since 2026-11-10 it
;;     holds twice over: the other session keeps the endpoint it opened with, AND
;;     the global transport is not moved at all by a plain pick (the pick is
;;     per-session; only `:global` writes the default).
(write-config! {:llm {:url "https://openrouter.ai/api/v1"
                      :model "aion-labs/aion-2.0"}})
(def ^:private sid-alpha (:id (result-of "open" {:project "alpha"})))
(def ^:private sid-beta  (:id (result-of "open" {:project "beta"})))
(result-of "set-model" {:id sid-alpha :model "alpha-local-model" :source "local"})
(agree! "a running session in another project is not dragged onto the new url" sid-beta)
(eq! "…it still posts to the endpoint it was opened with"
     "https://openrouter.ai/api/v1" (turn-url sid-beta))
(check! "…and a plain pick leaves the GLOBAL transport alone"
        (= "https://openrouter.ai/api/v1" (get-in (cfg) [:llm :url]))
        (str "global url=" (get-in (cfg) [:llm :url])))

(println)
(println "=== 9. a local provider can be given a PORT (two Strata launches) ===")

;; The ask: "for strata, we will need a way to edit the url, or at least provide
;; a local port." A local provider is a SERVER you run, more than one at a time on
;; whatever port you choose — the catalogue can only name one default per kind, so
;; a pick must be able to carry the port. Everything below drives the REAL
;; `set-provider` RPC, the same one the GUI calls.

(def ^:private port-8081 "http://localhost:8081/v1")

(write-config! {:llm {:url "https://openrouter.ai/api/v1"
                      :model "aion-labs/aion-2.0"}})

;; (a) pick strata on a non-default port
(result-of "set-provider" {:id "strata" :port 8081})
(let [c (cfg-llm)]
  (eq! "the port replaces the catalogue default in the url"
       port-8081 (:url c))
  (eq! "…and the provider id is recorded so the picker shows the choice"
       "strata" (:provider c))
  (check! "…and the model is still never a placeholder"
          (not (models/placeholder-model-id? (:model c)))
          (str "model=" (pr-str (:model c)))))

;; (b) the provider is STILL strata (the kind), and the label carries the port so
;;     two launches are tellable apart. The provider is KNOWN here: for a loopback
;;     url the bare host cannot distinguish two local kinds, so the explicit
;;     provider (recorded by the pick) is what names it — see `llm-provider`.
(eq! "an 8081 Strata still names the strata provider"
     "strata" (models/provider-for-endpoint port-8081))
(eq! "…and its label carries the port"
     "strata:8081 · qwen3.8-x"
     (config/model-label {:provider "strata" :url port-8081 :model "qwen3.8-x"}))
(eq! "the DEFAULT port is left bare (an ordinary 8080 Strata reads simply)"
     "strata · qwen3.8-x"
     (config/model-label {:provider "strata" :url "http://localhost:8080/v1" :model "qwen3.8-x"}))

;; (c) port helpers, directly
(eq! "url-with-port swaps the port"
     "http://localhost:8081/v1" (providers/url-with-port "http://localhost:8080/v1" 8081))
(eq! "…accepts a string port"
     "http://localhost:8081/v1" (providers/url-with-port "http://localhost:8080/v1" "8081"))
(eq! "…a blank port leaves the url alone"
     "http://localhost:8080/v1" (providers/url-with-port "http://localhost:8080/v1" ""))
(eq! "…an invalid port leaves the url alone"
     "http://localhost:8080/v1" (providers/url-with-port "http://localhost:8080/v1" "notaport"))
(eq! "port-of-url reads the port" 8081 (providers/port-of-url "http://localhost:8081/v1"))
(eq! "…and is nil with none" nil (providers/port-of-url "https://openrouter.ai/api/v1"))

;; (d) an explicit url pick (`/provider url …`) also records it
(result-of "set-provider" {:url "http://127.0.0.1:9999/v1"})
(eq! "an explicit url pick writes that url"
     "http://127.0.0.1:9999/v1" (get-in (cfg) [:llm :url]))

;; (e) the `providers` RPC reports the live port. There is NO port control in the
;;     GUI any more (the port lives in a model's URL), but the port is still what
;;     distinguishes two local launches, so it stays reported for the label and
;;     for `/provider <id> <port>`.
(write-config! {:llm {:url port-8081 :provider "strata" :model "x"}})
(let [p (result-of "providers" {})]
  (eq! "providers reports the current port" 8081 (get-in p [:current :port]))
  (eq! "…and the explicit provider" "strata" (get-in p [:current :provider]))
  (eq! "…and the model info carries it too" 8081 (get-in p [:info :port])))

;; (f) picking a DIFFERENT transport must NOT carry the old port onto it — a port
;;     belongs to the pick, not to the session. OpenRouter has no port to set.
(write-config! {:llm {:url port-8081 :provider "strata" :model "x"}})
(result-of "set-provider" {:id "openrouter"})
(eq! "a remote pick ignores any stale port"
     "https://openrouter.ai/api/v1" (get-in (cfg) [:llm :url]))

;; (g) a STALE explicit provider must not mislabel an endpoint on another host:
;;     `:llm :provider` is only trusted when it points at the SAME host as the url.
(eq! "an explicit provider on a matching host is trusted"
     "strata"
     (do (write-config! {:llm {:url port-8081 :provider "strata" :model "x"}})
         (models/provider-for-endpoint "http://localhost:8081/v1")))
(eq! "…but a stale one on ANOTHER host is ignored (the url is the truth)"
     "openrouter"
     (do (write-config! {:llm {:url "https://openrouter.ai/api/v1"
                              :provider "strata" :model "x"}})
         (models/provider-for-endpoint "https://openrouter.ai/api/v1")))

;; (h) a port is only meaningful for a LOCAL base — a stale port must never be
;;     stamped onto a remote host.
(eq! "a port on a REMOTE base is ignored (no openrouter.ai:8081)"
     "https://openrouter.ai/api/v1"
     (:url (do (write-config! {:llm {:url "https://openrouter.ai/api/v1" :model "x"}})
               (models/set-provider! {:id "openrouter" :port 8081}))))
(eq! "…while a port on a LOCAL base is applied"
     port-8081
     (:url (do (write-config! {:llm {:url "https://openrouter.ai/api/v1" :model "x"}})
               (models/set-provider! {:id "strata" :port 8081}))))

(println)
(println "=== 10. the Models dialog's own calls: NAME in, [url model] out ===")
;;
;; The dialog is one list of NAMED models and one Save. What it does NOT do is
;; decide anything: it sends `save-choice` with three fields and `pick-choice`
;; with a NAME, and the spine answers with the record and the pair. If this
;; contract drifts — a url rewritten on the way in, a name that resolves to only
;; half a pair — the dialog cannot be made to work from its own side.
(let [dead "http://127.0.0.1:59322/v1"]
  (write-config! {:llm {:url "https://openrouter.ai/api/v1" :model "someone-elses-model"}})

  ;; (a) THE URL BUG. Driving this call is what found `re-matches` used with a
  ;;     prefix pattern: a url that already had a scheme came back with a SECOND
  ;;     one glued on the front, i.e. every model typed into the dialog was
  ;;     stored wrong.
  (let [r (result-of "save-choice" {:name "Workstation" :url (str dead "/") :model "qwen3-32b"})]
    (eq! "save-choice stores the url EXACTLY (no second scheme)"
         dead (get-in r [:choice :url]))
    (eq! "…and folds the name to what /model accepts"
         "workstation" (get-in r [:choice :name])))

  ;; (b) it is in the list the dialog reads, with its provider and label
  (let [rows (get-in (result-of "choices" {}) [:choices])
        row (first (filter #(= "workstation" (:name %)) rows))]
    (check! "the named row appears in `choices`" (some? row))
    (eq! "…with the url and model the form wrote" dead (:url row))
    (eq! "…and the model id" "qwen3-32b" (:model row))
    (check! "…and a label the row can render" (boolean (:label row))))

  ;; (c) PICK BY NAME: one name in, the WHOLE pair out. The client then writes
  ;;     that pair through `set-model` (section 1-3 above cover what that writes),
  ;;     so a name can never change the model while leaving the endpoint behind.
  (let [p (result-of "pick-choice" {:name "WorkStation"})]
    (eq! "pick-choice resolves the name (case-free) to its url" dead (:url p))
    (eq! "…and its model, in the same answer" "qwen3-32b" (:model p)))

  ;; (d) a row with no model id cannot be picked, and the MESSAGE is the sentence
  ;;     the dialog prints — "why is this row not working" answered at the row.
  (result-of "save-choice" {:name "noserver" :url dead :model ""})
  (let [e (:error (rpc "pick-choice" {:name "noserver"}))]
    (check! "a name with no model id is refused" (some? e))
    (check! "…in words that say what to do"
            (boolean (re-find #"(?i)model id" (str (:message e))))))

  ;; (e) three kinds of half-filled form are REFUSED rather than saved, each with
  ;;     a message the form shows beside the field at fault.
  (doseq [[label url] [["a sentence" "not a url"]
                       ["a doubled scheme" "http://http://localhost:9/v1"]]]
    (let [e (:error (rpc "save-choice" {:name "row" :url url :model "x"}))]
      (check! (str "save-choice refuses " label) (some? e))
      (check! "…naming the url field" (boolean (re-find #"(?i)url" (str (:message e)))))))
  ;; (e2) A URL WITH A #FRAGMENT IS A WEB PAGE, NOT AN ENDPOINT. This is the
  ;;      loop that died on 2026-11-10: a runpod dashboard url (`.../#monitor`)
  ;;      was saved as a named model's endpoint, so every turn POSTed to the BARE
  ;;      HOST and came back 401 "missing or wrong API key" — with a perfectly
  ;;      good key. A fragment is dropped when the request is sent, so this could
  ;;      never have worked; it must be refused where the user can see why.
  (doseq [[label url] [["a dashboard page" "https://ogo5tq3ztal9m8-8080.proxy.runpod.net/#monitor"]
                       ["a fragment with a path" "https://host.example/v1/#models"]]]
    (let [e (:error (rpc "save-choice" {:name "pagerow" :url url :model "x"}))]
      (check! (str "save-choice refuses " label) (some? e))
      (check! "…naming the #fragment as the reason"
              (boolean (re-find #"(?i)fragment|#section|web page" (str (:message e)))))))
  (let [e (:error (rpc "save-choice" {:name "173" :url dead :model "x"}))]
    (check! "a name that cannot be typed into /model is refused" (some? e)))
  (check! "a BLANK url is legal (means the configured transport)"
          (some? (result-of "save-choice" {:name "on-this-transport" :url "" :model "x"})))

  ;; (f) remove is a FILE edit: the row must stay gone, including when it came
  ;;     from the legacy :profiles map.
  (result-of "remove-choice" {:name "Workstation"})
  (check! "remove-choice drops the row"
          (not-any? #(= "workstation" (:name %)) (get-in (result-of "choices" {}) [:choices])))
  (result-of "remove-choice" {:name "on-this-transport"}))

;; --- 11. RENAMING a named model updates EVERYTHING that names it -------------
;;
;; The report: "if I edit a model, and change its name, it doesn't update things
;; with the new name."
;;
;; A model is a NAMED record, and the name is its KEY — so editing the name is
;; editing the KEY, and a key that changes must move the row rather than add a
;; second one. Three things followed the old name when it did not:
;;
;;   * the FILE — `workstation` stayed beside the new row, with the same url and
;;     model id, so the list showed the pair twice;
;;   * `/model workstation` — still a row, so the console kept picking the model
;;     the user had renamed away from;
;;   * the STATUS LINE and the live tabs — the name is not session state (it is
;;     derived from the `[url model]` a session runs), so a tab that read it when
;;     it opened kept saying the old name until it was reopened.
;;
;; This drives the REAL `save-choice` RPC the dialog calls, and the real `session`
;; snapshot a live tab paints from.
(println)
(println "=== 11. renaming a model updates the file, /model and the live tabs ===")

(let [dead "http://127.0.0.1:59322/v1"]
  (write-config! {:llm {:url "https://openrouter.ai/api/v1" :model "aion-labs/aion-2.0"
                        ;; a row that came from the LEGACY map: renaming it must
                        ;; retire THAT key too, or it reappears on the next read
                        :profiles {:legacyrow {:url "http://127.0.0.1:59323/v1"
                                               :model "legacy-model"}}}})
  (result-of "save-choice" {:name "workstation" :url dead :model "qwen3-32b"})

  ;; a live session running that row — where the status line's name comes from
  (let [sid (:id (result-of "open" {:project "rename-probe"}))]
    (result-of "set-model" {:id sid :model "qwen3-32b" :url dead})
    (eq! "the live tab starts on the name it was opened under"
         "workstation" (:choice (result-of "session" {:id sid})))

    ;; THE EDIT: the dialog sends the fields plus the row it STARTED as
    (result-of "save-choice" {:name "desk" :url dead :model "qwen3-32b"
                              :renamed-from "workstation"})

    (let [names (mapv :name (:choices (result-of "choices" {})))]
      (eq! "the OLD row is gone and the new one is there"
           ["desk" "legacyrow"] names)
      (eq! "the pair is not duplicated in the file"
           1 (count (filter #(= dead (:url %)) (get-in (cfg) [:llm :choices]))))
      (check! "/model workstation no longer names a SAVED row"
              (nil? (:named? (config/resolve-model-choice "workstation")))
              (str "got " (pr-str (config/resolve-model-choice "workstation")))))
    (eq! "/model desk resolves to the renamed row"
         "qwen3-32b" (:model (config/resolve-model-choice "desk")))
    (eq! "the status line names the NEW name"
         "desk" (models/choice-for dead "qwen3-32b"))
    (eq! "the LIVE tab's snapshot says the new name"
         "desk" (:choice (result-of "session" {:id sid})))
    (eq! "…and so does the sessions list"
         "desk" (->> (result-of "sessions" {})
                     (filter #(= sid (:id %))) first :choice))

    ;; (b) a rename of a row that came from the legacy :profiles map must clear
    ;;     that key, or the old name lives on in the file
    (result-of "save-choice" {:name "legacy-renamed" :url "http://127.0.0.1:59323/v1"
                              :model "legacy-model" :renamed-from "legacyrow"})
    (check! "a renamed legacy row is gone from the list"
            (not-any? #(= "legacyrow" (:name %)) (:choices (result-of "choices" {}))))
    (eq! "…and gone from the FILE (not just shadowed)"
         nil (get-in (cfg) [:llm :profiles :legacyrow]))

    ;; (c) REMOVING a name unnames the live tab: it keeps running the same
    ;;     url+model, it just has no name any more
    (result-of "remove-choice" {:name "desk"})
    (eq! "after a removal the tab has no name, and runs the same model"
         [nil "qwen3-32b"]
         (let [s (result-of "session" {:id sid})] [(:choice s) (:model s)])))

  ;; (d) a save with NO :renamed-from is a SECOND row, not a rename. `/model new`,
  ;;     a hand edit and a caller that does not know better must keep working.
  (write-config! {:llm {:url "https://openrouter.ai/api/v1" :model "aion-labs/aion-2.0"}})
  (result-of "save-choice" {:name "one" :url dead :model "m1"})
  (result-of "save-choice" {:name "two" :url dead :model "m1"})
  (eq! "two saves with no renamed-from are two rows"
       ["one" "two"] (mapv :name (:choices (result-of "choices" {}))))

  ;; (e) a rename ONTO a name another row already holds: the target is replaced
  ;;     and the source retired, so exactly one row survives
  (write-config! {:llm {:url "https://openrouter.ai/api/v1" :model "aion-labs/aion-2.0"}})
  (result-of "save-choice" {:name "one" :url dead :model "m1"})
  (result-of "save-choice" {:name "two" :url "http://127.0.0.1:59324/v1" :model "m2"})
  (result-of "save-choice" {:name "two" :url dead :model "m1" :renamed-from "one"})
  (eq! "a rename onto an existing name leaves exactly one row"
       [["two" dead "m1"]]
       (mapv (juxt :name :url :model) (:choices (result-of "choices" {})))))

;; --- 12. CLONING a model: the same endpoint under a second name -------------
;;
;; The report: "the model has a copy."
;;
;; A user with one endpoint serving several models, or one model reachable two
;; ways, had no way to say so — the only route was to retype the url, and a url
;; is the one field that fails SILENTLY when a character is off (a wrong port is
;; a refusal, a wrong path a 404, a `#fragment` a 401 that blames the key). A
;; clone removes the typing, so it removes that class of mistake.
;;
;; Two things are asserted here that the retype route got wrong:
;;   * the URL and the model id are cloned VERBATIM — a clone is never a re-entry
;;     of the endpoint, so it cannot differ from the parent by a character;
;;   * a clone never OVERWRITES. `save-choice` is an upsert (the form's Save
;;     replaces the row it was opened on); a clone must not be, or "clone" would be
;;     the one control that destroys a model.

(println)
(println "=== 12. a clone is the parent's endpoint under a second name ===")

(let [dead "http://127.0.0.1:59325/v1"]
  (write-config! {:llm {:url "https://openrouter.ai/api/v1" :model "aion-labs/aion-2.0"}})
  (result-of "save-choice" {:name "parent" :url dead :model "shared-model"})

  (let [r (result-of "clone-choice" {:name "parent" :as "Copy of parent"})]
    (eq! "the clone's model id is the parent's, verbatim"
         "shared-model" (get-in r [:choice :model]))
    (eq! "…and its url is the parent's, verbatim (not retyped)"
         dead (get-in r [:choice :url]))
    (eq! "…under the new name" "copy-of-parent" (get-in r [:choice :name]))
    (eq! "the PARENT is still there — a clone adds, it does not move"
         ["copy-of-parent" "parent"]
         (->> (:choices r) (map :name) sort))
    ;; the file, not just the answer: both rows, and the pair identical
    (eq! "the file holds both rows with the SAME pair"
         [[dead "shared-model"] [dead "shared-model"]]
         (->> (get-in (cfg) [:llm :choices])
              (filter #(#{"parent" "copy-of-parent"} (:name %)))
              (map (juxt :url :model)) sort))
    ;; a clone must be PICKABLE, which is the whole point of having it
    (let [p (result-of "pick-choice" {:name "Copy of Parent"})]
      (eq! "the clone resolves by name, case-free" dead (:url p))
      (eq! "…to the same model" "shared-model" (:model p)))
    ;; and the name is validated the way every other write validates it
    (check! "the clone is a name /model can type"
            (some? (config/resolve-model-choice "copy-of-parent"))))

  ;; a clone onto a name that exists is an ERROR, not an overwrite
  (let [e (:error (rpc "clone-choice" {:name "parent" :as "parent"}))]
    (check! "cloning onto an existing name is refused" (some? e))
    (eq! "…and the parent is untouched"
         "shared-model" (:model (config/resolve-model-choice "parent"))))

  ;; an unknown source, and a name that cannot be typed
  (check! "cloning an unknown name is refused"
          (some? (:error (rpc "clone-choice" {:name "no-such-row" :as "x"}))))
  (check! "a name /model cannot type is refused"
          (some? (:error (rpc "clone-choice" {:name "parent" :as "1 not typable"}))))

  ;; (a) a clone of a row with NO url: the "this model on my current transport"
  ;;     meaning must survive the clone rather than being pinned to whatever the
  ;;     live transport happens to be.
  (write-config! {:llm {:url "http://localhost:8080/v1" :model "x"}})
  (result-of "save-choice" {:name "bare" :url "" :model "some-model"})
  (let [r (result-of "clone-choice" {:name "bare" :as "bare clone"})]
    (check! "a parent with no url clones to a row with no url"
            (nil? (get-in r [:choice :url]))
            (str "url=" (pr-str (get-in r [:choice :url]))))
    (eq! "…and keeps the parent's model id" "some-model" (get-in r [:choice :model])))

  ;; (b) a clone switches NOTHING. The live session keeps running what it ran.
  ;;     `open` runs in the server's temp HOME, so the row has to be saved there
  ;;     too — that is the same file the server reads, via `reload-config!`.
  (result-of "save-choice" {:name "parent" :url dead :model "shared-model"})
  (let [sid (:id (result-of "open" {:project "clone-probe"}))]
    (result-of "set-model" {:id sid :model "shared-model" :url dead})
    (eq! "the session starts on the parent's name"
         "parent" (:choice (result-of "session" {:id sid})))
    (result-of "clone-choice" {:name "parent" :as "untouched"})
    (eq! "a clone leaves the LIVE session on the name it was running"
         "parent" (:choice (result-of "session" {:id sid})))))

(println)
(if (pos? @fails)
  (do (println (str "model-picker-test: FAILED — " @fails " check(s)"))
      (System/exit 1))
  (do (println "model-picker-test: all checks passed")
      (System/exit 0)))
