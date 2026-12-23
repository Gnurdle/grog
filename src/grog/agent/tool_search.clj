(ns grog.agent.tool-search
  "DEFERRED TOOL LOADING — the `ToolSearch` pattern, and the first improvement
  taken from the leaked Claude Code harness (see `improvements/README.md` #1 and
  the sources filed there).

  The problem is measured, not theoretical. On 2026-10-14 this loop ran a real
  turn with 59 MCP tools + 6 local tools attached and the provider reported
  8,611 prompt tokens of which 8,384 were cached — i.e. essentially the WHOLE
  prompt was tool schemas. Every step of every turn pays that again, and on a
  typical turn the model calls two tools. Paying for 65 schemas to call 2 is the
  largest single waste in this loop.

  The fix, as Claude Code does it and as three independent write-ups recommend:
  mark the long tail of tools as DEFERRED (the model does not see them), give the
  model ONE meta-tool that searches them, and attach a matching tool's schema to
  the conversation only once the model has asked for it.

  What is searched is names AND descriptions, in plain words, because that is
  what a model has to hand: it knows it wants to \"store a memory\", not that the
  tool is called `assoc_store`. Ranking is BM25 (see the scoring section) —
  tokenised, stopword-filtered, IDF-weighted, length-normalised — so a word
  found in nearly every tool name counts for almost nothing and a match is a
  whole word, never a substring. Deterministic and cheap: no model, no
  embedding, nothing to be wrong a second time.

  This namespace holds no state and calls nothing: it scores, ranks and renders.
  The loop owns which tools are deferred and which are currently attached."
  (:require [clojure.string :as str]))

(def search-tool-name
  "The model-facing name of the meta-tool. Not `grog-mcp__`-prefixed: it is the
  loop's own tool, like `read_file`."
  "tool_search")

(defn tool-name [provider-tool]
  (get-in provider-tool [:function :name]))

(defn tool-description [provider-tool]
  (str (get-in provider-tool [:function :description] "")))

;; --- scoring: BM25 ------------------------------------------------------------
;;
;; WHY BM25 AND NOT SUBSTRING CONTAINS. The first scorer asked `str/includes?`
;; for every query word against the raw name and description. That treated a
;; SUBSTRING as a match and gave every word the same weight — so the word "a"
;; matched 86 of 97 tool names, and the query "fetch a URL / read a web page"
;; attached twelve tools (six alpaca_* among them, and fetch_url not in the
;; list at all). Reported 2026-12-23: "tool search was a very specific request,
;; but the result was that all of the hidden tools were loaded".
;;
;; BM25 is the standard answer and the one Anthropic ships for this same
;; feature (`tool_search_tool_bm25_20251119`): tokenised terms, a stopword
;; list, IDF (a word present in almost every name counts for almost nothing),
;; and length normalisation. A match is a WHOLE token, never a substring. It is
;; still a bag of words, deterministic and cheap — no model, no embedding,
;; nothing to be wrong a second time. The tool NAME counts double the
;; description: a match on `fetch_url` is a better answer to "fetch a url" than
;; prose that merely mentions fetching.

(defn- norm [s] (str/lower-case (str s)))

;; The textbook BM25 defaults. k1 is how quickly extra occurrences of one term
;; stop helping; b is how hard a long description is penalised.
(def ^:private bm25-k1 1.2)
(def ^:private bm25-b 0.75)

;; Natural-language words that say nothing about WHICH tool is wanted. The
;; decisive one is "a": as a query term under the old substring scorer it
;; matched almost every tool name.
(def ^:private stopwords
  #{"a" "an" "and" "are" "as" "at" "be" "by" "can" "do" "does" "for" "from" "how"
    "i" "if" "in" "into" "is" "it" "its" "me" "my" "need" "needs" "of" "on" "or"
    "so" "that" "the" "their" "them" "then" "there" "these" "they" "this" "to"
    "use" "used" "using" "want" "wants" "was" "we" "what" "when" "which" "who"
    "will" "with" "you" "your"})

