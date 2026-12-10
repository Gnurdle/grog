#!/usr/bin/env bb
;; Does GROG_SERVER_TOKEN actually work? The claim under test:
;;   a spine started with GROG_SERVER_TOKEN=<secret> must ACCEPT that secret on
;;   TCP, and must REFUSE a different one. Before the fix the spine ignored the
;;   variable entirely (it minted a random token), so a client told to present a
;;   known secret could never authenticate.
(require '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.wire :as wire])

(def failures (atom 0))
(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? "" (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

(def ^:private repo (System/getProperty "user.dir"))
(def ^:private site (str repo "/target/tmpx/grog-token-test-" (System/currentTimeMillis)))
(def ^:private cfg (str site "/config"))
(.mkdirs (io/file cfg))

(defn- free-port [] (with-open [ss (java.net.ServerSocket. 0)] (.getLocalPort ss)))
(def ^:private port (free-port))
(def ^:private secret "operator-chose-this-one")

(defn- spawn [env]
  (let [pb (doto (ProcessBuilder. ["clojure" "-M" "-m" "grog.server"])
             (.directory (io/file repo))
             (.redirectErrorStream true)
             (.redirectOutput (io/file site "spine.log")))
        e (.environment pb)]
    ;; HERMETIC — the trap that bit this work twice: an inherited GROG_SERVER_NO_TCP
    ;; (this box runs inside an AppImage-spawned spine, which sets it) would test a
    ;; transport that was never bound, and the test would "pass" vacuously.
    (doseq [k (vec (.keySet e))] (when (str/starts-with? k "GROG_") (.remove e k)))
    ;; NOT `.putAll`: on Linux the environment is a ProcessEnvironment, whose
    ;; putAll demands a Properties, so a plain map throws.
    (doseq [[k v] (merge {"GROG_CONFIG_HOME" cfg "XDG_RUNTIME_DIR" site
                          "GROG_SERVER_DAEMON" "1" "GROG_MCP_ENABLED" "0" "GROG_MCP_HTTP" "0"
                          "GROG_SERVER_PORT" (str port) "GROG_SERVER_NO_SOCKET" "1"} env)]
      (.put e (str k) (str v)))
    (.start pb)))

(defn- rpc [host port token method]
  (let [ch (java.nio.channels.SocketChannel/open)
        _ (.connect ch (java.net.InetSocketAddress. host (int port)))
        w (io/writer (java.nio.channels.Channels/newOutputStream ch))
        r (io/reader (java.nio.channels.Channels/newInputStream ch))
        p (promise)
        ;; a plain thread, not `doto`: the reply reader only needs to deliver one
        ;; frame, and a daemon thread means a hung spine cannot hold the JVM open
        t (Thread.
           (fn []
             (when-let [l (.readLine r)]
               (when-let [m (try (json/parse-string l true) (catch Throwable _ nil))]
                 (when (:id m) (deliver p m))))))]
    (.setDaemon t true)
    (.start t)
    (.write w (str (json/generate-string
                     {:jsonrpc "2.0" :id "t1" :method method
                      :params {} :wire wire/protocol-version
                      :token token}) "\n"))
    (.flush w)
    (let [m (deref p 20000 ::timeout)]
      (try (.close ch) (catch Throwable _ nil))
      m)))

(defn- wait-rdv [n]
  (loop [i 0]
    (let [f (io/file cfg "endpoints" "default.json")]
      (cond (and (< i 120) (.exists f))
              (try (json/parse-string (slurp f) true) (catch Throwable _ nil))
            (< i 120) (do (Thread/sleep 500) (recur (inc i)))
            :else nil))))

(println "\n=== 1. a spine given GROG_SERVER_TOKEN accepts THAT token ===")
(def proc (spawn {"GROG_SERVER_TOKEN" secret}))
(def rdv (wait-rdv 0))
(check! "the spine published an endpoint" true (boolean rdv))
(check! "it published the OPERATOR's token, not a minted one" secret (:token rdv))
(def ok (rpc "127.0.0.1" port secret "sessions"))
(check! "presenting it is ACCEPTED" true (vector? (:result ok)))
(def bad (rpc "127.0.0.1" port "not-the-secret" "sessions"))
(check! "presenting a DIFFERENT token is REFUSED" true
        (boolean (re-find #"unauthorized" (str (:error bad)))))
(def none (rpc "127.0.0.1" port nil "sessions"))
(check! "presenting NOTHING is REFUSED" true
        (boolean (re-find #"unauthorized" (str (:error none)))))
(check! "the refusal does not leak the secret" false
        (str/includes? (str (:error bad)) secret))
(def log (try (slurp (io/file site "spine.log")) (catch Throwable _ "")))
(check! "the log says the token was operator-supplied" true
        (boolean (re-find #"operator-supplied" log)))

(println "\n=== 2. with NO token set, a fresh one is still minted (the safe default) ===")
(.destroy proc) (.waitFor proc) (Thread/sleep 1200)
(io/delete-file (io/file cfg "endpoints" "default.json") true)
(def proc2 (spawn {}))
(def rdv2 (wait-rdv 0))
(check! "a token was minted" true (boolean (seq (:token rdv2))))
(check! "and it is NOT the operator string" false (= secret (:token rdv2)))
(check! "the minted token works" true (vector? (:result (rpc "127.0.0.1" port (:token rdv2) "sessions"))))
(check! "the log says it was minted" true
        (boolean (re-find #"minted at startup" (try (slurp (io/file site "spine.log")) (catch Throwable _ "")))))
(.destroy proc2) (.waitFor proc2)

(doseq [f (reverse (file-seq (io/file site)))] (try (io/delete-file f true) (catch Throwable _ nil)))
(println)
(if (pos? @failures)
  (do (println (str "grog-server-token-test: FAILED - " @failures " check(s)")) (System/exit 1))
  (do (println "grog-server-token-test: all checks passed") (System/exit 0)))