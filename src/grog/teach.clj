(ns grog.teach
  "TEACH — draft a PROCEDURE from a session's own trajectory, joined with the project's
  memory store.

  This is not a compiler and it is not automatic. A measured kill test (2026-11-22)
  against 167 recorded sessions said why:

    * only 22% of tool calls in the labelled session were state-changing — the rest
      was orientation, dead ends and superseded probing, which a procedure must NOT
      contain;
    * 68% of a HAND-WRITTEN procedure's command substance was recoverable from the
      session, so the commands are there;
    * but the `:why` was not. `room-on-box`'s rule ('a full disk fails the load
      halfway') has NO evidence in any session — it came from a human standing rule —
      and the rules that DID have evidence were already written down in the project's
      memory store (`engage-box:wavesim-deploy`, `engage-box:rollback-policy`).

  So compilation is a JOIN, not a transcription:

      session -> (commands + structure)   ⊕   memory store -> (:why, :expect)

  and the human confirms the result. That is the one thing grog can do that a
  session-replay tool cannot, because no other tool has the store.

  THE THREE OUTCOMES, and they are deliberately distinct:

    :step  — the world changed, or the command was issued to change it
    :check — the agent used the output to DECIDE something; the world is unchanged
    :noise — neither: orientation, a dead end, or probing that was superseded.
             Not part of a procedure at all, and INCLUDING it is the main way a
             draft becomes a transcript instead of a capability.

  `:noise` is the surprising one and it is the majority. A session opens with `ls`,
  reads five documents, tries a token path that does not exist, and polls a log four
  times because two polls were killed at the tool timeout. None of that belongs in a
  procedure, and a classifier that keeps it produces a draft nobody would run twice."
  (:require [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; the classifier
;; ---------------------------------------------------------------------------

(def ^:private mutation-verbs
  "Commands that CHANGE state, as a regex over the whole command line. Written as
  alternations with explicit boundaries because a bare substring match is how a
  `cat Makefile` gets scored as a build (measured: the first attempt scored 15 read
  commands as mutations, and the second scored `docker inspect` as a mutation because
  the word 'docker' appeared)."
  #"(?m)(^|[;&|]\s*|\$\()\s*(sudo\s+)?(docker\s+(rm|tag|load|save|build|push|commit|stop|start|run\s+-d|run\s+--detach|network\s+(create|rm))|make\b\s+\w|nohup\b|(mv|cp|rm|mkdir|chmod|chown|touch|tee)\s|scp\s|rsync\b|systemctl\s|kill\s|pkill\s|sqlite3\b(?!\s+-readonly)|git\s+(commit|push|add|tag|checkout|reset|merge|rm|mv))")

(def ^:private read-only-admin
  "`docker run` that only READS. A container started with --rm and a read-only
  entrypoint to cat a file is a check, not a step — the distinction the labelled
  session turns on (call 60 `docker run --rm ... cat devices.edn` is a check; call 54
  `docker run -d wtest` is a step)."
  #"--rm\b[^\n]*(--network\s+none|entrypoint\s+(cat|/bin/(ba)?sh\s+-lc\s+'(id|ls|cat)))")

(def ^:private interrogatives
  "Whole-command reads. Not used to OVERRIDE a mutation (a `docker save | ssh gunzip`
  contains no interrogative), but used to decide that a command with no mutation verb
  was a check rather than noise: the agent ran it to learn something."
  #"(?m)^\s*(sudo\s+)?(ls|cat|head|tail|wc|grep|rg|find|stat|du|df|md5sum|sha256sum|file|which|type|echo|printf|sed|awk|jq|diff|cmp|sort|uniq|ss|ip|getent|hostname|id|date|env|printenv|uptime|free|pgrep|ps|docker\s+(ps|images|inspect|logs|version|info|system\s+df|network\s+ls|compose\s+version)|ssh\b[^\n]*(docker\s+(ps|images|inspect|logs)|cat|ls|df|grep)|git\s+(status|log|diff|show|rev-parse|branch|remote|describe|ls-files)|curl|wget)")

(def ^:private shell-tools
  "The tools whose arguments carry a shell command, so the command decides."
  #{"shell"})

(def ^:private mutating-tools
  "Tools that mutate by definition — the SAME set the approval gate uses
  (`agent.tools/mutating-tools`), because the gate already encodes this judgement and
  two answers to 'does this write?' is one too many."
  #{"write_file" "edit_file" "move_file"})

(def ^:private read-tools
  #{"read_file" "list_dir" "grep" "find_files" "directory_tree" "view_image"
    "tool_search" "project_search"})

(defn- cmd-of [args] (str (:command args)))

(defn- read-only-run? [cmd]
  (and (re-find #"docker\s+run\b" cmd) (re-find read-only-admin cmd)))

(defn- mutates? [cmd]
  (and (re-find mutation-verbs cmd)
       (not (read-only-run? cmd))))

(defn- ssh-command
  "If this is an ssh invocation, the command it runs on the far side.

  `ssh host 'a; b; c'` and `ssh host bash -s <<'EOF' ... EOF`. Both are 'the same
  shell line on another machine', which is why an inspect and a `docker tag` can sit
  in ONE call (measured: call 69 of the labelled session does exactly that, and both
  my hand label AND the `set -x` regex got it wrong in opposite directions).

  Returns nil when this is not an ssh call."
  [cmd]
  (let [cmd (str cmd)
        i (.indexOf cmd "ssh ")]
    (when (>= i 0)
      ;; the remote command is everything after the HOST token
      (let [rest-cmd (subs cmd (+ i 4))
            depth (loop [cs (seq rest-cmd) d 0 acc []]
                    (if (empty? cs)
                      acc
                      (let [c (first cs)]
                        (cond
                          (and (= c \') (zero? d)) (recur (rest cs) (inc d) acc)
                          (and (= c \') (= d 1)) (recur (rest cs) 0 acc)
                          (zero? d) (recur (rest cs) d acc)
                          :else (recur (rest cs) d (conj acc c))))))]
        (when (seq depth) (apply str depth))))))

(defn- ssh-splits
  "Split an ssh command into its far-side statements, so each can be judged.

  A call is a STEP if ANY far-side statement mutates, and every statement is kept
  for the draft: dropping the mutating half of a compound command is how a draft
  ends up 'verifying' something it never changed.
  Returning [] for a non-ssh command (rather than nil) keeps `some` callers simple."
  [cmd]
  (if-let [remote (ssh-command cmd)]
    (->> (str/split remote #";|&&|\|\|")
         (map str/trim)
         (remove str/blank?)
         vec)
    []))

(defn- ssh-mutates?
  "True when any far-side statement mutates. Checked statement-by-statement rather
  than on the whole call, because an inspect and a `docker tag` legitimately share
  one call and the mutation must win."
  [cmd]
  (boolean (some mutates? (ssh-splits cmd))))

(defn- ssh-reads?
  "True when a far-side statement interrogates. Used to decide :check vs :noise."
  [cmd]
  (boolean (some #(re-find interrogatives %) (ssh-splits cmd))))

(defn classify-call
  "Classify ONE tool call as :step, :check or :noise.

  `ctx` may carry `{:prev-labels [...]}` — not needed by the current rules, but the
  signature is here because `:noise` genuinely depends on context ('a poll that was
  superseded') and a future rule that uses it should not have to change callers."
  [{:keys [tool args]} _ctx]
  (let [cmd (cmd-of args)]
    (cond
      ;; a file write is a step by definition — the approval gate says so
      (contains? mutating-tools tool) :step

      ;; a git tool mutates only for the verbs that mutate
      (= tool "git")
      (if (contains? #{"commit" "push" "add" "tag" "checkout" "reset" "merge" "rm" "mv"}
                     (first (:args args)))
        :step :check)

      ;; reading tools are checks' raw material, but a read the agent never used is
      ;; still not a step — classify them :check and let the :noise filter (below)
      ;; drop the orientation ones by position and repetition
      (contains? read-tools tool) :check

      ;; shell: the command decides
      (contains? shell-tools tool)
      (cond
        ;; a far-side statement that mutates makes the whole call a step — the
        ;; mutation must win over an inspect in the same compound command
        (or (mutates? cmd) (ssh-mutates? cmd)) :step
        (or (re-find interrogatives cmd) (ssh-reads? cmd)) :check
        ;; a shell command that neither mutates nor interrogates is either a
        ;; one-off (a `sleep`, a stray `figlet`) or something we do not understand.
        ;; Say :check rather than :noise — a wrong :check is visible in the draft,
        ;; a wrong :noise is SILENTLY LOST, and losing a step is the worse error.
        :else :check)

      ;; an MCP tool or a bookkeeping tool: not a procedure step
      :else :noise)))

;; ---------------------------------------------------------------------------
;; the noise filter — the part that makes a draft a capability
;; ---------------------------------------------------------------------------

(defn- poll-key
  "The identity of a POLL — a call that WAITS and then LOOKS — or nil.

  Its identity is the FILE it reads. `sleep 120; tail -25 log` and `tail -32 log`
  are the same poll; `tail build.log` and `tail ship.log` are not. Keying on the log
  path is what makes 'keep only the last' mean 'keep the final state of that build',
  which is the only useful reading.
  "
  [{:keys [tool args]}]
  (let [c (str (:command args))]
    (when (and (= "shell" (str tool))
               (or (re-find #"(?m)^\s*sleep\b" c)
                   (re-find #"(?m)^\s*pgrep\b" c)
                   (re-find #"sleep\s+\d+[^\n]*(tail|cat|grep|pgrep)" c)))
      (or (second (re-find #"(/[\w./\-]+\.log\w*)" c))
          (second (re-find #"(/[\w./\-]+)" c))
          c))))

(defn- superseded-polls
  "Indices of repeated polls of the SAME target, keeping only the LAST of each.

  A session that polls a build log four times — two of them killed at the tool
  timeout — has ONE fact worth recording: the final state. Keeping all four makes a
  procedure four times slower and no more correct, and the killed ones failed for a
  reason that was a property of the SESSION (a 60s tool limit), not of the work —
  exactly the kind of thing a procedure must not bake in."
  [calls]
  (->> calls
       (keep (fn [c] (when-let [k (poll-key c)] [k c])))
       (group-by first)
       (mapcat (fn [[_ v]] (butlast (sort-by (fn [[_ c]] (:idx c)) v))))
       (map (fn [[_ c]] (:idx c)))
       set))

(defn label-session
  "Label every call of a session record: [{:idx :tool :args :result :label}].

  Two passes, because the noise rules need the whole session:
    1. classify each call on its own;
    2. drop superseded polls, and drop the leading orientation block (the reads and
       `ls` runs BEFORE the first :step — they are the agent finding its feet, not a
       step of the work; keeping them makes every drafted procedure start with
       `ls -la`)."
  [session-record opts]
  (let [pair (or (:pair-fn opts) (constantly nil))
        calls (map-indexed (fn [i c] (assoc c :idx i)) (get session-record :calls))
        labelled (mapv (fn [c] (assoc c :label (classify-call c {}))) calls)
        superseded (superseded-polls labelled)
        labelled (mapv (fn [c]
                         (if (and (= :check (:label c)) (contains? superseded (:idx c)))
                           (assoc c :label :noise :why "superseded poll — keep only the last")
                           c))
                       labelled)
        ;; ORIENTATION IS POSITIONAL **AND TOOL-SHAPED**. The agent opens a session
        ;; by reading documents and listing directories to find its feet — `ls -la`,
        ;; `read_file project.edn`, five `read_file` of notes. None of that is a
        ;; step of the work. But a CHECK before the first step is NOT orientation:
        ;; in the labelled session the free-space gate and the GitLab ref lookups
        ;; are exactly that, and they are the most valuable lines in the whole
        ;; procedure. So only the READ tools are dropped from the leading block
        ;; (measured: dropping every pre-step check lost 11 of 34 real checks).
        first-step (:idx (first (filter #(= :step (:label %)) labelled)))
        labelled (if first-step
                   (mapv (fn [c]
                           (if (and (< (:idx c) first-step)
                                    (= :check (:label c))
                                    (contains? read-tools (:tool c)))
                             (assoc c :label :noise
                                    :why "orientation: a document read before the first step")
                             c))
                         labelled)
                   labelled)]
    labelled))

(defn score
  "Compare labels against a hand-labelled fixture. Returns a confusion matrix and an
  accuracy over the calls THE FIXTURE CONSIDERS MEANINGFUL (steps and checks), plus
  the two errors that actually matter separately:

    :missed-steps   a real step classified as check/noise — the draft would not do
                    the work
    :false-steps    a check/noise classified as step — the draft would mutate when it
                    was only supposed to look
  "
  [predicted fixture-labels]
  (let [pairs (map (fn [p f] [(get f :label) (get p :label) (get p :idx)])
                   predicted fixture-labels)
        matrix (frequencies pairs)
        n (count pairs)
        correct (count (filter (fn [[a b _]] (= a b)) pairs))
        missed (filter (fn [[a b _]] (and (= a :step) (not= b :step))) pairs)
        false-steps (filter (fn [[a b _]] (and (not= a :step) (= b :step))) pairs)]
    {:n n
     :correct correct
     :accuracy (if (pos? n) (double (/ correct n)) 0.0)
     :missed-steps (mapv (fn [[_ _ i]] i) missed)
     :false-steps (mapv (fn [[_ _ i]] i) false-steps)
     :matrix (into (sorted-map) matrix)}))
