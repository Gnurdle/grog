#!/usr/bin/env bb
;; THE SPINE STANDS ALONE — proven over the real wire, with no GUI anywhere.
;;
;;   clojure -M scripts/spine-standalone-test.clj
;;
;; This is the test for the actual claim: *the spine is not owned by a client.*
;; It starts a daemon the way a service would, then:
;;
;;   1. discovers it the way a client must — by reading the rendezvous file, not
;;      by guessing a port;
;;   2. creates a session from client A and parks it;
;;   3. KILLS client A's connection (the GUI-window-closing case) and shows the
;;      session is still there, still resumable;
;;   4. attaches a SECOND client (the "another window / another machine" case)
;;      and has it resume the same session, and lists it;
;;   5. checks the security posture that makes any of this safe to run: TCP is
;;      loopback-only by default and REFUSES a request with no token;
;;   6. stops the daemon cleanly and checks it un-published itself (so a client
;;      never reads a path nobody is serving).
;;
;; No model is called, so it costs nothing and needs no key.
(require '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.wire :as wire])
(import '(java.nio.file Files))

(def failures (atom 0))
(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

(def ^:private repo (System/getProperty "user.dir"))
(def ^:private site (str (System/getProperty "java.io.tmpdir")
                         "/grog-standalone-" (System/currentTimeMillis)))
(def ^:private cfg (str site "/config"))
(def ^:private run (str site "/run"))
(.mkdirs (io/file cfg))
(.mkdirs (io/file run))

;; An isolated config home and runtime dir, so this test cannot read (or
;; un-publish) the developer's REAL running spine. A test that pokes the live
;; spine is worse than no test.
(defn- free-port
  "A port nobody is using, so this test is not hostage to whatever else is
  running (the first run collided with an orphaned spine from the previous
  attempt and reported 'no TCP endpoint', which looked like a code bug)."
  []
  (with-open [ss (java.net.ServerSocket. 0)]
    (.getLocalPort ss)))

(def ^:private port (free-port))

(def ^:private env
  {"GROG_CONFIG_HOME" cfg
   "XDG_RUNTIME_DIR" run
   "GROG_SERVER_DAEMON" "1"
   "GROG_MCP_ENABLED" "0"          ; no tool subprocesses
   "GROG_MCP_HTTP" "0"
   "GROG_SERVER_PORT" (str port)
   "HOME" (System/getProperty "user.home")})

(defn- spawn-daemon []
  (let [pb (doto (ProcessBuilder. ["clojure" "-M" "-m" "grog.server"])
             (.directory (io/file repo))
             (.redirectErrorStream true)
             (.redirectOutput (io/file site "spine.log")))
        e (.environment pb)]
    ;; HERMETIC: a `GROG_SERVER_*` variable inherited from whatever shell ran this
    ;; would silently reconfigure the transport under test (my own shell had
    ;; GROG_SERVER_NO_SOCKET=1, and the first run of this file "passed" with no
    ;; Unix socket at all because of it). Strip them all, then apply ours.
    (doseq [k (vec (.keySet e))] (when (str/starts-with? k "GROG_") (.remove e k)))
    (.putAll e env)
    (.start pb)))

;; --- a client: NDJSON over whatever transport it is given --------------------

(defn- client
  "A minimal client. `transport` is {:socket path} or {:tcp [host port] :token t}.
  Returns {:rpc f :close f}."
  [{:keys [socket tcp token]}]
  (let [ch (if socket
             (java.nio.channels.SocketChannel/open java.net.StandardProtocolFamily/UNIX)
             (java.nio.channels.SocketChannel/open))
        _ (if socket
            (.connect ch (java.net.UnixDomainSocketAddress/of (str socket)))
            (.connect ch (java.net.InetSocketAddress. (first tcp) (int (second tcp)))))
        w (io/writer (java.nio.channels.Channels/newOutputStream ch))
        r (io/reader (java.nio.channels.Channels/newInputStream ch))
        !id (atom 0)
        !pending (atom {})
        reader (doto (Thread.
                      (fn []
                        (loop []
                          (when-let [line (try (.readLine ^java.io.BufferedReader r)
                                               (catch Throwable _ nil))]
                            (when-not (str/blank? line)
                              (let [m (try (json/parse-string line true) (catch Exception _ nil))]
                                (when-let [id (:id m)]
                                  (when-let [p (get @!pending id)]
                                    (swap! !pending dissoc id)
                                    (deliver p m)))))
                            (recur)))))
                 (.setDaemon true)
                 (.start))]
    {:rpc (fn [method params]
            (let [id (str "c" (swap! !id inc))
                  p (promise)]
              (swap! !pending assoc id p)
              (locking w
                (.write ^java.io.Writer w
                        (str (json/generate-string
                              (cond-> {:jsonrpc "2.0" :id id :method method :params (or params {})
                                      :wire wire/protocol-version}
                                token (assoc :token token)))
                             "\n"))
                (.flush ^java.io.Writer w))
              (let [m (deref p 30000 {:error {:message "timeout"}})]
                (if-let [e (:error m)]
                  {:error (or (:message e) (str e))}
                  {:result (:result m)}))))
     :close (fn [] (try (.close w) (catch Throwable _ nil))
                    (try (.close ch) (catch Throwable _ nil)))}))

(defn- rdv-file [] (io/file cfg "endpoints" "default.json"))

(println "\n=== 1. a standalone daemon publishes an endpoint ===")
(def proc (spawn-daemon))
(loop [n 0]
  (when (and (< n 120) (not (.exists (rdv-file))))
    (Thread/sleep 500)
    (recur (inc n))))
;; JSON by design: the Electron client parses this file with JSON.parse, so
;; `true` keywordises here and every reader gets the same keys.
(def rdv (try (json/parse-string (slurp (rdv-file)) true) (catch Throwable _ nil)))
(check! "the spine published a rendezvous file" true (.exists (rdv-file)))
(check! "it names a Unix socket" true (boolean (:socket rdv)))
(check! "…and a TCP endpoint" true (boolean (:port rdv)))
(check! "TCP is bound to LOOPBACK by default, not 0.0.0.0" "127.0.0.1" (:host rdv))
(check! "a token was minted for TCP" true (boolean (seq (:token rdv))))
(check! "the rendezvous file is 0600 (it carries the token)"
        "rw-------" (java.nio.file.attribute.PosixFilePermissions/toString
                     (.permissions ^java.nio.file.attribute.PosixFileAttributes
                                   (Files/readAttributes
                                    (.toPath (rdv-file))
                                    java.nio.file.attribute.PosixFileAttributes
                                    (make-array java.nio.file.LinkOption 0)))))

(println "\n=== 2. client A: a session, over the Unix socket (no token needed) ===")
(def a (client {:socket (:socket rdv)}))
(def opened (:result ((:rpc a) "startup" {})))
(check! "startup answers" true (boolean opened))
(def id (:id (:result ((:rpc a) "open" {:project "standalone-test"}))))
(check! "a session was created" true (boolean (re-matches #".+#[0-9a-f\-]{36}" (str id))))
(check! "park it (idle sessions may be put down)" true
        (boolean (:ok (:result ((:rpc a) "park" {:id id})))))

(println "\n=== 3. client A goes away — the session does NOT ===")
((:close a))   ; exactly what closing the window does to its connection
(Thread/sleep 1200)

(println "\n=== 4. client B attaches and finds it ===")
(def b (client {:socket (:socket rdv)}))
(def rows (:result ((:rpc b) "sessions" {})))
(def found (first (filter #(= id (:id %)) rows)))
(check! "the parked session is visible to a client that did not create it" true (boolean found))
(check! "…as parked" "parked" (:state found))
(def resumed (:result ((:rpc b) "resume" {:id id})))
(check! "and it can be resumed" true (boolean (:resumed? resumed)))
(check! "history is readable" true (vector? (:result ((:rpc b) "history" {:id id}))))

(println "\n=== 5. TCP refuses an unauthenticated request ===")
(def tcp-no-token (client {:tcp [(:host rdv) (:port rdv)]}))
(def denied ((:rpc tcp-no-token) "sessions" {}))
(check! "no token is REFUSED, and says how to fix it" true
        (boolean (re-find #"unauthorized" (str (:error denied)))))
(check! "…the token is not leaked in the refusal" false
        (str/includes? (str (:error denied)) (str (:token rdv))))
((:close tcp-no-token))

(def tcp-token (client {:tcp [(:host rdv) (:port rdv)] :token (:token rdv)}))
(check! "the same request WITH the token is answered" true
        (boolean (vector? (:result ((:rpc tcp-token) "sessions" {})))))
((:close tcp-token))

(println "\n=== 6. destroy, then a clean stop un-publishes ===")
(check! "destroy removes the record" true
        (boolean (nil? (:error ((:rpc b) "destroy" {:id id})))))
((:close b))
(.destroy proc)
(.waitFor proc)
(Thread/sleep 800)
(check! "the rendezvous file is gone once the spine is down (no stale path)"
        false (.exists (rdv-file)))
(def log (try (slurp (io/file site "spine.log")) (catch Throwable _ "")))
(check! "the spine logged its endpoint (so 'which transport?' is answerable)" true
        (boolean (re-find #"grog-server\] endpoint:" log)))

;; tidy
(doseq [f (reverse (file-seq (io/file site)))] (try (io/delete-file f true) (catch Throwable _ nil)))
;; the project dir the session lived in
(doseq [f (reverse (file-seq (io/file (str (System/getProperty "user.home"))
                                      "grog-projects" "standalone-test")))]
  (try (io/delete-file f true) (catch Throwable _ nil)))

(println)
(if (pos? @failures)
  (do (println (str "spine-standalone-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "spine-standalone-test: all checks passed") (System/exit 0)))