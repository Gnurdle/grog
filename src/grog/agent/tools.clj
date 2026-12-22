(ns grog.agent.tools
  "grog's OWN coding tools — the replacement for the ECA tools every grog session
  leans on (read_file, write_file, edit_file, list_dir, grep, shell).

  The design point is `edit_file`. Today's incident: an edit tool answered
  \"Successfully replaced content\" twice and changed nothing, and the only reason
  it was caught is that the caller went back and looked (`mistake.2026-10-14T…​
  eca-edit-file-silent-noop`). A tool that lies is worse than a tool that fails,
  because a failure is visible. So every write here RE-READS the file and reports
  what it found: `verified: true` plus a diff, or a hard error carrying the file's
  actual content where the edit was supposed to land. \"Success\" is not a claim,
  it is a measurement.

  Handlers return {:text <string for the model> :error? <bool>} and nothing else;
  the loop turns that into a tool result. Output is clipped with an explicit
  marker, never silently.

  Nothing here shells out except `grep` (ripgrep when present) and `shell` — and
  those two are the only ones with a timeout, because they are the only ones that
  can hang."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [grog.brave :as brave]
            [grog.fs.walk :as walk]
            [grog.platform :as platform]
            ;; the procedure RUNNER — a separate namespace on purpose: it must work
            ;; with no model at all (a headless run, a chron job), so it cannot
            ;; depend on this belt.
            [grog.procedures :as procedures]
            [grog.procedure-history :as history]
            ;; chron is required here because the `chron` tool schedules from the
            ;; agent. `config` for the bound-project fallback. Neither pulls this
            ;; namespace back in, so there is no require cycle.
            [grog.chron :as chron]
            [grog.config :as config])
  (:import (java.nio ByteBuffer CharBuffer)
           (java.nio.charset CharacterCodingException CodingErrorAction StandardCharsets)
           (java.nio.file FileSystems LinkOption Path Paths)
           (java.util.regex Pattern)
           (java.util.concurrent TimeUnit)))

;; --- output clipping --------------------------------------------------------

(def ^:private max-lines 800)
(def ^:private max-chars 24000)

(defn safe-cut
  "`s` cut to at most `n` CODE UNITS, and never through the middle of a character.

  `subs` counts UTF-16 code units, so `(subs s 0 n)` can land BETWEEN the two
  halves of a surrogate pair — an emoji, or a Han character outside the BMP.
  The result holds a LONE SURROGATE, which is not text: it has no UTF-8 encoding,
  and every encoder downstream (a java.io.Writer, a JSON string, the JDK's
  `getBytes`) silently replaces it with `?`. Measured 2026-11-29:
  `(count s)` was used as the budget in BOTH clippers here, and an emoji landing
  on the edge turned into `?` at write time while a round-trip read agreed with
  itself — a corruption with no error to search for.

  So the cut is made on a CODE POINT boundary: if the character at the limit is
  the low half of a pair, the limit moves back one, so the cut is at most one
  code unit shorter than asked and never lands inside a character.

  THE BUDGET STAYS IN CODE UNITS. It was `(count s)` before this fix, and keeping
  it means the CHARGE for a string does not change (an astral character costs two
  units; CJK in the BMP costs one). Widening it to code points — the first
  version of this fix did — would have let a tool result of emoji grow to twice
  the wire size it was allowed before, which is the budget quietly doubling.

  Returns `[cut dropped-chars]`, where `dropped-chars` counts CODE POINTS (so a
  report of \"N more char(s)\" is true for a reader, not an off-by-one about
  UTF-16)."
  [^String s ^long n]
  (let [len (.length s)
        n (long (max 0 (min (long n) len)))
        ;; step back off a surrogate pair: a HIGH surrogate at n-1 whose LOW
        ;; partner sits at n is a character split in half by the limit.
        n (if (and (pos? n) (< n len)
                   (Character/isHighSurrogate (.charAt s (dec n)))
                   (Character/isLowSurrogate (.charAt s n)))
            (dec n)
            n)
        cut (subs s 0 n)]
    [cut (.codePointCount s n len)]))

(defn clip
  "Cut `s` to size WITH a marker saying so. A silent truncation reads as a
  complete answer, which is how a model ends up asserting half a file.

  The cut is made on a CODE POINT boundary (`safe-cut`): an emoji or an
  astral-plane Han character on the edge must not be split in half, because an
  unpaired surrogate cannot be written as UTF-8 and lands as `?`.
  `max-chars` stays a CODE-UNIT budget (see `safe-cut`), so what a result is
  charged does not change."
  [s]
  (let [^String s (str s)
        lines (str/split-lines s)
        by-lines (if (> (count lines) max-lines)
                   (str (str/join "\n" (take max-lines lines))
                        "\n… truncated: " (- (count lines) max-lines) " more line(s)")
                   s)]
    (if (> (.length ^String by-lines) (long max-chars))
      (let [[cut dropped] (safe-cut ^String by-lines (long max-chars))]
        (str cut "\n… truncated: " dropped " more char(s)"))
      by-lines)))

(defn- ok [s] {:text (clip s) :error? false})
(defn- bad [s] {:text (clip s) :error? true})

(defn- expand
  "~ and relative paths resolve against `cwd` (the loop's working directory)."
  [cwd p]
  (let [p (str p)
        p (cond (= p "~") (System/getProperty "user.home")
                (str/starts-with? p "~/") (str (System/getProperty "user.home") "/" (subs p 2))
                :else p)]
    (-> (if (fs/absolute? p) (fs/file p) (fs/file (or cwd ".") p))
        fs/normalize
        str)))

(defn- read-text [path]
  (let [f (io/file path)]
    (when-not (.exists f) (throw (ex-info (str "no such file: " path) {:path path})))
    (when (.isDirectory f) (throw (ex-info (str "is a directory: " path) {:path path})))
    (slurp f :encoding "UTF-8")))

;; --- the tool table ---------------------------------------------------------

(defn read-file* [{:keys [cwd path offset limit]}]
  (let [p (expand cwd path)
        text (read-text p)
        lines (str/split-lines text)
        off (max 0 (dec (long (or offset 1))))
        n (long (or limit (count lines)))
        slice (take n (drop off lines))]
    (ok (str p " (" (count lines) " lines)\n" (str/join "\n" slice)))))

(defn write-file* [{:keys [cwd path content]}]
  (let [p (expand cwd path)
        want (str content)]
    (when (fs/directory? p) (throw (ex-info (str "is a directory: " p) {:path p})))
    (when-let [parent (fs/parent p)] (fs/create-dirs parent))
    (spit p want :encoding "UTF-8")
    ;; the verification: never report a write you have not read back
    (let [got (read-text p)]
      (if (= want got)
        (ok (str "wrote " (count want) " chars to " p " — verified by reading it back"))
        (bad (str "wrote " p " but the file does NOT read back as written: "
                  (count want) " chars written, " (count got) " read. First difference at "
                  (let [i (first (keep-indexed (fn [i c] (when (not= c (nth got i nil)) i)) want))]
                    (str "char " i))))))))

