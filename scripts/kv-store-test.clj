#!/usr/bin/env clojure
;; THE STORE'S VALUE FORMAT: pretty-printed EDN, not JSON inside an EDN string.
;;
;;   clojure -M scripts/kv-store-test.clj
;;
;; A value used to be a STRING, and structured data was JSON text inside it. On
;; the real store 56 of 87 entries were that shape, a one-word change was a diff
;; against one 2.5 KB line, and 2,708 `\"` escapes sat in the file. The value is
;; an EDN form now, and the file is pretty-printed.
;;
;; The MIGRATION is the half that can go silently wrong, so it is what is pinned
;; most: an entry written as JSON text BEFORE this change must read as the map it
;; held, be rewritten as EDN on the next write, and search the same way it did —
;; while a plain string that merely LOOKS like JSON (`3.1`, `true`) must stay a
;; string, because a value must never change TYPE.
;;
;; Temp dir; no model, no network.

(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.kv-store :as kv])

(def failures (atom 0))

(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  "  " (pr-str actual) (if ok? "" (str "  (expected " (pr-str expected) ")"))))
    (when-not ok? (swap! failures inc))))

(defn- check-true! [label actual] (check! label true (boolean actual)))

(def dir (io/file (System/getProperty "java.io.tmpdir")
                  (str "kv-store-test-" (System/nanoTime))))
(.mkdirs dir)
(def db (io/file dir "mem.db"))
(def snap (kv/snapshot-file db))

(println "=== 1. a structured value is stored as an EDN form ===")
(kv/set! db "playbook.one" {:what "pretty EDN" :did ["a" "b"] :n 3})
(let [raw (slurp snap)
      ent (kv/load-entries db)]
  (check-true! "the value is a map, not a string" (map? (:value (get ent "playbook.one"))))
  (check! "and it is the map that was stored"
          {:what "pretty EDN" :did ["a" "b"] :n 3}
          (:value (get ent "playbook.one")))
  ;; an escaped quote in the file is the JSON-in-EDN shape: `{\"what\"`
  (check! "no JSON-in-EDN text is in the file" false
          (boolean (str/includes? raw "\\\"what\\\"")))
  (check-true! "the file is pretty-printed (one key per line)" (> (count (str/split-lines raw)) 4))
  (check-true! "a NESTED string survives as its own text"
               (str/includes? raw "\"pretty EDN\"")))

(println "\n=== 2. a plain string stays a string, even one that looks like JSON ===")
(kv/set! db "note.plain" "hello, a string")
(kv/set! db "note.jsonish" "3.1")
(kv/set! db "note.boolish" "true")
(let [ent (kv/load-entries db)]
  (check! "plain is a string" "hello, a string" (:value (get ent "note.plain")))
  (check! "a number-looking string is NOT a number" "3.1" (:value (get ent "note.jsonish")))
  (check! "a boolean-looking string is NOT a boolean" "true" (:value (get ent "note.boolish"))))

(println "\n=== 3. THE MIGRATION: a JSON-text entry reads as the map it held ===")
(kv/set! db "legacy.one" "{\"what\":\"a legacy json entry\",\"did\":[\"x\",\"y\"],\"why\":\"migration\"}")
(let [ent (kv/load-entries db)
      v (:value (get ent "legacy.one"))]
  (check-true! "a JSON object in a string reads as a MAP" (map? v))
  (check! "with the fields it held" "a legacy json entry" (get v "what"))
  (check! "and its array" ["x" "y"] (get v "did"))
  (check-true! "keys stay STRINGS, as JSON keys are (a keyword key may not print as EDN)"
               (every? string? (keys v)))
  ;; the text is the EDN of the map, and EDN of a string-keyed map prints its
  ;; keys quoted — a value must READ BACK as what was written
  (let [t (kv/get-entry db "legacy.one")]
    (check-true! "assoc_get text is READABLE EDN" (map? (read-string t)))
    (check! "…and reads back as the map it was"
            {"what" "a legacy json entry" "did" ["x" "y"] "why" "migration"}
            (read-string t))))

(println "\n=== 4. a search that matched before the change still does ===")
(check! "a word inside the JSON entry is found" ["legacy.one"]
        (vec (keys (kv/search-entries db "migration"))))
(check! "a word inside the EDN value is found" ["playbook.one"]
        (vec (keys (kv/search-entries db "pretty EDN"))))
(check! "a plain string is found" ["note.plain"]
        (vec (keys (kv/search-entries db "hello"))))
