(ns grog.chron
  "Scheduled tasks while chat is running (`:chron` in grog.edn). Each tick prints a banner on stderr
  and runs the LLM tool loop with current session context (project + thread when applicable)."
  (:require [clojure.string :as str]
            [grog.chat-context :as chat]
            [grog.config :as cfg]
            [grog.edn-store :as store]
            [grog.project-dialog :as pd])
  (:import [java.util.concurrent Executors TimeUnit]))

(defonce ^:private !scheduler (atom nil))
(defonce ^:private !busy (atom false))
;; Tasks lost to the busy guard, newest last. Bounded so a runaway schedule cannot
;; grow it without limit.
(defonce ^:private !dropped (atom []))

(defn- task-interval-seconds [task]
  (cond
    (and (number? (:interval-seconds task)) (pos? (long (:interval-seconds task))))
    (max 15 (long (:interval-seconds task)))
    (and (number? (:every-minutes task)) (pos? (long (:every-minutes task))))
    (max 60 (* 60 (long (:every-minutes task))))
    :else
    3600))

(defn- task-id [task]
  (str/trim (str (or (:id task) (:name task) "chron-task"))))

(defn- chron-last-run-keypath [^String task-id]
  ["grog-chron" "last-run" task-id])

(defn- write-last-run! [^String task-id summary]
  (when (store/configured?)
    (try
      (store/write-leaf! (chron-last-run-keypath task-id)
                         {:at (System/currentTimeMillis)
                          :summary (if summary (subs summary 0 (min 8000 (count summary))) "")})
      (catch Exception _ nil))))

;; ═══ DURABLE TASKS, PER PROJECT ═══
;;
;; WHY ONE FILE AND NOT A WALK: `start!` must not scan 65 project directories for a
;; chron.edn each at boot. That is 65 stats to validate and 65 files to rot, and it
;; still cannot answer "did this task already run?" across a restart. So: one store
;; file, tasks carry `:project`, and the scheduler filters in memory.
;;
;; WHY PER PROJECT AT ALL: with 65 projects a flat task list is noise — every tick
;; reports on everything, and nothing gets checked. Pairing tasks with the pinned
;; project (see `task-project`) means a task belongs to the work it was created for.
;;
;; CONFIG SEEDS, STORE OVERRIDES: `grog.edn` :chron is declarative and checked in —
;; it is the baseline. Tasks added at runtime land here. On an id collision the STORE
;; wins, so a local edit is not reverted by the config it came from.

(def ^:private tasks-leaf ["grog-chron" "tasks"])

(defn- read-task-store []
  (let [m (store/read-leaf tasks-leaf)]
    (when (map? m) m)))

(defn- write-task-store! [m]
  (when (store/configured?)
    (store/write-leaf! tasks-leaf (when (seq m) m))))

(defn all-tasks
  "Config tasks merged with the durable store; store wins on id collision.
  Config stays the checked-in baseline; anything added at runtime persists here and
  survives a restart, which a config-only task never does."
  []
  (let [cfg-tasks (cfg/chron-tasks)
        store-map (read-task-store)
        by-id (into {} (map (fn [t] [(task-id t) t]) cfg-tasks))
        merged (cond-> by-id (seq store-map) (merge store-map))]
    (vec (vals merged))))

(defn tasks-for-project
  "Tasks belonging to `proj`. Tasks with NO :project are excluded here on purpose:
  they fall back to the global active project at run time (see `task-project`) and
  attributing them to a chosen project would be inventing a relationship."
  [proj]
  (let [want (some-> proj str/trim)]
    (when-not (str/blank? want)
      (filter (fn [t] (= want (str/trim (str (:project t))))) (all-tasks)))))