(defn- plural->singular
  "Drop a trailing plural. Not a stemmer: just enough that `documents` matches
  `document`."
  [w]
  (cond
    (and (> (count w) 3) (str/ends-with? w "ies"))  (str (subs w 0 (- (count w) 3)) "y")
    (and (> (count w) 4) (str/ends-with? w "sses")) (subs w 0 (- (count w) 2))
    (and (> (count w) 4) (str/ends-with? w "s") (not (str/ends-with? w "ss")))
    (subs w 0 (dec (count w)))
    :else w))

(defn- stem
  "A LIGHT, deterministic fold: the suffixes that make a plain-words query miss
  a description (`store` vs `stored`, `fetch` vs `fetching`, `file` vs `files`).
  Applied to BOTH the index and the query, so the two always agree. A trailing
  `e` is dropped too, which is what lets `stored` (→ stor) meet `store` (→ stor)."
  [w]
  (let [w (plural->singular (norm w))
        w (cond
            (and (> (count w) 5) (str/ends-with? w "ing")) (subs w 0 (- (count w) 3))
            (and (> (count w) 4) (str/ends-with? w "ed"))  (subs w 0 (- (count w) 2))
            :else w)]
    (if (and (> (count w) 3) (str/ends-with? w "e"))
      (subs w 0 (dec (count w)))
      w)))

