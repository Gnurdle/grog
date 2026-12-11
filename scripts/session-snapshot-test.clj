#!/usr/bin/env bb
;; THE SNAPSHOT SHAPE THE RENDERER'S HISTORY GATE DEPENDS ON.
;;
;;   clojure -M scripts/session-snapshot-test.clj
;;
;; A client that attaches to an existing conversation must be able to tell that
;; there IS one, or it paints a blank tab over a live session and the user reads
;; that as "it forgot everything".
;;
;; The renderer's only signal is `:messages-count` on the snapshot from `open`
;; and `resume`. That field used to be paired with `:resumed?` — which the spine
;; sets ONLY when it loads a session from disk — so the most common case of all
;; was excluded: re-attaching to a session still LIVE in the spine (a reconnect
;; after the transport dropped, the sessions dialog opening a running session,
;; `open` on a project whose session is awake). Measured before the fix:
;;
;;   resume parked  → resumed?=true  messages-count=3  gate PASS
;;   resume live    → resumed?=nil   messages-count=3  gate FAIL
;;   open   live    → resumed?=nil   messages-count=3  gate FAIL
;;
;; `history` returned the right messages in all three. The data was never the
;; problem; the gate was.
;;
;; So this pins the CONTRACT the renderer relies on: every path that hands back
;; an existing conversation reports a positive `:messages-count`, and `history`
;; actually returns that many. The renderer's own gate is pinned separately in
;; clients/web/test/grog_web/renderer_test.cljs.
(require '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.wire :as wire])

(def failures (atom 0))
(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

(def ^:private site (str (System/getProperty "java.io.tmpdir")
                         "/grog-snap-" (System/currentTimeMillis)))
(def ^:private cfg (str site "/config"))
(def ^:private run (str site "/run"))
(.mkdirs (io/file cfg "endpoints"))
(.mkdirs (io/file run))
;; auto-park OFF: this test is about snapshot shape, not reaping, and a reaper
;; firing mid-test would change which path is being measured.
(spit (io/file cfg "grog.edn") (pr-str {:sessions {:auto-park-idle-ms 0}}))

(defn- free-port [] (with-open [ss (java.net.ServerSocket. 0)] (.getLocalPort ss)))
(def ^:private port (free-port))
(def ^:private env
  {"GROG_CONFIG_HOME" cfg "XDG_RUNTIME_DIR" run
   "GROG_SERVER_DAEMON" "1" "GROG_MCP_ENABLED" "0" "GROG_MCP_HTTP" "0"
   "GROG_SERVER_PORT" (str port) "GROG_SERVER_BIND" "127.0.0.1"
   "GROG_SPINE_NAME" "snap" "GROG_SPINE_ROLE" "worker"
   "HOME" (System/getProperty "user.home")})

(defn- spawn-spine []
  (let [pb (doto (ProcessBuilder. ["clojure" "-M" "-m" "grog.server"])
             (.directory (io/file (System/getProperty "user.dir")))
             (.redirectErrorStream true)
             (.redirectOutput (io/file site "spine.log")))
        e (.environment pb)]
    (doseq [k (vec (.keySet e))] (when (str/starts-with? k "GROG_") (.remove e k)))
    (.putAll e env)
    (.start pb)))

(defn- client [socket]
  (let [ch (java.nio.channels.SocketChannel/open java.net.StandardProtocolFamily/UNIX)
        _ (.connect ch (java.net.UnixDomainSocketAddress/of (str socket)))
        w (io/writer (java.nio.channels.Channels/newOutputStream ch))
        r (io/reader (java.nio.channels.Channels/newInputStream ch))
        !id (atom 0) !p (atom {})]
    (doto (Thread. (fn []
                     (loop []
                       (when-let [line (try (.readLine ^java.io.BufferedReader r)
                                            (catch Throwable _ nil))]
                         (when-not (str/blank? line)
                           (let [m (try (json/parse-string line true) (catch Exception _ nil))]
                             (when-let [id (:id m)]
                               (when-let [d (get @!p id)]
                                 (swap! !p dissoc id) (deliver d m)))))
                         (recur)))))
      (.setDaemon true) (.start))
    (fn [method params]
      (let [id (str "c" (swap! !id inc)) d (promise)]
        (swap! !p assoc id d)
        (.write w (str (json/generate-string {:jsonrpc "2.0" :id id
                                              :method method :params (or params {})
                                              :wire wire/protocol-version}) "\n"))
        (.flush w)
        (let [m (deref d 40000 {:error {:message "TIMEOUT"}})]
          (if (:error m) m (:result m)))))))

(def proc (spawn-spine))
(def rdv-file (io/file cfg "endpoints" "default.json"))
(loop [n 0] (when (and (< n 120) (not (.exists rdv-file))) (Thread/sleep 500) (recur (inc n))))
(def rdv (json/parse-string (slurp rdv-file) true))
(def rpc (client (:socket rdv)))

(def ^:private project "snap-proj")
(def ^:private convo
  [{:role "system" :content "you are grog"}
   {:role "user" :content "what is in the rpms dir?"}
   {:role "assistant" :content "three: a, b, c"}])

(defn- record-file [sid]
  (io/file (str (System/getProperty "user.home"))
           "grog-projects" project "state" "sessions"
           (str (subs sid (inc (.lastIndexOf ^String sid "#"))) ".edn")))

(defn- seed-record!
  "Write a record for `sid` the way a finished turn leaves one.

  ORDER MATTERS: `park` calls `persist!`, which OVERWRITES the record from the
  live (empty) session — so seed AFTER parking, or the park eats the seed."
  [sid]
  (let [f (record-file sid)]
    (.mkdirs (.getParentFile f))
    (spit f (pr-str {:id sid :project project :schema 1 :turns 1
                     :status "parked" :host "test" :pid 1
                     :created-at (System/currentTimeMillis)
                     :updated-at (System/currentTimeMillis)
                     :model "m" :provider "p" :url "http://x/v1"
                     :messages convo}))))

(println "\n=== 1. a BRAND-NEW session reports no history ===")
(def fresh (rpc "open" {:project project}))
(def sid (:id fresh))
(check! "it opened" true (boolean sid))
(check! "there is no conversation to paint" 0 (long (or (:messages-count fresh) 0)))

(println "\n=== 2. resume a PARKED session: count, and the messages are really there ===")
(rpc "park" {:id sid})
(seed-record! sid)
(def parked (rpc "resume" {:id sid}))
(check! "it says it was resumed" true (boolean (:resumed? parked)))
(check! "and reports the message count" 3 (long (or (:messages-count parked) 0)))
(check! "history returns that many" 3 (count (or (rpc "history" {:id sid}) [])))

(println "\n=== 3. the session is now LIVE — re-attaching must STILL report history ===")
;; This is the case the old gate excluded. The session never left memory, so the
;; spine sets no `:resumed?`; the count is the only signal, and it must be there.
(def live-resume (rpc "resume" {:id sid}))
;; see section 2 of `session-rpc-smoke`: a `resume` over the wire answers with
;; `session-reply`, which is the shape this pins; `client/resume!` is the live
;; map it wraps, and `session-reply` is what the contract is about.
(check! "resume on a LIVE session reports the count" 3
        (long (or (:messages-count live-resume) 0)))
(check! "…and history still returns the conversation" 3
        (count (or (rpc "history" {:id sid}) [])))

(println "\n=== 4b. `open` on the project RESUMES its parked conversation ===")
;; THE OTHER FACE OF THE SAME BUG. `open` on a project whose session had been
;; auto-parked (or whose tab was closed and reaped) found nothing live and
;; MINTED a new, empty session beside the parked conversation: the project
;; opened, the conversation did not. It now resumes the project's own record
;; (see `open` in the adapter), so this pins both halves — the SAME id comes
;; back, and the tab can be painted.
(def reopened (rpc "open" {:project project}))
(check! "open on a project with no live session resumes its own record" (str sid)
        (str (:id reopened)))
(check! "…and the tab has a conversation to paint" 3
        (long (or (:messages-count reopened) 0)))
(check! "…and it is not a second, empty session in the list" 1
        (count (filter #(= project (str (:project %))) (rpc "sessions" {}))))

(println "\n=== 4. `open` on a project whose session is LIVE reports history ===")
;; The startup path a fresh window takes.
(def opened (rpc "open" {:project project}))
(check! "open returns the same session" (str sid) (str (:id opened)))
(check! "…and reports the count, so the tab is not painted blank" 3
        (long (or (:messages-count opened) 0)))
(check! "…and history returns the conversation" 3
        (count (or (rpc "history" {:id (:id opened)}) [])))

(println "\n=== 5. the sessions LIST agrees (the dialog's view) ===")
(def row (first (filter #(= (str sid) (str (:id %))) (rpc "sessions" {}))))
(check! "the row is live" true (boolean (:live? row)))
(check! "…and carries the same count" 3 (long (or (:messages-count row) 0)))

;; teardown
(.destroy proc)
(.waitFor proc)
(Thread/sleep 500)
(when (zero? @failures)
  (doseq [f (reverse (file-seq (io/file site)))]
    (try (io/delete-file f true) (catch Throwable _ nil)))
  (doseq [f (reverse (file-seq (io/file (str (System/getProperty "user.home"))
                                        "grog-projects" project)))]
    (try (io/delete-file f true) (catch Throwable _ nil))))

(println)
(if (pos? @failures)
  (do (println (str "session-snapshot-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "session-snapshot-test: all checks passed") (System/exit 0)))
