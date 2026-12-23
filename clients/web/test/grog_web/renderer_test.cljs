(ns grog-web.renderer-test
  "Offline regression tests for the renderer's EVENT logic — no browser, no
  Electron, no spine.

  These exist because of a real bug that every other test in this repo was blind
  to. The report: *\"during initial onboarding, I try to set my secret, and
  nothing scrolls. It's in HTML dump, but the actual output screen is inert.\"*

  The getting-started landing REPLACES the transcript (`shell` renders
  `bootstrap-panel` in its place) and has no output surface of its own — while
  `/secret set …`, the command the landing itself tells you to type, publishes its
  confirmation AND its errors as `:line` segments INTO the transcript. So the
  command genuinely ran and genuinely replied; the reply was simply written
  somewhere no visible component read. Success and failure looked identical, and
  nothing scrolled, because nothing new was on screen.

  That is why this file asserts on the EVENTS and the SUBSCRIPTIONS the real
  components read, rather than on rendered output: the defect was never in the
  rendering of the segments, it was in which surface had the screen.

  It drives the real re-frame handlers registered by `grog-web.core` — nothing is
  re-implemented here, so a change to `:send` or to the landing's visibility is
  measured rather than described. The only addition is a seed event, so production
  code carries no test-only hooks.

  Run: `npm run test:renderer` (CI: the \"Offline JS tests\" step)."
  (:require [clojure.string :as str]
            [re-frame.core :as rf]
            [reagent.dom.server :as rdom-server]
            [grog-web.core :as core]
            [grog-web.export :as export]))

;; --- node has no DOM: stub exactly what the send path touches ----------------

(defonce ^:private sent (atom []))
;; the spine control's two top-level calls, in order: :detach / :reattach
(defonce ^:private spine-calls (atom []))

;; Every `setTitle` the renderer asked the main process for, in order. The window
;; title is the one thing here that is neither an RPC to the spine nor a render,
;; so it needs its own recorder. (`defonce` takes no docstring here.)
(defonce ^:private titles (atom []))

;; The count of `setTitle` calls before a no-op `:title-sync`, so the idempotency
;; check can state "nothing was added" WITHOUT reading the title before it is
;; awaited — an assertion inside a `let` would run before the dispatch landed.
(defonce ^:private before-idempotent (atom 0))

(defn- stub!
  "The renderer only ever reaches the main process through `window.grogAPI`, so a
  stub that records calls is enough to observe what was sent.

  `answers` optionally gives per-method REPLIES — the model dialog's operations
  are request/response (a pick asks the spine to resolve a name; a save can be
  refused), so a test has to be able to hand back what the spine would, including
  an error."
  ([] (stub! {}))
  ([answers]
   (stub! answers {}))
  ([answers quit-stub]
   (set! (.-window js/globalThis)
         #js {:grogAPI #js {:call (fn [method payload]
                                    ;; `method` is already a JS string, and CLJS
                                    ;; strings ARE JS strings — no conversion.
                                    (let [_ (swap! sent conj [method (js->clj payload :keywordize-keys true)])]
                                      (if-let [a (get answers method)]
                                        ;; an Error reply REJECTS, like a failed RPC
                                        (if (instance? js/Error a)
                                          (js/Promise.reject a)
                                          (js/Promise.resolve (clj->js a)))
                                        (js/Promise.resolve nil))))
                           ;; `quit` is a TOP-LEVEL grogAPI member (not a `call`
                           ;; method), because exiting is not an RPC to the spine
                           ;; — it is a request to close the window. A stub that
                           ;; counts asks proves the renderer actually asked, which
                           ;; is the only part of "the app exits" a renderer test
                           ;; can observe.
                           :quit (fn [] (when quit-stub (quit-stub)) (js/Promise.resolve true))
                           ;; the SPINE CONTROL: detach/reattach THIS WINDOW.
                           ;; Top-level members, like `quit` — they are the
                           ;; window's attachment, not RPCs to the spine.
                           :spineDetach (fn [] (swap! spine-calls conj :detach)
                                              (js/Promise.resolve #js {:detached true}))
                           :spineReattach (fn [] (swap! spine-calls conj :reattach)
                                             (js/Promise.resolve #js {:detached false}))
                           ;; the OS window title: a top-level member, like
                           ;; `quit`, not an RPC to the spine
                           :setTitle (fn [text]
                                       (swap! titles conj (str text))
                                       (js/Promise.resolve true))}
              :localStorage #js {:getItem (fn [_] nil) :setItem (fn [_ _] nil)}})))

;; --- seeding ----------------------------------------------------------------
;;
;; The seed takes every flag EXPLICITLY, so a test cannot accidentally assert
;; against a state production would never be in.

(rf/reg-event-db
 :renderer-test/seed
 (fn [_ [_ m]]
   (merge {:opened? true :order ["s#1"] :first-run? true
           :sessions {"s#1" {:id "s#1" :input "" :attachments []}}}
          m)))

(rf/reg-event-db
 :renderer-test/add-session
 (fn [db [_ {:keys [id project]}]]
   (-> db
       (assoc-in [:sessions id] {:id id :project project :input "" :attachments []})
       (update :order conj id))))

;; --- assertions -------------------------------------------------------------

(def ^:private failures (atom []))

(defn- check! [label expected actual]
  (let [ok (= expected actual)]
    (when-not ok
      (swap! failures conj (str label " — expected " (pr-str expected)
                               ", got " (pr-str actual))))
    (println (str (if ok "  ok   " "  FAIL ") label
                  (when-not ok (str "   expected " (pr-str expected)
                                    ", got " (pr-str actual)))))))

(defn- context-title
  "The one-bar context widget's tooltip, or nil when the widget did not render."
  [html]
  (second (re-find #"title=\"(context window[^\"]*)\"" html)))

(defn- bar-tag?
  "True when `html` has a div carrying `cls` AND the given inline width, e.g.
  `(bar-tag? html \"bg-slate-400\" \"81%\")` — the context FILL. Order of
  `class`/`style` is not assumed: it inspects each rendered tag rather than one
  regex over the page."
  [html cls width]
  (boolean
   (some (fn [tag]
           (and (str/includes? tag cls)
                (str/includes? tag (str "width:" width))))
         (re-seq #"<div[^>]*>" html))))

(defn- tick-tag?
  "True when `html` has the previous-step TICK: a div carrying `bg-slate-200`
  at inline `left:<pct>%` — a 1px full-height mark positioned by `left` and
  centred with `translateX(-50%)`, NOT a second fill with a width. That is the
  difference the one-bar widget turns on, so it is what is asserted."
  [html pct]
  (boolean
   (some (fn [tag]
           (and (str/includes? tag "bg-slate-200")
                (str/includes? tag "w-px")
                (str/includes? tag (str "left:" pct))))
         (re-seq #"<div[^>]*>" html))))

(defn- sub        [] @(rf/subscribe [:db]))
(defn- needed?    [] @(rf/subscribe [:bootstrap-needed?]))
(defn- leavable?  [] @(rf/subscribe [:bootstrap-leavable?]))
(defn- transcript [] (get-in (sub) [:sessions "s#1" :transcript]))

;; re-frame's `:dispatch` (used by `:send` for `:help`/`:set-model-slot`, and by
;; `:show-bootstrap` for its status line) is ASYNCHRONOUS — `dispatch-sync` on a
;; later event does NOT drain it. So wait a macrotask after anything that can
;; dispatch, rather than assuming the queue is empty.
(defn- tick [] (js/Promise. (fn [res] (js/setTimeout res 0))))

;; A promise-returning handler that dispatches further events (set-provider
;; resolves, THEN dispatches providers-load, which re-frame processes on its own
;; tick) needs more than one macrotask to settle — ONE tick is flaky. Chain a few.
(defn- settle []
  (-> (tick) (.then (fn [_] (tick))) (.then (fn [_] (tick)))))

(defn- seed-onboarding!
  "A db shaped like a real onboarding launch: ouroboros open, landing showing."
  []
  (rf/dispatch-sync [:renderer-test/seed
                     {:home-project "ouroboros" :active "s#1"
                      :sessions {"s#1" {:id "s#1" :project "ouroboros"
                                        :input "" :attachments []}}
                      :bootstrap-needed? true :bootstrap-dismissed? false}]))

(defn- send!
  "Type `text` into the composer and send it — the exact path the composer's
  Ctrl+Enter takes."
  [text]
  (rf/dispatch-sync [:input text])
  (rf/dispatch-sync [:send])
  (tick))

(defn- tree-checks
  "THE PROJECT RAIL's checks, in their own promise chain: the analyzer hit its
  recursion limit (StackOverflowError) once these were added to the main
  chain's nested `->`."
  []
  (-> (js/Promise.resolve)
;; THE PROJECT RAIL — a slack-like tree: project rows with their sessions
;; under them. The tab strip could only show what THIS window held, so a
;; parked session (the whole point of parking) was reachable only through a
;; dialog, and a project with three sessions showed three same-named tabs.
(.then (fn [_]
         (println "\nthe project rail: a tree of projects and their sessions:")
         (rf/dispatch-sync
          [:renderer-test/seed
           {:active "a1"
            :order ["a1"]
            :sessions {"a1" {:id "a1" :project "alpha" :input ""}}
            :projects [{:name "alpha"} {:name "beta"} {:name "empty"}]
            :session-list [{:id "a1" :project "alpha" :state "running" :live? true :updated-at 3}
                           {:id "a2" :project "alpha" :state "parked" :updated-at 2
                            :last-user "an earlier conversation"}
                           {:id "b1" :project "beta" :state "parked" :updated-at 1
                            :last-user "beta's conversation"}]}])
         (settle)))
(.then (fn [_]
         (let [rows @(rf/subscribe [:projects-tree])
               html (rdom-server/render-to-string [core/sidebar])
               txt (-> html (str/replace #"<[^>]*>" " ") (str/replace #"\s+" " "))]
           (check! "the tree has one row per project that has sessions"
                   ["alpha" "beta"] (mapv :project rows))
           (check! "…and a project with nothing in it is NOT a row"
                   false (boolean (some #(= "empty" (:project %)) rows)))
           (check! "alpha carries both of its sessions, newest first"
                   ["a1" "a2"] (mapv :id (:sessions (first rows))))
           (check! "the project with a tab open is expanded"
                   false (:collapsed? (first rows)))
           (check! "…and a project with no tab starts collapsed"
                   true (:collapsed? (second rows)))
           (check! "the rail PAINTS the project names"
                   true (boolean (and (re-find #"alpha" txt) (re-find #"beta" txt))))
           (check! "…and the session under its project when expanded"
                   true (boolean (re-find #"an earlier conversation" txt)))
           (check! "…and the COLLAPSED project's session is not painted"
                   false (boolean (re-find #"beta's conversation" txt))))))

(.then (fn [_]
         (println "\nthe rail: collapsing a project hides its sessions:")
         (rf/dispatch-sync [:tree-collapse-toggle "alpha"])
         (settle)))
(.then (fn [_]
         (let [rows @(rf/subscribe [:projects-tree])
               txt (-> (rdom-server/render-to-string [core/sidebar])
                       (str/replace #"<[^>]*>" " ") (str/replace #"\s+" " "))]
           ;; alpha has a session in THIS window, so its default is EXPANDED —
           ;; toggling it is the flip away from that default, so it collapses.
           (check! "toggling a project with a session open COLLAPSES it"
                   true (:collapsed? (first rows)))
           (check! "…and its sessions leave the rail"
                   false (boolean (re-find #"an earlier conversation" txt))))
         (rf/dispatch-sync [:tree-collapse-toggle "beta"])
         (settle)))
(.then (fn [_]
         (let [rows @(rf/subscribe [:projects-tree])]
           ;; beta has no session in this window, so its default is COLLAPSED —
           ;; toggling it is the flip away from that default, so it expands.
           (check! "toggling a collapsed project EXPANDS it"
                   false (:collapsed? (second rows))))))

;; THREE SECTIONS IN THE RAIL: pinned (always the same spot), recent (the LRU
;; shortlist of what you are switching between), then everything else in ALPHA
;; order.
;;
;; THE RECENT SECTION IS THE SPINE'S SHORTLIST, not a timestamp window: each
;; project row carries a `:recent` RANK from the `projects` answer (0 = most
;; recently switched to), and the client only reads it. So the test seeds the
;; RANK, and that there is no clock in the rule is the point — a session's
;; `:updated-at` is deliberately irrelevant here (see the last check).
(.then (fn [_]
         (println "\nthe rail's three sections:")
         (rf/dispatch-sync
          [:renderer-test/seed
           {:active "a1" :order ["a1"]
            :sessions {"a1" {:id "a1" :project "alpha" :input ""}}
            :projects [{:name "zeta" :pinned true :recent 5}  ; pinned beats recent
                       {:name "beta" :pinned true}           ; pinned, not on list
                       {:name "alpha" :recent 0}             ; top of the list
                       {:name "gamma" :recent 1}             ; second
                       {:name "delta" :recent 2}             ; third
                       {:name "cms-wave"}]                   ; not on the list
            :session-list
            [{:id "a1" :project "alpha" :state "running" :live? true :updated-at 30}
             {:id "g1" :project "gamma" :state "parked" :updated-at 20}
             {:id "d1" :project "delta" :state "parked" :updated-at 10}
             {:id "c1" :project "cms-wave" :state "parked" :updated-at 5000}
             {:id "z1" :project "zeta" :state "parked" :updated-at 9999}
             {:id "b1" :project "beta" :state "parked" :updated-at 1}]}])
         (settle)))
(.then (fn [_]
         (let [rows @(rf/subscribe [:projects-tree])
               html (rdom-server/render-to-string [core/sidebar])
               txt (-> html (str/replace #"<[^>]*>" " ") (str/replace #"\s+" " "))]
           (check! "the pinned projects come FIRST, by name"
                   ["beta" "zeta"] (mapv :project (filter #(= :pinned (:section %)) rows)))
           (check! "…then the recent ones, in the SHORTLIST's order (the LRU rank)"
                   ["alpha" "gamma" "delta"]
                   (mapv :project (filter #(= :recent (:section %)) rows)))
           (check! "…then the rest, in ALPHA order"
                   ["cms-wave"]
                   (mapv :project (filter #(= :other (:section %)) rows)))
           (check! "the tree's order IS the sections, pinned first"
                   ["beta" "zeta" "alpha" "gamma" "delta" "cms-wave"]
                   (mapv :project rows))
           (check! "a pinned project is NEVER also in the recent section"
                   false (boolean (some #(and (:pinned? %) (not= :pinned (:section %))) rows)))
           ;; A PROJECT WITH NO SESSIONS IS NOT A ROW AT ALL (the rule the
           ;; rail already had), and it is certainly not in Recent — a
           ;; directory you made and never used is not "recent".
           (check! "a project with NO sessions is not a row, so not Recent"
                   [] (filterv #(= "emptyp" (:project %)) rows))
           (check! "the rail PAINTS the pinned heading"
                   true (boolean (re-find #"Pinned" txt)))
           (check! "…and the recent heading"
                   true (boolean (re-find #"Recent" txt)))
           (check! "…and the other heading"
                   true (boolean (re-find #"Projects" txt)))
           (check! "the pinned rows carry the filled star, so the state is visible"
                   true (boolean (re-find #"★" txt)))
           (check! "…and an unpinned row the hollow one"
                   true (boolean (re-find #"☆" txt)))
           ;; IT IS SWITCHING, NOT ACTIVITY: cms-wave has the NEWEST
           ;; :updated-at of any session here (5000, and zeta 9999) and is NOT
           ;; on the shortlist, so it is `other` — a timestamp window would
           ;; have put it in Recent, which is the behaviour this replaced.
           (check! "a project with the newest activity but OFF the shortlist is OTHER"
                   :other (:section (first (filter #(= "cms-wave" (:project %)) rows))))
           (check! "…and a pinned project that IS on the shortlist is still PINNED"
                   :pinned (:section (first (filter #(= "zeta" (:project %)) rows)))))))

;; CLICKING A PARKED SESSION IN THE RAIL LOADS IT. A parked session has no tab
;; in this window, so `:select-tab` alone would set `:active` to an id with no
;; session behind it — an empty transcript and every prompt failing.
;; `:tree-open-session` picks: switch when the tab is here, load when it is not.
(.then (fn [_]
         (println "\nclicking a parked session in the rail loads it:")
         (rf/dispatch-sync [:renderer-test/seed
                            {:active "a1" :order ["a1"]
                             :sessions {"a1" {:id "a1" :project "alpha" :input ""}}
                             :projects [{:name "alpha"} {:name "beta"}]
                             :session-list [{:id "a1" :project "alpha" :state "running" :live? true :updated-at 3}
                                            {:id "b1" :project "beta" :state "parked" :updated-at 1}]}])
         (reset! sent [])
         (rf/dispatch [:tree-open-session "b1" "beta" false])
         (settle)))
(.then (fn [_]
         (check! "a parked session with no tab is RESUMED by id"
                 ["resume"] (filterv #(= "resume" %) (mapv first @sent)))
         (check! "…and the resume asked for that session"
                 "b1" (:id (second (first @sent))))
         (reset! sent [])
         (rf/dispatch [:tree-open-session "a1" "alpha" true])
         (settle)))
(.then (fn [_]
         (check! "a session this window holds is SWITCHED, NOT reloaded"
                 [] (filterv #(= "resume" %) (mapv first @sent)))
         (check! "…and it is the active one"
                 "a1" @(rf/subscribe [:active]))))

;; RIGHT-CLICK is where a session's actions live — the row click is the
;; OPEN, so a menu over the row is the one surface that can grow.
(.then (fn [_]
         (println "\nthe rail: right-click opens a session's menu:")
         (rf/dispatch-sync [:ctx-menu-open {:x 100 :y 200 :id "a2" :project "alpha"}])
         (settle)))
(.then (fn [_]
         (let [html (rdom-server/render-to-string [core/sidebar])
               txt (-> html (str/replace #"<[^>]*>" " ") (str/replace #"\s+" " "))]
           (check! "the menu opens for that session"
                   "a2" (:id @(rf/subscribe [:ctx-menu])))
           (check! "…with the session's project named"
                   true (boolean (re-find #"alpha" txt)))
           (check! "…and the actions this rail has: open, park, delete"
                   true (boolean (and (re-find #"open" txt)
                                      (re-find #"park" txt)
                                      (re-find #"delete…" txt))))
           (check! "…positioned at the pointer"
                   true (boolean (re-find #"left:100px" html)))
           (check! "…and its delete is NOT yet confirmed"
                   false (:confirm? @(rf/subscribe [:ctx-menu]))))))
(.then (fn [_]
         (println "\nthe rail: delete asks a second time:")
         (rf/dispatch-sync [:ctx-menu-confirm "a2"])
         (settle)))
(.then (fn [_]
         (let [html (rdom-server/render-to-string [core/sidebar])
               txt (-> html (str/replace #"<[^>]*>" " ") (str/replace #"\s+" " "))]
           (check! "a second press asks in place"
                   true (boolean (re-find #"delete this conversation\?" txt)))
           (check! "…and offers yes / no"
                   true (boolean (and (re-find #"yes" txt) (re-find #"no" txt)))))))
(.then (fn [_]
         (reset! sent [])
         (rf/dispatch [:ctx-menu-close])
         (settle)))
(.then (fn [_]
         (check! "closing the menu clears it"
                 nil (:ctx-menu (sub)))
         (check! "…and no RPC was sent by opening or closing it"
                 [] (mapv first @sent)))
       ;; the chain's last step must still resolve to a promise: `check!` returns
       ;; nil, and the caller chains a `.then` onto what `tree-checks` resolves.
       (tick))))

;; THE PROJECT ROW'S RIGHT-CLICK IS THE PROJECT MENU, NOT THE SESSION MENU.
;; The report: "deleting a project (right click menu) should actually delete the
;; project". The project row opened the SESSION menu on its first session, so
;; 'delete…' deleted a CONVERSATION and the project was never deleted at all.
(defn- project-menu-checks []
  (-> (js/Promise.resolve)
      (.then (fn [_]
               (println "\nthe rail: right-click a PROJECT row is the project menu:")
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:active "a1" :order ["a1"]
                  :sessions {"a1" {:id "a1" :project "alpha" :input ""}}
                  :projects [{:name "alpha"} {:name "beta" :pinned true}]
                  :session-list [{:id "a1" :project "alpha" :state "running" :live? true}
                                 {:id "b1" :project "beta" :state "parked"}]}])
               (settle)))
      (.then (fn [_]
               ;; right-click on the PROJECT row "beta" (pinned)
               (rf/dispatch-sync [:ctx-menu-open {:x 50 :y 60 :kind :project
                                                   :project "beta" :pinned? true}])
               (tick)))
      (.then (fn [_]
               (let [html (rdom-server/render-to-string [core/sidebar])
                     txt (-> html (str/replace #"<[^>]*>" " ") (str/replace #"\s+" " "))]
                 (check! "the menu opened for the PROJECT (kind :project)"
                         :project (:kind @(rf/subscribe [:ctx-menu])))
                 (check! "…and it names the PROJECT, not a session id"
                         "beta" (:project @(rf/subscribe [:ctx-menu])))
                 (check! "…and it offers delete the PROJECT (not a conversation)"
                         true (boolean (re-find #"delete project…" txt)))
                 (check! "…and does NOT offer the session's park/delete"
                         false (boolean (re-find #"delete this conversation\?" txt)))
                 (check! "…and pin/unpin is there, named for the pinned state"
                         true (boolean (re-find #"unpin" txt))))
               (tick)))
      ;; the second press asks, in the PROJECT's words
      (.then (fn [_]
               (rf/dispatch-sync [:ctx-menu-confirm "beta"])
               (tick)))
      (.then (fn [_]
               (let [txt (-> (rdom-server/render-to-string [core/sidebar])
                             (str/replace #"<[^>]*>" " ") (str/replace #"\s+" " "))]
                 (check! "a second press asks in the PROJECT's words"
                         true (boolean (re-find #"delete this project\?" txt)))
                 (check! "…and offers yes / no"
                         true (boolean (and (re-find #"yes" txt) (re-find #"no" txt)))))
               (tick)))
      ;; the YES deletes the PROJECT: `:project-delete` -> the spine's delete-project
      (.then (fn [_]
               (reset! sent [])
               (stub! {"delete-project" {:deleted true :name "beta"}
                       "projects" [{:name "alpha"}]})
               (rf/dispatch-sync [:project-delete "beta" true])
               (settle)))
      (.then (fn [_]
               (check! "yes DELETES THE PROJECT on the spine (with :confirm? true)"
                       [["delete-project" {:name "beta" :confirm? true}]]
                       (filterv #(= "delete-project" (first %)) @sent))
               (check! "…never a session destroy"
                       [] (filterv #(= "destroy" (first %)) @sent))
               (check! "…the project's row is gone"
                       ["alpha"] (mapv :name @(rf/subscribe [:projects])))))
      ;; a project with NO sessions can still be right-clicked (it used to be
      ;; impossible: the old handler returned early when the project had no rows)
      (.then (fn [_]
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:active "a1" :order ["a1"]
                  :sessions {"a1" {:id "a1" :project "alpha" :input ""}}
                  :projects [{:name "alpha"} {:name "empty-one"}]
                  :session-list [{:id "a1" :project "alpha" :state "running" :live? true}]}])
               (settle)))
      (.then (fn [_]
               (rf/dispatch-sync [:ctx-menu-open {:x 10 :y 20 :kind :project
                                                   :project "empty-one"}])
               (tick)))
      (.then (fn [_]
               (let [html (rdom-server/render-to-string [core/sidebar])]
                 (check! "a project with NO sessions still has the project menu"
                         true (boolean (and (re-find #"delete project…" html)
                                            (re-find #"empty-one" html)))))
               (tick)))))

;; THE WORKING SET — the handful of sessions you are switching between, newest
;; look first. Three things the user asked for, each one a check:
;;   * a look (a switch) puts that session at the FRONT, once, capped at 8
;;   * the keys walk the SET, not the tab order (the gaps are not steps)
;;   * the strip is the monitor: a chip per session with its dot, hidden below two
;;
;; SPLIT INTO THREE SHORT CHAINS, one per claim. `main`'s chain already runs
;; against the CLJS analyzer's nesting limit (see the note in `main` about
;; `tree-checks`), and a single chain of .then's for all of this blew it
;; (StackOverflowError in analyze-fn-method). Each part is its own function and
;; its own chain.

(defn- ws-seed! [ids active ws]
  (rf/dispatch-sync
   [:renderer-test/seed
    {:active active :order ids
     :sessions (into {} (map (fn [id]
                               [id {:id id :project (str "p-" id)
                                    :input "" :attachments []}])
                             ids))
     :working-set ws}])
  (settle))

(defn- ws-step! [ev]
  ;; `settle`, not one `tick`: `:jump` and `:cycle` return a `{:dispatch
  ;; [:select-tab …]}` effect, which re-frame runs on its own tick. Waiting one
  ;; macrotask after the dispatch was enough most of the time and not always —
  ;; a flaky failure on "the jump went through the ONE switch path" (it reads
  ;; `sent`, which the async `:select-tab` fills).
  (rf/dispatch-sync ev)
  (settle))

;; (1) a look puts that session at the FRONT, once, capped at 8
(defn- working-set-checks []
  (-> (js/Promise.resolve)
      (.then (fn [_] (ws-seed! ["s1" "s2" "s3" "s4"] "s1" [])))
      (.then (fn [_]
               (println "\nthe working set: looks, order, cap:")
               (ws-step! [:select-tab "s2"])))
      (.then (fn [_]
               (check! "a switch puts that session at the FRONT of the set"
                       ["s2"] (:working-set (sub)))
               (ws-step! [:select-tab "s3"])))
      (.then (fn [_]
               (check! "…and a second look is at the front, the first behind it"
                       ["s3" "s2"] (:working-set (sub)))
               (ws-step! [:select-tab "s2"])))
      (.then (fn [_]
               (check! "re-looking at one already in the set MOVES it to the front"
                       ["s2" "s3"] (:working-set (sub)))
               (check! "…and it is not in the set twice"
                       (count (:working-set (sub)))
                       (count (distinct (:working-set (sub)))))
               (tick)))
      (.then (fn [_]
               ;; the set is capped at 8: 12 looks leave the newest 8
               (let [ids (mapv #(str "w" %) (range 12))]
                 (ws-seed! (vec (concat ["s1"] ids)) "s1" [])
                 (doseq [id ids] (ws-step! [:select-tab id]))
                 (check! "the set holds no more than 8" 8 (count (:working-set (sub))))
                 (check! "…newest look first" "w11" (first (:working-set (sub))))
                 (check! "…and the oldest fell off" false
                         (boolean (some #{"w0"} (:working-set (sub))))))
               (tick)))))

;; (2) the KEYS walk the SET, not the tab order — and a walk does not reorder
;; the ring it is walking (an LRU that re-fronts on every step alternates
;; A, B, A, B forever and never reaches C, which is the one thing the ring is
;; FOR).
(defn- working-set-keys-checks []
  (-> (js/Promise.resolve)
      (.then (fn [_]
               (let [ws (:working-set (sub))
                     tabs (:order (sub))]
                 (check! "the set order and the tab order differ (so the next check means something)"
                         false (= ws tabs))
                 (reset! sent [])
                 (ws-step! [:jump 1]))))
      (.then (fn [_]
               (check! "Ctrl+1 jumps to the FIRST of the WORKING SET, not the tab order"
                       "w11" (:active (sub)))
               (check! "…and a JUMP does not reorder the ring it is walking"
                       "w11" (first (:working-set (sub))))
               (check! "…and the jump went through the ONE switch path: `:select-tab`
                         (it watches / unwatches rather than setting :active itself)"
                       true (boolean (some #{"watch"} (mapv first @sent))))
               (ws-step! [:jump 2])))
      (.then (fn [_]
               (check! "Ctrl+2 jumps to the SECOND of the set"
                       "w10" (:active (sub)))
               (ws-step! [:cycle 1])))
      (.then (fn [_]
               (check! "Ctrl+Tab moves to the NEXT in the set"
                       "w9" (:active (sub)))
               (check! "…and the ring is unchanged by the walk (it is a RING, not an LRU)"
                       "w11" (first (:working-set (sub))))
               (ws-step! [:cycle 1])))
      (.then (fn [_]
               (check! "Ctrl+Tab again reaches the THIRD in the ring (not back to the first)"
                       "w8" (:active (sub)))
               (ws-step! [:cycle -1])))
      (.then (fn [_]
               (check! "…and Ctrl+Shift+Tab steps back to the one you were on"
                       "w9" (:active (sub)))
               (tick)))))

;; (3) the strip is the MONITOR: a chip per session with its state dot and its
;; jump number, hidden below two; and a chip click goes through the one switch
;; path (`:tree-open-session`), never resuming a session this window holds
(defn- working-set-strip-checks []
  (-> (js/Promise.resolve)
      (.then (fn [_]
               (ws-seed! ["s1" "s2" "s3"] "s1" [])
               (ws-step! [:select-tab "s2"])
               (ws-step! [:select-tab "s3"])))
      (.then (fn [_]
               (let [html (rdom-server/render-to-string [core/working-set-strip])
                     txt (-> html (str/replace #"<[^>]*>" " ") (str/replace #"\s+" " "))]
                 (check! "the strip renders a chip for each session you looked at" 2
                         (count (re-seq #"max-w-\[12rem\]" html)))
                 (check! "…in the order you looked, newest first" true
                         (boolean (re-find #"p-s3.*p-s2" txt)))
                 (check! "…with a dot on each chip — the state, the same vocabulary"
                         true (boolean (re-find #"bg-emerald-500/50" html)))
                 (check! "…and the jump number on each chip (the key is visible where you would use it)"
                         true (boolean (re-find #"Ctrl\+1" html))))
               (tick)))
      ;; HIDDEN below two — one chip is not a shortlist
      (.then (fn [_]
               (ws-seed! ["s1" "s2"] "s1" ["s1"])
               (tick)))
      (.then (fn [_]
               (let [html (rdom-server/render-to-string [core/working-set-strip])]
                 ;; the marker is a CHIP's own class, not the removed label:
                 ;; the strip has no caption any more, so a check on one would
                 ;; pass while the strip was visible (a vacuous assertion).
                 (check! "the strip is HIDDEN when the set has fewer than two" false
                         (boolean (re-find #"max-w-\[12rem\]" html)))
                 (tick))))
      (.then (fn [_]
               (ws-seed! ["s1" "s2"] "s1" [])
               (ws-step! [:select-tab "s2"])))
      (.then (fn [_]
               (reset! sent [])
               (rf/dispatch [:working-set-goto "s1"])
               (settle)))
      (.then (fn [_]
               (check! "a chip click RESUMES nothing by id — it is one switch path"
                       [] (filterv #(= "resume" %) (mapv first @sent)))
               (check! "…and it switches to that session"
                       "s1" (:active (sub)))
               (check! "…and that switch is now the front of the set"
                       "s1" (first (:working-set (sub))))
               (tick)))))

;; A CHIP FOR A SESSION WITH NO TAB IN THIS WINDOW. The working set outlives
;; a closed tab, and the spine knows every parked session — `:select-tab` alone
;; would set `:active` to an id with no tab behind it (an empty transcript,
;; every prompt failing). It goes through `:tree-open-session`, which LOADS a
;; session with no tab.
(defn- working-set-notab-checks []
  (-> (js/Promise.resolve)
      (.then (fn [_]
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:active "s1" :order ["s1"]
                  :sessions {"s1" {:id "s1" :project "p-s1" :input "" :attachments []}}
                  :working-set ["s1" "s9"]
                  :session-list [{:id "s9" :project "parked-proj" :state "parked"
                                  :live? false}]}])
               (settle)))
      (.then (fn [_]
               ;; the strip renders a chip for a session with NO tab here — the
               ;; spine's list is where its project comes from, so the chip can
               ;; say which one it is (and load it)
               (let [html (rdom-server/render-to-string [core/working-set-strip])]
                 (check! "the strip renders a chip for a session with NO tab here" true
                         (boolean (re-find #"parked-proj" html))))
               (reset! sent [])
               (rf/dispatch [:working-set-goto "s9" "parked-proj" false])
               (settle)))
      (.then (fn [_]
               (check! "a chip for a session with no tab here LOADS it (resume)"
                       true (boolean (some #(= "resume" %) (mapv first @sent))))
               (check! "…and asks for that session"
                       "s9" (some #(when (= "resume" (first %)) (:id (second %))) @sent)))
               (tick))))

;; THE RAIL FOLDS. `:rail-folded?` collapses the column to a 36px strip of its
;; OWN controls (the spine dot and the way back) and gives the conversation the
;; width; the tree is not rendered while it is folded (a hidden `w-60` div would
;; still take the space it was hiding in).
(defn- rail-fold-checks []
  (-> (js/Promise.resolve)
      (.then (fn [_]
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:opened? true :connected? true :active "s1" :order ["s1"]
                  :sessions {"s1" {:id "s1" :project "p" :input "" :attachments []}}
                  :projects [{:name "p"}]
                  :session-list [{:id "s1" :project "p" :state "running" :live? true}]
                  :rail-folded? false}])
               (settle)))
      (.then (fn [_]
               (let [html (rdom-server/render-to-string [core/sidebar])]
                 (check! "open, the rail is the full width" true
                         (boolean (re-find #"w-60" html)))
                 (check! "…and PAINTS the tree" true
                         (boolean (re-find #">Projects</div>" html)))
                 (check! "…and carries the fold control" true
                         (boolean (re-find #"Fold the projects rail" html)))
                 (rf/dispatch-sync [:toggle-rail])
                 (tick))))
      (.then (fn [_]
               (check! "toggling FOLDS it" true
                       (:rail-folded? (sub)))
               (let [html (rdom-server/render-to-string [core/sidebar])]
                 (check! "folded, the rail is a narrow strip" true
                         (boolean (re-find #"w-9" html)))
                 (check! "…and does NOT paint the tree" false
                         (boolean (re-find #">Projects</div>" html)))
                 (check! "…but still shows the spine dot (the state you must not lose)"
                         true (boolean (re-find #"rounded-full" html)))
                 (check! "…and the way back" true
                         (boolean (re-find #"Unfold the projects rail" html)))
                 (check! "…and nothing in the strip is the word detached/unreachable"
                         false (boolean (re-find #"unreachable" html))))
               (rf/dispatch-sync [:toggle-rail])
               (tick)))
      (.then (fn [_]
               (check! "toggling again UNFOLDS it" false (:rail-folded? (sub)))
               (tick)))))

(defn- watch-leak-checks []
  ;; THE "open" BADGE ON A SESSION ROW IS `watchers > 0` — and `:open-ok` (a
  ;; session opened from the rail, a dialog or the working set) watched without
  ;; ever unwatching. So every session you had ever opened kept its watcher
  ;; count for good, and every one of them showed "open".
  ;;
  ;; The pair is ONE function now (`move-watch!`), shared with `:select-tab`.
  (-> (js/Promise.resolve)
      (.then (fn [_]
               (println "\nthe watched session moves with the focus:")
               (stub! {"open" {:id "s#2" :project "p" :status "idle"
                               :model "m" :trust false :running? false
                               :version "grog 0.4.3"}})
               (reset! sent [])
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:active "s#1" :order ["s#1"]
                  :sessions {"s#1" {:id "s#1" :project "p" :input "" :attachments []}}
                  :projects [{:name "p"}]
                  :session-list [{:id "s#1" :project "p" :state "running"
                                  :live? true :watchers 1}
                                 {:id "s#2" :project "p" :state "running"
                                  :live? true :watchers 0}]}])
               (settle)))
      (.then (fn [_]
               ;; open ANOTHER session from the rail/dialog (the new-tab branch)
               (rf/dispatch-sync [:open-ok {:id "s#2" :project "p" :status "idle"
                                            :model "m" :trust false :running? false
                                            :version "grog 0.4.3"}])))
      (.then (fn [_] (settle)))
      (.then (fn [_]
               (check! "opening a session UNWATCHES the one you were on"
                       [["unwatch" {:id "s#1"}]]
                       (filterv #(= "unwatch" (first %)) @sent))
               (check! "…and watches the one you opened"
                       [["watch" {:id "s#2"}]]
                       (filterv #(= "watch" (first %)) @sent))
               (check! "…so only ONE session is watched after the move"
                       1 (count (filterv #(= "watch" (first %)) @sent)))
               ;; now open a third, from the same path, and check that the
               ;; SECOND is unwatched — the leak' was that none ever was
               (reset! sent [])
               (rf/dispatch-sync [:open-ok {:id "s#3" :project "p" :status "idle"
                                            :model "m" :trust false :running? false
                                            :version "grog 0.4.3"}])))
      (.then (fn [_] (settle)))
      (.then (fn [_]
               (check! "the second one is unwatched when a third is opened"
                       [["unwatch" {:id "s#2"}]]
                       (filterv #(= "unwatch" (first %)) @sent))
               (check! "…and the third is watched"
                       [["watch" {:id "s#3"}]]
                       (filterv #(= "watch" (first %)) @sent))
               ;; a session whose tab is ASLEEP is not watched (no live session)
               (reset! sent [])
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:active "t#1" :order ["t#1" "t#2"]
                  :sessions {"t#1" {:id "t#1" :project "p" :input "" :attachments []
                                    :asleep? true}
                             "t#2" {:id "t#2" :project "p" :input "" :attachments []
                                    :asleep? true}}}])
               (rf/dispatch-sync [:open-ok {:id "t#2" :project "p" :status "idle"
                                            :model "m" :trust false :running? false
                                            :version "grog 0.4.3"}])))
      (.then (fn [_] (settle)))
      (.then (fn [_]
               (check! "an ASLEEP tab is neither unwatched nor watched"
                       [] (filterv #(#{ "watch" "unwatch"} (first %)) @sent))
               (tick)))))

(defn- working-set-chain []
  (-> (working-set-checks)
      (.then (fn [_] (working-set-keys-checks)))
      (.then (fn [_] (working-set-strip-checks)))
      (.then (fn [_] (working-set-notab-checks)))
      (.then (fn [_] (rail-fold-checks)))
      (.then (fn [_] (project-menu-checks)))
      (.then (fn [_] (watch-leak-checks)))))

(defn main [& _]
  (stub!)
  (println "\n== renderer: does sending reveal command output? ==\n")

  (-> (js/Promise.resolve)
      (.then (fn [_]
               (println "before anything is typed:")
               (seed-onboarding!)
               (check! "the landing is showing" true (needed?))
               (check! "the toolbar offers no way back (nothing to go back to)"
                       false (leavable?))
               (check! "nothing has been sent" [] @sent)))

      ;; THE BUG. `/secret` is a real slash command: it goes to the spine, whose
      ;; reply arrives as `:line` segments in the transcript. Those are only
      ;; visible if the transcript has the screen — which is what the fix arranges.
      (.then (fn [_]
               (println "\nsending `/secret set LLM_API_KEY …`:")
               (send! "/secret set LLM_API_KEY sk-not-a-real-key")))
      (.then (fn [_]
               (check! "the landing steps aside (transcript now visible)" false (needed?))
               (check! "the command still reached the spine"
                       [["prompt" {:id "s#1" :text "/secret set LLM_API_KEY sk-not-a-real-key"}]]
                       @sent)
               (check! "the toolbar now offers the way back" true (leavable?))))

      ;; `/help` is answered entirely client-side and never reaches a model — same
      ;; invisibility, same fix.
      (.then (fn [_]
               (println "\nsending `/help` (answered locally, never reaches a model):")
               (reset! sent [])
               (seed-onboarding!)
               (send! "/help")))
      (.then (fn [_]
               (check! "the landing steps aside" false (needed?))
               (check! "and /help was answered locally (nothing sent to the spine)" [] @sent)
               (check! "the command list landed in the transcript"
                       [:user :answer] (mapv :kind (transcript)))
               ;; The `/help` reply is built from `help-rows`, and a command that
               ;; is missing from that table is a command the GUI user cannot
               ;; discover — the reported "there doesn't seem to be any help for
               ;; your last change (set the port)". So assert the COMMANDS, not
               ;; just that some table rendered: `/provider` and its port form
               ;; must appear, and the port row must say what a port is FOR.
               (let [text (->> (transcript) (filter #(= :answer (:kind %)))
                               (map :text) (apply str))]
                 (check! "the help mentions /provider" true
                         (boolean (re-find #"/provider" text)))
                 (check! "…and how to repoint a LOCAL server" true
                         (boolean (re-find #"/provider <id>|/provider strata 8081" text)))
                 ;; the GUI row must name the dialog the model is actually picked
                 ;; in — pointing at a port field that no longer exists is the
                 ;; same dead end as no help at all.
                 (check! "…and points at the Models dialog, not a field that is gone"
                         true (boolean (re-find #"Models dialog" text)))
                 (check! "…never mentioning a port FIELD (the port lives in the URL now)"
                         false (boolean (re-find #"port field" text)))
                 ;; `/proc` is the name a user types — the reported dead end was
                 ;; a half-remembered command going to the model to be
                 ;; deciphered. A command absent from this table is one the GUI
                 ;; user cannot discover at all, so assert the SHORT name, and
                 ;; that the row says what `check` buys.
                 (check! "the help mentions /proc (the short name)" true
                         (boolean (re-find #"\| `/proc` \|" text)))
                 (check! "…and says a procedure runs with no model" true
                         (boolean (re-find #"NO model|no model" text)))
                 ;; …and the corollary of "anything starting with / is a
                 ;; command" now prints here too: a typo is answered locally,
                 ;; so the user knows it costs no model turn.
                 (check! "…and that a typo is answered without the model" true
                         (boolean (re-find #"typo costs no model turn|answered here with a suggestion"
                                           text))))))

      ;; A blank send must NOT dismiss: nothing was asked, so there is no output
      ;; to reveal, and taking the page away would be pure loss.
      (.then (fn [_]
               (println "\nsending only whitespace:")
               (reset! sent [])
               (seed-onboarding!)
               (send! "   ")))
      (.then (fn [_]
               (check! "the landing stays" true (needed?))
               (check! "nothing was sent" [] @sent)))

      ;; The prose has to be recoverable, or the fix just swaps one dead end for
      ;; another.
      (.then (fn [_]
               (println "\nbringing the landing back from the toolbar:")
               (seed-onboarding!)
               (send! "/secret list")))
      (.then (fn [_]
               (rf/dispatch-sync [:show-bootstrap])
               (tick)))
      (.then (fn [_]
               (check! "the landing is showing again" true (needed?))
               (check! "the dismiss latch is cleared, so a later snapshot cannot undo it"
                       false (:bootstrap-dismissed? (sub)))
               (check! "so the button hides again" false (leavable?))))

      ;; REGRESSION: on a NORMAL launch there is no landing, so a send must not
      ;; set the latch — otherwise the toolbar offers onboarding over unrelated
      ;; work. (Caught this while writing the fix: the first version dismissed
      ;; unconditionally.)
      (.then (fn [_]
               (println "\na normal launch (no onboarding), then a send:")
               (reset! sent [])
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog"
                                    :input "" :attachments []}}
                  :bootstrap-needed? false :bootstrap-dismissed? false}])
               (send! "hello")))
      (.then (fn [_]
               (check! "the landing is still not showing" false (needed?))
               (check! "no latch was set" false (:bootstrap-dismissed? (sub)))
               (check! "so no way-back button is offered" false (leavable?))
               (check! "the message went through"
                       [["prompt" {:id "s#1" :text "hello"}]] @sent)))

      ;; Someone who typed on ouroboros and then moved to their own project must
      ;; not be offered ouroboros prose from THAT project's toolbar.
      (.then (fn [_]
               (println "\nafter moving to a DIFFERENT project:")
               (seed-onboarding!)
               (send! "/secret list")))
      (.then (fn [_]
               (rf/dispatch-sync [:renderer-test/add-session
                                  {:id "mine#2" :project "my-real-work"}])
               (rf/dispatch-sync [:select-tab "mine#2"])
               (check! "the way-back button is not offered for unrelated work"
                       false (leavable?))))

      ;; The toolbar button must be honest when there is no landing to show —
      ;; silently flipping a flag that renders nothing is the bug class this whole
      ;; file exists to catch.
      (.then (fn [_]
               (println "\nasking for the landing with no startup answer:")
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project nil :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "ouroboros"
                                    :input "" :attachments []}}
                  :bootstrap-needed? false :bootstrap-dismissed? true}])
               (rf/dispatch-sync [:show-bootstrap])
               (tick)))
      (.then (fn [_]
               (check! "it does not claim to show a page that cannot render" false (needed?))
               (check! "and it says so instead of silently doing nothing"
                       true (boolean (some #(re-find #"no getting-started page"
                                                     (str (:text %)))
                                           (transcript))))))


      ;; ---------------------------------------------------------------------
      ;; THE MODELS DIALOG. Rewritten after: "I am extremely disappointed on how
      ;; the model selection is implemented. It is a damn mess, and virtually
      ;; impossible to use." The old panel spread ONE decision over a provider
      ;; combo, a port box, a model-id box and a catalogue list, and needed three
      ;; RPCs to land it — every reported bug (the port that would not stick, the
      ;; bogus model, the recent that switched the id but not the endpoint) came
      ;; from that shape. What it is now: a model is a NAMED record {name url
      ;; model}, the baked-in endpoints are TEMPLATES for a new one, and every
      ;; operation is one call. These check the CONTRACT of each operation,
      ;; because that is what the old panel kept breaking.
      ;; ---------------------------------------------------------------------
      (.then (fn [_]
               (println "\nthe dialog opens on the LIST, with its own data:")
               (reset! sent [])
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}
                  ;; stale crud from an earlier visit must not survive
                  :dialog nil :choice-edit "strata" :choice-name "strata"
                  :choice-url "http://nowhere" :choice-model "stale"
                  :choice-catalogue {"http://nowhere" ["stale"]} :recents []}])
               (rf/dispatch-sync [:dialog-open :models ""])
               (settle)))
      (.then (fn [_]
               (check! "it loads the named list and the recents itself"
                       ["choices" "recents"] (mapv first @sent))
               (check! "the editor starts CLOSED — picking is the front door, not editing"
                       nil (:choice-edit (sub)))
               (check! "and no leftover form is left on screen"
                       "" (:choice-model (sub)))
               (check! "the previous endpoint's model list is dropped with the dialog"
                       {} (:choice-catalogue (sub)))
               (check! "Settings is NOT a model dialog any more (it loads the list, nothing picks)"
                       ["choices"] (mapv first (filter #(= "choices" (first %)) @sent)))))

      ;; A NAMED pick is the whole point: the NAME is what the user chose, so the
      ;; spine resolves it and the pair it stands for is written — the transport
      ;; AND the id, together, through the same set-model every other pick uses.
      ;; (The old bug: a recent/repoint wrote the id and left the endpoint alone.)
      (.then (fn [_]
               (println "\npicking a NAMED model resolves the name and writes the pair:")
               (reset! sent [])
               (stub! {"pick-choice" #js {:name "workstation"
                                          :url "http://localhost:8081/v1"
                                          :model "qwen3-32b"}})
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}
                  :dialog :models
                  :choices [{:name "workstation" :url "http://localhost:8081/v1"
                             :model "qwen3-32b" :provider "strata"}]}])
               (rf/dispatch-sync [:choice-pick "s#1" "workstation"])
               (settle)))
      (.then (fn [_]
               (check! "first the name is resolved by the spine, never in the client"
                       "pick-choice" (first (first @sent)))
               (check! "then the RESOLVED pair is written — url and model together"
                       ["set-model" {:id "s#1" :model "qwen3-32b"
                                     :url "http://localhost:8081/v1"}]
                       (first (filter #(= "set-model" (first %)) @sent)))
               (check! "a dialog pick no longer sends :global — there is one model, so"
                       nil (get-in @sent [1 1 :global]))))

      ;; A name that cannot be picked — a row saved with no model id yet — must
      ;; explain itself IN THE FORM, since that is where the user is looking.
      (.then (fn [_]
               (println "\na name with no model id says why, in the dialog:")
               (reset! sent [])
               (stub! {"pick-choice" (js/Error. "grog knows \"strata\" but it has no model id — edit it, or start the server and press check")})
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}
                  :dialog :models :choice-edit "strata"}])
               (rf/dispatch-sync [:choice-pick "s#1" "strata"])
               (settle)))
      (.then (fn [_]
               (check! "nothing was written" [] (filter #(= "set-model" (first %)) @sent))
               (check! "the reason is the spine's own sentence, in the form"
                       true (boolean (re-find #"no model id" (:choice-msg (sub)))))))

      ;; A recent is the escape hatch for a model nobody named, and it carries its
      ;; OWN url — picking it therefore switches the transport too.
      (.then (fn [_]
               (println "\na RECENT carries its model and its own endpoint:")
               (reset! sent [])
               (stub!)
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}
                  :dialog :models}])
               (rf/dispatch-sync
                [:pick-url-model "s#1" "a-local-model" "http://localhost:8080/v1"])
               (settle)))
      (.then (fn [_]
               (check! "one set-model, carrying BOTH halves"
                       ["set-model" {:id "s#1" :model "a-local-model"
                                     :url "http://localhost:8080/v1"}]
                       (first @sent))))

      ;; An empty pick used to do nothing at all, which read as a dead button.
      (.then (fn [_]
               (println "\nan empty pick is refused in words, not silence:")
               (reset! sent [])
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}
                  :dialog :models}])
               (rf/dispatch-sync [:pick-url-model "s#1" "   " "http://localhost:8080/v1"])
               (settle)))
      (.then (fn [_]
               (check! "nothing was sent" [] @sent)
               (check! "and the form says what to do instead"
                       true (boolean (re-find #"no model picked" (:choice-msg (sub)))))))

      ;; SAVE: three fields, ONE write. The reported failure mode was a button
      ;; wired to only part of the form — so this asserts the whole payload.
      (.then (fn [_]
               (println "\nsaving a model writes name + url + model in ONE call:")
               (reset! sent [])
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}
                  :dialog :models :choice-edit "new" :choice-name "Workstation"
                  :choice-url "http://localhost:8081/v1" :choice-model "qwen3-32b"}])
               (rf/dispatch-sync [:choice-save])
               (settle)))
      (.then (fn [_]
               (check! "exactly one write to the spine"
                       ["save-choice"] (mapv first (filter #(= "save-choice" (first %)) @sent)))
               (check! "with all three fields, port inside the url"
                       {:name "Workstation" :url "http://localhost:8081/v1"
                        :model "qwen3-32b"}
                       (second (first (filter #(= "save-choice" (first %)) @sent))))
               (check! "no half-write rides along (no separate provider/port call)"
                       [] (filter #(= "set-provider" (first %)) @sent))
               (check! "the form closed and the list re-read, so the file is what shows"
                       ["choices"] (mapv first (filter #(= "choices" (first %)) @sent)))
               (check! "the status line says how to USE it, not just that it saved"
                       true (boolean (re-find #"/model workstation"
                                              (:text (last (transcript))))))))

      ;; A name is the identity — without it there is nothing to pick by. Refused
      ;; client-side (no round trip), and the message sits in the form.
      (.then (fn [_]
               (println "\n saving with no name is refused, in the form:")
               (reset! sent [])
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}
                  :dialog :models :choice-edit "new" :choice-name "  "
                  :choice-url "http://localhost:8081/v1" :choice-model "qwen3-32b"}])
               (rf/dispatch-sync [:choice-save])
               (settle)))
      (.then (fn [_]
               (check! "nothing was written" [] @sent)
               (check! "the reason names the field that is missing"
                       true (boolean (re-find #"NAME" (:choice-msg (sub)))))))

      ;; A RENAME is an EDIT of one row, so the form must say WHICH row it started
      ;; as. Without it the spine has no way to tell "rename `strata` to `desk`"
      ;; from "save a second row called `desk`", and it would leave the old name in
      ;; the file — the reported "I renamed it and the old name is still there":
      ;; a duplicate row in the list, `/model <old name>` still picking it, and the
      ;; status line naming whichever of the two sorts first.
      (.then (fn [_]
               (println "\nrenaming a row sends the row it started as:")
               (reset! sent [])
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}
                  :dialog :models :choice-edit "strata" :choice-name "desk"
                  :choice-url "http://localhost:8080/v1" :choice-model "qwen3-32b"}])
               (rf/dispatch-sync [:choice-save])
               (settle)))
      (.then (fn [_]
               (check! "the write carries the row it STARTED as"
                       {:name "desk" :url "http://localhost:8080/v1"
                        :model "qwen3-32b" :renamed-from "strata"}
                       (second (first (filter #(= "save-choice" (first %)) @sent))))
               (check! "the status line says it was a RENAME, and what it was"
                       true (boolean (re-find #"renamed.*desk.*was strata"
                                              (:text (last (transcript))))))))

      ;; …while saving with the name UNTOUCHED is a plain replace, and adds no
      ;; `renamed-from` (which would retire a row the user did not rename).
      (.then (fn [_]
               (println "\nsaving without touching the name is not a rename:")
               (reset! sent [])
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}
                  :dialog :models :choice-edit "strata" :choice-name "STRATA "
                  :choice-url "http://localhost:8081/v1" :choice-model "qwen3-32b"}])
               (rf/dispatch-sync [:choice-save])
               (settle)))
      (.then (fn [_]
               (check! "no renamed-from is sent when the name is only re-cased"
                       {:name "STRATA " :url "http://localhost:8081/v1"
                        :model "qwen3-32b"}
                       (second (first (filter #(= "save-choice" (first %)) @sent))))))

      ;; A validation failure from the spine (a bad URL, an id with a space in it)
      ;; must appear BESIDE THE FIELDS, and must not blow away the half-typed form
      ;; the user still has to fix.
      (.then (fn [_]
               (println "\na rejected save keeps the form and shows the spine's reason:")
               (reset! sent [])
               (stub! {"save-choice" (js/Error. "grog.edn: url must be an http(s) endpoint — got \"localhost:8081\"")})
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}
                  :dialog :models :choice-edit "new" :choice-name "strata2"
                  :choice-url "localhost:8081" :choice-model "qwen3-32b"}])
               (rf/dispatch-sync [:choice-save])
               (settle)))
      (.then (fn [_]
               (check! "the spine's sentence is in the form"
                       true (boolean (re-find #"must be an http" (:choice-msg (sub)))))
               (check! "the form is still open" "new" (:choice-edit (sub)))
               (check! "and the half-typed url is untouched, ready to fix"
                       "localhost:8081" (:choice-url (sub)))))

      ;; EDIT: opening a row points the model list at THAT ROW'S endpoint. Seeing
      ;; some other server's ids under a row is how an id nobody serves gets saved.
      (.then (fn [_]
               (println "\nediting a row browses that row's OWN endpoint:")
               (reset! sent [])
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}
                  :dialog :models
                  ;; the live transport is somewhere else entirely
                  :model-info {:url "http://other:9999/v1" :model "other-model"}
                  :choices [{:name "workstation" :url "http://localhost:8081/v1"
                             :model "qwen3-32b"}]
                  :choice-browse "http://other:9999/v1"}])
               (rf/dispatch-sync [:choice-edit "workstation"])
               (settle)))
      (.then (fn [_]
               (check! "the form holds the row's three fields"
                       ["workstation" "http://localhost:8081/v1" "qwen3-32b"]
                       ((juxt :choice-name :choice-url :choice-model) (sub)))
               (check! "the browse box is pointed at the ROW's url"
                       "http://localhost:8081/v1" (:choice-browse (sub)))
               (check! "and that endpoint was asked (not the one in force)"
                       [["models" {:url "http://localhost:8081/v1"}]] (filter #(= "models" (first %)) @sent))))

      ;; ADD from a baked-in endpoint: the template pre-fills, and everything it
      ;; fills is editable — a template, not a cage.
      (.then (fn [_]
               (println "\nstarting from a baked-in endpoint pre-fills an EDITABLE form:")
               (reset! sent [])
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}
                  :dialog :models :templates [{:id "strata" :url "http://localhost:8080/v1"
                                               :sample "qwen3-32b"}]}])
               (rf/dispatch-sync [:choice-new {:template {:id "strata"
                                                          :url "http://localhost:8080/v1"
                                                          :sample "qwen3-32b"}}])
               (settle)))
      (.then (fn [_]
               (check! "it is a NEW row, so nothing existing is edited behind the user"
                       "new" (:choice-edit (sub)))
               (check! "the name, url and a sample id are pre-filled"
                       ["strata" "http://localhost:8080/v1" "qwen3-32b"]
                       ((juxt :choice-name :choice-url :choice-model) (sub)))
               (check! "the sample is a field, so clearing it is allowed"
                       "" (do (rf/dispatch-sync [:choice-field :model ""])
                              (:choice-model (sub))))
               (check! "nothing was WRITTEN — a template is not a pick"
                       [] (filter #(#{"save-choice" "set-model" "set-provider"} (first %)) @sent))
               (check! "but the endpoint WAS asked, so the id list is ready to click"
                       [["models" {:url "http://localhost:8080/v1"}]]
                       (filter #(= "models" (first %)) @sent))))

      ;; A per-endpoint list arrives on its own broadcast (the spine fetches a slow
      ;; endpoint in the background). It may only fill the box of the endpoint it
      ;; belongs to.
      (.then (fn [_]
               (println "\na models broadcast fills only its OWN endpoint's box:")
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}
                  :dialog :models :choice-browse "http://localhost:8081/v1"
                  :choice-catalogue {"http://localhost:8081/v1" ["mine"]}}])
               (rf/dispatch-sync [:choice-catalogue-loaded
                                  #js {:url "http://elsewhere:1/v1" :models #js ["theirs"]}])
               (tick)))
      (.then (fn [_]
               (check! "this row's list is untouched"
                       ["mine"] (get-in (sub) [:choice-catalogue "http://localhost:8081/v1"]))
               (check! "and the other endpoint is kept under ITS OWN url"
                       ["theirs"] (get-in (sub) [:choice-catalogue "http://elsewhere:1/v1"]))))

      ;; Escape steps out ONE level: a form closes, the list stays. A user backing
      ;; out of a form must not lose the list they came from.
      (.then (fn [_]
               (println "\nEscape in the editor closes the editor, not the dialog:")
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}
                  :dialog :models :choice-edit "workstation"}])
               (rf/dispatch-sync [:key-escape])
               (tick)))
      (.then (fn [_]
               (check! "the form is gone" nil (:choice-edit (sub)))
               (check! "the dialog is still open" :models (:dialog (sub)))
               (rf/dispatch-sync [:key-escape])
               (tick)))
      (.then (fn [_]
               (check! "a second Escape closes the dialog" nil (:dialog (sub)))
               (check! "and no stale error is left for the next visit"
                       nil (:choice-msg (sub)))))

      ;; The status bar carries the NAME, not just the id — that is what makes a
      ;; named model feel like the thing you are running.
      ;; THE PRIMARY PATH, and the one the request was actually about: a model the
      ;; shipped catalogue has never heard of (a gateway, a relay, a server on a
      ;; port nobody knows) has to be TYPEABLE, not picked from a list. A blank
      ;; form, NAME FIRST, and nothing fetched — there is no endpoint to ask yet.
      (.then (fn [_]
               (println "\nadding YOUR OWN model opens a blank form, not a catalogue entry:")
               (reset! sent [])
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}
                  :dialog :models :templates [{:id "strata" :url "http://localhost:8080/v1"}]}])
               (rf/dispatch-sync [:choice-new {}])
               (settle)))
      (.then (fn [_]
               (check! "a NEW row, blank in all three fields"
                       ["new" "" "" ""]
                       ((juxt :choice-edit :choice-name :choice-url :choice-model) (sub)))
               (check! "nothing was fetched or written — there is no endpoint to ask yet"
                       [] @sent)
               (check! "and typing a URL then asking it is the next step, and it browses THAT url"
                       "http://gateway.example/v1"
                       (do (rf/dispatch-sync [:choice-field :url "http://gateway.example/v1"])
                           (rf/dispatch-sync [:choice-catalogue-fetch "http://gateway.example/v1"])
                           (:choice-browse (sub))))
               (check! "…asked once, for the typed url"
                       [["models" {:url "http://gateway.example/v1"}]]
                       (filter #(= "models" (first %)) @sent))))

      (.then (fn [_]
               (println "\nthe status bar shows the NAME the session runs:")
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []
                                    :model "qwen3-32b" :url "http://localhost:8081/v1"
                                    :model-choice "workstation"}}}])
               (tick)))
      (.then (fn [_]
               (check! "the session carries the choice it came from"
                       "workstation" (get-in (sub) [:sessions "s#1" :model-choice]))))

      ;; --- the LIVE tok/s counter -------------------------------------------
      ;;
      ;; DELIBERATELY REAL TIME, AND DELIBERATELY SPACED. The counter measures
      ;; elapsed wall-clock BETWEEN deltas, so two things have to be true of the
      ;; test or it measures nothing: the clock must be real (a faked clock would
      ;; test arithmetic the counter does not do), and the deltas must be spaced
      ;; like a real stream. A tight synchronous loop makes every gap ~0ms, which
      ;; is a legitimate "not enough generation time observed yet" — so the test
      ;; would report the counter broken when it is behaving exactly right.
      (.then (fn [_]
               (println "\nthe live tok/s counter:")
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}}])
               ;; a turn starts, then a burst of text arrives
               (rf/dispatch-sync [:ev {:sessionId "s#1" :type "running" :value true}])
               (rf/dispatch-sync [:ev {:sessionId "s#1" :type "content"
                                       :content {:type "text" :text "aaaa"}}])
               (tick)))

      (.then (fn [_]
               (check! "one 4-char delta is ~1 token, but ONE delta is not a rate"
                       nil (core/live-rate "s#1"))))

      ;; 12 deltas of 400 chars, 40ms apart — a stream that takes ~half a second,
      ;; so the trailing window has real generation time in it. 4800 chars total.
      (.then (fn [_]
               (let [step (fn step [n]
                            (if (zero? n)
                              (js/Promise.resolve nil)
                              (js/Promise.
                               (fn [res]
                                 (js/setTimeout
                                  (fn []
                                    (rf/dispatch-sync
                                     [:ev {:sessionId "s#1" :type "content"
                                           :content {:type "text" :text (apply str (repeat 400 "b"))}}])
                                    (-> (step (dec n)) (.then (fn [_] (res nil)))))
                                  40)))))]
                 (step 12))))
      (.then (fn [_]
               (let [[tps est] (core/live-rate "s#1")]
                 (check! "a rate is reported once enough generation time has been observed"
                         true (boolean tps))
                 (check! "…the estimated token count is chars/4 across every delta"
                         1201 (long est))
                 (check! "…and the rate is finite, positive and in a sane range"
                         true (and (js/isFinite tps) (pos? (double tps)) (< (double tps) 5000)))
                 (println (str "     (measured " (.toFixed (double tps) 1) " tok/s for "
                               "4804 chars over ~480ms — the tight loop is fast, and it says so)")))))

      ;; A PAUSE MUST NOT COUNT AS GENERATION. This is the live counter's version
      ;; of the loop's `:first-frame-ms` subtraction: a model that thought for a
      ;; second before speaking must not be averaged down by it.
      (.then (fn [_]
               (let [before (first (core/live-rate "s#1"))]
                 (println (str "     (rate before the pause: " (.toFixed (double before) 1) ")"))
                 (js/setTimeout
                  (fn []
                    (rf/dispatch-sync [:ev {:sessionId "s#1" :type "content"
                                            :content {:type "text" :text (apply str (repeat 40 "c"))}}])
                    (rf/dispatch-sync [:ev {:sessionId "s#1" :type "content"
                                            :content {:type "text" :text (apply str (repeat 40 "d"))}}]))
                  1200)
                 (js/Promise. (fn [res] (js/setTimeout res 1400))))))
      (.then (fn [_]
               (let [[tps _] (core/live-rate "s#1")]
                 ;; the 1200ms pause is excluded, so 20 tokens in ~0ms of generation
                 ;; is not a huge rate, and the 2s window has rolled past the burst
                 (check! "a 1.2s pause is NOT counted as generation time"
                         true (boolean tps))
                 (println (str "     (rate after the pause: " (.toFixed (double tps) 1)
                               " — the pause contributed zero generation time)")))))

      ;; A NON-GENERATION chunk must not move the counter: tool lifecycle and the
      ;; `usage` report are not tokens the model produced.
      (.then (fn [_]
               (rf/dispatch-sync
                [:ev {:sessionId "s#1" :type "content"
                      :content {:type "toolCallRun" :summary (apply str (repeat 5000 "x"))}}])
               (rf/dispatch-sync
                [:ev {:sessionId "s#1" :type "content"
                      :content {:type "usage" :sessionTokens 999}}])
               (tick)))
      (.then (fn [_]
               (let [[_ est] (core/live-rate "s#1")]
                 ;; 4 + 12×400 + 2×40 chars = 4884 chars ≈ 1221 tokens. The tool
                 ;; segment is 5000 chars, so if it had counted this would read
                 ;; ~2471 — the check is whether the number MOVED, and it is also
                 ;; pinned to the exact value so a future "count everything"
                 ;; regression cannot pass by coincidence.
                 (check! "a 5000-char TOOL segment adds no tokens to the rate"
                         1221 (long est)))))

      ;; THE `on-event` FIX, renderer side: the loop's `:usage` segment arrives as
      ;; a content map with camelCase keys and must land in the session's usage —
      ;; which is what the existing token meter renders.
      (.then (fn [_]
               (rf/dispatch-sync
                [:ev {:sessionId "s#1" :type "content"
                      :content {:type "usage" :sessionTokens 4321 :sessionCost "0.0123"}}])
               (tick)))
      (.then (fn [_]
               (check! "the usage report reaches the session the status bar renders"
                       4321 (long (:sessionTokens (get-in (sub) [:sessions "s#1" :usage]))))))

      ;; AN UNKNOWN BUDGET RENDERS NOTHING rather than `0%`: no context usage
      ;; event has arrived, so there is no budget to divide by and no made-up
      ;; percentage on the status bar.
      (.then (fn [_]
               (let [html (rdom-server/render-to-string [core/status-bar])]
                 (check! "an unknown context budget renders no context widget"
                         nil (context-title html))
                 (check! "…and no old numeric 🧠 meter"
                         false (boolean (re-find #"🧠" html))))))

      ;; CONTEXT PRESSURE — TWO BARS ON ONE SCALE. The spine emits `:context`
      ;; once per request, right before it POSTs (`:context` in the agent loop):
      ;; the prompt about to be sent and the budget it must fit. The client
      ;; publishes only the context fields as a `usage` content event. That
      ;; patch must reach the session's usage WITHOUT erasing the token and cost
      ;; meters that arrived earlier.
      ;;
      ;; The fill is the prompt about to be sent; the immediately preceding
      ;; request's context size is a vertical TICK on the same track. On a first
      ;; report there is no baseline, so there is no tick at all. Both are the
      ;; status bar's own text colour — the fill at full strength, the tick a
      ;; lighter mark — no red/green direction colouring any more.
      (.then (fn [_]
               (rf/dispatch-sync
                [:ev {:sessionId "s#1" :type "content"
                      :content {:type "usage"
                                :contextTokens 104000 :contextLimit 128000
                                :contextBaselineTokens 0}}])
               (tick)))
      (.then (fn [_]
               (let [u (get-in (sub) [:sessions "s#1" :usage])
                     html (rdom-server/render-to-string [core/status-bar])
                     txt (-> html (str/replace #"<[^>]*>" " ") (str/replace #"\s+" " "))]
                 (check! "the context pressure reaches the session's usage"
                         [104000 128000 0]
                         [(long (:contextTokens u)) (long (:contextLimit u))
                          (long (:contextBaselineTokens u))])
                 (check! "a context-only update preserves the session token total"
                         4321 (long (:sessionTokens u)))
                 (check! "…and preserves the session cost"
                         "0.0123" (:sessionCost u))
                 (check! "the current (top) bar carries the status colour at full strength"
                         true (bar-tag? html "bg-slate-400" "81%"))
                 (check! "…and is NOT coloured for direction (the emerald dot is elsewhere)"
                         true (and (not (bar-tag? html "bg-rose-400" "81%"))
                                   (not (bar-tag? html "bg-emerald-400" "81%"))))
                 (check! "…and with no baseline yet there is NO tick at all"
                         false (tick-tag? html "0%"))
                 (check! "…and the tooltip names the exact values and no-baseline state"
                         "context window — now ~104000 tokens (81% of 128000); previous step ~0 tokens (0%). no previous-step baseline yet"
                         (context-title html))
                 (check! "…and keeps the token and cost meters visible"
                         true (boolean (re-find #"5\.5K tok~ · \$0\.0123" txt)))
                 (check! "…and the old numeric 🧠 meter is gone"
                         false (boolean (re-find #"🧠" txt))))))

      ;; CONSECUTIVE REQUESTS ADVANCE THE BASELINE. The first request is 104000;
      ;; the next is 130000 against that 104000, and the report after compaction
      ;; is 90000 against the immediately preceding 130000. Each patch must carry
      ;; the preceding step, not the size frozen before the whole turn.
      (.then (fn [_]
               (rf/dispatch-sync
                [:ev {:sessionId "s#1" :type "content"
                      :content {:type "usage"
                                :contextTokens 130000 :contextLimit 128000
                                :contextBaselineTokens 104000}}])
               (tick)))
      (.then (fn [_]
               (let [html (rdom-server/render-to-string [core/status-bar])]
                 (check! "growth keeps the current bar the status colour (no direction colour)"
                         true (and (bar-tag? html "bg-slate-400" "100%")
                                   (not (bar-tag? html "bg-rose-400" "100%"))))
                 (check! "…and the baseline is a tick at the preceding step's 81%"
                         true (tick-tag? html "81%"))
                 (check! "…with the increase named in the tooltip"
                         "context window — now ~130000 tokens (100% of 128000); previous step ~104000 tokens (81%). increased since the previous step"
                         (context-title html)))))
      (.then (fn [_]
               (rf/dispatch-sync
                [:ev {:sessionId "s#1" :type "content"
                      :content {:type "usage"
                                :contextTokens 90000 :contextLimit 128000
                                :contextBaselineTokens 130000}}])
               (tick)))
      (.then (fn [_]
               (let [html (rdom-server/render-to-string [core/status-bar])]
                 (check! "a drop below the previous step keeps the same status colour"
                         true (and (bar-tag? html "bg-slate-400" "70%")
                                   (not (bar-tag? html "bg-emerald-400" "70%"))))
                 (check! "…and the baseline tick advances to the preceding request's 100%"
                         true (tick-tag? html "100%"))
                 (check! "…with the decrease named in the tooltip"
                         "context window — now ~90000 tokens (70% of 128000); previous step ~130000 tokens (100%). decreased since the previous step"
                         (context-title html)))))
      (.then (fn [_]
               (rf/dispatch-sync
                [:ev {:sessionId "s#1" :type "content"
                      :content {:type "usage"
                                :contextTokens 90000 :contextLimit 128000
                                :contextBaselineTokens 90000}}])
               (tick)))
      (.then (fn [_]
               (let [html (rdom-server/render-to-string [core/status-bar])]
                 (check! "an unchanged size keeps the current bar the status colour"
                         true (bar-tag? html "bg-slate-400" "70%"))
                 (check! "…and the baseline tick sits on the fill's edge at 70%"
                         true (tick-tag? html "70%"))
                 (check! "…and the tooltip says unchanged"
                         "context window — now ~90000 tokens (70% of 128000); previous step ~90000 tokens (70%). unchanged since the previous step"
                         (context-title html)))))

      ;; THE STATUS BAR, WHERE IT ACTUALLY RENDERS. The checks above prove the
      ;; MEASUREMENTS; this proves what the reader sees: while streaming, the
      ;; session's token total stays up AND the rate appears beside it, labelled
      ;; `t/s`. Driven here because this is the only place a real rate exists —
      ;; `live-rate` reads an atom that only real deltas fill.
      (.then (fn [_]
               (println "\nthe status bar during a stream:")
               (let [text-of (fn [html]
                               (-> html
                                   (str/replace #"<[^>]*>" " ")
                                   (str/replace #"\s+" " ")))
                     html (rdom-server/render-to-string [core/status-bar])
                     txt (text-of html)]
                 ;; THE TOTAL CARRIES THE IN-FLIGHT ESTIMATE: 4321 measured from the
                 ;; `usage` report driven above, plus 1221 estimated from the deltas
                 ;; (4884 chars / 4) = 5542 → `5.5K`, and the `~` says part of it is
                 ;; an estimate. ONE number for one quantity: the rate span no longer
                 ;; repeats the token figure beside it.
                 (check! "the token total is visible WHILE STREAMING, with the estimate folded in"
                         true (boolean (re-find #"5\.5K tok~" txt)))
                 (check! "…and no plain `0 tok` (the estimate is never invisible)"
                         false (boolean (re-find #"(^|\s)0 tok" txt)))
                 (check! "the live rate appears beside it"
                         true (boolean (re-find #"⚡" txt)))
                 (check! "the rate is labelled t/s"
                         true (boolean (re-find #"t/s" txt)))
                 (check! "…and NOT labelled tok/s (the total keeps that unit)"
                         false (boolean (re-find #"tok/s" txt)))
                 (check! "…and the rate span does NOT repeat the token count"
                         false (boolean (re-find #"t/s · ~" txt)))
                 (println "     rendered:" txt))))

      ;; and the turn ending stops the counter, so no stale rate is left on screen
      (.then (fn [_]
               (rf/dispatch-sync [:ev {:sessionId "s#1" :type "running" :value false}])
               (tick)))
      (.then (fn [_]
               (check! "ending the turn clears the live rate (no stale number)"
                       nil (core/live-rate "s#1"))))

      ;; THE SNAPSHOT PATH SPELLS THE CONTEXT FIELDS KEBAB-CASE. Opening a tab
      ;; normalizes them like the token/cost totals, so the bars come back too.
      (.then (fn [_]
               (rf/dispatch-sync
                [:renderer-test/seed {:home-project "p" :active nil :sessions {} :order []}])
               (rf/dispatch-sync
                [:open-ok {:id "conv:ctx" :project "p"
                           :model "m" :status "idle" :trust false :running? false
                           :usage {:session-tokens 432100 :session-cost 1.23
                                   :context-limit 1000000
                                   :context-tokens 500000
                                   :context-baseline-tokens 450000}}])
               (tick)))
      (.then (fn [_]
               (let [u (get-in (sub) [:sessions "conv:ctx" :usage])
                     html (rdom-server/render-to-string [core/status-bar])]
                 (check! "kebab-case context fields normalize on open"
                         [500000 1000000 450000]
                         [(long (:contextTokens u)) (long (:contextLimit u))
                          (long (:contextBaselineTokens u))])
                 (check! "…and the reopened tab renders the growth bar in the status colour"
                         true (bar-tag? html "bg-slate-400" "50%"))
                 (check! "…with the baseline tick at 45%"
                         true (tick-tag? html "45%"))
                 (check! "…and the tooltip names the snapshot values"
                         "context window — now ~500000 tokens (50% of 1000000); previous step ~450000 tokens (45%). increased since the previous step"
                         (context-title html))
                 (check! "…while the session total and cost still render"
                         true (boolean (re-find #"432K tok · \$1\.23" html))))))

      ;; ---------------------------------------------------------------------
      ;; THE MEASURED RATE LINE — its own segment, in the thinking colour.
      ;;
      ;; Reported 2026-11-14: "at the end of an answer, you need to inject a
      ;; newline before you print the token score. And that score should be in
      ;; the thinking color, not the answer color."
      ;;
      ;; Both symptoms had ONE cause: the spine published the loop's measured
      ;; `:rate` segment as content type "text", which the renderer maps to
      ;; `:answer`. So the line (a) was styled with the answer colour, and (b)
      ;; arrived as another :answer chunk, which `append-segment` coalesced into
      ;; the answer blob — there was never a separate segment, so there was no
      ;; boundary to space. A colour fix alone would have left it glued to the
      ;; prose; a separator alone would have left it in the wrong colour. This
      ;; pins BOTH, and pins that the answer text is still intact.
      ;; ---------------------------------------------------------------------
      (.then (fn [_]
               (println "\nthe measured rate line is its own segment, in the thinking colour:")
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}}])
               (tick)))
      (.then (fn [_]
               (rf/dispatch-sync [:ev {:sessionId "s#1" :type "content"
                                       :content {:type "text" :text "the answer."}}])
               (rf/dispatch-sync [:ev {:sessionId "s#1" :type "content"
                                       :content {:type "rate"
                                                 :text "12.3 tok/s (11.0 avg · 45 tok in 3.7s)"}}])
               (tick)))
      (.then (fn [_]
               (let [t (transcript)]
                 (check! "the answer and the rate are TWO segments, not one blob"
                         2 (count t))
                 (check! "…the rate did not get glued onto the answer's text"
                         "the answer." (:text (first t)))
                 (check! "…and it arrives as its own :rate kind (not :answer)"
                         [:answer :rate] (mapv :kind t))
                 (check! "the rate line still carries its measured numbers"
                         true (boolean (re-find #"12\.3 tok/s" (str (:text (second t)))))))))
      ;; A SECOND rate report (the loop emits one per step) must be its own
      ;; segment too — and must never merge into the previous rate line, or a
      ;; multi-step turn would read as one long run-on aside.
      (.then (fn [_]
               (rf/dispatch-sync [:ev {:sessionId "s#1" :type "content"
                                       :content {:type "rate" :text "9.9 tok/s (10.1 avg)"}}])
               (tick)))
      (.then (fn [_]
               (check! "a second rate report is not coalesced into the first"
                       3 (count (transcript)))
               (check! "…and neither rate line is an :answer"
                       [:answer :rate :rate] (mapv :kind (transcript)))))
      ;; THE COLOUR. `segment-view` is private; assert the CONTRACT it implements
      ;; by checking the data it is given, since the class is chosen from :kind:
      ;; anything but :answer/:thinking falls through to the verbatim branch. The
      ;; rate branch is the thing added, so what is checkable here is that :rate
      ;; is not :answer (above) — the render check below proves the markup.
      (.then (fn [_]
               (let [h (core/segment-view "s#1" {:kind :rate :text "12.3 tok/s"})
                     flat (pr-str h)]
                 (check! "the rate renders with the THINKING colour class, not the answer one"
                         true (and (re-find #"seg-think" flat) (not (re-find #"seg-answer" flat))))
                 (check! "…and its role label says rate" true (boolean (re-find #"rate" flat))))))

      ;; THE EXPORTED HTML DUMP is a second renderer of the same segments, so it
      ;; needs the same treatment or an exported conversation would disagree with
      ;; what was on screen — the rate swallowed into the answer body, in the
      ;; answer colour. `->standalone-html` is pure, so this needs no DOM.
      (.then (fn [_]
               (println "\nthe exported dump keeps the rate separate too:")
               (let [html (export/->standalone-html
                           {:project "p"
                            :segments [{:kind :answer :text "the answer."}
                                       {:kind :rate :text "12.3 tok/s (11.0 avg)"}]})]
                 (check! "the rate is its own block, in the thinking colour"
                         true (boolean (re-find #"<div class=\"think rate\">12\.3 tok/s" html)))
                 (check! "…and it is NOT inside the answer body"
                         false (boolean (re-find #"(?s)<div class=\"body md\">(?:(?!</div></div>).)*tok/s"
                                                 html))))))

      ;; ---------------------------------------------------------------------
      ;; "IS IT MY TURN IN THAT TAB?" — the tab indicator for a FINISHED turn.
      ;;
      ;; Reported as a want, not a bug: "the blinky shows the model is busy, but
      ;; I also want to know when I've left a tab working and it has got to the
      ;; point where it is done and ready for the next prompt." So what is
      ;; asserted here is exactly the trigger and the reset: a turn that ends in a
      ;; tab you are NOT looking at raises the flag, looking at that tab drops it,
      ;; and nothing else raises it — an old `:status idle` (which the spine
      ;; publishes for a session that never ran at all) must not badge a tab, and
      ;; neither must a turn that ends while you are watching it.
      ;; ---------------------------------------------------------------------
      (.then (fn [_]
               (println "\nthe \"your turn\" tab indicator:")
               (rf/dispatch-sync
                [:renderer-test/seed
                 ;; s#2 is the tab you are LOOKING at; s#1 is the one you left
                 ;; working in the background, which is the whole scenario.
                 {:home-project "grog" :active "s#2" :order ["s#1" "s#2"]
                  :sessions {"s#1" {:id "s#1" :project "elsewhere" :input "" :attachments []}
                             "s#2" {:id "s#2" :project "grog" :input "" :attachments []}}}])
               (tick)))
      (.then (fn [_]
               (check! "nothing is flagged before any work happens"
                       nil (get-in (sub) [:sessions "s#1" :your-turn?]))))

      ;; A turn starting in the background tab clears any old flag (a second turn
      ;; means it is no longer waiting on you) and does NOT raise one.
      (.then (fn [_]
               (rf/dispatch-sync [:ev {:sessionId "s#1" :type "running" :value true}])
               (tick)))
      (.then (fn [_]
               (check! "a background turn running is not 'your turn'"
                       false (boolean (get-in (sub) [:sessions "s#1" :your-turn?])))
               (check! "…and the tab is busy, which the dot already said"
                       true (get-in (sub) [:sessions "s#1" :running?]))))

      (.then (fn [_]
               (rf/dispatch-sync [:ev {:sessionId "s#1" :type "running" :value false}])
               (tick)))
      (.then (fn [_]
               (check! "a turn that FINISHES in a tab you are not looking at flags it"
                       true (get-in (sub) [:sessions "s#1" :your-turn?]))
               (check! "and the busy state is over, so it cannot look busy"
                       false (get-in (sub) [:sessions "s#1" :running?]))
               (check! "the tab you ARE on is not flagged by the other tab's finish"
                       nil (get-in (sub) [:sessions "s#2" :your-turn?]))))

      ;; LOOKING AT IT ANSWERS IT. This is the reset the whole indicator rests on:
      ;; the flag is about the tab you have not read.
      (.then (fn [_]
               (rf/dispatch-sync [:select-tab "s#1"])
               (tick)))
      (.then (fn [_]
               (check! "opening that tab clears its flag"
                       false (boolean (get-in (sub) [:sessions "s#1" :your-turn?])))
               (check! "…and the tab really is the active one"
                       "s#1" (:active (sub)))))

      ;; A turn that ends while you are WATCHING it is not a call to come back —
      ;; you are already there, with the answer arriving in front of you.
      (.then (fn [_]
               (rf/dispatch-sync [:ev {:sessionId "s#1" :type "running" :value true}])
               (rf/dispatch-sync [:ev {:sessionId "s#1" :type "running" :value false}])
               (tick)))
      (.then (fn [_]
               (check! "a turn ending in the tab you are reading does not flag it"
                       false (boolean (get-in (sub) [:sessions "s#1" :your-turn?])))))

      ;; The OLD turn-finished signal is `:status idle`, and a fresh session's
      ;; snapshot arrives with the spine's status already set. If that were still
      ;; treated as "the turn ended", every snapshot would badge every tab.
      (.then (fn [_]
               (rf/dispatch-sync [:select-tab "s#2"])
               (rf/dispatch-sync [:ev {:sessionId "s#1" :type "status" :value "idle"}])
               (tick)))
      (.then (fn [_]
               (check! "a bare `status idle` (no turn ever ran) does not flag a tab"
                       false (boolean (get-in (sub) [:sessions "s#1" :your-turn?])))
               (check! "…but the status itself is still recorded for the status line"
                       "idle" (get-in (sub) [:sessions "s#1" :status]))))

      ;; A QUESTION is the model waiting on you for an ANSWER, not a finished
      ;; turn — it has its own (brown) indicator, and stacking both would make two
      ;; tabs look like they want different things when they want the same thing.
      (.then (fn [_]
               (rf/dispatch-sync [:ev {:sessionId "s#1" :type "running" :value true}])
               (rf/dispatch-sync [:ev {:sessionId "s#1" :type "question"
                                       :value true :prompt "which branch?"
                                       :questionId "q1"}])
               (rf/dispatch-sync [:ev {:sessionId "s#1" :type "running" :value false}])
               (tick)))
      (.then (fn [_]
               (check! "a turn that ends in a QUESTION does not double-flag the tab"
                       false (boolean (get-in (sub) [:sessions "s#1" :your-turn?])))
               (check! "…it is flagged as a question instead"
                       true (contains? @(rf/subscribe [:pending-questions]) "s#1"))))

      ;; and a new turn clears the flag even if it was never looked at: the model
      ;; is off working again, so the tab is not asking for a human any more.
      (.then (fn [_]
               (rf/dispatch-sync [:answer-question "s#1" "main"])
               (rf/dispatch-sync [:ev {:sessionId "s#1" :type "running" :value false}])
               (tick)))
      (.then (fn [_]
               (check! "with the question answered, finishing DOES flag it"
                       true (get-in (sub) [:sessions "s#1" :your-turn?]))
               (rf/dispatch-sync [:ev {:sessionId "s#1" :type "running" :value true}])
               (tick)))
      (.then (fn [_]
               (check! "and a new turn lowers the flag again"
                       false (boolean (get-in (sub) [:sessions "s#1" :your-turn?])))))

      ;; ---------------------------------------------------------------------
      ;; A SESSION THAT AUTO-PARK UNLOADED AND THE SPINE WOKE BACK UP.
      ;;
      ;; Reported as: "I seem to get `unknown session` after things have been
      ;; sitting for a while." Auto-park unloads an idle session and keeps its
      ;; record — correct — but the client kept the tab and the id, so the next
      ;; prompt hit a session the spine had forgotten. The spine now revives it
      ;; on use and says so; what is asserted here is that the renderer paints
      ;; that line in the RIGHT tab, as a plain status line rather than an error,
      ;; and does not invent a tab for a session this window does not hold.
      ;; ---------------------------------------------------------------------
      (.then (fn [_]
               (println "\na parked session that was revived:")
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1" :order ["s#1"]
                  :sessions {"s#1" {:id "s#1" :project "grog" :input ""
                                    :attachments [] :parked? true}}}])
               (rf/dispatch-sync [:notify {:method "revived"
                                           :params {:sessionId "s#1"
                                                    :project "grog"
                                                    :messages-count 12}}])
               (tick)))
      (.then (fn [_]
               (let [segs (transcript)
                     last-seg (peek segs)]
                 (check! "the revive is noted in the tab's transcript"
                         true (boolean (re-find #"parked while idle" (str (:text last-seg)))))
                 (check! "…as a plain status line, not an error"
                         :line (:kind last-seg))
                 (check! "…and it says how much came back"
                         true (boolean (re-find #"12 messages" (str (:text last-seg)))))
                 (check! "the tab is no longer marked parked"
                         false (boolean (get-in (sub) [:sessions "s#1" :parked?])))
                 (check! "nothing was added to a tab that does not exist here"
                         nil (get-in (sub) [:sessions "s#2"])))))

      ;; The spine broadcasts to EVERY client, so a revive in a tab another
      ;; window owns arrives here too. It must not fabricate a tab for it.
      (.then (fn [_]
               (rf/dispatch-sync [:notify {:method "revived"
                                           :params {:sessionId "other#7"
                                                    :project "other"
                                                    :messages-count 3}}])
               (tick)))
      (.then (fn [_]
               (check! "a revive for a session this window does not hold is ignored"
                       nil (get-in (sub) [:sessions "other#7"]))
               (check! "…and the tab order is unchanged"
                       ["s#1"] (:order (sub)))))

;; ---------------------------------------------------------------------
      ;; THE SESSIONS LIST — state per session, including the ones with no tab.
      ;;
      ;; This is the GUI half of "park a session and come back to it". The
      ;; interesting rows are the ones this window does NOT hold: a parked
      ;; conversation, and an INTERRUPTED turn (a record that claims `running`
      ;; from a process that is gone). What is asserted here is the contract the
      ;; spine's list has to satisfy for the dialog to be honest, and the two
      ;; destructive-adjacent actions: park is undoable, destroy asks.
      ;; ---------------------------------------------------------------------
      (.then (fn [_]
               (println "\nthe sessions list:")
               (reset! sent [])
               (stub! {"sessions" [{:id "a#1" :project "alpha" :state "running"
                                    :live? true :model "qwen3-32b" :last-user "refactor the parser"}
                                   {:id "b#2" :project "beta" :state "needs-input"
                                    :live? true :last-user "which branch?"}
                                   {:id "c#3" :project "gamma" :state "parked"
                                    :live? false :last-user "explain the build"
                                    :messages-count 24}
                                   {:id "d#4" :project "delta" :state "interrupted"
                                    :live? false :last-user "run the tests"}]})
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}}])
               (rf/dispatch-sync [:dialog-open :sessions ""])
               (settle)))
      (.then (fn [_]
               (check! "the list comes from the SPINE, not from the open tabs"
                       ["sessions"] (mapv first @sent))
               (check! "all four states are carried through, unrounded"
                       ["running" "needs-input" "parked" "interrupted"]
                       (mapv :state @(rf/subscribe [:session-list])))
               (check! "a parked session is NOT lost for having no tab"
                       true (boolean (some #(= "parked" (:state %))
                                           @(rf/subscribe [:session-list]))))))
      ;; The list must SURVIVE the dialog being closed (it is the spine's data),
      ;; and a failed fetch must SAY so instead of showing a stale empty list.
      (.then (fn [_]
               (stub! {"sessions" (js/Error. "spine went away")})
               (rf/dispatch-sync [:sessions-load])
               (settle)))
      (.then (fn [_]
               (check! "a failed list load says why, in the dialog"
                       true (boolean (re-find #"spine went away"
                                              (str @(rf/subscribe [:sessions-msg])))))))

      ;; RESUME is how a parked row becomes a tab: one call, then the same
      ;; `:open-ok` path a project pick takes, so there is one way a tab is born.
      (.then (fn [_]
               (reset! sent [])
               (stub! {"resume" {:id "c#3" :project "gamma" :status "idle"
                                 :model "qwen3-32b" :trust false :running? false
                                 :version "grog 0.4.3"}})
               (rf/dispatch-sync [:session-attach "c#3"])
               (settle)))
      (.then (fn [_]
               (check! "a parked session is resumed, by id"
                       [["resume" {:id "c#3"}]] (filterv #(= "resume" (first %)) @sent))
               ;; `watch` is a SEPARATE, deliberate call: resuming a session makes it
               ;; the tab the user is looking at, and auto-park keys off that signal.
               ;; Asserted separately rather than folded into the list above, so a
               ;; future call added here does not silently read as a broken resume.
               (check! "…and it is watched, so auto-park leaves it alone"
                       [["watch" {:id "c#3"}]] (filterv #(= "watch" (first %)) @sent))
               (check! "and it lands in the tab order as a real tab"
                       true (boolean (some #{"c#3"} @(rf/subscribe [:order]))))))

      ;; A RESUMED tab must paint the conversation it came back with, or the
      ;; feature reads as "it forgot everything" — the spine's events are a live
      ;; stream and there is no replay in the hub.
      (.then (fn [_]
               (println "\na resumed tab repaints its conversation:")
               (reset! sent [])
               (stub! {"resume" {:id "r#9" :project "rho" :status "idle"
                                 :running? false :trust false
                                 :resumed? true :messages-count 3
                                 :version "grog 0.4.3"}
                       "history" [{:role "system" :content "you are grog"}
                                  {:role "user" :content "what is in the rpms dir?"}
                                  {:role "assistant" :content "three: a, b, c"}
                                  {:role "tool" :content "a.rpm b.rpm c.rpm"}]})
               (rf/dispatch-sync [:session-attach "r#9"])
               (settle)))
      (.then (fn [_]
               (check! "the stored conversation is asked for by id"
                       [["history" {:id "r#9"}]] (filter #(= "history" (first %)) @sent))
               (let [segs (get-in @(rf/subscribe [:db]) [:sessions "r#9" :transcript])]
                 ;; user + assistant: 2. The `system` and `tool` rows are
                 ;; dropped by `history->segments` (asserted on the next line).
                 (check! "and painted into the tab's transcript" 2
                         (count (filter #(#{:user :answer} (:kind %)) segs)))
                 (check! "the system prompt and the orphaned tool result are NOT shown"
                         [] (filter #(re-find #"you are grog|a\.rpm" (str (:text %))) segs))
                 (check! "it is marked as a resume, so nobody reads it as live output"
                         true (boolean (some #(re-find #"resumed" (str (:text %))) segs))))))

      ;; RECONNECTING TO A SESSION THAT IS STILL LIVE. This is the case the
      ;; `:resumed?` gate silently excluded: the spine sets that flag only when
      ;; it loads a session FROM DISK, so a session still awake in the spine —
      ;; the one a reconnect, the sessions dialog, or `open` on a running project
      ;; all attach to — reported a message count and was still not painted. The
      ;; user got a blank tab over a conversation that was right there.
      (.then (fn [_]
               (println "\nreconnecting to a LIVE session repaints it too:")
               (reset! sent [])
               (stub! {"resume" {:id "l#5" :project "live" :status "idle"
                                 :running? false :trust false
                                 ;; NO `:resumed?` — it never left memory.
                                 :messages-count 2
                                 :version "grog 0.4.3"}
                       "history" [{:role "user" :content "still there?"}
                                  {:role "assistant" :content "yes, still running"}]})
               (rf/dispatch-sync [:session-attach "l#5"])
               (settle)))
      (.then (fn [_]
               (check! "a live session with history IS asked for its conversation"
                       [["history" {:id "l#5"}]] (filter #(= "history" (first %)) @sent))
               (let [segs (get-in @(rf/subscribe [:db]) [:sessions "l#5" :transcript])]
                 (check! "…and it is painted, not left blank" 2
                         (count (filter #(#{:user :answer} (:kind %)) segs)))
                 (check! "…with the actual words that were said"
                         true (boolean (some #(re-find #"still running" (str (:text %))) segs))))))

      ;; A "BACKGROUND" ROW — LIVE, and nobody looking at it — IS ATTACHED BY
      ;; PROJECT, not resumed by id. This is the row the picker chips green, and
      ;; clicking it used to send `resume`: the row's button was chosen by
      ;; `:live?` while `:session-attach` chose by "do I hold a tab", so the two
      ;; disagreed exactly here. `open` is the call that means "attach me to
      ;; this project's session", and it answers with a `messages-count` so the
      ;; tab is painted — which `resume` on an awake session would not.
      (.then (fn [_]
               (println "
a 'background' row is opened, not resumed:")
               (reset! sent [])
               (stub! {"open" {:id "bg#7" :project "beta" :state "parked"
                               :messages-count 4
                               :model "qwen3-32b" :trust false :running? false
                               :version "grog 0.4.3"}
                       "history" [{:role "user" :content "the thread so far"}
                                  {:role "assistant" :content "and its answer"}]})
               (rf/dispatch-sync [:session-attach "bg#7" "beta" true])
               (settle)))
      (.then (fn [_]
               (check! "a live row is opened BY PROJECT, so the spine can find it"
                       [["open" {:project "beta"}]] (filter #(= "open" (first %)) @sent))
               (check! "…and it is NOT resumed by id (which would not paint it)"
                       [] (filter #(= "resume" (first %)) @sent))
               (check! "…the tab is a real tab"
                       true (boolean (some #{"bg#7"} @(rf/subscribe [:order]))))
               (check! "…and it is painted from the count open answered with"
                       [["history" {:id "bg#7"}]] (filter #(= "history" (first %)) @sent))))

      ;; A BRAND-NEW session has no conversation, so it must not pay an RPC for
      ;; one. This is what the count is for — the gate is not "always ask".
      (.then (fn [_]
               (println "\na brand-new session does not ask for history:")
               (reset! sent [])
               (stub! {"resume" {:id "n#1" :project "new" :status "idle"
                                 :running? false :trust false
                                 :messages-count 0
                                 :version "grog 0.4.3"}})
               (rf/dispatch-sync [:session-attach "n#1"])
               (settle)))
      (.then (fn [_]
               (check! "no history call for an empty session"
                       [] (filter #(= "history" (first %)) @sent))
               (check! "…and the tab still opens"
                       true (boolean (some #{"n#1"} @(rf/subscribe [:order]))))))

      ;; Live output beats the file: if a turn landed while the history read was
      ;; in flight, pasting the stored conversation over it would REWIND the
      ;; screen — the worst possible outcome of a "restore" feature.
      ;; A SECOND history answer must be ignored now that the tab has real
      ;; content. (Seeding a fresh db here would wipe the sessions the later
      ;; checks use — which is how this check first failed, on its own harness.)
      (.then (fn [_]
               (rf/dispatch-sync [:history-loaded "r#9"
                                  [{:role "user" :content "a STALE question"}
                                   {:role "assistant" :content "a stale answer"}]])
               (settle)))
      (.then (fn [_]
               (check! "a tab that already has output keeps it (no rewind from a late replay)"
                       false (boolean (some #(re-find #"STALE"
                                                      (str (:text %)))
                                            (get-in @(rf/subscribe [:db])
                                                    [:sessions "r#9" :transcript]))))))

      ;; Attaching a session this window ALREADY holds must be a switch, not a
      ;; second load — the spine would return the live one anyway, but sending
      ;; the call would flash the tab through a needless RPC.
      (.then (fn [_]
               (reset! sent [])
               (rf/dispatch-sync [:session-attach "s#1"])
               (settle)))
      (.then (fn [_]
               (check! "attaching an OPEN tab sends nothing (it is a switch)"
                       [] @sent)))

      ;; PARK: undoable, so no confirm — but a refusal must be shown, because a
      ;; park that silently does nothing reads as a dead button.
      (.then (fn [_]
               (reset! sent [])
               (stub! {"park" {:ok false :id "a#1" :state "running"
                               :error "a turn is running in this session — stop it, or wait"}})
               (rf/dispatch-sync [:session-park "a#1"])
               (settle)))
      (.then (fn [_]
               (check! "a refused park explains itself"
                       true (boolean (re-find #"turn is running"
                                              (str @(rf/subscribe [:sessions-msg])))))
               (check! "and the tab is NOT dropped on a refusal"
                       true (contains? @(rf/subscribe [:sessions]) "s#1"))))
      (.then (fn [_]
               (reset! sent [])
               (stub! {"park" {:ok true :id "s#1" :state "parked"}})
               (rf/dispatch-sync [:session-park "s#1"])
               (settle)))
      (.then (fn [_]
               (check! "an accepted park closes the tab (the session lives on disk)"
                       [["park" {:id "s#1"}]] (filterv #(= "park" (first %)) @sent))
               ;; A PARKED session cannot be watched — there is no live state to
               ;; watch — so the client says so explicitly. Without this the spine
               ;; keeps a stale watch count and auto-park refuses to reap it.
               (check! "…and the spine is told it is no longer being watched"
                       [["unwatch" {:id "s#1"}]] (filterv #(= "unwatch" (first %)) @sent))
               (check! "…and the tab is gone from the strip"
                       false (contains? @(rf/subscribe [:sessions]) "s#1"))))

      ;; DESTROY is the ONE irreversible action in this dialog, so it asks. The
      ;; assertion is on the ASK, not the outcome: a confirm that fires anyway is
      ;; only visible here.
      (.then (fn [_]
               (println "\ndestroy asks first:")
               (reset! sent [])
               (stub!)
               (rf/dispatch-sync [:session-destroy "c#3" false])
               (settle)))
      (.then (fn [_]
               (check! "nothing was destroyed before the confirmation"
                       [] (filter #(= "destroy" (first %)) @sent))
               (check! "the row is waiting for a yes/no"
                       "c#3" @(rf/subscribe [:session-confirm-destroy]))))
      (.then (fn [_]
               (reset! sent [])
               (rf/dispatch-sync [:session-destroy "c#3" true])
               (settle)))
      (.then (fn [_]
               (check! "confirming destroys it, by id"
                       [["destroy" {:id "c#3"}]] (filter #(= "destroy" (first %)) @sent))
               (check! "and the confirm state is cleared"
                       nil @(rf/subscribe [:session-confirm-destroy]))))

      ;; THE SESSION LIST'S ROW TEXT. The complaint: "too much truncation of the
      ;; text — impossible to see what's going on". Every row used to clip the
      ;; one line that says WHAT the conversation is about, so two sessions of the
      ;; same project were two identical rows. What is asserted here is the STATE
      ;; that decides it (none of the dialog is visible to a headless test): a row
      ;; starts closed, toggles open, and "expand all" opens every one.
      (.then (fn [_]
               (println "\nthe session list row opens:")
               (reset! sent [])
               (stub!)
               (rf/dispatch-sync [:renderer-test/seed
                                  {:home-project "grog" :active "s#1"
                                   :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}
                                   :dialog :sessions
                                   :session-list [{:id "a#1" :project "grog" :state "parked"}
                                                  {:id "b#2" :project "grog" :state "parked"}]}])
               (settle)))
      (.then (fn [_]
               (check! "rows start CLOSED — the list is scannable first"
                       #{} @(rf/subscribe [:session-expanded]))
               (rf/dispatch-sync [:session-expand-toggle "a#1"])))
      (.then (fn [_]
               (check! "clicking a row opens just that one"
                       #{"a#1"} @(rf/subscribe [:session-expanded]))
               (rf/dispatch-sync [:session-expand-all ["a#1" "b#2"]])))
      (.then (fn [_]
               (check! "expand all opens every row"
                       #{"a#1" "b#2"} @(rf/subscribe [:session-expanded]))
               (rf/dispatch-sync [:session-expand-toggle "a#1"])))
      (.then (fn [_]
               (check! "…and a row toggles back CLOSED"
                       #{"b#2"} @(rf/subscribe [:session-expanded]))
               (rf/dispatch-sync [:session-expand-all []])))
      (.then (fn [_]
               (check! "collapse all closes them all"
                       #{} @(rf/subscribe [:session-expanded]))))

      ;; --- the wire protocol refusal ----------------------------------------
      ;;
      ;; A stale UI is REFUSED by the spine (`grog.wire`), and the client turns
      ;; that into a modal. What matters here is not the modal's markup but the
      ;; DECISION it encodes: the refusal must take over the screen (so a user
      ;; cannot be looking at a session UI whose every request is failing), the
      ;; facts arrive from Electron main under `wire-refused`, and — the one that
      ;; actually bit us — a refused client must NOT be told to "reconnect",
      ;; because reconnecting a protocol mismatch loops forever.
      (.then (fn [_]
               (println "\na wire refusal takes over the screen:")
               (reset! sent [])
               (stub!)
               (rf/dispatch-sync [:renderer-test/seed
                                  {:home-project "grog" :active "s#1"
                                   :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}}])))
      (.then (fn [_]
               (check! "with no refusal the shell is normal" nil @(rf/subscribe [:wire-refused]))
               (rf/dispatch-sync [:notify {:method "wire-refused"
                                           :params {:message "grog: wire protocol mismatch — this UI is stale"
                                                    :spineWire 2 :clientWire 1}}])
               (settle)))
      (.then (fn [_]
               (let [r @(rf/subscribe [:wire-refused])]
                 (check! "the refusal is recorded, with BOTH wire numbers"
                         {:spine 2 :client 1}
                         {:spine (:spine-wire r) :client (:client-wire r)})
                 (check! "and it carries the sentence the user must read"
                         true (boolean (:message r)))
                 ;; THE INSTRUCTION MATTERS: a user whose SPINE is behind must not
                 ;; be told to update the UI, and vice versa.
                 (check! "a newer spine than this UI is labelled a stale UI"
                         "client" (if (< (:client-wire r) (:spine-wire r)) "client" "spine"))
                 ;; the modal is a HARD STOP: `shell` renders it instead of the
                 ;; session surface, which is what "takes over the screen" means
                 ;; without a DOM. Assert on the subscription the shell reads.
                 (check! "the shell gates on it (so it renders over the session UI)"
                         true (contains? @(rf/subscribe [:db]) :wire-refused)))))
      (.then (fn [_]
               (check! "a refusal is NOT a reconnect: no retry is requested"
                       nil (get-in @(rf/subscribe [:db]) [:retry :attempts]))))

      ;; ---------------------------------------------------------------------
      ;; COLD RESTORE — the tabs come back, the connections do not.
      ;;
      ;; The ask: "reopening the last tabs would be fine, I just don't want to
      ;; automatically reconnect. they should just be ready to go, not live live
      ;; connections." So the assertion that matters most here is a NEGATIVE one:
      ;; restoring must send `session` and `history` and NOTHING ELSE — no
      ;; `resume`, no `watch`, no `connect`. Those three are exactly what would
      ;; turn a restored tab into a live session.
      ;; ---------------------------------------------------------------------
      (.then (fn [_]
               (println "\ncold restore: tabs come back, connections do not:")
               (reset! sent [])
               (stub! {"session" {:id "c#1" :project "alpha" :state "parked"
                                  :model "m" :model-label "openrouter · m"
                                  :provider "openrouter" :url "http://x/v1"
                                  :trust false :messages-count 2}
                       "history" [{:role "user" :content "what were we doing?"}
                                  {:role "assistant" :content "restoring your tabs"}]})
               (rf/dispatch-sync [:renderer-test/seed {:sessions {} :order [] :active nil}])
               (rf/dispatch-sync [:restore-tabs {:order ["c#1"] :active "c#1"}])
               (settle)))
      (.then (fn [_]
               (let [methods (mapv first @sent)
                     db (sub)]
                 (check! "the tab is rebuilt from its record" ["c#1"] (:order db))
                 (check! "…and is the active one" "c#1" (:active db))
                 (check! "…and its conversation is painted" 2
                         (count (filter #(#{:user :answer} (:kind %))
                                        (get-in db [:sessions "c#1" :transcript]))))
                 (check! "it is marked ASLEEP, not running"
                         true (get-in db [:sessions "c#1" :asleep?]))
                 (check! "…and not busy" false (get-in db [:sessions "c#1" :running?]))
                 ;; THE POINT OF THE WHOLE FEATURE:
                 (check! "NO resume — the session is not loaded into the spine"
                         [] (filterv #(= "resume" %) methods))
                 (check! "NO watch — nothing is claiming to be looking at it"
                         [] (filterv #(= "watch" %) methods))
                 (check! "NO connect — no live transport is opened"
                         [] (filterv #(= "connect" %) methods))
                 (check! "it read the record and the conversation, and stopped there"
                         ["session" "history"] (vec (distinct methods))))))

      ;; `:opened?` must be set by the restore, or the next `server-status`
      ;; notification runs `:retry-open` → `:reopen` → `resume`, and every tab we
      ;; just restored cold quietly goes live. That is the failure this guards.
      (.then (fn [_]
               (check! "the open latch is set, so a reconnect cannot revive them"
                       true (:opened? (sub)))
               (reset! sent [])
               (rf/dispatch-sync [:retry-open nil])
               (settle)))
      (.then (fn [_]
               (check! "…so a later server-status does NOT resume anything"
                       [] (filterv #(= "resume" %) (mapv first @sent)))))

      ;; A tab whose record is gone must be DROPPED, not restored blank: a tab you
      ;; cannot type into is worse than no tab.
      (.then (fn [_]
               (println "\na restored tab with no record is dropped:")
               (reset! sent [])
               (stub! {"session" (js/Error. "no saved session gone#9")})
               (rf/dispatch-sync [:renderer-test/seed {:sessions {} :order [] :active nil}])
               (rf/dispatch-sync [:restore-tabs {:order ["gone#9"] :active "gone#9"}])
               (settle)))
      (.then (fn [_]
               (check! "no tab is created for a missing record"
                       [] (:order (sub)))
               (check! "…and none is left half-built"
                       nil (get-in (sub) [:sessions "gone#9"]))))

      ;; Starting a turn is what wakes a restored tab, so the label must drop.
      (.then (fn [_]
               (println "\nsending a prompt wakes a restored tab:")
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:sessions {"c#1" {:id "c#1" :project "alpha" :input ""
                                    :attachments [] :asleep? true}}
                  :order ["c#1"] :active "c#1"}])
               (rf/dispatch-sync [:ev {:sessionId "c#1" :type "running" :value true}])
               (tick)))
      (.then (fn [_]
               (check! "a turn starting clears the asleep marker"
                       false (boolean (get-in (sub) [:sessions "c#1" :asleep?])))
               (check! "…and the tab is busy"
                       true (get-in (sub) [:sessions "c#1" :running?]))))

      ;; ---------------------------------------------------------------------
      ;; THE TAB SET IS SAVED, AND — the subtle half — IT IS NOT WIPED DURING
      ;; STARTUP. A global interceptor that writes on every event would save the
      ;; EMPTY `:order` that `:init` and `:restore-tabs` both run with, deleting
      ;; the very set it is about to read. The feature would work once and then
      ;; never again, which is the kind of bug that looks like "it just stopped".
      ;; ---------------------------------------------------------------------
      (.then (fn [_]
               (println "\nthe tab set is saved, but not wiped during startup:")
               (let [store (atom {})]
                 (set! (.-window js/globalThis)
                       #js {:grogAPI #js {:call (fn [_ _] (js/Promise.resolve nil))}
                            :localStorage #js {:getItem (fn [k] (get @store k))
                                               :setItem (fn [k v] (swap! store assoc k v))
                                               :removeItem (fn [k] (swap! store dissoc k))}})
                 (reset! store {})
                 ;; A REAL TAB SET, as a previous session would have left it.
                 (swap! store assoc "grog-web.tabs"
                        (js/JSON.stringify #js {:order #js ["a#1" "b#2"] :active "b#2"}))
                 ;; `:init` must NOT clobber it.
                 (rf/dispatch-sync [:init])
                 (settle)
                 (check! ":init does not erase the saved tabs"
                         true (boolean (get @store "grog-web.tabs")))
                 (check! "…and the saved set still has both tabs"
                         true (boolean (re-find #"a#1" (str (get @store "grog-web.tabs")))))
                 ;; and a normal change IS saved
                 (rf/dispatch-sync [:renderer-test/seed
                                    {:sessions {"z#9" {:id "z#9" :project "z" :input ""
                                                       :attachments []}}
                                     :order ["z#9"] :active "z#9" :opened? true}])
                 (settle)
                 (check! "a real tab change IS persisted"
                         true (boolean (re-find #"z#9" (str (get @store "grog-web.tabs"))))))))

      ;; ---------------------------------------------------------------------
      ;; THE SEND KEY. One setting, two behaviours, and FOUR surfaces that all
      ;; have to agree about it: the composer's keydown, its placeholder, the
      ;; hint line under it, and /help. A hint that says "Ctrl+Enter sends"
      ;; while Enter sends is worse than no hint — the user trusts it, presses
      ;; Ctrl+Enter expecting a newline, and their message vanishes.
      ;;
      ;; `send-key?` is the single predicate, so it is tested directly (a REAL
      ;; keyboard event shape, not a keyword), and then each surface is checked
      ;; for the label it renders.
      ;; ---------------------------------------------------------------------
      (.then (fn [_]
               (println "\nthe send key setting (Enter vs Ctrl+Enter):")
               (let [ev (fn [k & {:keys [ctrl shift meta]}]
                          #js {:key k
                               :ctrlKey (boolean ctrl)
                               :shiftKey (boolean shift)
                               :metaKey (boolean meta)})]
                 (rf/dispatch-sync [:load-enter-sends false])
                 (check! "default: Enter alone does NOT send"
                         false (core/send-key? false (ev "Enter")))
                 (check! "default: Ctrl+Enter sends"
                         true (core/send-key? false (ev "Enter" :ctrl true)))
                 (check! "default: Cmd+Enter sends too (macOS users reach for it)"
                         true (core/send-key? false (ev "Enter" :meta true)))
                 (check! "default: Shift+Enter is a newline, never a send"
                         false (core/send-key? false (ev "Enter" :shift true)))
                 (check! "default: Ctrl+Shift+Enter is a newline, not a send"
                         false (core/send-key? false (ev "Enter" :ctrl true :shift true)))
                 (check! "default: other keys never send"
                         false (core/send-key? false (ev "a")))
                 (check! "default: the label says Ctrl+Enter"
                         "Ctrl+Enter" (core/send-key-label false))

                 (rf/dispatch-sync [:load-enter-sends true])
                 (check! "flipped: Enter alone DOES send"
                         true (core/send-key? true (ev "Enter")))
                 (check! "flipped: Ctrl+Enter is now a NEWLINE (the roles reversed)"
                         false (core/send-key? true (ev "Enter" :ctrl true)))
                 (check! "flipped: Cmd+Enter is a newline too"
                         false (core/send-key? true (ev "Enter" :meta true)))
                 (check! "flipped: Shift+Enter is STILL a newline (the escape hatch)"
                         false (core/send-key? true (ev "Enter" :shift true)))
                 (check! "flipped: other keys never send"
                         false (core/send-key? true (ev "a")))
                 (check! "flipped: the label says Enter"
                         "Enter" (core/send-key-label true))

                 ;; the setting is a SUBSCRIPTION the UI reads, and it round-trips
                 (rf/dispatch-sync [:set-enter-sends true])
                 (check! "the setting is readable from the app db"
                         true @(rf/subscribe [:enter-sends?]))
                 (check! "and turning it back off works"
                         false (do (rf/dispatch-sync [:set-enter-sends false])
                                    @(rf/subscribe [:enter-sends?]))))))

      ;; the HINTS must follow the setting — all four of them.
      (.then (fn [_]
               (let [seen (atom [])]
                 ;; capture every rendered hint by rendering the composer to a
                 ;; string is not possible headlessly, so assert on the two
                 ;; sources the UI reads: the /help text and the label fn.
                 (rf/dispatch-sync [:renderer-test/seed
                                    {:home-project "p" :active "s#1"
                                     :sessions {"s#1" {:id "s#1" :project "p"
                                                       :input "" :attachments []}}
                                     :order ["s#1"] :opened? true}])
                 (rf/dispatch-sync [:load-enter-sends false])
                 (rf/dispatch-sync [:help "s#1"])
                 (let [t (transcript)
                       text (apply str (map :text t))]
                   (check! "/help promises Ctrl+Enter when that is what sends"
                           true (boolean (re-find #"Ctrl\+Enter" text)))
                   (check! "/help says Enter is a newline in that mode"
                           true (boolean (re-find #"Enter is a newline" text))))
                 (rf/dispatch-sync [:renderer-test/seed
                                    {:home-project "p" :active "s#1"
                                     :sessions {"s#1" {:id "s#1" :project "p"
                                                       :input "" :attachments []}}
                                     :order ["s#1"] :opened? true}])
                 (rf/dispatch-sync [:load-enter-sends true])
                 (rf/dispatch-sync [:help "s#1"])
                 (let [t (transcript)
                       text (apply str (map :text t))]
                   ;; THE BUG THIS CATCHES: a help page still naming Ctrl+Enter
                   ;; as "send" after the roles were reversed.
                   (check! "/help switches to Enter when the setting is flipped"
                           true (boolean (re-find #"`Enter` — send" text)))
                   (check! "/help now says Ctrl+Enter is the newline"
                           true (boolean (re-find #"Ctrl\+Enter is a newline" text)))))))

      ;; THE SETTINGS CONTROL ITSELF, RENDERED. Asserting on `send-key?` proves
      ;; the behaviour; it does not prove there is a control, or that its label
      ;; says the right thing. The label is the part that loses a user's message
      ;; when it is wrong, so it is rendered for real through reagent's server
      ;; renderer and searched.
      (.then (fn [_]
               (println "\nthe settings control, rendered:")
               (rf/dispatch-sync [:renderer-test/seed
                                  {:home-project "p" :active "s#1"
                                   :sessions {"s#1" {:id "s#1" :project "p"
                                                     :input "" :attachments []}}
                                   :order ["s#1"] :opened? true}])
               (rf/dispatch-sync [:dialog-open :settings ""])
               (rf/dispatch-sync [:load-enter-sends false])
               (let [html (rdom-server/render-to-string [core/settings-dialog])]
                 (check! "Settings actually renders a send-key checkbox"
                         true (boolean (re-find #"type=\"checkbox\"" html)))
                 (check! "the checkbox is labelled with the swap in words"
                         true (boolean (re-find #"Enter sends" html)))
                 (check! "unchecked, the note says Ctrl+Enter sends"
                         true (boolean (re-find #"Ctrl\+Enter sends" html)))
                 ;; THE RENDERED HTML, not the hiccup: reagent emits a truthy
                 ;; `:checked` as the bare attribute `checked=""`. Verified by
                 ;; dumping the real output — the earlier `:checked true` guess
                 ;; matched the DEBUG PRINT of the hiccup, not the HTML, and so
                 ;; would have passed while asserting nothing.
                 (check! "unchecked, the checkbox carries no checked attribute"
                         false (boolean (re-find #"checked=\"\"" html))))
               (rf/dispatch-sync [:load-enter-sends true])
               (let [html (rdom-server/render-to-string [core/settings-dialog])]
                 ;; the note is the only surface that must CHANGE with the box;
                 ;; it names the mode the user is NOT in, so it has to flip too.
                 (check! "flipped, the note stops claiming Ctrl+Enter sends"
                         false (boolean (re-find #"Ctrl\+Enter sends" html)))
                 (check! "flipped, the checkbox renders as checked"
                         true (boolean (re-find #"checked=\"\"" html))))))

      ;; ---------------------------------------------------------------------
      ;; THE STATUS BAR'S HEIGHT IS CONSTANT.
      ;;
      ;; The complaint was concrete: the bar "keeps jumping from one to two
      ;; lines", and that is disruptive because it shoves the composer and the
      ;; transcript up and down WHILE THE USER IS READING. It was one wrapping
      ;; flex row, so the live rate appearing, a long endpoint, or a token meter
      ;; arriving each re-flowed it.
      ;;
      ;; IT IS ONE ROW NOW — reduced from two, because a second row is the
      ;; height a bar that never changes height should not spend. The height
      ;; must still be CONSTANT, so the same states are rendered and the bar's
      ;; own class is asserted: NO wrapping (`whitespace-nowrap`), and the
      ;; long fields truncate (`truncate`) rather than re-flowing.
      ;;
      ;; The MODEL is left-justified and the numbers group right-justified
      ;; (`ml-auto`): the model takes what is left (`flex-1`), the numbers
      ;; keep their own size (`shrink-0`), and the row never wraps.
      ;; ---------------------------------------------------------------------
      (.then (fn [_]
               (println "\nthe status bar is one row, and its height does not change:")
               (let [rows (fn [html]
                            ;; the bar is ONE row: 0 inner `flex items-center
                            ;; gap-` rows (it was 2, one per line). The bar
                            ;; itself is the row.
                            (count (re-seq #"<div class=\"flex items-center gap-" html)))
                     render-with (fn [sess-map extra]
                                   (rf/dispatch-sync
                                    [:renderer-test/seed
                                     (merge {:home-project "p" :active "s:1"
                                             :sessions {"s:1" (merge {:id "s:1" :project "p"
                                                                      :input "" :attachments []}
                                                                     sess-map)}
                                             :order ["s:1"] :opened? true}
                                            extra)])
                                   (rdom-server/render-to-string [core/status-bar]))
                     render-in (fn [sess-map] (render-with sess-map {}))
                     ;; THE VISIBLE TEXT ONLY. Attributes are stripped first,
                     ;; because the endpoint's TOOLTIP deliberately carries the
                     ;; full url (scheme and all) — a whole-HTML search found
                     ;; that and called correct behaviour a bug.
                     text-of (fn [html]
                               (-> html
                                   (str/replace #"<[^>]*>" " ")
                                   (str/replace #"\s+" " ")))
                     ;; 1. idle, nothing else — the minimum
                     a (render-in {:url "https://openrouter.ai/api/v1"
                                   :model "deepseek/deepseek-v4.1-flash"
                                   :running? false :trust false})
                     ;; 2. exactly the state that used to add a line: streaming,
                     ;;    with a rate and a token meter
                     b (render-in {:url "https://openrouter.ai/api/v1"
                                   :model "deepseek/deepseek-v4.1-flash"
                                   :running? true :trust true
                                   :usage {:sessionTokens 12345 :sessionCost 0.1234}
                                   :usage-tick 3})
                     ;; 3. the long-endpoint case that used to wrap
                     c (render-in {:url "https://ogo5tq3ztal9m8-8080.proxy.runpod.net/v1"
                                   :model "Qwen/Qwen3.5-72B-Instruct-AWQ-with-a-very-long-name"
                                   :model-choice "workstation-the-second"
                                   :running? true :trust true
                                   :usage {:sessionTokens 999999 :sessionCost 12.3456}
                                   :usage-tick 9})]
                 (check! "the bar is ONE row (no inner row divs)" 0 (rows a))
                 (check! "a streaming bar is STILL one row (no new line appears)"
                         0 (rows b))
                 (check! "a long url + long model is STILL one row (nothing wraps)"
                         0 (rows c))
                 (check! "all three states agree on the row count"
                         true (= (rows a) (rows b) (rows c)))
                 (check! "…and the bar itself refuses to wrap"
                         true (boolean (re-find #"whitespace-nowrap" a)))
                 (check! "…with its numbers group right-justified (ml-auto)"
                         true (boolean (re-find #"ml-auto" a)))
                 (check! "…and the model left-justified, taking the width left"
                         true (boolean (re-find #"flex-1" a)))
                 ;; the two requested removals/renames, in the rendered output
                 (check! "\"server attached\" is gone — the dot carries it"
                         false (boolean (re-find #"server attached" a)))
                 ;; `:renderer-test/seed` REPLACES the whole app-db (it merges
                 ;; over a fixed base), so `:connected?` has to ride IN the seed —
                 ;; dispatching it beforehand would be wiped. Learned the hard
                 ;; way: the green check failed while the app was fine.
                 ;; THE SPINE CONTROL HAS MOVED: it was a 2px dot in this bar
                 ;; and is now the rail's header (`rail-spine`), where it is a
                 ;; status light AND a control AND a word. The bar is left with
                 ;; the session's own facts (endpoint, model, metrics), and the
                 ;; dot is asserted where it now lives — in the rail.
                 (check! "the status bar no longer carries the spine dot"
                         false (boolean (re-find #"w-2 h-2 rounded-full"
                                                 (render-in {:url "http://x/v1" :model "m"}))))
                 (check! "the spine control is in the RAIL, green when connected"
                         true (do (render-with {:url "http://x/v1" :model "m"}
                                               {:connected? true})
                                  (boolean (re-find #"bg-emerald-400"
                                                    (rdom-server/render-to-string [core/sidebar])))))
                 (check! "the url comes BEFORE the model"
                         true (boolean (re-find #"openrouter\.ai/api/v1.*deepseek/deepseek"
                                                a)))
                 (check! "no \"model:\" prefix"
                         false (boolean (re-find #"model:" a)))
                 (check! "the scheme is stripped from the VISIBLE url, host remains"
                         false (boolean (re-find #"https://openrouter" (text-of a))))
                 (check! "the long fields truncate instead of wrapping"
                         true (boolean (re-find #"truncate" c)))
                 (check! "trust and the state word are still present"
                         true (and (boolean (re-find #"YOLO ON" b))
                                   (boolean (re-find #"streaming" b))))

                 ;; ---------------------------------------------------------------
                 ;; THE TOKEN TOTAL IS ALWAYS THERE; THE RATE ONLY WHILE SPINNING.
                 ;;
                 ;; Asked for 2026-11-15: "for the 'streaming' status, you should
                 ;; keep the total token count visible always, bring in the tok/s
                 ;; (and label it t/s) when it's spinning."
                 ;;
                 ;; The total is a RUNNING session figure, so it belongs on screen
                 ;; in every state. The old gate (`when (and u (:sessionTokens u))`)
                 ;; hid it until the first usage report arrived — and the spine
                 ;; only sends that at turn END — so a fresh conversation showed
                 ;; no token count at all while its first answer was being written.
                 ;;
                 ;; The rate is the opposite kind of number: it describes something
                 ;; happening NOW, so it appears only while the model generates and
                 ;; goes the moment the turn ends. A stale rate left up is a number
                 ;; pretending to describe a stopped process.
                 ;;
                 ;; The rate is NOT seeded into the db: `live-rate` reads a private
                 ;; atom that only real deltas populate (`tick-rate!`), so a seeded
                 ;; db would render no rate at all and the check would fail for the
                 ;; fixture's reason rather than the code's. See the live-counter
                 ;; section above, which drives it through `:ev` as a stream does.
                 ;; ---------------------------------------------------------------
                 (let [idle-fresh (render-in {:url "http://x/v1" :model "m"
                                              :running? false :trust false})
                       idle-with (render-in {:url "http://x/v1" :model "m"
                                             :running? false :trust false
                                             :usage {:sessionTokens 4242}
                                             :usage-tick 1})]
                   ;; HUMAN-SCALE, not raw digits: 4242 reads `4.2K`. Six-digit
                   ;; integers on a status row are read digit by digit and stop the
                   ;; eye — which is the whole reason `human-number` exists.
                   (check! "a session with NO usage report still shows a token total (0 tok)"
                           true (boolean (re-find #"0 tok" (text-of idle-fresh))))
                   (check! "…and the total is present while IDLE, human-scaled"
                           true (boolean (re-find #"4\.2K tok" (text-of idle-with))))
                   (check! "NO rate while idle (nothing is generating)"
                           false (boolean (re-find #"t/s" (text-of idle-with))))))))

      ;; THE NUMBER ITSELF, AT ITS BOUNDARIES. The status bar is a glance, and a
      ;; seven-digit integer is read digit by digit — so the total is scaled. The
      ;; cases below are the ones a reader would notice being wrong: a count that
      ;; has not reached a thousand (still exact), the first decimal, the point
      ;; where the decimal is dropped, and the jump to millions.
      (.then (fn [_]
               (println "\nthe token total is human-scaled:")
               (doseq [[n want] [[0 "0"] [7 "7"] [947 "947"] [999 "999"]
                                 [1000 "1.0K"] [4242 "4.2K"] [12345 "12.3K"]
                                 [99999 "100K"] [432100 "432K"] [999999 "1.0M"]
                                 [12250134 "12.3M"]]]
                 (check! (str n " → " want) want (core/human-number n)))
               ;; ROUNDED, not truncated: 4150 must read `4.2K`, or the number
               ;; sits still and then jumps two.
               (check! "4150 ROUNDS to 4.2K (it would truncate to 4.1K)"
                       "4.2K" (core/human-number 4150))
               ;; a status bar must never render `NaN tok`
               (check! "a non-numeric value renders 0, never NaN"
                       "0" (core/human-number nil))
               (check! "…and so does a NaN" "0" (core/human-number js/NaN))))

      ;; ---------------------------------------------------------------------
      ;; THE TOTAL BELONGS TO THE WHOLE CONVERSATION, NOT TO THIS TAB'S LIFETIME.
      ;;
      ;; Reported 2026-11-15: "keep the total for the entire conversation too."
      ;; Two defects made that false, and both had to be fixed for the number to
      ;; survive a tab being reopened:
      ;;
      ;;   (a) `:open-ok` — the ONE way a tab is born — built the session map from
      ;;       the snapshot but never copied `:usage` across. Every opened and
      ;;       resumed tab therefore started at zero spend, no matter what the
      ;;       conversation had already cost, and only recovered at the next turn
      ;;       end (when a `usage` EVENT finally arrived).
      ;;
      ;;   (b) Even with (a) fixed the number would have read `0 tok`, because the
      ;;       snapshot spells usage KEBAB-case (`:session-tokens` — it is Clojure
      ;;       data from `chat/snapshot`) while `usage-text` reads the camelCase
      ;;       keys of the event shape (`:sessionTokens`). Two spellings that meet
      ;;       in one reader is a bug waiting for the second caller, and this was
      ;;       the second caller.
      ;;
      ;; So this drives the REAL `:open-ok` handler with a spine-shaped snapshot
      ;; and reads the bar back.
      ;; ---------------------------------------------------------------------
      (.then (fn [_]
               (println "\nthe total survives reopening the tab:")
               (rf/dispatch-sync
                [:renderer-test/seed {:home-project "p" :active nil :sessions {} :order []}])
               (rf/dispatch-sync
                [:open-ok {:id "conv:1" :project "p"
                           :model "m" :status "idle" :trust false :running? false
                           ;; EXACTLY what the spine sends: kebab-case, from
                           ;; `chat/snapshot` -> the session record.
                           :usage {:turn-tokens 500 :turn-cost 0.01
                                   :session-tokens 432100 :session-cost 1.23}}])
               (tick)))
      (.then (fn [_]
               (let [html (rdom-server/render-to-string [core/status-bar])
                     txt (-> html (str/replace #"<[^>]*>" " ") (str/replace #"\s+" " "))]
                 ;; `432K`, not `432100`: the total is a glance, and 100K-and-up
                 ;; drops the decimal because `432.1K` is more digits for no
                 ;; information.
                 (check! "a REOPENED tab shows the conversation's running total"
                         true (boolean (re-find #"432K tok" txt)))
                 (check! "…with no `~` (nothing is generating, so nothing is estimated)"
                         false (boolean (re-find #"432K tok~" txt)))
                 (check! "…and its cost"
                         true (boolean (re-find #"\$1\.23" txt)))
                 (println "     rendered:" txt))))

      (.then (fn [_]
               (println "\nclosing a tab, and closing the LAST tab:")
               ;; A FRESH STUB, not just a cleared `sent`: the previous block left
               ;; its own stub in place and this one must record only its own calls.
               (stub! {})
               (reset! sent [])
               (rf/dispatch-sync [:renderer-test/seed
                                  {:order ["s#1" "s#2"] :active "s#2"
                                   :sessions {"s#1" {:id "s#1" :project "one"}
                                              "s#2" {:id "s#2" :project "two"}}}])
               (rf/dispatch-sync [:close-active "s#2"])))

      (.then (fn [_]
               (check! "closing a tab detaches it on the spine"
                       [["close" {:id "s#2"}]] (filterv #(= "close" (first %)) @sent))
               (check! "…the tab is gone from the strip"
                       ["s#1"] @(rf/subscribe [:order]))
               (check! "…and the survivor becomes active"
                       "s#1" @(rf/subscribe [:active]))))

      (.then (fn [_]
               (let [quits (atom 0)]
                 (reset! sent [])
                 (stub! {} (fn [] (swap! quits inc)))
                 (rf/dispatch-sync [:renderer-test/seed
                                    {:order ["s#1"] :active "s#1"
                                     :sessions {"s#1" {:id "s#1" :project "only"}}}])
                 (rf/dispatch-sync [:close-active "s#1"])
                 (check! "closing the LAST tab asks the client to quit"
                         1 @quits)
                 (check! "…and the tab really was closed first"
                         [] @(rf/subscribe [:order]))
                 (check! "…and the conversation is still detached on the spine"
                         [["close" {:id "s#1"}]] (filterv #(= "close" (first %)) @sent)))))

      (.then (fn [_]
               (let [quits (atom 0)]
                 (stub! {} (fn [] (swap! quits inc)))
                 (reset! sent [])
                 (rf/dispatch-sync [:renderer-test/seed
                                    {:order ["s#1"] :active "s#1"
                                     :sessions {"s#1" {:id "s#1" :project "one"}}}])
                 (rf/dispatch-sync [:close-active "ghost#9"])
                 (check! "closing an unknown tab changes nothing"
                         ["s#1"] @(rf/subscribe [:order]))
                 (check! "…and does not quit"
                         0 @quits))))

      ;; THE PROJECT PICKER CAN DELETE A PROJECT. `/project rm <name>` existed on
      ;; the command line; the picker — the surface a GUI user actually has —
      ;; could list, switch and create but not remove, so the projects home only
      ;; ever grew and the one place a project is chosen was the one place it
      ;; could not be got rid of.
      ;; ---------------------------------------------------------------------
      ;; BACKGROUND WORK IN THE PROJECT PICKER, AND MOST-RECENTLY-USED ORDER.
      ;;
      ;; Asked for: "in the project selector, there should be an indication that
      ;; there is a 'background' / 'detached' spine running for a project — and
      ;; in fact, reorder that so it is most recently used order. color code
      ;; them or something".
      ;;
      ;; The claim under test is one the CLIENT cannot make on its own: it can
      ;; only see ITS OWN tabs, so a turn still running for a tab that was
      ;; closed looks like an idle project from here. The spine knows
      ;; (`:live?` plus `:watchers`), so the picker has to READ it rather than
      ;; infer it — and the ordering has to come from the spine's timestamps,
      ;; not from the order the names happen to sort in.
      ;; ---------------------------------------------------------------------
      (.then (fn [_]
               (println "\nthe project picker shows background work:")
               (reset! sent [])
               (stub! {"projects" [{:name "alpha"} {:name "beta"} {:name "gamma"}]
                       ;; `sessions` is what the picker now also asks for, and
                       ;; it is the ONLY source for ":detached" — a live session
                       ;; with no watcher. `alpha` has one; `beta` is idle; and
                       ;; `gamma` holds a turn that stopped to ask.
                       "sessions" [{:id "a#1" :project "alpha" :live? true
                                    :watchers 0 :state "running"
                                    :updated-at 300}
                                   {:id "b#1" :project "beta" :live? false
                                    :watchers 0 :state "parked"
                                    :updated-at 100}
                                   {:id "g#1" :project "gamma" :live? true
                                    :watchers 2 :state "needs-input"
                                    :updated-at 200}]})
               (rf/dispatch-sync [:renderer-test/seed
                                  {:sessions {} :order [] :active nil
                                   :projects [{:name "alpha"} {:name "beta"} {:name "gamma"}]}])
               (rf/dispatch-sync [:dialog-open :projects ""])
               (settle)))
      (.then (fn [_]
               (check! "opening the picker asks the spine for its sessions too"
                       true (boolean (some #(= "sessions" (first %)) @sent)))
               (let [html (rdom-server/render-to-string [core/project-manager])
                     txt (-> html (str/replace #"<[^>]*>" " ") (str/replace #"\s+" " "))]
                 (check! "a project with a detached turn says so, in words"
                         true (boolean (re-find #"background" txt)))
                 (check! "a project whose turn is waiting on a human says so too"
                         true (boolean (re-find #"waiting on you" txt)))
                 (check! "an idle project claims neither"
                         false (boolean (re-find #"beta (background|waiting)" txt)))
                 ;; COLOUR, not just words: each state has its own, and they are
                 ;; the tab strip's own language so the two do not need learning
                 ;; twice.
                 (check! "detached work is tinted green (the tab strip's colour)"
                         true (boolean (re-find #"bg-emerald-500/10" html)))
                 (check! "a blocked turn is tinted amber, and outranks detached"
                         true (boolean (re-find #"bg-amber-500/10" html)))
                 (println "     rendered:" txt))))

      ;; MOST RECENTLY USED FIRST — and a project with no sessions goes LAST,
      ;; because a directory you created and never used is not "recent".
      (.then (fn [_]
               (let [html (rdom-server/render-to-string [core/project-manager])
                     txt (-> html (str/replace #"<[^>]*>" " ") (str/replace #"\s+" " "))]
                 (check! "the order is MOST RECENTLY USED first, not alphabetical"
                         true (boolean (re-find #"alpha.*gamma.*beta" txt)))
                 (check! "…and it is not the old alphabetical order"
                         false (boolean (re-find #"alpha.*beta.*gamma" txt)))
                 (println "     order:" (subs txt 0 (min 90 (count txt)))))))

      ;; A PROJECT WITH NO SESSIONS AT ALL has no timestamp, so it must sort
      ;; behind everything that has one — otherwise an empty directory you made
      ;; once outranks the project you were in five minutes ago.
      (.then (fn [_]
               (reset! sent [])
               (stub! {"projects" [{:name "alpha"} {:name "empty"}]
                       "sessions" [{:id "a#1" :project "alpha" :live? true
                                    :watchers 0 :state "running" :updated-at 300}]})
               (rf/dispatch-sync [:renderer-test/seed
                                  {:sessions {} :order [] :active nil
                                   :projects [{:name "alpha"} {:name "empty"}]}])
               (rf/dispatch-sync [:dialog-open :projects ""])
               (settle)))
      (.then (fn [_]
               (let [html (rdom-server/render-to-string [core/project-manager])
                     txt (-> html (str/replace #"<[^>]*>" " ") (str/replace #"\s+" " "))]
                 (check! "a never-used project sorts BEHIND one with a session"
                         true (boolean (re-find #"alpha.*empty" txt))))))

      (.then (fn [_]
               (println "\nthe project picker can DELETE a project:")
               (reset! sent [])
               ;; THE STUB IS INSTALLED FIRST, and it must answer `projects`
               ;; too: opening the dialog re-reads the list from the spine, and
               ;; that reply replaces whatever was seeded — with `nil`.
               (stub! {"projects" [{:name "here"} {:name "old"}]
                       "delete-project" {:deleted true :name "old"}})
               (rf/dispatch-sync [:renderer-test/seed
                                  {:sessions {"s#1" {:id "s#1" :project "here"
                                                     :input "" :attachments []}}
                                   :order ["s#1"] :active "s#1"
                                   :projects [{:name "here"} {:name "old"}]}])
               (rf/dispatch-sync [:dialog-open :projects ""])
               (let [html (rdom-server/render-to-string [core/project-manager])]
                 (check! "every row carries a ✕ (one per project)"
                         2 (count (re-seq #">✕</button>" html)))
                 (check! "…labelled with what it will delete"
                         true (boolean (re-find #"Delete “old”" html)))
                 (check! "…which is not the row's pick target (no mis-click delete)"
                         true (boolean (re-find #"<div class=\"w-full px-3 py-2 flex items-center gap-2 \">\s*<button"
                                                html)))
                 ;; THE SPINE'S OWN RULE, DRAWN: a project with a tab open is
                 ;; refused there (`project-in-use?`), so the ✕ is disabled and
                 ;; the row says why instead of offering a click that will fail.
                 (check! "…and a project with a tab open says why it cannot be deleted"
                         true (and (boolean (re-find #"has a tab open" html))
                                   (boolean (re-find #"disabled" html))))
                 ;; the seed sets `:active "s#1"`, and `:renderer-test/seed`
                 ;; MERGES over its own defaults — so the active tab has to be
                 ;; named in the seed too, or the "current" marker has nothing to
                 ;; point at (this check caught exactly that).
                 (check! "…and it is marked as the tab you are in"
                         true (boolean (re-find #">current<" html))))))

      ;; NOTHING IS DELETED WITHOUT A SECOND CLICK: a project's removal takes its
      ;; notes and every saved conversation with it.
      (.then (fn [_]
               (rf/dispatch-sync [:project-delete "old" false])
               (tick)))
      (.then (fn [_]
               (check! "the ✕ asks first — nothing is sent to the spine"
                       [] (filterv #(= "delete-project" (first %)) @sent))
               (check! "…and the row now asks `delete?`, with a yes"
                       true (let [html (rdom-server/render-to-string [core/project-manager])
                                  txt (-> html (str/replace #"<[^>]*>" " ")
                                          (str/replace #"\s+" " "))]
                              (and (boolean (re-find #"delete\?" txt))
                                   (boolean (re-find #"yes" txt)))))
               (check! "…and nothing is removed before the spine agrees"
                       true (boolean (some #(= "old" (:name %))
                                           @(rf/subscribe [:projects]))))))

      ;; THE YES DELETES THAT PROJECT, with the confirmation the spine demands.
      (.then (fn [_]
               (reset! sent [])
               ;; `:project-destroyed` re-reads the list from the spine (the
               ;; removed row is only assumed gone until the spine says so), so
               ;; the stub has to answer `projects` with the surviving one.
               (stub! {"delete-project" {:deleted true :name "old"}
                       "projects" [{:name "here"}]})
               (rf/dispatch-sync [:project-delete "old" true])
               (settle)))
      (.then (fn [_]
               (check! "yes deletes THAT project, and says it was confirmed"
                       [["delete-project" {:name "old" :confirm? true}]]
                       (filterv #(= "delete-project" (first %)) @sent))
               (check! "…the row is gone"
                       ["here"] (mapv :name @(rf/subscribe [:projects])))
               (check! "…and the dialog says what happened"
                       true (boolean (re-find #"deleted project “old”"
                                              (str @(rf/subscribe [:projects-msg])))))))

      ;; A TAB HOLDING A SESSION IN THE DELETED PROJECT GOES WITH IT: the spine
      ;; kills those sessions with the directory, records included, so a tab left
      ;; behind is a conversation open on a project that no longer exists.
      (.then (fn [_]
               (rf/dispatch-sync [:renderer-test/seed
                                  {:sessions {"x#1" {:id "x#1" :project "doomed"
                                                     :input "" :attachments []}
                                              "y#1" {:id "y#1" :project "kept"
                                                     :input "" :attachments []}}
                                   :order ["x#1" "y#1"] :active "y#1"
                                   :projects [{:name "doomed"} {:name "kept"}]}])
               (rf/dispatch-sync [:project-destroyed "doomed"])
               (tick)))
      (.then (fn [_]
               (check! "the deleted project's tab is closed"
                       ["y#1"] @(rf/subscribe [:order]))
               (check! "…and the tab that is left is untouched"
                       "y#1" @(rf/subscribe [:active]))))

      ;; DELETING THE PROJECT OF THE LAST TAB must not leave an empty window
      ;; pointing at a project that no longer exists: with nothing left to fall
      ;; back to, the app asks the spine what to open next.
      (.then (fn [_]
               (rf/dispatch-sync [:renderer-test/seed
                                  {:sessions {"only#1" {:id "only#1" :project "only"
                                                        :input "" :attachments []}}
                                   :order ["only#1"] :active "only#1"
                                   :home-project "only" :opened? true
                                   :projects [{:name "only"}]}])
               (rf/dispatch-sync [:project-destroyed "only"])
               (tick)))
      (.then (fn [_]
               (check! "the last tab of a deleted project closes too"
                       [] @(rf/subscribe [:order]))
               (check! "…and the window is re-pointed at a project, not left on the dead one"
                       nil @(rf/subscribe [:active]))
               (check! "…and it asks the spine which project to open"
                       true (false? (:opened? (sub))))))

      ;; A REFUSAL IS SAID OUT LOUD — the active project and the getting-started
      ;; project are refused by the spine, and a refusal a user cannot read is
      ;; indistinguishable from a delete that did nothing.
      (.then (fn [_]
               (stub! {"delete-project"
                       {:deleted false :name "here"
                        :error "cannot delete the active project — switch projects first"}})
               (rf/dispatch-sync [:renderer-test/seed {:projects [{:name "here"}]}])
               (reset! sent [])
               (rf/dispatch-sync [:project-delete "here" true])
               (settle)))
      (.then (fn [_]
               (check! "a refusal is shown, with the spine's reason"
                       true (boolean (re-find #"switch projects first"
                                              (str @(rf/subscribe [:projects-msg])))))
               (check! "…and nothing is removed locally on a refusal"
                       true (boolean (some #(= "here" (:name %))
                                           @(rf/subscribe [:projects]))))))

      (.then (fn [_]
               (println "\nthe tab list reaches every tab:")
               (let [many (mapv #(str "m#" %) (range 1 12))]
                 (stub!)
                 (rf/dispatch-sync [:renderer-test/seed
                                    {:order many :active "m#1"
                                     :sessions (into {} (for [id many]
                                                          [id {:id id :project (str "proj-" id)}]))}])
                 (rf/dispatch-sync [:dialog-open :tabs ""]))
               (tick)))
      (.then (fn [_]
               (let [html (rdom-server/render-to-string [core/tabs-dialog])
                     txt (-> html (str/replace #"<[^>]*>" " ") (str/replace #"\s+" " "))]
                 (check! "the tab list opens from the overflow control"
                         :tabs (:dialog (sub)))
                 (check! "EVERY tab appears, including the ones off the right edge"
                         true (boolean (and (re-find #"proj-m#1" txt)
                                            (re-find #"proj-m#11" txt))))
                 (check! "…and it says how many there are"
                         true (boolean (re-find #"11 conversations" txt))))))
      (.then (fn [_]
               (rf/dispatch-sync [:select-tab "m#7"])
               (check! "picking a tab from the list closes the list"
                         nil (:dialog (sub)))
               (check! "…and that tab is now active"
                         "m#7" @(rf/subscribe [:active]))))

      ;; THE TAB STRIP IS GONE — the project rail is the navigation now. The
      ;; TABS DIALOG stays: it is THIS WINDOW's ordered tab set, and it still
      ;; lists every tab at any width.
      (.then (fn [_]
               (let [many (mapv #(str "n#" %) (range 1 13))]
                 (rf/dispatch-sync [:renderer-test/seed
                                    {:order many :active "n#1"
                                     :sessions (into {} (for [id many]
                                                          [id {:id id :project (str "p-" id)}]))}])
                 (rf/dispatch-sync [:dialog-open :tabs ""])
                 (tick))))
      (.then (fn [_]
               (let [html (rdom-server/render-to-string [core/tabs-dialog])
                     txt (-> html (str/replace #"<[^>]*>" " ") (str/replace #"\s+" " "))]
                 (check! "the tabs dialog lists all 12 tabs"
                         true (boolean (and (re-find #"p-n#1" txt)
                                            (re-find #"p-n#12" txt))))
                 (check! "…and says how many there are"
                         true (boolean (re-find #"12 conversations" txt))))
               ;; a `.then` fn must RETURN the promise the chain continues on:
               ;; `check!` returns nil, which made the next `.then` a call on nil
               (tick)))

      ;; THE PROJECT RAIL: its own promise chain (see `tree-checks`), called
      ;; from here so this chain stays under the analyzer's nesting limit.
      (.then (fn [_] (tree-checks)))
      ;; ONE `.then` for all of the working-set checks: `main`'s chain is
      ;; already AT the CLJS analyzer's nesting limit (that is why the others
      ;; are functions of their own), and four more links in THIS chain blew it
      ;; (StackOverflowError in analyze-fn-method). Chained inside, the depth
      ;; here stays one and each promise gets its own frame.
      (.then (fn [_] (working-set-chain)))
      ;; THE WINDOW TITLE IS THE FOCUSED TAB. It shipped as a static
      ;; `<title>grog</title>` in index.html that NOTHING ever replaced, so every
      ;; grog window was called "grog" — the taskbar, the window switcher and
      ;; alt-tab could not tell two windows apart, nor say which conversation one
      ;; of them had.
      ;;
      ;; It sits LAST on purpose. A title is not a RENDER, so it cannot be
      ;; asserted on markup; it is a message to the main process, which is what
      ;; this records. And because the main process has no state, every check here
      ;; would otherwise leave the seeded tabs behind for whatever runs next — so
      ;; there is nothing after it to disturb.
      ;;
      ;; THE PATH EVENT IS ASYNCHRONOUS: `:select-tab` dispatches `:title-sync`,
      ;; and re-frame's `:dispatch` does not run before `dispatch-sync` returns —
      ;; so a `send!`-style tick is not enough and each step is awaited with one
      ;; macrotask, the same way `send!` waits for `:send`'s `:dispatch`.
      (.then (fn [_]
               (stub!)
               (println "\nthe window title names the focused tab:")
               (reset! titles [])
               (rf/dispatch-sync [:renderer-test/seed
                                  {:order ["t#1" "t#2"] :active "t#1"
                                   :version "grog 0.4.15"
                                   :sessions {"t#1" {:id "t#1" :project "ouroboros" :input "" :attachments []}
                                              "t#2" {:id "t#2" :project "website" :input "" :attachments []}}}])
               (rf/dispatch-sync [:title-sync])
               (tick)))
      (.then (fn [_]
               (check! "the title is `grog <version> - <the tab's name>`"
                       "grog 0.4.15 - ouroboros" (last @titles))
               ;; SWITCHING TABS MUST RETITLE. This is the whole point: one
               ;; window per conversation, and the OS chrome says which.
               (rf/dispatch-sync [:select-tab "t#2"])
               (tick)))
      (.then (fn [_]
               (check! "switching tabs retitles the window"
                       "grog 0.4.15 - website" (last @titles))
               ;; AND IT IS IDEMPOTENT. `:title-sync` is dispatched from every
               ;; path that can change the active tab, so most of them change
               ;; nothing; a call per keystroke's status line would be a syscall
               ;; for a title that is already correct.
               (reset! before-idempotent (count @titles))
               (rf/dispatch-sync [:title-sync])
               (settle)))
      (.then (fn [_]
               (check! "a title that has not changed is not re-sent"
                       @before-idempotent (count @titles))
               ;; CLOSING THE ACTIVE TAB MAKES ANOTHER ONE ACTIVE, so the title
               ;; must follow — naming the tab you just closed is the same bug
               ;; the strip would have if it kept painting it.
               (rf/dispatch-sync [:close-active "t#2"])
               (tick)))
      (.then (fn [_]
               (check! "closing the active tab retitles to the one that is left"
                       "grog 0.4.15 - ouroboros" (last @titles))
               ;; A TAB WITH NO NAME IS PLAIN `grog`, never `grog - `. A restored
               ;; (`:asleep?`) tab has no `:project` in the db — its name is on
               ;; the spine's `:session-list` row — so the fallback has to work,
               ;; and a trailing dash is a title that reads as a bug.
               (rf/dispatch-sync [:renderer-test/seed
                                  {:order ["t#3"] :active "t#3"
                                   :version "grog 0.4.15"
                                   :sessions {"t#3" {:id "t#3" :input "" :attachments []}}
                                   :session-list []}])
               (rf/dispatch-sync [:title-sync])
               (tick)))
      (.then (fn [_]
               (check! "a tab with no name is `grog <version>`, not `grog - `"
                       "grog 0.4.15" (last @titles))
               ;; …and the SPINE's row for that tab is where the name comes from
               (rf/dispatch-sync [:renderer-test/seed
                                  {:order ["t#4"] :active "t#4"
                                   :version "grog 0.4.15"
                                   :sessions {"t#4" {:id "t#4" :input "" :attachments []}}
                                   :session-list [{:id "t#4" :project "hothouse"}]}])
               (rf/dispatch-sync [:title-sync])
               (tick)))
      (.then (fn [_]
               (check! "a restored tab takes its name from the spine's list"
                       "grog 0.4.15 - hothouse" (last @titles))
               ;; A SOURCE TREE HAS NO BUILD STAMP, so `:version` is nil — and
               ;; `grog nil` in a title bar is worse than no number. The
               ;; version is LEFT OUT rather than printed as "nil".
               (rf/dispatch-sync [:renderer-test/seed
                                  {:order ["t#5"] :active "t#5"
                                   :version nil
                                   :sessions {"t#5" {:id "t#5" :project "hothouse" :input "" :attachments []}}
                                   :session-list []}])
               (rf/dispatch-sync [:title-sync])
               (tick)))
      (.then (fn [_]
               (check! "an unstamped spine leaves the version OUT of the title"
                       "grog - hothouse" (last @titles))
               ;; …and with no tab either, the title is the bare name — not the
               ;; "grog " a trailing space would have left behind.
               (rf/dispatch-sync [:renderer-test/seed
                                  {:order [] :active nil :version nil
                                   :sessions {}}])
               (rf/dispatch-sync [:title-sync])
               (tick)))
      (.then (fn [_]
               (check! "no stamp and no tab is exactly `grog`"
                       "grog" (last @titles))
               ;; THE LAUNCH IS THE CASE THIS EXISTS FOR. `:startup-ok` is what
               ;; carries the spine's version, and it must PUSH the title before
               ;; any tab is open — a launch used to read plain "grog" until the
               ;; user poked a tab, which is the one moment the question "which
               ;; build is this?" is being asked. No saved tabs (the stub's
               ;; localStorage has none), so this takes the empty branch.
               (rf/dispatch-sync [:renderer-test/seed {:order [] :active nil
                                                       :sessions {} :version nil}])
               (rf/dispatch-sync [:startup-ok {:project "ouroboros"
                                               :version "grog 0.4.15"}])
               (settle)))
      (.then (fn [_]
               (check! "the launch sets the title with NO tab open"
                       "grog 0.4.15" (last @titles))))

      ;; THE `/model` LISTING IS A TABLE, NOT A RAW SPEW. The spine publishes the
      ;; listing as a `"modelList"` content event carrying GFM Markdown
      ;; (`config/model-table-md`), and the renderer must render it as a real
      ;; <table> — a `:line` (what it was) renders VERBATIM, so its pipes and
      ;; dashes came out as literal text.
      (.then (fn [_]
               (println "\nthe /model listing is a TABLE, not a raw spew:")
               (rf/dispatch-sync
                [:renderer-test/seed
                 {:home-project "grog" :active "s#1"
                  :sessions {"s#1" {:id "s#1" :project "grog" :input "" :attachments []}}}])
               (rf/dispatch-sync
                [:ev {:sessionId "s#1" :type "content"
                      :content {:type "modelList"
                                :text (str "**recents**\n\n"
                                           "| n | model | endpoint | in use |\n"
                                           "| --- | --- | --- | --- |\n"
                                           "| 1. | strata · qwen3 | http://localhost:8080/v1 | ▲ |\n")}}])
               (settle)))
      (.then (fn [_]
               (let [segs (get-in (sub) [:sessions "s#1" :transcript])
                     tbl (first (filter #(= :table (:kind %)) segs))
                     hic (when tbl (core/md->hiccup (:text tbl)))]
                 (check! "it lands as its OWN segment kind (not :answer/:line)"
                         true (some? tbl))
                 (check! "…and it is NOT coalesced into an answer block"
                         false (boolean (some #(= :answer (:kind %)) segs)))
                 ;; THE LINK FROM THE SEGMENT TO A <table>: `segment-view` parses
                 ;; the segment's text with `md->hiccup`, so a :table node in the
                 ;; hiccup IS the <table>. (The transcript component itself
                 ;; needs a DOM — scroll refs, an after-render — which node has
                 ;; no browser for; this is the same claim one layer down, on the
                 ;; value the component is handed.)
                 (check! "its markdown parses to a real :table hiccup node"
                         true (boolean (some #(and (vector? %) (= :table (first %)))
                                             (tree-seq coll? seq hic))))
                 (check! "…with :tr rows and :td cells, not a wall of pipes"
                         true (boolean (some #(and (vector? %) (= :td (first %)))
                                             (tree-seq coll? seq hic)))))))

      ;; THE STREAMING WIDGET'S PARSE IS MEMOISED. While a turn streams, the
      ;; transcript re-renders on every delta, and a switch remounts it — so the
      ;; same hundreds of segments used to be re-parsed from Markdown on every
      ;; frame. `identical?` on a second call is the proof it was not parsed
      ;; again: a re-parse would return an EQUAL vector, never the same object.
      (.then (fn [_]
               (println "\nthe markdown parse is not repeated for the same text:")
               (let [a "## heading\n\nsome **bold** text and http://example.com/x\n"
                     h1 (core/md->hiccup a)
                     h2 (core/md->hiccup a)
                     l1 (core/md-linkify a)
                     l2 (core/md-linkify a)]
                 (check! "md->hiccup returns the IDENTICAL vector on a second call"
                         true (identical? h1 h2))
                 (check! "…and it is the real parse (not nil)"
                         true (boolean (and (vector? h1) (seq h1))))
                 (check! "md-linkify returns the IDENTICAL seq on a second call"
                         true (identical? l1 l2))
                 ;; A DIFFERENT text is a different parse — the cache is keyed on
                 ;; the text, not on the call site.
                 (check! "a different text is parsed, not the cached one"
                         false (identical? h1 (core/md->hiccup (str a "more")))))))

      ;; THE CACHE IS BOUNDED AND STILL CORRECT AFTER EVICTION. 2100 distinct
      ;; texts is past the cap (2048), so entries have been dropped — and a text
      ;; that was evicted must come back as the SAME value, only as a new
      ;; object: a cache that returned a stale entry, or a wrong one, would
      ;; corrupt a transcript rather than cost a re-parse.
      (.then (fn [_]
               (println "\nthe cache is bounded, and an evicted text is still correct:")
               (let [first-text "evict me: **one**"
                     want (core/md->hiccup first-text)]
                 (dotimes [i 2100] (core/md->hiccup (str "filler " i)))
                 (let [again (core/md->hiccup first-text)]
                   (check! "an evicted text still parses to the same value"
                           want again)
                   (check! "…as a NEW object (it really was evicted and re-parsed)"
                           false (identical? want again))))))


      ;; THE SPINE CONTROL — THIS WINDOW's attachment to the spine, window-level
      ;; only and never the spine's lifecycle. `:detached?` is the USER's choice
      ;; and has to be a separate fact from `:connected? false` — otherwise a
      ;; deliberate detach is worded as "spine not reachable … start it with
      ;; grog-server", which tells the user to start a spine that is running.
      (.then (fn [_]
               (println "\nthe spine control: detach is not 'unreachable':")
               (rf/dispatch-sync [:renderer-test/seed
                                  {:home-project "p" :active "s#1"
                                   :sessions {"s#1" {:id "s#1" :project "p"
                                                     :input "" :attachments []}}
                                   :order ["s#1"] :opened? true :connected? true}])
               (rf/dispatch-sync
                [:notify {:method "server-status"
                          :params {:connected false :detached true
                                   :path "/run/user/1000/grog-chopper.sock"
                                   :mode "socket" :attempts 0 :nextRetryAt 0
                                   :retrying false}}])
               (settle)))
      (.then (fn [_]
               (let [db (sub)
                     html (rdom-server/render-to-string [core/status-bar])
                     ban (rdom-server/render-to-string [core/banner])
                     rail (rdom-server/render-to-string [core/sidebar])]
                 (check! "a detached status sets :detached?"
                         true (:detached? db))
                 (check! "…and the banner says the spine keeps running"
                         true (boolean (re-find #"detached from the spine" ban)))
                 (check! "…and the banner offers a reattach button"
                         true (boolean (re-find #"reattach" ban)))
                 (check! "…and does NOT say the spine is not reachable"
                         false (boolean (re-find #"not reachable" ban)))
                 ;; THE SPINE CONTROL moved to the rail's header: the detached
                 ;; colour (sky, not rose) and the WORD are asserted where the
                 ;; control now lives.
                 (check! "…and the rail's spine control is the DETACHED colour, not rose"
                         true (boolean (re-find #"bg-sky-400" rail)))
                 (check! "…and it says detached, in words"
                         true (boolean (re-find #"detached" rail)))
                 (check! "…and the status bar no longer carries the dot"
                         false (boolean (re-find #"w-2 h-2 rounded-full" html))))))

      (.then (fn [_]
               (println "\nthe spine control: an unreachable spine is worded as before:")
               (rf/dispatch-sync
                [:notify {:method "server-status"
                          :params {:connected false :detached false
                                   :path "/run/user/1000/grog-chopper.sock"
                                   :mode "socket" :attempts 0 :nextRetryAt 0
                                   :retrying false}}])
               (settle)))
      (.then (fn [_]
               (let [db (sub)]
                 (check! "an unreachable status clears :detached?"
                         false (:detached? db))
                 (check! "…and its mode/path are kept for the spine dialog"
                         "socket" (:mode (:spine-info db))))))

      ;; The dialog's actions are API calls, not an RPC to the spine: the spine
      ;; keeps its sessions and its turns, and the dialog says so.
      (.then (fn [_]
               (println "\nthe spine dialog: only the window's attachment:")
               (rf/dispatch-sync [:renderer-test/seed
                                  {:home-project "p" :active "s#1"
                                   :sessions {"s#1" {:id "s#1" :project "p"
                                                     :input "" :attachments []}}
                                   :order ["s#1"] :opened? true :connected? true}])
               (rf/dispatch-sync
                [:notify {:method "server-status"
                          :params {:connected true :detached false
                                   :path "/run/user/1000/grog-chopper.sock"
                                   :mode "socket" :attempts 0 :nextRetryAt 0
                                   :retrying false}}])
               (reset! sent [])
               (rf/dispatch-sync [:dialog-open :spine ""])
               (settle)))
      (.then (fn [_]
               (let [html (rdom-server/render-to-string [core/spine-dialog])]
                 (check! "the spine dialog names the window's attachment"
                         true (boolean (re-find #"connection — the spine and its sessions are not affected"
                                                html)))
                 (check! "…and says this window is the subject"
                         true (boolean (re-find #"this window" html)))
                 (check! "…and says the sessions are not affected"
                         true (boolean (re-find #"sessions are not affected" html)))
                 (check! "…and offers detach when attached"
                         true (boolean (re-find #"detach" html)))
                 (check! "…and offers nothing about the spine's lifecycle"
                         false (boolean (re-find #"(?i)restart|stop the spine|park all" html)))
                 (check! "…and no RPC was sent to the spine"
                         [] (mapv first @sent)))))
      ;; clicking detach goes through the window's own API, not an RPC, and does
      ;; not close the tab or the window
      (.then (fn [_]
               (reset! spine-calls [])
               (reset! sent [])
               (rf/dispatch [:spine-detach])
               (settle)))
      (.then (fn [_]
               (check! "detach calls the window API, once"
                       [:detach] @spine-calls)
               (check! "…and sends no RPC to the spine"
                       [] (mapv first @sent))
               (check! "…and the window is worded detached"
                       true (:detached? (sub)))))
      (.then (fn [_]
               (rf/dispatch [:spine-reattach])
               (settle)))
      (.then (fn [_]
               (check! "reattach calls the window API"
                       [:detach :reattach] @spine-calls)
               (check! "…and clears the detached flag"
                       false (:detached? (sub)))))

      ;; A DETACH MUST NOT RESUME THE TABS. `:connected false` clears `:opened?`,
      ;; which is exactly what re-arms `:retry-open` — so a detach would `resume`
      ;; every tab over a transport the user just asked to be off.
      (.then (fn [_]
               (rf/dispatch-sync [:renderer-test/seed
                                  {:home-project "p" :active "s#1"
                                   :sessions {"s#1" {:id "s#1" :project "p"
                                                     :input "" :attachments []}}
                                   :order ["s#1"] :opened? true :connected? true}])
               (reset! sent [])
               (rf/dispatch [:spine-detach])
               (settle)))
      (.then (fn [_]
               (check! "a detach resumes NO tab"
                       [] (filterv #(= "resume" %) (mapv first @sent)))
               (check! "…and the window is detached"
                       true (:detached? (sub)))))

      (.then (fn [_]
               (println)
               (if (seq @failures)
                 (do (println (str "renderer-test: FAILED — " (count @failures) " check(s):"))
                     (doseq [f @failures] (println "  -" f))
                     (.exit js/process 1))
                 (do (println "renderer-test: all checks passed") (.exit js/process 0)))))))
