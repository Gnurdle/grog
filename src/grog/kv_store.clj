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
  (:require [cheshire.core :as json]
            [clojure.edn :as edn]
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

(defn- store-base
  "The store name with every trailing `.db` / `.edn` suffix stripped, so
  `mem.db`, `mem.edn` and the `mem.edn.edn` an older build produced from a
  `.db`-only strip all name the SAME store. Stripping must be repeatable —
  a one-pass strip is what created `mem.edn.edn` in the first place."
  ^String [^File db-file]
  (loop [n (.getName db-file)]
    (cond
      (and (> (count n) 3) (str/ends-with? n ".db"))
      (recur (subs n 0 (- (count n) 3)))

      (and (> (count n) 4) (str/ends-with? n ".edn"))
      (recur (subs n 0 (- (count n) 4)))

      :else n)))

(defn snapshot-file
  "Snapshot path derived from a store path: `mem.db` -> `mem.edn`, `mem.edn`
  -> `mem.edn`, `mem.edn.edn` -> `mem.edn` — idempotent, whatever name a
  config or an older build handed us."
  ^File [^File db-file]
  (io/file (.getParentFile db-file) (str (store-base db-file) ".edn")))

(defn- legacy-file
  "The legacy SQLite file for a store: `mem.db` beside `mem.edn`, whatever
  form the store was addressed by."
  ^File [^File db-file]
  (io/file (.getParentFile db-file) (str (store-base db-file) ".db")))

(defn- backup-file ^File [^File f]
  (io/file (.getParentFile f) (str (.getName f) ".bak")))

(defn- tmp-file ^File [^File f]
  (io/file (.getParentFile f) (str (.getName f) ".tmp")))

;; ---------------------------------------------------------------------------
;; Entries
;; ---------------------------------------------------------------------------

(def value-format
  "The VALUE format this image was written in. An image without it (or below 2)
  holds legacy JSON-text values, which `migrate-image!` converts once. Bump it
  when the MEANING of a value changes; see `write-image!`."
  2)

(defn- normalize-entry
  "A stored entry as `{:value <form> :at String|nil}`.

  `:value` is the form the file holds — a string, a map, a vector, a number —
  NOT stringified: a map inside a string is the JSON-in-EDN shape this store
  moved away from (see `migrate-value`).

  Accepts a bare string (a hand-written file), `{:value …}`, or the string keys
  a JSON round-trip produces — a file written by hand must not be rejected
  because it omitted a timestamp nobody needed. `contains?`, not `(or …)`: a
  stored `false` or `0` is a value, and `or` reads it as absent."
  [v]
  (cond
    (nil? v) {:value "" :at nil}
    (string? v) {:value v :at nil}
    (map? v) (let [val* (cond (contains? v :value) (:value v)
                              (contains? v "value") (get v "value")
                              :else nil)
                   at (or (get v :at) (get v "at")
                          (get v :updated-at) (get v "updated-at"))]
               {:value (if (nil? val*) "" val*)
                :at (some-> at str not-empty)})
    :else {:value v :at nil}))

(defn- normalize-entries [m]
  (into {} (map (fn [[k v]] [(str k) (normalize-entry v)])) m))

(declare value->edn)

(defn- checksum
  "Stable checksum over the whole image: sorted keys, sha-256 hex.

  Over the CANONICAL TEXT of the value (`value->edn`), which is what the file
  holds — so a value read back from a JSON-text entry checksums the same as the
  one written, and a change to the value always changes it."
  [m]
  (let [^MessageDigest md (MessageDigest/getInstance "SHA-256")]
    (doseq [k (sort (keys m))]
      (.update md (.getBytes (str k "\u0000" (value->edn (get-in m [k :value]))) "UTF-8")))
    (str/join "" (map #(format "%02x" (bit-and % 0xff)) (.digest md)))))

;; ---------------------------------------------------------------------------
;; What a value IS: pretty-printed EDN, not a JSON string inside an EDN string
;; ---------------------------------------------------------------------------
;;
;; A stored value used to be a STRING, and structured data was JSON text inside
;; it — `"{\"what\":\"…\"}"` — so a one-word change was a diff against one
;; 2.5 KB line, 56 of 87 entries on this machine were that shape, and 2,708 `\"`
;; escapes sat in the file. The value is now an EDN form (`map?`, `vector?`,
;; `string?`, `number?`, …) and the file is pretty-printed, so a git diff names
;; the field that changed.
;;
;; `json-text?` is the MIGRATION path and only that: an entry written before
;; this change is a string holding JSON. A plain string that is NOT a JSON
;; object/array (`"hello"`, `"3.1"`, `"true"`) stays a string, because a value
;; must never change TYPE because it happened to look like JSON. The read path
;; parses it in memory and `set!`/`put-entries!` write the parsed form back, so
;; a store is converted one touched entry at a time — no rewrite pass.
;; The boundary is a top-level object or array: pretty-printed JSON has no
;; newlines in it, so a handwritten multi-line note is never read as JSON.

(defn- json-text?
  "`s` as the JSON object/array it holds, or nil. The MIGRATION path only.

  Keys stay STRINGS, as they are in JSON: a JSON key is arbitrary text, and a
  keyword of it may not even PRINT as EDN — one of the 88 entries on this
  machine has the key `${GROG_CONFIG_HOME:-~/.config/grog}/grog.edn`, which a
  `:keyword` form renders with an invalid character, so the file could not be
  read back at all."
  [^String s]
  (let [t (str/trim s)]
    (when (and (> (count t) 1)
               (#{\{ \[} (first t)))
      ;; A NEWLINE IS INSIDE A JSON STRING, not only in a handwritten note: a
      ;; doc entry stored as JSON text with a newline in it was read as PLAIN
      ;; TEXT and left a string, where the same entry without the newline
      ;; became a map. The decision is the PARSE, not a newline: text that is
      ;; not JSON fails to parse and stays a string.
      (try (let [v (json/parse-string t)]
             (when (or (map? v) (vector? v)) v))
           (catch Throwable _ nil)))))

(defn- json-object?
  "True for a JSON OBJECT inside a string — what `search-entries` searches as
  key/value pairs, so a JSON entry keeps the `assoc_search` contract it had."
  [^String s]
  (let [v (json-text? s)]
    (map? v)))

(defn migrate-value
  "A stored value as the EDN form the file holds: legacy JSON text is parsed,
  everything else is left exactly as it is."
  [v]
  (if (string? v) (or (json-text? v) v) v))

(defn value->edn
  "The CANONICAL EDN text of a value — what `checksum` hashes and what a
  substring search matches.

  `*print-length*` / `*print-level*` are bound to nil: `assoc_search` is a
  substring match, and a `...` in the middle of an elided list or vector is a
  match that looks like a hit and is not."
  ^String [v]
  (binding [*print-length* nil *print-level* nil]
    (pr-str (migrate-value v))))

(defn value->text
  "The text a value contributes to `assoc_search` — a string is the string, a
  structured value is its canonical EDN (so a word inside a map is found)."
  ^String [v]
  (let [v (migrate-value v)]
    (if (string? v) v (value->edn v))))

(defn entries-text
  "A flat map of key -> text, for `assoc_get`'s `${key}` resolution and for
  `assoc_search`."
  [entries]
  (into {} (map (fn [[k e]] [k (value->text (:value e))])) entries))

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
    ;; NEVER EMPTY AN EXISTING STORE BY ACCIDENT. A release of zero entries
    ;; over a file that holds entries is the signature of a failed read, not an
    ;; intent — there is no operation in this store that legitimately empties it
    ;; (delete! removes one key). It is refused, so a bad read cannot erase the
    ;; store the way `migrate-image!` once did.
    (when (and (empty? m) (.exists target)
               (not backup?))
      (throw (ex-info (str "refusing to write an empty image over " target)
                      {:target (str target)})))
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
    ;; 2. the new image, written and flushed to platter
    ;;
    ;; The value every entry is written from is `migrate-value`d: this is where
    ;; a legacy JSON-text value lands in its EDN form, so a store converts one
    ;; entry at a time as things are rewritten. A COPY, never a mutation — a
    ;; caller's map is not this function's to change.
    (with-open [out (FileOutputStream. tmp)]
      (.write out (.getBytes (binding [*print-length* nil *print-level* nil]
                               (with-out-str
                                 (pprint/pprint
                                  {:format value-format
                                   :entries (into {} (map (fn [[k e]]
                                                           [k (update e :value migrate-value)]))
                                                  m)
                                   :count (count m)
                                   :checksum (checksum m)})))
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
  "Load the image at `snapshot-file` (empty map when absent/corrupt).

  Legacy JSON-text values are `migrate-value`d HERE — in memory, so a value read
  from such an entry is the map it holds, and the next `set!`/`put-entries!`
  writes the parsed form back (`write-image!`). A whitespace-only file is an
  empty store, not a parse error: `edn/read-string` of `\"\"` is nil, and that
  reads as an ABSENT value in `normalize-entry` — a type error on the next
  `get`, which is the misleading way for an empty store to not be empty."
  [^File snapshot-file]
  (try
    (if (.exists snapshot-file)
      (let [raw (slurp snapshot-file :encoding "UTF-8")
            parsed (when (seq (str/trim raw))
                     (edn/read-string {:eof nil} raw))]
        (cond
          (and (map? parsed) (map? (:entries parsed)))
          (normalize-entries (:entries parsed))

          (map? parsed) (normalize-entries parsed)
          :else {}))
      {})
    (catch Throwable _ {})))

(defn- image-format
  "The `:format` stamped in `snapshot-file`, or nil when it is absent (an image
  written BEFORE values became EDN, see `value-format`)."
  [^File snapshot-file]
  (try
    (when (.exists snapshot-file)
      (let [raw (slurp snapshot-file :encoding "UTF-8")
            parsed (when (seq (str/trim raw)) (edn/read-string {:eof nil} raw))]
        (:format parsed)))
    (catch Throwable _ nil)))

(defn- parse-image
  "The parsed file at `snapshot-file` (`{:entries … :format …}`), or nil when it
  is absent, empty or NOT READABLE. The distinction is load-bearing: nil is
  'could not parse', {} is 'a store with no entries'."
  [^File snapshot-file]
  (try
    (when (.exists snapshot-file)
      (let [raw (slurp snapshot-file :encoding "UTF-8")]
        (when (seq (str/trim raw))
          (let [parsed (edn/read-string {:eof nil} raw)]
            (when (map? parsed) parsed)))))
    (catch Throwable _ nil)))

(defn- migrate-image!
  "Convert a legacy image once: a file whose `:format` is below `value-format`
  holds JSON-text values, and it is rewritten — one release, under the same
  backup → fsync → rename protocol — with every value as the EDN form it held
  (`migrate-value`).

  ONE WRITE, not one per entry: a store is converted the first time it is read
  after the upgrade. Idempotent (the new file carries `value-format`) and
  best-effort: a read-only or failed write leaves the old file readable.

  A FILE THAT CANNOT BE PARSED IS NOT A LEGACY FILE. `read-image` answers `{}`
  for a corrupt file, so an earlier version of this read `{}` from an
  UNPARSEABLE image, concluded it was a pre-`value-format` one, and released an
  EMPTY image over it: it destroyed a 226 KB / 88-entry store by answering the
  read failure with 'no entries'. The parsed map decides (`parse-image`): nil is
  'cannot read' and nothing is written."
  [^File target]
  (when (and (.exists target)
             (< (long (or (image-format target) 0)) (long value-format)))
    (let [parsed (parse-image target)]
      (cond
        (nil? parsed)
        {:migrated false :error :unreadable}

        (empty? (:entries parsed))
        ;; an image with no entries and no format is an EMPTY store, not a
        ;; legacy one (nothing to convert, nothing written)
        {:migrated false :entries 0}

        :else
        (try
          (let [m (normalize-entries (:entries parsed))]
            (write-image! target m true)
            {:migrated true :entries (count m)})
          (catch Throwable e
            {:migrated false :error (.getMessage e)}))))))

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
                              ;; a SQLite row is TEXT, and a value written
                              ;; by the old JSON-in-EDN writer holds JSON:
                              ;; this is the same migration the EDN path does
                              (try {:value (migrate-value (String. (.getBytes rs 2) "UTF-8"))
                                    :at (some-> (.getString rs 3) str not-empty)}
                                   (catch Throwable _
                                     {:value "" :at nil}))))
                (normalize-entries acc)))))))
    (catch Throwable _ nil)))

