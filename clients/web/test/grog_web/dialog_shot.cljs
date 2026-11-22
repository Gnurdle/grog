(ns grog-web.dialog-shot
  "One-off: render the REAL sessions dialog to static HTML so a claim about its
  LAYOUT can be looked at, not believed. Not part of CI, not shipped.

  Why it exists: the complaint is 'too much truncation, impossible to see what is
  going on'. That is a VISUAL property, and no assertion in renderer_test.cljs can
  tell me whether it changed. This renders the actual component through reagent's
  server renderer (the same hiccup the app paints) and writes an html file.

  Run: npx shadow-cljs compile dialog-shot && node target/dialog-shot.js
  (then rasterise target/dialog-shot.html — see scripts/sessions-dialog-shot.sh)"
  ;; grog-web.core IS required: loading it registers every event/subscription and
  ;; the dialog component itself. It is not referenced by name here (see below).
  (:require [clojure.string :as str]
            [re-frame.core :as rf]
            [reagent.dom.server :as rdom-server]
            [grog-web.core]))

(defn- stub! []
  (set! (.-window js/globalThis)
        #js {:grogAPI #js {:call (fn [_ _] (js/Promise.resolve nil))
                           :socketPath (fn [] (js/Promise.resolve "/tmp/grog.sock"))
                           :onNotify (fn [_] nil) :onLogLine (fn [_] nil) :onFocus (fn [_] nil)}
             :localStorage #js {:getItem (fn [_] nil) :setItem (fn [_ _] nil)}}))

(defn- sess [m] (merge {:state "parked" :live? false :host "caney"} m))

(defn- sessions [now]
  [(sess {:id "backup-flow#91dbc221" :project "backup-flow"
          :updated-at (- now (* 47 60 1000))
          :model "deepseek/deepseek-v4.1-flash-1017"
          :model-label "openrouter · deepseek/deepseek-v4.1-flash-1017"
          :messages-count 9 :turns 4
          ;; the LONG text that was being clipped
          :last-user "why does the backup-flow project always lose the model selection and have to be reset?"
          :last-assistant "I found it, and it is not flakiness — it is a stale per-project pin in the manifest. A manifest :model outranks the global default, so a dialog pick could never move it."})
   (sess {:id "backup-flow#ecd06ee5" :project "backup-flow"
          :updated-at (- now (* 3 3600 1000))
          :model "aion-labs/aion-2.0" :model-label "openrouter · aion-labs/aion-2.0"
          :messages-count 0 :turns 0})
   (sess {:id "Morning Brief#aa11" :project "Morning Brief" :state "running" :live? true
          :updated-at (- now 40000)
          :model "deepseek/deepseek-v4.1-flash"
          :model-label "strata:8081 · deepseek-v4.1-flash-colibri"
          :messages-count 3 :turns 1 :trust true
          :last-user "the pecos→thing1→wasabi spill: check whether deploy is still 22 incrementals behind on tier 2, and whether the -c ordering bug in phase-push is still armed"
          :last-assistant "Deploy is 22 incrs behind and the `-c` ordering bug is still live on ruckus."})
   (sess {:id "ECO260036 Empire Composite Encoder#ff" :project "ECO260036 Empire Composite Encoder"
          :state "needs-input" :live? true :updated-at (- now 5000)
          :model "deepseek/deepseek-v4.1-flash" :model-label "openrouter · deepseek/deepseek-v4.1-flash"
          :messages-count 12 :turns 7 :elided? true
          :last-user "which revision of the composite lay-up schedule applies to the aft pressure bulkhead doubler"
          :last-assistant "There are two in the corpus and they disagree; I need you to say which is authoritative."})])

(defn- jar-root []
  "The dir the shot runs from. `process.cwd` is a FUNCTION — `(.-cwd js/process)`
  returns it un-called, which silently produced a stylesheet href of
  `file://function wrappedCwd() {...}` and an unstyled screenshot."
  []
  (let [p (js/require "path")]
    (.resolve p ".")))

;; The seed event belongs to `renderer-test` (deliberately: production carries no
;; test-only hooks), so this standalone build registers its OWN — same shape.
(rf/reg-event-db :dialog-shot/seed
  (fn [_ [_ m]] m))

(defn ^:export -main [& args]
  (stub!)
  (let [expand? (some #{"--expand"} args)
        css (str (jar-root) "/resources/public/css/output.css")
        now (.now js/Date)]
    (rf/dispatch-sync [:init])
    (rf/dispatch-sync [:dialog-shot/seed
                       {:opened? true :home-project "backup-flow"
                        :active "backup-flow#91dbc221" :dialog :sessions
                        :sessions {"backup-flow#91dbc221"
                                   {:id "backup-flow#91dbc221" :project "backup-flow"
                                    :input "" :attachments []}}
                        :session-list (sessions now)}])
    (when expand?
      (rf/dispatch-sync [:session-expand-all (map :id (sessions now))]))
    (let [;; `sessions-dialog` is private, so it is NOT on the ns object under a
          ;; friendly name — but `^:export` on a production fn just to take a
          ;; screenshot would be a test hook in shipped code. Instead the shot
          ;; derives it from the ns object, where shadow keeps the var.
          ;; `sessions-dialog` is private, so it is not reachable by name — but
          ;; CLJS keeps every def (private ones included) on the NAMESPACE object,
          ;; so `find-ns` + the munged name reaches it without putting a test hook
          ;; in shipped code. Try the local name, then the fully-qualified one.
          ;; `find-ns` yields CLJS's Namespace WRAPPER, not the JS object — the
          ;; raw object (where the vars live) is its `-obj`. Using the wrapper
          ;; directly is why an earlier attempt saw zero keys.
          ns-obj (let [n (find-ns 'grog-web.core)
                       o (when n (unchecked-get n "obj"))]
                   (or o (unchecked-get n "obj") n))
          shot-view (or (aget ns-obj "sessions_dialog")
                        (aget ns-obj "grog_web.core.sessions_dialog"))
          _ (when-not shot-view
              (println "ns keys:" (->> (js/Object.keys ns-obj)
                                       (filter #(re-find #"session" %))
                                       vec)))
          body (rdom-server/render-to-static-markup [shot-view])
          html (str "<!doctype html><html><head><meta charset=\"utf-8\">"
                    "<link rel=\"stylesheet\" href=\"file://" css "\">"
                    "<style>body{margin:0;background:#020617;font-family:ui-sans-serif,system-ui,sans-serif;color:#eaf7f8}"
                    ;; the dialog lives in a fixed overlay in the app; promote it so
                    ;; the shot shows the CARD at its real width on the app bg
                    ".shot .fixed{position:static!important;background:transparent!important;padding:18px}"
                    "</style></head><body><div class=\"shot\">" body "</div></body></html>")]
      ;; `target/` is where the other one-off builds land
      (.writeFileSync (js/require "fs") "target/dialog-shot.html" html)
      (println (str "wrote target/dialog-shot.html (" (.-length html) " bytes) expand=" expand?)))))
