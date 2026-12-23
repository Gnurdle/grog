#!/usr/bin/env bb
;; PINNING A PROJECT — over the REAL wire.
;;
;;   clojure -M scripts/pin-project-test.clj
;;
;; The rail is drawn in three parts — pinned, recent, everything else in alpha
;; order — and the pin is the one thing in it that is a choice rather than a
;; timestamp. This pins the SPINE half:
;;
;;   1. `set-pinned` writes `:pinned true` into that project's own `project.edn`
;;      (a pin is a property of the project, not of one window), and `projects`
;;      reports it, because the rail is drawn from that answer.
;;   2. UNPINNING REMOVES THE KEY — not `:pinned false`. `write-manifest!` MERGES,
;;      so a false left behind is a line nothing can clear, and the same shape
;;      as the old model pin (a key the user could never get rid of). The file
;;      is the assertion: `:pinned` is not in it after an unpin.
;;   3. It refuses a blank name and says why, rather than answering `:pinned
;;      false` so a caller reads a no-op as a success.
;;   4. Other projects' manifests are untouched.
;;
;; HERMETIC: its own config home and projects home, re-exec'd, like
;; project-delete-test.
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

(def ^:private site (or (System/getenv "GROG_PP_SITE")
                        (str (System/getProperty "java.io.tmpdir")
                             "/grog-pin-" (System/currentTimeMillis))))
(def ^:private cfg (str site "/config"))
(def ^:private run (str site "/run"))
(def ^:private projects-home (str site "/projects"))

(when-not (= "1" (System/getenv "GROG_PP_CHILD"))
  (.mkdirs (io/file cfg "endpoints"))
  (.mkdirs (io/file run))
  (.mkdirs (io/file projects-home))
  (spit (io/file cfg "grog.edn")
        (pr-str {:projects {:dir projects-home}
                 :sessions {:auto-park-idle-ms 300000 :auto-park-grace-ms 0}}))
  (let [pb (doto (ProcessBuilder.
                  ["clojure" "-M" (str (System/getProperty "user.dir")
                                       "/scripts/pin-project-test.clj")])
             (.redirectErrorStream true)
             (.redirectOutput (io/file site "out.log")))
        e (.environment pb)]
    (doseq [k (vec (.keySet e))] (when (str/starts-with? k "GROG_") (.remove e k)))
    (.put e "GROG_PP_CHILD" "1")
    (.put e "GROG_PP_SITE" site)
    (.put e "GROG_CONFIG_HOME" cfg)
    (.put e "XDG_RUNTIME_DIR" run)
    (.put e "GROG_PROJECTS_DIR" projects-home)
    (.put e "GROG_MCP_ENABLED" "0")
    (.put e "GROG_MCP_HTTP" "0")
    (let [pr (.start pb) code (.waitFor pr)]
      (with-open [r (io/reader (io/file site "out.log"))]
        (doseq [line (line-seq r)] (println line)))
      ;; KEEP the site on failure — a deleted log is an undebuggable failure.
      (when (zero? code)
        (doseq [f (reverse (file-seq (io/file site)))]
          (try (io/delete-file f true) (catch Throwable _ nil))))
      (System/exit code))))

;; ---------------------------------------------------------------------------
;; THE CHILD
;; ---------------------------------------------------------------------------
(require '[grog.projects :as projects])

(defn- free-port [] (with-open [ss (java.net.ServerSocket. 0)] (.getLocalPort ss)))
(def ^:private port (free-port))

(defn- spawn-spine []
  (let [pb (doto (ProcessBuilder. ["clojure" "-M" "-m" "grog.server"])
             (.directory (io/file (System/getProperty "user.dir")))
             (.redirectErrorStream true)
             (.redirectOutput (io/file site "spine.log")))
        e (.environment pb)]
    (doseq [k (vec (.keySet e))] (when (str/starts-with? k "GROG_") (.remove e k)))
    (.putAll e {"GROG_CONFIG_HOME" cfg "XDG_RUNTIME_DIR" run
                "GROG_PROJECTS_DIR" projects-home
                "GROG_SERVER_DAEMON" "1" "GROG_MCP_ENABLED" "0"
                "GROG_MCP_HTTP" "0" "GROG_SERVER_PORT" (str port)
                "GROG_SERVER_BIND" "127.0.0.1"
                "HOME" (System/getProperty "user.home")})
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
        (deref d 60000 {:error {:message "CLIENT TIMEOUT"}})))))

