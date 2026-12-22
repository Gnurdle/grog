(ns grog.assoc-memory
  "LLM tools implementing **associative memory** backed by a text snapshot file.

  Think of it as a persistent key -> blob map the model can write to and read back across turns/sessions.
  The durable store is a single EDN text file (`mem.edn` beside the legacy `mem.db`) — human-readable,
  diffable, mergeable, reviewable and git-friendly. A value is an EDN form: a string is stored as a
  string, a map/vector/number as itself, pretty-printed, so a diff names the field that changed. A
  value written as JSON text by the old writer is read as the map it held and rewritten as EDN on the
  next write. The legacy SQLite file is a disposable artifact: it is exported to the text snapshot
  and renamed `.deprecated` on first use.

  The store lives at `<repo>/grog-assoc-memory/assoc.edn` by default, but every tool accepts an
  optional `:db_path` (any relative path, absolute or repo-root-relative) to select a different
  store, so an ad-hoc store can be created anywhere.

  Exposed tools:
    - assoc_store   store a blob value for a key (create/overwrite)
    - assoc_get     retrieve the blob stored under a key
    - assoc_keys    enumerate all keys
    - assoc_search  search keys by regular expression"
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [grog.config :as cfg]
            [grog.kv-store :as kv]
            [grog.projects :as projects])
  (:import [java.util.regex Pattern]))

(def ^:private default-store-name "assoc")
(def ^:private default-db-rel (str default-store-name ".db"))

(defn- parse-args [arguments]
  (cond (map? arguments) arguments
        (string? arguments) (try (json/parse-string arguments true)
                                 (catch Exception _ {}))
        :else {}))

(defn- pick [m & ks]
  (reduce (fn [_ k]
            (when-let [v (or (get m k) (get m (name k)))]
              (reduced v)))
          nil ks))