(defn- tokens
  "Lowercase word tokens: split on anything that is not a letter or a digit,
  drop stopwords, fold with `stem`, and drop single LETTERS (`f` in \"bonkers
  f drive\" is noise; a single DIGIT is a real token, `tool_7`). Used on the
  tool text and on the query — the same function, or they cannot match."
  [s]
  (->> (str/split (norm s) #"[^a-z0-9]+")
       (remove str/blank?)
       (remove stopwords)
       (map stem)
       (remove #(boolean (and (= 1 (count %)) (re-matches #"[a-z]" %))))
       vec))

(defn- doc*
  "One tool as a BM25 document: its term frequencies (the NAME counts twice the
  description) and the document length those frequencies add up to."
  [t]
  (let [nt (tokens (tool-name t))
        dt (tokens (tool-description t))
        weighted (concat nt nt dt)]
    {:tool t :tf (frequencies weighted) :dl (count weighted)}))

(defn- index*
  "The corpus statistics BM25 needs across the deferred belt: each document's
  term frequencies, the document count, the average length and the document
  frequency of every term (IDF is derived from that)."
  [tools]
  (let [docs (mapv doc* tools)
        n (count docs)
        df (reduce (fn [m d]
                     (reduce (fn [m t] (update m t (fnil inc 0))) m (keys (:tf d))))
                   {} docs)]
    {:docs docs
     :n n
     :avgdl (if (pos? n) (/ (reduce + (map :dl docs)) (double n)) 0.0)
     :df df}))

(defn- idf
  "BM25 inverse document frequency, in the smoothed +1 form that stays POSITIVE
  for a term found in most documents (the unsmoothed form goes negative there,
  which would turn a common word into a penalty)."
  [{:keys [n df]} t]
  (let [d (long (get df t 0))]
    (Math/log (+ 1.0 (/ (- (+ (double n) 0.5) (double d)) (+ (double d) 0.5))))))

(defn- bm25
  "The BM25 score of one document for the query's terms."
  [{:keys [avgdl] :as idx} {:keys [tf dl]} qts]
  (let [avg (max 1.0 (double avgdl))
        len-norm (max 0.01 (+ 1.0 (* bm25-b (- 1.0 (/ (double dl) avg)))))]
    (reduce (fn [acc t]
              (let [f (double (get tf t 0))]
                (if (zero? f)
                  acc
                  (+ acc (* (idf idx t)
                            (/ (* f (+ bm25-k1 1.0))
                               (+ f (* bm25-k1 len-norm))))))))
            0.0 qts)))

(defn- score*
  "One document's score: BM25, times 3 when the raw query is part of the tool
  NAME — an exact name like `read_file` must beat a description that merely
  mentions reading."
  [idx d query qts]
  (let [base (bm25 idx d qts)
        qn (str/trim (norm query))
        nm (norm (tool-name (:tool d)))]
    (if (and (pos? (double base)) (seq qn) (str/includes? nm qn))
      (* 3.0 base)
      base)))

(def ^:private hit-floor
  "Keep a hit only if it is at least this fraction of the best score. BM25
  scores are comparable WITHIN one query and carry no absolute meaning, so a
  bare `> 0` lets one incidental word drag in the tail of the belt — the shape
  of the report (a specific query, twelve tools). 0.35 keeps close alternatives
  and drops the noise."
  0.35)

(defn search
  "Rank `tools` (a seq of provider tool maps) against `query` with BM25.
  Returns the best `:limit`, strongest first. A tie breaks on name so the
  result is stable across runs — a model that asks the same question twice gets
  the same answer."
  ([tools query] (search tools query {}))
  ([tools query {:keys [limit] :or {limit 12}}]
   (let [idx (index* tools)
         qts (tokens query)]
     (if (or (empty? qts) (empty? (:docs idx)))
       []
       (let [scored (->> (:docs idx)
                         (map (fn [d] [(score* idx d query qts) d]))
                         (filter (fn [[s _]] (pos? (double s))))
                         vec)
             top (reduce max 0.0 (map (comp double first) scored))]
         (if (zero? top)
           []
           (let [floor (* hit-floor top)]
             (->> scored
                  (filter (fn [[s _]] (>= (double s) floor)))
                  (sort-by (fn [[s d]] [(- (double s)) (str (tool-name (:tool d)))]))
                  (take (long limit))
                  (mapv (comp :tool second))))))))))

;; --- the meta-tool -----------------------------------------------------------

(defn search-tool
  "The provider-shaped schema for the meta-tool. `deferred-count` is in the
  description on purpose: the model should know there IS more toolbelt than it
  can see, otherwise `tool_search` reads as a generic search and gets ignored."
  [deferred-count]
  {:type "function"
   :function
   {:name search-tool-name
    :description
    (str "Search the " deferred-count " tool(s) that are NOT currently loaded — grog's MCP "
         "servers (memory, project search, office/xlsx, imaging/OCR, odoo, gitlab, "
         "alpaca/market data, imap, rss, web fetch, babashka…) plus anything else this "
         "session connected. Their schemas are attached only AFTER you ask for them, so the "
         "tools you can see are not the whole toolbelt. Call this with a plain-words "
         "description of what you want to do (\"store a memory\", \"read a spreadsheet\", "
         "\"search the gitlab project\") whenever the tool you need is not in your list; the "
         "matching tools become callable immediately, on the next step.")
    :parameters
    {:type "object"
     :properties
     {:query {:type "string"
              :description "what you want to do, in plain words — names and descriptions are both searched"}}
     :required ["query"]}}})

(defn- one-line [s n]
  (let [s (str/replace (str s) #"\s+" " ")]
    (if (> (count s) n) (str (subs s 0 n) "…") s)))

(defn render-result
  "The tool RESULT the model reads. Three jobs: say what was attached, say it is
  now callable, and — when nothing matched — say what IS available, because a
  dead end with no map is how a model gives up or invents a tool name."
  [query hits remaining-names]
  (if (seq hits)
    (str (count hits) " matching tool(s) — their schemas are ATTACHED now; call them directly on your next step:\n"
         (str/join "\n" (map (fn [t] (str "- " (tool-name t) " — " (one-line (tool-description t) 110)))
                             hits)))
    (str "no deferred tool matched " (pr-str (str query)) ". "
         (count remaining-names) " tool(s) still unloaded"
         (when (seq remaining-names)
           (str ", e.g.: " (str/join ", " (take 30 remaining-names)) ", …"))
         "\nTry different words (what you want to DO), or proceed without it.")))