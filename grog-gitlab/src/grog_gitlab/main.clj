(ns grog-gitlab.main
  "grog-gitlab — an MCP server (stdio) exposing the GitLab REST API.

  Co-opted from the (babashka) utility `/d/cms-aero/cms-devops/bbutils/gitlab.clj`
  that wraps a self-hosted GitLab instance. The source carries NO instance URL and
  NO token — both are personal config under ~/.config/grog.

  Multiple GitLab *instances* can be configured. The model can only ever select
  one of the pre-configured instance *names* (never a URL / endpoint). Each
  instance NAMES the store account that holds its token (`:token-secret`), and
  this server reads the value from grog's secret store. Tokens NEVER appear in
  tool output, in source, or in a config file.

  Config is file-based: ~/.config/grog/gitlab.edn
    {:config \"~/.config/grog/gitlab-instances.edn\"}  → load an instances file
    {:url ... :token-secret ...}                        → single \"default\" instance

  The token for an instance is resolved from the OS keyring by THIS SERVER:
    1. the account named by the instance's `:token-secret`, when it declares one
       (`:token-secret \"GITLAB_STAGE_TOKEN\"` ← `/secret set GITLAB_STAGE_TOKEN <value>`);
    2. otherwise the well-known account `GITLAB_TOKEN` (`/secret set GITLAB_TOKEN <value>`).
  Both live in the store. There is no `:token` literal, no `${ENV}` and no
  `:token-file` any more, so several instances can hold several distinct tokens
  without any of them reaching a config file or a child process env. (grog used  to inject `GROG_GITLAB_TOKEN`, but everything in an MCP child's env is written
  verbatim into the generated ECA config, so the token landed on disk in
  plaintext.)
  Tokens NEVER appear in tool output, in source, or in a config file.

  where the instances file is EDN:

    {:instances [
        {:name \"prod\", :url \"https://gitlab.example.com/api/v4\",
         :token-secret \"GITLAB_PROD_TOKEN\", :allow-write false},
        {:name \"stage\", :url \"https://stage.example.com/api/v4\",
         :token-secret \"GITLAB_STAGE_TOKEN\"}]}

  Single-instance fallback (when gitlab.edn has no :config and no :url), or the
  default instances file ~/.config/grog/gitlab-instances.edn is used.
  ${ENV} / ${ENV:-default} interpolation inside the instances file is honored for
  `:url` only — never for a credential.

  Auth is PRIVATE-TOKEN (resolved per instance — see above). Read tools are
  always available; the write tools (create_label, create_issue, update_issue,
  add_issue_note) are refused unless the instance declares `:allow-write true`,
  because this is a shared production instance. A model sees the tools as
  `grog-mcp__<tool>` (the single grog-mcp process serves every server's tools)."

  (:require [clojure.string :as str]
            [clojure.java.io :as io]
            [clojure.edn :as edn]
            [clojure.data.json :as json]
            [clj-http.client :as http])
  (:import [java.io File]
           [java.net URLEncoder]
           [com.github.javakeyring BackendNotSupportedException Keyring PasswordAccessException]
           [io.modelcontextprotocol.server.transport StdioServerTransportProvider]
           [io.modelcontextprotocol.server McpServer]
           [io.modelcontextprotocol.server McpServerFeatures$AsyncToolSpecification]
           [io.modelcontextprotocol.spec
            McpSchema$ServerCapabilities McpSchema$Tool McpSchema$CallToolResult
            McpSchema$TextContent]
           [reactor.core.publisher Mono]
           [com.fasterxml.jackson.databind ObjectMapper]))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Config (file-based, multi-instance, mirrors grog-odoo)
;; ---------------------------------------------------------------------------

(def ^{:private true} config*
  "Atom holding {:instances [..] :by-name {name inst}}; populated at startup."
  (atom nil))

(def ^{:private true} current*
  "Atom holding the name of the currently selected instance (nil = first)."
  (atom nil))

(def ^{:private true} auth*
  "Atom map instance-name -> {:url :token} (token cache). Tokens are held here
  only internally; they never appear in the maps returned to the model."
  (atom {}))

(defn- interp
  "Interpolate `${ENV}` / `${ENV:-default}` references in string fields from the
  process environment (so credentials can be injected per-process)."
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
  or `${ENV}`) or the legacy `:token-file`.

  Both were store-free escape hatches. Ignoring them would surface as an
  unauthorized request — which reads like a bad token rather than a config that
  needs migrating — so say so."
  [^String path name i]
  (let [legacy (cond (contains? i :token) :token
                     (contains? i :token-file) :token-file)]
    (when legacy
      (let [acct (str "GITLAB_" (str/upper-case name) "_TOKEN")]
        (throw (ex-info (str "Instance '" name "' in " path " sets `" legacy "`, which is NO "
                             "longer supported — a token must live in grog's secret store and be "
                             "named here, never written in the config file (or via `${ENV}`). Fix:  "
                             "/secret set " acct " <value>   then use  :token-secret "
                             (pr-str acct) "  (or use the shared account GITLAB_TOKEN).")
                        {:path path :instance name :account acct}))))))

(defn- gitlab-config-file ^File []
  (io/file (or (some-> (System/getenv "HOME") str not-empty) "~")
           ".config/grog/gitlab.edn"))

(defn- load-config-file!
  "Load ~/.config/grog/gitlab.edn. Returns {} when missing (normal — we fall back
  to the default instances file) or when it fails to parse."
  []
  (let [f (gitlab-config-file)]
    (if (.exists ^File f)
      (try (edn/read-string (slurp f))
           (catch Exception e (binding [*out* *err*] (println "gitlab config load error:" (.getMessage e))) {}))
      {})))

(defn- read-instances-file!
  "Load instances from the config file at `path`. Accepts EDN (the current grog
  writer format) or legacy JSON. Returns a vector of instance maps with
  :name / :url / :token-secret. `${ENV}` / `${ENV:-default}` references in string
  fields are interpolated from the process environment for `:url` only — an
  inline `:token` / `:token-file` is REFUSED."
  [path]
  (let [raw (slurp (java.io.File. path))
        data (try
               (edn/read-string {:eof nil} raw)
               (catch Exception _
                 (json/read-str raw :key-fn keyword)))
        raw-insts (get-in data [:instances])
        insts (if (sequential? raw-insts) (vec raw-insts) [])]
    (when-not (seq insts)
      (throw (ex-info (str "GitLab instances file contains no instances: " path) {:path path})))
    (mapv (fn [i]
            (let [name (str (or (:name i) "default"))
                  _    (reject-inline-token! path name i)
                  url  (normalize-url (interp (or (:url i) (throw (ex-info (str "instance '" name "' missing :url") {})))))]
              {:name name
               :url url
               ;; the secret-store ACCOUNT NAME, not the token itself
               :token-secret (some-> (:token-secret i) str str/trim not-empty)
               ;; the write switch travels WITH the instance map: a parser that
               ;; drops it makes `:allow-write true` in the config a silent
               ;; no-op, and every write is then refused for the wrong reason
               :allow-write (boolean (:allow-write i))}))
          insts)))

(defn- load-config!
  "Populate `config*` from ~/.config/grog/gitlab.edn:
      {:config \"path\"}                        → load that instances file
      {:url ... :token-secret ...}              → single \"default\" instance
    If gitlab.edn is missing or carries no :config/:url, the default instances
    file ~/.config/grog/gitlab-instances.edn is used. ${ENV} interpolation inside
    the instances file is still honored for `:url` — never for a credential."
  []
  (let [cfg (load-config-file!)
        home (or (System/getenv "HOME") (System/getProperty "user.home"))
        instances
        (cond
          (and (not (:config cfg))
               (or (:url cfg) (:token cfg) (:token-file cfg) (:token-secret cfg)))
          (let [_ (reject-inline-token! (.getPath (gitlab-config-file)) "default" cfg)
                missing (remove (fn [k] (not (str/blank? (str (get cfg k))))) [:url])]
            (when (seq missing)
              (throw (ex-info (str "gitlab.edn single-instance config is missing: "
                                   (str/join ", " (map name missing))) {})))
            [{:name "default"
              :url (normalize-url (interp (:url cfg)))
              :token-secret (some-> (:token-secret cfg) str str/trim not-empty)
              :allow-write (boolean (:allow-write cfg))}])

          :else
          (let [cfg-file (not-empty (str/trim (str (or (:config cfg) "~/.config/grog/gitlab-instances.edn"))))
                cfg-file (str/replace-first cfg-file #"^~(?=/|$)" home)]
            (read-instances-file! cfg-file)))
        by-name (into {} (map (fn [i] [(:name i) i])) instances)]
    (when-not (seq instances)
      (throw (ex-info "No GitLab instances configured. Add :config (or :url/:token-secret) to ~/.config/grog/gitlab.edn." {})))
    (reset! config* {:instances instances :by-name by-name})
    (reset! current* nil)
    @config*))

(defn- active-instance
  "Return the currently selected instance map. Only names present in the
  pre-configured allowlist can ever become current; anything else throws — the
  model cannot specify an endpoint directly."
  []
  (let [{:keys [instances by-name]} @config*
        name (or @current* (:name (first instances)))]
    (or (get by-name name)
        (throw (ex-info "No GitLab instance selected — call gitlab_use_instance first" {})))))

;; --- the token comes from the OS keyring -------------------------------------
;; Read HERE, not injected by grog as an env var. An env var is written into the
;; generated ECA config (`~/.config/grog/sessions/<project>.json`), so the token
;; would sit on disk in plaintext; `/secret set GITLAB_TOKEN <value>` keeps it in
;; the OS store only. Same shape as grog-search's Brave key.
(def ^:private service-id "grog")
(def ^:private gitlab-token-account "GITLAB_TOKEN")

;; Keyring/create can block forever without a working Secret Service / D-Bus
;; (headless session, SSH). Time-bound the read so a hung OS backend cannot
;; freeze the server's first tool call.
(defonce ^:private !keyring-unreachable (atom false))

(defn- fetch-secret-blocking! ^String [^String account]
  (with-open [^Keyring kr (Keyring/create)]
    (try
      (let [^String p (.getPassword kr service-id account)]
        (some-> p str str/trim not-empty))
      (catch PasswordAccessException _ nil))))

(defn- keyring-token
  "Read `account` from the OS keyring (service \"grog\"), or nil.

  The account is what the instance's `:token-secret` names; when an instance
  declares none, `instance-token` falls back to the shared `GITLAB_TOKEN`."
  ^String [^String account]
  (when-not @!keyring-unreachable
    (try
      (let [f (future
                (try
                  (fetch-secret-blocking! account)
                  (catch BackendNotSupportedException _ ::unsupported)
                  (catch Exception _ ::error)))
            v (deref f 4000 ::timeout)]
        (cond
          (= ::timeout v)
          (do (reset! !keyring-unreachable true)
              (binding [*out* *err*]
                (println "grog-gitlab: OS keyring did not respond within 4s; secret reads disabled for this process."))
              nil)
          (or (= ::unsupported v) (= ::error v)) nil
          :else v))
      (catch Exception _ nil))))

(defn- instance-token
  "Resolve the auth token for `inst` from grog's secret store: the account named
  by the instance's `:token-secret`, else the shared `GITLAB_TOKEN` account. Both
  are store lookups — there is no literal / `${ENV}` token and no token file.

  Throws rather than returning an empty token, so a missing credential reads as
  a missing credential instead of an unauthorized request."
  [inst]
  (let [acct (or (some-> (:token-secret inst) str str/trim not-empty)
                 gitlab-token-account)]
    (or (keyring-token acct)
        (throw (ex-info (str "Instance '" (:name inst) "' has no GitLab token: nothing is stored for "
                             "account '" acct "' in the OS keyring (service '" service-id "'). Set it "
                             "with:  /secret set " acct " <value>"
                             (if (= acct gitlab-token-account)
                               "  — or point this instance at its own account with :token-secret."
                               "."))
                        {:instance (:name inst) :account acct})))))

(defn- instance-auth!
  "Resolve the auth for `inst` lazily (cached) and return {:url :token}. The raw
  token is resolved via `instance-token` and kept only in the internal `auth*`
  cache — never returned to the model."
  [inst]
  (let [name (:name inst)]
    (if-let [c (get @auth* name)]
      c
      (let [token (instance-token inst)]
        (let [c {:url (:url inst) :token token :name name}]
          (swap! auth* assoc name c)
          c)))))

(defn- conn-timeout-ms []
  (long (or (:connect-timeout-ms (load-config-file!)) 15000)))

(defn- base-url []
  (or (:url (active-instance))
      (str "https://" (or (:host (load-config-file!)) "gitlab.example.com") "/api/v4")))

(defn- token []
  (:token (instance-auth! (active-instance))))

;; ---------------------------------------------------------------------------
;; Low-level HTTP (mirrors the babashka helpers; read-only)
;; ---------------------------------------------------------------------------

(defn- auth-map []
  {"PRIVATE-TOKEN" (token)})

(defn- url-encode ^String [s]
  (-> (URLEncoder/encode (str s) "UTF-8")
      (str/replace "+" "%20")))

(defn- api-url ^String [tail]
  (str (base-url) "/" tail))

(defn- body-preview [resp limit]
  (let [b (:body resp)]
    (when (string? b) (if (<= (count b) limit) b (subs b 0 limit)))))

(defn- assert-2xx! [method tail resp]
  (when-not (<= 200 (:status resp) 299)
    (throw (ex-info (str "GitLab " (name method) " " (api-url tail) " — HTTP " (:status resp))
                    {:http-status (:status resp) :url (api-url tail) :body-preview (body-preview resp 500)}))))

(defn- api-get
  "GET a GitLab API tail, asserting 2xx, returning the response.

  `:as :string` is required for pagination: clj-http parses a JSON body into
  keywords by default, and then `parse-body` re-reads the ALREADY-PARSED value
  as a string, so `json/read-str` throws on a map."
  [tail]
  (let [resp (http/get (api-url tail) {:headers (auth-map)
                                       :as :string
                                       :throw-exceptions false
                                       :conn-timeout-ms (conn-timeout-ms)})]
    (assert-2xx! :GET tail resp)
    resp))

(defn- parse-body
  "json-parse the :body into edn-style KEYWORD keys.

  `:key-fn keyword` is required, not decoration: `json/read-str` defaults to
  STRING keys, so every `(:labels issue)` / `(:state issue)` here reads nil
  against a string-keyed map. It fails silently — an all-nil result looks like
  'the project has no labels', not like a key mismatch."
  [resp]
  (-> resp :body (json/read-str :key-fn keyword)))

(defn- api-json
  "GET tail and return parsed JSON."
  [tail]
  (parse-body (api-get tail)))

;; --- WRITE ------------------------------------------------------------------
;; GitLab is a shared production instance, so a write needs a gate the model
;; cannot open from a tool argument: `:allow-write true` on the instance in
;; ~/.config/grog/gitlab.edn, exactly as grog-homeassistant does for
;; `call_service`. Default is read-only, so an unconfigured checkout can only
;; ever read.

(defn- writable-instance
  "The active instance, but only if it is declared writable. Throws otherwise, so
   a write can never fall through onto a read-only instance."
  [what]
  (let [inst (active-instance)]
    (when-not (:allow-write inst)
      (throw (ex-info (str "Instance '" (:name inst) "' is read-only (:allow-write false), so "
                           what " is refused. Set :allow-write true on that instance in "
                           "~/.config/grog/gitlab.edn to permit it.")
                      {:instance (:name inst) :allow-write false})))
    inst))

(defn- api-write
  "POST/PUT/DELETE a GitLab API tail, asserting 2xx and returning parsed JSON."
  [method tail params]
  (let [resp (http/request {:method method
                            :url (api-url tail)
                            :headers (auth-map)
                            :form-params (or params {})
                            :content-type :json
                            :accept :json
                            :throw-exceptions false
                            :conn-timeout-ms (conn-timeout-ms)})]
    (assert-2xx! method tail resp)
    (parse-body resp)))

(defn- add-arg
  "append ?k=v or &k=v to a url."
  [url arg]
  (str url (if (str/includes? url "?") \& \?) arg))

(defn- header [resp k]
  (let [hs (:headers resp)]
    (some (fn [[hk v]] (when (= (str/lower-case (name hk)) (str/lower-case k)) v)) hs)))

(defn- next-page
  "The next page number GitLab says exists, from the `x-next-page` header.

  This header is the ONLY safe signal. Guessing from `(= 100 (count got))` reads
  page 1 as 'there is more' even when it is the last page, and then the loop
  stops on the wrong condition; a caller that only ever fetched page 1 sees a
  TRUNCATED list that looks like a complete one. That is exactly how 356 issues
  read as the first page of them."
  [resp]
  (let [v (some-> (header resp "x-next-page") str str/trim not-empty)]
    (when v (parse-long (re-find #"\d+" v)))))

(defn- fetch-all
  "Eagerly paginate all pages of an endpoint; tail-fn is (fn [page] -> tail).

  Follows `x-next-page` and stops when it is absent — never by counting rows.
  A non-sequential body (a single resource) is returned as-is, not paginated."
  [tail-fn]
  (loop [page (long 1) acc []]
    (let [resp (api-get (tail-fn page))
          body (parse-body resp)
          acc  (if (sequential? body) (into acc body) body)]
      (if-let [n (next-page resp)]
        (recur (long n) acc)
        acc))))

;; ---------------------------------------------------------------------------
;; Tools
;; ---------------------------------------------------------------------------

(defn ts-resolve
  "Resolve a project name -> id, or pass through a numeric id. param is the raw arg."
  [raw]
  (let [s (str/trim (str raw))]
    (if (re-matches #"^\d+$" s)
      (Long/parseLong s)
      (:id (api-json (str "projects/" (url-encode s)))))))

;; --- projects & groups -----------------------------------------------------

(defn t-get-project [args]
  (let [p (str (:project args))]
    (api-json (str "projects/" (url-encode p)))))

(defn t-project-id
  "Best-effort: return the project id for name-or-id; used internally."
  [raw]
  (try (ts-resolve raw) (catch Exception _ (str raw))))

(defn t-list-group-projects [args]
  (let [g (str (:group args))]
    (fetch-all #(str "groups/" (url-encode g) "/projects?per_page=100&page=" %))))

(defn t-list-group
  [args]
  (let [g (str (:group args))]
    (api-json (str "groups/" (url-encode g)))))

(defn t-list-subgroups [args]
  (let [g (str (:group args))]
    (fetch-all #(str "groups/" (url-encode g) "/subgroups?per_page=100&page=" %))))

;; --- repository ------------------------------------------------------------

(defn t-file-exists [args]
  (let [pid (t-project-id (:project args))
        path (str (:path args))
        ref (or (:ref args) "master")
        resp (http/head (api-url (str "projects/" pid "/repository/files/" (url-encode path)))
                        {:headers (auth-map) :throw-exceptions false
                         :conn-timeout-ms (conn-timeout-ms)})
        st (:status resp)]
    (<= 200 st 299)))

(defn t-get-file [args]
  (let [pid (t-project-id (:project args))
        path (str (:path args))
        ref (or (:ref args) "master")]
    (:body (api-get (str "projects/" pid "/repository/files/" (url-encode path)
                         "?ref=" ref)))))

(defn t-list-branches [args]
  (let [pid (t-project-id (:project args))]
    (fetch-all #(str "projects/" pid "/repository/branches?per_page=100&page=" %))))

(defn t-get-branch [args]
  (let [pid (t-project-id (:project args))
        b (str (:branch args))]
    (api-json (str "projects/" pid "/repository/branches/" (url-encode b)))))

(defn t-list-tags [args]
  (let [pid (t-project-id (:project args))]
    (fetch-all #(str "projects/" pid "/repository/tags?per_page=100&page=" %))))

(defn t-list-commits [args]
  (let [pid (t-project-id (:project args))
        ref (or (:ref args) "master")]
    (api-json (str "projects/" pid "/repository/commits?ref_name=" ref))))

(defn t-compare-refs [args]
  (let [pid (t-project-id (:project args))
        from (str (:from args)) to (str (:to args))]
    (api-json (str "projects/" pid "/repository/compare?from=" from "&to=" to))))

;; --- CI / pipelines / jobs -------------------------------------------------

(defn t-list-pipelines [args]
  (let [pid (t-project-id (:project args))
        ref (or (:ref args) "")]
    (api-json (str "projects/" pid "/pipelines"
                   (when-not (str/blank? ref) (str "?ref=" ref))))))

(defn t-last-successful-pipeline [args]
  (let [pid (t-project-id (:project args))
        ref (str (:ref args))]
    (first (api-json (-> (str "projects/" pid "/pipelines")
                         (add-arg (str "ref=" ref))
                         (add-arg "order_by=id")
                         (add-arg "sort=desc")
                         (add-arg "status=success"))))))

(defn t-list-jobs [args]
  (let [pid (t-project-id (:project args))
        pipe (str (:pipeline args))]
    (api-json (str "projects/" pid "/pipelines/" pipe "/jobs"))))

(defn t-last-successful-job [args]
  (let [pid (t-project-id (:project args))
        pipe (str (:pipeline args))]
    (first (api-json (-> (str "projects/" pid "/pipelines/" pipe "/jobs")
                         (add-arg "scope[]=success")
                         (add-arg "order_by=id")
                         (add-arg "sort=desc"))))))

;; --- merge requests / issues (read-only) -----------------------------------

(defn t-list-merge-requests [args]
  (let [pid (t-project-id (:project args))
        state (or (:state args) "opened")]
    (fetch-all #(str "projects/" pid "/merge_requests?state=" state "&per_page=100&page=" %))))

(defn t-list-project-issues [args]
  (let [pid (t-project-id (:project args))
        state (or (:state args) "opened")]
    (fetch-all #(str "projects/" pid "/issues?state=" state "&per_page=100&page=" %))))

;; --- labels / boards / issues (the planner's tools) ---------------------------
;; `state` must be `all` to see closed issues too: the default (`opened`) hides
;; every delivery that has shipped, so a report built on the default is a report
;; on HALF the project.
(defn- state-param [args]
  (let [s (some-> (:state args) str str/trim not-empty)]
    (cond (nil? s) ""
          (= "all" s) "&state=all"
          :else (str "&state=" s))))

(defn- label-param [args]
  (let [l (some-> (:labels args) str str/trim not-empty)]
    (if l (str "&labels=" (url-encode l)) "")))

(defn- search-param [args]
  (let [q (some-> (:search args) str str/trim not-empty)]
    (if q (str "&search=" (url-encode q)) "")))

(defn t-list-labels [args]
  (let [pid (t-project-id (:project args))]
    (fetch-all #(str "projects/" pid "/labels?per_page=100&page=" %))))

(defn t-list-boards [args]
  (let [pid (t-project-id (:project args))]
    (fetch-all #(str "projects/" pid "/boards?per_page=100&page=" %))))

(defn t-list-board
  "One board WITH its lists, in board order. The board's own GET carries the
  lists; /boards/lists does not exist (it 404s), and a list owns its :label, so
  the label name has to be read out of it."
  [args]
  (let [pid (t-project-id (:project args))
        bid (str (:board args))]
    (api-json (str "projects/" pid "/boards/" bid))))

(defn t-list-issues
  "All issues in a project, filtered by state/labels/search, with `scope=all`.

  `scope=all` is NOT optional: the default scope is the user's own issues, so a
  project-wide report silently returns only what the token's owner created."
  [args]
  (let [pid (t-project-id (:project args))]
    (fetch-all #(str "projects/" pid "/issues?scope=all&per_page=100&page=" %
                     (state-param args) (label-param args) (search-param args)))))

(defn t-list-board-issues
  "Issues in a board, optionally one list (label)."
  [args]
  (let [pid (t-project-id (:project args))
        bid (str (:board args))
        label (some-> (:labels args) str str/trim not-empty)]
    (fetch-all #(str "projects/" pid "/boards/" bid "/issues?per_page=100&page=" %
                     (if label (str "&labels=" (url-encode label)) "")))))

(defn t-get-issue [args]
  (let [pid (t-project-id (:project args))]
    (api-json (str "projects/" pid "/issues/" (str (:issue args))))))

;; --- WRITES (gated by :allow-write on the instance) -------------------------

(defn t-create-label [args]
  (let [inst (writable-instance "create_label")
        pid (t-project-id (:project args))
        name (or (some-> (:name args) str str/trim not-empty)
                 (throw (ex-info "name is required" {})))
        ;; GitLab needs a colour on create; a label's colour is decoration here,
        ;; so default it rather than making the caller invent one
        color (or (some-> (:color args) str str/trim not-empty) "#428BCA")]
    (api-write :post (str "projects/" pid "/labels")
               {:name name :color color
                :description (some-> (:description args) str str/trim not-empty)})))

(defn t-update-issue
  "Update an issue: add/remove labels, set title/description, open/close.

  Adds and removes are SEPARATE GitLab parameters (`add_labels` /
  `remove_labels`), never a single `labels` list: `labels` REPLACES the set, so a
  report tool that means 'add this tag' would silently strip every other label
  the ticket carries."
  [args]
  (let [inst (writable-instance "update_issue")
        pid (t-project-id (:project args))
        iid (str (:issue args))
        state-event (some-> (:state_event args) str str/trim not-empty)]
    (api-write :put (str "projects/" pid "/issues/" iid)
               (cond-> {}
                 (some-> (:add_labels args) str str/trim not-empty) (assoc :add_labels (:add_labels args))
                 (some-> (:remove_labels args) str str/trim not-empty) (assoc :remove_labels (:remove_labels args))
                 (some-> (:title args) str str/trim not-empty) (assoc :title (:title args))
                 (some-> (:description args) str str/trim not-empty) (assoc :description (:description args))
                 state-event (assoc :state_event state-event)))))

(defn t-create-issue
  [args]
  (let [inst (writable-instance "create_issue")
        pid (t-project-id (:project args))
        title (or (some-> (:title args) str str/trim not-empty)
                  (throw (ex-info "title is required" {})))]
    (api-write :post (str "projects/" pid "/issues")
               (cond-> {:title title}
                 (some-> (:description args) str str/trim not-empty) (assoc :description (:description args))
                 (some-> (:labels args) str str/trim not-empty) (assoc :labels (:labels args))
                 (some-> (:assignee_ids args)) (assoc :assignee_ids (:assignee_ids args))))))

(defn t-add-issue-note
  [args]
  (let [inst (writable-instance "add_issue_note")
        pid (t-project-id (:project args))
        body (or (some-> (:body args) str str/trim not-empty)
                 (throw (ex-info "body is required" {})))]
    (api-write :post (str "projects/" pid "/issues/" (str (:issue args)) "/notes")
               {:body body})))

;; ---------------------------------------------------------------------------
;; Tool specs
;; ---------------------------------------------------------------------------

(def ps
  {:project {:type "string" :description "Project id (numeric) or URL-encoded name."}})

(def resource-tools
  [{:name "gitlab_get_project"
    :description "Get a GitLab project by id or name."
    :schema (json/write-str {:type :object :properties {:project (:project ps)} :required ["project"]})
    :fn (fn [a] (t-get-project a))}

   {:name "gitlab_list_group_projects"
    :description "List all projects in a group (paginated). Returns :id/:name/:path_with_namespace."
    :schema (json/write-str {:type :object :properties {:group {:type "string"}} :required ["group"]})
    :fn (fn [a] (t-list-group-projects a))}

   {:name "gitlab_list_subgroups"
    :description "List direct subgroups of a group."
    :schema (json/write-str {:type :object :properties {:group {:type "string"}} :required ["group"]})
    :fn (fn [a] (t-list-subgroups a))}

   {:name "gitlab_list_branches"
    :description "List all branches of a project."
    :schema (json/write-str {:type :object :properties {:project (:project ps)} :required ["project"]})
    :fn (fn [a] (t-list-branches a))}

   {:name "gitlab_list_tags"
    :description "List all tags of a project."
    :schema (json/write-str {:type :object :properties {:project (:project ps)} :required ["project"]})
    :fn (fn [a] (t-list-tags a))}

   {:name "gitlab_list_commits"
    :description "List commits for a project at a ref."
    :schema (json/write-str {:type :object :properties {:project (:project ps) :ref {:type "string"}} :required ["project"]})
    :fn (fn [a] (t-list-commits a))}

   {:name "gitlab_get_file"
    :description "Get the raw contents of a file from a project at a ref."
    :schema (json/write-str {:type :object :properties {:project (:project ps) :path {:type "string"} :ref {:type "string"}} :required ["project" "path"]})
    :fn (fn [a] (t-get-file a))}

   {:name "gitlab_file_exists"
    :description "Check whether a file exists in a project at a ref (lightweight HEAD)."
    :schema (json/write-str {:type :object :properties {:project (:project ps) :path {:type "string"} :ref {:type "string"}} :required ["project" "path"]})
    :fn (fn [a] (t-file-exists a))}

   {:name "gitlab_list_pipelines"
    :description "List pipelines for a project (optionally by ref)."
    :schema (json/write-str {:type :object :properties {:project (:project ps) :ref {:type "string"}} :required ["project"]})
    :fn (fn [a] (t-list-pipelines a))}

   {:name "gitlab_last_successful_pipeline"
    :description "Get the last pipeline with status=success for a project/ref."
    :schema (json/write-str {:type :object :properties {:project (:project ps) :ref {:type "string"}} :required ["project" "ref"]})
    :fn (fn [a] (t-last-successful-pipeline a))}

   {:name "gitlab_list_jobs"
    :description "List jobs for a project pipeline."
    :schema (json/write-str {:type :object :properties {:project (:project ps) :pipeline {:type "string"}} :required ["project" "pipeline"]})
    :fn (fn [a] (t-list-jobs a))}

   {:name "gitlab_last_successful_job"
    :description "Get the last successful job for a project pipeline."
    :schema (json/write-str {:type :object :properties {:project (:project ps) :pipeline {:type "string"}} :required ["project" "pipeline"]})
    :fn (fn [a] (t-last-successful-job a))}

   {:name "gitlab_compare_refs"
    :description "Compare two refs: commits in to but not from."
    :schema (json/write-str {:type :object :properties {:project (:project ps) :from {:type "string"} :to {:type "string"}} :required ["project" "from" "to"]})
    :fn (fn [a] (t-compare-refs a))}

   {:name "gitlab_list_merge_requests"
    :description "List merge requests for a project (state default opened)."
    :schema (json/write-str {:type :object :properties {:project (:project ps) :state {:type "string"}} :required ["project"]})
    :fn (fn [a] (t-list-merge-requests a))}

   {:name "gitlab_list_issues"
    :description "List issues for a project (state default opened)."
    :schema (json/write-str {:type :object :properties {:project (:project ps) :state {:type "string"}} :required ["project"]})
    :fn (fn [a] (t-list-project-issues a))}

   ;; --- planner: labels, boards, issues ------------------------------------

   {:name "gitlab_list_labels"
    :description "List every label on a project (paginated). A board list keeps only the label it is keyed on, so the full label set — workflow tags included — is only available here."
    :schema (json/write-str {:type :object :properties {:project (:project ps)} :required ["project"]})
    :fn (fn [a] (t-list-labels a))}

   {:name "gitlab_list_boards"
    :description "List a project's issue boards (:id/:name). Each board's lists are only on the single-board GET."
    :schema (json/write-str {:type :object :properties {:project (:project ps)} :required ["project"]})
    :fn (fn [a] (t-list-boards a))}

   {:name "gitlab_get_board"
    :description "Get one board WITH its lists in board order (:id, :name, and each list's :label/:position). The board's own GET carries the lists; /boards/lists does not exist."
    :schema (json/write-str {:type :object :properties {:project (:project ps) :board {:type "string"}} :required ["project" "board"]})
    :fn (fn [a] (t-list-board a))}

   {:name "gitlab_list_all_issues"
    :description "List ALL issues in a project (open AND closed by default) with scope=all, filtered by state/labels/search. Use this rather than gitlab_list_issues for a project-wide report: the scope default is the token owner's own issues, and the state default is opened, so either default alone reports on a fraction of the project."
    :schema (json/write-str {:type :object
                             :properties {:project (:project ps)
                                          :state {:type "string" :description "\"all\" (default), \"opened\" or \"closed\""}
                                          :labels {:type "string" :description "Comma-separated label names, all must match"}
                                          :search {:type "string" :description "Search title and description"}}
                             :required ["project"]})
    :fn (fn [a] (t-list-issues a))}

   {:name "gitlab_list_board_issues"
    :description "List the issues in a board, optionally restricted to one list (label)."
    :schema (json/write-str {:type :object :properties {:project (:project ps) :board {:type "string"} :labels {:type "string"}} :required ["project" "board"]})
    :fn (fn [a] (t-list-board-issues a))}

   {:name "gitlab_get_issue"
    :description "Get one issue by iid, including its full description."
    :schema (json/write-str {:type :object :properties {:project (:project ps) :issue {:type "string"}} :required ["project" "issue"]})
    :fn (fn [a] (t-get-issue a))}

   ;; --- planner: WRITES (refused unless the instance is :allow-write) -------

   {:name "gitlab_create_label"
    :description "WRITE: create a project label. Refused unless the configured instance has :allow-write true. Idempotent in the sense that matters here — an existing label name 409s rather than duplicating."
    :schema (json/write-str {:type :object
                             :properties {:project (:project ps) :name {:type "string"}
                                          :color {:type "string" :description "e.g. #428BCA (default)"}
                                          :description {:type "string"}}
                             :required ["project" "name"]})
    :fn (fn [a] (t-create-label a))}

   {:name "gitlab_update_issue"
    :description "WRITE: add or remove labels, set the title/description, or close/reopen an issue. Refused unless the configured instance has :allow-write true. add_labels/remove_labels are separate on purpose: GitLab's `labels` REPLACES the whole set, so passing it would strip every label the ticket already carries."
    :schema (json/write-str {:type :object
                             :properties {:project (:project ps)
                                          :issue {:type "string"}
                                          :add_labels {:type "string" :description "Comma-separated labels to add"}
                                          :remove_labels {:type "string" :description "Comma-separated labels to remove"}
                                          :title {:type "string"}
                                          :description {:type "string"}
                                          :state_event {:type "string" :enum ["close" "reopen"]}}
                             :required ["project" "issue"]})
    :fn (fn [a] (t-update-issue a))}

   {:name "gitlab_create_issue"
    :description "WRITE: create an issue. Refused unless the configured instance has :allow-write true."
    :schema (json/write-str {:type :object
                             :properties {:project (:project ps) :title {:type "string"}
                                          :description {:type "string"}
                                          :labels {:type "string"}
                                          :assignee_ids {:type "array" :items {:type "integer"}}}
                             :required ["project" "title"]})
    :fn (fn [a] (t-create-issue a))}

   {:name "gitlab_add_issue_note"
    :description "WRITE: comment on an issue. Refused unless the configured instance has :allow-write true."
    :schema (json/write-str {:type :object
                             :properties {:project (:project ps) :issue {:type "string"} :body {:type "string"}}
                             :required ["project" "issue" "body"]})
    :fn (fn [a] (t-add-issue-note a))}])

(defn- normalize-args
  "Keywordize MCP tool-argument keys. Arguments arrive STRING-keyed over the
  wire: the SDK deserializes the JSON `arguments` object without keywordizing,
  and every tool fn here reads keyword keys (`(:project args)`, `(:instance a)`).

  This MUST run inside the tool wrapper, not only in `parse-args`: under the
  bundled `grog_mcp.main` (the single grog-mcp process that serves every
  server's tools) the specs are consumed by the bundle's own `tool` fn, so this
  server's `parse-args` is never called. Both entry points route through here."
  [arguments]
  (cond
    (nil? arguments) {}
    (map? arguments) (into {} (map (fn [[k v]] [(keyword (name (str k))) v])) arguments)
    (instance? java.util.Map arguments) (into {} (map (fn [[k v]] [(keyword (name (str k))) v])) arguments)
    (string? arguments) (try (normalize-args (json/read-str arguments)) (catch Exception _ {}))
    :else {}))

(defn- parse-args [arguments] (normalize-args arguments))

(defn- wrap-args
  "Return `spec` with its :fn wrapped so it keywordizes incoming arguments.
  Applied to every tool so the standalone server and the bundled one behave
  identically."
  [{tool-fn :fn :as spec}]
  (assoc spec :fn (fn [a] (tool-fn (normalize-args a)))))

(defn build-tools
  "Build the full tool list. Reads the current config once so the instance enum
  reflects exactly the pre-configured instances. Prepends the two selection tools
  (list/use) then the 15 per-instance resource tools, all of which route through
  the active instance.

  Loads the config HERE if nothing has: the bundle (`grog_mcp.main`) calls this
  fn directly and never runs this server's `-main`/`mcp-server`, its only other
  `load-config!` caller — so under the bundle the tools would come back with an
  empty instance list."
  []
  (when (nil? @config*) (load-config!))
  (let [{:keys [instances by-name]} @config*
        instance-names (mapv :name instances)
        instance-summaries (mapv (fn [i] {:name (:name i) :url (:url i)
                                          :allow-write (boolean (:allow-write i))})
                                 instances)]
    (into
     (mapv wrap-args
           [{:name "gitlab_list_instances"
             :description "List the pre-configured GitLab instances the model may use. Returns name/url only (never tokens)."
             :schema (json/write-str {:type :object :properties {} :required []})
             :fn (fn [_] {:instances instance-summaries})}

            {:name "gitlab_use_instance"
             :description (str "Select which pre-configured GitLab instance to use for all subsequent calls. "
                               "You can ONLY pick one of these names; arbitrary endpoints are not allowed. "
                               "Available: " (str/join ", " instance-names))
             :schema (json/write-str {:type :object
                                      :properties {:instance {:type :string
                                                              :enum instance-names}}
                                      :required [:instance]})
             :fn (fn [a]
                   (let [name (str (or (:instance a) ""))]
                     (if-let [inst (get by-name name)]
                       (do (reset! current* name)
                           (instance-auth! inst)  ; warm the token cache
                           {:instance name :url (:url inst) :authenticated true})
                       (throw (ex-info (str "Unknown GitLab instance '" name "'. Available: "
                                            (str/join ", " instance-names)) {})))))}])
     (mapv wrap-args resource-tools))))

;; ---------------------------------------------------------------------------
;; MCP server wiring (same pattern as the other grog-* servers)
;; ---------------------------------------------------------------------------

(defn- text-content ^McpSchema$TextContent [^String s] (McpSchema$TextContent. s))
(defn- text-result ^McpSchema$CallToolResult [^String s] (McpSchema$CallToolResult. [(text-content s)] false))
(defn- error-result ^McpSchema$CallToolResult [^String s] (McpSchema$CallToolResult. [(text-content s)] true))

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
                (.success sink (text-result (pr-str (fn (parse-args arguments)))))
                (catch Throwable t
                  (.success sink (error-result (str "Error executing tool " name ": " (.getMessage t)))))))))))))

(defn mcp-server []
  (load-config!)
  (let [transport-provider (StdioServerTransportProvider. (ObjectMapper.))
        server (-> (McpServer/async transport-provider)
                   (.serverInfo "grog-gitlab" "0.2.0")
                   (.capabilities (-> (McpSchema$ServerCapabilities/builder) (.tools true) (.build)))
                   (.build))]
    (doseq [t (build-tools)]
      (-> (.addTool server (tool t)) (.subscribe)))
    server))

(defn -main [& _args]
  (mcp-server)
  (loop [] (Thread/sleep 1000) (recur)))
