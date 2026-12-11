(ns grog.endpoint
  "WHERE THE SPINE LISTENS, and how a client proves it may talk to it.

  THE PROBLEM THIS SOLVES. The spine has always been able to run as a daemon
  (`GROG_SERVER_DAEMON=1`), but nothing could FIND it reliably or prove it was
  the right one: the only discovery was a hard-coded TCP port, the bind default
  was `0.0.0.0` with no authentication at all, and the desktop client had no
  path that preferred an existing spine to spawning its own. So'standing up the
  spine on its own' was possible and useless.

  This namespace is the single answer to two questions, used by BOTH sides:

    1. WHERE do I connect?  -> `endpoint` / `default-socket-path` / `port`
    2. MAY I?               -> `token` / `authorized?`

  and it publishes them as one RENDEZVOUS FILE in the config home
  (`endpoints/default.json`), so a client does not have to guess which of the
  transports a running spine actually bound, or on what port.

  THAT FILE IS **JSON**, not EDN, and that is not a style choice. Its readers are
  clients in other languages — the Electron main process reads it with
  `JSON.parse`, and a future Slack bot or a shell script will too. The first
  version wrote EDN (grog is a Clojure program; `pr-str` is the obvious thing),
  and the client's very first `JSON.parse` on it threw — a rendezvous file two
  halves of one product cannot both read. JSON is the format both sides already
  speak on the wire, so it is the format they agree on here.

  SECURITY POSTURE, deliberately chosen. A standing spine is a long-lived
  process holding API keys and a full toolbelt (shell, files, git) — so:

    * the TCP bind defaults to LOOPBACK (`127.0.0.1`), not `0.0.0.0`. Reaching
      it from another machine is now an explicit act (`GROG_SERVER_BIND=0.0.0.0`
      or `:server :bind`), not an accident of a shipped default.
    * every TCP connection must present a TOKEN, minted by the spine at startup
      and published in the rendezvous file (owner-only permissions). There is no
      unauthenticated TCP path any more — 'internal network, no auth' was an
      honest description of a hole.
    * the Unix-domain socket needs no token: the filesystem IS the credential,
      mode 0600, and on Linux/Windows the socket path lives under
      `$XDG_RUNTIME_DIR` (0700). A token here would be a header on a door that is
      already locked, and it would break the one-client-per-process simplicity
      that makes `grog.server` an NDJSON endpoint rather than a protocol.

  A token is compared with `MessageDigest.isEqual` (constant-time) and is
  accepted on the JSON-RPC frame as `:token`, so a request line is
  self-authenticating and a replayed/incorrect token fails closed."
  (:require [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io File)
           (java.lang ProcessHandle)
           (java.net InetAddress)
           (java.nio.file Files LinkOption Path StandardCopyOption)
           (java.nio.file.attribute PosixFilePermission PosixFilePermissions)
           (java.security MessageDigest SecureRandom)
           (java.util Base64)))

(def ^:private token-bytes 32)

(defn- config-home ^File []
  (try
    (or (some-> (System/getenv "GROG_CONFIG_HOME") not-empty io/file)
        (some-> (System/getenv "XDG_CONFIG_HOME") not-empty (io/file "grog"))
        (io/file (System/getProperty "user.home") ".config" "grog"))
    (catch Throwable _ (io/file ".grog"))))

(defn- runtime-dir
  "The directory a Unix-domain socket may live in and still be safe: it must be
  private to this user. `$XDG_RUNTIME_DIR` is 0700 by contract; the temp dir is
  not, so a socket put there would be reachable by every user on the box."
  ^File []
  (let [xdg (some-> (System/getenv "XDG_RUNTIME_DIR") not-empty)]
    (if xdg
      (io/file xdg)
      ;; no XDG: fall back to the config home (0700) rather than /tmp
      (config-home))))

