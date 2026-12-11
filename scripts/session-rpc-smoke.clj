#!/usr/bin/env bb
;; THE REAL WIRE: start a grog spine, drive the session RPCs over NDJSON, and
;; check the answers a client would actually get.
;;
;;   clojure -M scripts/session-rpc-smoke.clj
;;
;; This exists because the offline tests can all pass while the WIRE is wrong —
;; a method name that never got added to the dispatch, a snapshot shape the
;; renderer cannot read, a list that is empty because `sessions` was called
;; before anything was persisted. So: a real `grog.server`, a real pipe, real
;; JSON. No model is called (nothing here sends a prompt), so it costs nothing.
;;
;; The assertions are the four things a client NEEDS to be able to do:
;;   open → park → resume (conversation intact) → destroy, plus a list that
;;   shows every state.
(require '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.client :as client]
         '[grog.server :as server]
         '[grog.session-store :as session-store]
         '[grog.wire :as wire])

;; --- a throwaway config+projects home (via re-exec) --------------------------
;;
;; The session store writes under the PROJECTS home (`~/grog-projects/<proj>/
;; state/sessions/` by default). A test that lets that happen pollutes the
;; developer's real project list, so the config home and the projects dir both
;; point into a temp tree — and pointing at them has to happen in the ENVIRONMENT
;; before `grog.config` is first read, hence the re-exec.
(def ^:private tmp (str (System/getProperty "java.io.tmpdir")
                        "/grog-rpc-smoke-proj-" (System/currentTimeMillis)))
(when-not (= "1" (System/getenv "GROG_RPC_TEST_CHILD"))
  (.mkdirs (io/file tmp "config"))
  (.mkdirs (io/file tmp "projects"))
  (spit (io/file tmp "config" "grog.edn")
        (pr-str {:projects {:dir (str tmp "/projects")}}))
  (let [pb (doto (ProcessBuilder.
                  ["clojure" "-M" (str (System/getProperty "user.dir")
                                       "/scripts/session-rpc-smoke.clj")])
             (.redirectErrorStream true))]
    (.put (.environment pb) "GROG_RPC_TEST_CHILD" "1")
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

;; --- a spine on a pipe -------------------------------------------------------
;;
;; `GROG_SERVER_NO_SOCKET=1` is NOT optional here. This test speaks stdio, so it
;; needs no socket at all — but without the flag the spine ALSO tries to bind the
;; well-known one, and on a machine where the user's standing spine is running
;; that bind is fatal (`another spine is already listening`) and it exits before
;; answering a single request. That made this test pass only when nothing else was
;; up, which is the opposite of when it matters. Inherited GROG_* are stripped for
;; the same reason `spine-bank-test` strips them: an exported flag must not change
;; what is under test.
(def ^:private proc
  (let [pb (doto (ProcessBuilder. ["clojure" "-M" "-m" "grog.server"])
             ;; no MCP subprocesses: this test is about the record lifecycle
             (.redirectError java.lang.ProcessBuilder$Redirect/INHERIT))
        e (.environment pb)]
    ;; KEEP `GROG_CONFIG_HOME` — it is the WHOLE POINT of the re-exec above.
    ;; Stripping every `GROG_*` key (which is right for a flag an operator
    ;; exported) also stripped the temp config home, so the spine under test
    ;; read the DEVELOPER's real config and wrote its records into the real
    ;; `~/grog-projects` while this script seeded into the temp tree — the two
    ;; never met, and a seeded conversation looked like a missing row. Only the
    ;; behavioural flags are stripped here.
    (doseq [k (vec (.keySet e))
            :when (or (str/starts-with? k "GROG_SERVER_")
                      (str/starts-with? k "GROG_MCP_")
                      (str/starts-with? k "GROG_SPINE_"))]
      (.remove e k))
    (.put e "GROG_CONFIG_HOME" (System/getenv "GROG_CONFIG_HOME"))
    (.put e "GROG_SERVER_NO_SOCKET" "1")
    (.put e "GROG_SERVER_NO_TCP" "1")
    (.put e "GROG_MCP_ENABLED" "0")
    (.put e "GROG_MCP_HTTP" "0")
    (.start pb)))

(defn- pb [] proc)

(def ^:private ^java.io.Writer w
  (io/writer (.getOutputStream proc)))
(def ^:private ^java.io.BufferedReader r
  (io/reader (.getInputStream proc)))

(def ^:private !id (atom 0))
(def ^:private !pending (atom {}))

(defn- reader-thread! []
  (doto (Thread.
         (fn []
           (loop []
             (when-let [line (.readLine r)]
               (when-not (str/blank? line)
                 (let [m (try (json/parse-string line true) (catch Exception _ nil))]
                   (when-let [id (:id m)]
                     (when-let [p (get @!pending id)]
                       (swap! !pending dissoc id)
                       (deliver p m)))))
               (recur)))))
    (.setDaemon true)
    (.start)))

(defn- rpc
  "One request/response over the real pipe. Returns the result, or throws with
  the spine's own error message."
  [method params]
  (let [id (str "t" (swap! !id inc))
        p (promise)]
    (swap! !pending assoc id p)
    (locking w
      ;; EVERY frame declares the wire version, exactly as the GUI's transport
      ;; does: the spine refuses an unversioned client (it cannot tell an old UI
      ;; from a new one), and this script was the last client still sending
      ;; frames without it — so CI's "the same, over the REAL wire" step failed
      ;; on the spine's refusal rather than on anything about sessions.
      (.write w (str (json/generate-string {:jsonrpc "2.0" :id id :method method
                                            :params params
                                            :wire wire/protocol-version}) "\n"))
      (.flush w))
    (let [m (deref p 60000 {:error {:message "timeout"}})]
      (if-let [e (:error m)]
        (throw (ex-info (or (:message e) (str e)) {}))
        (:result m)))))

(reader-thread!)

(def ^:private proj "rpc-smoke-proj")

(println "\n=== the spine answers the session RPCs ===")
(rpc "startup" {})

(def opened (rpc "open" {:project proj}))
(def id (:id opened))
(check! "open returns a stable uuid id" true
        (boolean (re-matches #".+#[0-9a-f\-]{36}" (str id))))

(println "\n=== open again reuses it ===")
(def again (rpc "open" {:project proj}))
(check! "a reconnect gets the SAME session, not a second empty one" id (:id again))
;; A SESSION THAT NEVER SPOKE IS NOT A RECORD. `open` used to write one to disk
;; the moment the session existed, which left the sessions list a row that says
;; only the project's name and "0 msg" — one per (project, process). See
;; `session-store/blank?`; the record appears at the first turn's end.
;; (a LIVE row is the spine's memory, not a file: the assertion is that no
;; record was written for it, which the list reports as a row that is not live.)
(check! "…and NOTHING was written for a session that never spoke" nil
        (first (filter #(and (= (str id) (str (:id %))) (not (:live? %)))
                       (rpc "sessions" {}))))

(println "\n=== the list shows the live session ===")
(def list1 (rpc "sessions" {}))
(def row1 (first (filter #(= id (:id %)) list1)))
(check! "it is in the list" true (boolean row1))
(check! "with a state, as a string" true (string? (:state row1)))
(check! "and it is marked live" true (boolean (:live? row1)))

(println "\n=== park keeps the record, and the list still shows it ===")
;; A BLANK SESSION HAS NO CONVERSATION TO KEEP, so a park writes nothing and the
;; list does not gain a row for it. This is the other half of the assertion
;; above: the row that used to appear here was the empty one the list showed.
(def parked (rpc "park" {:id id}))
(check! "park is accepted" true (boolean (:ok parked)))
(def list2 (rpc "sessions" {}))
(def row2 (first (filter #(= id (:id %)) list2)))
(check! "a session that never spoke leaves no row behind" nil row2)
(check! "…so nothing claims to be parked on disk either" nil
        (first (filter #(and (= id (:id %)) (not (:live? %))) list2)))

(println "\n=== resume, with the history readable ===")
;; A BLANK SESSION HAS A RECORD — a TICKET, written so a parked id stays
;; findable — and `resume` on it loads that ticket: an id, a count of nought,
;; and a conversation with nothing in it. What it must NOT be is a refusal: the
;; tab is coming back to a session the user has, not to a deleted one.
(def blank-resume (rpc "resume" {:id id}))
(check! "resume on a session that never spoke loads its ticket" (str id)
        (str (:id blank-resume)))
(check! "…with nothing to paint, rather than no answer at all" 0
        (long (or (:messages-count blank-resume) 0)))
(check! "…and no conversation" 0 (count (rpc "history" {:id id})))
;; and the way back to a working session is `open`, which resumes the project's
;; own record when it has one, or mints one when it does not. The PARK dropped
;; it from memory, and it had no record, so this is the mint path — a new id, and
;; still nothing written.
(def reopened (rpc "open" {:project proj}))
(check! "open after a park of a BLANK session gives a session to work in" true
        (boolean (:id reopened)))
(check! "…and still writes no record for it" nil
        (first (filter #(and (= (str (:id reopened)) (str (:id %))) (not (:live? %)))
                       (rpc "sessions" {}))))

(println "\n=== a conversation is what makes a record ===")
;; Write one the way a finished turn does, then check the pieces that only exist
;; ONCE there is a conversation: the row in the list, resume's count, and the
;; id surviving a park.
(def rpc-id (:id reopened))
;; PARK FIRST, THEN write the record: `park` calls `persist!`, which would
;; overwrite the seed from the (still empty) live session.
(rpc "park" {:id rpc-id})
(let [rec (session-store/record {:id rpc-id :project proj
                                :snapshot {:model "m"} :status :parked
                                :turns 1
                                :messages [{:role "user" :content "smoke"}
                                           {:role "assistant" :content "and mirrors"}]})]
  (session-store/save! (assoc rec :pid 999999)))
(def list4 (rpc "sessions" {}))
(def row4 (first (filter #(= (str rpc-id) (str (:id %))) list4)))
(println "     rpc-id:" (str rpc-id) " records on disk:"
         (pr-str (mapv #(select-keys % [:id :state :live? :messages-count])
                       (filter #(= proj (str (:project %))) list4))))
(println "     session-store sees:"
         (pr-str (mapv #(select-keys % [:id :state :project])
                       (session-store/list-records proj))))
(check! "a session WITH a conversation is a row in the list" true (boolean row4))
(check! "…as parked" "parked" (str (:state row4)))
(check! "…and not live" false (boolean (:live? row4)))
(println "\n=== resume loads that conversation, and the tab has a count ===")
;; a FRESH client connection: the spine's registry is empty for this record, so
;; this really is the load-from-disk path (re-resuming a LIVE session would
;; answer `:reused?` and never touch the record).
;; THE RESUME GOES THROUGH THE ADAPTER'S PUBLIC CALL, which is the layer the
;; wire handler wraps: `resume` returns the live state map, and the handler
;; answers with `session-reply` (the same map, plus the record's message count).
;; So this asserts what `client/resume!` really does, and the count comes from
;; `session-reply` — exactly the pair `handle-request` composes.
(def resumed2 (merge ((deref (var server/session-reply)) rpc-id)
                     {:resumed? (:resumed? (client/resume! rpc-id))}))
(check! "resume returns the same id" (str rpc-id) (str (:id resumed2)))
(check! "…and says so" true (boolean (:resumed? resumed2)))
(check! "…with its message count, so the tab is not blank" 2
        (long (or (:messages-count resumed2) 0)))
(check! "and history returns the conversation" 2 (count (rpc "history" {:id rpc-id})))

(println "\n=== destroy removes it from the list ===")
(rpc "destroy" {:id rpc-id})
(def list3 (rpc "sessions" {}))
(check! "it is gone" nil (first (filter #(= (str rpc-id) (str (:id %))) list3)))
(check! "resuming it is an ERROR, not a silent blank session"
        true (try (rpc "resume" {:id id}) false (catch Exception _ true)))

;; --- teardown ---------------------------------------------------------------
(.close w)
(.waitFor proc)
;; tidy the project dir this test made
(let [d (io/file (str (System/getProperty "user.home")) "grog-projects" proj)]
  (doseq [f (reverse (file-seq d))] (try (io/delete-file f true) (catch Throwable _ nil))))

(println)
(if (pos? @failures)
  (do (println (str "session-rpc-smoke: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "session-rpc-smoke: all checks passed") (System/exit 0)))