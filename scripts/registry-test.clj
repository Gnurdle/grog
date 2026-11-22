#!/usr/bin/env bb
;; THE ENDPOINT DIRECTORY — many spines, and the honesty of "is it alive?".
;;
;;   clojure -M scripts/registry-test.clj
;;
;; A bank of agents needs to answer "what spines are up and what shape are they?"
;; and the trap is that a registration FILE is a claim by a process. This pins:
;;
;;   1. round trip: an entry registered is an entry found, with role/labels kept
;;   2. LIVENESS IS DERIVED: our own pid reads alive, a dead pid reads dead,
;;      another machine reads UNKNOWN (not dead — we cannot see it from here)
;;   3. one spine stopping never un-registers another
;;   4. prune! removes the positively-dead and KEEPS the unknown
;;   5. the file is 0600 (it carries a bearer token) and JSON (clients are not
;;      Clojure — the rendezvous file's first version was EDN and the Electron
;;      client could not parse it)
(require '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(def failures (atom 0))
(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

;; A THROWAWAY CONFIG HOME, via a re-exec. The real config home has a real
;; running spine registered in it, and this test prunes and un-registers — so
;; pointing GROG_CONFIG_HOME at a temp dir has to happen in the ENVIRONMENT
;; before `grog.config` is first read. `System/getenv` cannot be rebound in a
;; running JVM, so the test re-runs ITSELF as a child with the variable set. This
;; is the same guard the spine tests use, done one level up.
(def ^:private tmp (str (System/getProperty "java.io.tmpdir")
                        "/grog-registry-test-" (System/currentTimeMillis)))
(when-not (= "1" (System/getenv "GROG_REGISTRY_TEST_CHILD"))
  (.mkdirs (java.io.File. tmp))
  (let [pb (doto (ProcessBuilder.
                  ["clojure" "-M" (str (System/getProperty "user.dir")
                                       "/scripts/registry-test.clj")])
             (.redirectErrorStream true))]
    (.put (.environment pb) "GROG_REGISTRY_TEST_CHILD" "1")
    (.put (.environment pb) "GROG_CONFIG_HOME" tmp)
    (.put (.environment pb) "GROG_REGISTRY_TEST_DIR" tmp)
    (let [p (.start pb)]
      (with-open [r (clojure.java.io/reader (.getInputStream p))]
        (doseq [line (line-seq r)] (println line)))
      (doseq [f (reverse (file-seq (java.io.File. tmp)))]
        (try (clojure.java.io/delete-file f true) (catch Throwable _ nil)))
      (System/exit (.waitFor p))))
  (System/exit 0))   ; unreachable: the child exits above

(require '[grog.registry :as reg])

(println "\n=== 1. round trip ===")
(reg/register! "bank-1" {:socket "/tmp/bank-1.sock" :host "127.0.0.1" :port 9641
                          :token "tok-1" :role :worker
                          :labels ["gitlab" "ci"] :max-sessions 4})
(def e (reg/entry "bank-1"))
(check! "the entry is found by name" "bank-1" (:name e))
(check! "the role is carried (it is how a bank labels its workers)" "worker" (:role e))
(check! "the labels are carried" ["gitlab" "ci"] (:labels e))
(check! "the capacity is carried" 4 (long (:max-sessions e)))
(check! "our own pid reads ALIVE" true (:alive? e))

(println "\n=== 2. liveness is DERIVED, never trusted ===")
;; A DEAD pid. Picking a "surely impossible" number is a trap — pids are
;; recycled, and a busy box can have 999999 live. Use a pid that DEFINITELY
;; cannot be alive: one past the OS maximum.
(reg/register! "ghost" {:socket "/tmp/ghost.sock" :port 9999})
(let [f (reg/file-for "ghost")
      m (json/parse-string (slurp f) true)
      ;; 2^31-1 is beyond any kernel's pid_max (4194304 on Linux by default)
      ;; KEYWORD keys: `parse-string … true` keywordises, and mixing a string
      ;; key beside a keyword one makes the WRITER emit duplicate JSON keys
      ;; (the last wins on read). `register!` now defends against that, but the
      ;; test should not rely on the defence.
      m (assoc m :pid 2147483646 :since 1)]
  (spit f (json/generate-string m)))
(check! "a dead pid reads DEAD" false (:alive? (reg/entry "ghost")))

(reg/register! "elsewhere" {:host "10.0.0.5" :port 9642 :remote? true})
(check! "another machine reads UNKNOWN, not dead (we cannot see it from here)"
        :unknown (:alive? (reg/entry "elsewhere")))

(check! "live-entries excludes the dead and the unknowable"
        ["bank-1"] (mapv :name (reg/live-entries)))

(println "\n=== 3. one spine stopping does not un-register another ===")
;; Simulate a DIFFERENT process's entry, then try to un-register it as ourselves.
(reg/register! "neighbour" {:socket "/tmp/n.sock"})
(let [f (reg/file-for "neighbour")
      m (json/parse-string (slurp f) true)]
  (spit f (json/generate-string (assoc m :pid 2147483644 :since 1))))
(reg/unregister! "neighbour")
(check! "an entry owned by another pid SURVIVES our unregister"
        true (some? (reg/entry "neighbour")))
(reg/unregister! "bank-1")
(check! "our own entry is removed" nil (reg/entry "bank-1"))

(println "\n=== 4. prune! removes the dead, keeps the unknown ===")
(def pruned (set (reg/prune!)))
(check! "the dead one was pruned" true (contains? pruned "ghost"))
(check! "…and the neighbour with a dead pid too" true (contains? pruned "neighbour"))
(check! "the UNKNOWN (remote) one was KEPT — cannot-check is not gone"
        true (some? (reg/entry "elsewhere")))

(println "\n=== 5. the file itself ===")
(reg/register! "file-check" {:port 9700 :token "secret-token"})
(def ^:private f (reg/file-for "file-check"))
(def raw (slurp f))
(check! "it is JSON, not EDN (the Electron client parses it with JSON.parse)" true
        (boolean (try (json/parse-string raw) true (catch Throwable _ false))))
(def perms (try (java.nio.file.attribute.PosixFilePermissions/toString
                 (.permissions ^java.nio.file.attribute.PosixFileAttributes
                               (java.nio.file.Files/readAttributes
                                (.toPath f)
                                java.nio.file.attribute.PosixFileAttributes
                                (make-array java.nio.file.LinkOption 0))))
                (catch Throwable _ "n/a")))
(check! "it is 0600 — it carries a bearer token" "rw-------" perms)
(check! "the token really is in it (so a TCP client can find it)" true
        (str/includes? raw "secret-token"))

;; --- cleanup ----------------------------------------------------------------
(doseq [x (reg/entries)] (try (io/delete-file (reg/file-for (:name x)) true) (catch Throwable _ nil)))
(doseq [x (reverse (file-seq (io/file (System/getenv "GROG_REGISTRY_TEST_DIR"))))]
  (try (io/delete-file x true) (catch Throwable _ nil)))

(println)
(if (pos? @failures)
  (do (println (str "registry-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "registry-test: all checks passed") (System/exit 0)))