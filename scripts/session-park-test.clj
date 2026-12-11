#!/usr/bin/env bb
;; PARK / RESUME, THROUGH THE REAL ADAPTER — no model, no network, no window.
;;
;;   clojure -M scripts/session-park-test.clj
;;
;; The claim being tested is the whole point of the change: *a session is a file,
;; so putting it down does not lose it, and picking it up gets the CONVERSATION
;; back.* `scripts/session-store-test.clj` proves the file round-trips; this
;; proves the ADAPTER drives it — that detach keeps the record, that resume
;; reloads the message list into a session the loop will actually replay, and
;; that destroy is the only thing that removes it.
;;
;; It deliberately does NOT open an LLM. `prompt!` is only ever called far enough
;; to prove a resumed session accepts one; the conversation is asserted from the
;; message atom, not from a model's reply.
(require '[clojure.java.io :as io]
         '[grog.client :as client]
         '[grog.client.loop :as loop-adapter]
         '[grog.session-store :as ss]
         '[grog.wire :as wire])

;; --- a throwaway config+projects home (via re-exec) --------------------------
;;
;; The session store writes under the PROJECTS home (`~/grog-projects/<proj>/
;; state/sessions/` by default). A test that lets that happen pollutes the
;; developer's real project list, so the config home and the projects dir both
;; point into a temp tree — and pointing at them has to happen in the ENVIRONMENT
;; before `grog.config` is first read, hence the re-exec.
(def ^:private tmp (str (System/getProperty "java.io.tmpdir")
                        "/grog-park-test-proj-" (System/currentTimeMillis)))
(when-not (= "1" (System/getenv "GROG_PARK_TEST_CHILD"))
  (.mkdirs (io/file tmp "config"))
  (.mkdirs (io/file tmp "projects"))
  (spit (io/file tmp "config" "grog.edn")
        (pr-str {:projects {:dir (str tmp "/projects")}}))
  (let [pb (doto (ProcessBuilder.
                  ["clojure" "-M" (str (System/getProperty "user.dir")
                                       "/scripts/session-park-test.clj")])
             (.redirectErrorStream true))]
    (.put (.environment pb) "GROG_PARK_TEST_CHILD" "1")
    (.put (.environment pb) "GROG_CONFIG_HOME" (str tmp "/config"))
    (.put (.environment pb) "GROG_TEST_DIR" tmp)
    (let [pr (.start pb)]
      (with-open [r (io/reader (.getInputStream pr))]
        (doseq [line (line-seq r)] (println line)))
      (doseq [f (reverse (file-seq (io/file tmp)))]
        (try (io/delete-file f true) (catch Throwable _ nil)))
      (System/exit (.waitFor pr))))
  (System/exit 0))


(def failures (atom 0))
(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

;; no MCP subprocesses and no model: this test is about the RECORD's lifecycle
(System/setProperty "GROG_MCP_ENABLED" "0")
(spit (io/file (System/getProperty "java.io.tmpdir") "noop") "")
(require '[grog.config :as config])

(client/set-impl! (loop-adapter/->LoopClient))

(def ^:private proj "park-test-proj")

(println "\n=== 1. a new session is on disk from the moment it exists ===")
;; ON DISK, BUT NOT A ROW. The record is what makes the id findable after a
;; park — so `ensure-live!` can wake the tab — and it holds no conversation, so
;; the sessions list does not show it (see `session-store/blank?`).
(def opened (client/open! {:project proj}))
(def id1 (:id opened))
(check! "open mints a uuid id, not a nanoTime" true
        (boolean (re-matches #".+#[0-9a-f\-]{36}" id1)))
(check! "and its record is already readable"
        id1 (:id (ss/find-record id1)))
(check! "the record says parked (nothing has run)" :parked
        (ss/observed-state (ss/find-record id1)))
(check! "…and that record is BLANK: a ticket for the id, not a conversation" true
        (boolean (ss/blank? (ss/find-record id1))))
(check! "…so the sessions list does not show a row for it" nil
        (some (fn [r] (when (and (= (str id1) (str (:id r))) (not (:live? r))) r))
              (client/sessions)))

(println "\n=== 2. opening the same project AGAIN reuses the session ===")
(def opened2 (client/open! {:project proj}))
(check! "the same id comes back — a reconnect does not fork the conversation"
        id1 (:id opened2))
(check! "…and it is reported as a reuse, not a fresh session" true
        (boolean (:reused? opened2)))

(println "\n=== 3. park / close keeps; destroy removes ===")
(def parked (client/park! id1))
(check! "park is accepted for an idle session" true (boolean (:ok parked)))
(check! "the record is still there (a park is not a delete)" id1
        (:id (ss/find-record id1)))
;; THE RECORD IS STILL THERE (above), which is what a park must keep: the id
;; stays findable, so the next prompt wakes it. It is still NOT a row, because it
;; never held a conversation — the row appears the moment one exists (section 4).
(check! "parking it keeps the record, and the record is still blank" true
        (boolean (ss/blank? (ss/find-record id1))))
(check! "…and the list still has no row for it" nil
        (some (fn [r] (when (and (= (str id1) (str (:id r))) (not (:live? r))) r))
              (client/sessions)))
;; AND REOPENING THE PROJECT REUSES THAT TICKET, rather than minting a second
;; empty session beside it — otherwise every open-after-park of a project that
;; has never spoken leaves one more ticket on disk.
(def reopened-blank (client/open! {:project proj}))
(check! "the next open reuses the same ticket, so no second blank appears" id1
        (:id reopened-blank))
(check! "…and the project still has exactly ONE record on disk" 1
        (count (ss/list-records proj)))

;; REOPENED ABOVE, SO IT IS LIVE — `resume` on a live session answers
;; `:reused?`, which is the honest distinction: nothing was loaded from disk.
;; The load path is pinned in `session-snapshot-test` section 2 and in section 6
;; below, where the session really is parked first.
(def resumed (client/resume! id1))
(check! "resume brings the SAME id back" id1 (:id resumed))
(check! "…and says it was a reuse, since the open above woke it" true
        (boolean (or (:resumed? resumed) (:reused? resumed))))
(check! "it is a live session again" true
        (contains? (set (map :id (client/sessions))) id1))

(println "\n=== 4. the CONVERSATION survives the round trip ===")
;; Reach into the adapter's per-session atoms the way the loop does. There is no
;; model here, so the turn is simulated at the level the park actually saves: the
;; message list the next `run-turn!` replays.
(def sess-1 (first (filter #(= id1 (:id %)) (vals @(deref (var loop-adapter/!sessions))))))
(check! "the adapter really has a live session atom" true (some? sess-1))

;; A conversation, written where the loop keeps it.
(let [convo [{:role "user" :content "which files are in the rpms dir?"}
             {:role "assistant" :content "three: a, b, c"}]]
  (reset! (:messages sess-1) convo)
  ;; save it the way a turn end does
  ((:persist! sess-1))
  (check! "the record on disk has the conversation" 2
          (count (:messages (ss/find-record id1))))
  ;; park it and resume it: the atom must come back populated
  (client/park! id1)
  (check! "and it survives the park (still on disk)" 2
          (count (:messages (ss/find-record id1))))
  (client/resume! id1)
  (def sess-2 (first (filter #(= id1 (:id %)) (vals @(deref (var loop-adapter/!sessions))))))
  (check! "resume loaded the conversation into the NEW session's message list"
          convo @(:messages sess-2))
  (check! "the last user line is remembered for the session list" true
          (boolean (some #(and (= id1 (:id %)) (= "which files are in the rpms dir?" (:last-user %)))
                         (client/sessions)))))

(println "\n=== 5. destroy is the only thing that removes it ===")
(client/destroy! id1)
(check! "the record is gone" nil (ss/find-record id1))
(check! "and it is out of the session list" false
        (boolean (some #(= id1 (:id %)) (client/sessions))))
(check! "resuming a destroyed session is an error, not a silent empty session" true
        (try (client/resume! id1) false (catch Exception _ true)))

;; ---------------------------------------------------------------------------
;; 6. RESTORING A SESSION MUST GIVE THE CLIENT A REVIEWABLE CONVERSATION
;;
;; 5's resume went through the ADAPTER, and the adapter was never the broken
;; layer: the bug was in what the SERVER RETURNS over the wire, which the adapter
;; test cannot see. Two defects, both reported as "when we restore a session, we
;; should be reattaching to the dialog we had ... so it can be reviewed":
;;
;;   (a) `resume` returned NO `:messages-count`. The renderer's only signal for
;;       "this tab has history to paint" is `(:resumed? snap)` AND a non-zero
;;       `:messages-count`, so the gate could NEVER pass and the stored
;;       conversation was never asked for — the tab came back blank with the
;;       conversation sitting on disk, `history` holding it the whole time.
;;
;;   (b) `resume` wired NO event forwarder (only `open-session!` did), so a
;;       resumed session had a subscriber set of ZERO: its output reached no
;;       client at all. A restored tab was connected, promptable, and MUTE.
;;
;; So this drives the REAL server handler and asserts the CONTRACT the renderer
;; depends on, in terms the renderer uses.

(println "\n=== 6. the restore path returns a reviewable conversation ===")

(require '[grog.session-store :as session-store])
(require '[grog.server])

(def ^:private rpc-events (atom []))
(defn- rpc
  "Drive the real server handler. `broadcast!` captures what would reach a client,
  which is how the event-forwarder half is observed."
  [method params]
  (let [handle (deref (var grog.server/handle-request))
        out (atom [])]
    (handle (fn [msg] (swap! out conj msg))
            (fn [kind payload] (swap! rpc-events conj [kind payload]))
            (atom {})
            ;; EVERY frame declares the wire version — see src/grog/wire.clj.
            ;; A test client that skipped it would be refused like any stale UI.
            {:jsonrpc "2.0" :id 1 :method method :params params
             :wire wire/protocol-version})
    (first @out)))
(defn- rpc-result [method params] (:result (rpc method params)))

;; a session with a real conversation, parked, then restored over the wire.
;; ORDER MATTERS: park FIRST, then write the record. A live session's park writes
;; the record from the in-memory (still empty) message list, so saving before
;; parking gets overwritten — which is exactly the trap this test fell into once.
(def r-id (:id (rpc-result "open" {:project proj})))
(rpc-result "park" {:id r-id})
(let [rec (session-store/record {:id r-id :project proj
                                 :snapshot {:model "m1"} :status :parked
                                 :turns 1
                                 :messages [{:role "user" :content "restore me"}
                                            {:role "assistant" :content "restored"}]})]
  (session-store/save! (assoc rec :pid 999999)))
(check! "the parked record really holds the conversation"
        2 (count (:messages (session-store/find-record r-id))))

(let [snap (rpc-result "resume" {:id r-id})]
  (check! "resume says it was resumed" true (boolean (:resumed? snap)))
  (check! "…and reports a MESSAGE COUNT — the renderer's replay gate (a)"
          true (pos? (long (or (:messages-count snap) 0))))
  (check! "the gate the renderer actually evaluates now passes"
          true (boolean (and (:resumed? snap)
                             (pos? (long (or (:messages-count snap) 0))))))
  (check! "…and the count is the real one, not a constant"
          2 (:messages-count snap)))

;; (b) the restored session must have an event forwarder, or its output is lost.
;; Observed through the adapter's own state — the same thing `open-session!` wires.
(let [sess (get @(deref (var loop-adapter/!sessions)) r-id)]
  (check! "a RESUMED session is wired to broadcast (b) — it was mute with 0 subscribers"
          1 (count @(:subs (:state sess)))))

(check! "and its conversation is retrievable for the replay"
        2 (count (rpc-result "history" {:id r-id})))

(check! "re-resuming a LIVE session does not double-wire"
        1 (do (rpc-result "resume" {:id r-id})
              (count @(:subs (:state (get @(deref (var loop-adapter/!sessions)) r-id))))))

(client/destroy! r-id)

;; ---------------------------------------------------------------------------
;; 7. THE SESSION MAP MUST CARRY THE HANDLERS THE ADAPTER CALLS
;;
;; Reported 2026-11-14: "I'm still getting 'stop failed' messages." The Stop
;; button had been fixed TWICE at the transport and loop layers, and
;; `stop-cancel-test.clj` proves a stop interrupts a live stream, a blocked read,
;; and a running tool step. Every click STILL printed "[grog] stop failed",
;; because the layer BELOW all of that had lost one key:
;;
;;   LoopClient.stop!  ->  ((:stop! s))       ; s = the session map
;;   sess-map          ->  {… :connect! … :destroy! …}     ; no :stop!
;;
;; `((nil))` throws "Cannot invoke clojure.lang.IFn.invoke()", `client/stop!`
;; propagates it, the JSON-RPC frame comes back -32603, and the renderer's
;; `.catch` prints `[grog] stop failed` — on a session where stopping was
;; perfectly possible. A rewrite of this map (adding the atoms the sessions list
;; reads) dropped `:stop!` and nothing tested the map's SHAPE: every existing stop
;; test drives `stop-fn!` directly, which is one layer ABOVE the break.
;;
;; So this asserts the CONTRACT — each handler the record dereferences is present
;; and callable — rather than re-testing cancellation. It is cheap, and it is the
;; layer that actually broke.
(println "\n=== 7. the adapter's session map carries the handlers it dereferences ===")

(let [open-id (:id (rpc-result "open" {:project proj}))
      sess (get @(deref (var loop-adapter/!sessions)) open-id)]
  (check! "open produced a live session to inspect" true (some? sess))
  ;; Every `((:x! s))` in `LoopClient` needs its key. Listing them explicitly is
  ;; the point: a new one added to the record but forgotten in the map fails HERE.
  (doseq [k [:stop! :detach! :destroy! :persist!
             :connect! :set-model! :set-trust! :touch!]]
    (check! (str "session map has " k " and it is callable") true (ifn? (get sess k))))
  ;; AND THE ONE THE USER ACTUALLY PRESSED. `stop` on a live session with no turn
  ;; in flight must return cleanly — that is exactly the click that used to error.
  ;; Asserted through the PUBLIC adapter call, not `(:stop! s)`, so a future
  ;; rewrite of either half is caught.
  (check! "client/stop! on a LIVE session does not throw (this was 'stop failed')"
          true (try (client/stop! open-id) true
                    (catch Throwable e (println "        threw:" (.getMessage e)) false)))
  (client/destroy! open-id))

;; tidy up the project dir this test made
(doseq [f (reverse (file-seq (io/file (str (System/getProperty "user.home"))
                                      "grog-projects" proj)))]
  (try (io/delete-file f true) (catch Throwable _ nil)))

(println)
(if (pos? @failures)
  (do (println (str "session-park-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "session-park-test: all checks passed") (System/exit 0)))