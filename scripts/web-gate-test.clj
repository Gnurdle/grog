;; Does the auth gate fire through the REAL HTTP path? Run:
;;   clojure -M scripts/web-gate-test.clj
;;
;; WHY THIS ONE EXISTS. `scripts/auth-gate-probe.clj` proved the gate by calling
;; handle-request directly — which does NOT exercise grog.web's binding. And the
;; first attempt at that binding used @#'grog.server/*conn-token*, which derefs to
;; the current VALUE (nil), so it bound nil and the gate still did not fire.
;;
;; This test drives the real server over HTTP, so it tests the binding too.
(ns web-gate-test
  (:require [clojure.string :as str] [grog.web :as web]))

(def failures (atom 0))
(defn check [label ok]
  (println (if ok "  ok   " "  FAIL ") label)
  (when-not ok (swap! failures inc)))

(defn- post!
  [url body]
  (let [c (java.net.http.HttpClient/newHttpClient)
        ;; CHAIN, and read the body with `.body` TAKING NO ARGUMENT. The handler
        ;; belongs on `.send`; passing one to `.body` too is not a valid overload,
        ;; and `^HttpResponse r r` rebound the name so `.body` resolved against
        ;; the wrong type. Both failures surfaced as a Charset cast from inside
        ;; the JDK, nowhere near the actual mistake.
        rb (-> (java.net.http.HttpRequest/newBuilder (java.net.URI/create url))
               (.header "Content-Type" "application/json")
               (.POST (java.net.http.HttpRequest$BodyPublishers/ofString body)))
        resp (.send c (.build rb) (java.net.http.HttpResponse$BodyHandlers/ofString))]
    [(.statusCode resp) (.body resp)]))

(let [token "gate-test-token"
      srv (web/start! "clients/web/resources/public" "127.0.0.1" 0 token (atom {}))
      port (web/port-of srv)
      url (str "http://127.0.0.1:" port "/rpc")]
  (println (str "server on port " port))

  ;; A frame with the token and wire version — the shape the browser sends.
  (let [good (str "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"recents\","
                  "\"params\":{},\"token\":\"" token "\",\"wire\":1}")
        [s1 b1] (post! url good)]
    (println "  with token    -> status" s1 "body" (subs (or b1 "") 0 (min 90 (count (or b1 "")))))
    (check "a valid request is ANSWERED (not empty, not reset)"
           (and (= 200 s1) (some? b1) (not (str/blank? b1))))
    (check "the answer is JSON-RPC" (str/includes? (or b1 "") "jsonrpc"))
    ;; Admitted means no auth error.
    (check "valid token -> no auth refusal"
           (not (str/includes? (or b1 "") "unauthorized"))))

  ;; No token: MUST be refused. This is the check that found the hole.
  (let [no-token (str "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"recents\","
                      "\"params\":{},\"wire\":1}")
        [s2 b2] (post! url no-token)]
    (println "  no token      -> status" s2 "body" (subs (or b2 "") 0 (min 90 (count (or b2 "")))))
    (check "no token -> REFUSED" (str/includes? (or b2 "") "unauthorized"))
    ;; And no data.
    (check "no token -> no data leaked"
           (not (str/includes? (or b2 "") "\"result\""))))

  ;; Wrong token: MUST be refused.
  (let [bad (str "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"recents\","
                 "\"params\":{},\"token\":\"wrong\",\"wire\":1}")
        [_ b3] (post! url bad)]
    (check "wrong token -> REFUSED" (str/includes? (or b3 "") "unauthorized")))

  (.stop ^com.sun.net.httpserver.HttpServer (::web/server srv) 0)
  (println)
  (if (pos? @failures)
    (do (println (str "web-gate-test: FAILED - " @failures " check(s)")) (System/exit 1))
    (do (println "web-gate-test: all checks passed") (System/exit 0))))