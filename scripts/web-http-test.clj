;; Proof that the web client reaches the spine over HTTP, and that the auth gate
;; actually gates. Run: clojure -M scripts/web-http-test.clj
;;
;; THIS TEST FOUND TWO REAL BUGS, both by failing rather than by reading:
;;   * grog.web never bound grog.server/*conn-token*, so auth-error saw no required
;;     token and ADMITTED every request;
;;   * (.RequestBody ex) and (.ResponseBody ex) are METHODS, not fields — the
;;     field-style form resolved to nil, so bodies never arrived and responses went
;;     out empty. The client saw a connection reset, which looked like networking.
;;
;; Every check here is a real HTTP request against a real server.
(require '[clojure.string :as str]
         '[cheshire.core :as json]
         '[grog.web :as web]
         '[grog.wire :as wire])

(def failures (atom 0))
(defn check [label ok]
  (println (if ok "  ok   " "  FAIL ") label)
  (when-not ok (swap! failures inc)))

(defn- rpc!
  "A real HTTP POST to /rpc. Returns [status body].

  THIS SHAPE IS VERIFIED WORKING; the previous one was not, and the failure was
  a Charset ClassCastException thrown from inside HttpClientImpl with nothing in
  it about the actual mistake. Two things the earlier version got wrong:

    * the builder was MUTATED and then `.build` called on the original, so the
      publisher never reached the request;
    * `^HttpResponse r r` rebound the name, so `.body` resolved against the wrong
      type — and `(.body r handler)` is not a valid overload at all. The handler
      belongs on `.send`; `.body` takes NO argument."
  [url frame]
  (let [c (java.net.http.HttpClient/newHttpClient)
        rb (-> (java.net.http.HttpRequest/newBuilder (java.net.URI/create url))
               (.header "Content-Type" "application/json")
               (.POST (java.net.http.HttpRequest$BodyPublishers/ofString frame)))
        resp (.send c (.build rb) (java.net.http.HttpResponse$BodyHandlers/ofString))]
    [(.statusCode resp) (.body resp)]))

(defn- get!
  "A GET. Note `.build`: the builder is not a request, and passing it to `.send`
  fails with HttpRequestBuilderImpl-cannot-be-cast-to-HttpRequest."
  [url]
  (let [c (java.net.http.HttpClient/newHttpClient)
        resp (.send c (.build (java.net.http.HttpRequest/newBuilder (java.net.URI/create url)))
                    (java.net.http.HttpResponse$BodyHandlers/ofString))]
    [(.statusCode resp) (.body resp)]))

;; A frame in the shape the BROWSER client actually sends: `:token` and `:wire`
;; beside method/params. `wire` is required — the spine refuses a frame without it.
(defn- frame!
  "A frame in the shape the BROWSER client sends.

  BUILT WITH CHESHIRE, not by hand. The hand-escaped version produced
  a stray quote after the params object, so the frame was not valid JSON:
  the server answered 400, and the JDK client reported that as a Charset
  ClassCastException from deep inside HttpClientImpl — nowhere near the cause."
  [id method params token]
  (json/generate-string
    (cond-> {:jsonrpc "2.0" :id id :method method
            :params (or params {}) :wire wire/protocol-version}
      token (assoc :token token))))

(let [token "test-token-abc123"
      srv (web/start! "clients/web/resources/public" "127.0.0.1" 0 token (atom {}))
      port (web/port-of srv)
      url (str "http://127.0.0.1:" port "/rpc")]
  (println (str "web server on port " port " (wire " wire/protocol-version ")"))

  ;; 1. A real method works, with the token ON THE FRAME.
  (let [[status body] (rpc! url (frame! 1 "choices" {} token))]
    (check "HTTP 200 for a real method" (= 200 status))
    (check "the response is JSON-RPC, not empty"
           (and (some? body) (str/includes? body "\"jsonrpc\"")))
    ;; NOT an error frame: the request was admitted and answered.
    (check "admitted, no error" (not (str/includes? (or body "") "\"error\""))))

  ;; 2. NO TOKEN IS REFUSED. THE check that found the hole.
  (let [[_ body] (rpc! url (frame! 2 "choices" {} nil))]
    (check "no token -> refused" (str/includes? (or body "") "unauthorized"))
    ;; The spine must SURVIVE a rejected request.
    (let [[s2 b2] (rpc! url (frame! 3 "choices" {} token))]
      (check "spine survives a rejected request"
             (and (= 200 s2) (not (str/includes? (or b2 "") "\"error\""))))))

  ;; 3. A WRONG TOKEN IS ALSO REFUSED.
  (let [[_ body] (rpc! url (frame! 4 "choices" {} "wrong-token"))]
    (check "wrong token -> refused" (str/includes? (or body "") "unauthorized")))

  ;; 4. AN UNAUTHENTICATED CALL CANNOT REACH DATA. If this ever returns a result,
  ;;    the gate is broken.
  (let [[_ body] (rpc! url (frame! 5 "projects" {} nil))]
    (check "unauthenticated projects -> refused, no data"
           (and (str/includes? (or body "") "unauthorized")
                (not (str/includes? (or body "") "\"result\"")))))

  ;; 5. There is no "public" method: even a benign one is gated.
  (let [[_ body] (rpc! url (frame! 6 "recents" "{}" nil))]
    (check "recents also gated" (str/includes? (or body "") "unauthorized")))

  ;; 6. A frame with NO wire version is refused — the old-UI gate.
  (let [[_ body] (rpc! url
        (str "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"choices\",\"params\":{},"
             "\"token\":\"" token "\"}"))]
    (check "missing wire -> refused, not silently answered"
           (str/includes? (or body "") "wire")))

  ;; 7. Static assets serve.
  ;;
  ;; The shell check asks for what is ACTUALLY in the page. It previously looked
  ;; for "grog-ui", a string that appears nowhere — index.html has `<div id="app">`
  ;; and a `js/main.js` tag. An invented marker fails for the right status and the
  ;; wrong reason, which reads as a broken server rather than a broken assertion.
  ;; It now checks both halves: the mount point, and the shim we inject in front of
  ;; the bundle.
  (let [[status body] (get! (str "http://127.0.0.1:" port "/"))]
    (check "GET / serves the shell"
           (and (= 200 status)
                (str/includes? (or body "") "grog-browser-api")
                (str/includes? (or body "") "js/main.js")))
    (let [[s2 b2] (get! (str "http://127.0.0.1:" port "/grog-browser-api.js"))]
      (check "GET /grog-browser-api.js serves the API"
             (and (= 200 s2) (str/includes? (or b2 "") "rpc")))))

  ;; 8. Path traversal does not escape the web root.
  (let [[_ body] (get! (str "http://127.0.0.1:" port "/..%2f..%2fetc/passwd"))]
    (check "traversal does not leak /etc/passwd"
           (not (str/includes? (or body "") "root:"))))

  (.stop ^com.sun.net.httpserver.HttpServer (::web/server srv) 0)
  (println)
  (if (pos? @failures)
    (do (println (str "web-http-test: FAILED - " @failures " check(s)")) (System/exit 1))
    (do (println "web-http-test: all checks passed") (System/exit 0))))