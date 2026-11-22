(ns grog.procedure-history
  "RUN HISTORY for procedures — the answer to `when did this last pass, and what
  changed since?`

  Kept in the project's OWN memory store (`<project>/state/mem.db`), because that is
  where a project's durable facts live (`grog.assoc-memory`), and because a procedure
  belongs to one project. The key shape is `procedure.<id>.run.<UTC>` — a zero-padded,
  UTC, sortable key, so `SELECT … WHERE key LIKE 'procedure.x.run.%' ORDER BY key DESC
  LIMIT 1` is the last run and no index is needed (`key` is the PRIMARY KEY).

  WHY A SEPARATE NAMESPACE instead of a call through the MCP memory tools: history is
  written by the RUNNER, and the runner must work with no model and no MCP bundle — a
  headless chron job, or a spine with `GROG_MCP_ENABLED=0`. It writes the same schema
  directly (`assoc(key,value)`, TEXT key, BLOB value) so the store stays one store.

  A RUN MAY ALSO BE WRITTEN WHEN IT FAILS, and it must: a history that only records
  successes is a history that answers 'when did this last pass' with a lie by omission.
  `:status` carries `:ok` / `:failed` / `:refused`, and `:stopped-at` names the step."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [grog.projects :as projects]
            [grog.version :as version])
  (:import (java.io File)
           (java.time Instant)
           (java.time.format DateTimeFormatter)
           (java.util Date)))

;; ---------------------------------------------------------------------------
;; the store
;; ---------------------------------------------------------------------------

(def ^:private table-name
  "THE REAL TABLE. `grog.assoc-memory` names its table **assoc**, not `memory` —
  measured against `engage-box/state/mem.db`, whose only table is `assoc` with
  columns key/value/updated_at. The first version of this namespace created its own
  table called `memory`, which means every run it 'recorded' went somewhere NOTHING
  ELSE READS: the history looked implemented and was invisible to the assistant that
  was supposed to use it. History in a private table is not history."
  "assoc")

(def ^:private ddl
  (str "CREATE TABLE IF NOT EXISTS " table-name " ("
       "key TEXT PRIMARY KEY, "
       "value BLOB NOT NULL, "
       "updated_at TEXT)"))


(defn store-file
  "The project's default store (`<project>/state/mem.db`), or nil when there is no
  active project — in which case there is nowhere honest to put a run.

  PUBLIC because the DRAFTER (`grog.teach.draft`) reads the SAME store for the rules
  that supply a step's `:why`; two copies of the JDBC plumbing would let the two
  drift, and a rule the history can write that the drafter cannot read is a rule the
  user typed for nothing."
  ^File []
  (some-> (projects/active-memory-db-path) io/file))

(defn open [^File f]
  (Class/forName "org.sqlite.JDBC")
  (java.sql.DriverManager/getConnection (str "jdbc:sqlite:" (.getPath f))))

(defn ensure-schema! [conn]
  (with-open [st (.createStatement conn)]
    (.execute st ddl)))

(defn- now-key
  "`20261122T143005Z` — UTC, zero-padded, sortable. The padding is the point: an
  unpadded hour (`T9:05`) sorts AFTER `T14:31` as text, which is the exact bug the
  `prove-it` skill exists to catch and which a timestamp key must not reintroduce."
  []
  (.format (DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'")
           (.atZone (Instant/now) (java.time.ZoneOffset/UTC))))

(defn- cheshire-generate
  "Serialise a run summary. cheshire is already a grog dependency (the MCP bundle and
  every tool result use it), so this is a plain call — the earlier `requiring-resolve`
  version threw `Attempting to call unbound fn`, which is why history silently did
  nothing at all."
  [m]
  (json/generate-string m))

;; ---------------------------------------------------------------------------
;; writing a run
;; ---------------------------------------------------------------------------

(defn record-run!
  "Append one run to the project's store. Returns {:key … :db …}, or
  {:skipped :no-active-project} when there is nowhere to write.

  `result` is what `grog.procedures/run-procedure` returns. A short, honest summary is
  stored — not the whole log, which can be megabytes and would make the store a dump."
  [procedure-id result]
  (if-let [^File f (store-file)]
    (let [k (str "procedure." procedure-id ".run." (now-key))
          body {:procedure procedure-id
                :at (str (Instant/now))
                :status (name (or (:status result) :unknown))
                :ran (:ran result 0)
                :failed (:failed result 0)
                :failed-steps (vec (:failed-steps result []))
                :stopped-at (:stopped-at result)
                :not-run (vec (:not-run result []))
                :check-failures (:check-failures result 0)
                :duration-ms (:duration-ms result)
                :grog-version (version/version)}
          json (cheshire-generate body)]
      (.mkdirs (.getParentFile f))
      (with-open [conn (open f)]
        (ensure-schema! conn)
        (with-open [ps (.prepareStatement conn
                        (str "INSERT INTO " table-name
                             " (key,value,updated_at) VALUES(?,?,?) "
                             "ON CONFLICT(key) DO UPDATE SET value=excluded.value, "
                             "updated_at=excluded.updated_at"))]
          (.setString ps 1 k)
          (.setBytes ps 2 (.getBytes ^String json "UTF-8"))
          (.setString ps 3 (str (Instant/now)))
          (.executeUpdate ps)))
      {:key k :db (.getPath f)})
    {:skipped :no-active-project}))

;; ---------------------------------------------------------------------------
;; reading it back
;; ---------------------------------------------------------------------------

(defn- parse-value [^bytes b]
  (let [s (String. b "UTF-8")]
    (try (json/parse-string s true)
         (catch Throwable _ s))))

(defn last-run
  "The most recent run of `procedure-id`, or nil. Newest first by KEY, which sorts
  chronologically because it is zero-padded UTC."
  [procedure-id]
  (when-let [^File f (store-file)]
    (when (.exists f)
      (with-open [conn (open f)]
        (ensure-schema! conn)
        (with-open [ps (.prepareStatement conn
                        (str "SELECT key,value FROM " table-name " WHERE key LIKE ? "
                             "ORDER BY key DESC LIMIT 1"))]
          (.setString ps 1 (str "procedure." procedure-id ".run.%"))
          (with-open [rs (.executeQuery ps)]
            (when (.next rs)
              {:key (.getString rs 1)
               :run (parse-value (.getBytes rs 2))})))))))

(defn recent-runs
  "The last `n` runs of `procedure-id`, newest first."
  ([procedure-id] (recent-runs procedure-id 10))
  ([procedure-id n]
   (when-let [^File f (store-file)]
     (when (.exists f)
       (with-open [conn (open f)]
         (ensure-schema! conn)
         (with-open [ps (.prepareStatement conn
                         (str "SELECT key,value FROM " table-name " WHERE key LIKE ? "
                              "ORDER BY key DESC LIMIT ?"))]
           (.setString ps 1 (str "procedure." procedure-id ".run.%"))
           (.setInt ps 2 (int n))
           (with-open [rs (.executeQuery ps)]
             (loop [acc []]
               (if (.next rs)
                 (recur (conj acc {:key (.getString rs 1)
                                   :run (parse-value (.getBytes rs 2))}))
                 acc)))))))))

(defn summarize-last
  "One line for a listing: `last run 2026-11-22T14:30:05Z — ok (3 step(s), 812 ms)`.
  nil when there is no history, so a caller can say `never run` rather than
  pretending."
  [procedure-id]
  (when-let [{:keys [run]} (last-run procedure-id)]
    (let [{:keys [at status ran duration-ms stopped-at failed]} run]
      (str "last run " at " — " (or status "?")
           (case (str status)
             "ok" (str " (" ran " step(s), " duration-ms " ms)")
             "failed" (str " at " (or stopped-at "?") " — " (or failed 0) " failed")
             "refused" " (a check failed, nothing ran)"
             "")))))
