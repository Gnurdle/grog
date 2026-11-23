(ns grog.teach.draft
  "DRAFTING a procedure from a session, joined with the project's memory store.

  The kill test (2026-11-22) fixed the shape of this. It is NOT a compiler:

    | what                   | recoverable from the session | source         |
    |------------------------+------------------------------+----------------|
    | the commands           | 68% of a hand-written one    | trajectory     |
    | the ordering           | yes                          | trajectory     |
    | which are steps/checks | yes, via `grog.teach`        | trajectory     |
    | the `:why` reasoning   | NO                           | memory store   |
    | the `:expect` verdicts | mostly no                    | human confirms |

  `room-on-box`'s rule ('a full disk fails the load halfway') has ZERO evidence in
  any session — it is a human standing rule. And `no-mult-tap`'s rationale was
  already written down in `engage-box/state/mem.db` long before the session that
  used it. So the `:why` is a LOOKUP, not an inference:

      session -> (commands + structure)   (+)   store -> (:why, :expect)

  REFUSE TO GUESS. A step with no matching rule is emitted with a `:why` that SAYS
  so and names the session it came from, which `check-procedure` accepts but a human
  sees immediately. That is the house rule (`flag it, don't guess`) applied to a
  document somebody is going to run against a real system.

  THE DRAFTER NEVER WRITES THE FILE. A drafter that writes by itself can overwrite a
  human's procedure, and `:provenance :agent` exists precisely so it cannot pretend
  it did not."
  (:require [clojure.string :as str]
            [grog.procedure-history :as history]
            [grog.teach :as teach]
            [grog.teach.rules :as rules]))

;; ---------------------------------------------------------------------------
;; reading the store — the half no other tool has
;; ---------------------------------------------------------------------------

(defn store-entries
  "Every key/value in the project's store — the raw material for a step's `:why`.

  Read directly (not through the MCP memory tool) because drafting must work in a
  spine with no MCP bundle: a chron job, or `GROG_MCP_ENABLED=0`. No key filter is
  applied — `match-rule` scores by the COMMAND's words, and a key-based filter would
  silently drop a rule stored under an unexpected name, which is a lost `:why` with
  nothing to show for it.

  Returns [{:key :text :value}] with `:text` lowercased for matching."
  []
  (let [^java.io.File f (history/store-file)]
    (if-not (and f (.exists f))
      []
      (try
        (with-open [conn (history/open f)]
          (history/ensure-schema! conn)
          (with-open [ps (.prepareStatement conn "SELECT key,value FROM memory")]
            (with-open [rs (.executeQuery ps)]
              (loop [acc []]
                (if (.next rs)
                  (let [k (.getString rs 1)
                        v (String. (.getBytes rs 2) "UTF-8")]
                    (recur (conj acc {:key k :text (str/lower-case v) :value v})))
                  (vec acc))))))
        (catch Throwable _ [])))))

(def ^:private stopwords
  #{"the" "and" "for" "with" "that" "this" "from" "into" "must" "have" "been"
    "when" "then" "than" "they" "their" "there" "which" "would" "should" "could"
    "about" "after" "before" "where" "while" "because" "only" "never" "always"
    "docker" "echo" "command" "commands" "output" "does" "doesn" "isn" "not"
    "your" "you" "its" "as" "at" "is" "are" "was" "were" "be" "by"})