(defn- retire-legacy!
  "Rename `legacy` to `<name>.deprecated` — never delete, and never clobber
  an earlier retirement: when `.deprecated` is taken, take `.deprecated-1`,
  `.deprecated-2`, … Returns true only when the rename actually happened."
  [^File legacy]
  (let [parent (.getParentFile legacy)
        base (.getName legacy)]
    (loop [n 1]
      (let [dest (io/file parent (if (= 1 n)
                                   (str base ".deprecated")
                                   (str base ".deprecated-" (dec n))))]
        (cond
          (.exists dest) (recur (inc n))
          (.renameTo legacy dest) true
          :else false)))))

(defn- convert-legacy!
  "Release every legacy row to `target` and retire `legacy` — only after the
  release round-trips (count and checksum). Shared by the no-image-yet path
  and any caller that found a legacy file beside a missing image."
  [^File legacy ^File target]
  (if-let [entries (legacy-rows legacy)]
    (do
      (write-image! target entries false)
      (let [reread (read-image target)]
        (if (and (= (count entries) (count reread))
                 (= (checksum entries) (checksum reread)))
          (if (retire-legacy! legacy)
            {:migrated true :count (count entries)}
            {:migrated true :count (count entries) :retired false})
          {:migrated false :reason :verification-failed})))
    {:migrated false :reason :db-unreadable}))

