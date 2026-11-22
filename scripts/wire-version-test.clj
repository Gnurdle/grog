#!/usr/bin/env bb
;; wire-version-test.clj — a stale UI can never be served again, and that claim
;; is checked rather than asserted.
;;
;; THREE THINGS, and the third is the one that matters:
;;
;;   A. THE CONSTANT IS THE SAME IN ALL FOUR PLACES. It lives in Clojure
;;      (`grog.wire/protocol-version`) and in JavaScript (`main.js`), and in the
;;      two smoke clients — because the halves are two languages with no codegen
;;      between them. A number kept in several places is only safe if something
;;      READS THE FILES and compares them, so this does, textually. If someone
;;      bumps one and forgets another, this fails with the exact mismatch.
;;
;;   B. THE REFUSAL IS REAL, over a REAL spine and a REAL pipe. Two frames:
;;      one with the right version and one with the wrong one. The right one is
;;      answered; the wrong one gets -32002 and NO result. A unit test of
;;      `grog.wire/refusal` would not prove this — the whole point is that the
;;      refusal is wired into the one choke point both transports pass through.
;;
;;   C. AN UNVERSIONED CLIENT IS REFUSED TOO. That is every client built before
;;      this existed, i.e. the actual stale UI on the machine today. It must not
;;      be grandfathered in: "no version" is not a wildcard, it is the oldest
;;      possible version.
;;
;; Plus D: a client that declares a NEWER version than the spine is refused, and
;; the refusal names the SPINE as the stale half — because "update your UI" is
;; the wrong instruction when the spine is what is behind.
;;
;; No model, no key, no network. It starts its own spine on a private socket.
;;
;; Run: bb scripts/wire-version-test.clj
(require '[babashka.fs :as fs]
         '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(def failures (atom 0))

(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

(defn- check-true! [label actual] (check! label true (boolean actual)))

;; --- A. the constants agree, read from the FILES -----------------------------

(def repo
  "This script's repo root, from the script's own path (so it runs from anywhere)."
  (-> *file* io/file .getAbsoluteFile .getParentFile .getParentFile))

(defn- slurp* [rel] (slurp (io/file repo rel) :encoding "UTF-8"))

(defn- clj-wire []
  (let [src (slurp* "src/grog/wire.clj")
        m (re-find #"(?m)\(def\s+protocol-version\b[\s\S]{0,400}?\n\s*(\d+)\)" src)]
    (when m (parse-long (second m)))))

(defn- js-wire [rel]
  (let [src (slurp* rel)
        m (re-find #"(?m)^const WIRE = (\d+);" src)]
    (when m (parse-long (second m)))))

(println "=== A. one protocol number, declared in every half ===\n")
(def clj-v (clj-wire))
(def js-v (js-wire "clients/web/src/main/main.js"))
(def smoke-v (js-wire "scripts/smoke-server.js"))
(def attach-v (js-wire "scripts/electron-smoke-attach.js"))

(println (str "  clojure spine        : " clj-v
              "\n  electron client      : " js-v
              "\n  scripts/smoke-server : " smoke-v
              "\n  electron-smoke-attach: " attach-v "\n"))

(check-true! "the Clojure spine declares a wire version" (some? clj-v))
(check! "every declaration is the SAME number" (set [clj-v]) (set [js-v smoke-v attach-v]))
(check-true! "and it is a positive integer" (and (integer? clj-v) (pos? clj-v)))

;; --- a private spine, on its own socket, for B/C/D --------------------------
;;
;; Isolated so this never touches the developer's config, projects or the
;; standing spine's socket. `GROG_SERVER_NO_TCP` because the test wants exactly
;; one transport and no port contention.

(def tmp (.toFile (fs/create-temp-dir {:prefix "grog-wire-test-"})))
(def cfg (io/file tmp "config"))
(def run (io/file tmp "run"))
(def sock-path (str (io/file run "grog-wire.sock")))
(.mkdirs cfg) (.mkdirs run)
(spit (io/file cfg "grog.edn") (pr-str {:projects {:dir (str (io/file tmp "projects"))}}))

(def home (or (System/getenv "GROG_HOME") (str repo)))

;; RUN FROM SOURCE, NOT FROM THE JAR. This test lives in the repo, so what it
;; must prove is that the CODE IN THIS TREE refuses a stale client. Preferring
;; the built jar would make it pass on a build that predates the check — which is
;; precisely the stale-build failure it exists to catch (it caught exactly that
;; on the first run: the jar in target/ was built at 09:26, the check landed
;; after). Set GROG_WIRE_TEST_JAR=1 to exercise a built jar instead.
(def spine-cmd
  (if (= "1" (System/getenv "GROG_WIRE_TEST_JAR"))
    (let [jar (io/file home "target/grog-spine.jar")]
      (when-not (.exists jar)
        (println "GROG_WIRE_TEST_JAR=1 but no target/grog-spine.jar") (System/exit 2))
      ["java" "--add-opens=java.base/java.lang=ALL-UNNAMED" "--enable-native-access=ALL-UNNAMED"
       "-cp" (str jar) "clojure.main" "-m" "grog.server"])
    ["clojure" "-M" "-m" "grog.server"]))

(defn- start-spine! []
  (let [pb (doto (ProcessBuilder. ^java.util.List (vec spine-cmd))
             (.directory (io/file home))
             (.redirectError java.lang.ProcessBuilder$Redirect/INHERIT))]
    (doto (.environment pb)
      (.put "GROG_CONFIG_HOME" (str cfg))
      (.put "GROG_PROJECTS_DIR" (str (io/file tmp "projects")))
      (.put "GROG_SERVER_SOCKET" sock-path)
      (.put "GROG_SERVER_DAEMON" "1")
      (.put "GROG_SERVER_NO_TCP" "1")
      (.put "GROG_MCP_ENABLED" "0")
      (.put "GROG_MCP_HTTP" "0")
      (.put "XDG_RUNTIME_DIR" (str run)))
    (.start pb)))

(println "\n=== start a private spine (unix socket, no tcp) ===")
(def proc (start-spine!))

;; wait for the socket to appear — the spine binds it before it serves
(defn- wait-for-socket! []
  (loop [n 0]
    (cond
      (and (fs/exists? sock-path) (> n 3)) true
      (> n 600) false
      :else (do (Thread/sleep 100) (recur (inc n))))))

(def socket-ready? (wait-for-socket!))
(check-true! "the private spine bound its socket" socket-ready?)

(defn- rpc-raw
  "One frame over the Unix socket. Returns the parsed response map (or nil on a
  read timeout). Opens its own connection so a refusal cannot poison the next
  frame — and that independence is deliberate: a refused client must not be able
  to send a second request on the same clean stream and be believed."
  [frame]
  (with-open [ch (java.nio.channels.SocketChannel/open java.net.StandardProtocolFamily/UNIX)]
    (.connect ch (java.net.UnixDomainSocketAddress/of (str sock-path)))
    (let [w (io/writer (java.nio.channels.Channels/newOutputStream ch))
          r (java.io.BufferedReader.
             (io/reader (java.nio.channels.Channels/newInputStream ch)))]
      (binding [*out* w]
        (println (json/generate-string frame)))
      (.flush w)
      (let [line (deref (future (.readLine r)) 30000 nil)]
        (when line (json/parse-string line true))))))

;; --- B. the compatible frame is served --------------------------------------

(println "\n=== B. a client at the right version is ANSWERED ===")
(def ok-resp (rpc-raw {:jsonrpc "2.0" :id "ok" :method "startup"
                       :params {} :wire clj-v}))
(check-true! "the compatible frame got a result" (contains? ok-resp :result))
(check! "and the response is stamped with the spine's wire version" clj-v (:wire ok-resp))
(check! "the startup payload agrees with the frame" clj-v (get-in ok-resp [:result :wire]))

;; --- C. an UNVERSIONED client is refused (the stale UI on disk today) -------

(println "\n=== C. a client that declares NOTHING is REFUSED ===")
(def none-resp (rpc-raw {:jsonrpc "2.0" :id "none" :method "startup" :params {}}))
(check! "no result at all" nil (:result none-resp))
(check! "refused with -32002" -32002 (get-in none-resp [:error :code]))
(check! "and it names the CLIENT as the stale half" "unknown-or-unversioned"
        (get-in none-resp [:error :data :stale]))
(check-true! "the message tells the user to update"
             (str/includes? (str/lower-case (str (get-in none-resp [:error :message])))
                            "update"))


;; --- C2. a client BELOW this spine's version is refused --------------------
;;
;; Version 0 is the canonical "behind": it is what shipped before this check, so
;; it stands in for every older UI. Guarded on (> clj-v 0) so this stays
;; meaningful if the baseline ever moves past 1 — at 1 the real "one behind"
;; consumer does not exist yet, and v0 is its honest proxy.

(println "\n=== C2. a client BELOW this spine's version is REFUSED ===")
(when (pos? clj-v)
  (def old-resp (rpc-raw {:jsonrpc "2.0" :id "old" :method "startup"
                          :params {} :wire 0}))
  (check! "no result" nil (:result old-resp))
  (check! "refused with -32002" -32002 (get-in old-resp [:error :code]))
  (check! "the CLIENT is named stale" "client" (get-in old-resp [:error :data :stale]))
  (check! "and the refusal reports the version it saw" 0
          (get-in old-resp [:error :data :your-wire])))

;; --- D. a client AHEAD is refused, and the SPINE is named stale -------------

(println "\n=== D. a client NEWER than the spine is REFUSED, spine blamed ===")
(def ahead-resp (rpc-raw {:jsonrpc "2.0" :id "ahead" :method "startup"
                          :params {} :wire (inc clj-v)}))
(check! "no result" nil (:result ahead-resp))
(check! "refused with -32002" -32002 (get-in ahead-resp [:error :code]))
(check! "the SPINE is named stale (the right instruction)" "spine"
        (get-in ahead-resp [:error :data :stale]))
(check-true! "and the message says so rather than 'update your UI'"
             (str/includes? (str (get-in ahead-resp [:error :message])) "SPINE"))

;; --- E. refusal is per-frame, and a good frame still works afterwards ------

(println "\n=== E. a refusal does not wedge the spine for a good client ===")
(def after-resp (rpc-raw {:jsonrpc "2.0" :id "after" :method "startup"
                          :params {} :wire clj-v}))
(check-true! "the spine still answers a compatible frame" (contains? after-resp :result))

;; --- teardown --------------------------------------------------------------

(println "\n=== teardown ===")
(try (.destroy ^Process proc) (catch Throwable _ nil))
(Thread/sleep 400)
(try (fs/delete-tree tmp) (catch Throwable _ nil))
(println (str "  cleaned " tmp))

(println)
(println (if (zero? @failures)
           "wire-version-test: all checks passed"
           (str "wire-version-test: " @failures " FAILURE(S)")))
(System/exit (if (zero? @failures) 0 1))