(let [long-str (apply str (repeat 300 "padding "))]
  (kv/set! db "note.long" long-str)
  (check-true! "a substring past any print-length is found (no `...`)"
               (some #{"note.long"} (keys (kv/search-entries db (str (apply str (repeat 200 "padding ")) "padding"))))))

(println "\n=== 5. the write converts the touched entry, and leaves the rest alone ===")
(let [before (kv/load-entries db)]
  (kv/set! db "other.one" {:x 1})
  (let [raw (slurp snap)]
    (check! "the legacy entry is EDN now, its old JSON text is gone" false
            (boolean (re-find #"\\\"what\\\"" raw)))
    (check! "a plain string entry is still a string"
            true (string? (:value (get (kv/load-entries db) "note.plain"))))))

(println "\n=== 6. a delete and put-entries! work on the forms ===")
(let [res (kv/put-entries! db [["bulk.one" {:a [1 2]}]] ["note.jsonish"])]
  (check! "wrote one" 1 (:wrote res))
  (check! "deleted one" 1 (:deleted res))
  (check! "the bulk entry is a map" {:a [1 2]} (:value (get (kv/load-entries db) "bulk.one")))
  (check! "the deleted key is gone" false (contains? (kv/load-entries db) "note.jsonish")))

(println "\n=== 7. snapshot-file is idempotent: mem.edn -> mem.edn, not mem.edn.edn ===")
(check! "mem.db -> mem.edn" snap (kv/snapshot-file (io/file dir "mem.db")))
(check! "mem.edn -> mem.edn (the store is named by its EDN file now)"
        snap (kv/snapshot-file snap))
(check! "global-mem.db -> global-mem.edn"
        (io/file dir "global-mem.edn")
        (kv/snapshot-file (io/file dir "global-mem.db")))

(println "\n=== 8. a whitespace-only file is an empty store, not a crash ===")
(spit snap "   \n")
(check! "reads as an empty store" {} (kv/load-entries db))

(println "\n=== 8b. snapshot-file strips REPEATED suffixes ===")
(check! "mem.edn.edn -> mem.edn (the old jar's artefact)"
        (io/file dir "mem.edn")
        (kv/snapshot-file (io/file dir "mem.edn.edn")))
(check! "mem.db.edn -> mem.edn"
        (io/file dir "mem.edn")
        (kv/snapshot-file (io/file dir "mem.db.edn")))

;; --- Self-righting: mem.edn and mem.db both on disk, in every combination ---
(defn- fresh-dir [label]
  (let [d (io/file (System/getProperty "java.io.tmpdir")
                   (str "kv-store-selfright-" label "-" (System/nanoTime)))]
    (.mkdirs d) d))

(defn- clean-dir! [^java.io.File d]
  (doseq [^java.io.File f (.listFiles d)] (.delete f))
  (.delete d))

(defn- make-legacy! [^java.io.File f rows]
  ;; rows: [key value-text updated_at] — the shape the old SQLite store held
  (Class/forName "org.sqlite.JDBC")
  (with-open [conn (java.sql.DriverManager/getConnection
                    (str "jdbc:sqlite:" (.getAbsolutePath f)))]
    (with-open [st (.createStatement conn)]
      (.execute st "CREATE TABLE assoc (key TEXT PRIMARY KEY, value TEXT, updated_at TEXT)"))
    (with-open [ps (.prepareStatement conn "INSERT INTO assoc VALUES (?, ?, ?)")]
      (doseq [[k v at] rows]
        (.setString ps 1 k) (.setString ps 2 v) (.setString ps 3 at) (.addBatch ps))
      (.executeBatch ps))))

(println "\n=== 9. legacy only, addressed by mem.edn: converts and retires ===")
(let [d (fresh-dir "legacy-only")
      db (io/file d "mem.db")]
  (make-legacy! db [["legacy.json" "{\"a\":1}" "2026-01-01T00:00:00Z"]
                    ["legacy.plain" "hello" "2026-01-01T00:00:00Z"]])
  (let [ent (kv/load-entries (io/file d "mem.edn"))]
    (check! "both rows arrive" 2 (count ent))
    (check! "JSON row reads as a map" {"a" 1} (:value (get ent "legacy.json")))
    (check! "plain row stays a string" "hello" (:value (get ent "legacy.plain")))
    (check! "legacy :at is kept" "2026-01-01T00:00:00Z" (:at (get ent "legacy.json"))))
  (check-true! "image was created" (.exists (io/file d "mem.edn")))
  (check-true! "legacy was retired, not deleted" (.exists (io/file d "mem.db.deprecated")))
  (check-true! "no mem.db remains" (not (.exists db)))
  (clean-dir! d))

(println "\n=== 10. image + legacy: only the MISSING key merges; image wins ===")
(let [d (fresh-dir "merge-missing")
      db (io/file d "mem.db")]
  (kv/set! db "kept.one" {:v "from the image"})
  (make-legacy! db [["kept.one" "{\"v\":\"from legacy\"}" "2026-01-01T00:00:00Z"]
                    ["rescued.one" "{\"task\":\"the Dec 17 probe\"}" "2026-12-17T22:18:00Z"]])
  (let [ent (kv/load-entries (io/file d "mem.edn"))]
    (check! "count grows by exactly the missing key" 2 (count ent))
    (check! "duplicate keeps the IMAGE value" {:v "from the image"} (:value (get ent "kept.one")))
    (check! "missing key arrives as a map" {"task" "the Dec 17 probe"} (:value (get ent "rescued.one")))
    (check! "missing key keeps its legacy :at" "2026-12-17T22:18:00Z" (:at (get ent "rescued.one"))))
  (check-true! "legacy retired after merge" (.exists (io/file d "mem.db.deprecated")))
  (check! "a second load is a no-op" 2 (count (kv/load-entries (io/file d "mem.edn"))))
  (clean-dir! d))

(println "\n=== 11. image + legacy with only duplicates: fossil retired, no write ===")
(let [d (fresh-dir "fossil")
      db (io/file d "mem.db")]
  (kv/set! db "only.one" {:v 1})
  (make-legacy! db [["only.one" "{\"v\":999}" "2026-01-01T00:00:00Z"]])
  (let [ent (kv/load-entries db)]
    (check! "count unchanged" 1 (count ent))
    (check! "image value unchanged" {:v 1} (:value (get ent "only.one"))))
  (check-true! "fossil retired" (.exists (io/file d "mem.db.deprecated")))
  (clean-dir! d))

(println "\n=== 12. unreadable legacy beside a good image: left alone ===")
(let [d (fresh-dir "bad-legacy")
      db (io/file d "mem.db")]
  (kv/set! db "safe.one" {:v 1})
  (spit db "this is not sqlite at all")
  (check! "image still reads" 1 (count (kv/load-entries (io/file d "mem.edn"))))
  (check-true! "unreadable legacy is NOT retired" (.exists db))
  (check! "its bytes are untouched" "this is not sqlite at all" (slurp db))
  (clean-dir! d))

(println "\n=== 13. corrupt image + readable legacy: image untouched ===")
(let [d (fresh-dir "corrupt-image")
      db (io/file d "mem.db")]
  (kv/set! db "doomed.one" {:v 1})
  (spit (io/file d "mem.edn") "{not edn")
  (make-legacy! db [["rescued.one" "hello" "2026-01-01T00:00:00Z"]])
  (check! "corrupt image reads as empty, not as a merge" {} (kv/load-entries (io/file d "mem.edn")))
  (check! "corrupt image bytes are untouched" "{not edn" (slurp (io/file d "mem.edn")))
  (check-true! "legacy is NOT retired over a corrupt image" (.exists db))
  (clean-dir! d))

(println "\n=== 14. .deprecated already taken: retirement takes the next name ===")
(let [d (fresh-dir "collision")
      db (io/file d "mem.db")]
  (kv/set! db "kept.one" {:v 1})
  (spit (io/file d "mem.db.deprecated") "the November retirement")
  (make-legacy! db [["rescued.one" "hello" "2026-01-01T00:00:00Z"]])
  (check! "merge still happens" 2 (count (kv/load-entries (io/file d "mem.edn"))))
  (check! "earlier retirement is preserved" "the November retirement"
          (slurp (io/file d "mem.db.deprecated")))
  (check-true! "new retirement landed beside it" (.exists (io/file d "mem.db.deprecated-1")))
  (clean-dir! d))

(println "\n=== cleanup ===")
(doseq [^java.io.File f (.listFiles dir)] (.delete f))
(.delete dir)
(check-true! "the temp dir is gone" (not (.exists dir)))

(println)
(if (pos? @failures)
  (do (println (str "kv-store-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "kv-store-test: all checks passed") (System/exit 0)))