(defn- safe-store-name?
  "A store name must be a single safe filename segment (letters/digits/._-), so that
  `<name>.db` stays a flat file in the store root — e.g. `notes` -> `notes.db`."
  [s]
  (and (seq s)
       (re-matches #"[A-Za-z0-9._-]+" s)
       (not (str/starts-with? s "."))
       (not (str/ends-with? s "."))
       (not (str/includes? s ".."))))

(defn- store-db-rel
  "Resolve a store spec to a relative `<name>.db` path.
  Precedence: `:name` (simple store name -> `<name>.db`, multiple stores supported),
  then `:db_path` (explicit path), then the default store `assoc.db`."
  ^String [m]
  (if-let [n (pick m :name :store :Namespace)]
    (do (when-not (safe-store-name? n)
          (throw (ex-info (str "invalid store name \"" n "\" — use only letters, digits, '_', '-', '.'; a store maps to <name>.db")
                          {:name n})))
        (str n ".db"))
    (or (pick m :db_path :dbPath :db)
        default-db-rel)))

(defn- global-store-name?
  "True when the store spec explicitly selects the reserved cross-project store
  (any recognition of `global` as :name/:store/:Namespace)."
  [m]
  (let [n (pick m :name :store :Namespace)]
    (and (some? n)
         (re-matches #"(?i)\s*global\s*" (str (name n))))))

(defn- db-file
  "Absolute `File` for the store addressed by this call.

  Store resolution:
    * `:name \"global\"` (or `:store`/`:Namespace`) → the reserved cross-project
      store at `<config-home>/global-mem.db`, regardless of active project.
    * any other `:name` → `<state>/<name>.db` when a project is active, else the
      repo root `<name>.db`.
    * an explicit `:db_path` → that path (absolute or repo-root-relative).
    * no explicit address and a project active → the project's `state/mem.db`
      (the default per-project store).
    * otherwise → `<repo-root>/assoc.db`."
  ^java.io.File [m]
  (cond
    (global-store-name? m)
    (.getCanonicalFile (io/file (cfg/config-home-dir) "global-mem.db"))

    :else
    (let [explicit? (boolean (pick m :name :store :Namespace :db_path :dbPath :db))
          rel (store-db-rel m)
          project-db (projects/active-memory-db-path)]
      (if project-db
        (if explicit?
          (let [^java.io.File f (io/file project-db)]
            ;; explicit named stores live alongside the project memory db
            (.getCanonicalFile (io/file (.getParentFile f) (.getName (io/file rel)))))
          (io/file project-db))
        (let [f (io/file rel)]
          (if (.isAbsolute f)
            f
            (.getCanonicalFile (io/file (cfg/repo-root) rel))))))))

(defn- required-key [m]
  (let [k (pick m :key :Key)]
    (when-not k
      (throw (ex-info "key is required" {})))
    (str k)))

(defn- required-regex [m]
  (let [rx (pick m :regex :pattern)]
    (when-not rx
      (throw (ex-info "regex is required" {})))
    (str rx)))

(defn- opt-limit [m]
  (let [x (pick m :limit :Limit)]
    (cond (number? x) (max 1 (long x))
          :else nil)))

;; ---------------------------------------------------------------------------
;; Tool specs
;; ---------------------------------------------------------------------------

(defn tool-specs
  "LLM function tools for associative memory (SQLite).
  A store is addressed by a simple `:name` -> the file `<name>.db`. The default
  store is per-project (`state/mem.db` when a project is active); the reserved
  name `global` selects the cross-project store at `<config-home>/global-mem.db`
  regardless of project. Other named stores (`notes`, `facts`, ...) live beside
  the project memory db when a project is active."
  []
  [{:type "function"
    :function
    {:name "assoc_store"
     :description (str "Store a blob value under a `key` in an associative-memory store (a SQLite file "
                       "<name>.db, default " default-db-rel "). Creates or overwrites the key. "
                       "`value` is any text or JSON string; stored as bytes and returned unchanged by assoc_get. "
                       "Pick a store with :name — default is the per-project store; use :name \"global\" for the cross-project store — or an explicit :db_path.")
     :parameters {:type "object"
                  :required ["key" "value"]
                  :properties {:name {:type "string"
                                      :description "Store name -> <name>.db (default appears when unset = per-project mem.db; reserved name \"global\" = cross-project store)."}
                               :key {:type "string"
                                     :description "Key to store the value under (create or overwrite)."}
                               :value {:type "string"
                                       :description "Blob value to store (plain text or JSON string)."}
                               :db_path {:type "string"
                                         :description "Optional explicit SQLite path instead of :name."}}}}}
   {:type "function"
    :function
    {:name "assoc_get"
     :description (str "Retrieve the blob stored under a `key` from an associative-memory store (a SQLite file "
                       "<name>.db, default " default-db-rel "). Returns JSON with :found true and :value, "
                       "or :found false if absent. Pick a store with :name or :db_path.")
     :parameters {:type "object"
                  :required ["key"]
                  :properties {:name {:type "string"
                                      :description "Store name -> <name>.db (default per-project mem.db when unset; reserved \"global\" = cross-project store)."}
                               :key {:type "string"}
                               :db_path {:type "string"
                                         :description "Optional explicit SQLite path instead of :name."}}}}}
   {:type "function"
    :function
    {:name "assoc_keys"
     :description (str "Enumerate all keys in an associative-memory store (a SQLite file <name>.db, "
                       "default " default-db-rel "), sorted alphabetically. Optional positive :limit caps the count. "
                       "When a project is active with no :name, the default store is per-project (`state/mem.db`); the reserved name `global` selects the cross-project store at <config-home>/global-mem.db. Other names live beside the project memory db.")
     :parameters {:type "object"
                  :properties {:name {:type "string"
                                      :description "Store name -> <name>.db (default per-project mem.db when unset; reserved \"global\" = cross-project store)."}
                               :limit {:type "integer"
                                       :description "Optional max number of keys to return."}
                               :db_path {:type "string"
                                         :description "Optional explicit SQLite path instead of :name."}}}}}
   {:type "function"
    :function
    {:name "assoc_search"
     :description (str "Search the keys of an associative-memory store (a SQLite file <name>.db, "
                       "default " default-db-rel ") by a Java regular expression `regex`; returns all matching keys, "
                       "sorted alphabetically. Optional positive :limit caps the count. When a project is active with no :name, the default store is per-project (`state/mem.db`); the reserved name `global` selects the cross-project store at <config-home>/global-mem.db. Other names live beside the project memory db.")
     :parameters {:type "object"
                  :required ["regex"]
                  :properties {:name {:type "string"
                                      :description "Store name -> <name>.db (default per-project mem.db when unset; reserved \"global\" = cross-project store)."}
                               :regex {:type "string"
                                       :description "Java regular expression to match against key names."}
                               :limit {:type "integer"
                                       :description "Optional max number of keys to return."}
                               :db_path {:type "string"
                                         :description "Optional explicit SQLite path instead of :name."}}}}}])

(defn tool-log-summary
  "Safe read-only summary of a call's args for the magenta `grog: tool …` invocation log."
  [tool-name arguments]
  (let [m (parse-args arguments)]
    (case tool-name
      "assoc_store" (select-keys m [:name :key :db_path :dbPath :db])
      "assoc_get" (select-keys m [:name :key :db_path :dbPath :db])
      "assoc_keys" (select-keys m [:name :limit :db_path :dbPath :db])
      "assoc_search" (select-keys m [:name :regex :limit :db_path :dbPath :db])
      (select-keys m [:name :key :regex :limit :db_path]))))

;; ---------------------------------------------------------------------------
;; Tool implementations
;; ---------------------------------------------------------------------------

(defn- coerce-value
  "The value to store for a parsed argument: strings stay strings, a Java map /
  list / set (what the JSON reader produces) becomes the Clojure collection, a
  scalar stays itself, anything else is text."
  [v]
  (letfn [(j->c [x]
            (cond
              (instance? java.util.Map x)
              (into {} (map (fn [[k v]] [(j->c k) (j->c v)])) x)
              (instance? java.util.List x) (mapv j->c x)
              (instance? java.util.Set x) (set (map j->c x))
              :else x))]
    (cond
      (nil? v) ""
      (string? v) v
      (instance? java.util.Map v) (j->c v)
      (instance? java.util.Collection v) (j->c v)
      (or (number? v) (boolean? v) (keyword? v)) v
      :else (str v))))

(defn run-assoc-store!
  [arguments]
  (try
    (let [m (parse-args arguments)
          k (required-key m)
          raw (or (pick m :value :Value) "")
          ;; a string is stored as that string; anything else as the EDN form
          ;; it is (a JSON object arrives as a java.util.Map, which the store
          ;; would print as the JVM's `{a=b}` text). Not `(json/generate-string)`
          ;; inside an EDN string: that was the JSON-in-EDN shape the store
          ;; moved away from, and it was not JSON any more when `raw` had
          ;; already been parsed.
          v (if (string? raw) raw (coerce-value raw))
          bytes (.getBytes (kv/value->edn v) "UTF-8")
          db (db-file m)]
      (kv/set! db k v)
      (json/generate-string {:ok true :key k :bytes (count bytes) :db (str (kv/snapshot-file db))}))
    (catch Exception e
      (json/generate-string {:error (.getMessage e)}))))

(defn run-assoc-get!
  [arguments]
  (try
    (let [m (parse-args arguments)
          k (required-key m)
          db (db-file m)]
      (let [v (kv/get-entry db k)]
        (if v
          (json/generate-string {:found true :key k :bytes (count v) :value v})
          (json/generate-string {:found false :key k :db (str (kv/snapshot-file db))}))))
    (catch Exception e
      (json/generate-string {:error (.getMessage e)}))))

(defn run-assoc-keys!
  [arguments]
  (try
    (let [m (parse-args arguments)
          lim (opt-limit m)
          db (db-file m)]
      (let [all (kv/list-keys db)
            out (vec (if lim (take lim all) all))]
        (json/generate-string {:db (str (kv/snapshot-file db))
                              :total (count all)
                              :limit lim
                              :count (count out)
                              :keys out})))
    (catch Exception e
      (json/generate-string {:error (.getMessage e)}))))

(defn run-assoc-search!
  [arguments]
  (try
    (let [m (parse-args arguments)
          rx (required-regex m)
          pat (Pattern/compile rx)
          lim (opt-limit m)
          db (db-file m)]
      (let [all (kv/list-keys db)
            matches (vec (filter #(re-find pat ^String %) all))
            out (vec (if lim (take lim matches) matches))]
        (json/generate-string {:db (str (kv/snapshot-file db))
                             :regex rx
                             :total_matches (count matches)
                             :limit lim
                             :count (count out)
                             :keys out})))
    (catch Exception e
      (json/generate-string {:error (.getMessage e)}))))
