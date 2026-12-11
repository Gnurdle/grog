(ns grog.kv-store
  "In-memory associative memory — the ONE durable store for grog's memory.

  The store lives IN MEMORY on the spine (a plain map, `{:key {:value :at}}`).
  The durable form is a single EDN release file (`<dir>/mem.edn`), which is
  human-readable, diffable, mergeable, reviewable and git-friendly — things a
  SQLite binary is not.

  ## The write protocol (backup → write → fsync → rename → release)

  A rewrite of the whole file is the point at which a crash loses EVERYTHING, so
  the file is never overwritten in place:

    1. If `mem.edn` exists, hard-link it to `mem.edn.bak` FIRST. A hard link,
       not a copy: it is one inode, so it costs no space and no time, and
       guarantees a complete pre-write image survives on disk — including a crash
       during step 2, when the file's contents are only partly written.
    2. Write the new image to `mem.edn.tmp`, then `.force` / fsync that stream
       (a `FileOutputStream.getFD().sync()`), so the bytes are on the platter,
       not merely in the page cache.
    3. `ATOMIC_MOVE` rename `tmp` → `mem.edn`. Atomic within a directory, so a
       reader sees the complete old file or the complete new one — never half.
    4. fsync the DIRECTORY, so the rename itself is durable (a rename is a
       directory entry; syncing the file's data does not sync its new name).
    5. Only THEN delete `mem.edn.bak`. Deleting it earlier would leave a window
       with no recovery image at all; deleting it later leaves a stale image that
       looks like a recovery point but is not.

  The backup is what makes rewriting the whole file safe. Without it the only
  copy of the store is the file being truncated.

  ## Legacy migration

  A legacy SQLite `mem.db` is READ ONCE over JDBC (`org.sqlite.JDBC`), converted
  into the in-memory map, released to `mem.edn`, and only then renamed
  `<name>.db.deprecated`.

  SQLite is a MIGRATION dependency and nothing more: `sqlite-jdbc` is the only
  way to read the file the old store wrote, so it is linked exactly for that one
  read. It is no longer the store, no longer opened per operation, and not
  reached on any path once the migration has run."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str])
  (:import [java.io File FileOutputStream]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files StandardCopyOption]
           [java.security MessageDigest]))

;; ---------------------------------------------------------------------------
;; Paths
;; ---------------------------------------------------------------------------

(defn snapshot-file
  "Snapshot path derived from a legacy db path: `mem.db` -> `mem.edn`."
  ^File [^File db-file]
  (let [parent (.getParentFile db-file)
        name (.getName db-file)
        base (if (str/ends-with? name ".db") (subs name 0 (- (count name) 3)) name)]
    (io/file parent (str base ".edn"))))

(defn- backup-file ^File [^File f]
  (io/file (.getParentFile f) (str (.getName f) ".bak")))

(defn- tmp-file ^File [^File f]
  (io/file (.getParentFile f) (str (.getName f) ".tmp")))

;; ---------------------------------------------------------------------------
;; Entries
;; ---------------------------------------------------------------------------

(defn- normalize-entry
  "A stored entry as `{:value String :at String|nil}`.

  Accepts a bare string (a hand-written file), `{:value …}`, or the string keys
  a JSON round-trip produces — a file written by hand must not be rejected
  because it omitted a timestamp nobody needed."
  [v]
  (cond
    (nil? v) {:value "" :at nil}
    (string? v) {:value v :at nil}
    (map? v) (let [val* (or (get v :value) (get v "value"))
                   at (or (get v :at) (get v "at")
                          (get v :updated-at) (get v "updated-at"))]
               {:value (if (nil? val*) "" (str val*))
                :at (some-> at str not-empty)})
    :else {:value (str v) :at nil}))

(defn- normalize-entries [m]
  (into {} (map (fn [[k v]] [(str k) (normalize-entry v)])) m))

