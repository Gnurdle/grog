;; Context request dumps: opt-in, exact wire JSON, numbering, and retention.
;;
;;   clojure -M scripts/context-debug-test.clj
;;
;; No network is used. The loop integration uses the same injectable `:post`
;; seam as the context-overflow tests.
(require '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[grog.agent.loop :as loop]
         '[grog.context-debug :as context-debug])

(def failures (atom 0))
(defn- check!
  ([id ok?] (check! id ok? nil))
  ([id ok? detail]
   (println (str (if ok? "  PASS  " "  FAIL  ") id (when detail (str "  — " detail))))
   (when-not ok? (swap! failures inc))))

(defn- temp-project! []
  (let [dir (io/file (System/getProperty "java.io.tmpdir")
                     (str "grog-context-debug-test-" (System/nanoTime)))]
    (.mkdirs dir)
    dir))

(defn- dump-names [project]
  (let [dir (io/file project "context-debug")]
    (if (.isDirectory dir)
      (->> (.listFiles dir)
           (keep (fn [^java.io.File f]
                   (when (re-matches #"^context-\d{4,}\.json$" (.getName f))
                     (.getName f))))
           sort
           vec)
      [])))

(println "=== flag values ===")
(doseq [[value expected?] [[nil false] ["" false] ["0" false] ["off" false]
                           ["1" true] ["true" true] [" YES " true] ["On" true]]]
  (check! (str "GROG_CONTEXT_DEBUG=" (pr-str value) " => " expected?)
          (= expected? (context-debug/enabled? value))))

(println)
(println "=== disabled flag writes nothing ===")
(let [project (temp-project!)]
  (with-redefs [context-debug/enabled? (constantly false)]
    (check! "disabled dump returns nil"
            (nil? (context-debug/maybe-dump! project "{\"messages\":[]}"))))
  (check! "disabled flag creates no context-debug directory"
          (not (.exists (io/file project "context-debug")))))

(println)
(println "=== exact JSON and four-digit numbering ===")
(let [project (temp-project!)
      body (json/generate-string {:model "fixture"
                                  :messages [{:role "user" :content "hello"}]
                                  :stream true})
      f1 (with-redefs [context-debug/enabled? (constantly true)]
           (context-debug/maybe-dump! project body))
      f2 (with-redefs [context-debug/enabled? (constantly true)]
           (context-debug/maybe-dump! project body))]
  (check! "first dump is context-0001.json"
          (= "context-0001.json" (.getName f1)))
  (check! "second dump is context-0002.json"
          (= "context-0002.json" (.getName f2)))
  (check! "dump contains the exact request JSON"
          (= body (slurp f1 :encoding "UTF-8")))
  (check! "dump is valid JSON with the original messages"
          (= [{:role "user" :content "hello"}]
             (:messages (json/parse-string (slurp f2) true)))))

(println)
(println "=== retention keeps only the newest 100 dumps ===")
(let [project (temp-project!)
      dir (io/file project "context-debug")
      unrelated (io/file dir "notes.txt")]
    (.mkdirs dir)
    (spit unrelated "keep me")
    (with-redefs [context-debug/enabled? (constantly true)]
      (dotimes [i 105]
        (context-debug/maybe-dump! project (str "{\"n\":" i "}"))))
    (let [names (dump-names project)
          expected (mapv #(format "context-%04d.json" %) (range 6 106))]
      (check! "105 writes leave exactly 100 numbered dumps"
              (= 100 (count names)) (str (count names)))
      (check! "the oldest five dumps were purged"
              (= expected names) (str (first names) " through " (last names)))
      (check! "the newest dump has the exact latest body"
              (= "{\"n\":104}" (slurp (io/file dir (last names)) :encoding "UTF-8")))
      (check! "retention does not delete unrelated project files"
              (= "keep me" (slurp unrelated :encoding "UTF-8")))))

(println)
(println "=== the real loop dumps the exact wire request ===")
(let [project (temp-project!)
      !wire (atom nil)
      post (fn [_url opts]
             (reset! !wire (:body opts))
             (let [frame (json/generate-string {:choices [{:delta {:content "ok"}}]})]
               {:status 200
                :body (java.io.ByteArrayInputStream.
                       (.getBytes (str "data: " frame "\ndata: [DONE]\n") "UTF-8"))}))
      result (with-redefs [context-debug/enabled? (constantly true)]
               (loop/run-turn! {:llm {:url "http://fixture/v1"
                                      :model "fixture"
                                      :post post}
                                :message "hello"
                                :cwd (str project)
                                :system "test"}))
      names (dump-names project)]
  (check! "the fixture turn completed"
          (= :done (:status result)) (pr-str (:status result)))
  (check! "one model request produced one dump"
          (= ["context-0001.json"] names) (pr-str names))
  (check! "the dump is byte-for-byte the body handed to :post"
          (= @!wire (slurp (io/file project "context-debug" (first names))
                           :encoding "UTF-8")))
  (check! "unknown budget omits the live note; system+user remain"
          (let [msgs (:messages (json/parse-string @!wire true))]
            (and (= ["system" "user"]
                    (mapv :role msgs))
                 (not-any? #(re-find #"LIVE CONTEXT NOTE" (str (:content %)))
                           msgs)))))

(when (pos? @failures)
  (println (str @failures " context-debug check(s) FAILED"))
  (System/exit 1))
(println "context-debug checks passed")
