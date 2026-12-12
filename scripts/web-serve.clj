;; Run a spine WITH the web client served over HTTP — one process, one hub.
;;
;;   clojure -M scripts/web-serve.clj [--port N] [--host H] [--root DIR]
;;
;; ISOLATION. This is deliberately not the operator's running spine. GROG_CONFIG_HOME
;; moves the rendezvous file (`endpoints/default.json` is derived from the config
;; home) and GROG_SERVER_SOCKET moves the Unix socket, so a second instance cannot
;; publish over, un-publish, or attach to the first. GROG_SERVER_NO_TCP=1 skips the
;; TCP listener: the HTTP port is the surface here, and a second spine binding the
;; default TCP port would fight the first for it.
;;
;; The web server joins the SAME hub as the Unix/TCP/stdio transports, so a browser
;; tab and a desktop window are peers: both see every notification, and an approval
;; raised on one surface is answerable from either.
;;
;; Written as a top-level script, not a -main: that is how every other script in
;; this directory runs (`clojure -M scripts/foo.clj`).
(require '[clojure.string :as str]
         '[grog.client.loop :as loop-client]
         '[grog.client :as client]
         '[grog.web :as web]
         '[grog.endpoint :as endpoint])

(defn- arg
  "The value after `--name` on the command line, or nil."
  [name]
  (let [args (vec *command-line-args*)
        i (.indexOf args (str "--" name))]
    (when (and (not (neg? i)) (< (inc i) (count args)))
      (nth args (inc i)))))

;; stdout is not a transport here, but keep it off stdout anyway: a stray println
;; in a server process is how a log line ends up somewhere nobody looks for it.
(alter-var-root #'*out* (constantly *err*))
(client/set-impl! (loop-client/->LoopClient))

;; ISOLATION — CHECKED HERE, NOT CLAIMED HERE.
;;
;; This header documented GROG_CONFIG_HOME / GROG_SERVER_SOCKET / GROG_SERVER_NO_TCP
;; as the thing keeping a test spine away from the operator's running one. THE CODE
;; NEVER SET THEM. The comment was the only guard, and a comment is not a guard —
;; it made the isolation look implemented, so nobody checked. So a test spine ran
;; with the operator's config home, published to their rendezvous file, and fought
;; their TCP port. That is how one of these took down a live session.
;;
;; THEY CANNOT BE SET FROM INSIDE THIS PROCESS. There is no public JVM API for it
;; (the environment is fixed at launch) and every reader here — `endpoint/config-home`,
;; `endpoint/default-socket-path`, `server.clj`'s no-tcp? — calls `System/getenv`
;; directly. An earlier attempt at this fix wrote `(.setenv this k v)`, which does
;; not compile; the tool that wrote it refused the edit over the unbalanced bracket.
;;
;; So this script VERIFIES and REFUSES instead of silently defaulting. Use the
;; wrapper, which sets the environment where it can actually be set — the launcher:
;;
;;     clojure -M scripts/web-serve-isolated.clj --port 8124
;;
;; or by hand:
;;
;;     GROG_CONFIG_HOME=$HOME/.grog-web-serve \
;;     GROG_SERVER_SOCKET=$HOME/.grog-web-serve/grog.sock \
;;     GROG_SERVER_NO_TCP=1 \
;;       clojure -M scripts/web-serve.clj --port 8124
;;
;; Refusing beats defaulting. A spine that quietly picked a private config home would
;; come up healthy and be invisible to the operator's client — a quieter failure than
;; the collision this replaces.
(let [missing (keep (fn [k] (when (str/blank? (System/getenv k)) k))
                     ["GROG_CONFIG_HOME" "GROG_SERVER_SOCKET" "GROG_SERVER_NO_TCP"])
      ;; The operator's real config home, derived the same way `endpoint/config-home`
      ;; derives it, so the message names what they would actually have damaged.
      real-home (or (some-> (System/getenv "XDG_CONFIG_HOME") str/trim not-empty
                            (str "/grog"))
                    (str (System/getProperty "user.home") "/.config/grog"))]
  (when (seq missing)
    (binding [*out* *err*]
      (println "[grog-web] REFUSING TO START: this spine is NOT isolated.")
      (println "[grog-web] missing:" (str/join ", " missing))
      (println "[grog-web] it would read and write" real-home
           "- the operator's live config home.")
      (println "[grog-web] where it could publish over that spine's rendezvous file,")
      (println "[grog-web] un-publish it, or fight it for the default TCP port.")
      (println "[grog-web] use scripts/web-serve-isolated.clj, or set them:")
      (println "[grog-web]   GROG_CONFIG_HOME=$HOME/.grog-web-serve")
      (println "[grog-web]   GROG_SERVER_SOCKET=$HOME/.grog-web-serve/grog.sock")
      (println "[grog-web]   GROG_SERVER_NO_TCP=1")
      (println "[grog-web]   clojure -M scripts/web-serve.clj ...")
      (flush))
    (System/exit 3))
  ;; Say where this spine actually lives. Nobody should have to infer it.
  (println (str "[grog-web] config home  " (System/getenv "GROG_CONFIG_HOME")))
  (println (str "[grog-web] socket       " (System/getenv "GROG_SERVER_SOCKET")))
  (println (str "[grog-web] tcp listener "
                (if (= "1" (System/getenv "GROG_SERVER_NO_TCP"))
                  "off (HTTP is the only surface)"
                  "ON — will fight a running spine for the port"))))(let [host (or (arg "host") "127.0.0.1")
      root (or (arg "root") "clients/web/resources/public")
      port (some-> (arg "port") str str/trim)
      port (if (str/blank? port) 0 (Integer/parseInt port))
      ;; The token is what a browser frame must present. Minted per start, like
      ;; every other spine — and printed so the operator can reach it, because a
      ;; browser cannot read the 0600 rendezvous file on the server's filesystem.
      token (or (endpoint/static-token) (endpoint/random-token))]

  (when-not (= "127.0.0.1" host)
    (println "[grog-web] WARNING: binding" host "- this spine holds API keys"
             "and a shell. Loopback is the safe default for a reason."))

  ;; ONE questions registry, shared with the HTTP layer on purpose: an approval is
  ;; then answerable from whichever surface the question appeared on.
  (let [questions (atom {})
        srv (web/start! root host port token questions)
        p (web/port-of srv)
        url (str "http://" host ":" p)]
    ;; Build each line with `str`, NOT a multi-arg `println`: println puts a space
    ;; between EVERY argument, which would print `http:// 127.0.0.1 : 35017` — a URL
    ;; with spaces in it that nobody can paste.
    (println (str "[grog-web] serving " root))
    (println (str "[grog-web] web     " url))
    ;; PRINT THE TOKEN. It has to reach the operator's browser somehow, so the
    ;; operator's terminal is the delivery channel — the same trade the rendezvous
    ;; file makes, with a human instead of a local client.
    (println (str "[grog-web] token   " token))
    (println (str "[grog-web] open    " url "/?token=" token))
    (flush)
    ;; Block forever; the process dies with Ctrl-C or its parent.
    @(future (Thread/sleep Long/MAX_VALUE))))