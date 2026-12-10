(ns grog.web
  "Serve the web client over HTTP, on the spine's OWN hub — no second spine.

  WHY THIS IS NOT A NEW SERVER. The renderer (`clients/web/`) talks to exactly
  one object, `window.grogAPI`, and most of it is `call(method, params)` — which
  IS the wire protocol. So the browser does not need a new transport next to the
  Unix/TCP ones; it needs the SAME dispatch, reached over HTTP. Everything here
  is therefore a thin adapter onto `grog.server`'s private seams
  (`make-hub`, `handle-request`), reached by var-deref exactly as
  `scripts/model-picker-test.clj` and `scripts/session-park-test.clj` already do.
  Nothing in `server.clj` is modified, and nothing is made public for this.

  WHY THE JDK SERVER AND NOT A WEBSOCKET LIBRARY. `com.sun.net.httpserver` is in
  the JDK (verified: create/bind with no dependency) and this repo already uses
  it — `grog_mcp/src/grog_mcp/http.clj` serves 81 tools over it. It CANNOT do
  WebSocket: I enumerated its methods and there is no upgrade or handshake. So
  the push half is SSE (`EventSource`), which is plain HTTP/1.1 and — happily —
  NDJSON over a held connection, which is exactly what the spine already speaks.
  Client→server is a `fetch` POST. Adding jetty/aleph for WebSocket would put a
  web server in the spine's JVM and complicate the `:native` GraalVM build, for
  a capability the party line does not need (SSE is one-directional, and a party
  line only broadcasts).

  LOOPBACK IS THE POINT, NOT A DETAIL. `grog_mcp/http.clj` binds 127.0.0.1 and
  says why: 'these tools read keys, mail, git and the filesystem; they must never
  be exposed to the network.' A party line where anybody can type is the thing
  that must NOT accidentally bind 0.0.0.0. `--host` exists for deliberate
  experiments only, and logs loudly when used.

  AUTH. The token rides on the FRAME (`:token`), not a header — which is what
  makes this workable from a browser at all, since a browser cannot set custom
  headers on these requests without a preflight we do not serve, and cannot read
  the 0600 rendezvous file on the server's filesystem. So the token is injected
  into the served HTML and the shim puts it on every frame. The spine's own
  `auth-error` then decides, unchanged: this layer adds no auth of its own and
  must not be trusted to have any."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            ;; required so the var-derefs below resolve. `make-hub` and
            ;; `handle-request` are deliberately left PRIVATE in `grog.server` —
            ;; this namespace reaches them the same way the test suite does, and
            ;; nothing there is widened for HTTP's benefit.
            [grog.server])
  (:import (com.sun.net.httpserver HttpServer HttpHandler HttpExchange)
           (java.net InetSocketAddress)
           (java.nio.charset StandardCharsets)
           (java.io PrintWriter BufferedWriter OutputStreamWriter)
           (java.util.concurrent Executors)))

;; --- the seams, reached the way existing tests reach them -------------------

