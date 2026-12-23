(ns grog.projects
  "Grog's **project home** — a directory **outside the source tree** where per-project
  context lives. Configured via `:projects {:dir …}` in grog.edn (default
  `~/grog-projects`). Each immediate subdirectory is a project; grog lists them
  for `/project`, and when a project is active it loads its notes / state / dialog
  as context for the model (see `grog.chat-context`).

  A project is a first-class entity: a directory with an optional `project.edn`
  manifest (name, description, MCP servers, appearance — but NOT a model; a
  `:model` key is read by nothing, see the note below `manifest-for`). Grog is
  **always in exactly one project** — resolved on startup from the last-used
  marker, else a configured default, else the first project;
  `resolve-active-project` guarantees this invariant.

  Convention inside a project dir (`~/grog-projects/<project>/`):
    - `project.edn` — optional manifest
    - `notes/`   — markdown/text handoff notes, decisions, logs
    - `state/`   — working data (mem store DBs, scratch)
    - `dialog/`  — per-turn chat log (thread.edn), if present
    - `scripts/` — project-specific scripts/tools

  Grog does not impose a schema on the contents; `load-context` reads text files
  under `notes/` + `dialog/` (best effort) and surfaces them to the model."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [grog.config :as cfg]
            [grog.docs :as docs]
            [grog.platform :as platform])
  (:import (java.io File)))

;; ---------------------------------------------------------------------------
;; The getting-started project
;; ---------------------------------------------------------------------------

(def bootstrap-project-name
  "The name of the FIRST-RUN getting-started project (`grog.bootstrap`).

  Deliberately NOT `grog`: that name belongs to the developer's own checkout
  (`~/grog-projects/grog` is where grog is developed), so the onboarding project
  must not collide with it. `ouroboros` — the snake that eats its tail — is the
  self-referential joke made real: the app bootstraps itself by talking to
  itself about its own documentation. That's what grog is — a deliberate vicious
  cycle."
  "ouroboros")

(defn bootstrap-project?
  "True when `proj` names the getting-started project."
  [proj]
  (= (str/trim (str proj)) bootstrap-project-name))

;; Projects home
;; ---------------------------------------------------------------------------

(defn projects-home
  "The projects home `File` (may not exist yet)."
  ^File []
  (cfg/projects-dir))