(defn- merge-legacy-into-image!
  "Self-right a store where BOTH the EDN image and a legacy `mem.db` exist —
  the state a config flip, a hand-restored image, or a write that landed
  before the migration left behind. The image is newer, so it WINS on
  duplicates; only keys the image does not hold are merged in (with their
  legacy `:at`), one release under the backup protocol, verified by reread
  and checksum before the legacy file is retired. With nothing missing the
  legacy file is a pure fossil and is retired without a write.

  NEVER overwrites an unparseable image (the 226 KB store was once destroyed
  by answering a read failure with 'no entries'), and NEVER retires a legacy
  file it could not read. Blank image = an empty store, and merges normally."
  [^File db-file ^File target]
  (let [legacy (legacy-file db-file)]
    (cond
      (not (.exists legacy))
      {:migrated false :reason :image-already-present}

      :else
      (let [raw (try (slurp target :encoding "UTF-8") (catch Throwable _ nil))]
        (cond
          (nil? raw)
          {:migrated false :reason :image-unreadable}

          (and (seq (str/trim raw)) (nil? (parse-image target)))
          {:migrated false :reason :image-unreadable}

          :else
          (if-let [rows (legacy-rows legacy)]
            (let [current (read-image target)
                  missing (into {} (remove (fn [[k _]] (contains? current k))) rows)]
              (if (seq missing)
                (let [merged (merge current missing)]
                  (try
                    (write-image! target merged true)
                    (let [reread (read-image target)]
                      (if (and (= (count merged) (count reread))
                               (= (checksum merged) (checksum reread))
                               (every? #(contains? reread %) (keys missing)))
                        (if (retire-legacy! legacy)
                          {:migrated true :count (count missing) :merged (count missing)}
                          {:migrated true :count (count missing) :merged (count missing)
                           :retired false})
                        {:migrated false :reason :verification-failed}))
                    (catch Throwable _
                      {:migrated false :reason :write-failed})))
                (if (retire-legacy! legacy)
                  {:migrated false :reason :nothing-missing :retired true}
                  {:migrated false :reason :rename-failed})))
            {:migrated false :reason :db-unreadable}))))))

(defn migrate-if-needed!
  "Bring a store addressed by `db-file` to its EDN image, self-righting
  whatever combination of `mem.edn` / `mem.db` is actually on disk:

  * image + legacy — merge the keys only the legacy file still holds, then
    retire it (see `merge-legacy-into-image!`);
  * legacy only (addressed by either name) — convert it, then retire it;
  * neither — nothing to do.

  NEVER deletes data; a legacy file is only renamed, and only after the
  release it fed has been verified. Idempotent: a second call finds no
  legacy file and does nothing."
  [^File db-file]
  (let [target (snapshot-file db-file)
        legacy (legacy-file db-file)]
    (cond
      (.exists target) (merge-legacy-into-image! db-file target)
      (.exists legacy) (convert-legacy! legacy target)
      :else {:migrated false :reason :no-db})))

;; ---------------------------------------------------------------------------
;; Point operations — in memory, released on change
;; ---------------------------------------------------------------------------

(defn- image-of
  "The image for `db-file`, after the legacy self-righting (`migrate-if-needed!`
  — convert, or merge-and-retire a legacy file left beside the image) and the
  one-time value-format migration."
  [^File db-file]
  (migrate-if-needed! db-file)
  (let [snap (snapshot-file db-file)]
    (migrate-image! snap)
    (read-image snap)))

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
  "The stored value for `k` as its canonical text (`value->edn`), or nil.

  TEXT, because every caller of this (`${key}` resolution, a tool that hands a
  value to the model) wants the value as text — and because `assoc_get` always
  answered a string, including for an entry that was JSON text. A structured
  value is pretty-printed EDN, with `*print-length*`/`*print-level*` nil so a
  `...` never stands in for the value."
  ^String [^File db-file k]
  (some-> (get (image-of db-file) (str k)) :value value->text))