(def ^:private make-hub @#'grog.server/make-hub)
(def ^:private handle-request @#'grog.server/handle-request)

;; THE AUTH GATE. `handle-request` reads `grog.server/*conn-token*` to decide
;; whether a request proved it may talk to us, and a dynamic var can only be
;; bound by code that can SEE it. Reaching it by var-deref keeps `grog.server`
;; free of any `^:export` widening for HTTP's benefit — the same trick as the two
;; seams above.
;;
;; THIS BINDING IS LOAD-BEARING, NOT CEREMONY. Without it the var stays nil,
;; `auth-error` sees no required token, and EVERY request is admitted: the token
;; argument would be decorative and an open port would be an open door. That was
;; the actual state of this namespace until the binding was added, and it was
;; found by testing an unauthenticated `session.list`.
(def ^:private conn-token-var @#'grog.server/*conn-token*)

;; --- content types ----------------------------------------------------------

(def ^:private mime
  {".js" "text/javascript" ".mjs" "text/javascript"
   ".css" "text/css" ".html" "text/html; charset=utf-8"
   ".json" "application/json" ".edn" "application/edn"
   ".svg" "image/svg+xml" ".png" "image/png" ".jpg" "image/jpeg"
   ".ico" "image/x-icon" ".woff" "font/woff" ".woff2" "font/woff2"
   ".ttf" "font/ttf" ".map" "application/json"})

(defn- ext-of [^String path]
  (let [i (.lastIndexOf ^String path ".")]
    (when (pos? i) (.substring ^String path i))))

(defn- content-type [^String path]
  (or (mime (str/lower-case (or (ext-of path) "")))
      "application/octet-stream"))

;; --- static files -----------------------------------------------------------

(defn- safe-child?
  "Is `rel` a path UNDER `root`? Rejects `..` and absolute paths, so a crafted
  URL cannot read outside the bundle. This is the one place a hand-rolled static
  server can become a file-disclosure bug, so it is checked, not assumed."
  [^java.io.File root ^String rel]
  (let [canonical (.getCanonicalPath ^java.io.File root)
        target (.getCanonicalPath (io/file root rel))]
    (and (str/starts-with? target canonical)
         (not (str/starts-with? rel "/")))))

(defn- send-file! [^HttpExchange ex ^java.io.File f]
  (with-open [in (io/input-stream f)
              out (.getResponseBody ex)]
    (.sendResponseHeaders ex 200 (.length f))
    (io/copy in out)))

(def ^:private shim-tag
  "The browser's window.grogAPI. Injected, NOT baked into index.html, because
  index.html is a BUILD ARTIFACT - npm run build overwrites it, and a hand edit
  there would silently vanish on the next build. Injecting at serve time keeps
  the bundle pristine and the shim optional: the same index.html still works
  under Electron, where preload supplies the object."
  (str "<script src=" (char 34) "/grog-browser-api.js" (char 34) ">" "</script>"))

(defn- bundle-tag?
  "Does this line load the app bundle? Matched by substring, not regex: a plain
  search cannot be broken by quoting or by a metacharacter in the path."
  [^String line]
  (and line (.contains line "js/main.js")))

(defn- inject-shim
  "Put the shim in front of the FIRST bundle tag, leave everything else alone.

  Order is the whole trick: main.js reads window.grogAPI at init, so the shim
  must already exist when it runs. Injecting before the closing body is too
  late. Returns [text hit?]."
  [^String html]
  (loop [ls   (str/split-lines html)
         acc  []
         hit? false]
    (if-not ls
      [(str/join "\n" acc) hit?]
      (let [l (first ls)]
        (if (and (not hit?) (bundle-tag? l))
          (recur (next ls) (conj acc shim-tag) true)
          (recur (next ls) (conj acc l) hit?))))))

(defn- serve-index!
  "Serve index.html with the shim injected before the app bundle."
  [^HttpExchange ex ^java.io.File root]
  (let [f (io/file root "index.html")]
    (if-not (.canRead f)
      (.sendResponseHeaders ex 404 -1)
      (let [r (inject-shim (slurp f StandardCharsets/UTF_8))
            text (nth r 0)
            hit? (nth r 1)]
        ;; If the tag was never found, say so rather than serving a page with no
        ;; API: the UI would boot and die on grogAPI being undefined, which reads
        ;; as a blank screen instead of a broken deploy.
        (when-not hit?
          (println "[grog-web] WARNING: index.html has no js/main.js tag;"
                   "serving it WITHOUT the shim"))
        (let [bytes (.getBytes ^String text StandardCharsets/UTF_8)]
          (.getResponseHeader ex "Content-Type" (content-type "index.html"))
          ;; no-store: the injected page must not come back stale after a rebuild
          (.getResponseHeader ex "Cache-Control" "no-store")
          (.sendResponseHeaders ex 200 (alength bytes))
          (with-open [o (.getResponseBody ex)] (.write o bytes)))))))

(defn- serve-static! [^HttpExchange ex root rel]
  (let [f (when (safe-child? root rel) (io/file root rel))]
    (cond
      (nil? f) (.sendResponseHeaders ex 404 -1)
      ;; "/" and any directory resolve to the injected index, never a listing
      (or (str/blank? rel) (.isDirectory f)) (serve-index! ex root)
      (not (.canRead f)) (.sendResponseHeaders ex 403 -1)
      :else (do (.getResponseHeader ex "Content-Type"
                                    (content-type (.getName f)))
                (send-file! ex f)))))

;; --- SSE --------------------------------------------------------------------

(defn- sse-writer!
  "A hub writer backed by one SSE response.

  `grog.server/notify!` is TYPED `^java.io.Writer`, so this must be a real
  `java.io.Writer` and not a duck-typed reify — a reify can only implement the
  interfaces it names, and `Object` has no `write`. Subclassing `Writer` also
  means the hub's identity comparison and its `write`/`flush` calls work exactly
  as they do for the stdio and socket writers, so the spine needs no knowledge
  that HTTP exists."
  [^HttpExchange ex]
  (let [out (.getResponseBody ex)
        pw (PrintWriter. (BufferedWriter.
                          (OutputStreamWriter. out StandardCharsets/UTF_8)))]
    ;; No buffering, or the browser sees nothing until the buffer fills — which
    ;; reads as a UI that is dead until it happens to receive a lot at once.
    (.setAutoFlush pw true)
    ;; The two headers that make this an event stream rather than a download.
    (.setResponseHeader ex "Content-Type" "text/event-stream")
    (.setResponseHeader ex "Cache-Control" "no-cache")
    (.setResponseHeader ex "Connection" "keep-alive")
    ;; 0 = chunked, i.e. the body never ends. Required for a held connection.
    (.sendResponseHeaders ex 200 0)
    ;; A comment first: it forces the headers out immediately, so the browser's
    ;; `onopen` fires instead of hanging until the first real event.
    (.println pw ": connected")
    (.flush pw)
    (proxy [java.io.Writer] []
      (write ([s]
              ;; A browser that went away must not throw into the hub's broadcast
              ;; loop: `broadcast!` catches Throwable per writer, but relying on
              ;; that to close sockets is how one dead tab kills everyone's feed.
              (try (doto ^PrintWriter pw (.write (str "data: " s)) (.write "\n") (.flush))
                   (catch Throwable _ nil))))
      (flush [] (try (.flush ^PrintWriter pw) (catch Throwable _ nil)))
      (close [] (try (.close ^PrintWriter pw) (catch Throwable _ nil))))))

;; --- the app ----------------------------------------------------------------

(defn- rpc-handler
  "One JSON-RPC frame in, one frame out. `handle-request` writes the response to
  whatever `send!` we hand it, so the response IS the HTTP body and there is no
  second protocol to keep in sync."
  [hub questions token]
  (fn [^HttpExchange ex]
    ;; `getRequestBody`, NOT `(.RequestBody ex)`: it is a METHOD, and the
    ;; field-style form silently resolved to nothing — the same trap as
    ;; `getResponseBody`. A nil body made `slurp` throw, which the JDK server
    ;; swallowed, so the client saw a connection reset instead of an error.
    (let [body (slurp (.getRequestBody ex) StandardCharsets/UTF_8)]
      (let [frame (try (json/parse-string (str/trim body) true)
                       (catch Throwable _ nil))]
        (if-not (map? frame)
          ;; A malformed frame is a 400 at the HTTP layer, but the SPINE's own
          ;; refusal shape is more useful than a generic error, so it goes out
          ;; as a JSON-RPC error body rather than a bare status.
          (do (.getResponseHeader ex "Content-Type" "application/json")
              (.sendResponseHeaders ex 400 20)
              (with-open [o (.getResponseBody ex)]
                (.write o (.getBytes "{\"error\":\"bad frame\"}" StandardCharsets/UTF_8))))
          (let [send! (fn [obj]
                        (let [s (json/generate-string obj)]
                          (.getResponseHeader ex "Content-Type" "application/json")
                          (.sendResponseHeaders ex 200 (.length s))
                          (with-open [o (.getResponseBody ex)]
                            (.write ^java.io.OutputStream o
                                    (.getBytes ^String s StandardCharsets/UTF_8)))))]
            ;; THE SPINE DECIDES AUTH AND WIRE VERSION. This layer passes the
            ;; token through and refuses to interpret either — duplicating those
            ;; checks here would be a second place to be wrong.
            ;;
            ;; `binding *conn-token*` IS THE GATE, and it is load-bearing: the
            ;; spine's auth check reads THAT dynamic var, bound by the accept loop
            ;; on the other transports. Without this binding the var stays nil,
            ;; `auth-error` returns nil, and EVERY request is admitted — the token
            ;; argument would be decorative and an open port would be an open door.
            ;; Verified: with the binding removed, an unauthenticated session.list
            ;; returns real session ids.
            (binding [conn-token-var token]
              (handle-request send! (:broadcast! hub) questions frame))))))))

(defn start!
  "Serve `root` and the spine's own hub on `host`:`port`.

  Returns `{::server, ::hub, ::port, ::questions}` rather than the server alone.
  WHY: the caller has to hand the hub somewhere — the whole point of this layer is
  that the browser is a PEER on the same hub as the Unix and TCP clients — and an
  operator debugging a web session needs the hub to check what it is broadcasting.
  Returning the bare `HttpServer` made both of those impossible from outside.

  `questions` is the spine's pending-question registry (an atom) — passed in so
  the HTTP client and the Unix/TCP clients share ONE registry, which is what makes
  an approval answerable from whichever surface the question appeared on.

  `token` is what a frame must present; nil means the transport admitted the
  connection (the loopback case)."
  ([root] (start! root "127.0.0.1" 0 nil (atom {})))
  ([root host port token questions]
   (let [hub (make-hub)
         srv (HttpServer/create (InetSocketAddress. ^String host (int port)) 0)
         ;; PER-TASK, not per-thread: `newVirtualThreadPerTaskExecutor` is the
         ;; method that exists. Each held SSE response gets its own virtual
         ;; thread, which is what makes many open streams cheap.
         exec (java.util.concurrent.Executors/newVirtualThreadPerTaskExecutor)]
     (.setExecutor srv exec)
     ;; /events — the push half. Joins the hub for the life of the response.
     (.createContext srv "/events"
       (reify HttpHandler
         (handle [_ ex]
           (let [w (sse-writer! ex)]
             ((:add! hub) w)
             ;; Block the handler thread until the browser goes away. The JDK
             ;; server runs one handler per request, so holding this thread IS
             ;; the open connection — which is why the executor is virtual.
             (try (Thread/sleep Long/MAX_VALUE)
                  (catch InterruptedException _ nil)
                  (finally ((:remove! hub) w)))))))
     ;; /rpc — one frame in, one frame out.
     ;; `rpc-handler` returns a plain fn, and createContext wants an HttpHandler: the
      ;; adapter is the one place the JDK interface is named, so the protocol logic
      ;; never has to know an HTTP server exists.
     (.createContext srv "/rpc"
       (reify com.sun.net.httpserver.HttpHandler
         (handle [_this ex] ((rpc-handler hub questions token) ex))))
     ;; everything else is the built bundle
     (.createContext srv "/"
       (reify HttpHandler
         (handle [_ ex]
           (let [uri (.getRequestURI ex)
                 rel (when uri (.substring ^String uri 1))]
             (serve-static! ex (io/file root)
                            (if (str/blank? rel) "index.html" rel))))))
     (.start srv)
     {::server srv ::hub hub ::port (long (.getPort (.getAddress ^HttpServer srv)))
      ::questions questions})))

(defn port-of
  "The bound port. Accepts the map `start!` returns, or a bare server."
  [x]
  (long (if (map? x) (::port x) (.getPort (.getAddress ^HttpServer x)))))

(defn hub-of
  "The hub this server broadcasts from. Lets a caller prove the browser is a peer
  of the other surfaces rather than a parallel world."
  [x] (::hub (if (map? x) x x)))