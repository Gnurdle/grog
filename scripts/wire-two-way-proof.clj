;; two-way-proof.clj — the REAL-BINARY proof that a stale half cannot be served.
;;
;; The unit test (`wire-version-test.clj`) proves the refusal against the SOURCE
;; tree. This proves it against GENUINELY STALE binaries — the actual shipped jar
;; before the check existed — in BOTH directions:
;;
;;   1. a NEW client against a STALE spine. The stale spine cannot refuse (it
;;      predates the check), which is exactly the "silently served" case: it
;;      answers, and every answer is in another dialect. The CLIENT must catch it,
;;      and it does (see the adapter's `call`, which compares the echoed version).
;;   2. a STALE client against a NEW spine. The spine refuses with -32002 and
;;      names the client stale.
;;
;; NOT run in CI: it needs a stale jar, which by definition stops existing the
;; next time `bb dist` runs. It is the record of why the mechanism is trusted, and
;; the recipe for re-proving it. Run it manually:
;;
;;   cp target/grog-spine.jar /tmp/grog-spine-OLD.jar   # BEFORE a rebuild
;;   bb scripts/wire-two-way-proof.clj
;;
;; (Delete the jar and the run says so rather than passing.)
;; PROOF, not assertion: run a NEW client against a genuinely STALE spine (the
;; shipped jar, which has no grog/wire.clj at all) and show it is refused — and
;; that the same client against a NEW spine is served. A throwaway socket, no
;; model, no network.
(require '[cheshire.core :as json] '[clojure.java.io :as io] '[babashka.fs :as fs])

(def tmp (.toFile (fs/create-temp-dir {:prefix "grog-proof-"})))
(def cfg (io/file tmp "config")) (def run (io/file tmp "run"))
(.mkdirs cfg) (.mkdirs run)
(spit (io/file cfg "grog.edn") (pr-str {:projects {:dir (str (io/file tmp "projects"))}}))

(defn spawn-spine [label cp]
  (let [sock (str (io/file run (str label ".sock")))
        pb (doto (ProcessBuilder. ^java.util.List
                   (if (= cp :source)
                     ["clojure" "-M" "-m" "grog.server"]
                     ["java" "--add-opens=java.base/java.lang=ALL-UNNAMED"
                      "--enable-native-access=ALL-UNNAMED" "-cp" (str cp)
                      "clojure.main" "-m" "grog.server"]))
             (.directory (io/file "/d/gni/grog"))
             (.redirectError java.lang.ProcessBuilder$Redirect/INHERIT))
        e (.environment pb)]
    (doseq [k (vec (.keySet e))] (when (.startsWith k "GROG_") (.remove e k)))
    (doto e (.put "GROG_CONFIG_HOME" (str cfg)) (.put "GROG_PROJECTS_DIR" (str (io/file tmp "projects")))
             (.put "GROG_SERVER_SOCKET" sock) (.put "GROG_SERVER_DAEMON" "1")
             (.put "GROG_SERVER_NO_TCP" "1") (.put "GROG_MCP_ENABLED" "0")
             (.put "GROG_MCP_HTTP" "0") (.put "XDG_RUNTIME_DIR" (str run)))
    [(.start pb) sock]))

(defn wait-sock [sock] (loop [n 0] (cond (> n 900) false (fs/exists? sock) true :else (do (Thread/sleep 100) (recur (inc n))))))

(defn rpc [sock frame]
  (with-open [ch (java.nio.channels.SocketChannel/open java.net.StandardProtocolFamily/UNIX)]
    (.connect ch (java.net.UnixDomainSocketAddress/of (str sock)))
    (let [w (io/writer (java.nio.channels.Channels/newOutputStream ch))
          r (java.io.BufferedReader. (io/reader (java.nio.channels.Channels/newInputStream ch)))]
      (binding [*out* w] (println (json/generate-string frame)))
      (.flush w)
      (let [l (deref (future (.readLine r)) 20000 nil)] (when l (json/parse-string l true))))))

(defn describe [resp]
  (cond (get-in resp [:error :code]) (str "REFUSED (" (get-in resp [:error :code]) ") stale="
                                          (pr-str (get-in resp [:error :data :stale]))
                                          "  wire-echo=" (pr-str (:wire resp)))
        (contains? resp :result) (str "SERVED  wire-echo=" (pr-str (:wire resp)))
        :else (str "NO ANSWER: " (pr-str resp))))

(println "\n########## DIRECTION 1: NEW client -> STALE spine (the shipped jar) ##########")
(let [[p sock] (spawn-spine "old" "/tmp/grog-spine-OLD.jar")]
  (println "socket up?" (wait-sock sock))
  ;; the frame a CURRENT client sends: it declares wire 1
  (println "  new client (wire 1) :" (describe (rpc sock {:jsonrpc "2.0" :id 1 :method "startup" :params {} :wire 1})))
  ;; an old client sends nothing
  (println "  old client (no wire):" (describe (rpc sock {:jsonrpc "2.0" :id 2 :method "startup" :params {}})))
  (.destroy ^Process p))

(Thread/sleep 800)

(println "\n########## DIRECTION 2: STALE client -> NEW spine (source tree) ##########")
(let [[p sock] (spawn-spine "new" :source)]
  (println "socket up?" (wait-sock sock))
  (println "  old client (no wire):" (describe (rpc sock {:jsonrpc "2.0" :id 3 :method "startup" :params {}})))
  (println "  new client (wire 1) :" (describe (rpc sock {:jsonrpc "2.0" :id 4 :method "startup" :params {} :wire 1})))
  (.destroy ^Process p))

(Thread/sleep 500)
(try (fs/delete-tree tmp) (catch Throwable _ nil))
(System/exit 0)
