(ns grog.registry
  "MANY SPINES ON ONE MACHINE — who is listening, where, and for what.

  THE QUESTION THIS ANSWERS. `grog.endpoint` publishes ONE default endpoint: the
  spine a desktop client should attach to. That is the right answer for a person
  with a window open, and the wrong one for a BANK of agents, which needs to know
  about every spine on the box — which are alive, what shape each one is, and how
  to reach each without guessing.

  So: an ENDPOINT DIRECTORY. `~/.config/grog/endpoints/<name>.json`, one file per
  spine, each in the same JSON shape `grog.endpoint` already writes (pid, host,
  port, socket, token, version), plus the role and capacity a bank needs:

    {:name \"bank-1\" :role :worker :labels [\"gitlab\" …] :max-sessions 8 …}

  `default.json` remains the DEFAULT endpoint — the one a GUI attaches to with no
  configuration — and is just one entry in the directory. Nothing about the
  single-spine case changes.

  LIVENESS IS DERIVED, NOT TRUSTED. A file is a claim by a process (the same
  lesson as `grog.session-store/observed-state`). An entry is reported alive only
  when its pid is still the process that wrote it — the recycled-pid test
  `grog.session/pid-alive-at?` already implements — or, for another machine, the
  honest answer is `:unknown`, because unreachable-from-here and dead are
  different facts.

  A stale entry is NOT deleted on read: a config directory shared over NFS, or a
  spine on a laptop that is asleep, would lose its registration for a reason that
  has nothing to do with it being gone. `prune!` is explicit."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [grog.endpoint :as endpoint]
            [grog.session :as session])
  (:import (java.io File)
           (java.lang ProcessHandle)
           (java.nio.file Files StandardCopyOption)))

