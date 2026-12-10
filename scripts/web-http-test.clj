;; Proof that the web client reaches the spine over HTTP, and that the auth gate
;; actually gates. Run: clojure -M scripts/web-http-test.clj
;;
;; This is the test that found the hole: an unauthenticated request was ADMITTED,
;; because grog.web never bound grog.server/*conn-token* and so auth-error saw no
;; required token. Every check here is a real HTTP request against a real server.
(require '[clojure.string :as str]
         '[grog.web :as web])

(def failures (atom 0))
(defn check [label ok]
  (println (if ok "  ok   " "  FAIL ") label)
  (when-not ok (swap! failures inc)))

(defn- rpc!
  "A real HTTP POST to /rpc. `frame` is the raw JSON body. Returns [status body]."
  [url frame]
  (let [c (java.net.http.HttpClient/newHttpClient)
        rb (java.net.http.HttpRequest/newBuilder (java.net.URI/create url))]
    (.POST rb (java.net.http.HttpRequest$BodyPublishers/ofString frame))
    (.header rb "Content-Type" "application/json")
    (let [r (.send c (.build rb) java.net.http.HttpResponse$BodyHandlers/ofString)
          ^java.net.http.HttpResponse r r]
      [(.statusCode r) (.body r)])))

(defn- get!
  [url]
  (let [c (java.net.http.HttpClient/newHttpClient)
        r (.send c (java.net.http.HttpRequest/newBuilder (java.net.URI/create url))
                 java.net.http.HttpResponse$BodyHandlers/ofString)
        ^java.net.http.HttpResponse r r]
    [(.statusCode r) (.body r)]))

(let [token "test-token-abc123"
      srv (web/start! "clients/web/resources/public" "127.0.0.1" 0 token (atom {}))
      port (web/port-of srv)
      url (str "http://127.0.0.1:" port "/rpc")]
  (println (str "web server on port " port))

  ;; 1. A real method works, with the token ON THE FRAME — which is how the
  ;;    browser client sends it, and why a header would be useless here.
  (let [hello (str "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server.hello\","
                   "\"params\":{\"client\":\"web-http-test\"},\"token\":\"" token "\"}")
        [status body] (rpc! url hello)]
    (check "HTTP 200 for server.hello" (= 200 status))
    (check "hello says ok" (str/includes? (or body "") "\"ok\""))
    (check "hello names the client" (str/includes? (or body "") "web-http-test")))

  ;; 2. NO TOKEN IS REFUSED. THE check that found the hole.
  (let [[status body] (rpc! url
        "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"server.hello\",\"params\":{}}")]
    (check "no token -> refused, not admitted"
           (str/includes? (or body "") "unauthorized"))
    ;; And the spine is STILL healthy: a rejected request must not take it down.
    (let [[s2] (rpc! url (str "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"server.hello\","
                              "\"params\":{},\"token\":\"" token "\"}"))]
      (check "spine survives a rejected request" (= 200 s2))))

  ;; 3. A WRONG TOKEN IS ALSO REFUSED.
  (let [[_ body] (rpc! url
        (str "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"server.hello\","
             "\"params\":{},\"token\":\"wrong-token\"}"))]
    (check "wrong token -> refused" (str/includes? (or body "") "unauthorized")))

  ;; 4. AN UNAUTHENTICATED CALL CANNOT LIST SESSIONS. If this ever returns real
  ;;    session ids, the gate is broken.
  (let [[_ body] (rpc! url "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"session.list\",\"params\":{}}")]
    (check "unauthenticated session.list -> refused, no data"
           (and (str/includes? (or body "") "unauthorized")
                (not (str/includes? (or body "") "\"result\"")))))

  ;; 5. There is no "public" method: even a benign one is gated.
  (let [[_ body] (rpc! url "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"server.status\",\"params\":{}}")]
    (check "server.status also gated" (str/includes? (or body "") "unauthorized")))

  ;; 6. Static assets serve.
  (let [[status body] (get! (str "http://127.0.0.1:" port "/"))]
    (check "GET / serves the shell" (and (= 200 status) (str/includes? (or body "") "grog-ui")))
    (let [[s2 b2] (get! (str "http://127.0.0.1:" port "/app.js"))]
      (check "GET /app.js serves the UI" (and (= 200 s2) (str/includes? (or b2 "") "rpc")))))

  ;; 7. Path traversal does not escape the web root.
  (let [[_ body] (get! (str "http://127.0.0.1:" port "/..%2f..%2fetc/passwd"))]
    (check "traversal does not leak /etc/passwd"
           (not (str/includes? (or body "") "root:"))))

  (.stop ^com.sun.net.httpserver.HttpServer (::web/server srv))
  (println)
  (if (pos? @failures)
    (do (println (str "web-http-test: FAILED - " @failures " check(s)")) (System/exit 1))
    (do (println "web-http-test: all checks passed") (System/exit 0))))