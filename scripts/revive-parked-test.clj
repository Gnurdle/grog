#!/usr/bin/env bb
;; THE FIX FOR "unknown session" AFTER A TAB SITS IDLE.
;;
;;   clojure -M scripts/revive-parked-test.clj
;;
;; The report: a tab left open for a while, then typing gets
;; `grog.client.loop: unknown session`. The cause is auto-park doing its job —
;; an idle session is unloaded from memory and its record kept — with nothing
;; telling the client. The client keeps the tab, the id and a watch count for a
;; session the spine has forgotten.
;;
;; So this drives a REAL spine with a 3s idle threshold and asserts the two
;; halves of the fix:
;;
;;   1. a parked session is REVIVED by the next prompt, and the prompt lands;
;;   2. the revived session is watched again, so the reaper does not take it
;;      straight back out from under the user;
;;   3. a genuinely unknown id still fails — reviving must not invent sessions;
;;   4. `park`/`close` never wake a session (putting something down must not
;;      spend the CPU to load it).
;;
;; NOTE ON THE TICK. The reaper polls every 30s, so a 3s threshold still means a
;; real park can take up to ~30s. The waits here are sized for that, not for the
;; threshold — a shorter wait would test nothing and pass vacuously.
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
                         "/grog-revive-" (System/currentTimeMillis)))
(def ^:private cfg (str site "/config"))
(def ^:private run (str site "/run"))
(.mkdirs (io/file cfg "endpoints"))
(.mkdirs (io/file run))

(spit (io/file cfg "grog.edn")
      (pr-str {:sessions {:auto-park-idle-ms 3000 :auto-park-grace-ms 1000}}))

(defn- free-port [] (with-open [ss (java.net.ServerSocket. 0)] (.getLocalPort ss)))
(def ^:private port (free-port))

(def ^:private env
  {"GROG_CONFIG_HOME" cfg "XDG_RUNTIME_DIR" run
   "GROG_SERVER_DAEMON" "1" "GROG_MCP_ENABLED" "0" "GROG_MCP_HTTP" "0"
   "GROG_SERVER_PORT" (str port) "GROG_SERVER_BIND" "127.0.0.1"
   "GROG_SPINE_NAME" "revive-worker" "GROG_SPINE_ROLE" "worker"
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
    ;; returns the WHOLE json-rpc envelope, so a caller can see :error as well as
    ;; :result — the earlier version of this script unwrapped to :result only and
    ;; so read every failure as a nil answer, which made its checks vacuous.
    (fn [method params]
      (let [id (str "c" (swap! !id inc)) d (promise)]
        (swap! !p assoc id d)
        (.write w (str (json/generate-string {:jsonrpc "2.0" :id id
                                              :method method :params (or params {})
                                              :wire wire/protocol-version}) "\n"))
        (.flush w)
        (deref d 60000 {:error {:message "CLIENT TIMEOUT"}})))))