(defn user-name ^String []
  (or (some-> (System/getenv "USER") not-empty)
      (some-> (System/getenv "USERNAME") not-empty)
      (str/replace (str (System/getProperty "user.name")) #"[^A-Za-z0-9_.-]" "_")
      "user"))

(defn default-socket-path
  "The rendezvous path for the Unix-domain socket. `GROG_SERVER_SOCKET` wins."

  ^String []
  (or (some-> (System/getenv "GROG_SERVER_SOCKET") not-empty)
      (.getPath (io/file (runtime-dir) (str "grog-" (user-name) ".sock")))))

(defn port []
  (long (or (some-> (System/getenv "GROG_SERVER_PORT") str/trim parse-long)
            (try (get-in (require 'grog.config) [:server :tcp-port]) (catch Throwable _ nil))
            9640)))

(defn bind-address
  "TCP interface. LOOPBACK by default — see the ns docstring: a standing spine
  with a full toolbelt must not be reachable from the network because nobody
  said otherwise."
  ^String []
  (or (some-> (System/getenv "GROG_SERVER_BIND") not-empty)
      (try (some-> (get-in (require 'grog.config) [:server :bind]) not-empty))
      "127.0.0.1"))

(defn static-token
  "A token CHOSEN BY THE OPERATOR, or nil to have one minted per start.

  This exists because of an asymmetry that made the remote case unusable:
  `clients/web/src/main/main.js` has always read `GROG_SERVER_TOKEN` to present
  on a remote attach, but nothing on the SPINE side ever read it — the token was
  unconditionally `random-token`, minted at startup and published only to the
  local rendezvous file (0600). So widening the bind for a second machine left a
  client that could never satisfy the check: it had no way to learn the secret,
  and `authorized?` fails closed on an empty one.

  Deliberately NOT the default, and deliberately a loopback-only convenience.
  A fixed secret is worse than a per-start random token on a reachable bind
  (it outlives the process, and it can be committed), so:

    * nil (unset)  -> `random-token`, the normal local case;
    * set, bind is LOOPBACK -> honoured, with a warning: fine, and useful for a
      systemd unit that must survive restarts with a stable secret;
    * set, bind is NOT loopback -> honoured, but loudly warned, because that is
      the combination where a stale secret is a door left open. There is still
      no TLS here — SSH port-forwarding remains the recommendation for
      crossing machines (`doc/session-persistence.md` §6.4.5)."
  ^String []
  (some-> (System/getenv "GROG_SERVER_TOKEN") str/trim not-empty))

(defn loopback? [^String h]
  (contains? #{"127.0.0.1" "localhost" "::1" "[::1]"} (str/lower-case (str h))))

;; --- the token --------------------------------------------------------------

(defn random-token
  "A fresh 256-bit token, base64url — URL/file/JSON safe with no escaping."
  ^String []
  (let [b (byte-array token-bytes)]
    (.nextBytes (SecureRandom.) b)
    (.encodeToString (Base64/getUrlEncoder) b)))

(defn authorized?
  "Constant-time comparison of a presented token against the expected one. A nil
  or blank `expected` is NOT 'no auth required' — it is a bug, and it fails
  closed, because the alternative is a forgotten token turning into an open
  port."
  [expected presented]
  (boolean
   (and (string? expected) (seq expected)
        (string? presented)
        (MessageDigest/isEqual (.getBytes ^String expected "UTF-8")
                               (.getBytes ^String presented "UTF-8")))))

;; --- the rendezvous file ----------------------------------------------------

(defn rendezvous-file ^File []
  (io/file (config-home) "endpoints" "default.json"))

(defn- chmod!
  "Best effort 0600/0700. Windows has no POSIX modes and `PosixFilePermissions`
  throws there, so a failure is silent — on Windows the profile directory's ACL
  is the boundary and is the user's own."
  [^File f mode]
  (try
    (Files/setPosixFilePermissions (.toPath f)
                                   (PosixFilePermissions/fromString mode))
    (catch Throwable _ nil)))

(defn write-rendezvous!
  "Publish how to reach this spine. Written atomically and 0600: it carries a
  bearer token."
  [m]
  (let [^File f (rendezvous-file)]
    (try
      (.mkdirs (.getParentFile f))
      (let [p (assoc m :pid (.pid (ProcessHandle/current))
                     :user (user-name)
                     :since (System/currentTimeMillis)
                     :grog-version (try ((requiring-resolve 'grog.version/version))
                                        (catch Throwable _ nil)))
            tmp (io/file (.getParentFile f) "default.json.tmp")]
        ;; JSON — see the ns docstring: the readers are not Clojure.
        (spit tmp (json/generate-string
                   (into {} (map (fn [[k v]] [(name k) v]) p)))
              :encoding "UTF-8")
        (chmod! tmp "rw-------")
        (Files/move (.toPath tmp) (.toPath f)
                    (into-array java.nio.file.CopyOption
                                [StandardCopyOption/REPLACE_EXISTING
                                 StandardCopyOption/ATOMIC_MOVE]))
        (chmod! f "rw-------")
        p)
      (catch Throwable e
        ;; NOT fatal: a client can still reach us on the default paths. But say
        ;; so, because 'the client cannot find the spine' is otherwise a mystery.
        (.println System/err (str "[grog-endpoint] could not write rendezvous file: "
                                  (.getMessage e)))
        (assoc m :write-failed (str (.getMessage e)))))))

(defn read-rendezvous
  "The published endpoint, or nil when there is none (or it is unreadable).

  Reads JSON, and ALSO tolerates EDN: a file written by an older spine is still
  a true statement about where that spine is listening, so a client mid-upgrade
  should still find it. Keywordised, so callers use `:socket`/`:port`."
  []
  (try
    (let [^File f (rendezvous-file)]
      (when (.exists f)
        (let [raw (slurp f :encoding "UTF-8")
              m (try (json/parse-string raw true)
                     (catch Throwable _ (edn/read-string raw)))]
          (when (map? m) m))))
    (catch Throwable _ nil)))

(defn remove-rendezvous!
  "Delete the rendezvous file if it is OURS — a second spine shutting down must
  not un-publish a running one."
  []
  (try
    (let [^File f (rendezvous-file)
          m (read-rendezvous)]
      (when (and m (= (long (or (:pid m) -1)) (.pid (ProcessHandle/current))))
        (io/delete-file f true)
        true))
    (catch Throwable _ nil)))

(defn whereami
  "One line naming the transport this spine bound, for the log."
  [socket-path tcp?]
  (str (when socket-path (str "unix " socket-path))
       (when (and socket-path tcp?) " + ")
       (when tcp? (str "tcp " (bind-address) ":" (port)))))