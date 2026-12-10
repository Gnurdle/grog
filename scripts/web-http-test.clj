;; Live proof that the web client reaches the spine over HTTP, and that the auth
;; gate actually gates. Run: clojure -M scripts/web-http-test.clj
(require '[clojure.string :as str]
         '[grog.web :as web]
         '[grog.endpoint :as endpoint])

(def failures (atom 0))
(defn check [label ok]
  (println (if ok "  ok   " "  FAIL ") label)
  (when-not ok (swap! failures inc)))

(defn- get!
  "A real HTTP GET. Returns [status body]."
  [url]
  (let [c (java.net.http.HttpClient/newHttpClient)
        r (.send c (java.net.http.HttpRequest/newBuilder (java.net.URI/create url))
                 java.net.http.HttpResponse$BodyHandlers/ofString)
        ^java.net.http.HttpResponse r r]
    [(.statusCode r) (.body r)]))

(defn- post!
  "A real HTTP POST to /rpc, with or without a bearer token."
  [url token body]
  (let [c (java.net.http.HttpClient/newHttpClient)
        b (doto (java.net.http.HttpRequest$BodyPublishers/ofString body) .build)
        ;; `newBuilder` — there is no two-arg `HttpRequest.post` in this JDK.
        rb (doto (java.net.http.HttpRequest/newBuilder (java.net.URI/create url))
             (.POST b)
             (.header "Content-Type" "application/json"))
        rb (if token (.header rb "Authorization" (str "Bearer " token)) rb)
        ^java.net.http.HttpResponse r (.send c (.build rb) java.net.http.HttpResponse$BodyHandlers/ofString)]
    [(.statusCode r) (.body r)]))

(let [token "test-token-abc123"
      srv (web/start! "clients/web/resources/public" "127.0.0.1" 0 token (atom {}))
      port (web/port-of srv)
      url (str "http://127.0.0.1:" port "/rpc")]
  (println (str "web server on port " port))

  ;; 1. A real method works over HTTP.
  (let [[status body] (post! url token
                             (endpoint/encode-request
                               {:jsonrpc "2.0" :id 1
                                :method "server.hello"
                                :params {:client "web-http-test"}}))]
    (check "HTTP 200 for server.hello" (= 200 status))
    (check "hello says ok" (= "ok" (:result (endpoint/decode-frame body))))
    (check "hello names the client"
           (= "web-http-test" (:client (:result (endpoint/decode-frame body))))))

  ;; 2. NO TOKEN IS REFUSED — this is the gate that makes the port safe to open.
  (let [[status body] (post! url nil (endpoint/encode-request
                                       {:jsonrpc "2.0" :id 2
                                        :method "server.hello" :params {}}))]
    (check "no token -> 401" (= 401 status))
    (check "no token -> JSON-RPC error, not a crash"
           (= -32001 (:code (:error (endpoint/decode-frame body)))))
    (let [[s2] (post! url token (endpoint/encode-request
                                  {:jsonrpc "2.0" :id 3 :method "server.hello" :params {}}))]
      (check "spine survives a rejected request" (= 200 s2))))

  ;; 3. A WRONG TOKEN IS ALSO REFUSED.
  (let [[status] (post! url "wrong-token" (endpoint/encode-request
                                            {:jsonrpc "2.0" :id 4
                                             :method "server.hello" :params {}}))]
    (check "wrong token -> 401" (= 401 status)))

  ;; 4. An unauthenticated call cannot list sessions.
  (let [[_ body] (post! url nil (endpoint/encode-request
                                  {:jsonrpc "2.0" :id 5 :method "session.list" :params {}}))]
    (check "unauthorized session.list -> no data"
           (nil? (:result (endpoint/decode-frame body)))))

  ;; 5. There is no "public" method: even a benign one is gated.
  (let [[status] (post! url nil (endpoint/encode-request
                                  {:jsonrpc "2.0" :id 6 :method "server.status" :params {}}))]
    (check "server.status also gated" (= 401 status)))

  ;; 6. Static assets serve.
  (let [[status body] (get! (str "http://127.0.0.1:" port "/"))]
    (check "GET / serves the shell" (and (= 200 status) (str/includes? body "grog-ui")))
    (let [[s2 b2] (get! (str "http://127.0.0.1:" port "/app.js"))]
      (check "GET /app.js serves the UI" (and (= 200 s2) (str/includes? b2 "rpc")))))

  ;; 7. Path traversal does not escape the web root.
  (let [[_ body] (get! (str "http://127.0.0.1:" port "/..%2f..%2fetc/passwd"))]
    (check "traversal does not leak /etc/passwd"
           (not (str/includes? (or body "") "root:"))))

  (.stop ^com.sun.net.httpserver.HttpServer (::web/server srv))
  (println)
  (if (pos? @failures)
    (do (println (str "web-http-test: FAILED - " @failures " check(s)")) (System/exit 1))
    (do (println "web-http-test: all checks passed") (System/exit 0))))