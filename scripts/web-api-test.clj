;; Keep the BROWSER client's wire constant honest against the spine's.
;; Run: clojure -M scripts/web-api-test.clj
;;
;; WHY THIS TEST EXISTS. `clients/web/resources/public/grog-browser-api.js` carries
;; its own copy of the wire version, because a browser cannot read Clojure. The
;; spine REFUSES any frame whose `wire` is missing, older, or ahead — so a stale
;; constant in the JS means the web UI is silently dead, and it fails as "the page
;; loads but nothing works" rather than as an error.
;;
;; The Electron client has scripts/wire-version-test.clj for exactly this. The web
;; client is a THIRD copy, so it needs its own check rather than being trusted.
(require '[clojure.string :as str]
         '[clojure.java.io :as io]
         '[grog.wire :as wire])

(def failures (atom 0))
(defn check [label ok]
  (println (if ok "  ok   " "  FAIL ") label)
  (when-not ok (swap! failures inc)))

(let [f (io/file "clients/web/resources/public/grog-browser-api.js")]
  (check "the browser api file exists" (.exists f))
  (let [src (slurp f)]
    ;; 1. The constant is declared at all.
    (check "declares a WIRE constant"
           (boolean (re-find #"var\s+WIRE\s*=\s*\d+" src)))
    ;; 2. It MATCHES the spine. A mismatch is the whole failure mode.
    (let [m (re-find #"var\s+WIRE\s*=\s*(\d+)" src)
          js-wire (when m (Integer/parseInt (nth m 1)))]
      (println (str "     spine wire=" wire/protocol-version "  browser wire=" js-wire))
      (check "browser wire matches the spine's"
             (= wire/protocol-version js-wire)))
    ;; 3. The token rides on the FRAME, not a header. This is what the spine's
    ;;    auth check reads, so a header-only client would be refused.
    (check "sends the token on the frame"
           (boolean (re-find #"frame\.token\s*=\s*token" src)))
    ;; 4. It posts to /rpc — the path grog.web registers.
    (check "posts to /rpc" (boolean (re-find #"/rpc" src)))
    ;; 5. It opens /events — the SSE path grog.web registers for push.
    (check "opens /events for push" (boolean (re-find #"/events" src)))
    ;; 6. No hardcoded host: the client must work on whatever origin served it.
    (check "no hardcoded localhost"
           (not (boolean (re-find #"https?://localhost" src))))))

(println)
(if (pos? @failures)
  (do (println (str "web-api-test: FAILED - " @failures " check(s)")) (System/exit 1))
  (do (println "web-api-test: all checks passed") (System/exit 0)))