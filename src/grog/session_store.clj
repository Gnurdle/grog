(ns grog.session-store
  "A session's state, ON DISK — so a tab can be PARKED instead of held open.

  THE PROBLEM THIS SOLVES. A session's real state lived only in one JVM's
  memory (`grog.client.loop/!sessions`: the message list, the lazily loaded tool
  set, the model, trust, usage). That is why a tab had to stay open for its work
  to survive, why closing it leaked a blocked worker thread, and why restarting
  the app lost every conversation. None of that state is a live object: the
  message list is a vector of `{:role … :content …}` maps, the rest is scalars.
  So it can be written down, and a session can go back to being a FILE that a
  spine picks up when someone asks for it.

  WHAT IS NOT HERE, DELIBERATELY. The queue, the worker thread, the MCP
  transport, the approval/question promises — the plumbing of a LIVE session.
  Those cannot be serialized and should not be: a parked session has no thread
  and no subprocess, which is the entire point. A record that says `:status
  \"running\"` is therefore a claim by a process; see `observed-state` for why we
  never trust it at read time.

  WHERE. `~/grog-projects/<proj>/state/sessions/<uuid>.edn` — one file per
  session, inside the project it belongs to, next to that project's other
  per-project state (mem.db, jobs/, dialog/). The file name is the session's
  UUID alone: project names contain spaces, apostrophes and unicode (\"Joe's
  Diner\", \"ECO260036 Empire Composite Encoder\"), and a name that is a legal
  project name is not necessarily a legal file name.

  DURABILITY. Written atomically (temp + rename), because the writer is a live
  turn and the reader is another process: a half-written record must read as
  'no record', never as a corrupt one. Binary image payloads are elided past a
  size guard (`shrink-messages`) — a 4 MB base64 image in a conversation is not
  worth a session that cannot be loaded."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [grog.projects :as projects]
            [grog.session :as session]
            [grog.version :as version])
  (:import (java.io File)
           (java.lang ProcessHandle)
           (java.net InetAddress)
           (java.nio.file CopyOption Files StandardCopyOption)
           (java.util UUID)))

(def schema-version
  "Bump when a field's MEANING changes (not when one is added). A record from a
  future schema is REPORTED, not guessed at — see `read-record`."
  1)

(def ^:private record-max-bytes
  "Above this, message strings are elided rather than written. A conversation
  with images easily passes it; the transcript on screen is the record of what
  was said, and a session that cannot be reopened is worse than one that lost a
  picture."
  (* 1500 1024))

(def ^:private elide-over 100000)

;; --- where records live ------------------------------------------------------

