(ns grog.hub
  "The spine's fan-out: one broadcast, every live writer.

  THIS IS THE SPINE. It knows nothing about HTTP, WebSocket, SSE or browsers.
  It holds a set of writers and a way to push a frame to all of them. Every
  transport in `grog.server` — the Unix socket, the TCP listener, stdio, and the
  web client — registers its writer here and receives everything from here.

  WHY IT EXISTS. The fan-out used to be a private `make-hub` inside
  `grog.server`, and `broadcast!` was threaded as an argument down every call
  level that emits a notification. The first time a new transport appeared (the
  web client) that meant touching every one of those signatures, and the fan-out
  could not be shared with anything outside `grog.server`.

  A hub inverts it: a transport registers ONCE and then everything reaches it
  without any emitter knowing it exists. Adding the web client becomes a change
  to the transports, not to the spine.

  Writers are compared BY IDENTITY, not by class. Two connections whose writer
  objects are equal-but-distinct are two connections, and both must receive the
  frame; a set keyed on value would silently drop one.

  THE ENVELOPE. A notification is `{\"jsonrpc\":\"2.0\",\"method\":M,\"params\":P}` —
  no `:id`, because nothing is being answered. That is the same shape
  `grog.server`'s own `notify!` has always written, and it is what
  `clients/web/resources/public/grog-browser-api.js` parses. Kept here rather
  than imported so the hub stays dependency-free: it owns WHO gets the frame,
  and the shape of it is one line to keep in step.

  DEAD WRITERS ARE DROPPED, NOT RETRIED. A writer that throws is unregistered.
  Retrying would re-throw on every later broadcast, and what failed is a
  connection that is already gone — a browser that navigated away mid-push."
  (:require [cheshire.core :as json]))

(defn- write-frame!
  "One frame, one line, one flush. `locking` because a broadcast and a response
  can land on the same writer from different threads, and interleaved JSON is
  worse than a lost frame."
  [^java.io.Writer w obj]
  (locking w
    (.write w ^String (json/generate-string obj))
    (.write w "\n")
    (.flush w)))

(defn make-hub
  "A fresh hub: `{:add! :remove! :broadcast! :count}`.

  `add!` takes a writer and returns it, so a caller can write
  `(let [w (add! (sse-writer! ex))] ...)` and unregister in a `finally`.

  `broadcast!` takes a method and params, encodes ONE frame, and writes it to
  every writer. Returns the number of writers that survived — a caller that needs
  to know whether a fan-out actually reached anyone can ask, which is the only
  way to tell a working hub from a quiet one.

  `count` is for diagnostics and tests."
  []
  (let [!writers (atom #{})]
    {:add!       (fn [w] (swap! !writers conj w) w)
     :remove!    (fn [w] (swap! !writers disj w) w)
     :count      #(count @!writers)
     :broadcast! (fn [method params]
                   ;; ONE frame, encoded once, written to many.
                   (let [frame {:jsonrpc "2.0" :method method :params params}]
                     (doseq [w @!writers]
                       (try (write-frame! w frame)
                            (catch Throwable _
                              (swap! !writers disj w))))
                     (count @!writers)))}))