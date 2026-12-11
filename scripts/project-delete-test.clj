#!/usr/bin/env bb
;; DELETING A PROJECT FROM THE PICKER — over the REAL wire.
;;
;;   clojure -M scripts/project-delete-test.clj
;;
;; The report: "there should be a way on the project selector to be able to
;; delete a project". The picker could list, switch and create; `/project rm
;; <name>` existed only on the command line. So the one surface where a user
;; chooses between projects was the one surface where a project could not be
;; removed, and the projects home only ever grew.
;;
;; This pins the SPINE half — the part that can destroy work:
;;
;;   1. `delete-project` is REFUSED without `:confirm? true`. A destructive call
;;      a forgetful caller can fire is one that will be fired by accident.
;;   2. It refuses the ACTIVE project (grog is always in a project) and the
;;      GETTING-STARTED project (grog's own documentation, and the way back to
;;      onboarding) — and says WHY, because a refusal nobody can read looks
;;      exactly like a delete that did nothing.
;;   3. It really deletes the directory: the notes, and every saved session
;;      record inside it. A live session for that project is killed with it, so
;;      memory and disk agree instead of leaving a tab that answers once more and
;;      then cannot resume.
;;   4. Other projects are untouched.
;;
;; HERMETIC: its own config home and its own projects home, and a re-exec so the
;; config is read from there — a test that deletes in the real `~/grog-projects`
;; would delete a developer's own work.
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

;; The site is NAMED BY THE PARENT and handed to the child, so both halves write
;; their logs into the ONE directory (until then the child computed its own name
;; and its spine log went to a directory that did not exist).
(def ^:private site (or (System/getenv "GROG_PDT_SITE")
                        (str (System/getProperty "java.io.tmpdir")
                             "/grog-project-delete-" (System/currentTimeMillis))))
(def ^:private cfg (str site "/config"))
(def ^:private run (str site "/run"))
(def ^:private projects-home (str site "/projects"))

(when-not (= "1" (System/getenv "GROG_PROJECT_DELETE_CHILD"))
  (.mkdirs (io/file cfg "endpoints"))
  (.mkdirs (io/file run))
  (.mkdirs (io/file projects-home))
  (spit (io/file cfg "grog.edn")
        (pr-str {:projects {:dir projects-home}
                 :sessions {:auto-park-idle-ms 3000 :auto-park-grace-ms 0}}))
  (let [pb (doto (ProcessBuilder.
                  ["clojure" "-M" (str (System/getProperty "user.dir")
                                       "/scripts/project-delete-test.clj")])
             (.redirectErrorStream true)
             (.redirectOutput (io/file site "out.log")))
        e (.environment pb)]
    (doseq [k (vec (.keySet e))] (when (str/starts-with? k "GROG_") (.remove e k)))
    (.put e "GROG_PROJECT_DELETE_CHILD" "1")
    (.put e "GROG_PDT_SITE" site)
    (.put e "GROG_CONFIG_HOME" cfg)
    (.put e "XDG_RUNTIME_DIR" run)
    (.put e "GROG_MCP_ENABLED" "0")
    (.put e "GROG_MCP_HTTP" "0")
    (let [pr (.start pb)
          code (.waitFor pr)]
      (with-open [r (io/reader (io/file site "out.log"))]
        (doseq [line (line-seq r)] (println line)))
      ;; KEEP THE SITE on failure — a deleted log is an undebuggable failure.
      (when (zero? code)
        (doseq [f (reverse (file-seq (io/file site)))]
          (try (io/delete-file f true) (catch Throwable _ nil))))
      ;; NO trailing `(System/exit 0)` here: this file runs in BOTH modes, and a
      ;; bare exit after the parent's branch would also end the CHILD process
      ;; before it ran a single check (it did — the whole test passed vacuously,
      ;; printing nothing). The parent exits above, inside the `when-not`.
      (System/exit code))))

;; ===========================================================================
;; THE CHILD: spawn a real spine, drive it over its socket, assert.
;; ===========================================================================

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
                "GROG_SERVER_DAEMON" "1" "GROG_MCP_ENABLED" "0"
                "GROG_MCP_HTTP" "0" "GROG_SERVER_PORT" (str port)
                "GROG_SERVER_BIND" "127.0.0.1"
                "HOME" (System/getProperty "user.home")})
    (.start pb)))

(defn- client
  "A socket client that returns the WHOLE json-rpc envelope, so a refusal is
  visible as `:error` instead of reading as a nil answer."
  [socket]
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
(defn- project-names [rpc] (set (map :name (or (result rpc "projects" {}) []))))

(def proc (spawn-spine))
(def ^:private rdv-file (io/file cfg "endpoints" "default.json"))
(loop [n 0] (when (and (< n 120) (not (.exists rdv-file))) (Thread/sleep 500) (recur (inc n))))
(def ^:private rdv (json/parse-string (slurp rdv-file) true))
(def ^:private rpc (client (:socket rdv)))

;; --- 0. fixtures -----------------------------------------------------------
(println "\n=== 0. fixtures: two projects, each with a live session ===")
(def kept-sess (:id (result rpc "open" {:project "kept"})))
(def doomed-sess (:id (result rpc "open" {:project "doomed"})))
(check! "both sessions opened" true (and (boolean kept-sess) (boolean doomed-sess)))
(check! "…and the spine lists both projects" true
        (and (contains? (project-names rpc) "kept")
             (contains? (project-names rpc) "doomed")))
;; a note in the doomed project, so "its notes went with it" is a real claim.
;; (`notes/` is scaffolded by `create-project`; a project that only ever had a
;; session opened in it has the directory but maybe not the subfolder.)
(.mkdirs (io/file home "doomed" "notes"))
(spit (io/file home "doomed" "notes" "deep.md") "# deep\n\nsomething to lose\n"
      :encoding "UTF-8")
;; a PARKED record in the doomed project: the directory holds it, and a record
;; left behind would be a conversation resumable from a project that is gone.
(def parked (result rpc "park" {:id doomed-sess}))
(check! "the doomed project's session was parked to a record on disk" true
        (true? (:ok parked)))
(check! "…and a record file really is in its state/sessions" true
        (boolean (and (.isDirectory (io/file home "doomed" "state" "sessions"))
                      (seq (.listFiles (io/file home "doomed" "state" "sessions"))))))

;; --- 1. no confirmation, no delete ----------------------------------------
(println "\n=== 1. a delete without :confirm? true is REFUSED ===")
(def no-confirm (result rpc "delete-project" {:name "doomed"}))
(check! "it is refused" false (:deleted no-confirm))
(check! "…and the refusal names the missing confirmation" true
        (boolean (re-find #"confirm" (str (:error no-confirm)))))
(check! "…and the project is still on disk" true (.isDirectory (io/file home "doomed")))

;; --- 2. the project you are LOOKING AT cannot go --------------------------
(println "\n=== 2. the project of an OPEN TAB is REFUSED, with the reason ===")
;; `watch` is how a client says "I am showing this session", i.e. it has a tab
;; on it — the same signal the picker's disabled ✕ is drawn from. Grog is always
;; in a project, so the one you are typing in must be switched away from first.
(result rpc "watch" {:id kept-sess})
(def active-attempt (result rpc "delete-project" {:name "kept" :confirm? true}))
(check! "it is refused" false (:deleted active-attempt))
(check! "…and it says to switch away from (or close) that tab first" true
        (boolean (re-find #"switch away|close that tab" (str (:error active-attempt)))))
(check! "…and the project is still on disk" true (.isDirectory (io/file home "kept")))
;; AND UNWATCHED IT IS DELETABLE: a project nobody has a tab on is a project you
;; have put down, and putting something down must not make it permanent — a
;; refusal that can never be lifted is a project you can never remove.
(def put-down (:id (result rpc "open" {:project "put-down"})))
;; `watch` needs a LIVE session: `ensure-live!` revives a parked one, and this is
;; the live one `open` just made — but the WATCH has to be on it while it is
;; awake, so assert the count rather than assuming the call took.
(check! "a tab is taken on the put-down session" 1 (result rpc "watch" {:id put-down}))
(check! "the project of a watched session is refused" false
        (:deleted (result rpc "delete-project" {:name "put-down" :confirm? true})))
(result rpc "unwatch" {:id put-down})
(check! "…and once nothing is looking at it, the same project can go" true
        (:deleted (result rpc "delete-project" {:name "put-down" :confirm? true})))
(check! "…and it is gone" false (.isDirectory (io/file home "put-down")))

;; --- 3. the getting-started project cannot go ----------------------------
(println "\n=== 3. the GETTING-STARTED project is REFUSED ===")
;; It is the app's own documentation and the way back to onboarding.
;; `requiring-resolve` returns the VAR — `(str var)` is "#'grog.projects/…",
;; which is a different (and deletable) project. Deref it.
(def boot-name (str @(requiring-resolve 'grog.projects/bootstrap-project-name)))
(result rpc "create-project" {:name boot-name})
(def boot-attempt (result rpc "delete-project" {:name boot-name :confirm? true}))
(check! "it is refused" false (:deleted boot-attempt))
(check! "…and the refusal says which project it is" true
        (boolean (re-find #"getting-started" (str (:error boot-attempt)))))
(check! "…and it is still on disk" true (.isDirectory (io/file home boot-name)))

;; --- 4. the real delete ---------------------------------------------------
(println "\n=== 4. a confirmed delete removes the project and everything in it ===")
(def del (result rpc "delete-project" {:name "doomed" :confirm? true}))
(check! "the delete succeeds" true (:deleted del))
(check! "…the directory is gone" false (.isDirectory (io/file home "doomed")))
(check! "…so its notes are gone" false (.exists (io/file home "doomed" "notes" "deep.md")))
(check! "…and its saved session records went with the directory" false
        (boolean (.isDirectory (io/file home "doomed" "state" "sessions"))))
(check! "…the spine no longer lists it" false (contains? (project-names rpc) "doomed"))
(check! "…and every project left behind is untouched" true
        (and (.isDirectory (io/file home "kept"))
             (.isDirectory (io/file home boot-name))))

;; --- 5. a live session dies with its project ------------------------------
(println "\n=== 5. a LIVE session is killed with its project ===")
;; Otherwise it answers one more turn and then fails to resume — a lost
;; conversation rather than a deleted project.
(def live-doomed (:id (result rpc "open" {:project "live-doomed"})))
(check! "a live session exists for the project" true (boolean live-doomed))
(def del-live (result rpc "delete-project" {:name "live-doomed" :confirm? true}))
(check! "the delete succeeds" true (:deleted del-live))
(def rows (or (result rpc "sessions" {}) []))
(check! "…and the live session is gone from the spine, not left dangling"
        nil (first (filter #(= (str live-doomed) (str (:id %))) rows)))
(check! "…and prompting it now fails instead of answering" true
        (boolean (:error (rpc "prompt" {:id live-doomed :text "still there?"}))))
(check! "…and its directory is gone" false (.isDirectory (io/file home "live-doomed")))

;; --- teardown -------------------------------------------------------------
(.destroy proc)
(.waitFor proc)
(println)
(if (pos? @failures)
  (do (println (str "project-delete-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "project-delete-test: all checks passed") (System/exit 0)))