(defn- list-dirs
  "Direct child directory names of `dir` (sorted), or [] if absent/not a dir."
  ^java.util.List [^File dir]
  (if (and dir (.isDirectory dir))
    (->> (.listFiles dir)
         (filter some?)
         (filter #(.isDirectory ^File %))
         (map #(.getName ^File %))
         sort
         vec)
    []))

(defn list-project-names
  "Sorted names of projects (immediate subdirs of the projects home)."
  []
  (list-dirs (projects-home)))

;; ---------------------------------------------------------------------------
;; Active-project invariant (always in a project)
;; ---------------------------------------------------------------------------

(defn project-name
  "The current session project name, or nil until `resolve-active-project` runs."
  []
  (cfg/active-project-name))

(defn- state-file
  "Marker file holding the last-used active project (outside the source tree)."
  ^File []
  (io/file (projects-home) ".active-project"))

(declare ensure-project-dir! subdir)

(def ^:private recents-max
  "How many projects the Recent section holds: 8.

  A shortlist, not a history. The rail's Recent section is meant to be the
  projects you are SWITCHING BETWEEN — the two or three of the moment — so
  eight is generous enough to hold the whole working set and short enough
  that the section is a shortlist and not a second copy of everything else."
  8)

(defn- recents-file
  "The LRU shortlist of project names, beside the last-used marker.

  Separate from `.active-project` (which holds ONE name, the current one):
  that file is read by `resolve-active-project` on startup, and reading a list
  from it would break the invariant that grog is always in one project."
  ^File []
  (io/file (projects-home) ".recent-projects"))

(defn- read-recents
  "The stored names, newest first (raw: not yet filtered or de-duplicated)."
  []
  (try
    (let [^File f (recents-file)]
      (when (.exists f)
        (let [xs (edn/read-string (slurp f :encoding "UTF-8"))]
          (when (sequential? xs) (vec (filter string? xs))))))
    (catch Exception _ [])))

(defn- write-recents!
  "Persist `names` (newest first). Best effort: a read-only projects home must
  not take the caller down over a shortlist."
  [names]
  (try
    (.mkdirs (projects-home))
    (spit (recents-file) (pr-str (vec names)) :encoding "UTF-8")
    (catch Exception _ nil)))

(defn recent-projects
  "The projects you have SWITCHED between lately, newest first — the LRU the
  rail's Recent section is drawn from.

  FILTERED to projects that still exist, de-duplicated, and capped at
  `recents-max`. A directory removed outside grog must not leave a row that
  cannot be opened, and a name that is in there twice must not take two slots.

  It is about SWITCHING, not about WORKING. This is fed by `note-switch!`
  — the two places a project becomes the one you are in by the user's choice
  (`set-project!`, and the server's `open-reply!`). The section this replaces
  was a 14-day window over each session's `:updated-at`, which is ACTIVITY: a
  project you worked in for an hour and had not switched to since stayed
  'recent' for two weeks, and a project you switched to and looked at without
  running a turn was not recent at all. A detach and a startup resolve do not
  feed this: neither is the user moving."
  []
  (let [exists? (set (list-project-names))]
    (vec (take recents-max
               (reduce (fn [acc n] (if (contains? acc n) acc (conj acc n)))
                       [] (filter exists? (read-recents)))))))

(defn push-recent-project!
  "Record `name` at the FRONT of the shortlist, de-duplicated and capped.

  Re-switching to a name already in the list MOVES it to the front rather than
  adding a second copy — that is what makes the cap an LRU bound and not a
  first-in-first-out one, and it is the same rule `models/push-recent!` has.
  Returns the new list."
  [name]
  (let [n (some-> name str str/trim not-empty)]
    (if-not n
      (recent-projects)
      (let [next (vec (take recents-max (into [n] (remove #(= n %) (read-recents)))))]
        (write-recents! next)
        (recent-projects)))))

(defn- forget-recent-project!
  "Drop `name` from the shortlist (a deleted project has no row to have been
  recent). Returns the new list."
  [name]
  (let [n (some-> name str str/trim not-empty)
        next (vec (remove #(= n %) (read-recents)))]
    (write-recents! next)
    next))

(defn write-last-used!
  "Persist `name` as the last-used active project (the one-name marker that
  `resolve-active-project` reads on startup).

  This is NOT a switch — a detach and a startup resolve both call it, and
  neither is the user moving between projects. `note-switch!` is the one that
  also moves the Recent shortlist."
  [name]
  (try
    (.mkdirs (projects-home))
    (spit (state-file) (str name))
    (catch Exception _ nil)))

(defn note-switch!
  "A PROJECT SWITCH: persist `name` as last-used AND move it to the front of the
  Recent shortlist.

  Called from the two places that ARE a switch: `set-project!` (the `/project`
  command) and the server's `open-reply!` (a pick in the rail or the dialog,
  and a session opened in a project). NOT from `write-last-used!` itself,
  because that also runs on a client detach (`grog.client.loop`) and on
  `resolve-active-project` at startup — neither is the user moving, so feeding
  the shortlist from there would make the project you closed last and the
  project you launched into the two most recent, whatever you switched to.
  Returns the new shortlist."
  [name]
  (write-last-used! name)
  (push-recent-project! name))

(defn set-project!
  "Switch the session active project to `name`, eagerly creating its dir (and a
  `project.edn` manifest if missing) and persisting it as last-used. A named
  project always exists once switched to."
  [name]
  (let [n (str/trim (str name))]
    (when (seq n)
      (cfg/set-active-project! n)
      (ensure-project-dir! n)
      (note-switch! n))
    n))

(defn- read-last-used
  "Last-used active project name from the marker file, or nil."
  []
  (try
    (let [^File f (state-file)]
      (when (.exists f)
        (let [s (str/trim (slurp f :encoding "UTF-8"))]
          (when (seq s) s))))
    (catch Exception _ nil)))

(defn resolve-active-project
  "Guarantee grog is always in a project: return the current active project if
  set; else the last-used marker if it still exists as a project dir; else the
  configured default (`:projects :default`); else the first project; else
  `\"default\"` (created lazily). Sets the active project as a side effect and
  returns its name."
  []
  (or (some-> (cfg/active-project-name) str str/trim not-empty)
      (let [last (read-last-used)
            default (some-> (get-in (cfg/grog) [:projects :default]) str str/trim not-empty)
            first (first (list-project-names))
            choice (or (when (and last ((set (list-project-names)) last)) last)
                       default
                       first
                       "default")]
        (ensure-project-dir! choice)
        (cfg/set-active-project! choice)
        (write-last-used! choice)
        choice)))

;; ---------------------------------------------------------------------------
;; Project directories + manifest
;; ---------------------------------------------------------------------------

(defn project-exists?
  "True if `name` is an existing project dir (or would be created as default)."
  [name]
  (and (seq name) (.isDirectory (io/file (projects-home) (str name)))))

(defn project-dir
  "The `File` for a project's directory under the projects home, or nil if the
  name is blank."
  ^File [project-name]
  (when (and (seq project-name) (not (str/blank? (str project-name))))
    (io/file (projects-home) (str project-name))))

(defn project-dir-for-active
  "The active project's directory under the projects home. Resolves the active
  project first (grog is always in a project)."
  ^File []
  (let [p (resolve-active-project)]
    (when p (project-dir p))))

(defn- manifest-file
  ^File [^File proj-dir]
  (io/file proj-dir "project.edn"))

(defn read-manifest
  "The parsed `project.edn` for a project dir (map), or {} if absent/invalid."
  ^clojure.lang.PersistentArrayMap [proj-dir]
  (let [^File f (manifest-file proj-dir)]
    (if (.exists f)
      (try (or (edn/read-string (slurp f :encoding "UTF-8")) {})
           (catch Exception _ {}))
      {})))

(defn project-root
  "The project's primary working directory. Defaults to the project dir under the
  projects home, but a `:root` field in `project.edn` (absolute, or `~`-expanded,
  or relative to the projects home) overrides it — e.g. a grog project rooted at
  the repo. This is what ECA's workspaceFolders and the shell cwd should use."
  ^File [name]
  (let [d (project-dir name)
        raw (some-> (read-manifest d) :root str str/trim not-empty)]
    (if raw
      (let [base (platform/expand-home raw)
            f (if (.isAbsolute (io/file base))
                (io/file base)
                (io/file (projects-home) base))]
        (platform/canonical-file f))
      d)))

(defn project-root-for-active
  "The active project's primary working directory. Resolves the active project
  first (grog is always in a project)."
  ^File []
  (let [p (resolve-active-project)]
    (when p (project-root p))))

(defn extension-for-media-type
  "File extension for an image media type (no dot). Unknown types fall back to
  `png` — a wrong extension is better than losing the image."
  ^String [media-type]
  (case (str/lower-case (str media-type))
    "image/jpeg" "jpg"
    "image/jpg"  "jpg"
    "image/webp" "webp"
    "image/gif"  "gif"
    "image/svg+xml" "svg"
    "image/bmp"  "bmp"
    "image/tiff" "tiff"
    "png"))

(defn save-image!
  "Write base64 image bytes into `project`'s `images/` dir — a DURABLE artifact
  beside notes/ and state/, not a temp file, so it travels with the project and
  can be handed to somebody (or read back by another grog).

  Returns `{:path <absolute> :rel <project-relative> :bytes n}`, or nil when the
  project cannot be resolved or the bytes are missing."
  [project media-type base64]
  (when-let [root (project-root (or project (project-name)))]
    (let [^String b64 (some-> base64 str not-empty)]
      (when b64
        (let [dir (io/file root "images")
              _ (.mkdirs dir)
              f (io/file dir (str "grog-image-" (System/currentTimeMillis) "."
                                  (extension-for-media-type media-type)))
              bytes (.decode (java.util.Base64/getDecoder) b64)]
          (with-open [os (io/output-stream f)]
            (.write os ^bytes bytes))
          {:path (.getPath f)
           :rel (str "images/" (.getName f))
           :bytes (alength ^bytes bytes)})))))

(defn workspace-folders
  "ECA `workspaceFolders` for the active project: a one-element vector of
  {:uri <file://…> :name <project>} rooted at the active project's primary
  directory (`project-root`). This abandons the repo-root workspace — the agent
  operates purely on the active project. Falls back to the projects home if the
  project dir cannot be resolved. Always returns a non-empty seq.

  The getting-started project (`ouroboros`) gets a SECOND folder: grog's own
  documentation, resolved at runtime by `grog.docs` (it lives in the app bundle,
  so a packaged client cannot find it by searching). REFERENCED, never copied —
  the shipped docs stay the single source of truth, so a rebuild flows straight
  into the project and the project can never drift."
  [proj]
  (let [proj (or proj (project-name) "default")
        root (or (project-root proj)
                 (ensure-project-dir! proj))
        base [{:uri (str (.toURI (platform/canonical-file root)))
               :name proj}]
        docs (when (bootstrap-project? proj) (docs/docs-dir))]
    (cond-> base
      docs (conj {:uri (str (.toURI (platform/canonical-file docs)))
                  :name "grog-docs"}))))

(defn manifest-for
  "The manifest for a project by name (or {} if no project)."
  [name]
  (if-let [d (project-dir name)]
    (read-manifest d)
    {}))

;; THERE IS NO PER-PROJECT MODEL. Removed 2026-11-09.
;;
;; `project-model` / `set-project-model!` used to let a `project.edn` `:model`
;; outrank the global default. That made the model a PER-PROJECT PIN, and a pin
;; cannot be moved by the thing that is supposed to move it: the Models dialog is
;; wired to write the GLOBAL default (`set-model` with `:global true`), so picking
;; a model inside a pinned project changed grog.edn and nothing else — the project
;; kept resolving to its manifest id, every new session, forever. Reported as
;; "it always loses the model selection and has to be reset", and the reset was
;; deleting the key from the manifest by hand.
;;
;; A pin could also only be READ or OVERWRITTEN, never cleared (write-manifest!
;; merges, and set-project-model! refuses a blank), so nothing in the GUI could
;; escape it. SIXTEEN manifests had accumulated one — some written by a version
;; that predates the one-model rule, which is why the ids were stale (`aion-labs/
;; aion-2.0`, a legacy `:small-model`) and pointed at whatever endpoint the
;; global config happened to name.
;;
;; The model is now ONE machine-level choice, shared by every project: pick in the
;; Models dialog, `/model`, or the RPC, and it is what every project runs next.
;; A `:model` left in an old manifest is IGNORED rather than honoured, so this is
;; safe on a box whose manifests were never cleaned up.
;;
;; Nothing here reads `:model` any more. If a future feature wants a per-project
;; model it must be a SEPARATE, CLEARABLE key with the dialog able to write it —
;; not a shadow of the global default that a pick cannot reach.

(defn write-manifest!
  "Write/update a project's `project.edn`, preserving other keys. `m` is a map
  of manifest fields (:description :mcp :appearance :requires-skill ...).

  There is deliberately no `:model` here — see the note above."
  [name m]
  (let [d (ensure-project-dir! name)
        f (manifest-file d)
        merged (merge (read-manifest d) m)]
    (spit f (with-out-str (pprint/pprint (into (sorted-map) merged)))
          :encoding "UTF-8")
    merged))

(defn ensure-project-dir!
  "Create (if needed) and return the project dir for `name`."
  ^File [name]
  (let [d (project-dir name)]
    (.mkdirs d)
    d))

;; --- PINNED: the project row's one standing preference ----------------------
;;
;; A PINNED project sits at the top of the rail and stays there — "these
;; projects always go in that spot". So it is one boolean, per project, and it
;; belongs in THAT PROJECT's own manifest rather than in grog.edn or a client's
;; localStorage: a pin is a property of the project (like its `:description`),
;; and every client that opens the rail should see the same one.
;;
;; UNPINNING REMOVES THE KEY, and that is the whole detail. `write-manifest!`
;; MERGES, so `{:pinned false}` would leave a `:pinned false` line behind
;; forever and only `true?` would read it — the same shape as the old model pin
;; (see the note above about a pin nothing could clear). This writes the whole
;; manifest, with the key `dissoc`ed.

(defn pinned?
  "True when the project's manifest marks it pinned."
  [name]
  (true? (:pinned (manifest-for name))))

(defn set-pinned!
  "Pin or unpin `name`, writing `:pinned true` into its `project.edn` — or
  REMOVING the key when unpinned (see the note above). Returns the new state.

  Never throws: a manifest that cannot be written (a read-only projects home,
  a name with no dir) reads as NOT pinned rather than taking the caller down
  over a preference."
  [name pinned?]
  (try
    (let [d (ensure-project-dir! name)
          f (manifest-file d)
          m (read-manifest d)
          m (if pinned? (assoc m :pinned true) (dissoc m :pinned))]
      (spit f (with-out-str (pprint/pprint (into (sorted-map) m)))
            :encoding "UTF-8")
      (boolean pinned?))
    (catch Exception _ (boolean pinned?))))

(defn create-project!
  "Create a new project named `name`: writes a dir under the projects home and an
  initial `project.edn` manifest (with `:name`, `:created`, and an optional
  `:description`), and scaffolds the standard project subdirectories
  (`notes/ dialog/ state/ scripts/`) plus a starter `notes/welcome.md`. Returns
  the created dir. If the project already exists, returns its dir unchanged.
  Arities: `[name]` creates with no description; `[name description]` records
  the trimmed description in the manifest (optional, best-effort)."
  (^File [name] (create-project! name nil))
  (^File [name description]
   (let [d (ensure-project-dir! name)
         f (manifest-file d)
         desc (let [v (str/trim (str description))]
                (when (seq v) v))]
     (when-not (.exists f)
       (let [manifest (cond-> {:name (str name)
                               :created (System/currentTimeMillis)}
                        desc (assoc :description desc))]
         (write-manifest! name manifest))
      ;; scaffold the standard project layout so a fresh project is usable
      (subdir name "notes")
      (subdir name "dialog")
      (subdir name "state")
      (subdir name "scripts")
      (let [welcome (io/file (subdir name "notes") "welcome.md")]
        (when-not (.exists welcome)
          (spit welcome (str "# " name "\n\nCreated by grog. Put notes, decisions, "
                             "and handoffs here.\n")
                :encoding "UTF-8"))))
     d)))

(defn delete-project!
  "Delete a project by name: remove its directory under the projects home.
  Refuses to delete the **getting-started** project (it is grog's own
  documentation and the way back to onboarding), the **active** project (grog
  must always be in a project) or a blank name. Clears the last-used marker if
  it pointed at the deleted project.
  Returns {:deleted true :name n} on success, or {:deleted false :error ...}."
  [name]
  (let [n (str/trim (str name))]
    (cond
      (str/blank? n)
      {:deleted false :error "project name is empty"}

      ;; THE ONE PROJECT THAT CANNOT GO. `ouroboros` is the getting-started
      ;; project: it holds grog's own documentation, and it is where onboarding
      ;; lands. Deleting it is not a tidy-up, it is removing the front door —
      ;; and the next launch would seed a fresh copy anyway, which is a deletion
      ;; that silently undoes itself.
      (bootstrap-project? n)
      {:deleted false :error (str "cannot delete " n " — it is the getting-started "
                                  "project: grog's own documentation, and the way "
                                  "back to onboarding")}

      (= n (project-name))
      {:deleted false :error "cannot delete the active project — switch projects first"}

      :else
      (let [d (project-dir n)]
        (if-not (.isDirectory d)
          {:deleted false :error (str "no such project: " n)}
          (do
            (doseq [^File f (reverse (file-seq d))]
              (.delete f))
            (when (= n (read-last-used))
              (try (.delete (state-file)) (catch Exception _ nil)))
            (forget-recent-project! n)
            {:deleted true :name n}))))))

(def ^:private text-extensions
  "Extensions treated as readable context text (lowercased)."
  #{".md" ".txt" ".edn" ".json" ".adoc" ".markdown"})

(def ^:private max-context-file-bytes
  "Per-file cap for loaded project context (notes). Larger files are skipped so a
  runaway log/export can never blow up the prompt context."
  (* 256 1024))

(defn- read-text-file
  "Best-effort slurp of a (small) text file; nil on any failure or when the file
  exceeds `max-context-file-bytes`."
  ^String [^File f]
  (try
    (when (<= (.length f) max-context-file-bytes)
      (let [s (slurp f :encoding "UTF-8")]
        (when (seq (str/trim s)) (str/trim s))))
    (catch Exception _ nil)))

(def ^:private chat-log-filename
  "The per-project chat-log filename under `dialog/`. It IS the conversation, so
  it must never be loaded as standing context: doing so re-embeds the entire
  (unbounded, growing) history into every prompt, duplicating the chat and
  eventually stalling the model."
  "thread.edn")

(defn- context-text-file?
  "True for a text-ish context file, excluding the project chat log
  (`dialog/thread.edn`)."
  [^File f]
  (let [nm (str/lower-case (.getName f))]
    (and (not= nm chat-log-filename)
         (boolean (some #(str/ends-with? nm %) text-extensions)))))

(defn list-context-files
  "Text-ish files under a project's `notes/` and `dialog/` subdirs, as `File`s
  (relative to the project dir). Used to decide what counts as \"relevant context\".
  The project chat log (`dialog/thread.edn`) is excluded — it is the conversation
  itself, replayed (bounded) by `grog.project-dialog/thread-as-system-appendix`
  where wanted, never re-embedded as raw standing context.

  `notes/archive/` is skipped: retired notes stay on disk (readable, greppable,
  still found by `project_search`) but stop being standing context."
  [^File proj-dir]
  (letfn [(walk [^File base]
            (when (.isDirectory base)
              (->> (or (.listFiles base) (make-array File 0))
                   (filter some?)
                   (sort-by #(.getName ^File %))
                                       (mapcat (fn [^File f]
                                                (cond
                                                  (.isDirectory f)
                                                  (if (= "archive" (.getName f)) [] (walk f))

                                                  (context-text-file? f) [f]
                                                  :else []))))))]
    (vec (mapcat (fn [root] (walk (io/file proj-dir root)))
                 ["notes" "dialog"]))))

;; --- the context digest ------------------------------------------------------
;;
;; Inlining every note in full is what turned a project's rules file into 131 KB
;; of standing context: roughly a third of a session's window, spent before the
;; model reads a single file, and growing by one handoff per session. So a note
;; now contributes
;;
;;   * one synopsis LINE, as a RETRIEVAL CUE — not a title. "Odoo: :sql removed,
;;     Select-O-Matic over XML-RPC, :allow-write false, instance arg required"
;;     is what makes a session go and look; "Odoo revision" is not; and
;;   * for the single newest note, its opening lines — the current state.
;;
;; The whole of any note is one `project_search` away (it indexes `notes/` and the
;; dialog log), a plain file read, or — once mirrored into the project's assoc
;; store — one `assoc_get` by key. Keeping the corpus out of the rules file is
;; only half the trick; the index line has to carry enough signal that a session
;; knows WHEN to fetch.

(def ^:private digest-head-lines
  "Lines of the NEWEST note inlined verbatim (the current state)."
  25)

(def ^:private digest-synopsis-chars
  "Cap on a note's one-line synopsis: long enough to carry the facts that make a
  session fetch the note, short enough that a dozen of them stay cheap."
  160)

(defn- note-date
  "`YYYY-MM-DD` for a note — a date in its NAME when it has one (handoffs do),
  else the file's mtime."
  ^String [^File f]
  (or (re-find #"\d{4}-\d{2}-\d{2}" (.getName f))
      (str (java.time.LocalDate/ofInstant
             (java.time.Instant/ofEpochMilli (.lastModified f))
             (java.time.ZoneId/systemDefault)))))

(defn- note-label
  "`notes/handoff-2026-10-09.md` — parent dir + name, so the digest line is
  enough to go and read the thing."
  ^String [^File f]
  (let [p (.getParentFile f)]
    (if p (str (.getName p) "/" (.getName f)) (.getName f))))

(defn- note-synopsis
  "The first heading (else the first non-blank line) of a note, collapsed to one
  line and capped — a cue for retrieval, not a summary of the whole file."
  ^String [^File f]
  (when-let [lines (some->> (read-text-file f)
                            str/split-lines
                            (map str/trim)
                            (remove str/blank?))]
    (let [heading (some (fn [l] (when (str/starts-with? l "#") l)) lines)
          s (-> (or heading (first lines))
                (str/replace #"^#+\s*" "")
                (str/replace #"\s+" " ")
                str/trim)]
      (when (seq s)
        (if (> (count s) digest-synopsis-chars)
          (str (subs s 0 (dec digest-synopsis-chars)) "…")
          s)))))

(defn- context-digest
  "The markdown body for a project's context notes: newest note's opening lines,
  then one cue line per note, then how to get the rest."
  [files]
  (if-not (seq files)
    []
    (let [newest-first (->> files (sort-by (fn [^File f] (.lastModified f))) reverse vec)
          ^File newest (first newest-first)
          head (some->> (read-text-file newest)
                        str/split-lines
                        (take digest-head-lines))]
      (concat
       [(str "### Notes — " (count files) " file(s), one line each\n\n"
             "These lines are RETRIEVAL CUES, not the notes themselves. Before answering\n"
             "anything about why something is the way it is — or re-deciding something\n"
             "already decided — fetch the note: `project_search` for a phrase from it,\n"
             "read the file, or `assoc_get` its mirrored key in the project store.\n")]
       (map (fn [^File f]
              (str "- **" (note-date f) "** `" (note-label f) "` — "
                   (or (note-synopsis f) "(no synopsis)")))
            newest-first)
       ["\n### Newest note — opening lines only, the full text is in the file\n"
        (str "`" (note-label newest) "`\n")]
       ;; blockquoted so a note's OWN headings and code fences cannot collide with
       ;; the digest's markdown (the text is for reading, not for re-rendering)
       (map #(str "> " %) (or head [""]))))))


(defn dir-listing
  "A short human-readable listing of a project dir (top-level entries), for context."
  ^String [^File proj-dir]
  (let [names (if (.isDirectory proj-dir)
                (->> (.listFiles proj-dir)
                     (filter some?)
                     (map (fn [^File f]
                            (str (.getName f) (when (.isDirectory f) "/"))))
                     sort)
                [])]
    (if (seq names)
      (str/join ", " names)
      "(empty)")))

(defn load-context
  "Load a project's relevant context as a markdown string: a short header with the
  project path, manifest description (if any), and top-level layout, then a DIGEST
  of its `notes/` — one retrieval-cue line per note, plus the newest note's opening
  lines (see `context-digest`). The `dialog/thread.edn` chat log is deliberately
  excluded. Returns nil when no project / no dir."
  ^String [proj]
  (when-let [proj-dir (project-dir (or proj (project-name)))]
    (let [proj (or proj (project-name))]
      (if-not (and proj (.isDirectory proj-dir))
        (str "Active project: **" proj "** (no directory yet at "
             (.getPath proj-dir) " — create it to hold project context).")
        (let [manifest (read-manifest proj-dir)
              desc (some-> (:description manifest) str str/trim not-empty)
              files (list-context-files proj-dir)
              body (context-digest files)]
          (->> (concat
                [(str "### Project directory\n\n"
                      (.getPath proj-dir)
                      (when desc (str "\n\nDescription: " desc))
                      (when-let [r (project-root proj)]
                        (str "\n\nPrimary working dir: " (.getPath r)))
                      "\n\nTop-level layout: " (dir-listing proj-dir) "\n")]
                body)
               (str/join "\n")))))))

;; ---------------------------------------------------------------------------
;; Project-owned state, kept under each project's own home
;; Every project owns its runtime state under its own project home:
;;   ~/grog-projects/<proj>/state/mem.db        (SQLite assoc memory store)
;;   ~/grog-projects/<proj>/state/              (other working data)
;;   ~/grog-projects/<proj>/dialog/thread.edn   (chat log)
;;   ~/grog-projects/<proj>/jobs/queue.edn + findings-*.edn
;; ---------------------------------------------------------------------------

(defn- subdir-of ^File [^File base ^String name]
  (let [d (io/file base name)]
    (.mkdirs d)
    d))

(defn subdir
  "The lazily-created `~/grog-projects/<project>/<name>` directory for a project."
  ^File [project-name ^String name]
  (subdir-of (ensure-project-dir! project-name) name))

(defn state-dir
  "The project's `state/` directory (working data: the memory image, jobs,
  dialog). Created lazily."
  ^File [project-name]
  (subdir project-name "state"))

(defn dialog-dir
  "The project's `dialog/` directory (chat thread). Created lazily."
  ^File [project-name]
  (subdir project-name "dialog"))

(defn jobs-dir
  "The project's `jobs/` directory (queue + findings). Created lazily."
  ^File [project-name]
  (subdir project-name "jobs"))

(defn memory-db-path
  "The memory store path for a project: `~/grog-projects/<project>/state/mem.edn`
  (the EDN image; the legacy SQLite `mem.db` was migrated into it and is only
  read once, by `grog.kv-store/migrate-if-needed!`). Returns an absolute path
  string. The `grog-memory` MCP server is pointed at this via its per-project
  config (`state/memory.edn`, handed over as `GROG_MEMORY_CONFIG`)."
  ^String [project-name]
  (str (.getPath (io/file (state-dir project-name) "mem.edn"))))

(defn active-state-dir
  "The active project's state dir (resolves active project first), or nil."
  ^File []
  (when-let [p (resolve-active-project)]
    (state-dir p)))

(defn active-dialog-dir
  "The active project's dialog dir, or nil."
  ^File []
  (when-let [p (resolve-active-project)]
    (dialog-dir p)))

(defn active-jobs-dir
  "The active project's jobs dir, or nil."
  ^File []
  (when-let [p (resolve-active-project)]
    (jobs-dir p)))

(defn active-memory-db-path
  "The active project's memory store path (`state/mem.edn`), or nil when none resolvable."
  ^String []
  (when-let [p (resolve-active-project)]
    (memory-db-path p)))

;; --- Stable per-project chat identity --------------------------------------
;; Each project keeps its own ECA chat id so it can resume the same conversation
;; across GUI launches, and switching projects switches conversations. Stored as
;; a plain text file in the project's `state/` dir.

(defn project-chat-id
  "The stable ECA chat UUID for `project-name`, reading or minting (and
  persisting) one under the project's `state/`. Returns nil for blank names."
  ^String [project-name]
  (when (and project-name (not (str/blank? (str project-name))))
    (let [f (io/file (state-dir project-name) "chat-id")
          cur (try (some-> (slurp f :encoding "UTF-8") str str/trim not-empty)
                   (catch Exception _ nil))]
      (if cur
        cur
        (let [id (str (java.util.UUID/randomUUID))]
          (spit f id :encoding "UTF-8")
          id)))))

(defn active-project-chat-id
  "The stable chat id for the active project (resolves it first)."
  ^String []
  (when-let [p (resolve-active-project)]
    (project-chat-id p)))

(defn startup-status-line
  []
  (let [h (projects-home)]
    (str "projects: " (.getPath h)
         (let [n (count (list-project-names))]
           (str " — " n " project" (when (not= 1 n) "s"))))))
