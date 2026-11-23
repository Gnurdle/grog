(ns grog.teach.rules
  "A project's RULE DIGEST — `~/grog-projects/<proj>/rules.edn` — and the matching
  that turns it into a step's `:why`.

  WHY THIS EXISTS, measured. Drafting from a session recovered 12 of 12 commands but
  only **17%** of the reasoning, even with the whole memory store available. The
  store was not empty; it was the wrong shape: two 5,000-character JSON blobs, and
  any three words from a command appear SOMEWHERE in a blob that size. A haystack
  cannot be a lookup key.

  So a digest inverts the search. The rule declares its own TRIGGERS as regexes
  matched against the command text:

      (rule rollback-tag
        :about   \"re-tag the running image before a same-tag load\"
        :why     \"docker load over a colliding tag MOVES the tag and leaves the
                  previous content only as <none>, where a prune reaps it\"
        :matches (\"docker\\\\s+tag\" \"-prev\")
        :because \"measured 2026-11-18\")

  Four words in that rule beat a 5,000-character keyword match, and — this is the
  part that matters — a MISS is now meaningful. A command no rule triggers is a
  command with no known reason, which is exactly what a TODO should say.

  THE FORMAT CONTRACT is `resources/procedures/rules-digest.edn`, loaded rather than
  restated (the same rule as the procedure digest: if the two disagree, the contract
  is right and this namespace is a bug)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [edamame.core :as edm]
            [sci.core :as sci]))

(def digest-resource "procedures/rules-digest.edn")

(defn digest
  "The format contract for a rule digest, from the classpath."
  []
  (or (some-> (io/resource digest-resource) slurp edn/read-string)
      (throw (ex-info (str "the rule-digest contract is missing from the classpath: "
                           digest-resource)
                      {:resource digest-resource}))))

;; ---------------------------------------------------------------------------
;; reading a digest
;; ---------------------------------------------------------------------------

(defn- attr-map
  "The keyword attributes of a form, plus its nested body."
  [form]
  (let [xs (vec (rest form))]
    (loop [i 0 attrs {} body []]
      (if (>= i (count xs))
        {:attrs attrs :body body}
        (let [x (nth xs i)
              nxt (when (< (inc i) (count xs)) (nth xs (inc i)))]
          (cond
            (seq? x) (recur (inc i) attrs (conj body x))
            (and (keyword? x) (some? nxt)) (recur (+ i 2) (assoc attrs x nxt) body)
            :else (recur (inc i) attrs body)))))))

(defn rules-path
  "A project's digest: `<project dir>/rules.edn`."
  [project-dir]
  (io/file (str project-dir) "rules.edn"))

(defn read-rules
  "Every `(rule …)` form in a project's digest, as

    [{:id \"rollback-tag\" :about … :why … :matches [<Pattern> …] :expect …}]

  Returns [] when there is no digest — a project without one is normal and must not
  be an error, because every `:why` then becomes an honest TODO.

  A rule whose trigger will not compile is DROPPED and reported, not silently kept:
  a rule that can never fire looks identical to a rule with nothing to say."
  [project-dir]
  (let [f (rules-path project-dir)]
    (if-not (.exists ^java.io.File f)
      []
      (let [forms (edm/parse-string-all
                   (slurp f)
                   {:all true :auto-resolve (fn [_ s] s)
                    :location? (fn [x] (seq? x))})
            ;; the file is `{:rules [(rule …) …]}` because a top-level MAP lets
            ;; `:meta` sit beside it later; walk into it rather than requiring a
            ;; bare sequence of forms. `(rule …)` at the top level also works, for a
            ;; digest that carries nothing else.
            all (concat (mapcat (fn [f]
                                  (cond
                                    (and (map? f) (seq (:rules f))) (:rules f)
                                    (and (seq? f) (= 'rule (first f))) [f]
                                    :else []))
                                forms)
                        [])
            rules (filter #(and (seq? %) (= 'rule (first %))) all)]
        (for [r rules
              :let [id (some-> (second r) str)
                    {:keys [attrs]} (attr-map r)
                    pats (keep (fn [p]
                                 (try (re-pattern (str p))
                                      (catch Exception _ nil)))
                               (or (:matches attrs) []))]]
          {:id id
           :about (:about attrs)
           :why (:why attrs)
           :because (:because attrs)
           :expect (:expect attrs)
           :matches pats
           :dropped-patterns (- (count (or (:matches attrs) [])) (count pats))})))))

;; ---------------------------------------------------------------------------
;; validating a digest — the same contract discipline as a procedure
;; ---------------------------------------------------------------------------

(defn- validator-ok? [term v]
  (if (and (vector? term) (= :fn (first term)))
    (let [f (try (sci/eval-form (sci/init {}) (second term))
                 (catch Exception e
                   (throw (ex-info (str "rules digest: bad validator term: " (ex-message e))
                                   {:term term}))))]
      (boolean (f v)))
    true))

(defn check-digest
  "Every problem with a project's digest. Empty = usable.

  The two that matter: a rule with NO `:matches` never fires, and a duplicated id
  makes a `:why` reference ambiguous. Both are silent failures otherwise — the digest
  loads, the drafter runs, and every `:why` is a TODO with no clue why."
  [project-dir]
  (let [f (rules-path project-dir)]
    (cond
      (not (.exists ^java.io.File f)) []
      :else
      (let [contract (digest)
            form-specs (:forms contract)
            spec (get form-specs 'rule)
            problems (atom [])
            add! (fn [& xs] (swap! problems conj (apply str (map str xs))))
            forms (try
                    (edm/parse-string-all
                     (slurp f)
                     {:all true :auto-resolve (fn [_ s] s)
                      :location? (fn [x] (seq? x))})
                    (catch Exception e
                      (add! "the digest does not parse: " (ex-message e))
                      nil))
            ;; the file is `{:rules [(rule …) …]}` because a top-level MAP lets
            ;; `:meta` sit beside it later; walk into it rather than requiring a
            ;; bare sequence of forms. `(rule …)` at the top level also works, for a
            ;; digest that carries nothing else.
            all (concat (mapcat (fn [f]
                                  (cond
                                    (and (map? f) (seq (:rules f))) (:rules f)
                                    (and (seq? f) (= 'rule (first f))) [f]
                                    :else []))
                                forms)
                        [])
            rules (filter #(and (seq? %) (= 'rule (first %))) all)]
        (when forms
          (doseq [r rules
                  :let [{:keys [attrs]} (attr-map r)
                        id (str (second r))
                        line (-> r meta :line)]]
            (doseq [[k a] (:attrs spec)
                    :when (and (:required a) (not (contains? attrs k)))]
              (add! "line " line " — (rule " id ") needs " k " — " (:help a)))
            (doseq [[k a] (:attrs spec)
                    :when (and (contains? attrs k) (:validator a))]
              (let [term (get-in contract [:meta/validators (:validator a)])]
                (when (and term (not (validator-ok? term (get attrs k))))
                  (add! "line " line " — (rule " id ") " k " fails " (:validator a)
                        (when (= :compilable (:validator a))
                          " — a trigger that will not compile never fires")))))
            ;; `:matches` is REQUIRED by the contract, but a form missing it is not
            ;; caught by the coerce path (there is nothing to coerce), so check it
            ;; EXPLICITLY: a rule with no trigger never fires, which is
            ;; indistinguishable from a rule with nothing to say.
            (when (or (not (contains? attrs :matches)) (empty? (:matches attrs)))
              (add! "line " line " — (rule " id ") has no :matches; it can never fire")))
          (doseq [[id n] (frequencies (keep #(some-> % second str) rules))
                  :when (> n 1)]
            (add! "the rule id " (pr-str id) " appears " n " times")))
        (vec @problems)))))

;; ---------------------------------------------------------------------------
;; matching a command
;; ---------------------------------------------------------------------------

(defn match
  "The rule whose trigger matches `cmd`, or nil.

  LONGEST-MATCHING-TRIGGER WINS rather than first-in-file, so a specific rule
  (`docker\\s+tag[^&]*-prev`) beats a general one (`docker\\s+tag`) regardless of the
  order a human happened to write them — file order should not decide meaning, or
  adding a rule at the top silently changes what an existing one covers.

  `:expect` presence does not affect matching; it only decides whether the drafter
  can emit a `check` instead of a `claim`."
  [rules cmd]
  (let [cmd (str cmd)]
    (->> rules
         (keep (fn [r]
                 (let [hits (filter #(re-find % cmd) (:matches r))]
                   (when (seq hits)
                     {:rule r
                      ;; longer pattern = more specific; tie-break on how many matched
                      :weight (reduce + (map (fn [p] (* (count (str p)) (count (str p))))
                                             hits))}))))
         (sort-by (comp - :weight))
         first
         :rule)))
