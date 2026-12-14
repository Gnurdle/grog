#!/usr/bin/env bb
;; background-tab-test.clj — "detach a tab, let it run in the background, come
;; back to it", through the REAL adapter. No model, no network, no window.
;;
;;   clojure -M scripts/background-tab-test.clj
;;
;; What this pins is the part of backgrounding that was NOT true, because each of
;; these failures is silent:
;;
;;   1. A DETACH PERSISTS THE RECORD. It used to be written only at TURN END, so
;;      closing a tab mid-turn left the last record from an earlier turn — or
;;      none at all — and the conversation you had just had was gone.
;;   2. A SESSION WITH A QUEUED PROMPT IS NOT PARKED. `:running?` only becomes
;;      true once the worker has taken the prompt off the queue, so a detach that
;;      lands between the send and the start looked idle to the reaper — which
;;      then unloaded the session the user had just asked to work.
;;
;; WHAT IT DOES NOT COVER, deliberately: that a detach KEEPS the MCP child of a
;; turn in flight. That needs a real MCP server to observe, and a test that
;; asserted it by reading the code would pass either way. Say so rather than
;; implying the whole of backgrounding is pinned.
;;
;; ISOLATION. It opens a real session, which writes a real record, so it needs a
;; throwaway config home + projects dir, set in the ENVIRONMENT before
;; `grog.config` is first read — hence the re-exec, the same shape as
;; `session-park-test.clj`.
(require '[clojure.java.io :as io]
         '[grog.client :as client]
         '[grog.client.loop :as loop-adapter]
         '[grog.auto-park :as ap]
         '[grog.session-store :as ss])

(def ^:private tmp (str (System/getProperty "java.io.tmpdir")
                        "/grog-bg-tab-test-" (System/currentTimeMillis)))

(defn- link-warm-caches!
  "Link the REAL `~/.m2` and `~/.gitlibs` into `home`, which the child JVM is
  pointed at with `-Duser.home`. Those two are where the Clojure CLI reads its
  jars from, so an empty temp home means the child re-resolves every
  dependency from the network — even in an image where they are all baked. A
  jar cache is not config: linking it in keeps this test's isolation (the
  child still cannot read the developer's `~/.config/grog/grog.edn`) and stops
  the re-download.

  Best effort — a dev machine has both of these already, and a miss just means
  the child resolves what it needs the slow way, as it did before."
  [home]
  (let [real-home (System/getProperty "user.home")]
    (when (and real-home (not= real-home home))
      (doseq [d [".m2" ".gitlibs"]]
        (let [src (io/file real-home d)
              dst (io/file home d)]
          (when (and (.isDirectory src) (not (.exists dst)))
            (try
              (java.nio.file.Files/createSymbolicLink
               (.toPath dst) (.toPath src) (make-array java.nio.file.attribute.FileAttribute 0))
              (catch Throwable _ nil))))))))

(defn- delete-tree!
  "Recursively delete `f`, REMOVING A SYMLINK WITHOUT FOLLOWING IT.

  `file-seq` + `delete-file` cannot do this. `file-seq` descends through a
  symlinked directory (it lists the target's children), so a cleanup over a
  home containing `~/.m2 -> <real>` deleted every jar in the REAL cache —
  259 of them, measured 2026-12-14, which then broke every later test in the
  same job. A link is a file: unlink it and stop.

  Best effort; an undeletable file is not worth failing a test over."
  [f]
  (let [f (io/file f)]
    (cond
      (java.nio.file.Files/isSymbolicLink (.toPath f))
      (try (io/delete-file f true) (catch Throwable _ nil))

      (.isDirectory f)
      (do (doseq [c (.listFiles f)] (delete-tree! c))
          (try (io/delete-file f true) (catch Throwable _ nil)))

      :else (try (io/delete-file f true) (catch Throwable _ nil)))))

(when-not (= "1" (System/getenv "GROG_BG_TAB_TEST_CHILD"))
  (.mkdirs (io/file tmp "config"))
  (.mkdirs (io/file tmp "projects"))
  (spit (io/file tmp "config" "grog.edn")
        (pr-str {:projects {:dir (str tmp "/projects")}}))
  (let [pb (doto (ProcessBuilder.
                  ["clojure" "-M" (str (System/getProperty "user.dir")
                                       "/scripts/background-tab-test.clj")])
             (.redirectErrorStream true))]
    (.put (.environment pb) "GROG_BG_TAB_TEST_CHILD" "1")
    (.put (.environment pb) "GROG_CONFIG_HOME" (str tmp "/config"))
    (.put (.environment pb) "XDG_CONFIG_HOME" (str tmp "/config"))
    ;; AND THE JVM's OWN HOME. `grog.config` also merges a LEGACY fragment at
    ;; `~/.config/grog/grog.edn` whose `~` comes from `user.home` — the JVM
    ;; passwd entry, NOT $HOME. Without this the test read the developer's real
    ;; 11-key config (the log line above proves it) and opened a session against
    ;; their own projects home.
    (.put (.environment pb) "JAVA_TOOL_OPTIONS" (str "-Duser.home=" tmp))
    (link-warm-caches! tmp)
    (let [pr (.start pb)]
      (with-open [r (io/reader (.getInputStream pr))]
        (doseq [line (line-seq r)] (println line)))
      (delete-tree! tmp)
      (System/exit (.waitFor pr))))
  (System/exit 0))

(def failures (atom 0))
(defn- check!
  "Two arities, like the other suites: a plain fact, or an expected/actual pair."
  ([label ok?] (check! label ok? nil))
  ([label ok? detail]
   (println (str (if ok? "  PASS  " "  FAIL  ") label (when detail (str "  — " detail))))
   (when-not ok? (swap! failures inc))))
(defn- eq! [label expected actual]
  (check! label (= expected actual) (str "expected " (pr-str expected) ", got " (pr-str actual))))

(def ^:private !sessions (deref (var loop-adapter/!sessions)))
(defn- sess [id] (get @!sessions id))

(def proj "bg-tab-probe")
(def id (:id (client/open! proj)))

(check! "a session was opened to background" (some? id) (str "id=" (pr-str id)))

;; ---------------------------------------------------------------------------
;; 1. A DETACH WRITES THE RECORD
;;
;; Before this, `persist!` ran only at TURN END, so a detach mid-turn left
;; whatever an earlier turn had written. The user's next attach then replayed a
;; conversation missing the turn they had just paid for.
;; ---------------------------------------------------------------------------
(println "\n=== 1. a detach persists the record ===")

(let [s (sess id)]
  ;; a message in the conversation, as a turn would have added
  (swap! (:messages s) conj {:role "user" :content "what is in the rpms dir?"})
  (check! "the session has a conversation to lose" true (pos? (count @(:messages s))))
  ((:detach! s) :client-close)

  (let [rec (ss/find-record id)]
    (check! "a DETACHED session has a record on disk" true (some? rec))
    (eq! "…and the record has the conversation"
         1 (count (:messages rec)))
    (check! "…so the turn is resumable, not a tombstone"
            (= "what is in the rpms dir?" (:content (first (:messages rec)))))))

;; ---------------------------------------------------------------------------
;; 2. A QUEUED PROMPT IS WORK IN FLIGHT
;;
;; `:running?` is only true once the worker has taken the prompt off the queue,
;; so a reaper tick between the send and the start saw `:parked` + an idle
;; timestamp — and unloaded the session. A background tab lands in exactly that
;; window: the client unwatches and sends in the same breath.
;; ---------------------------------------------------------------------------
(println "\n=== 2. a queued prompt is never auto-parked ===")

;; THE WORKER IS A THREAD TAKING OFF THE SAME QUEUE. A first version of this
;; section queued a prompt on a LIVE session and then asserted it was still
;; there — a RACE with the very thread under test, and the take won. The failure
;; was the test's, not the code's.
;;
;; So the decision is stated on a session the adapter holds but nothing drains:
;; a registry entry with a real `LinkedBlockingQueue` and no worker behind it.
;; That is the same map `live-sessions` and `park-session!` read, so what is
;; measured is still the real seam — only the producer is absent, by design.
(let [probe-id "bg-probe#queued"
      q (java.util.concurrent.LinkedBlockingQueue.)
      _ (.put q {:text "a queued prompt"})
      ;; ONE entry, shaped like `sess-map`: the policy reads `:approvals`,
      ;; `:questions`, `:queue`, `:running?`, `:record-status`
      probe {:id probe-id :project "bg-probe" :queue q
             :approvals (atom {}) :questions (atom {}) :steer (atom [])
             :record-status (constantly :parked)
             :running? (atom false) :last-active (atom (System/currentTimeMillis))
             :watchers (atom 0)}]
  (swap! !sessions assoc probe-id probe)
  (try
    (check! "the probe really has one prompt queued"
            true (pos? (long (.size q))))
    (let [r (loop-adapter/park-session! probe-id)]
      (eq! "park REFUSES a session with a queued prompt" false (:ok r))
      (eq! "…and says why, rather than failing silently" "queued" (:state r)))
    (let [live (->> (loop-adapter/live-sessions)
                    (filter #(= probe-id (:id %)))
                    first)]
      (check! "the reaper is TOLD about the queued prompt (the summary carries it)"
              true (pos? (long (or (:queued live) 0))))
      ;; a truthy/falsey question, not `false` itself: `parkable?` answers with
      ;; the failing `cond` branch, and a branch of `false` vs nil is not a
      ;; distinction worth pinning — what matters is "not parkable".
      (check! "auto-park's POLICY refuses the same session"
              true (not (ap/parkable? live (System/currentTimeMillis) (long 0) (long 0)))))
    (finally (swap! !sessions dissoc probe-id))))

;; …and with the queue empty, the very same session is parkable: the difference
;; is the queue and nothing else
(let [probe-id "bg-probe#empty"
      probe {:id probe-id :project "bg-probe"
             :queue (java.util.concurrent.LinkedBlockingQueue.)
             :approvals (atom {}) :questions (atom {}) :steer (atom [])
             :record-status (constantly :parked)
             :running? (atom false) :last-active (atom (System/currentTimeMillis))
             :watchers (atom 0)}]
  (swap! !sessions assoc probe-id probe)
  (try
    (let [live (->> (loop-adapter/live-sessions)
                    (filter #(= probe-id (:id %)))
                    first)]
      (check! "an EMPTY queue is parkable (so the queue is the only difference)"
              true (boolean (ap/parkable? live (System/currentTimeMillis) (long 0) (long 0)))))
    (finally (swap! !sessions dissoc probe-id))))

(println "\n=== 3. with the queue empty, it parks again ===")

(let [r (loop-adapter/park-session! id)]
  (eq! "an idle session with an empty queue parks" true (:ok r))
  (eq! "…and leaves memory" nil (sess id))
  (check! "…while keeping its record" true (some? (ss/find-record id))))

;; resume for the cleanup below, so destroy has a live session to remove
(client/resume! id)
(client/destroy! id)

(println)
(if (pos? @failures)
  (do (println (str "background-tab-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "background-tab-test: all checks passed") (System/exit 0)))
