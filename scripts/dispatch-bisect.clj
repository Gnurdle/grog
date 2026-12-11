(ns dispatch-bisect
  "Bisect the dispatch failure. Run: clojure -M scripts/dispatch-bisect.clj

  A bare JDK server with three contexts works. grog.web's start! does not. This
  builds the SAME shape up one piece at a time and finds which addition breaks it."
  (:require [clojure.string :as str]
            [grog.web :as web])
  (:import (com.sun.net.httpserver HttpServer HttpHandler)
           (java.net InetSocketAddress)
           (java.util.concurrent Executors)))

(defn- probe
  "Start a server built by `build`, make one GET, report the byte count."
  [label build]
  (let [srv (build)
        port (.getPort (.getAddress srv))]
    (.start srv)
    (let [s (java.net.Socket. "127.0.0.1" port)
          out (.getOutputStream s)
          in (.getInputStream s)]
      (.write out (.getBytes "GET / HTTP/1.0\r\nHost: h\r\n\r\n" "UTF-8"))
      (.flush out)
      (.setSoTimeout s 3000)
      (try
        (let [b (.readNBytes in 200)]
          (println (format "%-38s %4d bytes" label (count b))))
        (catch Exception e
          (println (format "%-38s ERROR %s" label (.getClass e))))))
    (.stop ^HttpServer srv 0)))

(defn- handler-with-body [text]
  (reify HttpHandler
    (handle [_ ex]
      (let [b (.getBytes text "UTF-8")
            o (.getResponseBody ex)]
        (.sendResponseHeaders ex 200 (alength b))
        (.write o b)
        (.flush o)
        (.close o)))))

(println "--- building up ---")

;; 1. Nothing: a bare server, no contexts.
(probe "bare, no contexts"
  (fn [] (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)))

;; 2. One context.
(probe "one context /"
  (fn []
    (let [srv (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
      (.createContext srv "/" (handler-with-body "one"))
      srv)))

;; 3. Virtual-thread executor, one context.
(probe "virtual executor + one context"
  (fn []
    (let [srv (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
      (.setExecutor srv (Executors/newVirtualThreadPerTaskExecutor))
      (.createContext srv "/" (handler-with-body "vexec"))
      srv)))

;; 4. The /events context that BLOCKS (Thread/sleep MAX_VALUE) — the thing
;;    grog.web has and a simple probe does not.
(probe "blocking /events + / context"
  (fn []
    (let [srv (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
          exec (Executors/newVirtualThreadPerTaskExecutor)]
      (.setExecutor srv exec)
      (.createContext srv "/events"
        (reify HttpHandler
          (handle [_ ex]
            (try (Thread/sleep Long/MAX_VALUE)
                 (catch InterruptedException _ nil)))))
      (.createContext srv "/" (handler-with-body "block"))
      srv)))

;; 5. grog.web's own start! — which ALREADY calls .start internally, so the probe
;;    must not start it again.
(println "--- grog.web start! (already started internally) ---")
(let [srv-map (web/start! "clients/web/resources/public" "127.0.0.1" 0 "t" (atom {}))
      srv (::web/server srv-map)
      port (.getPort (.getAddress srv))]
  (println (str "server on port " port))
  (let [s (java.net.Socket. "127.0.0.1" port)
        out (.getOutputStream s)
        in (.getInputStream s)]
    (.write out (.getBytes "GET / HTTP/1.0\r\nHost: h\r\n\r\n" "UTF-8"))
    (.flush out)
    (.setSoTimeout s 3000)
    (try
      (let [b (.readNBytes in 200)]
        (println (format "%-38s %4d bytes" "grog.web start!" (count b)))
        (when (pos? (count b))
          (println "  first line:" (first (str/split-lines (String. b "UTF-8"))))))
      (catch Exception e
        (println (format "%-38s ERROR %s" "grog.web start!" (.getClass e))))))
  (.stop srv 0))

(shutdown-agents)