;; ============================================================================
;; edit_file — rewritten against the 2026-11-18 defect report (/tmp/ef.md)
;;
;; The report's one critical claim was that this tool "reports a verified success
;; while writing something different from what was asked". Reproduced against the
;; shipped build, the byte-verification itself was sound: 1 MB replacements, 4 MB
;; files and 1999 simultaneous hits all landed EXACTLY as requested, and there is
;; no diff/patch path anywhere in the tool, so "a patch applied only in part" is
;; not the mechanism. What the report actually hit was a set of REAL, silent,
;; file-damaging behaviours around that verification — every one of them now
;; fixed here, and every one covered by a check in
;; scripts/edit-file-verify-test.clj:
;;
;;   1. `new_content` ABSENT was coerced to "". Absent is not empty: the handler
;;      spliced "" in place of the anchor, DELETED it, and reported a verified
;;      edit. That is the true mechanism behind the report's "the appended tail
;;      vanished" / "create! deleted from the file" incidents, and it is why so
;;      many of their failures involved a payload built by a shell heredoc.
;;   2. `path` ABSENT fell back to cwd, so `original_path` produced
;;      "is a directory: /home/chopper/grog-projects" — naming the wrong problem.
;;   3. CRLF files were uneditable: a byte-exact LF anchor never matched, which is
;;      why every CRLF edit had to go through Python (and how the escaping damage
;;      happened). Now EOL-tolerant, writing back in the file's own style.
;;   4. The file was written even when the result could not be READ. An
;;      unmatched delimiter or unterminated string was written, verified (the
;;      bytes WERE right), and reported. Now .clj/.cljs/.cljc/.edn/project.clj
;;      results are delimiter-checked and a regression is refused, file untouched.
;;   5. A non-UTF-8/binary file was read with `slurp` — which replaces bad bytes
;;      with U+FFFD — edited, written back CORRUPTED, and reported verified.
;;   6. `all_occurrences: "false"` (a string) was truthy, so "replace the first
;;      hit" replaced all of them.
;;   7. Anchor-not-found answered with the first 900 characters of the file —
;;      which in a 300-line file is the ASCII-art banner. It now reports the
;;      nearest region with line numbers and the differing column.
;;   8. There was no way to address a region without reproducing it verbatim.
;;      `start_line`/`end_line` (the report's #5) is now a first-class mode.
;;   9. A no-op edit reported "1 replacement(s)". (Already fixed upstream; kept.)
;;
;; The verification claim is unchanged in spirit and now has more to stand on: on
;; every success path the file is written, READ BACK, and compared byte-for-byte
;; with the exact string that was meant to be there; on every failure path
;; NOTHING is written.
;; ============================================================================

;; --- arguments: "required" means PRESENT ------------------------------------

(defn- key-name [k]
  (if (keyword? k) (name k) (str k)))

(defn- arg-present?
  "Is `k` present with a non-nil value? Accepts a keyword or a string key — the
  wire normalises to keywords, but scripts and the schemas name args as strings."
  [m k]
  (let [ks (if (keyword? k) [k (name k)] [(keyword (str k)) k])]
    (boolean (some (fn [kk] (and (contains? m kk) (some? (get m kk)))) ks))))

(defn- arg-val
  "The value under `k`, trying it as given, as a keyword and as a string."
  [m k]
  (let [ks (if (keyword? k) [k (name k)] [(keyword (str k)) k])]
    (some (fn [kk] (when (contains? m kk) (get m kk))) ks)))

(defn- require-args
  "The refusal text for ABSENT required arguments, or nil when all are present.
  The message names what was missing AND what did arrive, so a near-miss such as
  `original_path` reads as the typo it is instead of as a cwd mystery."
  [tool-name m required]
  (let [missing (remove #(arg-present? m %) required)
        got (->> (keys m) (map key-name) sort)]
    (when (seq missing)
      (str tool-name ": required argument(s) missing: "
           (str/join ", " (map #(str "`" % "`") missing))
           ". Received: " (if (seq got) (str/join ", " (map #(str "`" % "`") got)) "nothing")
           ". Nothing was written."))))

(defn- flag?
  "A boolean argument as the wire actually delivers it. `all_occurrences` passed
  as the STRING \"false\" used to be truthy, so \"replace the first hit\" replaced
  every one of them (measured 2026-11-18). Only a real yes is yes."
  [v]
  (or (true? v) (= v 1) (= v "true") (= v "1")))

(defn- line-number
  "A line number as the wire delivers it — 2, 2.0, \"2\", \" 2 \" — or nil when it
  is not a number at all.

  This exists because a model that has just read `\"offset\": \"74\"` off a file
  listing WILL send a line as a string, and `(long \"2\")` threw a bare
  ClassCastException that reached the model as
  \"class java.lang.String cannot be cast to class java.lang.Number\" — a stack
  trace's opening line, not an instruction. Caught by probing my own rewrite."
  [v]
  (cond
    (nil? v) nil
    (number? v) (long v)
    (string? v) (let [t (str/trim v)]
                  (when (re-matches #"[+-]?\d+" t) (Long/parseLong t)))
    :else nil))

;; --- UTF-8, exactly ---------------------------------------------------------
;;
;; `slurp` REPLACES undecodable bytes with U+FFFD instead of failing, so a writer
;; that reads with it writes corruption back as if it were content. Measured on
;; the shipped build: bytes FF FE 41 42 0D 0A came back from a one-token edit as
;; EF BF BD EF BF BD 43 44 0D 0A, reported as verified. A mutating tool must
;; decode STRICTLY or refuse. `read-text` stays lenient — it serves the READERS.

(defn- load-for-edit
  "Read `path` for a WRITE. Returns {:text s} or {:error msg} — a refusal, not a
  throw, so it reaches the model as an ordinary tool error."
  [path]
  (let [f (io/file path)]
    (cond
      (not (.exists f)) {:error (str "no such file: " path)}
      (.isDirectory f)  {:error (str "is a directory: " path " — `path` must name a FILE")}
      :else
      (let [bs (try (java.nio.file.Files/readAllBytes (.toPath f))
                    (catch java.io.IOException e
                      (throw (ex-info (str "cannot read " path ": " (.getMessage e)) {:path path}))))
            decoder (.newDecoder StandardCharsets/UTF_8)
            in (ByteBuffer/wrap bs)
            out (StringBuilder.)]
        (loop []
          (let [cb (CharBuffer/allocate 8192)
                res (.decode decoder in cb true)]
            (.flip cb)
            (.append out cb)
            (cond
              (.isOverflow res) (recur)
              (.isUnderflow res) {:text (str out)}
              :else
              {:error (str "refusing to edit " path ": it is not valid UTF-8 (byte offset "
                           (.position in) " of " (alength bs) " cannot be decoded). Reading it "
                           "leniently and writing it back would replace those bytes with U+FFFD "
                           "and CORRUPT the file, so nothing was written. Use `shell` or "
                           "`write_file` for binary / non-UTF-8 files.")})))))))

(defn- utf8-lossless?
  "Can `s` be encoded to UTF-8 without loss? A lone surrogate cannot: the JDK
  encoder silently emits `?`, so the bytes on disk would differ from the request
  while a text-level read-back agreed with itself."
  [^String s]
  (try
    (.encode (.onMalformedInput (.newEncoder StandardCharsets/UTF_8) CodingErrorAction/REPORT)
             (CharBuffer/wrap s))
    true
    (catch CharacterCodingException _ false)))

;; --- line endings -----------------------------------------------------------
;;
;; Several files in a mixed-ending repo are CRLF. Demanding byte-exact anchors
;; made the tool unusable on all of them — every CRLF edit went through a shell
;; heredoc, which is where the report's escaping damage came from. So: match with
;; EOL tolerance, and write back in the FILE'S OWN style.

(defn- eol-style
  "The file's dominant line ending: \"\\r\\n\" or \"\\n\"."
  ^String [^String s]
  (let [crlf (count (re-seq #"\r\n" s))
        lf (- (count (re-seq #"\n" s)) crlf)]
    (if (> crlf lf) "\r\n" "\n")))

(defn- eol-normalized
  "`s` with every newline spelled `eol`. Literal replacements only — no regex, so
  `$` and `\\` in the content are never reinterpreted."
  ^String [^String s ^String eol]
  (let [flat (str/replace s "\r\n" "\n")]
    (if (= eol "\n") flat (str/replace flat "\n" "\r\n"))))

(defn- eol-differs?
  "Does `s` spell its newlines differently from `eol`?"
  [^String s ^String eol]
  (and (str/includes? s "\n")
       (if (= eol "\r\n")
         (not (str/includes? s "\r\n"))
         (str/includes? s "\r\n"))))

(defn- flat->orig
  "Map an offset in the LF-flattened `s` back to an offset in `s` — a CRLF pair in
  `s` is one LF in the flat string. This is why the replacement is applied to the
  ORIGINAL text: every byte outside the match survives verbatim, including the
  line endings of untouched lines (a global re-normalisation would rewrite the
  whole file's EOLs as a side effect of editing one line)."
  ^long [^String s ^long fi]
  (let [n (count s)]
    (loop [i 0 f 0]
      (if (or (>= f fi) (>= i n))
        i
        (if (and (< (inc i) n) (= \return (.charAt s i)) (= \newline (.charAt s (inc i))))
          (recur (+ i 2) (inc f))
          (recur (inc i) (inc f)))))))

(defn- all-indices
  "Every non-overlapping offset of `needle` in `hay`, from `from`."
  [^String hay ^String needle ^long from]
  (if (str/blank? needle)
    []
    (loop [at from acc []]
      (if-let [i (str/index-of hay needle (int at))]
        (recur (+ (long i) (long (count needle))) (conj acc (long i)))
        acc))))

(defn- splice
  "`text` with each [start end] span (in DESCENDING order) replaced by `new`.
  Descending so earlier offsets stay valid while the list is walked."
  ^String [^String text spans ^String new]
  (reduce (fn [^String acc [s e]] (str (subs acc 0 (long s)) new (subs acc (long e))))
          text
          spans))

(defn- line-start-offsets
  "Offset of the first character of each line, 1-based by index."
  [^String text]
  (let [n (count text)
        all (loop [i 0 acc [0]]
              (if (>= i n)
                acc
                (recur (inc i) (if (= \newline (.charAt text i)) (conj acc (inc i)) acc))))]
    ;; A trailing newline does not START a line: "a\nb\n" is two lines, not three.
    ;; (The first draft counted the empty string after the final newline, so every
    ;; file reported one line too many and `end_line` could name a line that does
    ;; not exist. Its own probe caught it.)
    (if (and (> (count all) 1) (= n (long (peek all)))) (pop all) all)))

;; --- delimiter balance: the parse guard -------------------------------------
;;
;; The report's incidents 1, 2 and 5 wrote Clojure that could not be read at all
;; — `Unmatched delimiter: }`, five unbound requires, an unbalanced `deftest` —
;; and called it verified. The bytes HAD landed, which is why the byte-check
;; passed; but a writer that can TELL the file is now unreadable and says nothing
;; is exactly the silent success this tool exists to prevent.
;;
;; A real reader is the wrong instrument: `read-string` rejects legitimate source
;; (`#js`, custom tagged literals, reader conditionals) and a false refusal on a
;; valid file is its own bug. A scanner that understands `"strings"`, `;` comments
;; and `\c` character literals catches precisely the damage observed — unmatched
;; or unclosed delimiters, unterminated strings — and nothing else.

(def ^:private guarded-extensions #{"clj" "cljs" "cljc" "cljx" "edn"})
(def ^:private guarded-names #{"project.clj" "deps.edn" "bb.edn"})

(defn- guarded-file?
  "Should this path's delimiter balance be checked around an edit?"
  [p]
  (let [n (str/lower-case (str (fs/file-name (str p))))]
    (or (contains? guarded-names n)
        (contains? guarded-extensions (str/lower-case (str (fs/extension n)))))))

(defn- scan-delimiters
  "Walk `s` and report its delimiter state at end of input.

  Returns {:ok? true} or {:ok? false :line n :col n :problem \"…\"}. Strings,
  `;` comments and `\\c` character literals are skipped, so a bracket inside one
  is never counted."
  [^String s]
  (let [n (count s)
        closers {\) \( \] \[ \} \{}]
    (loop [i 0 stack [] line 1 col 1 state :code]
      (if (>= i n)
        (cond
          (= :string state)
          {:ok? false :line line :col col
           :problem "a string is still open at end of file"}
          (seq stack)
          (let [[c l cl] (peek stack)]
            {:ok? false :line l :col cl
             :problem (str "`" c "` opened here is never closed")})
          :else {:ok? true})
        (let [c (.charAt s i)]
          (case state
            :string
            (cond
              (= c \\) (recur (min n (+ i 2)) stack line (+ col 2) :string)
              (= c \") (recur (inc i) stack line (inc col) :code)
              (= c \newline) (recur (inc i) stack (inc line) 1 :string)
              :else (recur (inc i) stack line (inc col) :string))

            :comment
            (if (= c \newline)
              (recur (inc i) stack (inc line) 1 :code)
              (recur (inc i) stack line (inc col) :comment))

            ;; :code
            (cond
              (= c \;) (recur (inc i) stack line (inc col) :comment)
              (= c \") (recur (inc i) stack line (inc col) :string)
              ;; a character literal — \( \) \" \; — is not a delimiter
              (= c \\) (recur (min n (+ i 2)) stack line (+ col 2) :code)
              (contains? #{\{ \[ \(} c)
              (recur (inc i) (conj stack [c line col]) line (inc col) :code)
              (contains? #{\) \] \}} c)
              (if (empty? stack)
                {:ok? false :line line :col col :problem (str "unmatched `" c "`")}
                (let [[open l _] (peek stack)]
                  (if (= open (get closers c))
                    (recur (inc i) (pop stack) line (inc col) :code)
                    {:ok? false :line line :col col
                     :problem (str "`" c "` closes the `" open "` opened at line " l)})))
              (= c \newline) (recur (inc i) stack (inc line) 1 :code)
              :else (recur (inc i) stack line (inc col) :code))))))))

(defn- parse-guard
  "Check a replacement against the file's delimiter state.

  Returns `{:refusal …}` for a REGRESSION — the file was readable before this edit
  and would not be after — `{:warning …}` when the file was ALREADY unbalanced (it
  is still edited, because the caller may be repairing it, but the report says
  so), and nil when there is nothing to say.

  Keeping those two in separate channels matters: the first draft returned the
  warning text as if it were a refusal, so editing an already-broken file was
  REFUSED with a message beginning `warning:`. Its own probe caught that."
  [p before-parse want]
  (let [after-parse (when (some? before-parse) (scan-delimiters want))]
    (cond
      (and (true? (:ok? before-parse)) (false? (:ok? after-parse)))
      {:refusal
       (str "EDIT REFUSED — it would leave " p " unreadable, so the file was NOT modified.\n"
            "  delimiter problem after the edit: " (:problem after-parse)
            " at line " (:line after-parse) ", column " (:col after-parse) ".\n"
            "  The file parses NOW, so this is a regression in the replacement text "
            "(an unbalanced bracket or an unterminated string) — not a pre-existing "
            "condition. The bytes would have landed exactly, which is exactly why the "
            "byte-check alone was not enough. Re-read the file and fix the text you sent.")}

      (and (some? after-parse) (false? (:ok? after-parse)))
      {:warning (str "\n  (warning: " p " was ALREADY unbalanced before this edit: "
                     (:problem after-parse) " at line " (:line after-parse) ")")}

      :else nil)))

;; --- diagnostics: say where the anchor missed, not what the file starts with --
;;
;; "First 900 chars of what is actually there" answered with the ASCII banner and
;; told the caller nothing. The useful facts are: the nearest line, the first
;; column that differs, and whether the anchor matches once indentation is ignored.

(defn- common-prefix-len
  ^long [^String a ^String b]
  (let [n (min (count a) (count b))]
    (loop [i 0]
      (if (and (< i n) (= (.charAt a i) (.charAt b i))) (recur (inc i)) i))))

(defn- trim-collapse
  "Trimmed, with internal whitespace runs collapsed — so an anchor that differs
  only in indentation is reported as exactly that."
  ^String [s]
  (str/trim (str/replace (str s) #"[ \t]+" " ")))

(defn- anchor-diagnostic
  "Where the anchor nearly matched: line numbers, and the differing column."
  [^String text ^String old]
  (let [lines (str/split-lines text)
        anchor-lines (str/split-lines old)
        target (str (first anchor-lines))
        target-flat (trim-collapse target)
        scored (keep-indexed
                (fn [i l]
                  (when (seq target-flat)
                    (let [lf (trim-collapse l)
                          score (cond (= lf target-flat) 1000000
                                      (str/includes? lf target-flat) (+ 10000 (count target-flat))
                                      (and (seq lf) (str/includes? target-flat lf)) (+ 5000 (count lf))
                                      :else (* 10 (common-prefix-len lf target-flat)))]
                      (when (pos? (long score)) [score i]))))
                lines)
        best (last (sort-by first scored))
        idx (second best)]
    (str
     (if (nil? idx)
       (str "No line of the file resembles the anchor's first line "
            (pr-str (subs target (min 100 (count target)))) ".\n")
       (let [i (long idx)
             from (max 0 (- i 2))
             to (min (count lines) (+ i 3))
             exact-first? (= (trim-collapse (str (nth lines i))) target-flat)
             note (cond
                    (and exact-first? (> (count anchor-lines) 1))
                    (str "  line " (inc i) " matches the anchor's FIRST line exactly, so the "
                         "difference is in a LATER line of the anchor — compare anchor lines "
                         "2+ against the file below.\n")
                    exact-first?
                    (str "  line " (inc i) " matches the anchor once whitespace is ignored, "
                         "but not exactly.\n")
                    :else
                    (let [near (str (nth lines i))]
                      (str "  closest line differs at column "
                           (common-prefix-len (str/trim near) target)
                           " of the anchor:\n"
                           "    file:   " (pr-str (subs near 0 (min 160 (count near)))) "\n"
                           "    anchor: " (pr-str (subs target 0 (min 160 (count target)))) "\n")))]
         (str "NEAREST REGION (around line " (inc i) " of " (count lines) "):\n"
              note
              (apply str (map (fn [j]
                                (let [ln (long (+ from j))]
                                  (format "%6d | %s\n" (inc ln) (nth lines ln))))
                              (range (- to from)))))))
     (when (str/includes? old "\r\n")
       (str "NOTE: your anchor contains CRLF line endings; the file uses "
            (if (= "\r\n" (eol-style text)) "CRLF" "LF") ". Line endings are matched "
            "tolerantly, so that is NOT why this failed — the difference is real text "
            "(indentation, whitespace inside a line, or a character you miscounted).\n")))))

;; --- the two edit shapes ----------------------------------------------------

(defn- commit!
  "Write `want`, read it back, and report only what was MEASURED. Shared by both
  edit shapes so the verification cannot differ between them, and so no success
  line can be emitted for a write that did not land."
  [p want success-text]
  (spit p want :encoding "UTF-8")
  (let [got (read-text p)]
    (if (= want got)
      (ok success-text)
      (bad (str "EDIT FAILED VERIFICATION in " p " — the file on disk does not contain "
                "what we wrote. No success is being claimed.\n"
                "written=" (count want) " read-back=" (count got))))))

(defn- eol-note [new eol]
  (when (eol-differs? new eol)
    (str "\n  (new_content line endings normalised to the file's "
         (if (= eol "\r\n") "CRLF" "LF") ")")))

(defn- edit-region
  "Replace whole lines `ls`..`le` (1-based, inclusive) with `new`.

  The report's #5: to change three lines of a forty-line function the tool
  demanded the complete old text AND the complete new text, which is exactly the
  operation humans miscount brackets in — and every retry re-sent a large balanced
  block, so a mistake in the block was indistinguishable from a tool failure. A
  region needs neither."
  [p ^String text ^String new ^String eol before-parse ls le]
  (let [starts (line-start-offsets text)
        n-lines (count starts)]
    (cond
      (not (and (>= ls 1) (>= le ls) (<= le n-lines)))
      (bad (str "edit_file: line range " ls "-" le " is not valid for " p " (" n-lines
                " line(s), 1-based, end_line inclusive). Nothing was written."))

      :else
      (let [s (long (nth starts (dec ls)))
            e (if (< le n-lines) (long (nth starts le)) (count text))
            want (str (subs text 0 s) (eol-normalized new eol) (subs text e))
            n (- le (dec ls))
            ;; A region in the MIDDLE of a file must end with a newline, or the
            ;; first surviving line below is glued onto the last line you sent.
            ;; Whole-region replacement makes this easy to get wrong, so say it
            ;; instead of silently producing `THREE-Bfive`.
            glue (when (and (< le n-lines) (pos? (count new))
                            (not (str/ends-with? new "\n")))
                   (str "\n  (note: new_content does not end with a newline, so line "
                        (inc le) " of the file is now joined onto your last line — send a "
                        "trailing newline if you meant separate lines)"))]
        (cond
          (= want text)
          (bad (str "NO CHANGE: " p " lines " ls "-" le " already read exactly like the "
                    "text you sent, so nothing was changed."))

          :else
          (let [{:keys [refusal warning]} (parse-guard p before-parse want)]
            (if refusal
              (bad refusal)
              (commit! p want (str "edited " p " — replaced lines " ls "-" le " of " n-lines
                                   " (" n " line(s)), verified by reading it back"
                                   (eol-note new eol) warning glue
                                   "\n  + " (clip new))))))))))

(defn- edit-anchor
  "Replace the exact text `old` (the first hit, or all with `all?`) with `new`.

  Matching is EOL-tolerant: text and anchor are compared with newlines flattened
  to LF, then the hit offsets are mapped back to the ORIGINAL bytes, so every
  character outside the match — including the line endings of untouched lines —
  survives verbatim."
  [p ^String text ^String old ^String new ^String eol before-parse all?]
  (let [flat (eol-normalized text "\n")
        flat-old (eol-normalized old "\n")
        hits (all-indices flat flat-old 0)
        n (count hits)]
    (cond
      (str/blank? old)
      (bad (str "edit_file: `original_content` is empty. For a line range use "
                "`start_line`/`end_line`; to append, use a non-empty anchor."))

      (zero? n)
      (bad (str "anchor NOT found in " p ". Nothing was written.\n"
                "Matching ignores line endings (the file uses "
                (if (= eol "\r\n") "CRLF" "LF")
                "), so the difference is in the text itself.\n\n"
                (anchor-diagnostic text old)))

      (and (> n 1) (not all?))
      (bad (str "anchor appears " n " times in " p " — pass all_occurrences to replace "
                "all of them, or extend the anchor so it is unique. Nothing was written."))

      :else
      (let [spans (->> (if all? hits [(first hits)])
                       (map (fn [fi] [(flat->orig text (long fi))
                                      (flat->orig text (+ (long fi) (count flat-old)))]))
                       reverse
                       vec)
            want (splice text spans (eol-normalized new eol))]
        (cond
          (= want text)
          (bad (str "NO CHANGE: " p " already reads exactly like the requested edit — "
                    "the replacement would leave the file byte-for-byte identical, so "
                    "nothing was changed. Re-read the file and check the anchor/text you "
                    "meant to use."))

          :else
          (let [{:keys [refusal warning]} (parse-guard p before-parse want)]
            (if refusal
              (bad refusal)
              (commit! p want (str "edited " p " — " (count spans) " replacement(s), "
                                   "verified by reading it back"
                                   (eol-note new eol) warning
                                   "\n  - " (clip (if all? (str old "   ×" n) old))
                                   "\n  + " (clip new))))))))))

(defn edit-file* [args]
  (let [{:keys [cwd path original_content new_content start_line end_line]} args
        all? (flag? (arg-val args "all_occurrences"))
        region? (or (arg-present? args "start_line") (arg-present? args "end_line"))
        missing (require-args "edit_file" args ["path"])
        typo (arg-val args "original_path")]
    (cond
      missing
      (bad missing)

      ;; A near-miss NAME is worth naming: the report's #3 was `original_path`.
      (not (str/blank? (str typo)))
      (bad (str "edit_file: no `path` argument, but `original_path` = " (pr-str typo)
                " was supplied. The parameter is `path`. Nothing was written."))

      ;; `path` is NOT defaulted to cwd. A mutating tool that substitutes the
      ;; working directory for a missing path is one bad guess away from editing
      ;; the wrong file — and its error ("is a directory") named the wrong problem.
      (str/blank? (str path))
      (bad (str "edit_file: `path` is required and must name a FILE. "
                "It is never defaulted to the working directory. Nothing was written."))

      ;; ABSENT is not the same as EMPTY. Coercing a missing `new_content` to ""
      ;; silently deleted the anchor and reported a verified edit — the actual
      ;; mechanism behind the report's "content vanished" incidents.
      (not (arg-present? args "new_content"))
      (bad (str "edit_file: `new_content` is required but was ABSENT (not empty). It used "
                "to be coerced to \"\", which silently DELETED the anchor and reported a "
                "verified edit. To delete text pass `new_content`: \"\" explicitly; to "
                "create a file use `write_file`. Nothing was written."))

      ;; THE TWO MODES ARE MUTUALLY EXCLUSIVE, and saying so is the tool's job.
      ;; Passing an anchor AND a line range used to be resolved silently in favour
      ;; of REGION — so an anchor the caller believed was protecting a one-line
      ;; change was ignored, and a 2-line region was replaced instead. That is the
      ;; same class of defect as the rest of this rewrite: an argument accepted and
      ;; then not honoured. Refusing is the only safe reading of a contradiction.
      (and region? (arg-present? args "original_content"))
      (bad (str "edit_file: give EITHER `original_content` (anchor mode) OR "
                "`start_line`/`end_line` (region mode) — not both. Both were supplied, so "
                "it is ambiguous which text you meant to replace, and nothing was written. "
                "To change one line inside a larger block you already have, use anchor mode "
                "with the exact text; to replace a run of lines by number, drop "
                "`original_content`."))

      (and (not region?) (not (arg-present? args "original_content")))
      (bad (str "edit_file: needs `original_content` (the exact text to replace) or "
                "`start_line`+`end_line` (1-based, inclusive). Neither was supplied. "
                "Received: " (str/join ", " (sort (map key-name (keys args))))
                ". Nothing was written."))

      (and region? (not (arg-present? args "start_line")))
      (bad "edit_file: `end_line` was given without `start_line`. Nothing was written.")

      (and region? (nil? (line-number (arg-val args "start_line"))))
      (bad (str "edit_file: `start_line` must be a line NUMBER (1-based), got "
                (pr-str (arg-val args "start_line")) ". Nothing was written."))

      (and region? (arg-present? args "end_line")
           (nil? (line-number (arg-val args "end_line"))))
      (bad (str "edit_file: `end_line` must be a line NUMBER, got "
                (pr-str (arg-val args "end_line")) ". Nothing was written."))

      ;; `all_occurrences` only means anything in anchor mode. Silently ignoring it
      ;; would let a caller believe they had asked for something they had not.
      (and region? all?)
      (bad (str "edit_file: `all_occurrences` applies to anchor mode only; region mode "
                "already names exactly one run of lines. Drop it, or use anchor mode. "
                "Nothing was written."))

      :else
      (let [p (expand cwd path)
            new (str (or new_content ""))
            {:keys [error text]} (load-for-edit p)]
        (cond
          error
          (bad error)

          (not (utf8-lossless? new))
          (bad (str "edit_file: `new_content` contains an unpaired UTF-16 surrogate, which "
                    "cannot be written as UTF-8 (it would land as `?`). Nothing was written."))

          :else
          (let [eol (eol-style text)
                before-parse (when (guarded-file? p) (scan-delimiters text))]
            (if region?
              (let [ls (line-number (arg-val args "start_line"))
                    le (or (line-number (arg-val args "end_line")) ls)]
                (edit-region p text new eol before-parse ls le))
              (edit-anchor p text (str (or original_content "")) new eol before-parse all?))))))))

(defn list-dir* [{:keys [cwd path]}]
  (let [p (expand cwd (or path "."))]
    (when-not (fs/directory? p) (throw (ex-info (str "not a directory: " p) {:path p})))
    (ok (str p "\n"
             (->> (fs/list-dir p)
                  (map (fn [f] (str (if (fs/directory? f) "d " "- ")
                                    (fs/file-name f)
                                    (when (fs/regular-file? f) (str "  (" (fs/size f) " B)")))))
                  sort
                  (str/join "\n"))))))

(defn- run-capture
  "Run argv with a timeout, merged stdout+stderr. Returns {:out :exit :timeout?}.

  OUTPUT GOES TO A TEMP FILE, NOT A PIPE — and that is the whole fix.

  The old version read the child's stdout through a pipe in a `future` and then
  deref'd it with no bound. `destroyForcibly` does not close that pipe: a command
  that backgrounds a grandchild (`python3 server.py & …`) hands the write end to
  the grandchild, so the reader blocks on a read that will never return and the
  turn hangs forever — with the tool's own timeout having already 'fired' and
  reported `timeout? true`. That is exactly how a shell call hung a turn here.

  A file has no such failure mode: the bytes are on disk whatever the process
  tree does, so once `.waitFor` returns (or the timeout fires) the output is
  simply read back, no reader thread and no dangling write end. The child is
  still killed as a TREE (`platform/kill-tree!`), because killing only the
  wrapper leaves the real work running."
  [argv cwd timeout-ms]
  (let [pb (ProcessBuilder. ^java.util.List (vec argv))
        t (long timeout-ms)
        out-file (java.io.File/createTempFile "grog-shell-" ".out")]
    (try
      (when cwd (.directory pb (io/file cwd)))
      (doto pb
        (.redirectErrorStream true)
        (.redirectOutput out-file))
      (let [proc (.start pb)
            done? (.waitFor proc t TimeUnit/MILLISECONDS)
            text (try (slurp out-file :encoding "UTF-8") (catch Throwable _ ""))]
        (if done?
          {:out text :exit (.exitValue proc) :timeout? false}
          (do
            (platform/kill-tree! proc)
            ;; give a killed tree a beat to flush what it had buffered, then read
            ;; again — the file already holds everything written so far.
            (Thread/sleep 150)
            {:out (str (try (slurp out-file :encoding "UTF-8") (catch Throwable _ text))
                       "\n[killed after " t "ms]")
             :exit nil :timeout? true})))
      (finally
        (try (.delete out-file) (catch Throwable _))))))

(defn- name-matcher
  "A filename predicate from a glob (`*.clj`) or, failing that, a regex."
  [spec]
  (let [spec (str spec)]
    (try
      (let [pm (.getPathMatcher (FileSystems/getDefault) (str "glob:" spec))]
        (fn [^String n] (.matches pm (Paths/get n (make-array String 0)))))
      (catch Throwable _
        (let [re (try (Pattern/compile spec) (catch Throwable _ nil))]
          (if re (fn [^String n] (boolean (re-find re n)))
                 (fn [^String n] (= n spec))))))))

(defn- binary-text? [^String s]
  (boolean (some #(= \u0000 %) (take 8000 s))))

;; --- the project boundary: where a search is allowed to start ----------------
;;
;; The filesystem boundary (grog.fs.walk) is about the WALK. This is about the
;; STARTING POINT: a session is anchored to one project directory, reads inside
;; it freely, and must ask a human to point anywhere else. Shared by every
;; path-scoped read tool so the rule — and its wording — cannot drift per tool.

(defn project-root
  "The directory a session is anchored to — the loop's cwd, resolved."
  ^Path [cwd]
  (walk/real-path (or cwd ".")))

(defn outside-project?
  "True when `root` (resolved against `cwd`) is NOT under the project directory.
  An unresolvable path answers true — a refusal, never a silent walk."
  [cwd root]
  (try (not (walk/under? (project-root cwd) (walk/real-path (expand cwd root))))
       (catch Throwable _ true)))

(defn outside-root-refusal
  "The refusal message when `rt` (a resolved real path) is outside the project and
  `allow-outside` was not approved — else nil, meaning the call may proceed."
  [cwd ^Path rt allow-outside tool]
  (when (and rt
             (not (true? allow-outside))
             (try (not (walk/under? (project-root cwd) rt)) (catch Throwable _ true)))
    (str "refused: " rt " is OUTSIDE the project (" (project-root cwd) ").\n"
         tool " searches only where you point it and never wanders out on its own. "
         "To search there: ask the user with `ask_user` first, then re-call with "
         "allow_outside: true (their approval gates it).")))

(defn root-approval-required?
  "The loop's argument gate for every path-scoped read tool: a call that asks to
  leave the project is the one a human confirms. Inside the project, no approval
  is involved at all."
  [{:keys [args]}]
  (true? (:allow_outside args)))

(defn- scan-lines!
  "Collect `path:line:text` for every regular file under `rt` whose CONTENT
  matches `pattern` (regex; literal when it will not compile), optionally
  filtered by an `include` filename glob. Bounded to rt's own filesystem by
  `walk/bounded-walk` — the same walk finds/does not cross a mount.

  Returns the walk stats plus :hits (the vector of match strings)."
  [^Path rt pattern include max-hits max-bytes]
  (let [re     (when (seq (str pattern)) (try (Pattern/compile (str pattern)) (catch Throwable _ nil)))
        lit    (when (and (seq (str pattern)) (nil? re)) (str pattern))
        nmatch (when (and include (seq (str include)) (not= "*" (str include)))
                 (name-matcher include))
        !hits  (atom [])
        visit  (fn [{:keys [^Path path attrs]}]
                 (let [fname (str (.getFileName path))]
                   (when (and (or (nil? nmatch) (nmatch fname))
                              (<= (long (.size attrs)) (long max-bytes))
                              (< (count @!hits) (long max-hits)))
                     (when-let [txt (try (slurp (str path) :encoding "UTF-8")
                                         (catch Throwable _ nil))]
                       (when-not (binary-text? txt)
                         (doseq [[i line] (map-indexed vector (str/split-lines txt))
                                 :when (and (< (count @!hits) (long max-hits))
                                            (if re (re-find re line)
                                                   (str/includes? line lit)))]
                           (swap! !hits conj (str path ":" (inc i) ":" line))))))))]
    (assoc (walk/bounded-walk rt {:visit visit}) :hits @!hits)))

(defn grep* [{:keys [cwd pattern path include allow_outside]}]
  (if (str/blank? (str pattern))
    (bad "grep needs a pattern")
    (let [root (expand cwd (or path "."))
          rt   (try (walk/real-path root) (catch Throwable _ nil))]
      (cond
        (nil? rt)                      (bad (str "no such path: " root))
        (not (fs/directory? (str rt))) (bad (str "not a directory: " rt))
        :else
        (if-let [refuse (outside-root-refusal cwd rt allow_outside "grep")]
          (bad refuse)
          (let [{:keys [hits left]} (scan-lines! rt pattern include 200 2000000)]
            (ok (if (empty? hits)
                  (str "no match for " (pr-str pattern) " under " rt
                       (when (seq left)
                         (str "  (bounded to this one filesystem; skipped "
                              (count left) " other mount(s): "
                              (str/join ", " (take 8 left))
                              (when (> (count left) 8) " …")
                              ")")))
                  (str (str/join "\n" hits)
                       (when (seq left)
                         (str "\n… bounded to one filesystem; skipped "
                              (count left) " other mount(s), not searched")))))))))))

(defn brave-web-search*
  "Search the public web via Brave. Returns the formatted results, or — when we
  cannot run — a message naming the account to set.

  THIS IS A FIRST-CLASS LOCAL TOOL ON PURPOSE. `brave_web_search` also exists as
  the MCP tool `grog-mcp__brave_web_search`, but that one is DEFERRED: the model
  only sees it after calling `tool_search`. A weak local model that never
  reaches for `tool_search` therefore behaves as if it cannot search the web at
  all — the exact failure this tool removes. Attached to every turn, unprefixed,
  so any model can call it directly."
  [{:keys [query count]}]
  (if (str/blank? (str query))
    (bad "brave_web_search needs a non-empty `query`")
    (ok (brave/run-web-search! {:query query :count count}))))

(defn shell* [{:keys [cwd command timeout_ms]}]
  (when (str/blank? (str command))
    (bad "shell needs a command"))
  (let [t (long (or timeout_ms 60000))
        {:keys [out exit timeout?]} (run-capture ["bash" "-lc" (str command)] cwd t)]
    (if timeout?
      (bad out)
      (ok (str "exit " exit "\n" out)))))

;; --- the rest of the belt ----------------------------------------------------
;; Everything below is either a thin, honest wrapper (tree/move/git) or a
;; SESSION-scoped tool whose behaviour needs the running chat (todo list, ask the
;; user, skills, subagents, images). Session tools are built by `session-tools`
;; with the callbacks injected, so this namespace never reaches into the loop or
;; the chat core — the dependency runs one way.

(def ^:private tree-skip
  #{"node_modules" "target" "dist" ".git" ".cpcache" ".shadow-cljs" ".clj-kondo"})

(defn- tree-visitor
  "Build the `:visit-dir`/`:visit` pair that renders a tree, one indented line per
  entry. Shared so the directory and file branches agree on indent and labels."
  [!lines depth-limit]
  (let [emit (fn [^Path rel dir?]
               (let [parts (mapv str rel)]
                 (when-not (str/blank? (str rel))
                   (let [depth (count parts)]
                     (when (<= depth depth-limit)
                       (swap! !lines conj (str (apply str (repeat (max 0 (dec depth)) "  "))
                                               (if dir? "d " "- ") (last parts))))))))]
    [(fn [{:keys [rel]}] (emit rel true))
     (fn [{:keys [rel]}] (emit rel false))]))

(defn directory-tree*
  "Recursive listing, dirs marked `d`. Bounded to the ONE filesystem the root
  lives on (`grog.fs.walk`) — it never crosses into another mount and never
  follows a symlink out. The project directory is free; a root outside it needs
  `allow_outside: true` and the human's approval."
  [{:keys [cwd path max_depth allow_outside]}]
  (let [root (expand cwd (or path "."))
        rt   (try (walk/real-path root) (catch Throwable _ nil))
        depth-limit (long (or max_depth 3))]
    (cond
      (nil? rt)                      (bad (str "no such path: " root))
      (not (fs/directory? (str rt))) (bad (str "not a directory: " rt))
      :else
      (if-let [refuse (outside-root-refusal cwd rt allow_outside "directory_tree")]
        (bad refuse)
        (let [!lines (atom [])
              [visit-dir visit] (tree-visitor !lines depth-limit)
              skip-dir? (fn [^Path rel]
                          (let [parts (mapv str rel)]
                            (or (> (count parts) depth-limit)
                                (some tree-skip parts)
                                (some #(str/starts-with? % ".") parts))))
              {:keys [left]} (walk/bounded-walk rt {:visit visit :visit-dir visit-dir
                                                    :skip-dir? skip-dir?})]
          (ok (str rt "\n" (clip (str/join "\n" @!lines))
                   (when (seq left)
                     (str "\n… (bounded to one filesystem; skipped " (count left)
                          " other mount(s): " (str/join ", " (take 8 left))
                          (when (> (count left) 8) " …") ")")))))))))

(defn move-file* [{:keys [cwd source destination]}]
  (let [s (expand cwd source)
        d (expand cwd destination)]
    (when-not (fs/exists? s) (throw (ex-info (str "no such path: " s) {:path s})))
    (when (fs/exists? d) (throw (ex-info (str "destination already exists: " d) {:path d})))
    (when-let [p (fs/parent d)] (fs/create-dirs p))
    (fs/move s d)
    ;; the same rule as write_file: never claim a move you have not looked at
    (if (fs/exists? d)
      (ok (str "moved " s " -> " d " (verified: destination exists)"))
      (bad (str "move reported no error but " d " does not exist")))))

(defn git* [{:keys [cwd args]}]
  (let [argv (into ["git"] (map str (or args [])))
        {:keys [out exit timeout?]} (run-capture argv cwd 60000)]
    (if timeout?
      (bad out)
      (ok (str "git " (str/join " " (or args [])) " -> exit " exit "\n" out)))))

;; --- find_files: a walk that never leaves its filesystem --------------------
;;
;; The point is not the searching — it is the STARTING POINT and the BOUNDARY.
;; There is no default root, so a model cannot "go find" on a whim; it must name
;; where the walk begins. The project directory is free. Anywhere else is
;; gated by the human (`allow_outside` → the loop's approval dialog). And once
;; walking, the traversal is bound to the ONE filesystem the root lives on
;; (`grog.fs.walk`), so it cannot wander into another mount, /proc, or a FUSE
;; share no matter what the path looks like.

(def ^:private find-default-results 100)
(def ^:private find-default-file-bytes 1000000)
(def ^:private find-default-depth 20)

(defn find-files*
  "Walk `root` — REQUIRED, no default and no \"/\" shortcut — bounded to the one
  filesystem it lives on, and return filename and/or content matches.

  `name` filters files (glob or regex); `query` matches content (regex) and
  emits `rel:line:text`. With neither, every (capped) file is listed. A root
  outside the project is refused unless `allow_outside` was approved."
  [{:keys [cwd root name query max_depth max_results max_file_bytes
           extensions exclude_dirs include_hidden follow_symlinks allow_outside]}]
  (if (str/blank? (str root))
    (bad (str "find_files needs an explicit `root` — there is no default and no \"/\" shortcut. "
              "Name the directory to walk (the project dir, or a path under it)."))
    (let [root-str (expand cwd root)
          rt (try (walk/real-path root-str) (catch Throwable _ nil))]
      (cond
        (nil? rt)
        (bad (str "root does not exist: " root-str))

        (not (fs/directory? (str rt)))
        (bad (str "not a directory: " rt))

        (and (outside-project? cwd root-str) (not (true? allow_outside)))
        (bad (outside-root-refusal cwd rt allow_outside "find_files"))

        :else
        (let [nmatch    (when (seq (str name)) (name-matcher name))
              re        (when (seq (str query)) (try (Pattern/compile (str query)) (catch Throwable _ nil)))
              lit       (when (and (seq (str query)) (nil? re)) (str query))
              content?  (boolean (or re lit))
              max-res   (long (or max_results find-default-results))
              max-bytes (long (or max_file_bytes find-default-file-bytes))
              max-depth (long (or max_depth find-default-depth))
              skip-set  (into tree-skip (map str (or exclude_dirs [])))
              ext-set   (when (seq extensions)
                          (set (map #(str/lower-case (str/replace (str %) #"^\." "")) extensions)))
              !hits     (atom [])
              skip-dir? (fn [^Path rel]
                          (let [parts (mapv str rel)]
                            (or (> (count parts) max-depth)
                                (some skip-set parts)
                                (and (not include_hidden)
                                     (some #(str/starts-with? % ".") parts)))))
              visit     (fn [{:keys [^Path path ^Path rel attrs]}]
                          (let [fname (str (.getFileName path))
                                fext  (str/lower-case (str (or (fs/extension (str path)) "")))]
                            (when (and (or (nil? ext-set) (contains? ext-set fext))
                                       (or (nil? nmatch) (nmatch fname)))
                              (if content?
                                (when (and (<= (long (.size attrs)) max-bytes)
                                           (< (count @!hits) max-res))
                                  (when-let [txt (try (slurp (str path) :encoding "UTF-8")
                                                      (catch Throwable _ nil))]
                                    (when-not (binary-text? txt)
                                      (doseq [[i line] (map-indexed vector (str/split-lines txt))
                                              :when (and (< (count @!hits) max-res)
                                                         (if re (re-find re line)
                                                                (str/includes? line lit)))]
                                        (swap! !hits conj (str rel ":" (inc i) ":" line))))))
                                (when (< (count @!hits) max-res)
                                  (swap! !hits conj (str rel)))))))
              {:keys [dirs files left device root]}
              (walk/bounded-walk rt {:visit visit :skip-dir? skip-dir?
                                     :follow-links? (boolean follow_symlinks)})]
          (ok (str "find_files: " (count @!hits) " match(es) under " root "\n"
                   "boundary: " device " (one filesystem — not crossed)"
                   "  ·  scanned " files " file(s) in " dirs " dir(s)"
                   (when (seq left)
                     (str "\nskipped " (count left) " other filesystem(s), NOT searched: "
                          (str/join ", " (take 12 left))
                          (when (> (count left) 12) " …")))
                   "\n" (str/join "\n" @!hits))))))))


(def ^:private task-statuses #{"open" "in-progress" "done"})

(defn task-handlers
  "A per-session todo list. `!tasks` is the session's atom (a vector of
  {:id :subject :status :description :blocked_by}); every op returns the WHOLE
  list so the model always reads the current state rather than its memory of it."
  [!tasks]
  {"task"
   (fn [{:keys [op id subject description status blocked_by]}]
     (let [op (keyword (or op "read"))]
       (case op
         :read (ok (if (seq @!tasks) (pr-str @!tasks) "(no tasks)"))
         :plan (let [ts (vec (map-indexed
                              (fn [i t] {:id (inc i)
                                         :subject (str (:subject t))
                                         :status "open"
                                         :description (str (:description t))
                                         :blocked_by (vec (or (:blocked_by t) []))})
                              (or (:tasks subject) [])))]
                 (reset! !tasks ts)
                 (ok (str "planned " (count ts) " task(s)\n" (pr-str ts))))
         :add (let [t {:id (inc (long (apply max 0 (map :id @!tasks))))
                      :subject (str subject)
                      :status "open"
                      :description (str description)
                      :blocked_by (vec (or blocked_by []))}]
                (swap! !tasks conj t)
                (ok (pr-str @!tasks)))
         :update (do (swap! !tasks (fn [ts] (mapv #(if (= (:id %) id)
                                                     (merge % (cond-> {}
                                                                subject (assoc :subject (str subject))
                                                                description (assoc :description (str description))
                                                                status (assoc :status (str status))
                                                                blocked_by (assoc :blocked_by (vec blocked_by))))
                                                     %) ts)))
                     (ok (pr-str @!tasks)))
         :start (do (swap! !tasks (fn [ts] (mapv #(if (= (:id %) id) (assoc % :status "in-progress") %) ts)))
                    (ok (pr-str @!tasks)))
         :complete (do (swap! !tasks (fn [ts] (mapv #(if (= (:id %) id) (assoc % :status "done") %) ts)))
                       (ok (pr-str @!tasks)))
         :delete (do (swap! !tasks (fn [ts] (vec (remove #(= (:id %) id) ts))))
                     (ok (pr-str @!tasks)))
         :clear (do (reset! !tasks []) (ok "(cleared)"))
         (bad (str "unknown task op " (pr-str op)
                   " — use read|plan|add|update|start|complete|delete|clear")))))})

(defn chron-tool-spec
  "The `chron` tool's schema — list/add/remove over DURABLE, per-project tasks.

  This is the agent half of scheduling: a session can arrange its own follow-up
  instead of waiting for a human to type `/chron add`. Tasks live in the edn store
  keyed by id and carry `:project`, so they survive a restart — unlike anything the
  scheduler read at boot."
  []
  {:name "chron"
   :description (str "Scheduled follow-up tasks, per project, DURABLE across restarts. "
                     "list: tasks for the bound project (all if none is set). "
                     "add: needs yes=true — you are writing durable state, so only when "
                     "the user asked for a schedule. "
                     "remove: delete a stored task by id (grog.edn tasks cannot be removed this way). "
                     "A task's :project is the pin; without it the task follows whatever "
                     "project was last active, which is why pinning matters.")
   :parameters {:type "object"
                :properties {:op {:type "string"
                                  :description "list | add | remove"}
                             :id {:type "string"
                                  :description "task id (add/remove)"}
                             :project {:type "string"
                                       :description "override the bound project (rare)"}
                             :every-minutes {:type "integer"
                                             :description "interval for add"}
                             :instruction {:type "string"
                                           :description "what to run on each tick (add)"}
                             :yes {:type "boolean"
                                   :description "true only when the user asked for this schedule"}}
                :required ["op"]}})

(defn chron-handler
  "Handler for the `chron` tool. `project-thunk` supplies the bound project at call
  time — resolved per call, not captured at session creation, for the same reason
  the procedure tool takes a thunk: a task must be pinned to the project it belongs
  to, not to whichever one happened to be active when this tool was built."
  [project-thunk]
  (fn [{:keys [op id project every-minutes instruction yes]}]
    (try
      (let [op (or (not-empty (str op)) "list")
            p (or (not-empty (str project)) (project-thunk))]
        (case op
          "list"
          (ok (let [rows (if p (chron/tasks-for-project p) (chron/all-tasks))]
                (if (empty? rows)
                  (str "no tasks" (when p (str " for project " p)))
                  (str/join "\n"
                            (map (fn [t]
                                   (str (:id t) " [" (or (:project t) "-") "] every "
                                        (str (or (:interval-seconds t)
                                                 (* 60 (or (:every-minutes t) 0))) "s")
                                        (when-let [lr (chron/last-run (:id t))]
                                          (str " last-run " lr))
                                        (when (str/blank? (:instruction t))
                                          " — NO INSTRUCTION, would be skipped")))
                                  rows)))))
          "add"
          (cond
            ;; The gate. A schedule is durable state that outlives this turn, so the
            ;; model must not invent one — same posture as procedure's `yes`.
            (not (true? yes)) (bad "chron op=add needs yes=true — you are writing durable scheduled state; only when the user asked for it")
            (str/blank? (str id)) (bad "add needs an id")
            (str/blank? (str instruction)) (bad "add needs an instruction — what should run?")
            (not (pos? (or every-minutes 0))) (bad "add needs a positive every-minutes")
            :else
            (let [t (chron/add-task! {:id id
                                      :project p
                                      :every-minutes (long every-minutes)
                                      :instruction (str/trim instruction)})
                  lr (chron/last-run (:id t))]
              (ok (str "scheduled " (:id t) " for project "
                       (or (:project t) "<global fallback>") " every "
                       every-minutes "m" (when lr (str "; last ran " lr))))))
          "remove"
          (if (str/blank? (str id))
            (bad "remove needs an id")
            (if (chron/remove-task! id)
              (ok (str "removed " id))
              (bad (str "no stored task " id " — grog.edn tasks come from config"))))
          (bad (str "unknown op " (pr-str op) " — use list, add, remove"))))
      (catch Throwable e (bad (.getMessage e))))))

(defn procedure-tool-spec
  "The `procedure` meta-tool's schema — one tool, four ops, like `skill` and `task`.

  A procedure is a work loop written down once and run again on demand. It is NOT a
  skill: a skill is instructions the MODEL reads, a procedure is a sequence of shell
  commands a RUNNER executes with no model at all. That distinction is the whole
  reason to have both."
  []
  {:name "procedure"
   :description (str "Run a saved PROCEDURE for this project: a work loop written down "
                     "once and re-run on demand, with no model in the loop. "
                     "op=list|check|run. "
                     "list shows the project's procedures. "
                     "check validates one against the format contract WITHOUT running "
                     "anything — always do this before run. "
                     "run executes it: its `check` forms must all pass or NOTHING runs "
                     "(that is the gate), then its `step` forms run in order and stop at "
                     "the first failure. "
                     "`inputs` fills the procedure's declared inputs; an undeclared name is "
                     "an error, not a silent default. "
                     "A step marked :mutating needs either yes=true (you are claiming the "
                     "user approved ALL of them) or it will refuse to run — never set "
                     "yes=true to get past a refusal; ask the user instead.")
   :parameters {:type "object"
                :properties {:op {:type "string"
                                  :description "list | check | run"}
                             :name {:type "string"
                                    :description "the procedure id (its file name, sans .edn)"}
                             :inputs {:type "object"
                                      :description "values for the procedure's declared inputs"}
                             :yes {:type "boolean"
                                   :description (str "run :mutating steps without asking. Only "
                                                     "when the user has approved them all.")}
                             :from {:type "integer"
                                    :description "resume at this form number (printed after a failure)"}
                             :only {:type "array" :items {:type "string"}
                                    :description "run only these form ids"}}
                :required ["op"]}})

(defn- format-procedure-row
  "One row for the `procedure` tool's list: id, provenance, :about, counts, and its
  last run.

  A procedure that cannot RUN must not be presented as though it can — that is where a
  careless `run` starts — so an INVALID row says so and points at `op=check`. That is
  distinct from BROKEN (the file did not even parse)."
  [dir r]
  (if (:error r)
    (format "%-20s BROKEN: %s" (:id r) (:error r))
    (let [proc (try (procedures/load-procedure dir (:id r)) (catch Throwable _ nil))
          probs (when proc (try (procedures/check-procedure proc (:id r))
                                (catch Throwable _ nil)))]
      (if (seq probs)
        (format "%-20s INVALID (%d problem(s)) — run op=check %s"
                (:id r) (count probs) (:id r))
        (let [last-run (try (history/summarize-last (:id r)) (catch Throwable _ nil))]
          (format "%-20s %-6s %s  [%d check(s), %d step(s)]\n%-21s%s"
                  (:id r)
                  (str (or (:provenance r) ""))
                  (:about r)
                  (:checks r) (:steps r)
                  ""
                  (or last-run "never run")))))))

(defn portable-tool?
  "Is `name` safe to offer in a LOOKUP (`/q`) — can it not write to the user's
  machine, run a command or ask a question?

  An ALLOWLIST of the read-only names: read_file, find_files, grep, list_dir,
  directory_tree. `move_file` renames a file and is NOT on it. Being an allowlist
  means a tool added to the belt later is withheld from `/q` until someone
  decides it is a lookup — the safe default, not the reverse."
  [n]
  (contains? #{"read_file" "find_files" "grep" "list_dir" "directory_tree"} (str n)))

(defn session-tools
  "The SESSION-scoped half of the belt. Returns {:tools <schemas> :handlers
  {name fn}}; the loop merges these over the static `tools` table. Callbacks are
  injected (`ask-user!`, `load-skill!`, `spawn-agent!`, `view-image!`) so this
  namespace stays independent of the loop and the chat core.

  `ask-user!` is the one that matters most: it is how the model asks a question,
  and it must BLOCK until a human answers — the same contract ECA's
  `chat/askQuestion` had."
  [{:keys [ask-user! load-skill! spawn-agent! view-image! !tasks
           procedure-dir !procedure-run project-thunk]
    :or {!tasks (atom [])
         project-thunk (fn [] (config/active-project-name))}}]
  (let [schemas-base
        [{:name "ask_user"
          :description (str "Ask the human a question and WAIT for the answer. Use when a "
                            "decision is genuinely the user's (an ambiguous instruction, a "
                            "destructive choice, a preference). Supply options when they are "
                            "enumerable; free-form answers are allowed unless allow_freeform "
                            "is false.")
          :parameters {:type "object"
                       :properties {:question {:type "string"}
                                    :options {:type "array" :items {:type "string"}}
                                    :allow_freeform {:type "boolean"}}
                       :required ["question"]}}

         {:name "skill"
          :description "Load a skill by id: its instructions are returned to you. Call with no id to list the available skills."
          :parameters {:type "object" :properties {:id {:type "string"}}}}

         {:name "spawn_agent"
          :description (str "Run a subagent on a task in an isolated context and return only its "
                            "final answer. Use for research or a self-contained subtask that would "
                            "otherwise flood this conversation with tool output. The subagent has "
                            "a bounded step budget and stops when the user presses Stop; only "
                            "start/progress lines appear in this transcript.")
          :parameters {:type "object"
                       :properties {:prompt {:type "string"}
                                    :cwd {:type "string"}}
                       :required ["prompt"]}}

         {:name "view_image"
          :description (str "Look at an image file (png/jpg). The image is attached to the "
                            "conversation so you can see it on the NEXT step.")
          :parameters {:type "object" :properties {:path {:type "string"}}
                       :required ["path"]}}

         {:name "task"
          :description (str "The session todo list. op=read|plan|add|update|start|complete|delete|clear. "
                            "plan takes `tasks` (a vector of {subject description blocked_by}); "
                            "add takes subject/description; update/start/complete/delete take id.")
          :parameters {:type "object"
                       :properties {:op {:type "string"}
                                    :id {:type "integer"}
                                    :subject {:type "string"}
                                    :description {:type "string"}
                                    :status {:type "string"}
                                    :blocked_by {:type "array" :items {:type "integer"}}
                                    :tasks {:type "array" :items {:type "object"}}}
                       :required ["op"]}}

         ;; A PROCEDURE is a different thing from a skill and from a task: a skill is
         ;; text the MODEL reads, a task is a thing a HUMAN does, and a procedure is
         ;; a sequence of shell commands a RUNNER executes with no model at all.
         ]

        ;; THE PROCEDURE TOOL IS ALWAYS PRESENT NOW.
        ;;
        ;; It used to be gated on a captured directory: no active project at session
        ;; creation meant no tool at all. Resolution is per call, so "is there a
        ;; directory?" is not knowable here and the question is moot — a call with no
        ;; project bound gets a clear error naming that fact, which is more useful
        ;; than the tool silently not existing. (A tool that can only explain its own
        ;; absence is still a lie; this one explains a real condition instead.)
        schemas (into [(procedure-tool-spec) (chron-tool-spec)] (vec schemas-base))

        handlers
        (cond-> (assoc (task-handlers !tasks) "chron" (chron-handler project-thunk))
          ;; WRAPPED IN `ok`, like every other handler: returning the raw string
          ;; meant `dispatch!` got a String, read `:text` as nil, and called
          ;; `(assoc "…" :text …)` — the ClassCastException that killed a live
          ;; turn the moment the agent asked a question (2026-10-19).
          ask-user!    (assoc "ask_user" (fn [{:keys [question options allow_freeform]}]
                                           (ok (ask-user! {:prompt question
                                                           :options options
                                                           :allow-freeform? (not (false? allow_freeform))}))))
          load-skill!  (assoc "skill" (fn [{:keys [id]}]
                                        (try (ok (load-skill! id))
                                             (catch Throwable e (bad (.getMessage e))))))
          spawn-agent! (assoc "spawn_agent" (fn [{:keys [prompt cwd]}]
                                              (try (ok (spawn-agent! {:prompt (str prompt) :cwd cwd}))
                                                   (catch Throwable e (bad (str "subagent failed: " (.getMessage e)))))))
          view-image!  (assoc "view_image" (fn [{:keys [path]}]
                                             (try (view-image! {:cwd (System/getProperty "user.dir") :path path})
                                                  (catch Throwable e (bad (.getMessage e))))))
          ;; THE PROCEDURE TOOL. Deliberately NOT a thin pass-through to the runner:
          ;; `run` is a bundle of arbitrary shell commands, so it is gated like the
          ;; `shell` tool, and the model cannot self-approve — `yes` is the model
          ;; ASSERTING the user agreed, which is why the schema tells it not to.
          procedure-dir
          (assoc "procedure"
                 (fn [{:keys [op name inputs yes from only]}]
                   (try
                     ;; Resolve NOW, per call. The directory of whichever project is
                     ;; active at THIS moment — not one captured when the session was
                     ;; created, which is how a valid procedure in the conversation's
                     ;; own project came back as "no procedures".
                     ;;
                     ;; `procedure-dir` is supplied as a THUNK, matching the
                     ;; `!procedure-run` convention already used here: `!x` reads as
                     ;; `(x)`, so the binding is CALLED, not dereferenced. A File
                     ;; passed for this key would be invoked and throw a ClassCastException.
                     (let [dir (procedure-dir)
                           op (or (not-empty (str op)) "list")]
                       (when-not dir
                         (throw (ex-info "no project is bound, so there is no procedures/ directory"
                                         {})))
                       (case op
                         "list"
                         (ok (let [rows (procedures/list-procedures dir)]
                               (if (empty? rows)
                                 (str "no procedures in " (str dir)
                                      " — a procedure is a <name>.edn file there")
                                 (str/join "\n"
                                           (map #(format-procedure-row dir %) rows)))))
                         "check"
                         (if (str/blank? (str name))
                           (bad "check needs a name")
                           (let [proc (procedures/load-procedure dir (str name))]
                             (if-not proc
                               (bad (str "no such procedure: " (pr-str (str name))
                                         " — call procedure op=list to see them"))
                               (let [probs (procedures/check-procedure proc (str name))]
                                 (if (empty? probs)
                                   (ok (str (:id proc) " is runnable: "
                                             (or (:about proc) "")
                                             " (" (count (:inputs proc)) " input(s), "
                                             (count (:checks proc)) " check(s), "
                                             (count (:claims proc)) " claim(s), "
                                             (count (:steps proc)) " step(s))"))
                                   (bad (str (:id proc) " has " (count probs)
                                             " problem(s) — it will not run:\n  "
                                             (str/join "\n  " probs))))))))

                         "run"
                         (if (str/blank? (str name))
                           (bad "run needs a name")
                           (let [proc (procedures/load-procedure dir (str name))]
                             (if-not proc
                               (bad (str "no such procedure: " (pr-str (str name))))
                               (if-let [probs (not-empty (procedures/check-procedure
                                                          proc (str name)))]
                                 (bad (str (:id proc) " will not run — "
                                           (count probs) " problem(s):\n  "
                                           (str/join "\n  " probs)))
                                 ;; The runner reports through :emit; collect it so
                                 ;; the model sees the SAME log a human would.
                                 (let [log (atom [])
                                       res (!procedure-run
                                            proc {:inputs ;; THE INPUT KEYS, and why `name` and not `str`. `inputs` arrives as JSON, so a
                               ;; key written "repo" lands here as the KEYWORD :repo.
                               ;; `(str :repo)` is ":repo" — colon and all — while
                               ;; `merge-inputs` compares against `(name (:id i))`,
                               ;; plain strings. Nothing ever matched: every procedure
                               ;; declaring an input was rejected with "unknown
                               ;; input(s): :repo; this procedure declares: repo",
                               ;; showing one name on both sides of the mismatch.
                               ;; `name` strips the colon for a keyword and is a no-op
                               ;; for a string, so both shapes work.
                               ;;
                               ;; QUALIFIED AS `clojure.core/name` ON PURPOSE: this fn
                               ;; destructures `{:keys [op name inputs yes from only]}`,
                               ;; so `name` here is the PROCEDURE NAME — a String. A bare
                               ;; `(name k)` therefore CALLS that String and throws
                               ;; "String cannot be cast to IFn", which the surrounding
                               ;; `(catch Throwable e (bad …))` reports as a mysterious
                               ;; failure. The shadow is easy to miss because `name`
                               ;; reads like a core function.
                               (into {} (map (fn [[k v]] [(clojure.core/name k) (str v)])
                                             (or inputs {})))
                                                  :yes? (true? yes)
                                                  :from from
                                                  :only only
                                                  :emit (fn [e] (swap! log conj
                                                                        (str (:text e)
                                                                             (when-let [o (not-empty (str (:out e)))]
                                                                               (str "\n" o)))))})
                                       body (str/join "\n" (remove str/blank? @log))
                                       summary (case (:status res)
                                                 :refused (str "REFUSED — a check failed, so nothing ran")
                                                 :failed (str "FAILED at step " (:stopped-at res)
                                                              " (resume with from=" (:resume-from res) ")")
                                                 :ok (str "OK — " (:ran res) " step(s) passed")
                                                 (str (:status res)))]
                                   (if (= :ok (:status res))
                                     (ok (str body "\n\n" summary))
                                     (bad (str body "\n\n" summary))))))))

                         (bad (str "unknown op " (pr-str op) " — use list, check or run"))))
                     (catch Throwable e (bad (.getMessage e)))))))]
    ;; `schemas` IS A VALUE, NOT A FUNCTION. `(if (seq handlers) schemas [])` parsed
    ;; as a call of `schemas` with no arguments, so it threw
    ;; "String cannot be cast to IFn" — and the enclosing `(catch Throwable e (bad …))`
    ;; turned that into an error string, which is why every procedure op looked
    ;; broken rather than why the map was malformed. It was pre-existing; the
    ;; procedure-tool test caught it only once the handler stopped failing earlier.
    {:tools schemas
     :handlers handlers}))

(def tools
  "The toolbelt. Schemas are JSON Schema objects (the shape providers accept)."
  [{:name "read_file"
    :description "Read a UTF-8 text file. Returns the absolute path, the line count and the content."
    :parameters {:type "object" :properties {:path {:type "string"}
                                             :offset {:type "integer" :description "1-based first line"}
                                             :limit {:type "integer" :description "max lines"}}
                 :required ["path"]}
    :handler read-file*}

   {:name "write_file"
    :description "Write a file (creating parent directories). Reads it back and reports whether the bytes landed."
    :parameters {:type "object" :properties {:path {:type "string"} :content {:type "string"}}
                 :required ["path" "content"]}
    :handler write-file*}

   {:name "edit_file"
    ;; ECONOMY: this string rides EVERY request, so it carries only what the
    ;; model needs BEFORE it acts — which shape to pick, that `new_content` is
    ;; required, and that a refusal is safe to retry. Everything else (EOL
    ;; tolerance, the delimiter check, absent-vs-empty, binary files) lives in the
    ;; REFUSAL the model pays for only when it gets it wrong, which is the same
    ;; rule as the loop's lazy toolbelt: do not pay per-turn for a fact that is
    ;; only needed once. `scripts/edit-file-verify-test.clj` asserts the budget,
    ;; because a prose rule with no test regrows at the next helpful edit.
    :description (str "Edit ONE UTF-8 text file (code included), then re-read it and report "
                      "what was MEASURED. Pick ONE shape: ANCHOR mode (`original_content` -> "
                      "`new_content`, the exact text to replace) or REGION mode "
                      "(`start_line`+`end_line` -> `new_content`, 1-based inclusive, for a "
                      "block too long to resend verbatim). Both together is REFUSED. "
                      "`new_content` is required in both modes; `\"\"` deletes. A refused call "
                      "writes NOTHING and says what to change, so it is always safe to retry.")
    :parameters {:type "object"
                 :properties {:path {:type "string"
                                     :description "the FILE to edit — required, never defaults to cwd"}
                              :original_content {:type "string"
                                                 :description "ANCHOR mode (exclusive with start_line): the exact text to replace; line endings tolerated. Read the file first — a near miss is reported, not guessed at"}
                              :new_content {:type "string"
                                            :description "replacement text, required in BOTH modes (pass \"\" to delete). Normalised to the file's own EOL style"}
                              :start_line {:type "integer"
                                           :description "REGION mode: first line to replace, 1-based inclusive"}
                              :end_line {:type "integer"
                                         :description "REGION mode: last line to replace, inclusive (defaults to start_line)"}
                              :all_occurrences {:type "boolean"
                                                :description "ANCHOR mode: replace every hit, not just the first"}}
                 :required ["path" "new_content"]}
    :handler edit-file*}

   {:name "list_dir"
    :description "List a directory (dirs marked d)."
    :parameters {:type "object" :properties {:path {:type "string"}}}
    :handler list-dir*}

   {:name "grep"
    :description "Search file contents (regex; literal if it will not compile) under a root, bounded to the ONE filesystem the root lives on. The project directory is free; a root outside it is refused unless you ask the user and re-call with allow_outside: true. Returns path:line:text. Prefer find_files for a typed, capped, multi-filter search."
    :parameters {:type "object" :properties {:pattern {:type "string"}
                                             :path {:type "string" :description "root to search (default: the project dir)"}
                                             :include {:type "string" :description "filename glob, e.g. *.clj"}
                                             :allow_outside {:type "boolean" :description "search outside the project — requires the user's approval"}}
                 :required ["pattern"]}
    :handler grep*}

   {:name "find_files"
    :description (str "Search files under an EXPLICIT root: filename matches (glob or regex) and/or "
                      "content lines. STARTING POINT REQUIRED — there is no default root. The walk is "
                      "bound to the ONE filesystem the root lives on: it never crosses into another "
                      "mount, /proc, /sys or a FUSE share, and never follows symlinks out. The project "
                      "directory is free; a root outside it is refused unless you first ask the user "
                      "(ask_user) and re-call with allow_outside: true. Prefer this over `shell` "
                      "find/grep for locating files.")
    :parameters {:type "object"
                 :properties {:root {:type "string" :description "directory to walk — REQUIRED, no default"}
                              :name {:type "string" :description "glob or regex on the filename, e.g. *.clj"}
                              :query {:type "string" :description "regex matched against file CONTENT; emits rel:line:text"}
                              :max_depth {:type "integer" :description "default 20"}
                              :max_results {:type "integer" :description "default 100"}
                              :max_file_bytes {:type "integer" :description "skip larger files for content search (default 1000000)"}
                              :extensions {:type "array" :items {:type "string"} :description "allowlist, e.g. [clj cljs]"}
                              :exclude_dirs {:type "array" :items {:type "string"}}
                              :include_hidden {:type "boolean"}
                              :follow_symlinks {:type "boolean" :description "default false"}
                              :allow_outside {:type "boolean" :description "leave the project — requires the user's approval"}}
                 :required ["root"]}
    :handler find-files*}

   {:name "shell"
    :description "Run a shell command (bash -lc) in the working directory and return its merged output. Use for git, builds and one-off inspection."
    :parameters {:type "object" :properties {:command {:type "string"}
                                             :timeout_ms {:type "integer"}}
                 :required ["command"]}
    :handler shell*}

   {:name "directory_tree"
    :description "Recursive directory listing (dirs marked d), bounded to the ONE filesystem the root lives on. The project directory is free; a root outside it is refused unless you ask the user and re-call with allow_outside: true. Skips dotfiles and build/cache dirs."
    :parameters {:type "object" :properties {:path {:type "string"}
                                             :max_depth {:type "integer"}
                                             :allow_outside {:type "boolean" :description "list outside the project — requires the user's approval"}}
                 :required ["path"]}
    :handler directory-tree*}

   {:name "move_file"
    :description "Move or rename a path. Fails if the destination exists; verifies the destination afterwards."
    :parameters {:type "object" :properties {:source {:type "string"} :destination {:type "string"}}
                 :required ["source" "destination"]}
    :handler move-file*}

   {:name "git"
    :description "Run a git subcommand in the working directory and return its output."
    :parameters {:type "object" :properties {:args {:type "array" :items {:type "string"}}}
                 :required ["args"]}
    :handler git*}

   ;; WEB SEARCH, ALWAYS ATTACHED. Same tool as the deferred
   ;; `grog-mcp__brave_web_search`, but in the LOCAL belt so neither model has to
   ;; call `tool_search` first. See `brave-web-search*`. Its schema is dropped
   ;; when no Brave key is configured (`toolbelt`), so an unconfigured install
   ;; does not advertise a tool that can only explain its own absence.
   {:name "brave_web_search"
    :description (str "Search the public web via Brave Search. Use whenever a current, factual, "
                      "or web-sourced answer is needed. Attached by default — no tool_search needed.")
    :parameters {:type "object"
                 :properties {:query {:type "string" :description "Search query (keywords or question)."}
                              :count {:type "integer" :description "Max results (1–10, default 5)."}}
                 :required ["query"]}
    :handler brave-web-search*}])

(defn- brave-configured?
  "Is a Brave key present? Guarded — a keyring failure must not break the belt."
  []
  (try (brave/brave-search-configured?) (catch Throwable _ false)))

(defn toolbelt
  "The static belt, minus `brave_web_search` when no Brave key is configured.
  Kept as one function so the schema list (`provider-tools`) and the handler table
  (`handlers`) can NEVER disagree about whether the tool exists — advertising a
  schema whose handler is missing is how a model calls a tool that cannot run."
  []
  (if (brave-configured?)
    tools
    (vec (remove #(= "brave_web_search" (:name %)) tools))))

(defn provider-tools
  "OpenAI `tools` for the static belt (minus an unconfigured `brave_web_search`)
  plus any session tools the loop supplies."
  ([cwd] (provider-tools cwd []))
  ([_cwd extra-tools]
   (mapv (fn [{:keys [name description parameters]}]
           {:type "function" :function {:name name :description description :parameters parameters}})
         (concat (toolbelt) extra-tools))))

(defn norm-args
  "JSON arrives with STRING keys; the handlers destructure KEYWORDS. Normalise at
  the boundary once, here, instead of making every handler guess — the same
  boundary that cost grog a day in memory.clj (see the java-collections
  arg-adapter mistake). Values are untouched: nested objects stay as they came."
  [m]
  (when m
    (into {} (map (fn [[k v]] [(if (string? k) (keyword k) k) v])) m)))

(defn handlers
  "The static belt as a name->fn table (`:cwd` injected), with any session
  handlers merged OVER it — a session tool may replace a static one by name.
  Reads `toolbelt`, so the handler for `brave_web_search` exists iff its schema
  was advertised."
  ([cwd] (handlers cwd {}))
  ([cwd extra]
   (merge (into {} (map (fn [{:keys [name handler]}]
                          [name (fn [args] (handler (assoc (norm-args args) :cwd cwd)))]))
                 (toolbelt))
          extra)))

(defn call
  "Dispatch one in-process tool by name. Always returns {:text :error?} — an
  exception becomes a reported failure, never a missing result."
  [table name args]
  (if-let [h (get table name)]
    (try (h (norm-args args))
         (catch Throwable t (bad (str "tool " name " threw: " (.getMessage t)
                                      (when-let [d (ex-data t)] (str " " (pr-str (dissoc d :cause))))))))
    (bad (str "no such tool: " name))))