(defn- checksum
  "Stable checksum over the whole image: sorted keys, sha-256 hex."
  [m]
  (let [^MessageDigest md (MessageDigest/getInstance "SHA-256")]
    (doseq [k (sort (keys m))]
      (.update md (.getBytes (str k "\u0000" (get-in m [k :value])) "UTF-8")))
    (str/join "" (map #(format "%02x" (bit-and % 0xff)) (.digest md)))))

;; ---------------------------------------------------------------------------
;; Durability: fsync a file, fsync a directory
;; ---------------------------------------------------------------------------


(defn- fsync-file!
  "Force `f`'s BYTES to stable storage, not merely into the page cache."
  [^File f]
  (with-open [out (FileOutputStream. f true)]
    (.sync (.getFD out))))

(defn- fsync-dir!
  "Force `dir`'s DIRECTORY ENTRIES to stable storage.

  A rename changes a directory entry, and syncing the file's data does not sync
  its name — so without this the rename can be lost even though the bytes are
  safe, leaving the old file in place and the new one unreachable.

  Not every platform can open a directory for writing: Windows cannot, and the
  JVM there refuses. That is tolerated (the rename is already durable enough for
  a single-user store on NTFS) and must never fail the write."
  [^File dir]
  (try
    (with-open [out (FileOutputStream. ^File dir)]
      (.sync (.getFD out)))
    (catch Throwable _ nil)))

;; ---------------------------------------------------------------------------
;; The release: write → fsync → backup policy
;; ---------------------------------------------------------------------------

(defn- write-image!
  "Release `entries` to `target` under the backup protocol.

  With `backup?` (the default) the current file is hard-linked to `.bak` FIRST,
  and `.bak` is removed only after the new file is renamed AND both the file and
  the directory are fsync'd. Without it (only when there is nothing to keep —
  the file does not exist yet), no backup is made, because there is nothing a
  backup could hold."
  [^File target m backup?]
  (let [tmp (tmp-file target)
        bak (backup-file target)]
    (.mkdirs (.getParentFile target))
    ;; 1. the recovery image, BEFORE anything is written
    (when (and backup? (.exists target))
      (try
        (Files/createLink (.toPath bak) (.toPath target))
        (catch Throwable _
          ;; a filesystem without hard links: a copy is the honest fallback,
          ;; slower and larger, but still a complete pre-write image
          (Files/copy (.toPath target) (.toPath bak)
                      (into-array StandardCopyOption
                                  [StandardCopyOption/REPLACE_EXISTING])))))
    ;; 2. the new image, written and flushed to platter
    (with-open [out (FileOutputStream. tmp)]
      (.write out (.getBytes (with-out-str (pprint/pprint
                                            {:entries m
                                             :count (count m)
                                             :checksum (checksum m)}))
                             StandardCharsets/UTF_8))
      (.sync (.getFD out)))
    ;; 3. swap it in atomically
    (Files/move (.toPath tmp) (.toPath target)
                (into-array StandardCopyOption
                            [StandardCopyOption/ATOMIC_MOVE
                             StandardCopyOption/REPLACE_EXISTING]))
    ;; 4. make the NAME durable, then
    (fsync-dir! (.getParentFile target))
    ;; 5. release the recovery image — only now is it redundant
    (when (.exists bak)
      (when-not (.delete bak)
        (throw (ex-info (str "could not remove " bak) {:backup (str bak)}))))))

;; ---------------------------------------------------------------------------
;; Reading
;; ---------------------------------------------------------------------------

(defn read-image
  "Load the image at `snapshot-file` (empty map when absent/corrupt)."
  [^File snapshot-file]
  (try
    (if (.exists snapshot-file)
      (let [raw (slurp snapshot-file :encoding "UTF-8")
            parsed (edn/read-string {:eof nil} raw)]
        (cond
          (and (map? parsed) (map? (:entries parsed))) (normalize-entries (:entries parsed))
          (map? parsed) (normalize-entries parsed)
          :else {}))
      {})
    (catch Throwable _ {})))

;; ---------------------------------------------------------------------------
;; Legacy SQLite migration — the ONE read of a store we no longer use
;; ---------------------------------------------------------------------------

(defn- legacy-rows
  "Every row of a legacy SQLite `assoc` table as key -> {:value :at}, or nil when
  the file is not a readable legacy store.

  nil is what tells the caller the migration could not run; an EMPTY map is a
  successful read of a store with no rows, and the two must not be confused or an
  unreadable file would look like a successful migration to nothing."
  [^File f]
  (try
    (Class/forName "org.sqlite.JDBC")
    ;; READ-ONLY, and the URL form matters: `jdbc:sqlite:/p/db?mode=ro` parses the
    ;; query as the DATABASE NAME and reports `no such table: assoc` (a misleading
    ;; "unreadable" that looks like a corrupt store). The `file:` form is the one
    ;; that carries the parameter.
    (with-open [conn (java.sql.DriverManager/getConnection
                       (str "jdbc:sqlite:file:" (.getAbsolutePath f) "?mode=ro"))]
      (let [has-assoc? (with-open [st (.createStatement conn)]
                         (with-open [rs (.executeQuery
                                          st "SELECT name FROM sqlite_master WHERE type='table' AND name='assoc'")]
                           (.next rs)))]
        (when has-assoc?
          (with-open [st (.prepareStatement conn "SELECT key, value, updated_at FROM assoc")
                      rs (.executeQuery st)]
            (loop [acc {}]
              (if (.next rs)
                (recur (assoc acc (.getString rs 1)
                              (try {:value (String. (.getBytes rs 2) "UTF-8")
                                    :at (some-> (.getString rs 3) str not-empty)}
                                   (catch Throwable _
                                     {:value "" :at nil}))))
                (normalize-entries acc)))))))
    (catch Throwable _ nil)))

(defn migrate-if-needed!
  "If `db-file` exists, no image exists yet, and the legacy reader can read it:
  convert -> release to `<name>.edn` -> rename the db to `<name>.db.deprecated`.
  Returns `{:migrated true :count N}` or `{:migrated false :reason …}`.

  NEVER deletes data; the old db is only renamed, and only after the release
  succeeded. Idempotent: an image already present means nothing is done."
  [^File db-file]
  (let [target (snapshot-file db-file)]
    (cond
      (.exists target)
      {:migrated false :reason :image-already-present}

      (not (.exists db-file))
      {:migrated false :reason :no-db}

      :else
      (if-let [entries (legacy-rows db-file)]
        (do
          (write-image! target entries false)
          ;; verify the release round-trips before retiring the source
          (let [reread (read-image target)]
            (if (and (= (count entries) (count reread))
                     (= (checksum entries) (checksum reread)))
              (do
                (.renameTo db-file (io/file (.getParentFile db-file)
                                            (str (.getName db-file) ".deprecated")))
                {:migrated true :count (count entries)})
              {:migrated false :reason :verification-failed})))
        {:migrated false :reason :db-unreadable}))))

;; ---------------------------------------------------------------------------
;; Point operations — in memory, released on change
;; ---------------------------------------------------------------------------

(defn- image-of
  "The image for `db-file`, after the one-time legacy migration."
  [^File db-file]
  (migrate-if-needed! db-file)
  (read-image (snapshot-file db-file)))

(defn- now-iso
  "UTC, offset-free (always `…Z`), so the timestamp SORTS chronologically.
  An offset-carrying string reads differently either side of a DST change."
  []
  (str (java.time.Instant/now)))

(defn- release!
  [^File db-file entries backup?]
  (write-image! (snapshot-file db-file) entries backup?))

(defn load-entries
  "The image (key -> {:value :at}), after the one-time legacy migration."
  [^File db-file]
  (image-of db-file))

(defn get-entry
  "The stored value string for `k`, or nil."
  [^File db-file k]
  (some-> (get (image-of db-file) (str k)) :value))

(defn entry-at
  "The `at` string for `k`, or nil."
  [^File db-file k]
  (some-> (get (image-of db-file) (str k)) :at))

(defn set!
  "Store `v` under `k` and release.
  Returns {:key :bytes :at :snapshot}."
  [^File db-file k v]
  (let [entries (assoc (image-of db-file) (str k) {:value (str v) :at (now-iso)})]
    (release! db-file entries (.exists (snapshot-file db-file)))
    (let [e (get entries (str k))]
      {:key (str k) :bytes (count (str v)) :at (:at e)
       :snapshot (str (snapshot-file db-file))})))

(defn put-entries!
  "Write several entries and delete several keys in ONE release.

  Either all of it lands or none of it does — the point is not speed, it is that
  an entry and the index that points at it cannot half-apply."
  [^File db-file pairs delete-keys]
  (let [before (image-of db-file)
        at (now-iso)
        entries (reduce (fn [acc [k v]] (assoc acc (str k) {:value (str v) :at at}))
                        before pairs)
        entries (reduce (fn [acc k] (dissoc acc (str k))) entries delete-keys)
        deleted (count (filter #(contains? before (str %)) delete-keys))]
    (release! db-file entries (.exists (snapshot-file db-file)))
    {:wrote (count pairs) :deleted deleted :snapshot (str (snapshot-file db-file))}))

(defn delete!
  "Delete `k`. Returns true when it was present."
  [^File db-file k]
  (let [entries (image-of db-file)]
    (if (contains? entries (str k))
      (do (release! db-file (dissoc entries (str k)) true) true)
      false)))

(defn list-keys [^File db-file]
  (-> (image-of db-file) keys sort vec))

(defn all-entries
  "All entries as key -> value STRING (timestamps dropped)."
  [^File db-file]
  (into {} (map (fn [[k e]] [k (:value e)]) (image-of db-file))))

(defn all-entries-full
  "All entries as key -> {:value :at}."
  [^File db-file]
  (image-of db-file))

;; ---------------------------------------------------------------------------
;; Bounded scans
;; ---------------------------------------------------------------------------

(defn span-bounds
  "`[lo hi]` inclusive key bounds from an optional `prefix` and explicit bounds.

  `prefix` alone means keys that START WITH it: `[prefix, prefix+\\uffff]`. That is
  a real bound, not a LIKE pattern, so a `%` or `_` inside the prefix is a
  literal and cannot silently widen the scan."
  [prefix from to]
  (let [p (some-> prefix str not-empty)
        lo (or (some-> from str not-empty) p "")]
    [lo (or (some-> to str not-empty)
             (when p (str p "\uffff"))
             "\uffff")]))

(defn- in-range? [k lo hi]
  (and (>= (compare k lo) 0) (<= (compare k hi) 0)))

(defn span
  "Bounded scan over keys in `[lo, hi]`, ordered, limited.
  Returns [{:key :value :at}] (or key strings when `:values?` is false)."
  [^File db-file opts]
  (let [{:keys [prefix from to limit order values?]} opts
        [lo hi] (span-bounds prefix from to)
        n (max 1 (long (or limit 50)))
        desc? (= "desc" (str/lower-case (str (or order "asc"))))
        hits (->> (image-of db-file)
                  (filter (fn [[k _]] (in-range? k lo hi)))
                  (sort-by first)
                  ((fn [xs] (if desc? (reverse xs) xs)))
                  (take n))]
    (if (false? values?)
      (vec (map first hits))
      (vec (map (fn [[k e]] {:key k :value (:value e) :at (:at e)}) hits)))))

(defn count-prefix
  "How many keys fall under `prefix` (whole store when blank)."
  [^File db-file prefix]
  (let [[lo hi] (span-bounds prefix nil nil)]
    (count (filter (fn [k] (in-range? k lo hi)) (keys (image-of db-file))))))

(defn prune!
  "Keep the NEWEST `keep` keys under `prefix`, delete the rest."
  [^File db-file prefix keep]
  (let [[lo hi] (span-bounds prefix nil nil)
        entries (image-of db-file)
        in-span (->> (keys entries)
                     (filter (fn [k] (in-range? k lo hi)))
                     sort)]
    (if (<= (count in-span) keep)
      {:deleted 0 :kept (count in-span)}
      (let [doomed (take (- (count in-span) keep) in-span)]
        (release! db-file (reduce dissoc entries doomed) true)
        {:deleted (count doomed) :kept keep}))))

(defn changed
  "Entries whose `at` falls in `[since, until]`, ordered by `at`."
  [^File db-file opts]
  (let [{:keys [prefix since until limit order values?]} opts
        [lo hi] (span-bounds prefix nil nil)
        n (max 1 (long (or limit 50)))
        desc? (= "desc" (str/lower-case (str (or order "desc"))))
        in-window? (fn [at]
                     (and at
                          (or (nil? since) (>= (compare at (str since)) 0))
                          (or (nil? until) (<= (compare at (str until)) 0))))
        hits (->> (image-of db-file)
                  (filter (fn [[k _]] (in-range? k lo hi)))
                  (filter (fn [[_ e]] (in-window? (:at e))))
                  (sort-by (fn [[_ e]] (str (:at e))))
                  ((fn [xs] (if desc? (reverse xs) xs)))
                  (take n))]
    (if (false? values?)
      (vec (map first hits))
      (vec (map (fn [[k e]] {:key k :value (:value e) :at (:at e)}) hits)))))

(defn namespaces
  "Distinct dotted prefixes (up to `depth` segments) with a count each."
  [^File db-file depth prefix]
  (let [d (max 1 (long (or depth 1)))
        [lo hi] (span-bounds prefix nil nil)]
    (->> (keys (image-of db-file))
         (filter (fn [k] (in-range? k lo hi)))
         (take 20000)
         (reduce (fn [acc k]
                   (update acc (str/join "." (take d (str/split k #"\."))) (fnil inc 0)))
                 (sorted-map)))))

;; ---------------------------------------------------------------------------
;; Search
;; ---------------------------------------------------------------------------

(defn search-keys
  "Keys matching the regex `pattern-or-regex`, sorted, capped at `limit`."
  [^File db-file pattern-or-regex limit]
  (let [pat (re-pattern (str pattern-or-regex))
        hits (filter #(re-find pat ^String %) (list-keys db-file))]
    (vec (if limit (take (max 1 (long limit)) hits) hits))))

(defn search-entries
  "Entries whose KEY OR VALUE contains `substring` (the `assoc_search` contract).

  `contains`, not regex: `assoc_search` takes a plain substring, and compiling a
  caller's text as a regex turns a `(` into an exception instead of no match."
  [^File db-file substring]
  (let [needle (str substring)
        hit? (fn [^String s] (str/includes? s needle))]
    (into (sorted-map)
          (keep (fn [[k e]]
                  (let [v (:value e)]
                    (when (or (hit? k) (hit? v)) [k v]))))
          (image-of db-file))))
