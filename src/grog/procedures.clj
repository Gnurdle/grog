(ns grog.procedures
  "PROCEDURES — a work loop written down once, and run again on demand.

  Ported from the babashka prototype (`~/grog-projects/hothouse/scripts/proc.bb`,
  529 lines) which was developed against four real procedures and a self-test. The
  FORMAT IS THE POINT, so it is not redesigned here: a procedure file is EDN whose
  FORM HEAD IS ITS TYPE —

    (command <id> :about 'one line' (input …) (check …) (claim …) (step …))
    (input   <name> :required true :desc 'what it is')
    (check   <as>   :why 'why it must hold' :expect 'ok'   (sh 'one command'))
    (claim   <as>   :why 'why this is claimed' :expect '200'  (sh 'one command'))
    (step    <id>   :why 'why this step exists' :mutating true (sh 'one command'))
    (sh      'one shell line')
    (include 'lib/box.edn')

  …and `resources/procedures/digest.edn` is the single hand-maintained CONTRACT
  for every form and attribute. This namespace LOADS that contract; it does not
  restate it. If the two ever disagree, the digest is right and this file is a bug.

  WHY IT EXISTS. An agent's answer is expensive and unrepeatable; a procedure it
  leaves behind is free and repeatable, and it verifies itself before it touches
  anything. Grog's whole thesis is capability-as-data, and the thinnest part of it
  was that the capability had to be written by hand.

  TWO DEFECTS INHERITED FROM THE PROTOTYPE, FIXED HERE, NOT PORTED —
  `proc.digest` documented `:when` (run this step only if an earlier one
  succeeded) and `:each` (re-run a check once per matching step id), and the
  prototype's runner implemented NEITHER: it silently ran everything
  unconditionally. A procedure could declare conditional execution and get
  unconditional execution, which is the same documentation-vs-behaviour
  contradiction that let a dead skill loader ship twice. In this port both are
  implemented and `check` validates them, so a `:when` naming a step that does
  not exist is an ERROR at `check` time rather than a silent no-op at `run` time.

  WHAT WAS ADDED (not in the prototype):
    * run history, in the project's own memory store
      (`procedure.<id>.run.<UTC>`), because the useful question is `when did this
      last pass, and what changed since?`
    * `:provenance` (:agent | :human), so an agent-written procedure can never
      silently overwrite one a human wrote.
    * per-step confirmation for `:mutating` steps, instead of one blanket
      `--yes` that unlocked every mutating step in the run. A procedure runs
      unattended by definition, so `--yes` says `yes to all` only when asked."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [edamame.core :as edm]
            [sci.core :as sci]
            [grog.procedure-history :as history])
  (:import (java.io File)
           (java.lang ProcessBuilder ProcessHandle)
           (java.util.concurrent TimeUnit)))

;; ---------------------------------------------------------------------------
;; where procedures live
;; ---------------------------------------------------------------------------

(def ^:private default-dir-name "procedures")

(defn procedures-dir
  "The directory for a project's procedures: `<project dir>/procedures/`.

  Per project, beside `notes/`, `dialog/` and `state/` — a procedure is a work
  loop for ONE project's systems, and copying it into another project would carry
  a deploy target with it."
  ^File [project-dir]
  (io/file (str project-dir) default-dir-name))

(defn- file-for ^File [dir name]
  (io/file (str dir) (str name ".edn")))

(def ^:private digest-resource "procedures/digest.edn")

(defn digest
  "The format contract, loaded from the classpath (so it ships in the jar)."
  []
  (or (some-> (io/resource digest-resource) slurp edn/read-string)
      (throw (ex-info (str "the procedure format contract is missing from the "
                           "classpath: " digest-resource)
                      {:resource digest-resource}))))

;; ---------------------------------------------------------------------------
;; reading a procedure file as FORMS
;; ---------------------------------------------------------------------------