(def ^:private home (io/file projects-home))
(defn- result [rpc method params] (:result (rpc method params)))
(defn- proj-row [rpc nm] (first (filter #(= nm (:name %)) (or (result rpc "projects" {}) []))))

(def proc (spawn-spine))
(def ^:private rdv-file (io/file cfg "endpoints" "default.json"))
(loop [n 0] (when (and (< n 120) (not (.exists rdv-file))) (Thread/sleep 500) (recur (inc n))))
(def ^:private rdv (json/parse-string (slurp rdv-file) true))
(def ^:private rpc (client (:socket rdv)))

;; --- 0. fixtures -----------------------------------------------------------
(println "\n=== 0. fixtures: two projects ===")
(result rpc "create-project" {:name "alpha"})
(result rpc "create-project" {:name "beta"})
(check! "both projects were created" true
        (and (some? (proj-row rpc "alpha")) (some? (proj-row rpc "beta"))))
(check! "…and neither is pinned to start with" nil (:pinned (proj-row rpc "alpha")))

;; --- 1. pin ----------------------------------------------------------------
(println "\n=== 1. pinning alpha ===")
(def pin-res (result rpc "set-pinned" {:name "alpha" :pinned true}))
(check! "set-pinned reports the new state" true (:pinned pin-res))
(check! "…for that project" "alpha" (:name pin-res))
(check! "the projects list reports alpha pinned" true (:pinned (proj-row rpc "alpha")))
(check! "…and beta is NOT pinned" nil (:pinned (proj-row rpc "beta")))
(check! "the manifest on disk carries :pinned true" true
        (true? (:pinned (projects/manifest-for "alpha"))))
(check! "…and the file really says it" true
        (str/includes? (slurp (io/file home "alpha" "project.edn")) ":pinned true"))
(check! "…and the other project's manifest is untouched" nil
        (:pinned (projects/manifest-for "beta")))

;; --- 2. unpin REMOVES the key ---------------------------------------------
(println "\n=== 2. unpinning alpha ===")
(def unpin-res (result rpc "set-pinned" {:name "alpha" :pinned false}))
(check! "set-pinned reports the new state" false (:pinned unpin-res))
(check! "the projects list no longer reports it pinned" nil (:pinned (proj-row rpc "alpha")))
(check! "…and :pinned is GONE from the manifest — not left as false" false
        (contains? (projects/manifest-for "alpha") :pinned))
(check! "…the file has no :pinned line at all" false
        (str/includes? (slurp (io/file home "alpha" "project.edn")) ":pinned"))
(check! "…and the rest of the manifest is intact" "alpha"
        (:name (projects/manifest-for "alpha")))

;; --- 3. a blank name is refused, not a silent no-op ------------------------
(println "\n=== 3. a blank name says why ===")
(def blank (result rpc "set-pinned" {:name "   " :pinned true}))
(check! "a blank name is refused" false (:pinned blank))
(check! "…with a reason" true (boolean (str/includes? (str (:error blank)) "name")))

;; --- 4. THE RECENT SHORTLIST is an LRU over SWITCHES, not activity ---------
(println "\n=== 4. the Recent shortlist: an LRU over switches ===")
(defn- recent-rank [rpc nm] (:recent (proj-row rpc nm)))
;; no switch has happened yet, so nothing is on the shortlist
(check! "a fresh project is not on the shortlist" nil (recent-rank rpc "alpha"))
;; `open` is a switch: it is what the rail's pick and the dialog's pick do
(def a-sess (:id (result rpc "open" {:project "alpha"})))
(check! "opening a project puts it on the shortlist, at rank 0" 0 (recent-rank rpc "alpha"))
(result rpc "open" {:project "beta"})
(check! "…and the next switch is rank 0, pushing the first to 1"
        [0 1] [(recent-rank rpc "beta") (recent-rank rpc "alpha")])
;; re-switching to alpha MOVES it back to the front — a dup would take 2 slots
(result rpc "open" {:project "alpha"})
(check! "re-switching MOVES it to the front, no duplicate" 0 (recent-rank rpc "alpha"))
(check! "…and beta is 1" 1 (recent-rank rpc "beta"))
(check! "…and the list has no duplicate" 2 (count (projects/recent-projects)))
;; AN ACTIVITY IS NOT A SWITCH. A turn's `:updated-at` must not change the
;; shortlist — that is the difference between the LRU and the 14-day window
;; this replaced (a window is activity: the project you last RAN something in).
(let [before (projects/recent-projects)]
  (Thread/sleep 30)
  ;; a session's timestamp moves without any switch at all
  (result rpc "resume" {:id a-sess})
  (check! "a session's activity does NOT reorder the shortlist" before
          (projects/recent-projects)))

;; --- 4b. a DETACH is not a switch -----------------------------------------
;;
;; `close` is the tab going away, and `client/loop` writes last-used from there
;; (the deterministic signal for the NEXT launch). That is not the user moving
;; between projects, so it must NOT reorder the shortlist — otherwise "the
;; project I closed last" is the most recent, whatever you switched to.
(println "\n=== 4b. a detach does NOT reorder the shortlist ===")
(def b-sess (:id (result rpc "open" {:project "beta"})))
(def before-close (projects/recent-projects))
(result rpc "close" {:id b-sess})
(check! "closing a session leaves the shortlist alone" before-close
        (projects/recent-projects))
;; and the last-used marker still moves (the next launch opens there)
(check! "…but the last-used marker still moved to beta" "beta"
        (str/trim (slurp (io/file home ".active-project"))))

;; --- 5. the cap is 8 -------------------------------------------------------
(println "\n=== 5. the shortlist is capped at 8 ===")
(doseq [n (mapv #(str "cap-" %) (range 12))]
  (result rpc "create-project" {:name n})
  (result rpc "open" {:project n}))
(def recents (projects/recent-projects))
(check! "the shortlist holds no more than 8" 8 (count recents))
(check! "…newest first: the last switch is at the front" "cap-11" (first recents))
(check! "…and the oldest fell off the end" false (boolean (some #{"cap-0"} recents)))

(println)
(if (pos? @failures)
  (do (println (str "pin-project-test: FAILED — " @failures " check(s)"))
      (System/exit 1))
  (do (println "pin-project-test: all checks passed") (System/exit 0)))
