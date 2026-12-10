;; Does the auth gate fire, called directly (no HTTP)? Run:
;;   clojure -M scripts/auth-gate-probe.clj
;;
;; WHY THIS EXISTS. The HTTP-level test kept dying with a connection reset, which
;; told me nothing about whether AUTH works. This calls handle-request directly
;; with *conn-token* bound, so a failure here is a gate failure and nothing else.
(ns auth-gate-probe
  (:require [grog.server]
            [grog.hub :as hub]))

(def handle-request @#'grog.server/handle-request)
;; `#'grog.server/*conn-token*` yields the var, but `def` of it copies the VALUE
;; into this namespace and makes a non-dynamic var — which `binding` refuses.
;; Reach the var by name at binding time instead.
(defn- bind-token!
  "Bind grog.server's *conn-token* for the duration of `f`."
  [token f]
  (binding [grog.server/*conn-token* token] (f)))

(let [hub (hub/make-hub)
      questions (atom {})]

  ;; A helper: one call, return what the spine sent back.
  (let [call! (fn [required frame]
                (let [sent (atom nil)]
                  (bind-token! required
                    #(handle-request (fn [o] (reset! sent o))
                                     (:broadcast! hub) questions frame))
                  @sent))]

    ;; 1. NO token presented, spine REQUIRES one -> must refuse.
    (let [r (call! "required-tok"
                   {:jsonrpc "2.0" :id 1 :method "server.hello" :params {}})]
      (println "1 no token, required   ->" (pr-str r))
      (println "  REFUSED?" (boolean (get-in r [:error :code]))))

    ;; 2. WRONG token -> must refuse.
    (let [r (call! "required-tok"
                   {:jsonrpc "2.0" :id 2 :method "server.hello"
                    :params {} :token "wrong"})]
      (println "2 wrong token          ->" (pr-str r))
      (println "  REFUSED?" (boolean (get-in r [:error :code]))))

    ;; 3. CORRECT token -> must be admitted.
    (let [r (call! "required-tok"
                   {:jsonrpc "2.0" :id 3 :method "server.hello"
                    :params {} :token "required-tok"})]
      (println "3 correct token        ->" (pr-str r))
      (println "  ADMITTED?" (nil? (:error r))))

    ;; 4. session.list unauthenticated -> must NOT return data.
    (let [r (call! "required-tok"
                   {:jsonrpc "2.0" :id 4 :method "session.list" :params {}})]
      (println "4 session.list no auth ->" (pr-str r))
      (println "  NO DATA LEAKED?" (nil? (:result r))))

    ;; 5. NO token required (the Unix-socket case) -> admitted.
    (let [r (call! nil
                   {:jsonrpc "2.0" :id 5 :method "server.hello" :params {}})]
      (println "5 no token required    ->" (pr-str r))
      (println "  ADMITTED?" (nil? (:error r))))))

(shutdown-agents)