(defn- read-forms
  "All top-level forms of `path`, every nested form LOCATED (:file/:line), and
  every `(include ...)` spliced in at ANY depth.

  Three reader options matter, and each one is a defect if wrong:
    :auto-resolve identity - otherwise `input` resolves to `user/input` and
      stops matching its own form type, so every (input ...) is invisible.
    :location? - a diagnostic on a NESTED form must name a line, not a bare `:3`.
    :deref/:fn true - the digest's `[:fn (fn [x] ...)]` validator terms are CODE.
  Includes are spliced at any depth because wave writes them nested inside
  (command ...); expanding only top-level includes leaves a nested (include ...)
  that `check` then rejects as an unknown form."
  ([path] (read-forms path []))
  ([path seen]
   (let [f (io/file (str path))]
     (when-not (.exists f)
       (throw (ex-info (str "cannot resolve include " path)
                       {:file-name (str (first (reverse seen))) :missing (str path)})))
     (when (some #(= (.getCanonicalPath ^File f) (.getCanonicalPath ^File %)) seen)
       (throw (ex-info (str "circular include: " (.getName f)) {:file-name (str path)})))
     (let [opts {:all true
                 :row-key :line :col-key :column
                 :location? (fn [x] (or (seq? x) (vector? x)))
                 :deref true :fn true
                 :auto-resolve (fn [_ sym] sym)
                 :read-cond :allow}
           forms (edm/parse-string-all (slurp f) opts)
           seen' (conj seen f)
           splice (fn splice [form]
                    (cond
                      (and (seq? form) (= 'include (first form)))
                      (let [spec (second form)
                            base (.getParent f)
                            resolved (or (when (.exists (io/file base (str spec)))
                                           (io/file base (str spec)))
                                         (io/file (str spec)))]
                        (read-forms (str resolved) seen'))
                      (seq? form) [(with-meta (apply list (mapcat splice form)) (meta form))]
                      (vector? form) [(vec (mapcat splice form))]
                      (map? form) [(into {} (map (fn [[k v]] [k (first (splice v))]) form))]
                      (set? form) [(set (mapcat splice form))]
                      :else [form]))
           located (fn located [form]
                     (cond
                       (seq? form) (vary-meta (apply list (map located form))
                                              merge (meta form) {:file-name (str f)})
                       (vector? form) (mapv located form)
                       (instance? clojure.lang.IObj form)
                       (vary-meta form assoc :file-name (str f))
                       :else form))]
       (vec (mapcat (fn [form] (map located (splice form))) forms))))))

(defn form-type [form]
  (when (and (seq? form) (symbol? (first form))) (first form)))

(defn attrs-of
  "A form's keyword attributes, its leading positional, and its nested body.

  Attributes and the positional may INTERLEAVE — the format writes
  `(input tag :required true :desc ...)` — so walk with an index rather than
  assuming the positional comes first. (Assuming it first silently loses `tag` and
  then reports a procedure as missing an input it declares.)"
  [form]
  (let [xs (vec (rest form))
        n (count xs)]
    (loop [i 0 acc {:attrs {} :positional nil :body []}]
      (if (>= i n)
        acc
        (let [x (nth xs i)
              nxt (when (< (inc i) n) (nth xs (inc i)))]
          (cond
            (seq? x) (recur (inc i) (update acc :body conj x))
            (and (keyword? x) (some? nxt) (not (seq? nxt)))
            (recur (+ i 2) (update acc :attrs assoc x nxt))
            (keyword? x) (recur (inc i) (update acc :attrs assoc x true))
            :else (recur (inc i) (assoc acc :positional x))))))))

(defn- form-id-of [form]
  (let [{:keys [positional attrs]} (attrs-of form)]
    (or (some-> (:id attrs) str) (some-> positional str))))

(defn- command-of [forms]
  (first (filter #(= 'command (form-type %)) forms)))

(defn expand
  "Flatten a `(command …)` into a map of every nested form, by type.

  EVERY nested list is collected, including one whose head is not a form type, so
  a typo'd `(sep …)` is reported by `check` instead of being silently skipped —
  which is the one failure this whole file exists to prevent: a loop that
  'passes' having run nothing."
  [cmd]
  (let [{:keys [attrs body]} (attrs-of cmd)
        expand-form (fn expand-form [form]
                      (if-not (seq? form)
                        (if (coll? form) (mapcat expand-form form) [])
                        (cons {:type (form-type form)
                               :id (form-id-of form)
                               :as (or (:as (attrs-of form)) (form-id-of form))
                               :attrs (:attrs (attrs-of form))
                               :file (-> form meta :file-name)
                               :line (-> form meta :line)
                               :body (:body (attrs-of form))}
                              (mapcat expand-form form))))
        all (vec (mapcat expand-form body))]
    {:id (some-> (second cmd) str)
     :title (:title attrs)
     :about (:about attrs)
     :attrs attrs
     :all (filterv :type all)
     :inputs (filterv #(= 'input (:type %)) all)
     :checks (filterv #(= 'check (:type %)) all)
     :claims (filterv #(= 'claim (:type %)) all)
     :steps  (filterv #(= 'step (:type %)) all)}))

(defn load-procedure
  "Read `<dir>/<name>.edn` and expand it. Returns nil when there is no such file."
  [dir name]
  (let [f (file-for dir name)]
    (when (.exists f)
      (expand (command-of (read-forms f))))))

(defn list-procedures
  "Every readable procedure in `dir`, as {:id :about :file} rows, sorted by id.
  A file that will not parse is REPORTED rather than skipped: a procedure that
  vanishes from the list is worse than one that shows up broken."
  [dir]
  (let [^File d (io/file (str dir))]
    (if-not (.isDirectory d)
      []
      (for [^File f (sort-by #(.getName ^File %) (.listFiles d))
            :when (and (.isFile f) (str/ends-with? (.getName f) ".edn"))]
        (let [name (str/replace (.getName f) #"\.edn$" "")]
          (try
            (let [p (expand (command-of (read-forms f)))]
              {:id (:id p) :about (:about p) :file (.getPath f)
               :inputs (count (:inputs p)) :checks (count (:checks p))
               :claims (count (:claims p)) :steps (count (:steps p))
               :provenance (:provenance (:attrs p))})
            (catch Throwable e
              {:id name :error (.getMessage e) :file (.getPath f)})))))))

;; ---------------------------------------------------------------------------
;; check — every problem findable before anything runs
;; ---------------------------------------------------------------------------

(defn- validator-ok?
  "Run a validator TERM against a value. `[:fn <s-expression>]` is a bespoke
  predicate kept as code in the contract; sci compiles it in an EMPTY context, so
  a term cannot reach grog's own namespaces (the prototype's rule, kept)."
  [term v]
  (cond
    (vector? term)
    (let [[tag fexpr] term
          f (when (= :fn tag)
              (try (sci/eval-form (sci/init {}) fexpr)
                   (catch Exception e
                     (throw (ex-info (str "digest: bad validator term: " (ex-message e))
                                     {:term term})))))]
      (if f (boolean (f v)) true))
    :else true))

(declare substitute)

(defn- step-ids
  "The ids of the `(step …)` forms — what `:when` and `:each` may name."
  [proc]
  (->> (:steps proc) (keep :id) set))

(defn check-procedure
  "Every problem findable before the procedure runs. Empty vector = runnable.

  Beyond the digest's own structural rules this enforces the two attributes the
  prototype DOCUMENTED AND IGNORED, so they cannot be inert again:
    :when — must name a step id that exists (a typo'd guard would otherwise mean
            `always run`, which is the opposite of what was asked for)
    :each — must be on a :check (not a :step), and its prefix must match at least
            one step id, or it re-runs zero times and silently verifies nothing."
  [proc proc-name]
  (let [contract (digest)
        form-specs (:forms contract)
        problems (atom [])
        add! (fn [& xs] (swap! problems conj (apply str (map str xs))))
        specs (into {} (map (fn [[k v]] [(clojure.core/name k) v]) form-specs))
        declared (set (map :id (:inputs proc)))
        sids (step-ids proc)
        check-form!
        (fn [f]
          (let [t (name (:type f))
                spec (get specs t)]
            (if (nil? spec)
              (add! (:file f) ":" (:line f) " — unknown form (" t " …); the digest knows: "
                    (str/join ", " (sort (keys specs))))
              (do
                (doseq [k (keys (:attrs f))
                        :when (not (contains? (:attrs spec) k))]
                  (add! (:file f) ":" (:line f) " — (" t " …) unknown attribute " k
                        " (known: " (str/join ", " (sort (map name (keys (:attrs spec))))) ")"))
                (doseq [[k a] (:attrs spec)
                        :when (and (:required a) (not (contains? (:attrs f) k)))]
                  (add! (:file f) ":" (:line f) " — (" t " …) needs " k " — " (:help a)))
                (doseq [[k a] (:attrs spec)
                        :when (and (contains? (:attrs f) k) (:validator a))]
                  (let [v (get (:attrs f) k)
                        term (get-in contract [:meta/validators (:validator a)])]
                    (when (and term (not (validator-ok? term v)))
                      (add! (:file f) ":" (:line f) " — (" t " …) " k " " (pr-str v)
                            " fails " (:validator a)))))
                (when (contains? (set (:body (get form-specs (symbol t)))) (symbol "sh"))
                  (let [shs (filter #(= 'sh (form-type %)) (:body f))]
                    (when (not= 1 (count shs))
                      (add! (:file f) ":" (:line f) " — (" t " " (:id f)
                            ") has " (count shs) " (sh …) forms; it needs exactly one"))))))))]
    (when-not (= proc-name (:id proc))
      (add! "the file is " proc-name ".edn but (command " (:id proc) " …) — they must agree"))
    (when (str/blank? (str (:about proc)))
      (add! "the (command …) has no :about — it is the row in `list`"))
    (doseq [f (:all proc)] (check-form! f))
    ;; --- THE TWO ATTRIBUTES THE PROTOTYPE DOCUMENTED AND IGNORED ---------
    ;; Enforced here so they can never be inert again: a `:when` naming a step
    ;; that does not exist would mean ALWAYS RUN (the opposite of the intent),
    ;; and an `:each` matching no step would re-run zero times and verify nothing.
    (doseq [s (:steps proc)
            :when (contains? (:attrs s) :when)]
      (let [w (str/trim (str (:when (:attrs s))))]
        (when-not (contains? sids w)
          (add! (:file s) ":" (:line s) " — (step " (:id s) " :when " w
                ") names no step; known steps: " (str/join ", " (sort sids))
                " — an unmatched :when would mean ALWAYS RUN"))))
    (doseq [c (:checks proc)
            :when (contains? (:attrs c) :each)]
      (let [pfx (str (:each (:attrs c)))]
        (when-not (some #(str/starts-with? (str %) pfx) sids)
          (add! (:file c) ":" (:line c) " — (check " (:as c) " :each " pfx
                ") matches no step id, so it would re-run zero times and verify nothing"))))
    (doseq [f (:all proc)
            :when (and (contains? (:attrs f) :each) (not= 'check (:type f)))]
      (add! (:file f) ":" (:line f) " — :each is only valid on a (check …) form"))

    ;; ${name} refs must be declared inputs
    (let [refs (atom #{})
          scan (fn scan [x]
                 (cond (string? x)
                       (doseq [[_ n] (re-seq #"\$\{([A-Za-z0-9_-]+)\}" x)] (swap! refs conj n))
                       (seq? x) (doseq [y x] (scan y))
                       (coll? x) (doseq [y x] (scan y))))]
      (doseq [f (concat (:checks proc) (:claims proc) (:steps proc))] (scan f))
      (doseq [n @refs
              :when (and (not (contains? declared n))
                         ;; `__step` is SUPPLIED BY THE RUNNER for a check with
                         ;; `:each` — not by an input. Without this exemption
                         ;; every `:each` check is reported invalid, so a
                         ;; documented feature could not be used at all.
                         (not= "__step" n))]
        (add! "uses ${" n "} but no (input " n " …) declares it")))
    (doseq [[id n] (frequencies (keep :id (concat (:checks proc) (:claims proc) (:steps proc))))]
      (when (> n 1) (add! "the id " (pr-str id) " appears " n " times")))
    (doseq [i (:inputs proc)
            :when (and (:required (:attrs i)) (contains? (:attrs i) :default))]
      (add! "(input " (:id i) " …) is :required and has a :default — pick one"))
    (when (empty? (:steps proc)) (add! "no (step …) forms"))
    ;; :provenance — WHO wrote this procedure. Not decoration: an agent-written
    ;; procedure must never silently overwrite one a human wrote, and that
    ;; decision needs the fact recorded at write time.
    (when-let [pv (:provenance (:attrs proc))]
      (when-not (contains? #{:agent :human} pv)
        (add! "(command …) :provenance " (pr-str pv)
              " — must be :agent or :human")))
    (vec @problems)))

;; ---------------------------------------------------------------------------
;; substitution and execution
;; ---------------------------------------------------------------------------

(defn- substitute [s vars]
  (if-not (string? s)
    s
    (str/replace s #"\$\{([A-Za-z0-9_-]+)\}"
                 (fn [[whole n]] (if (contains? vars n) (str (get vars n)) whole)))))

(defn substitution-vars
  "name -> value for `${name}`. Inputs resolve in DECLARATION ORDER, so a
  `:default` may reference an input declared before it (the default string
  itself is substituted the same way)."
  [proc]
  (let [decl (reduce (fn [acc i]
                       (let [n (name (:id i))
                             d (substitute (str (get (:attrs i) :default "")) acc)]
                         (assoc acc n d)))
                     {} (:inputs proc))]
    (into decl
          (for [[k v] (:attrs proc) :when (not= :dir k)]
            [(name k) (str v)]))))

(defn merge-inputs
  "Apply caller-supplied inputs over the defaults, REFUSING an undeclared name and
  REFUSING a missing `:required` one.

  Two silent failures are prevented here, and both ship the wrong thing:

    * a typo'd `tagg=…` leaving the default in place is how a deploy ships
      yesterday's tag and reports success;
    * a `:required` input with nothing supplied became the EMPTY STRING, so
      `${tag}` substituted to nothing and `docker save image:` is a plausible-looking
      command that fails deep inside — or worse, on a `rm -rf ${dir}/`, does not.
      The format says `:required` is 'prompt on stdin when not given'; a caller with
      no way to prompt must SAY SO rather than substitute a blank."
  [proc supplied]
  ;; NORMALISE BOTH SIDES. `declared` was already strings via `name`, and the return
  ;; value below already coerced with `name` — but `unknown` and `missing` compared
  ;; the RAW supplied keys, so a caller passing keyword keys (which is what JSON
  ;; produces, and what the `procedure` tool passed) was told those names were
  ;; unknown while the message printed the same names as declared. Normalising here
  ;; means any caller, not just the tool, is safe against that shape.
  (let [supplied (into {} (map (fn [[k v]] [(name k) v]) supplied))
        declared (set (map (fn [i] (name (:id i))) (:inputs proc)))
        unknown (remove declared (keys supplied))
        missing (->> (:inputs proc)
                     (filter #(and (:required (:attrs %))
                                   (not (contains? supplied (name (:id %))))
                                   (not (contains? (:attrs %) :default))))
                     (map #(name (:id %))))]
    (when (seq unknown)
      (throw (ex-info (str "unknown input(s): " (str/join ", " (sort unknown))
                           "; this procedure declares: "
                           (str/join ", " (sort declared)))
                      {:unknown (vec unknown) :declared (vec (sort declared))})))
    (when (seq missing)
      (throw (ex-info (str "missing required input(s): " (str/join ", " (sort missing))
                           " — pass " (str/join " " (map #(str % "=…") (sort missing))))
                      {:missing (vec (sort missing))})))
    (merge (substitution-vars proc)
           (into {} (map (fn [[k v]] [(name k) (str v)]) supplied)))))

(defn- run-cmd
  "Run one command via `bash -c` with a REAL timeout.

  `bash -c` (not a tokenised command) because the format's whole point is that a
  step is one shell line: pipes, `&&`, and heredocs must work.
  The timeout is enforced by destroying the tree, because a child that is itself
  a shell will not die from `destroy` alone."
  [cmd timeout-ms]
  (let [t0 (System/currentTimeMillis)
        pb (doto (ProcessBuilder. ^java.util.List ["bash" "-c" cmd])
             (.redirectErrorStream false))
        p (.start pb)
        done? (.waitFor p (long (or timeout-ms 3600000)) TimeUnit/MILLISECONDS)]
    (if-not done?
      (do ;; Kill the DESCENDANTS first, then the shell. A `bash -c` step spawns
          ;; children of its own, and destroying only the shell leaves them
          ;; running — a timed-out step that keeps mutating after it "failed".
          (let [h (.toHandle p)]
            (doseq [d (reverse (vec (.toArray (.descendants h))))]
              (try (.destroyForcibly ^ProcessHandle d) (catch Throwable _ nil)))
            (try (.destroyForcibly h) (catch Throwable _ nil)))
          {:exit nil :timed-out true :out "" :err (str "killed after " timeout-ms " ms")
           :ms (- (System/currentTimeMillis) t0)})
      (let [out (slurp (.getInputStream p))
            err (slurp (.getErrorStream p))]
        {:exit (.exitValue p) :timed-out false :out out :err err
         :ms (- (System/currentTimeMillis) t0)}))))

(defn- verdict [{:keys [attrs]} out]
  (let [{:keys [expect not-expect]} attrs]
    (cond (and expect (not (str/includes? (str out) (str expect))))
          (str "expected the output to contain " (pr-str expect))
          (and not-expect (str/includes? (str out) (str not-expect)))
          (str "expected the output NOT to contain " (pr-str not-expect)))))

(defn- run-form
  "Run one check/claim/step. Returns nil on success, else why it failed.

  `approve` is called for a `:mutating` step when the caller has not granted
  blanket `:yes`. It receives the step and returns truthy to proceed — so a
  procedure that touches a system asks per step, and `--yes` is the only way to
  say `all of them`."
  [form vars {:keys [yes? approve emit]}]
  (let [{:keys [attrs body]} form
        sh (first (filter #(= 'sh (form-type %)) body))
        cmd (substitute (second sh) (assoc vars "__name" (:name form)))]
    (cond
      (and (:mutating attrs) (not yes?)
           (not (try (approve form) (catch Throwable _ false))))
      (do (emit {:kind :procedure
                 :text (str "      $ " cmd "\n      → :mutating true and not approved — NOT RUN")})
          "mutating and not approved")

      :else
      (let [r (run-cmd cmd (:timeout attrs))
            out (str (:out r) (:err r))
            bad (cond (:timed-out r)
                      (str "timed out after " (:timeout attrs) " ms — a killed step has NOT passed")
                      (not= 0 (:exit r)) (str "exit " (:exit r))
                      :else (verdict form out))]
        (emit {:kind :procedure
               :text (format "      %s → %s (%s ms)" (:as form)
                             (if bad (str "FAILED: " bad) "ok") (:ms r))
               :out (:out r) :err (:err r)})
        bad))))

;; ---------------------------------------------------------------------------
;; run — the gate, then the steps, with :when honoured
;; ---------------------------------------------------------------------------

(defn- selected
  "The forms the caller asked for, numbered so `--from N` can resume after a
  failure.

  An empty selection is an ERROR **only when there was something to select**. A
  procedure that is entirely `(check …)` forms has no steps, so `selected` over it is
  legitimately empty and refusing it made every such procedure unrunnable — a real
  deploy was refused with 'the selection matched nothing — forms are: ' followed by
  nothing. An empty INPUT is not a caller error; a caller naming something that
  matches nothing is."
  [forms {:keys [only from]}]
  (let [chosen (filter (fn [f]
                         (and (or (not only)
                                  (some #{(str (::n f)) (str (:id f))} only))
                              (or (not from) (>= (::n f) from))))
                       forms)]
    (when (and (seq forms) (empty? chosen))
      (throw (ex-info (str "the selection matched nothing — forms are: "
                           (str/join ", " (map (fn [f] (str (:id f) "(#" (::n f) ")")) forms)))
                      {:only only :from from})))
    chosen))

(defn run-procedure-raw
  "The runner proper. Callers should use `run-procedure`, which also RECORDS the run;
  history written at every call site is history that eventually stops being written at
  one of them.

  Returns

    {:id :status :check-failures :ran :failed :failed-steps :stopped-at
     :resume-from :duration-ms}

  `:status` is `:refused` (a check failed, so NOTHING ran), `:failed` (a step
  failed, and `:resume-from` names the position to resume at), or `:ok`.

  Options:
    :inputs   {\"tag\" \"20261123\"} — merged over the defaults; an undeclared
              name is REFUSED rather than ignored (a typo that leaves the default
              in place is how a deploy ships yesterday's tag and reports success)
    :yes?     true              — approve EVERY :mutating step
    :approve  (fn [step])       — approve one at a time; truthy to proceed
    :only / :from               — a subset, by step id or by sequence number
    :emit     (fn [{:kind :procedure :text …}])"
  [proc opts]
  (let [inputs (:inputs opts)
        yes? (:yes? opts)
        approve (or (:approve opts) (constantly false))
        emit (or (:emit opts) (fn [_]))
        only (:only opts)
        from (:from opts)
        vars (merge-inputs proc (or inputs {}))
        all-forms (concat (:checks proc) (:claims proc) (:steps proc))
        numbered (mapv (fn [i f] (assoc f ::n (inc i))) (range) all-forms)
        plan (selected numbered (when (or only from) {:only only :from from}))
        checks (filter #(= 'check (:type %)) plan)
        claims (filter #(= 'claim (:type %)) plan)
        steps (filter #(= 'step (:type %)) plan)
        ctx {:yes? yes? :approve approve :emit emit}
        step-ids (mapv :id (:steps proc))
        each-targets (fn [prefix]
                       (let [ms (filter #(str/starts-with? (str %) (str prefix)) step-ids)]
                         (if (seq ms) ms [nil])))
        t0 (System/currentTimeMillis)
        check-failures (atom 0)]
    (emit {:kind :procedure
           :text (str "procedure " (:id proc)
                      " — " (or (:title (:attrs proc)) (:id proc))
                      "\n  " (:about proc))})
    ;; --- the gate: every check must pass, or NOTHING runs ---------------
    (doseq [c checks
            :let [targets (if-let [p (:each (:attrs c))] (each-targets p) [nil])]
            t targets
            :when (run-form c (cond-> vars t (assoc "__step" (str t))) ctx)]
      (swap! check-failures inc))
    ;; claims are REPORTED, never blocking — that is the whole distinction
    (doseq [c claims]
      (when (run-form c vars ctx)
        (emit {:kind :procedure
               :text "        (a CLAIM — reported, not blocking)"})))
    (if (pos? @check-failures)
      (do (emit {:kind :procedure
                 :text (str "\nNothing was run: " @check-failures
                            " check(s) failed.")})
          {:id (:id proc) :status :refused :check-failures @check-failures
           :ran 0 :failed 0 :duration-ms (- (System/currentTimeMillis) t0)})
      (let [failed (atom [])
            ran (atom 0)]
        ;; THE LOOP STOPS AT THE FIRST FAILING STEP — but it still REPORTS every
        ;; step it did not reach. Not a preference: a step that mutates a system and
        ;; fails has left that system in an unknown state, and carrying on applies
        ;; the NEXT mutation to a state nobody verified. (The bench self-test has a
        ;; step literally named `never-reached` to prove it; the first run of this
        ;; port ran it.) Equally, a step silently absent from the log is how an
        ;; operator concludes a run was complete when it was not.
        (let [causes (atom {})]   ; step id -> why it did not run
          (doseq [s steps]
            (let [guard (str/trim (str (:when (:attrs s))))
                  failed-ids (set @failed)
                  blocked-by (when (and (seq guard) (contains? failed-ids guard)) guard)]
              (cond
                ;; something already failed: nothing else runs, and the reason is
                ;; recorded per step (a :when guard is the more precise reason)
                (seq @failed)
                (do (swap! causes assoc (str (:id s))
                           (if blocked-by
                             (str "SKIPPED (:when " blocked-by " did not succeed)")
                             (str "NOT RUN (the run stopped at " (first @failed) ")")))
                    (emit {:kind :procedure
                           :text (format "      %s → %s"
                                         (:id s)
                                         (if blocked-by
                                           (str "SKIPPED (:when " blocked-by " did not succeed)")
                                           (str "NOT RUN (stopped at " (first @failed) ")")))}))

                ;; nothing has failed yet — :when may still block this one
                blocked-by
                (do (swap! causes assoc (str (:id s))
                           (str "SKIPPED (:when " blocked-by " did not succeed)"))
                    (emit {:kind :procedure
                           :text (format "      %s → SKIPPED (:when %s did not succeed)"
                                         (:id s) blocked-by)}))

                :else
                (do (swap! ran inc)
                    (when-let [bad (run-form s vars ctx)]
                      (swap! failed conj (str (:id s)))
                      (emit {:kind :procedure
                             :text (str "\nStopped at step " (:id s)
                                        ". Fix it, then resume with :from "
                                        (inc (::n s)))}))))))
          (let [fail-ids @failed
                stopped (first fail-ids)
                step-of (first (filter #(= (str (:id %)) (str stopped)) steps))]
            {:id (:id proc)
             :causes @causes
             :status (if (seq fail-ids) :failed :ok)
             :check-failures 0
             :ran @ran
             :failed (count fail-ids)
             :failed-steps fail-ids
             :not-run (vec (sort (keys @causes)))
             :stopped-at stopped
             :resume-from (when step-of (inc (::n step-of)))
             :duration-ms (- (System/currentTimeMillis) t0)}))))))

(defn run-procedure
  "Run a procedure AND record the run in the project's history.

  This is the entry point every caller should use — the tool, the CLI, a chron job —
  because a run that leaves no trace is indistinguishable from a run that never
  happened. Pass `:record? false` for a dry run that must not pollute the history
  (a `check`-only probe, or a test).
  "
  [proc opts]
  (let [res (run-procedure-raw proc opts)]
    (when (not= false (:record? opts))
      (try (history/record-run! (:id proc) res)
           ;; history is a convenience; it must never fail a run that succeeded
           (catch Throwable _ nil)))
    res))
