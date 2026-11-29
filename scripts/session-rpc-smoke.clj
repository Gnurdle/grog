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
    (doseq [k (vec (.keySet e))] (when (str/starts-with? k "GROG_") (.remove e k)))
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

(println "\n=== the list shows the live session ===")
(def list1 (rpc "sessions" {}))
(def row1 (first (filter #(= id (:id %)) list1)))
(check! "it is in the list" true (boolean row1))
(check! "with a state, as a string" true (string? (:state row1)))
(check! "and it is marked live" true (boolean (:live? row1)))

(println "\n=== park keeps the record, and the list still shows it ===")
(def parked (rpc "park" {:id id}))
(check! "park is accepted" true (boolean (:ok parked)))
(def list2 (rpc "sessions" {}))
(def row2 (first (filter #(= id (:id %)) list2)))
(check! "the parked session is STILL listed (from disk)" true (boolean row2))
(check! "…as parked" "parked" (:state row2))
(check! "…and no longer live" false (boolean (:live? row2)))

(println "\n=== resume, with the history readable ===")
(def resumed (rpc "resume" {:id id}))
(check! "resume returns the same id" id (:id resumed))
(check! "…and says so" true (boolean (:resumed? resumed)))
(def hist (rpc "history" {:id id}))
(check! "history is a vector (empty for a session that never spoke)" true (vector? hist))

(println "\n=== destroy removes it from the list ===")
(rpc "destroy" {:id id})
(def list3 (rpc "sessions" {}))
(check! "it is gone" nil (first (filter #(= id (:id %)) list3)))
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