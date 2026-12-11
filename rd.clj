(with-open [r (clojure.lang.LineNumberingPushbackReader.
               (clojure.java.io/reader "/d/gni/grog/src/grog/agent/loop.clj"))]
  (loop [n 1]
    (let [f (try (read {:eof ::eof :read-cond :allow} r)
                 (catch Exception e {:err (.getMessage e)}))]
      (cond
        (= ::eof f)
        (println "read OK, forms:" (dec n))

        (and (map? f) (:err f))
        (println "FAILED form" n ":" (:err f)
                 "| reader line" (.getLineNumber r))

        :else
        (do (println (str "form " n " ok | ends line " (.getLineNumber r)))
            (recur (inc n)))))))
