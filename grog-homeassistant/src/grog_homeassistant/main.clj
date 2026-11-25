(ns grog-homeassistant.main
  "grog-homeassistant — an MCP server (over stdio) exposing the Home Assistant
  REST API.

  Home Assistant is a LOCAL, self-hosted service: it speaks its own REST API, its
  own WebSocket API, and (since 2025.x) an MCP server of its own. This server
  talks the REST API — the one interface that needs no browser OAuth dance and no
  third-party npm package, and the one whose credential is a plain long-lived
  access token.

  Why not HA's own MCP server (`Settings > System > AI`, `/api/mcp`)? It is the
  right long-term answer, and it is NOT what this is. It authenticates by OAuth in
  a browser, and it must be enabled and configured on the box; a client that
  cannot drive an OAuth flow needs a bridge in front of it anyway. This server is
  the other direction: an MCP *server* over the plain REST API.

  INSTANCES. Several Home Assistant instances can be configured, and the model can
  only ever name one of the pre-configured instance *names* — never a URL.

    ~/.config/grog/homeassistant.edn
      {:config \"~/.config/grog/homeassistant-instances.edn\"}  → load an instances file
      {:url ... :token-secret ...}                             → single \"default\" instance

  where the instances file is EDN (legacy JSON also accepted):

    {:instances [
        {:name \"home\", :url \"http://192.168.2.6\",
         :token-secret \"HA_TOKEN\",
         :allow-write false}]}

  * `:url` is the HA *base* URL. Note that Home Assistant OS serves the frontend
    AND the API on port 80 — `http://homeassistant.local:8123` is the container
    port, and on HAOS the same thing is reachable at `http://<host>` with no port.
    Both work when the API is published there; whatever you put here is what is
    called.
  * `:token-secret` names an ACCOUNT in grog's secret store — the token itself is
    NEVER in this file. Set it with `/secret set HA_TOKEN <value>` (OS keyring
    only — never a file). This server reads the store ITSELF rather than
    receiving the value in its environment: everything in an MCP server's env map
    is written verbatim into the generated ECA config, so an env-injected token
    would sit on disk in cleartext. That is also why the token cannot be a
    `${ENV}` reference here.
  * A missing secret THROWS, naming the instance + account + the exact fix. It
    never calls HA unauthenticated, which would fail later as an opaque 401.
  * `:allow-write` (default FALSE) is the per-instance write switch. With it
    false, `call_service` — the only mutating action — is refused BEFORE Home
    Assistant is called. Everything else is read-only.
  * With MORE THAN ONE instance configured, every call must name one with the
    `instance` argument — there is no \"first configured\" fallback, so a bare call
    can never silently hit the wrong house. With exactly one instance the name is
    optional (it is unambiguous).

  ${ENV} / ${ENV:-default} interpolation is honored for `:url` only — never for a
  credential.

  Tools (one per action, named `homeassistant_<verb>`, so the model never has to
  pick an action out of an enum):

    homeassistant_list_instances
    homeassistant_use_instance
    homeassistant_get_config      — HA version, location, time zone, unit system
    homeassistant_list_entities   — entity ids, filterable by domain / search
    homeassistant_get_state       — full state + attributes for one or more entities
    homeassistant_get_states      — many states, filterable
    homeassistant_list_services   — domains and their services
    homeassistant_call_service    — WRITE: turn things on, set things, trigger

  A model sees the tools as `grog-mcp__<tool>` (the single grog-mcp process
  serves every server's tools)."

  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clj-http.client :as http])
  (:import [com.github.javakeyring Keyring]
           [io.modelcontextprotocol.server.transport StdioServerTransportProvider]
           [io.modelcontextprotocol.server McpServer]
           [io.modelcontextprotocol.server McpServerFeatures$AsyncToolSpecification]
           [io.modelcontextprotocol.spec
            McpSchema$ServerCapabilities McpSchema$Tool McpSchema$CallToolResult
            McpSchema$TextContent]
           [java.net URI URLEncoder]
           [java.net.http HttpClient WebSocket WebSocket$Listener]
           [java.nio CharBuffer]
           [java.time Duration]
           [reactor.core.publisher Mono]
           [com.fasterxml.jackson.databind ObjectMapper]))

(set! *warn-on-reflection* true)

;; --- configuration ----------------------------------------------------------

(def ^{:private true} config*
  "Atom holding {:instances [..] :by-name {name inst}}; populated at startup."
  (atom nil))

(def ^{:private true} current*
  "Atom holding the name of the currently selected instance (nil = the only one)."
  (atom nil))

(def ^{:private true} auth*
  "Atom map instance-name -> {:url :token} (token cache). Tokens are held here
  only internally; they never appear in a tool result."
  (atom {}))

