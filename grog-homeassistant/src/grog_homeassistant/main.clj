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
           [java.net URLEncoder]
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
