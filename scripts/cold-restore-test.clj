#!/usr/bin/env bb
;; COLD RESTORE AT THE SPINE: reading a parked session must not wake it.
;;
;;   clojure -M scripts/cold-restore-test.clj
;;
;; The UI restores tabs by asking for the RECORD (`session`) and the CONVERSATION
;; (`history`) and then leaving them alone. That only stays cold if those two
;; methods are READS: if either one goes through `ensure-live!`, restoring ten
;; tabs loads ten sessions into the spine, which is exactly the "live connections"
;; the user did not want.
;;
;; So this pins the negative: after a cold read of a parked session, it is STILL
;; parked — no session in memory, no watch count, nothing running. And it pins the
;; positive: the first `prompt` DOES wake it, so "cold" is not "broken".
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
                         "/grog-cold-" (System/currentTimeMillis)))
(def ^:private cfg (str site "/config"))
(def ^:private run (str site "/run"))
(.mkdirs (io/file cfg "endpoints"))
(.mkdirs (io/file run))
;; auto-park OFF: this test parks explicitly, and a reaper firing mid-test would
;; make "still parked" ambiguous.
(spit (io/file cfg "grog.edn") (pr-str {:sessions {:auto-park-idle-ms 0}}))

(defn- free-port [] (with-open [ss (java.net.ServerSocket. 0)] (.getLocalPort ss)))
(def ^:private port (free-port))
(def ^:private env
  {"GROG_CONFIG_HOME" cfg "XDG_RUNTIME_DIR" run
   "GROG_SERVER_DAEMON" "1" "GROG_MCP_ENABLED" "0" "GROG_MCP_HTTP" "0"
   "GROG_SERVER_PORT" (str port) "GROG_SERVER_BIND" "127.0.0.1"
   "GROG_SPINE_NAME" "cold" "GROG_SPINE_ROLE" "worker"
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

(def ^:private project "cold-proj")
(def ^:private convo
  [{:role "system" :content "you are grog"}
   {:role "user" :content "what were we doing?"}
   {:role "assistant" :content "restoring your tabs"}])

(defn- row-for [id]
  (first (filter #(= (str id) (str (:id %))) (rpc "sessions" {}))))

(println "\n=== 1. set up a parked session with a conversation ===")
(def opened (rpc "open" {:project project}))
(def sid (:id opened))
(check! "a session opened" true (boolean sid))
(rpc "park" {:id sid})
;; seed AFTER the park: `park` calls `persist!`, which would overwrite the record
;; from the (empty) live session.
(def rec-file (io/file (str (System/getProperty "user.home"))
                       "grog-projects" project "state" "sessions"
                       (str (subs sid (inc (.lastIndexOf ^String sid "#"))) ".edn")))
(.mkdirs (.getParentFile rec-file))
(spit rec-file (pr-str {:id sid :project project :schema 1 :turns 1
                        :status "parked" :host "test" :pid 1
                        :created-at (System/currentTimeMillis)
                        :updated-at (System/currentTimeMillis)
                        :model "m" :provider "p" :url "http://x/v1"
                        :messages convo}))
(check! "it is parked (not live)" false (boolean (:live? (row-for sid))))

(println "\n=== 2. the COLD READ the UI does on launch ===")
(def summary (rpc "session" {:id sid}))
(check! "`session` answers for an asleep session" true (boolean summary))
(check! "…with the project" project (str (:project summary)))
(check! "…and a message count, so the tab knows it has history" 3
        (long (or (:messages-count summary) 0)))

(def hist (rpc "history" {:id sid}))
(check! "`history` returns the conversation" 3 (count (or hist [])))

;; THE ASSERTION THIS TEST EXISTS FOR:
(check! "after both reads the session is STILL parked"
        false (boolean (:live? (row-for sid))))
(check! "…so a cold restore does not load it into memory"
        "parked" (str (:state (row-for sid))))

(println "\n=== 3. but the first PROMPT wakes it (cold is not broken) ===")
(def p (rpc "prompt" {:id sid :text "wake up"}))
(check! "the prompt is accepted" nil (:error p))
(check! "…and the session is now LIVE" true (boolean (:live? (row-for sid))))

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
  (do (println (str "cold-restore-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "cold-restore-test: all checks passed") (System/exit 0)))