(defn add-task!
  "Add or replace a task by id, persisted to the store. Returns the task.
  `:project` is REQUIRED unless you knowingly want the global fallback: pinning is
  the point of this layer, and an unpinned task is silently project-following."
  [{:keys [id project] :as task}]
  (let [tid (task-id task)
        t (cond-> task
            true (assoc :id tid)
            (some-> project str/trim) (assoc :project (str/trim project)))]
    (when (str/blank? (:project t))
      (binding [*out* *err*]
        (println "grog: chron:" tid "has no :project — it will follow the global active project")))
    ;; (assoc tid t), not `conj` on a nonexistent cache: the STORE is the source of
    ;; truth and it is a map keyed by id.
    (write-task-store! (assoc (or (read-task-store) {}) tid t))
    t))

(defn remove-task!
  "Remove a task by id from the durable store. Returns true if it was there.
  Config-declared tasks cannot be deleted this way — remove them from grog.edn."
  [id]
  (let [tid (str/trim (str id))]
    (if (some #{tid} (map task-id (cfg/chron-tasks)))
      false
      (let [m (read-task-store)]
        (if (contains? (or m {}) tid)
          (do (write-task-store! (dissoc m tid))
              true)
          false)))))

(defn last-run
  "When a task last completed, as an epoch-ms number, or nil if it never has.
  The reader half of `write-last-run!`: 'did my job actually run?' has to be
  answerable without reading stderr — the whole point of a spine clients come and go."
  [^String task-id]
  (some-> (store/read-leaf (chron-last-run-keypath task-id)) :at))

(defn- task-project
  "WHICH PROJECT A TASK BELONGS TO — and this is the whole reason the function
  exists.

  It used to be `(cfg/active-project-name)`, which reads `@!active-project`: ONE
  global atom, set by whichever client last called `set-active-project!` (jobs.clj,
  projects.clj). A task scheduled against project X therefore ran against whatever
  project the most recent human interaction had left in that atom. The task's target
  was decided by whoever touched the spine last — and on a spine built for clients
  that come and go, that is exactly the state a scheduled task must NOT depend on.

  Resolution order: the task's own `:project`, then the config default, and nil only
  when neither is set. `:project` on a task was previously accepted and silently
  ignored — `cfg/chron-tasks` never mentioned the field, so writing it did nothing
  and the task quietly followed the global instead.

  A task with NO :project still falls back to the global, because that is the
  existing behaviour and existing configs (the heartbeat task in grog.edn) rely on
  it. The fallback is logged when it fires, so 'this ran against the wrong project'
  is diagnosable rather than invisible."
  [task]
  (let [declared (some-> (:project task) str/trim)
        declared (when-not (str/blank? declared) declared)]
    (or declared
        ;; No :project — fall back, and SAY so. Silent fallback is how a task ends
        ;; up running against a project nobody chose for it.
        (binding [*out* *err*]
          (println "grog: chron:" (task-id task)
                   "has no :project — using the session's active project"
                   (pr-str (cfg/active-project-name))
                   "(set :project on the task to pin it)"))
        (cfg/active-project-name))))

(defn- run-chron-body! [tid proj instr]
  (binding [*out* *err*]
    (println "")
    (println "════════ grog chron:" tid "════════")
    (flush)
    (let [proj proj
          appendix (when proj
                     (pd/thread-as-system-appendix proj :max-turns (cfg/jobs-thread-context-turns)))
          base (chat/messages-with-project-context proj (or appendix ""))
          user-msg (str "## Chron task `" tid "`\n\n"
                        (when proj (str "Active project: **" proj "**.\n\n"))
                        "Execute this recurring check. Be concise but actionable.\n\n"
                        instr)
          msgs (conj (vec base) {:role "user" :content user-msg})
          runner (requiring-resolve 'grog.core/run-tool-loop-on-messages)
          res (runner msgs {:answer-prefix "\n\n[chron] "})]
      (if (:ok res)
        (do (println (:content res))
            (write-last-run! tid (:content res))
            (when proj
              (try
                (pd/append-turn! :user (str "[chron] " tid))
                (pd/append-turn! :assistant (str (:content res "")))
                (catch Exception _))))
        (println "grog: chron error:" (:error res)))
      (println "════════ end chron ════════")
      (flush))))

(defn- record-drop!
  "Note a task lost to the busy guard. Bounded: keep the newest 200, because an
  unbounded list grows forever on a schedule that never wins the race. Deliberately
  NOT private: scripts/chron-project-test.clj drives it to prove the bound holds."
  [^String tid now]
  (swap! !dropped
         (fn [v]
           (let [n (conj (vec v) {:task tid :at now})]
             (if (> (count n) 200) (subvec n (- (count n) 200)) n))))
  nil)

(defn- run-one-task! [task]
  (let [tid (task-id task)
        instr (str/trim (str (or (:instruction task) (:prompt task) "")))]
    (when (str/blank? instr)
      (binding [*out* *err*] (println "grog: chron: task" (pr-str tid) "has no :instruction — skipping")))    (when-not (str/blank? instr)
      ;; THE BUSY GUARD, and why it now logs instead of dropping.
      ;;
      ;; `!busy` is a single boolean: only one task runs at a time, because they all
      ;; share one LLM loop. That serialisation is reasonable. What was NOT
      ;; reasonable is what happened on contention — `(when (compare-and-set! !busy
      ;; false true) ...)` with no else branch, so a tick that arrived mid-turn was
      ;; silently discarded: no log line, no record, nothing on disk. A task that
      ;; never ran looked identical to one that ran and found nothing to report.
      ;;
      ;; It now says so, and counts the drops, because "the job didn't happen" has
      ;; to be distinguishable from "the job happened and was quiet".
      (if (compare-and-set! !busy false true)
        (try
          (run-chron-body! tid (task-project task) instr)
          (finally
            (reset! !busy false)))
        (do (record-drop! tid (System/currentTimeMillis))            (binding [*out* *err*]
              (println "grog: chron: DROPPED" tid "— another task holds the loop"
                       "(" (count @!dropped) "dropped since start)"))
            (flush))))))

(defn stop!
  "Shut down the scheduler (idempotent)."
  []
  (when-let [{:keys [^java.util.concurrent.ScheduledExecutorService executor futures]} @!scheduler]
    (doseq [^java.util.concurrent.ScheduledFuture f @futures]
      (when f (.cancel f false)))
    (when executor (.shutdownNow executor)))
  (reset! !scheduler nil))

(defn start!
  "Start periodic tasks from config. No-op if disabled or already running."
  []
  (when (cfg/chron-scheduler-enabled?)
    (when-not @!scheduler
      (let [tasks (all-tasks)
            ^java.util.concurrent.ScheduledExecutorService ex (Executors/newScheduledThreadPool 1)
            futs (atom [])]
        (doseq [task tasks]
          (let [sec (long (task-interval-seconds task))
                tid (task-id task)
                fut (.scheduleAtFixedRate ex
                                          ^Runnable (fn [] (try (run-one-task! task) (catch Throwable t
                                                                                      (binding [*out* *err*]
                                                                                        (println "grog: chron" tid "exception:" (.getMessage t))))))
                                          (long sec)
                                          (long sec)
                                          TimeUnit/SECONDS)]
            (swap! futs conj fut)))
        (reset! !scheduler {:executor ex :futures futs})
        (binding [*out* *err*]
          (println "grog: chron started —" (count tasks) "task(s)")
          (flush))))))

(defn dropped-tasks
  "Tasks lost to the busy guard since the scheduler started, newest last. Public
  because 'did my job actually run?' has to be answerable from a client, not from
  scrolling stderr — which is the entire point of a spine clients come and go."
  []
  @!dropped)

(defn status-line
  []
  (let [drops (count @!dropped)
        drop-note (when (pos? drops)
                    (str " — " drops " task(s) DROPPED (loop busy)"))]
    (if (cfg/chron-scheduler-enabled?)
      (if @!scheduler
        (str "chron: running — " (count (all-tasks)) " task(s)" drop-note)
        (str "chron: enabled in config but not started (start chat)" drop-note))
      "chron: off — configure :chron with :enabled true and a :tasks vector in grog.edn")))