(defn uuid-of
  "The UUID part of a session id `<project>#<uuid>`. Falls back to the whole id
  (sanitized) for an id minted before this format existed."
  [id]
  (let [s (str id)
        i (.lastIndexOf s "#")
        tail (if (neg? i) s (subs s (inc i)))]
    (str/replace tail #"[^A-Za-z0-9\-_.]" "_")))

(defn- dir-path
  "The session-record directory for `project`, WITHOUT creating anything.

  A READ MUST NOT MAKE A DIRECTORY. This used to go through
  `projects/state-dir` — a lazily-CREATING accessor (that is its job: a project's
  working dirs appear on first use) — from read paths as well, so a single
  `prompt` at a deleted session's id RE-CREATED `<projects-home>/<proj>/state/`
  and brought the deleted project back as an empty directory (measured).

  Reading a directory that is not there is simply an empty list; creating one is
  a claim that the project still exists. The WRITE path is `write-atomic!`, which
  does its own `mkdirs`, so nothing is lost by never creating here."
  ^File [project]
  (io/file (projects/projects-home) (str project) "state" "sessions"))

(defn- file-for
  "The record file for `id` in `project` — the UUID part of the id, so the file
  name is ALWAYS filesystem-safe regardless of the project's name."
  ^File [project id]
  (io/file (dir-path project) (str (uuid-of id) ".edn")))

(defn new-id
  "A session id: `<project>#<uuid>`. STABLE and unique, unlike the old
  `<project>#<System/nanoTime>` — which identified an OPEN, not a session, and so
  could never be resumed. The project prefix is kept because the log pane
  attributes lines by reading it."
  [project]
  (str (or project "default") "#" (UUID/randomUUID)))

;; --- size guard --------------------------------------------------------------

(def ^:private marker-prefix "<elided ")

(defn- elision-marker?
  "True for a string this guard wrote (`<elided 615506 chars>`)."
  [s]
  (and (string? s) (str/starts-with? s marker-prefix)))

(defn- image-block?
  "A content block whose ENTIRE MEANING is its payload: the pictures the loop
  attaches as a `user` message (`grog.agent.loop`, `:type \"image_url\"`) and the
  `:type \"image\"` shape the tests use."
  [b]
  (and (map? b) (contains? #{"image_url" "image" "input_image"} (str (:type b)))))

(defn- payload-of
  "The string an image block's meaning lives in, or nil."
  [b]
  (case (str (:type b))
    "image_url"   (get-in b [:image_url :url])
    "input_image" (or (get-in b [:image_url :url]) (:image_url b))
    "image"       (or (:base64 b) (:data b))
    nil))

(defn- usable-payload?
  "True when an image block still carries something a provider will accept: a
  `data:` URI or an http(s) URL. Anything else — empty, junk, or THIS GUARD'S OWN
  marker — is a block that cannot be sent."
  [p]
  (and (string? p)
       (not (elision-marker? p))
       (or (str/starts-with? p "data:")
           (boolean (re-find #"(?i)^https?://" p)))))

(defn- omitted-image-note
  "What replaces an image block that could not be kept. A TEXT block, so the
  model is told a picture was here without being handed a dead URL."
  []
  {:type "text"
   :text "[an image was omitted here: it was too large to keep in the saved session]"})

(defn- elide
  "Replace any string long enough to be a payload (a base64 image, a pasted
  file) with a marker that says what happened. Everything structural is kept.

  EXCEPT AN IMAGE BLOCK, where keeping the structure is precisely the bug: a
  block that still SAYS `:type \"image_url\"` must still CARRY a URL. Eliding the
  base64 inside one left `{:type \"image_url\", :image_url {:url \"<elided 615506
  chars>\"}}` on disk; a resume replayed it, the provider answered `400 Invalid
  URL format: <elided 615506 chars>`, and because that HTTP status is never
  retried the session could not be used again — every later turn re-sent the
  same dead block. So an image block whose payload did not survive is replaced
  whole, by a note."
  [x]
  (cond
    (string? x) (if (> (count x) elide-over)
                  (str marker-prefix (count x) " chars>")
                  x)
    (image-block? x)
    (let [e (reduce-kv (fn [m k v] (assoc m k (elide v))) {} x)]
      (if (usable-payload? (payload-of e)) e (omitted-image-note)))
    (map? x)    (reduce-kv (fn [m k v] (assoc m k (elide v))) {} x)
    (vector? x) (mapv elide x)
    (seq? x)    (mapv elide x)
    :else       x))

(defn- bytes-of [x] (count (str (pr-str x))))

(defn shrink-messages
  "Elide oversized string payloads when the record would be too big. Returns
  `[messages elided?]`."
  [messages]
  (if (> (bytes-of messages) record-max-bytes)
    [(elide messages) true]
    [messages false]))

;; --- write / read ------------------------------------------------------------
(def ^:private !no-writes
  "Projects whose directory has been removed and whose last records must not be
  written back. See `save!`."
  (atom #{}))

(defn forget-writes!
  "Refuse every further write for `project`, and drop its write lock.

  WHY THIS EXISTS. Deleting a project removes its directory, and the directory is
  where the records live — but a session that is still winding down writes its
  record ONE MORE TIME on the way out (a destroy persists before it deletes, and
  a turn that was in flight persists when it ends). That write travels through
  `write-atomic!`, whose `mkdirs` RE-CREATES `state/sessions/` — so the deleted
  project came back as an empty directory, and the next `list-project-names`
  showed it again. Measured: `delete-project` over the wire, then
  `<projects-home>/<name>` existed again with only `state/sessions/` inside.

  Called by the spine BEFORE it removes the directory, so nothing can write into
  a project that is going away. The set is advisory only: a write racing this is
  harmless (the directory is about to be gone), and a `mkdirs` here would create
  the project directory too, hence the guard in `save!`."
  [project]
  (when (some-> project str str/trim not-empty)
    (swap! !no-writes conj (str/trim (str project))))
  nil)

(defn writes-refused?
  "True when `project` has been deleted in this process."
  [project]
  (contains? @!no-writes (str/trim (str project))))


(defn- write-atomic!
  "Write `text` to `f` via a temp file and a rename, so a reader never sees a
  partial record and a crash mid-write leaves the previous one intact."
  [^File f ^String text]
  (.mkdirs (.getParentFile f))
  (let [tmp (io/file (.getParentFile f) (str (.getName ^File f) ".tmp"))]
    (spit tmp text :encoding "UTF-8")
    (Files/move (.toPath tmp) (.toPath f)
                (into-array CopyOption
                            [StandardCopyOption/REPLACE_EXISTING
                             StandardCopyOption/ATOMIC_MOVE]))))

(defn- last-of
  "The last `role` message's text, trimmed to a glance — DERIVED from the
  conversation when the caller did not track it.

  It has to be derived, not just carried: a session can acquire messages by any
  route (a resumed record, a compacted list, a turn that errored before the
  bookkeeping ran), and the session LIST is useless if a row's one-line summary
  is missing for exactly those. A row that says nothing about what the
  conversation is about reads the same as twelve other rows."
  [messages role]
  (when-let [t (->> (or messages [])
                    (filter #(= role (:role %)))
                    last
                    :content
                    str
                    str/trim
                    not-empty)]
    (subs t 0 (min 200 (count t)))))

(defn record
  "Build a session RECORD from the live parts. `snapshot` is the session's
  observability map (`grog.chat/snapshot`), the rest is what only the adapter
  knows."
  [{:keys [id project snapshot messages archive-state loaded-tools turns last-user last-assistant
           status pending created-at]}]
  (let [[msgs elided?] (shrink-messages (vec (or messages [])))
        ;; derived fallbacks: see `last-of`
        last-user (or last-user (last-of messages "user"))
        last-assistant (or last-assistant (last-of messages "assistant"))]
    {:schema schema-version
     :id (str id)
     :project (str project)
     ;; WHICH PROCESS WROTE THIS, and when. A record is a claim by a process;
     ;; `observed-state` checks that the process is still that process before
     ;; believing it is still running.
     :pid (.pid (ProcessHandle/current))
     :host (try (.getHostName (InetAddress/getLocalHost))
                (catch Exception _ "localhost"))
     :grog-version (version/version)
     :created-at (or created-at (System/currentTimeMillis))
     :updated-at (System/currentTimeMillis)
     :status (name (or status :parked))
     :pending pending
     :turns (long (or turns 0))
     :last-user last-user
     :last-assistant last-assistant
     :elided? (boolean elided?)
     ;; the observability half — the same fields `chat/snapshot` exposes
     :model (:model snapshot)
     :model-label (:model-label snapshot)
     :provider (:provider snapshot)
     :url (:url snapshot)
     :trust (boolean (:trust snapshot))
     :usage (:usage snapshot)
     :chat-id (:chat-id snapshot)
     ;; the expensive half: the conversation as the loop replays it
     :messages msgs
     ;; Originals are kept separately from the active, size-guarded messages so
     ;; explicit archive compaction never makes a retrievable range unrecoverable.
     :archive-state archive-state
     :loaded-tools (vec (or loaded-tools []))}))

(defn blank?
  "True for a record of a session that never spoke: no turns, no messages, no
  pending ask, nothing of the user's anywhere in it.

  SUCH A RECORD IS NOT A CONVERSATION, and it must never be a ROW. It is what
  `open` used to write the moment a session existed, and on this machine that
  left 59 of 260 records: each one said only its project's name, `parked` and
  `0 msg`, which reads as a duplicate of the project rather than as a second
  conversation. Measured by project: `startup-art-test` 12 of 12,
  `model-repro` 6 of 6, `bank-watched` 17 of 17 — one blank per (project,
  process), i.e. one per `open` that minted instead of resuming.

  IT IS STILL WRITTEN, though, and that is not an oversight. A record is what
  makes a session's id findable after it has been unloaded: `ensure-live!`
  revives a parked tab BY RECORD, so a session with no record at all is one a
  prompt can no longer wake (`grog.client.loop: unknown session` — the bug
  `revive-parked-test.clj` exists for). So a blank record is a TICKET, not a
  conversation: the list hides it (see `visible?`), and `current-record`
  skips it, but parking one keeps the id alive.

  `:pending` is EXCLUDED ON PURPOSE. A record written at the moment a turn
  STOPPED to ask something carries `:needs-input` and no completed turn — and
  that ask is the one state a user must not lose to a tidy-up."
  [rec]
  (and (map? rec)
       (zero? (long (or (:turns rec) 0)))
       (not (seq (:messages rec)))
       (not= "needs-input" (str (:status rec)))
       (nil? (:pending rec))))

(defn save!
  "Persist `rec`. Returns the record (with its file path under `:file`).

  A record for a project that was DELETED in this process is dropped instead of
  written: `write-atomic!` creates the directory, so writing one back would
  resurrect the project the user just removed (see `forget-writes!`).

  A BLANK record IS written (see `blank?`), because a park is only reversible
  if the id can be found afterwards — but it is not LISTED, and `open` does not
  resume it. What is gone is the eager write: `open` used to persist a session
  the instant it existed, which left one empty record per (project, process)
  whether or not it was ever parked."
  [rec]
  (when-not (writes-refused? (:project rec))
    (let [f (file-for (:project rec) (:id rec))]
      (write-atomic! f (with-out-str (binding [*print-length* nil *print-level* nil]
                                       (prn rec))))
      (assoc rec :file (.getPath f)))))

(defn read-file
  "Parse one record file, or nil when it is missing/garbage/a future schema."
  [^File f]
  (try
    (when (and f (.exists f))
      (let [m (edn/read-string (slurp f :encoding "UTF-8"))]
        (when (and (map? m) (:id m))
          (when (<= (long (or (:schema m) 0)) (long schema-version))
            m))))
    (catch Exception _ nil)))

(defn list-records
  "Every record on disk for `project`, newest first."
  [project]
  (let [^File d (dir-path project)]
    (if-not (.isDirectory d)
      []
      (->> (.listFiles d)
           (filter #(str/ends-with? (.getName ^File %) ".edn"))
           (keep read-file)
           (sort-by :updated-at)
           reverse
           vec))))

(defn list-all
  "Every project's records, newest first. One bad project directory (an
  unreadable folder, a name that is not a project) must not hide the rest."
  []
  (->> (projects/list-project-names)
       (mapcat (fn [p] (try (map #(assoc % :project (or (:project %) p))
                                 (list-records p))
                            (catch Exception _ nil))))
       (sort-by :updated-at)
       reverse
       vec))

(defn visible?
  "True when `rec` should be a row in the sessions list: it holds a conversation,
  a turn, an ask, or anything else of the user's.

  The complement of `blank?`, as a separate name because it is read at a
  different place for a different reason: `blank?` is asked when DECIDING what
  to resume (`current-record`), and this is asked when deciding what to SHOW."
  [rec]
  (not (blank? rec)))

(defn current-record
  "The record `project` was last USING — the one an `open` on it should resume,
  or nil when the project has never spoken.

  WHY THIS EXISTS. `open` on a project whose session had been auto-parked (or
  whose tried-and-dropped session left no residue in memory) minted a BRAND-NEW
  session: nothing in the spine's registry matched, so `make-session!` ran and
  the tab came back empty. Measured with a probe project that held one parked
  record with two messages: `open` returned a DIFFERENT id with no messages at
  all, and the second `open` re-used that new blank one — so the conversation
  was reachable only by finding its row in the sessions dialog and pressing
  `resume`. That is what clicking a background project and getting an empty
  tab looks like from the outside: the project opens, the conversation does
  not.

  A BLANK RECORD IS NOT A CONVERSATION (see `blank?`), so a ticket cannot
  shadow the real conversation for a project that HAS one — and every project
  that has never spoken has one, because `open` writes it at birth.

  Newest WINS, because `list-records` is already newest-first and a project
  that has spoken several times should come back to the last of them."
  [project]
  (->> (list-records project)
       (remove blank?)
       first))

(defn delete!
  "Remove the record for `id` in `project`. True when something was there."
  [project id]
  (let [^File f (file-for project id)]
    (when (.exists f) (io/delete-file f true) true)))

(defn find-record
  "The record for `id` — read from the project named IN the id, falling back to
  a scan of every project (an id whose project was renamed still resolves)."
  [id]
  (let [s (str id)
        i (.lastIndexOf s "#")
        proj (when (pos? i) (subs s 0 i))]
    (or (when proj (some #(when (= s (str (:id %))) %) (list-records proj)))
        (some #(when (= s (str (:id %))) %) (list-all)))))

;; --- observed state ----------------------------------------------------------
;;
;; A RECORD'S `:status` IS NOT A FACT. `:status "running"` means "a turn was in
;; flight when this file was written" — and the writer may have been killed
;; mid-turn a week ago. Reporting that as "running" would be the same class of
;; lie as a status bar stuck on "streaming". So the state the UI sees is
;; DERIVED at read time, and it says `:interrupted` when the process that wrote
;; the record is gone.

(defn- writer-alive?
  "True when the record's writer is still the same live process."
  [rec]
  (let [pid (:pid rec)
        since (:updated-at rec)]
    (and (integer? pid) (pos? (long pid))
         (session/pid-alive-at? (long pid) (long (or since 0))))))

(defn observed-state
  "The state to SHOW for `rec`:

    :parked       nothing running, ready for your next prompt
    :needs-input  it stopped and asked something — a question or an approval
    :running      a turn is in flight in a process that is still alive
    :interrupted  a turn was in flight when that process went away

  `live?` is true when the caller KNOWS this session is in this spine's memory
  (`!sessions`), which beats any file."
  ([rec] (observed-state rec false))
  ([rec live?]
   ;; `:status` IS STORED AS A STRING (`record` does `(name …)`), and this reads
   ;; it back with `(keyword (str …))`. `str` on a KEYWORD is the colon-prefixed
   ;; form though — `(str :needs-input)` is ":needs-input" — so `(keyword …)` of
   ;; that glues the colon on again and yields `::needs-input`, which matches no
   ;; branch below and reads as `:parked`. Every caller today passes a record
   ;; built by `record` (a string), so nothing is broken; a caller that hands in
   ;; a keyword would silently lose `:needs-input` — the one state that means
   ;; "somebody must answer this". `name` handles both.
   (let [s (some-> (:status rec) name keyword)]
     (cond
       (and live? (= :running s)) :running
       live?                      :parked
       (= :needs-input s)         :needs-input
       (= :running s)             (if (writer-alive? rec) :running :interrupted)
       :else                      :parked))))

(defn summarize
  "A record trimmed to what a LIST needs — no conversation. This is what a
  client asking 'what sessions exist?' gets; the messages come from `resume` or
  `read-messages`."
  [rec live?]
  (select-keys
   (assoc rec :state (name (observed-state rec live?))
              :messages-count (count (:messages rec)))
   [:id :project :state :model :model-label :provider :url :trust :usage
    :updated-at :created-at :turns :last-user :last-assistant :elided?
    :messages-count :grog-version :pid :host]))

(defn- scrub-content
  "One message's `content`, with image blocks that cannot be sent removed.

  This is the RESUME-side half of the guard. `elide` above stops a NEW record
  from ever storing a dead block; this repairs the ones already on disk — every
  session saved before that fix, and every record written while it was still in
  place. A record is replayed verbatim into the next request, so one dead
  `image_url` makes the whole session unusable: the provider answers `400 Invalid
  URL format` and an HTTP status is never retried.

  A block is dropped only when it cannot mean anything: no payload, a payload
  that isn't a URL, or THIS GUARD'S OWN marker text. A real `data:` or http URL
  is passed through untouched — a picture that survived stays a picture."
  [c]
  (if (sequential? c)
    (let [blocks (vec c)
          kept (filterv (fn [b]
                          (if (image-block? b)
                            (usable-payload? (payload-of b))
                            true))
                        blocks)]
      (if (some image-block? blocks)
        ;; say so in words rather than leaving an empty content vector — a
        ;; provider given `[]` and one given a note behave very differently, and
        ;; only one of them lets the model understand why the picture is gone.
        (cond-> kept
          (< (count kept) (count blocks)) (conj (omitted-image-note)))
        c))
    c))

(defn- scrub-message
  "A message made safe to replay: dead image blocks gone, markers in ordinary
  strings left alone (they are honest history, not a URL)."
  [m]
  (if (contains? m :content)
    (update m :content scrub-content)
    m))

(defn messages
  "The stored conversation for a record (what `resume` seeds the loop with).

  SCRUBBED ON THE WAY OUT, not on the way in: this is the last place every path
  passes through (a fresh resume, an auto-parked session picked back up, a
  snapshot fallback), so it is the one place a repair cannot be missed. It is
  also the only place that costs nothing when there is nothing to repair — a
  clean conversation comes back `identical?`."
  [rec]
  (vec (map scrub-message (or (:messages rec) []))))