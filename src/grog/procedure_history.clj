(ns grog.procedure-history
  "RUN HISTORY for procedures — the answer to `when did this last pass, and what
  changed since?`

  Kept in the project's OWN memory store (`<project>/state/mem.edn`, text snapshot
  beside the legacy `mem.db`), because that is where a project's durable facts live
  (`grog.assoc-memory`), and because a procedure belongs to one project. The key shape
  is `procedure.<id>.run.<UTC>` — a zero-padded, UTC, sortable key, so `SELECT … WHERE
  key LIKE 'procedure.x.run.%' ORDER BY key DESC LIMIT 1` is the last run and no index is
  needed.

  WHY A SEPARATE NAMESPACE instead of a call through the MCP memory tools: history is
  written by the RUNNER, and the runner must work with no model and no MCP bundle — a
  headless chron job, or a spine with `GROG_MCP_ENABLED=0`. It writes the same store
  directly (`grog.kv-store`), with the run body as an EDN map — a run written as JSON
  text before that change is still read (`parse-value`).

  A RUN MAY ALSO BE WRITTEN WHEN IT FAILS, and it must: a history that only records
  successes is a history that answers 'when did this last pass' with a lie by omission.
  `:status` carries `:ok` / `:failed` / `:refused`, and `:stopped-at` names the step."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [grog.kv-store :as kv]
            [grog.projects :as projects]
            [grog.version :as version])
  (:import (java.io File)
           (java.time Instant)
           (java.time.format DateTimeFormatter)))

;; ---------------------------------------------------------------------------
;; the store
;; ---------------------------------------------------------------------------

(def ^:private table-name
  "THE REAL STORE. `grog.assoc-memory` uses the same store — the text snapshot
  (`<project>/state/mem.edn`) that replaced the SQLite `assoc` table. History and
  assoc tools read and write the same file, so a rule or a run written by either is
  visible to the other."
  "assoc")


(defn store-file
  "The project's default store (`<project>/state/mem.db`; the text snapshot `mem.edn` lives beside it), or nil when there is no
  active project — in which case there is nowhere honest to put a run.

  PUBLIC because the DRAFTER (`grog.teach.draft`) reads the SAME store for the rules
  that supply a step's `:why`; two copies of the JDBC plumbing would let the two
  drift, and a rule the history can write that the drafter cannot read is a rule the
  user typed for nothing."
  ^File []
  (some-> (projects/active-memory-db-path) io/file))



(defn- now-key
  "`20261122T143005Z` — UTC, zero-padded, sortable. The padding is the point: an
  unpadded hour (`T9:05`) sorts AFTER `T14:31` as text, which is the exact bug the
  `prove-it` skill exists to catch and which a timestamp key must not reintroduce."
  []
  (.format (DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'")
           (.atZone (Instant/now) (java.time.ZoneOffset/UTC))))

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
                :grog-version (version/version)}]
      (.mkdirs (.getParentFile f))
      ;; the body is stored as the EDN map it is — not JSON text inside an EDN
      ;; string (see `grog.kv-store`): the file is pretty-printed and a diff
      ;; names the field that changed. `parse-value` still reads a run written
      ;; as JSON text before this change.
      (kv/set! f k body)
      {:key k :db (.getPath f)})
    {:skipped :no-active-project}))

;; ---------------------------------------------------------------------------
;; reading it back
;; ---------------------------------------------------------------------------

(defn- parse-value
  "A stored run as a map: it is an EDN map now, and JSON text in a run written
  before the format change (where `json/parse-string` of a map throws and the
  value is the map itself)."
  [v]
  (cond (map? v) v
        (string? v) (try (json/parse-string v) (catch Throwable _ v))
        :else v))

(defn last-run
  "The most recent run of `procedure-id`, or nil. Newest first by KEY, which sorts
  chronologically because it is zero-padded UTC."
  [procedure-id]
  (when-let [^File f (store-file)]
    ;; the stored VALUE (`all-entries-full`), not its text: a run is an EDN map
    ;; now, and text would be read back as a string (see `parse-value`)
    (let [entries (kv/all-entries-full f)
          matches (map (fn [[k e]] {:key k :run (parse-value (:value e))})
                       (filter (fn [[k _]] (str/starts-with? k (str "procedure." procedure-id ".run.")))
                               entries))]
      (when (seq matches)
        (first (reverse (sort-by :key matches)))))))

(defn recent-runs
  "The last `n` runs of `procedure-id`, newest first."
  ([procedure-id] (recent-runs procedure-id 10))
  ([procedure-id n]
   (when-let [^File f (store-file)]
     (let [entries (kv/all-entries-full f)
           matches (map (fn [[k e]] {:key k :run (parse-value (:value e))})
                        (filter (fn [[k _]] (str/starts-with? k (str "procedure." procedure-id ".run.")))
                                entries))]
       (vec (take n (reverse (sort-by :key matches))))))))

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