(defn- interp
  "Interpolate `${ENV}` / `${ENV:-default}` references in string fields from the
  process environment."
  [v]
  (if (string? v)
    (str/replace v #"\$\{([^}]+)\}"
                 (fn [[_ spec]]
                   (let [[var-name default-val] (str/split spec #":-" 2)]
                     (or (System/getenv var-name) default-val ""))))
    v))

(defn- normalize-url [url]
  (str/replace (str url) #"/+$" ""))

(defn- reject-inline-token!
  "Refuse an instance that still carries an inline credential (`:token`, a literal
  or `${ENV}`) or a `:token-file`.

  Both are store-free escape hatches. Ignoring them would surface as an
  unauthorized request — which reads like a bad token rather than a config that
  needs migrating — so say so."
  [^String path name i]
  (let [legacy (cond (contains? i :token) :token
                     (contains? i :token-file) :token-file)]
    (when legacy
      (let [acct (str "HA_" (str/upper-case name) "_TOKEN")]
        (throw (ex-info (str "Instance '" name "' in " path " sets `" legacy "`, which is NO "
                             "longer supported — a token must live in grog's secret store and be "
                             "named here, never written in the config file (or via `${ENV}`). Fix:  "
                             "/secret set " acct " <value>   then use  :token-secret "
                             (pr-str acct) "  (or the shared account HA_TOKEN).")
                        {:path path :instance name :account acct}))))))

;; --- secrets ----------------------------------------------------------------
;; The token lives in grog's secret store, not in the instances file. Read the OS
;; keyring directly — the pattern grog-gitlab and grog-search already use —
;; rather than receiving it through the process env: everything in an MCP
;; server's env map is written VERBATIM into ~/.config/grog/sessions/<project>.json,
;; so an env-injected credential ends up in cleartext on disk.
;;
;; (This is also why grog's own MCP wiring cannot hand the token over as an env
;; var, and why `bash -lc 'secret-tool …'` was the wrong shape for it: the token
;; is resolved HERE, in the server, at the moment a tool needs it.)

(def ^:private ^String keyring-service "grog")
(def ^:private ^String default-token-account "HA_TOKEN")
(def ^:private keyring-read-timeout-ms 4000)

(defn- keyring-secret
  "Read `account` from the OS keyring (service \"grog\"). Time-bounded: without a
  working Secret Service / D-Bus (SSH, containers) `Keyring/create` can block
  forever. nil when absent, unsupported, or timed out."
  ^String [^String account]
  (when-not (str/blank? (str account))
    (let [f (future
              (try
                (with-open [^Keyring kr (Keyring/create)]
                  (some-> (.getPassword kr keyring-service (str account))
                          str str/trim not-empty))
                (catch Throwable _ nil)))
          v (deref f keyring-read-timeout-ms ::timeout)]
      (when-not (= ::timeout v) v))))

(defn- instance-token
  "Resolve the access token for `inst` from grog's secret store: the account named
  by the instance's `:token-secret`, else the shared `HA_TOKEN` account.

  Throws — naming the instance, the account and the fix — rather than calling HA
  unauthenticated, which would return an opaque 401 that reads like a bad URL."
  ^String [inst]
  (let [acct (or (some-> (:token-secret inst) str str/trim not-empty)
                 default-token-account)]
    (or (keyring-secret acct)
        (throw (ex-info (str "Instance '" (:name inst) "' has no Home Assistant token: nothing is "
                             "stored for account '" acct "' in the OS keyring (service '"
                             keyring-service "'). Mint one in Home Assistant under Profile > "
                             "Security > Long-lived access tokens, then:  /secret set " acct " <value>")
                        {:instance (:name inst) :account acct})))))

(defn- instance-auth!
  "Resolve the auth for `inst` lazily (cached) and return {:url :token :name}.
  The raw token is kept only in the internal `auth*` cache — never returned to
  the model."
  [inst]
  (let [name (:name inst)]
    (if-let [c (get @auth* name)]
      c
      (let [c {:url (:url inst) :token (instance-token inst) :name name}]
        (swap! auth* assoc name c)
        c))))

;; --- config loading ---------------------------------------------------------

(defn- home-dir
  "The user's home directory, preferring the JVM property over HOME. Under
  Windows Git-Bash/MSYS, HOME is an MSYS path like `/c/Users/…`, which Java
  cannot open; the property is the real one."
  ^String []
  (str (or (System/getProperty "user.home")
           (System/getenv "HOME")
           ".")))

(defn- config-home-dir
  "grog's config home: $GROG_CONFIG_HOME, else $XDG_CONFIG_HOME/grog, else
  ~/.config/grog. Mirrors grog.platform/config-home-dir, so the files are found
  even on a relocated config home."
  ^String []
  (or (some-> (System/getenv "GROG_CONFIG_HOME") str str/trim not-empty)
      (if-let [xdg (some-> (System/getenv "XDG_CONFIG_HOME") str str/trim not-empty)]
        (str xdg "/grog")
        (str (home-dir) "/.config/grog"))))

(defn- config-file ^java.io.File []
  (io/file (config-home-dir) "homeassistant.edn"))

(defn- load-config-file!
  "Load ~/.config/grog/homeassistant.edn. Returns {} when missing (normal — the
  default instances file is used) or when it fails to parse."
  []
  (let [^java.io.File f (config-file)]
    (if (.exists f)
      (try (edn/read-string (slurp f))
           (catch Exception e (binding [*out* *err*]
                                (println "homeassistant config load error:" (.getMessage e))) {}))
      {})))

(defn- instance-maps
  "Normalize a raw instances vector. `path` is used only for error messages."
  [^String path insts]
  (mapv (fn [i]
          (let [name (str (or (:name i) "default"))
                _    (reject-inline-token! path name i)
                url  (normalize-url
                      (interp (or (:url i)
                                  (throw (ex-info (str "instance '" name "' missing :url") {})))))]
            {:name name
             :url url
             ;; the secret-store ACCOUNT NAME, not the token itself
             :token-secret (some-> (:token-secret i) str str/trim not-empty)
             :allow-write (boolean (:allow-write i))}))
        insts))

(defn- read-instances-data!
  "Instances from an ALREADY-PARSED config map (`{:instances [...]}`). Returns
  nil when it carries no sequential `:instances`, so the caller can fall through
  to the next config shape."
  [^String path data]
  (let [raw-insts (get-in data [:instances])]
    (when (sequential? raw-insts)
      (when (seq raw-insts)
        (instance-maps path (vec raw-insts))))))

(defn- read-instances-file!
  "Load instances from the config file at `path`. Accepts EDN (the current grog
  writer format) or legacy JSON. Returns a vector of instance maps with
  :name / :url / :token-secret. `${ENV}` / `${ENV:-default}` references in
  string fields are interpolated for `:url` only — an inline `:token` /
  `:token-file` is REFUSED."
  [path]
  (let [raw (slurp (java.io.File. path))
        data (try
               (edn/read-string {:eof nil} raw)
               (catch Exception _
                 (json/read-str raw :key-fn keyword)))
        raw-insts (get-in data [:instances])
        insts (if (sequential? raw-insts) (vec raw-insts) [])]
    (when-not (seq insts)
      (throw (ex-info (str "Home Assistant instances file contains no instances: " path) {:path path})))
    (instance-maps path insts)))

(defn- load-config!
  "Populate `config*` from ~/.config/grog/homeassistant.edn. Three shapes, in
  order:

      {:instances [ {...} ... ]}     → the instances are IN this file
      {:config \"path\"}              → load that instances file
      {:url ... :token-secret ...}   → single \"default\" instance

    An inline `:instances` vector is accepted because that is the shape grog-odoo
    and grog-gitlab document for their instances files, and putting one small
    instance list in the primary file is the obvious thing to try — answering it
    with \"no such file\" would be a puzzle, not a message. If the file is
    missing or carries none of these, the default instances file
    ~/.config/grog/homeassistant-instances.edn is used."
  []
  (let [cfg (load-config-file!)
        instances
        (or
         ;; 1. instances inline in homeassistant.edn
         (read-instances-data! (.getPath (config-file)) cfg)

         ;; 2. a single instance in homeassistant.edn
         (when (and (not (:config cfg))
                    (or (:url cfg) (:token cfg) (:token-file cfg) (:token-secret cfg)))
           (let [_ (reject-inline-token! (.getPath (config-file)) "default" cfg)]
             (when (str/blank? (str (:url cfg)))
               (throw (ex-info (str "homeassistant.edn single-instance config is missing :url") {})))
             [{:name "default"
               :url (normalize-url (interp (:url cfg)))
               :token-secret (some-> (:token-secret cfg) str str/trim not-empty)
               :allow-write (boolean (:allow-write cfg))}]))

         ;; 3. an instances file named by :config, or the documented default
         (let [cfg-file (not-empty (str/trim (str (or (:config cfg)
                                                     "~/.config/grog/homeassistant-instances.edn"))))
               cfg-file (str/replace-first cfg-file #"^~(?=/|$)" (home-dir))]
           (read-instances-file! cfg-file)))
        by-name (into {} (map (fn [i] [(:name i) i])) instances)]
    (when-not (seq instances)
      (throw (ex-info "No Home Assistant instances configured. Add :instances (or :config, or :url/:token-secret) to ~/.config/grog/homeassistant.edn." {})))
    (reset! config* {:instances instances :by-name by-name})
    (reset! current* nil)
    @config*))

(defn- instance-names []
  (mapv :name (:instances @config*)))

(defn- active-instance
  "The instance for THIS call.

  With more than one instance configured the caller MUST name it (or select one
  with homeassistant_use_instance): there is no 'first configured' fallback,
  because a bare call would silently hit whichever house happened to be listed
  first. With exactly one instance it is unambiguous."
  [a]
  (let [{:keys [instances by-name]} @config*
        want (or (some-> (:instance a) str str/trim not-empty)
                 @current*)]
    (cond
      want
      (or (get by-name want)
          (throw (ex-info (str "Unknown Home Assistant instance '" want "'. Available: "
                               (str/join ", " (map :name instances))) {})))

      (= 1 (count instances))
      (first instances)

      :else
      (throw (ex-info (str "This grog has " (count instances)
                           " Home Assistant instances configured, so every call must name one "
                           "explicitly with the `instance` argument (or select one first with "
                           "homeassistant_use_instance). Available: "
                           (str/join ", " (map :name instances)))
                      {:instances (map :name instances)})))))

;; --- HTTP -------------------------------------------------------------------

(defn- conn-timeout-ms []
  (long (or (:connect-timeout-ms (load-config-file!)) 15000)))

(defn- api-url ^String [inst tail]
  (str (:url (instance-auth! inst)) tail))

(defn- auth-map [inst]
  {"Authorization" (str "Bearer " (:token (instance-auth! inst)))
   "Content-Type" "application/json"})

(defn- body-preview [resp limit]
  (let [b (:body resp)]
    (when (string? b) (if (<= (count b) limit) b (subs b 0 limit)))))

(defn- assert-2xx! [method url resp]
  (when-not (<= 200 (:status resp) 299)
    (throw (ex-info (str "Home Assistant " (name method) " " url " — HTTP " (:status resp))
                    {:http-status (:status resp) :url url :body-preview (body-preview resp 500)}))))

(defn- api-get
  "GET an API tail on `inst`, asserting 2xx, returning the parsed body."
  [inst tail]
  (let [url (api-url inst tail)
        resp (http/get url {:headers (auth-map inst)
                            :throw-exceptions false
                            :accept :json
                            :conn-timeout-ms (conn-timeout-ms)
                            :socket-timeout 20000})]
    (assert-2xx! :GET url resp)
    (try (json/read-str (str (:body resp)) :key-fn keyword)
         (catch Exception _ (:body resp)))))

(defn- api-post
  "POST to an API tail on `inst`, asserting 2xx, returning the parsed body."
  [inst tail payload]
  (let [url (api-url inst tail)
        resp (http/post url {:headers (auth-map inst)
                             :body (json/write-str payload)
                             :content-type :json
                             :accept :json
                             :throw-exceptions false
                             :conn-timeout-ms (conn-timeout-ms)
                             :socket-timeout 20000})]
    (assert-2xx! :POST url resp)
    (try (json/read-str (str (:body resp)) :key-fn keyword)
         (catch Exception _ (:body resp)))))

(defn- url-encode ^String [s]
  (-> (URLEncoder/encode (str s) "UTF-8")
      (str/replace "+" "%20")))

;; --- websocket transport ----------------------------------------------------
;; Some things Home Assistant exposes ONLY over its websocket API — the entity and
;; device REGISTRIES above all. They have no REST equivalent, so a REST-only
;; server cannot rename an entity, move it to an area, or even list the registry.
;; This is that transport: connect, authenticate, send ONE command, await the
;; result frame, close.
;;
;; The JDK ships a client (java.net.http.WebSocket, Java 11+), so this adds NO
;; dependency. The HA protocol is a short handshake:
;;
;;   <- {"type":"auth_required"}
;;   -> {"type":"auth","access_token":"…"}
;;   <- {"type":"auth_ok"}
;;   -> {"id":1,"type":"config/entity_registry/update", … }
;;   <- {"id":1,"type":"result","success":true,"result":{…}}
;;
;; A refusal arrives as success=false with Home Assistant's own error message,
;; which is raised as-is ("Entity not found", "Unauthorized") rather than being
;; flattened into a timeout. The token is never echoed into any result.

(def ^:private ws-timeout-ms 15000)

(defn- ws-url
  "The websocket URL for `inst`: http(s) -> ws(s), same host and port, path
  /api/websocket. HAOS serves it on the same port as the REST API."
  ^String [inst]
  (let [u (str (:url (instance-auth! inst)))
        u (str/replace u #"(?i)^http" "ws")]
    (str (str/replace u #"/+$" "") "/api/websocket")))

(defn- put!
  "Offer a decoded frame to the queue, ignoring interruption."
  [^java.util.concurrent.LinkedBlockingQueue q v]
  (try (.offer q v) (catch Throwable _ nil)))

(defn- ws-listener
  "A WebSocket.Listener that decodes each text frame into a map and puts it on
  the queue `q`. Partial frames are accumulated because the JDK may deliver one
  message across several onText calls."
  [^java.util.concurrent.LinkedBlockingQueue q]
  (let [sb (StringBuilder.)]
    (reify WebSocket$Listener
      (onOpen [_ ws] (.request ws 1) nil)
      (onText [_ ws data last]
        (.append sb ^CharSequence data)
        (when last
          (let [txt (str sb)]
            (.setLength sb 0)
            (put! q (try (json/read-str txt :key-fn keyword)
                         (catch Exception _
                           {:type "unparseable" :raw (subs txt 0 (min 300 (count txt)))})))))
        (.request ws 1)
        nil)
      (onError [_ _ws err] (put! q {:type "ws-error" :error (str err)}) nil)
      (onClose [_ _ws code _reason] (put! q {:type "ws-closed" :code code}) nil))))

(defn- take-frame!
  "Poll `q` for up to `ms`; nil when nothing arrives."
  [^java.util.concurrent.LinkedBlockingQueue q ms]
  (.poll q (long ms) java.util.concurrent.TimeUnit/MILLISECONDS))

(defn- ws-await
  "Block until a frame arrives, up to `wait-ms`, raising on transport errors."
  [^java.util.concurrent.LinkedBlockingQueue q wait-ms url]
  (loop [deadline (+ (System/currentTimeMillis) (long wait-ms))]
    (let [remaining (- deadline (System/currentTimeMillis))]
      (when (pos? remaining)
        (let [f (take-frame! q (min remaining 2000))]
          (cond
            (nil? f) (recur deadline)
            (= "ws-error" (:type f))
            (throw (ex-info (str "Websocket error talking to " url ": " (:error f))
                            {:url url}))
            (= "ws-closed" (:type f))
            (throw (ex-info (str "Websocket closed before a reply (code " (:code f) ")")
                            {:url url}))
            :else f))))))

(defn- ws-call
  "Authenticate to `inst` and run ONE websocket command, returning its `result`.

  `command` is the frame minus its id. A refusal frame, a rejected token and a
  timeout each throw, naming Home Assistant's own message where there is one."
  [inst command]
  (let [token (str (:token (instance-auth! inst)))
        url (ws-url inst)
        q (java.util.concurrent.LinkedBlockingQueue.)
        client (-> (HttpClient/newBuilder)
                   (.connectTimeout (Duration/ofMillis (long ws-timeout-ms)))
                   (.build))
        to (Duration/ofMillis (long ws-timeout-ms))
        builder (.connectTimeout (.newWebSocketBuilder client) to)
        ws (try
             (.join (.buildAsync builder (URI/create url) (ws-listener q)))
             (catch Throwable t
               (throw (ex-info (str "Cannot open the Home Assistant websocket at " url
                                    " — " (or (.getMessage t) (str (class t))))
                               {:url url}))))]
    (try
      (let [hello (or (ws-await q ws-timeout-ms url)
                      (throw (ex-info (str "No auth_required from " url) {:url url})))]
        (when-not (= "auth_required" (:type hello))
          (throw (ex-info (str "Unexpected first frame from " url ": " (:type hello))
                          {:url url})))
        (.join (.sendText ^WebSocket ws (json/write-str {:type "auth"
                                                        :access_token token}) true))
        (let [authed (or (ws-await q ws-timeout-ms url)
                         (throw (ex-info "No websocket auth response" {:url url})))]
          (when-not (= "auth_ok" (:type authed))
            (throw (ex-info (str "Home Assistant rejected the token over the websocket "
                                 "(" (:type authed) ") — an entity-registry write also "
                                 "needs an OWNER/ADMIN token.")
                            {:url url :type (:type authed)})))
          (.join (.sendText ^WebSocket ws (json/write-str (assoc command :id 1)) true))
          (let [f (or (ws-await q ws-timeout-ms url)
                      (throw (ex-info (str "No websocket reply to '" (:type command)
                                           "' within " ws-timeout-ms " ms")
                                      {:url url :command (:type command)})))]
            (cond
              (true? (:success f)) (:result f)
              (false? (:success f))
              (let [e (:error f)]
                (throw (ex-info (str "Home Assistant refused '" (:type command) "': "
                                     (:message e) " (code " (:code e) ")")
                                {:url url :command (:type command) :error e})))
              :else
              (throw (ex-info (str "Unexpected reply to '" (:type command) "': "
                                   (:type f))
                              {:url url :frame f}))))))
      (finally
        (try (.join (.sendClose ^WebSocket ws WebSocket/NORMAL_CLOSURE "done"))
             (catch Throwable _))
        (try (.abort ^WebSocket ws) (catch Throwable _))))))

;; --- helpers ---------------------------------------------------------------

(defn- ok [data] (json/write-str data))

(defn- kargs
  "Normalize MCP tool-argument keys to keywords (they arrive STRING-keyed).

  Both branches are load-bearing:

  * `instance? java.util.Map` — the SDK deserializes the JSON `arguments` object
    into a Jackson `LinkedHashMap`, which Clojure's `map?` REJECTS (it tests
    IPersistentMap). Without it every tool saw `{}` and answered 'entity_id is
    required' to a caller that had sent one.
  * `(keyword (name k))` for an ALREADY-keyword key — `name` of a keyword drops
    its namespace, then `keyword` re-adds the name as a NAMESPACE, so
    `:entity_id` came back as `::entity_id` (i.e. `:entity_id/entity_id`) and a
    caller that passed a Clojure map was silently emptied. Normalize the keyword
    case separately."
  [m]
  (letfn [(->kw [k]
            (cond
              (keyword? k) k
              (string? k) (keyword k)
              :else (keyword (str k))))]
    (cond
      (nil? m) {}
      (instance? java.util.Map m)
      (into {} (map (fn [[k v]] [(->kw k) v])) m)
      (string? m) (try (kargs (json/read-str m)) (catch Exception _ {}))
      :else {})))

(defn- as-list [x]
  (cond (nil? x) []
        (sequential? x) (vec x)
        :else [x]))

(defn- limit-of [a dflt]
  (let [n (:limit a)]
    (if (and (number? n) (pos? n))
      (long (min 500 n))
      dflt)))

(defn- matches-search?
  "True when `q` is absent/blank, or appears in the entity id or its friendly
  name (case-insensitive)."
  [state q]
  (let [needle (some-> q str str/trim str/lower-case not-empty)
        fid (some-> (:entity_id state) str str/lower-case)
        fname (some-> (:attributes state) :friendly_name str str/lower-case)]
    (or (nil? needle)
        (and fid (str/includes? fid needle))
        (and fname (str/includes? fname needle)))))

(defn- domain-of [state]
  (let [eid (str (:entity_id state))
        i (str/index-of eid ".")]
    (when i (subs eid 0 i))))

(defn- filter-states [states a]
  (let [domain (some-> (:domain a) str str/trim not-empty)
        q (:q a)]
    (->> states
         (filter (fn [s] (or (nil? domain) (= domain (domain-of s)))))
         (filter (fn [s] (matches-search? s q)))
         vec)))

(defn- brief-state
  "A compact row for listing: id, state, friendly name."
  [s]
  {:entity_id (:entity_id s)
   :state (:state s)
   :name (get-in s [:attributes :friendly_name])
   :last_changed (:last_changed s)})

(defn- service-domain-filter
  "HA returns [{:domain .. :services {svc {:name .. :description ..}}}]. Reduce
  the service map to a sorted vector of service names."
  [d]
  {:domain (:domain d)
   :services (vec (sort (keys (or (:services d) {}))))})

;; --- tools ------------------------------------------------------------------

(defn- instance-prop
  "The `instance` tool argument: an enum of the configured names, so the model
  cannot invent an endpoint."
  [names]
  {:type :string
   :enum names
   :description (str "Which configured Home Assistant instance to act on. REQUIRED when more than "
                     "one is configured. Available: " (str/join ", " names))})

(defn t-get-config [a]
  (let [inst (active-instance a)
        c (api-get inst "/api/config")]
    (ok {:instance (:name inst)
         :url (:url inst)
         :version (:version c)
         :location_name (:location_name c)
         :time_zone (:time_zone c)
         :unit_system (:unit_system c)
         :component_count (count (:components c))
         :state (:state c)
         :internal_url (:internal_url c)
         :external_url (:external_url c)})))

(defn t-list-entities [a]
  (let [inst (active-instance a)
        states (api-get inst "/api/states")
        rows (->> (filter-states (as-list states) a)
                  (take (limit-of a 200))
                  (mapv brief-state))]
    (ok {:instance (:name inst) :count (count rows) :entities rows})))

(defn t-get-states [a]
  (let [inst (active-instance a)
        states (api-get inst "/api/states")
        rows (->> (filter-states (as-list states) a)
                  (take (limit-of a 50))
                  vec)]
    (ok {:instance (:name inst) :count (count rows) :states rows})))

(defn t-get-state [a]
  (let [inst (active-instance a)
        ids (as-list (:entity_id a))]
    (when-not (seq ids)
      (throw (ex-info "entity_id is required — a single id or a list of them" {})))
    (if (= 1 (count ids))
      (ok (api-get inst (str "/api/states/" (url-encode (first ids)))))
      (ok {:instance (:name inst)
           :states (mapv (fn [id] (api-get inst (str "/api/states/" (url-encode id)))) ids)}))))

(defn t-list-services [a]
  (let [inst (active-instance a)
        domain (some-> (:domain a) str str/trim not-empty)
        doms (as-list (api-get inst "/api/services"))
        rows (->> doms
                  (filter (fn [d] (or (nil? domain) (= domain (:domain d)))))
                  (mapv service-domain-filter))]
    (ok {:instance (:name inst)
         :count (count rows)
         :domains rows})))

(defn t-call-service [a]
  (let [inst (active-instance a)
        domain (some-> (:domain a) str str/trim not-empty)
        service (some-> (:service a) str str/trim not-empty)
        _ (when-not domain (throw (ex-info "domain is required, e.g. light" {})))
        _ (when-not service (throw (ex-info "service is required, e.g. turn_on" {})))
        _ (when-not (:allow-write inst)
            (throw (ex-info (str "Instance '" (:name inst) "' is configured read-only "
                                 "(:allow-write false), so call_service is refused. Set "
                                 ":allow-write true on that instance to permit it.")
                            {:instance (:name inst) :allow-write false})))
        payload (let [sd (kargs (:service_data a))]
                  (if (:entity_id a)
                    (assoc sd :entity_id (:entity_id a))
                    sd))
        changed (as-list (api-post inst (str "/api/services/" domain "/" service) payload))]
    (ok {:instance (:name inst)
         :called (str domain "." service)
         :changed_count (count changed)
         :changed (mapv brief-state changed)})))

(defn t-list-instances [_]
  (let [{:keys [instances]} @config*
        rows (mapv (fn [i] {:name (:name i) :url (:url i) :allow-write (:allow-write i)})
                   instances)]
    (ok {:instances rows
         :instance-required (> (count instances) 1)})))

(defn t-use-instance [a]
  (let [{:keys [by-name instances]} @config*
        name (some-> (:instance a) str str/trim not-empty)]
    (when-not name
      (throw (ex-info (str "instance is required. Available: "
                           (str/join ", " (map :name instances))) {})))
    (if-let [inst (get by-name name)]
      (do (reset! current* name)
          (instance-auth! inst)            ; warm the token cache (throws if absent)
          (ok {:instance name :url (:url inst) :selected true}))
      (throw (ex-info (str "Unknown Home Assistant instance '" name "'. Available: "
                           (str/join ", " (map :name instances))) {})))))

;; --- entity registry (websocket only) ---------------------------------------
;; The entity REGISTRY is not exposed over REST at all: /api/states is the STATE
;; machine (what an entity currently is), while the registry is the metadata that
;; says what it is CALLED, which area it lives in, and whether it is hidden or
;; disabled. Renaming an entity or moving it to an area is a registry write, so
;; it can only be done here, over the websocket.

(defn- assert-writable!
  "The SAME gate call_service honours, named per action so the refusal says what
  was refused rather than only which switch is off."
  [inst what]
  (when-not (:allow-write inst)
    (throw (ex-info (str "Instance '" (:name inst) "' is configured read-only "
                         "(:allow-write false), so " what " is refused. Set "
                         ":allow-write true on that instance to permit it.")
                    {:instance (:name inst) :allow-write false}))))

(defn- registry-summary [e]
  {:entity_id (:entity_id e)
   :name (:name e)
   :original_name (:original_name e)
   :platform (:platform e)
   :device_id (:device_id e)
   :area_id (:area_id e)
   :icon (:icon e)
   :disabled_by (:disabled_by e)
   :hidden_by (:hidden_by e)
   :entity_category (:entity_category e)})

(defn- registry-match?
  "`q` absent/blank, or appearing in the entity id, its name or its original
  name (case-insensitive). `domain` restricts to one domain."
  [e a]
  (let [needle (some-> (:q a) str str/trim str/lower-case not-empty)
        dom (some-> (:domain a) str str/trim not-empty)
        eid (some-> (:entity_id e) str str/lower-case)
        nm (some-> (:name e) str str/lower-case)
        onm (some-> (:original_name e) str str/lower-case)
        eid-dom (when eid (first (str/split eid #"\." 2)))]
    (and (or (nil? dom) (= dom eid-dom))
         (or (nil? needle)
             (and eid (str/includes? eid needle))
             (and nm (str/includes? nm needle))
             (and onm (str/includes? onm needle)))))) 

(defn t-list-registry [a]
  (let [inst (active-instance a)
        ids (as-list (:entity_id a))
        entries (if (seq ids)
                  (as-list (ws-call inst {:type "config/entity_registry/get_entries"
                                          :entity_ids (vec ids)}))
                  (as-list (ws-call inst {:type "config/entity_registry/list"})))
        rows (->> entries
                  (filter #(registry-match? % a))
                  (take (limit-of a 200))
                  (mapv registry-summary))]
    (ok {:instance (:name inst) :count (count rows) :entities rows})))

(defn t-get-registry [a]
  (let [inst (active-instance a)
        ids (as-list (:entity_id a))]
    (when-not (seq ids)
      (throw (ex-info "entity_id is required — one id or a list of them" {})))
    (ok {:instance (:name inst)
         :entries (mapv (fn [id]
                          (registry-summary
                            (ws-call inst {:type "config/entity_registry/get"
                                           :entity_id (str id)})))
                        ids)})))

(defn t-update-entity [a]
  (let [inst (active-instance a)
        entity-id (some-> (:entity_id a) str str/trim not-empty)
        _ (when-not entity-id
            (throw (ex-info "entity_id is required, e.g. light.wled_2" {})))
        _ (assert-writable! inst "updating an entity in the registry")
        ;; A registry write. `name` is the DISPLAY name and leaves entity_id
        ;; untouched — that is what a rename should be. `new_entity_id` DOES
        ;; re-slug the entity_id and breaks every automation pointing at the old
        ;; one, so it only ever happens when a caller asks for it by name.
        changes (cond-> {}
                  (contains? a :name) (assoc :name (:name a))
                  (contains? a :icon) (assoc :icon (:icon a))
                  (contains? a :area_id) (assoc :area_id (:area_id a))
                  (contains? a :aliases) (assoc :aliases (as-list (:aliases a)))
                  (contains? a :hidden_by) (assoc :hidden_by (:hidden_by a))
                  (contains? a :disabled_by) (assoc :disabled_by (:disabled_by a))
                  (contains? a :new_entity_id) (assoc :new_entity_id (:new_entity_id a)))
        _ (when (empty? changes)
            (throw (ex-info (str "Nothing to change. Pass at least one of: name, "
                                 "icon, area_id, aliases, hidden_by, disabled_by, "
                                 "new_entity_id.")
                            {:entity_id entity-id})))
        res (ws-call inst (assoc changes
                                :type "config/entity_registry/update"
                                :entity_id entity-id))]
    (ok {:instance (:name inst)
         :updated true
         :entity_id entity-id
         :changed (vec (map name (keys changes)))
         :before (select-keys (:old_entity_entry res) [:entity_id :name :area_id :icon])
         :after (registry-summary (:entity_entry res))})))

(defn- wrap-args
  "Return `spec` with its :fn wrapped so incoming arguments are keywordized.

  This is the ONE seam both entry points share: this server's own `tool` wrapper
  (standalone `clojure -M:mcp`) and the bundle's `grog_mcp.main/tool` (where
  `requiring-resolve` calls `build-tools` directly). Applying it here means the
  two cannot drift — grog-gitlab learned this the hard way, and without it every
  tool under the bundle saw `{}` and answered \"entity_id is required\" to a
  caller that had sent one."
  [{tool-fn :fn :as spec}]
  (assoc spec :fn (fn [a] (tool-fn (kargs a)))))

(defn build-tools
  "Build the full tool list. Reads the current config once so the `instance` enum
  reflects exactly the pre-configured instances.

  Loads the config HERE if nothing has yet: the bundle (`grog_mcp.main`) calls
  this fn directly through `requiring-resolve` and never runs this server's
  `-main`/`mcp-server` — the only other place `load-config!` is called. Without
  this guard the tools come back with an EMPTY instance list. Everything is
  wrapped with `wrap-args` for the same reason."
  []
  (when (nil? @config*) (load-config!))
  (let [{:keys [instances]} @config*
        names (mapv :name instances)
        multi? (> (count instances) 1)
        inst-prop (instance-prop names)
        req (fn [ks] (if multi? (vec (conj ks "instance")) (vec ks)))]
    (mapv wrap-args
     [{:name "homeassistant_list_instances"
      :description (str "List the pre-configured Home Assistant instances. Returns name/URL/allow-write "
                        "(never the token). "
                        (when multi? (str "This grog has " (count instances)
                                          " instances, so every other homeassistant_* call must pass "
                                          "`instance` explicitly.")))
      :schema (json/write-str {:type :object :properties {} :required []})
      :fn t-list-instances}

     {:name "homeassistant_use_instance"
      :description (str "Select which pre-configured Home Assistant instance subsequent calls use "
                        "when they omit `instance`. You can ONLY pick one of these names; arbitrary "
                        "endpoints are not allowed. Available: " (str/join ", " names))
      :schema (json/write-str {:type :object
                               :properties {:instance inst-prop}
                               :required ["instance"]})
      :fn t-use-instance}

     {:name "homeassistant_get_config"
      :description "Home Assistant core config: version, location name, time zone, unit system, and the internal/external URL it advertises."
      :schema (json/write-str {:type :object
                               :properties (cond-> {} multi? (assoc :instance inst-prop))
                               :required (if multi? ["instance"] [])})
      :fn t-get-config}

     {:name "homeassistant_list_entities"
      :description "List entity ids with their current state and friendly name. Filter by `domain` (e.g. light, sensor, switch) and/or a free-text `q` matched against the entity id and its friendly name."
      :schema (json/write-str {:type :object
                               :properties (cond-> {:domain {:type :string
                                                             :description "Entity domain, e.g. light / sensor / switch / climate."}
                                                    :q {:type :string
                                                        :description "Free text matched against entity_id and friendly name."}
                                                    :limit {:type :integer
                                                            :description "Max rows (default 200, cap 500)."}}
                                           multi? (assoc :instance inst-prop))
                               :required (if multi? ["instance"] [])})
      :fn t-list-entities}

     {:name "homeassistant_get_states"
      :description "Full state objects (attributes included) for many entities, filterable by `domain` and a free-text `q`. Use homeassistant_get_state when you already know the entity id."
      :schema (json/write-str {:type :object
                               :properties (cond-> {:domain {:type :string}
                                                    :q {:type :string}
                                                    :limit {:type :integer
                                                            :description "Max rows (default 50, cap 500)."}}
                                           multi? (assoc :instance inst-prop))
                               :required (if multi? ["instance"] [])})
      :fn t-get-states}

     {:name "homeassistant_get_state"
      :description "Full state + attributes for one entity id, or for a list of them. This is the call to use once you know what you want (e.g. light.wled, sensor.living_room_temperature)."
      :schema (json/write-str {:type :object
                               :properties (cond-> {:entity_id {:anyOf [{:type :string}
                                                                       {:type :array
                                                                        :items {:type :string}}]
                                                                :description "One entity id, or a list of them."}}
                                           multi? (assoc :instance inst-prop))
                               :required (req ["entity_id"])})
      :fn t-get-state}

     {:name "homeassistant_list_services"
      :description "List Home Assistant service domains and the service names each offers (what homeassistant_call_service can invoke). Filter to one `domain` when you know it."
      :schema (json/write-str {:type :object
                               :properties (cond-> {:domain {:type :string
                                                             :description "Restrict to this domain, e.g. light."}}
                                           multi? (assoc :instance inst-prop))
                               :required (if multi? ["instance"] [])})
      :fn t-list-services}

     {:name "homeassistant_update_entity"
      :description (str "WRITE: update an entity's REGISTRY entry — this is how you RENAME an "
                        "entity. `name` sets the display name and leaves the entity_id alone "
                        "(light.wled_2 stays light.wled_2), which is what a rename should be. "
                        "Also sets `icon`, `area_id`, `aliases`, `hidden_by`, `disabled_by`. "
                        "`new_entity_id` RE-SLUGS the entity_id and breaks automations — pass "
                        "it only when you truly mean to change the id. Registry writes exist "
                        "ONLY over the websocket API. Refused unless the instance has "
                        ":allow-write true, and the token must belong to an admin/owner.")
      :schema (json/write-str {:type :object
                               :properties (cond-> {:entity_id {:type :string
                                                               :description "The entity to update, e.g. light.wled_2 (unchanged by this call unless new_entity_id is given)."}
                                                    :name {:type :string
                                                           :description "New DISPLAY name, e.g. Stair Lights. Leaves entity_id untouched."}
                                                    :icon {:type :string
                                                           :description "MDI icon, e.g. mdi:stairs."}
                                                    :area_id {:type :string
                                                              :description "Area id to move the entity into."}
                                                    :aliases {:anyOf [{:type :string}
                                                                      {:type :array :items {:type :string}}]
                                                              :description "Spoken/assistant aliases."}
                                                    :hidden_by {:type :string
                                                                :description "Usually \"user\" to hide, or null to unhide."}
                                                    :disabled_by {:type :string
                                                                  :description "Usually \"user\" to disable, or null to enable."}
                                                    :new_entity_id {:type :string
                                                                    :description "DANGER: changes the entity_id itself (re-slugs). Breaks references."}}
                                           multi? (assoc :instance inst-prop))
                               :required (req ["entity_id"])})
      :fn t-update-entity}

     {:name "homeassistant_list_registry"
      :description "List entity-REGISTRY entries: the metadata layer (display name, original_name, area, icon, hidden/disabled) that /api/states does NOT carry. Filter by `domain` or free-text `q`; pass `entity_id` for specific entries. Use this to find an entity's current display name before renaming it."
      :schema (json/write-str {:type :object
                               :properties (cond-> {:domain {:type :string
                                                             :description "Restrict to one domain, e.g. light."}
                                                    :q {:type :string
                                                        :description "Free text matched against entity_id, name and original_name."}
                                                    :entity_id {:anyOf [{:type :string}
                                                                        {:type :array :items {:type :string}}]
                                                                :description "Exact entry/entries instead of the whole list."}
                                                    :limit {:type :integer
                                                            :description "Max rows (default 200, cap 500)."}}
                                           multi? (assoc :instance inst-prop))
                               :required (if multi? ["instance"] [])})
      :fn t-list-registry}

     {:name "homeassistant_get_registry"
      :description "Full registry metadata for one entity id, or a list of them — display name, original_name, platform, device_id, area_id, icon, entity_category, hidden/disabled. Errors with Home Assistant's own message when an id is unknown."
      :schema (json/write-str {:type :object
                               :properties (cond-> {:entity_id {:anyOf [{:type :string}
                                                                       {:type :array
                                                                        :items {:type :string}}]
                                                                :description "One entity id, or a list of them."}}
                                           multi? (assoc :instance inst-prop))
                               :required (req ["entity_id"])})
      :fn t-get-registry}

     {:name "homeassistant_call_service"
      :description "WRITE: call a Home Assistant service — light.turn_on, switch.toggle, climate.set_temperature, script.turn_on, and so on. Refused unless the configured instance has :allow-write true. Returns the entities whose state changed."
      :schema (json/write-str {:type :object
                               :properties (cond-> {:domain {:type :string
                                                             :description "Service domain, e.g. light."}
                                                    :service {:type :string
                                                              :description "Service name, e.g. turn_on."}
                                                    :entity_id {:anyOf [{:type :string}
                                                                        {:type :array
                                                                         :items {:type :string}}]
                                                                :description "Target entity id(s)."}
                                                    :service_data {:type :object
                                                                   :description "Extra service data, e.g. {brightness: 128} or {temperature: 68}."}}
                                           multi? (assoc :instance inst-prop))
                               :required (req ["domain" "service"])})
      :fn t-call-service}])))

;; --- MCP server wiring (same pattern as the other grog-* servers) ------------

(defn- text-content ^McpSchema$TextContent [^String s] (McpSchema$TextContent. s))
(defn- text-result ^McpSchema$CallToolResult [^String s] (McpSchema$CallToolResult. [(text-content s)] false))
(defn- error-result ^McpSchema$CallToolResult [^String s] (McpSchema$CallToolResult. [(text-content s)] true))

(defn- error-detail
  "The most useful detail from `t`, and NEVER an empty string (a blank value is
  truthy in `or`, which yields 'Error executing tool x: ' with nothing after)."
  ^String [t]
  (or (not-empty (str (:message (ex-data t))))
      (not-empty (str (.getMessage t)))
      (str (class t))))

(defn- tool
  [{:keys [name description schema fn]}]
  (McpServerFeatures$AsyncToolSpecification.
    (McpSchema$Tool. name description schema)
    (reify java.util.function.BiFunction
      (apply [_ _exchange arguments]
        (Mono/create
          (reify java.util.function.Consumer
            (accept [_ sink]
              (try
                (.success sink (text-result (fn (kargs arguments))))
                (catch Throwable t
                  (.success sink (error-result (str "Error executing tool " name ": "
                                                    (error-detail t)))))))))))))

(defn mcp-server []
  (load-config!)
  (let [transport-provider (StdioServerTransportProvider. (ObjectMapper.))
        server (-> (McpServer/async transport-provider)
                   (.serverInfo "grog-homeassistant" "0.1.0")
                   (.capabilities (-> (McpSchema$ServerCapabilities/builder) (.tools true) (.build)))
                   (.build))]
    (doseq [t (build-tools)]
      (-> (.addTool server (tool t)) (.subscribe)))
    server))

(defn -main [& _args]
  (mcp-server)
  (loop [] (Thread/sleep 1000) (recur)))