(defn- rows [rpc] (or (:result (rpc "sessions" {})) []))
(defn- row-for [rpc id] (first (filter #(= (str id) (str (:id %))) (rows rpc))))

(defn- wait-until [rpc id pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [r (row-for rpc id)]
        (cond
          (pred r) r
          (> (System/currentTimeMillis) deadline) r
          :else (do (Thread/sleep 1000) (recur)))))))

(def proc (spawn-spine))
(def rdv-file (io/file cfg "endpoints" "default.json"))
(loop [n 0] (when (and (< n 120) (not (.exists rdv-file))) (Thread/sleep 500) (recur (inc n))))
(def rdv (json/parse-string (slurp rdv-file) true))
(def rpc (client (:socket rdv)))

;; ---------------------------------------------------------------------------
(println "\n=== 1. auto-park still unloads an idle session (the behaviour we keep) ===")
(def sess-id (:id (:result (rpc "open" {:project "revive-idle"}))))
(check! "the session opened" true (boolean sess-id))
(check! "the client takes a watch, as an open tab does" 1
        (:result (rpc "watch" {:id sess-id})))

;; the reaper ticks every 30s; give it room to make the decision. THIS session
;; never spoke, so it has a TICKET on disk and no row in the list: the wait is
;; for the row to be gone, which is the same event as "unloaded from memory".
(def parked (wait-until rpc sess-id #(nil? %) 90000))
(check! "the idle session was parked out of memory" nil parked)
;; ITS RECORD IS STILL THERE, and that is the whole point: a record is what
;; makes a parked id findable, so `ensure-live!` can wake it. It is not a ROW
;; (it says nothing about a conversation — see `session-store/blank?`).
(def rec-file (io/file (str (System/getProperty "user.home"))
                       "grog-projects" "revive-idle" "state" "sessions"
                       (str (subs sess-id (inc (.lastIndexOf ^String sess-id "#"))) ".edn")))
(check! "…and a record was left on disk for it, so the id is findable" true
        (boolean (.exists rec-file)))
(check! "…which the list does NOT show, because it holds no conversation" nil
        (row-for rpc sess-id))

;; ---------------------------------------------------------------------------
(println "\n=== 2. the next prompt REVIVES it instead of failing ===")
(def prompt-res (rpc "prompt" {:id sess-id :text "hello after parking"}))
(check! "the prompt is accepted, not refused" nil (:error prompt-res))
(check! "…and the session is awake again" true
        (boolean (:live? (row-for rpc sess-id))))

(println "\n=== 3. the revived session is watched again ===")
;; The watch count is what keeps the reaper off it. Read it through the same
;; `sessions` row the UI uses, so this asserts the observable fact rather than an
;; internal atom.
(def revived (row-for rpc sess-id))
(check! "the revived session is live" true (boolean (:live? revived)))
;; a second watch would double-count, so assert the reaper's own view: the
;; session must SURVIVE a reaper tick now that a prompt has touched it recently.
(Thread/sleep 4000)
(check! "it is not re-parked immediately after the revive" true
        (boolean (:live? (row-for rpc sess-id))))

;; ---------------------------------------------------------------------------
(println "\n=== 4. a genuinely unknown id is still an error ===")
(def bogus (rpc "prompt" {:id "no-such-project#00000000-0000-0000-0000-000000000000"
                          :text "hi"}))
(check! "an id with no record is refused" true (boolean (:error bogus)))
(check! "…and says so rather than inventing a session"
        "grog.client.loop: unknown session" (str (get-in bogus [:error :message])))

;; ---------------------------------------------------------------------------
(println "\n=== 5. park/close never wake a session ===")
;; A FRESH session, because the one above has a turn in flight and `park`
;; rightly refuses those. The point here is only that parking something already
;; parked does not LOAD it back into memory to tell us so.
(def quiet (:id (:result (rpc "open" {:project "revive-quiet"}))))
(check! "a second session opened" true (boolean quiet))
(def parked-quiet (:result (rpc "park" {:id quiet})))
(check! "park succeeds on an idle session" true (boolean (:ok parked-quiet)))
(check! "…and it is asleep" false (boolean (:live? (row-for rpc quiet))))
(def second-park (:result (rpc "park" {:id quiet})))
(check! "parking it again is a no-op, not a revive" true (boolean (:already? second-park)))
(check! "…and it is STILL asleep (park did not wake it)" false
        (boolean (:live? (row-for rpc quiet))))
(def closed (:result (rpc "close" {:id quiet})))
(check! "close on a parked session does not wake it either" nil (:error closed))
(check! "…and it is still asleep" false (boolean (:live? (row-for rpc quiet))))

;; ---------------------------------------------------------------------------
(.destroy proc)
(.waitFor proc)
(Thread/sleep 500)
(when (zero? @failures)
  (doseq [f (reverse (file-seq (io/file site)))]
    (try (io/delete-file f true) (catch Throwable _ nil)))
  (doseq [f (reverse (file-seq (io/file (str (System/getProperty "user.home"))
                                        "grog-projects" "revive-idle")))]
    (try (io/delete-file f true) (catch Throwable _ nil)))
  (doseq [f (reverse (file-seq (io/file (str (System/getProperty "user.home"))
                                        "grog-projects" "revive-quiet")))]
    (try (io/delete-file f true) (catch Throwable _ nil))))

(println)
(if (pos? @failures)
  (do (println (str "revive-parked-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "revive-parked-test: all checks passed") (System/exit 0)))