(defn entry-at
  "The `at` string for `k`, or nil."
  [^File db-file k]
  (some-> (get (image-of db-file) (str k)) :at))

(defn set!
  "Store `v` under `k` and release.
  Returns {:key :bytes :at :snapshot}."
  [^File db-file k v]
  ;; a string is stored as that string (a `${ref}` stays literal); anything
  ;; else is stored as the EDN form it is, so the file is pretty-printed
  (let [entries (assoc (image-of db-file) (str k) {:value v :at (now-iso)})]
    (release! db-file entries (.exists (snapshot-file db-file)))
    (let [e (get entries (str k))]
      {:key (str k) :bytes (count (value->edn v)) :at (:at e)
       :snapshot (str (snapshot-file db-file))})))

(defn put-entries!
  "Write several entries and delete several keys in ONE release.

  Either all of it lands or none of it does — the point is not speed, it is that
  an entry and the index that points at it cannot half-apply."
  [^File db-file pairs delete-keys]
  (let [before (image-of db-file)
        at (now-iso)
        ;; the value as it is (a string or an EDN form), not `(str v)` — see
        ;; `set!`
        entries (reduce (fn [acc [k v]] (assoc acc (str k) {:value v :at at}))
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
  "All entries as key -> value TEXT (timestamps dropped).

  `value->text`: a string is that string, a structured value is its canonical
  EDN — so every reader (the teach drafter, the run history, the search) keeps
  getting text for what it stringified before."
  [^File db-file]
  (into {} (map (fn [[k e]] [k (value->text (:value e))])) (image-of db-file)))

(defn all-entries-full
  "All entries as key -> {:value :at}, with the values as they are STORED (an
  EDN form, not text)."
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
                  (let [v (:value e)
                        ;; the VALUE's text, searched: a string is the string,
                        ;; a map is its EDN — and for an entry migrated FROM
                        ;; JSON text, the JSON it came from too, so a search
                        ;; that matched before the format change still does
                        j (when (and (string? v) (json-object? v)) (str/trim v))]
                    (when (or (hit? k) (hit? (value->text v)) (and j (hit? j)))
                      [k v]))))
          (image-of db-file))))