(def ^:private safe-name-re
  ;; a name becomes a FILE NAME, so it may not be a path fragment
  #"[^A-Za-z0-9._-]")

(defn dir
  "The endpoint directory (created)."
  ^File []
  (let [d (io/file (.getParentFile (endpoint/rendezvous-file)))]
    (.mkdirs d)
    d))

(defn file-for ^File [name]
  (io/file (dir) (str (str/replace (str (or name "default")) safe-name-re "_") ".json")))

(defn- json-safe
  "Make a value JSON-representable. Keywords become strings (a `:role :worker`
  should read `\"worker\"` in the file, not blow up the writer), and a set
  becomes a vector."
  [v]
  (cond
    (keyword? v) (clojure.core/name v)
    (symbol? v) (str v)
    (map? v) (into {} (map (fn [[k x]] [(-> (str k) (str/replace #"^:" "")) (json-safe x)]) v))
    (set? v) (mapv json-safe v)
    (sequential? v) (mapv json-safe v)
    :else v))

(defn- read-file [^File f]
  (try
    (when (and (.exists f) (str/ends-with? (.getName f) ".json"))
      (let [m (json/parse-string (slurp f :encoding "UTF-8") true)]
        (when (map? m)
          ;; the file name is the name unless the entry says otherwise
          (let [nm (str/replace (.getName f) #"\.json$" "")]
            (assoc m :name (or (:name m) nm))))))
    (catch Throwable _ nil)))

;; --- liveness ---------------------------------------------------------------

(defn- alive-of
  "The liveness verdict for one entry. Three answers, because there are three
  facts: a live pid that is the process which wrote the entry; a pid that is gone
  or recycled; and a machine we cannot see from here."
  [m]
  (let [pid (:pid m)
        since (:since m)
        host (:host m)]
    (cond
      (= true (:remote? m)) :unknown
      (not (integer? pid)) :unknown
      (not (pos? (long pid))) :unknown
      ;; a different machine's pid means nothing here
      (and host (not (endpoint/loopback? host))) :unknown
      :else (boolean (session/pid-alive-at? (long pid) (long (or since 0)))))))

;; --- read -------------------------------------------------------------------

(defn entries
  "Every registered endpoint, newest first, each with liveness derived. A bad
  file (half-written by a crashed spine, hand-edited) is skipped rather than
  taking the whole directory down with it."
  []
  (->> (.listFiles (dir))
       (keep read-file)
       (map (fn [m] (assoc m :alive? (alive-of m))))
       (sort-by (fn [m] (- (long (or (:since m) 0)))))
       vec))

(defn live-entries
  "Only the ones we can positively confirm are running."
  []
  (filterv #(true? (:alive? %)) (entries)))

(defn entry [name]
  (first (filter #(= (str name) (str (:name %))) (entries))))

;; --- write ------------------------------------------------------------------

(defn register!
  "Publish this spine into the directory as `name`. Extra keys (`:role`,
  `:labels`, `:max-sessions`, …) are carried through, so a bank's fingerprints
  travel with its endpoint instead of sitting in a second file an operator has to
  keep in sync.

  Written atomically and 0600 — it carries a bearer token, like the default
  endpoint."
  [name m]
  (let [^File f (file-for name)
        p (assoc m :name (str name)
                 :pid (.pid (ProcessHandle/current))
                 :user (endpoint/user-name)
                 :since (System/currentTimeMillis)
                 :grog-version (try ((requiring-resolve 'grog.version/version))
                                    (catch Throwable _ nil)))
        tmp (io/file (.getParentFile f) (str (.getName f) ".tmp"))]
    (try
      (.mkdirs (.getParentFile f))
      ;; `name` only works on symbols/keywords — a STRING key (which any caller
      ;; may pass, and which `json/parse-string … true` round-trips as a keyword)
      ;; throws "String cannot be cast to IFn". Coerce by `str` and strip the
      ;; keyword colon instead.
      ;; MERGE THE KEY FORMS FIRST. A caller (or a hand-edited file, or a merge
      ;; of two writers) can leave the same field under both `:pid` and `"pid"`.
      ;; `json/generate-string` then emits DUPLICATE keys, and a JSON reader
      ;; takes the LAST one — so an updated `"pid"` written beside a stale `:pid`
      ;; silently loses. That is exactly how this test first failed: the entry
      ;; still reported the living pid of the writer instead of the dead one it
      ;; was rewritten with. Keyword wins when both are present, since that is
      ;; the form the code builds.
      (spit tmp (let [merged (reduce-kv
                              (fn [acc k v]
                                (let [s (str/replace (str k) #"^:" "")]
                                  (assoc acc s (if (some? (get acc s)) (get acc s) v))))
                              {}
                              p)]
                  (json/generate-string (into {} (map (fn [[k v]] [k (json-safe v)]) merged))))
            :encoding "UTF-8")
      (try (Files/setPosixFilePermissions
            (.toPath tmp)
            (java.nio.file.attribute.PosixFilePermissions/fromString "rw-------"))
           (catch Throwable _ nil))
      (Files/move (.toPath tmp) (.toPath f)
                  (into-array java.nio.file.CopyOption
                              [StandardCopyOption/REPLACE_EXISTING
                               StandardCopyOption/ATOMIC_MOVE]))
      (try (Files/setPosixFilePermissions
            (.toPath f)
            (java.nio.file.attribute.PosixFilePermissions/fromString "rw-------"))
           (catch Throwable _ nil))
      p
      (catch Throwable e
        (.println System/err (str "[grog-registry] could not register " name ": "
                                  (.getMessage e)))
        (assoc p :write-failed (str (.getMessage e)))))))

(defn unregister!
  "Remove `name`'s entry, but only if it is OURS. One spine being stopped must
  not un-register its neighbour."
  [name]
  (try
    (let [m (entry name)
          ^File f (file-for name)]
      (when (and m (= (long (or (:pid m) -1)) (.pid (ProcessHandle/current))))
        (io/delete-file f true)
        true))
    (catch Throwable _ nil)))

(defn unregister-own!
  "Remove every entry this process owns (a bank's workers, and its default)."
  []
  (let [me (.pid (ProcessHandle/current))]
    (->> (entries)
         (filter #(= (long (or (:pid %) -1)) me))
         (map (fn [m]
                (try (io/delete-file (file-for (:name m)) true) (catch Throwable _ nil))
                (:name m)))
         vec)))

(defn prune!
  "Delete entries whose spine is positively dead. `:unknown` ones are KEPT — see
  the ns docstring: cannot-check-from-here is not gone."
  []
  (->> (entries)
       (filter #(false? (:alive? %)))
       (mapv (fn [m]
               (try (io/delete-file (file-for (:name m)) true) (catch Throwable _ nil))
               (:name m)))))

(defn summary
  "One line per endpoint, for a status line or a health check."
  []
  (->> (entries)
       (map (fn [m]
              (str (or (:name m) "?")
                   " " (name (or (:alive? m) :unknown))
                   (when (:role m) (str " | " (name (:role m))))
                   (when-let [s (:socket m)] (str " | unix " s))
                   (when-let [p (:port m)] (str " | tcp " (:host m) ":" p)))))
       (str/join "\n")))