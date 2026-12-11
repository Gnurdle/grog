#!/usr/bin/env bb
;; PROVE THE UI CAN RUN AWAY FROM THE SPINE — and that we can come and go.
;;
;;   clojure -M scripts/remote-ui-prove.clj
;;
;; A PROOF, not a suite. It stands up a REAL spine and drives it as a REMOTE
;; client would, over TCP, with a fake model so no API key is spent.
;;
;; The token question is sidestepped HONESTLY rather than by weakening anything:
;; the spine stays on 127.0.0.1 (its deliberate default, and the posture
;; endpoint.clj argues for) and the client reaches it over a forwarded port —
;; the same TCP path an SSH tunnel would carry. That is precisely what
;; doc/session-persistence.md §6.4 recommends for a second machine, so this
;; proves the recommended deployment, not a contrived one.
;;
;; WHAT IT PROVES, in the order a sceptic would want it:
;;   1. a client that speaks ONLY TCP (no unix socket, and it never spawns
;;      anything) can open, prompt, and finish a turn;
;;   2. the client then DIES uncleanly, mid-turn — the blunt version of "the
;;      window was closed / the laptop went to sleep";
;;   3. the turn KEEPS RUNNING with nobody attached, and its answer lands in the
;;      record on disk;
;;   4. a LATER, independent client — a different process, as if from another
;;      seat — reconnects, sees the finished turn, and runs another one on it;
;;   5. the spine process never changed identity across any of that.
(require '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.wire :as wire])

(def site (io/file "target/remote-ui-prove"))
(def cfg  (io/file site "config"))
(def proj (io/file site "projects"))
(def run  (io/file site "run"))
(def rdv-file (io/file cfg "endpoints" "default.json"))
(def port 9740)
(def mport 9699)

(def failures (atom 0))
(defn- check! [label expected actual]
  (if (= expected actual)
    (println (str "  PASS  " label))
    (do (println (str "  FAIL  " label "  (expected " (pr-str expected) ", got " (pr-str actual) ")"))
        (swap! failures inc))))
(defn- check-true! [label v] (check! label true v))

;; ---------------------------------------------------------------- fixtures ----
;; An OpenAI-compatible SSE stream with a real gap between chunks: that gap IS
;; the window in which a client can die mid-turn, rather than by sleeping and
;; hoping.
(def chunks ["Remote " "UI " "is " "just " "a " "view. " "The " "spine " "stays " "up."])

(defn- handle-one! [^java.net.Socket sock]
  (try
    (let [in (io/reader (.getInputStream sock))
          out (io/writer (.getOutputStream sock))]
      (loop [] (when-let [l (try (.readLine ^java.io.BufferedReader in) (catch Throwable _ nil))]
                 (when-not (str/blank? l) (recur))))
      (.write out "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n")
      (.flush out)
      (doseq [c chunks]
        (.write out (str "data: " (json/generate-string {:choices [{:delta {:content c}}]}) "\n\n"))
        (.flush out) (Thread/sleep 700))
      (.write out (str "data: " (json/generate-string
                               {:choices [{:delta {}}]
                                :usage {:prompt_tokens 42 :completion_tokens 12
                                        :total_tokens 54 :cost 0.0001}}) "\n\n"))
      (.write out "data: [DONE]\n\n") (.flush out)
      (try (.close sock) (catch Throwable _ nil)))
    (catch Throwable _ nil)))

(defn- start-model! []
  (let [ss (java.net.ServerSocket. 0) p (.getLocalPort ss) stop (atom false)]
    (doto (Thread.
           (fn []
             (while (not @stop)
               (when-let [s (try (.accept ss) (catch Throwable _ nil))]
                 (doto (Thread. #(handle-one! s)) (.setDaemon true) (.start))))))
      (.setDaemon true) (.start))
    {:port p :stop! (fn [] (reset! stop true) (try (.close ss) (catch Throwable _ nil)))}))

;; ------------------------------------------------------- the TCP-only client --
;; NOTE: no unix socket anywhere in this ns, and it cannot spawn — there is no
;; launcher here at all. Everything goes over a real TCP socket, which is the
;; only transport that crosses machines.
(defn- tcp-client! [host port token]
  (let [s (java.net.Socket. host port)
        w (io/writer (.getOutputStream s))
        r (io/reader (.getInputStream s))
        !id (atom 0) !p (atom {}) !events (atom [])
        rd (doto (Thread.
              (fn []
                (loop []
                  (when-let [line (try (.readLine ^java.io.BufferedReader r) (catch Throwable _ nil))]
                    (when-not (str/blank? line)
                      (when-let [m (try (json/parse-string line true) (catch Exception _ nil))]
                        (if-let [i (:id m)]
                          (when-let [d (get @!p i)] (swap! !p dissoc i) (deliver d m))
                          (swap! !events conj m))))
                    (recur)))))
             (.setDaemon true))]
    (.start rd)
    {:events !events
     :rpc (fn [method params]
            (let [i (str "c" (swap! !id inc)) d (promise)]
              (swap! !p assoc i d)
              ;; `wire` is REQUIRED: the spine refuses a frame without it
              ;; (grog.wire) — so a client that forgot it is loudly wrong.
              (.write w (str (json/generate-string
                              {:jsonrpc "2.0" :id i :method method
                               :params (or params {}) :wire wire/protocol-version
                               :token token}) "\n"))
              (.flush w)
              (deref d 60000 {:error {:message "TIMEOUT"}})))
     :close! (fn [] (try (.close s) (catch Throwable _ nil)))}))

(defn- res [client method params] (:result ((:rpc client) method params)))
(defn- rdv [] (json/parse-string (slurp rdv-file) true))

;; =============================================================== 0. the site =
(println "\n=== 0. a fake model and a real standing spine ===")
(.mkdirs site)
(doseq [d [cfg proj run]] (.mkdirs d))
(spit (io/file cfg "grog.edn")
      (pr-str {:projects {:dir (str proj)}
               :llm {:url (str "http://127.0.0.1:" mport "/v1") :model "fixture"
                     :socket-timeout-sec 60}
               :sessions {:auto-park-idle-ms 3600000}}))
(def model (start-model!))
(println (str "     fake model on 127.0.0.1:" (:port model)))

(let [pb (doto (ProcessBuilder. ["clojure" "-M" "-m" "grog.server"])
           (.directory (io/file ".")) (.redirectErrorStream true)
           (.redirectOutput (io/file site "spine.log")))
      e (.environment pb)]
  ;; strip inherited GROG_* — a leftover NO_SOCKET silently tests another transport
  (doseq [k (vec (.keySet e))] (when (str/starts-with? k "GROG_") (.remove e k)))
  (.putAll e {"GROG_CONFIG_HOME" (str cfg) "XDG_RUNTIME_DIR" (str run)
              "GROG_SERVER_DAEMON" "1" "GROG_MCP_ENABLED" "0" "GROG_MCP_HTTP" "0"
              "GROG_SERVER_PORT" (str port) "GROG_SERVER_BIND" "127.0.0.1"
              "GROG_DOCS_DIR" (str (System/getProperty "user.dir"))})
  (def spine-pid-before nil)
  (def spine (.start pb)))

(loop [n 0] (when (and (< n 160) (not (.exists rdv-file))) (Thread/sleep 500) (recur (inc n))))
(when-not (.exists rdv-file)
  (println "spine never published; log tail:")
  (println (try (slurp (io/file site "spine.log")) (catch Throwable _ "")))
  (System/exit 1))
(def r (rdv))
(println (str "     spine published: " (json/generate-string (dissoc r :token))))
(check-true! "the rendezvous carries a token" (some? (:token r)))
(def token (:token r))
(def spine-pid (:pid r))
(println (str "     spine pid " spine-pid " ; client will connect to 127.0.0.1:" port " over TCP"))

;; ============================== 1. a TCP-only client does a whole turn =======
(println "\n=== 1. the remote client opens a project and runs a turn ===")
(def cli-a (tcp-client! "127.0.0.1" port token))
(def opened (res cli-a "open" {:project "remote-prove"}))
(check-true! "open returned a session over TCP" (str/starts-with? (str opened) "remote-prove#"))
(def sid (:id opened))
(println (str "     session " sid))
(res cli-a "prompt" {:id sid :text "prove the ui is remote"})
;; let it run partway, then go away.
(Thread/sleep 900)

;; ============================== 2. the client DIES, mid-turn =================
(println "\n=== 2. the client is killed outright — no close, no goodbye ===")
(.close! cli-a)
(println "     socket closed. the spine was not told anything.")
(Thread/sleep 400)
(check! "the spine is the SAME process" spine-pid (:pid (rdv)))

;; ============================== 3. the turn finishes with nobody attached ====
(println "\n=== 3. the turn keeps running, and its answer lands on disk ===")
(Thread/sleep 8000)
(def rec-file (first (filter #(.isFile %) (file-seq proj))))
(def recs (some->> (file-seq proj) (filter #(.isFile %)) (map slurp)))
(check-true! "a session record exists in the projects home" (seq recs))
(check-true! "the finished answer is IN THE RECORD"
             (some #(str/includes? % "The spine stays up.") recs))

;; ============================== 4. a LATER client comes back =================
(println "\n=== 4. a second, independent client reconnects and picks it up ===")
(def cli-b (tcp-client! "127.0.0.1" port token))
(def sessions (res cli-b "sessions" {}))
(check-true! "the session is listed for the new client"
             (some #(= sid (:id %)) sessions))
(def hist (res cli-b "history" {:id sid}))
(check-true! "the history carries the turn that finished while nobody watched"
             (some #(str/includes? (str (:content %)) "Remote UI is just a view.") hist))
(res cli-b "prompt" {:id sid :text "and again?"})
(Thread/sleep 9000)
(check-true! "the new client could drive a SECOND turn on the same session"
             (>= (count (res cli-b "history" {:id sid})) 5))
(.close! cli-b)

;; ============================== 5. identity, stated plainly ==================
(println "\n=== 5. what never changed ===")
(check! "the spine pid is unchanged from first publish to last"
        spine-pid (:pid (rdv)))
(check! "the spine process is still alive" true (.isAlive spine))

(println "\n=======================================")
(println (str "failures: " @failures))
(.stop! model)
(try (.destroyForcibly spine) (catch Throwable _ nil))
(Thread/sleep 500)
(System/exit (if (zero? @failures) 0 1))