(defn- keywords-of
  "The words worth matching on: lowercase, >=4 chars, no stopwords, no PATHS.

  Path components are the biggest trap here. Every command in the engage-box session
  starts `cd /d/cms-aero/cms-devops/Docker/wavesim`, so `cms`, `aero`, `devops`,
  `docker`, `wavesim` appear in EVERY command AND in the store's entry — which made
  every form claim the same rule with a `:why` that was just a file path. Dropping
  path-like tokens and the `docker`/`wavesim` boilerplate leaves the words that
  actually identify the step: `mult.tap`, `rollback`, `nginx`, `provenance`."
  [s]
  (let [words (re-seq #"[a-zA-Z][a-zA-Z_-]{3,}" (str/lower-case (str s)))
        path-parts (->> (re-seq #"/[\w./\-]+" (str s))
                        (str/join " ")
                        (re-seq #"[a-zA-Z][a-zA-Z_-]{3,}")
                        (map str/lower-case)
                        set)]
    (->> words
         (remove stopwords)
         (remove path-parts)
         (remove #{"wavesim" "cms" "aero" "devops" "engage" "wavesim:"})
         set)))

(defn match-rule
  "Find the store entry that best explains `cmd`, or nil.

  Scores by how many of the COMMAND's distinctive words appear in the entry: a rule
  about `mult.tap` matches a command that greps for `Mult.tap`, and a rule about
  rollback tags matches `docker tag ... -prev`. A threshold of 2 hits is deliberate —
  one hit is usually a coincidence (`docker`, `image`), and attaching an unrelated
  rule to a step is worse than attaching none, because the human will believe it."
  [entries cmd]
  (let [kw (keywords-of cmd)]
    (when (seq kw)
      (->> entries
           (map (fn [e]
                  {:entry e
                   :hits (vec (filter #(str/includes? (:text e) %) kw))}))
           ;; PRECISION, not just a hit count. With 2-of-3 words the matcher
           ;; attached 'edn_reader nil guard' to a gitlab curl because both
           ;; mention `read` and `file`. Requiring BOTH halves — at least half the
           ;; command's words AND at least 3 hits — is what stops an unrelated rule
           ;; being glued to a step. A wrong `:why` is worse than a TODO, because
           ;; the human reads it and believes it.
           (map (fn [m]
                  (assoc m :score (count (:hits m))
                           :precision (double (/ (count (:hits m))
                                                 (max 1 (count kw)))))))
           (filter #(and (>= (:score %) 3) (>= (:precision %) 0.5)))
           (sort-by (juxt (comp - :precision) (comp - :score)))
           first))))

(defn- why-of
  "The `:why` for a form: the store's own words where it has any, else an explicit
  TODO naming where the step came from.

  THE TODO IS THE POINT. A drafter that invents a plausible reason is worse than one
  that admits it does not know: the human reviews a document, and a confident wrong
  `:why` is exactly the kind of thing they would not catch."
  [match cmd session-id]
  (if match
    (let [hits (:hits match)
          ;; A store value is often JSON (`{"STANDING_RULES": ["...", "..."]}`), so
          ;; splitting on newlines hands back half a JSON document and the `:why`
          ;; becomes unreadable noise. Pull the QUOTED STRINGS out of the JSON (or
          ;; the prose lines when it is not JSON) and score those instead — they are
          ;; exactly the sentences a human wrote.
          raw (:value (:entry match))
          quoted (->> (re-seq #"\"((?:[^\"\\]|\\.){20,})\"" raw)
                      (map second)
                      (map #(str/replace % #"\\\"" "\"")))
          sentences (if (seq quoted)
                      (map str/trim quoted)
                      (->> (str/split raw #"(?<=[.!?])\s+|\n+")
                           (map str/trim)
                           (remove str/blank?)))
          best (->> sentences
                    (map (fn [s] {:s s
                                  :n (count (filter #(str/includes? (str/lower-case s) %) hits))}))
                    (sort-by (comp - :n))
                    first)]
      (if (and best (pos? (:n best)))
        (str (:s best) "  [rule: " (:key (:entry match)) "]")
        (str "see " (:key (:entry match)))))
    (str "TODO — no rule found in the memory store. The agent did this in session "
         session-id "; confirm WHY before relying on it.")))

;; ---------------------------------------------------------------------------
;; the draft
;; ---------------------------------------------------------------------------

(defn- form-name
  "A stable, readable id for a form: the leading verb plus its object, kebab-cased.
  Stability matters — re-drafting the same session must produce the same ids, or a
  diff between two drafts is unreadable."
  [cmd idx]
  (let [words (->> (str cmd)
                   (re-seq #"[a-zA-Z][a-zA-Z0-9_.-]{2,}")
                   (remove stopwords)
                   (remove #(re-find #"^(h|tmp|d|home|chopper|sbin|bin|usr|etc|var|opt)$" %))
                   (take 3))
        base (if (seq words) (str/lower-case (str/join "-" words)) (str "form-" idx))]
    (-> base
        (str/replace #"[^a-z0-9-]" "-")
        (str/replace #"-+" "-")
        (str/replace #"^-|-$" ""))))

(defn- unique-names
  "Assign each keeper a unique id, in order. Two forms may legitimately reduce to the
  same name (`docker ps` twice), and the format requires unique ids."
  [keepers]
  (loop [xs keepers, seen {}, out []]
    (if (empty? xs)
      out
      (let [c (first xs)
            base (form-name (or (get-in c [:args :command]) (get-in c [:args :path])) (:idx c))
            ;; `(get seen base 0)` — a bare `(seen base)` returns nil for an unseen
            ;; name and `(inc nil)` throws, which is how this NPE'd the whole draft.
            prior (get seen base 0)
            nm (if (zero? prior) base (str base "-" (inc prior)))]
        (recur (rest xs) (assoc seen base (inc prior)) (conj out (assoc c :name nm)))))))

(defn- unquote-cmd
  "The command text, with the shell's own wrapping already handled.

  An ssh call whose far side is `bash -s <<'EOF' ... EOF` collapses to one line with
  literal \n in it. Emitting that as a single (sh ...) line keeps it runnable — the
  heredoc body travels with it — but the `\n` must be written as a real newline in
  the EDN string, which pr-str already does."
  [s]
  (str s))

(defn draft
  "Draft a procedure from a labelled session (`grog.teach/label-session` output).

  `opts`:
    :id         the procedure id (default `drafted`)
    :about      one line; defaults to a TODO naming the session
    :provenance :agent (default) — never claim :human for something a machine wrote
    :entries    store entries from `store-entries`; [] is honest and fine
    :session-id named in every TODO `:why`

  Returns {:id :forms :edn :report}. The CALLER writes the file — see the ns docstring."
  [labelled-session opts]
  (let [id (or (:id opts) "drafted")
        session-id (or (:session-id opts) "?")
        ;; BOTH sources, in precedence order: the digest (explicit triggers) then
        ;; the store (keyword overlap). `:store? false` gives a digest-only draft,
        ;; which is what a project that keeps a digest wants — the blob path is a
        ;; fallback for a project that only has memory entries.
        entries (if (false? (:store? opts)) [] (or (:entries opts) (store-entries)))
        keepers (->> labelled-session
                     (filter #(contains? #{:step :check} (:label %)))
                     ;; A call that is, say, `skill {}` yields an EMPTY command: it
                     ;; is not a shell step, and emitting `(sh "")` produces a form
                     ;; that runs nothing and reports success — the exact failure
                     ;; `check` exists to prevent.
                     (filter #(seq (str/trim (str (or (get-in % [:args :command])
                                                      (get-in % [:args :path]) ""))))))
        named (unique-names keepers)
        ;; A RULE DIGEST OUTRANKS THE STORE. A digest rule declares its own
        ;; triggers, so a hit is evidence; the store is two 5,000-char blobs where
        ;; any three words match somewhere. When the digest has a rule, use it and do
        ;; not consult the blobs at all — mixing them lets a blob hit override an
        ;; explicit trigger, which is backwards.
        rules (or (:rules opts) [])
        why-of-form (fn [cmd]
                      (if-let [r (rules/match rules cmd)]
                        (str (:why r) "  [rule: " (:about r) "]")
                        (why-of (match-rule entries cmd) cmd session-id)))
        expect-of (fn [cmd]
                    (some-> (rules/match rules cmd) :expect))
        forms (for [c named
                    :let [cmd (unquote-cmd (or (get-in c [:args :command])
                                               (get-in c [:args :path])))
                          exp (expect-of cmd)]]
                (if (= :step (:label c))
                  {:kind :step :name (:name c) :why (why-of-form cmd)
                   :mutating true :cmd cmd}
                  ;; A digest rule with an :expect is the ONLY way a drafted
                  ;; observation can be a `check`: the human said what the output
                  ;; must contain, so it can fail. Otherwise it stays a `claim`.
                  (if exp
                    {:kind :check :name (:name c) :why (why-of-form cmd)
                     :expect exp :cmd cmd}
                    {:kind :claim :name (:name c) :why (why-of-form cmd) :cmd cmd})))
        why-digest (count (filter #(rules/match rules (:cmd %)) forms))
        why-store (count (filter #(and (not (rules/match rules (:cmd %)))
                                      (match-rule entries (:cmd %)))
                                forms))
        why-todo (- (count forms) why-digest why-store)
        edn-text
        (str ";; DRAFTED by grog.teach from session " session-id "\n"
             ";;\n"
             ";; NOT a finished procedure. Every :why below came from the project's\n"
             ";; rules.edn or its memory store, or is an explicit TODO. A `claim` is\n"
             ";; REPORTED and never blocks; a `check` gates the run and is emitted only\n"
             ";; where the project's digest supplied the verdict. Run\n"
             ";; `procedure op=check` before `run`, and edit before trusting it.\n"
             ";;\n"
             ";; Provenance is :agent. A human-written procedure keeps :human, and this\n"
             ";; one must not be able to overwrite it by looking the same.\n"
             "(command " id "\n"
             "  :about " (pr-str (or (:about opts)
                                    (str "TODO — what this does; drafted from session " session-id))) "\n"
             "  :provenance :agent\n\n"
             (str/join "\n\n"
                       (for [f forms]
                         (case (:kind f)
                           :step
                           (str "  (step " (:name f) "\n"
                                "    :why " (pr-str (:why f)) "\n"
                                "    :mutating true\n"
                                "    (sh " (pr-str (:cmd f)) "))")

                           :check
                           (str "  (check " (:name f) "\n"
                                "    :why " (pr-str (:why f)) "\n"
                                "    :expect " (pr-str (:expect f)) "\n"
                                "    (sh " (pr-str (:cmd f)) "))")

                           ;; a claim: an observation with no verdict, so it can
                           ;; never fail. That is the honest form for something
                           ;; the drafter could not judge.
                           (str "  (claim " (:name f) "\n"
                                "    :why " (pr-str (:why f)) "\n"
                                "    (sh " (pr-str (:cmd f)) "))"))))
             ")\n")]
    {:id id
     :forms forms
     :edn edn-text
     :report {:steps (count (filter #(= :step (:kind %)) forms))
              :checks (count (filter #(= :check (:kind %)) forms))
              :claims (count (filter #(= :claim (:kind %)) forms))
              :why-from-digest why-digest
              :why-from-store why-store
              :why-todo why-todo
              :dropped (- (count labelled-session) (count keepers))}}))
