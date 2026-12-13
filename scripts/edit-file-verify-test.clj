#!/usr/bin/env bb
;; edit_file's own verification — the checks that do not need a model.
;;
;;   clojure -M scripts/edit-file-verify-test.clj
;;
;; Why this test exists. `edit_file` is one of grog's two SELF-VERIFYING writers:
;; it re-reads the file and reports whether the bytes landed. Its success test has
;; now been wrong TWICE, in the same way and in opposite directions, and both times
;; the file on disk was RIGHT while the report was WRONG:
;;
;;   (a) ORIGINAL: `(and ok? (or all_occurrences (zero? old-left)))` — "no
;;       occurrence of the anchor may survive". That is false for any edit that
;;       keeps the anchor and adds text around it, which is the ordinary
;;       "append a line below this line" edit. Reported
;;       "EDIT FAILED VERIFICATION ... written=N read-back=N" for a write that had
;;       landed. Hit twice on 2026-10-19 (improvements #14).
;;
;;   (b) FIRST FIX (#14): `(<= old-left n-before)` — "the anchor count may not
;;       increase". Fixes (a), still wrong whenever `new_content` CONTAINS the
;;       anchor: replacing "a" with "aa" legitimately raises the count to 2 and was
;;       rejected although the file was exactly right. Measured 2026-10-23.
;;
;; The lesson, and the reason this file exists rather than a note: whether the
;; anchor count rises, falls or stays is a property of the REPLACEMENT TEXT, not of
;; whether the edit happened. No threshold on that count can be correct, so the
;; verdict is `(= want got)` alone and the counts are reported as evidence only.
;;
;; What it proves:
;;   1. Every legitimate shape of edit SUCCEEDS (append below, replacement that
;;      contains the anchor, in-place removal, prepend-above, all_occurrences).
;;   2. The 2026-10-14 failure class is still CAUGHT: a lying tool / an
;;      interrupted write must not be reported as success. (b)'s fix must not have
;;      been bought by making the verifier credulous — see case 6.
;;   3. A refused edit writes NOTHING (a failed anchor match is not a partial edit).
;;   4. A no-op is reported as no-change, not as "1 replacement(s)".
;;
;; Each case runs against the REAL `edit-file*` with a real temp file, so this
;; tests the shipped verifier rather than a copy of its logic.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.agent.tools :as tools])

(def failures (atom 0))
(defn- check!
  ([id ok?] (check! id ok? nil))
  ([id ok? detail]
   (println (str (if ok? "  PASS  " "  FAIL  ") id (when detail (str "  — " detail))))
   (when-not ok? (swap! failures inc))))

(defn- run-edit
  "Write `text` to a temp file, run the real edit-file* over it, and return
  {:error? :text :before :after :expected}. `expected` is what the file MUST be
  after a successful edit; the checks compare against it rather than against the
  tool's own message."
  [text anchor replacement & [{:keys [all?]}]
   ]
  (let [f (java.io.File/createTempFile "grog-editverify" ".txt")]
    (try
      (spit f text :encoding "UTF-8")
      (let [r (tools/edit-file* {:path (.getAbsolutePath f)
                                 :original_content anchor
                                 :new_content replacement
                                 :all_occurrences (boolean all?)})]
        {:error? (:error? r)
         :text (str (:text r))
         :before text
         :after (slurp f :encoding "UTF-8")})
      (finally (.delete f)))))

(defn- edit-ok?
  "Did the edit land AND get reported as landing? Both, or the case fails: the
  whole point of this test is that the report and the disk must agree."
  [{:keys [error? after]} expected]
  (and (not error?) (= expected after)))

;; --- 1. legitimate edits must all be reported as LANDED -----------------------
(println "=== 1. every legitimate shape of edit succeeds ===")

(let [r (run-edit "draft\n" "draft" "draft\nverified")]
  (check! "append a line BELOW the anchor (the #14 case)" (edit-ok? r "draft\nverified\n")
          (str "error?=" (:error? r) " after=" (pr-str (:after r)))))

(let [r (run-edit "a\n" "a" "aa")]
  (check! "replacement CONTAINS the anchor (count grows) — the residual bug"
          (edit-ok? r "aa\n")
          (str "error?=" (:error? r) " after=" (pr-str (:after r))
               (when (:error? r) (str " | " (first (str/split-lines (:text r))))))))

(let [r (run-edit "hello world\n" "world" "there")]
  (check! "in-place replacement that REMOVES the anchor" (edit-ok? r "hello there\n")
          (str "error?=" (:error? r) " after=" (pr-str (:after r)))))

(let [r (run-edit "one\ntwo\n" "two" "ONE\nTWO")]
  (check! "replacement that re-adds the anchor text elsewhere" (edit-ok? r "one\nONE\nTWO\n")
          (str "error?=" (:error? r) " after=" (pr-str (:after r)))))

(let [r (run-edit "x x x\n" "x" "y" {:all? true})]
  (check! "all_occurrences replaces every hit" (edit-ok? r "y y y\n")
          (str "error?=" (:error? r) " after=" (pr-str (:after r)))))

(let [r (run-edit "body\n" "body" "head\nbody")]
  (check! "prepend ABOVE the anchor (count unchanged)" (edit-ok? r "head\nbody\n")
          (str "error?=" (:error? r) " after=" (pr-str (:after r)))))

;; --- 2. a refused edit must write NOTHING -------------------------------------
(println "=== 2. a refused edit writes nothing (no partial edit) ===")

(let [r (run-edit "alpha beta\n" "gamma" "delta")]
  (check! "missing anchor → refused" (true? (:error? r)) (str "error?=" (:error? r)))
  (check! "missing anchor → file untouched" (= "alpha beta\n" (:after r)) (pr-str (:after r))))

(let [r (run-edit "dup dup\n" "dup" "other")]
  (check! "ambiguous anchor without all_occurrences → refused" (true? (:error? r)))
  (check! "ambiguous anchor → file untouched" (= "dup dup\n" (:after r)) (pr-str (:after r))))

(let [r (run-edit "anything\n" "" "x")]
  (check! "empty anchor → refused" (true? (:error? r)))
  (check! "empty anchor → file untouched" (= "anything\n" (:after r)) (pr-str (:after r))))

;; --- 3. a no-op is not an edit ------------------------------------------------
(println "=== 3. a no-op is reported as no-change, not as a replacement ===")
(let [r (run-edit "same\n" "same" "same")]
  (check! "an edit that changes nothing is NOT reported as a replacement"
          (true? (:error? r))
          (str "error?=" (:error? r) " text=" (pr-str (first (str/split-lines (:text r))))))
  (check! "no-op leaves the file as it was" (= "same\n" (:after r)) (pr-str (:after r))))

;; --- 4. the verifier must still CATCH a failed write ---------------------------
(println "=== 4. the verifier still catches a write that did not happen ===")
;; The 2026-10-14 class: the tool claims a replacement and the file is unchanged.
;; Reproduced honestly by making the file UNWRITABLE after the read — the read
;; succeeds, the write does not, and the caller must NOT be told an edit happened.
;;
;; Dispatched through `tools/call` (the table the loop actually uses) rather than
;; `edit-file*` directly: the loop's contract is that a tool returns
;; {:text :error?}, so a throw is the DISPATCHER's job to convert into a reported
;; failure, and this checks the failure reaches the model as a failure either way.
;;
;; (A read-only file is the fixture; if this box runs as root the chmod does
;; nothing and the case is SKIPPED rather than faked — a silently-green check is
;; worse than a reported skip.)
(let [f (java.io.File/createTempFile "grog-editverify-ro" ".txt")
      table (tools/handlers (System/getProperty "java.io.tmpdir"))]
  (try
    (spit f "draft\n" :encoding "UTF-8")
    ;; `setWritable` returning true does NOT mean the file became unwritable to
    ;; THIS process: root ignores the permission bits, so the chmod "succeeds"
    ;; and the edit still lands — the check fails for a reason unrelated to the
    ;; verifier (measured in CI 2026-12-13, job 184). Skip on root, and on a
    ;; chmod that did not take; a silently-green or silently-red check is worse
    ;; than a reported skip.
    (let [root? (= "root" (System/getProperty "user.name"))
          writable? (.setWritable f false false)]
      (if (or root? (not writable?))
        (println "  SKIP  cannot make the file read-only here" (when root? "(running as root)"))
        (let [r (tools/call table "edit_file" {:path (.getAbsolutePath f)
                                               :original_content "draft"
                                               :new_content "draft\nverified"})
              after (slurp f :encoding "UTF-8")]
          (check! "an unwritable file is NOT reported as a successful edit"
                  (true? (:error? r))
                  (str "error?=" (:error? r) " text=" (pr-str (first (str/split-lines (str (:text r)))))))
          (check! "and the file really is unchanged (so the check is not vacuous)"
                  (= "draft\n" after) (pr-str after)))))
    (finally
      (.setWritable f true true)
      (.delete f))))

;; --- 5. the report says WHAT it verified --------------------------------------
(println "=== 5. the report describes the effect it measured ===")
(let [r (run-edit "line1\nline2\n" "line1" "LINE-ONE")]
  (check! "the message says verified-by-reading-it-back"
          (str/includes? (:text r) "verified by reading it back")
          (pr-str (first (str/split-lines (:text r)))))
  (check! "and it names the number of replacements made"
          (str/includes? (:text r) "1 replacement(s)")
          (pr-str (first (str/split-lines (:text r))))))

(let [r (run-edit "x x x\n" "x" "y" {:all? true})]
  (check! "all_occurrences reports the real count (3), not 1"
          (str/includes? (:text r) "3 replacement(s)")
          (pr-str (first (str/split-lines (:text r))))))

;; NOTE on the anchor COUNTS: they appear in the FAILURE text ("anchor N -> M"),
;; where they are the evidence a human needs to see why a verdict was reached. They
;; are deliberately NOT printed on success — an anchor count is not actionable when
;; the edit landed, and the point of this fix is that it never decides the verdict.
;; Reaching that branch in a test would require the file to change between `spit`
;; and the read-back, which no legitimate fixture can produce; an unwritable file
;; throws at the write (case 4) and is reported by the dispatcher instead. So the
;; branch is covered by the `ok?` cases above — every one of them would have FAILED
;; under the old count-based test — rather than by a fabricated one here.

;; --- 6. the 2026-11-18 defect report (see /tmp/ef.md) ----------------------
;;
;; Each case below FAILS on the build that shipped before this section: that build
;; coerced an absent `new_content` to "", fell back to cwd for a missing `path`,
;; could not match an LF anchor in a CRLF file, wrote Clojure it could not read,
;; rewrote non-UTF-8 files as U+FFFD, treated `"false"` as true, answered
;; anchor-not-found with the head of the file, and had no line-range mode.
(println)
(println "=== 6. the 2026-11-18 report: no silent damage, no silent success ===")

;; 6a. an ABSENT new_content must not become "" — that is how content vanished.
(let [f (java.io.File/createTempFile "grog-editverify-absent" ".txt")]
  (try
    (spit f "keep\nDELETE ME\nkeep2\n" :encoding "UTF-8")
    (let [r (tools/edit-file* {:path (.getAbsolutePath f) :original_content "DELETE ME\n"})]
      (check! "absent new_content is REFUSED, not coerced to \"\"" (true? (:error? r))
              (pr-str (first (str/split-lines (str (:text r))))))
      (check! "and the anchor is still in the file"
              (str/includes? (slurp f :encoding "UTF-8") "DELETE ME")))
    (finally (.delete f))))

;; 6b. absent new_content is NOT the same as an explicit empty one (delete).
(let [f (java.io.File/createTempFile "grog-editverify-del" ".txt")]
  (try
    (spit f "keep\nDELETE ME\nkeep2\n" :encoding "UTF-8")
    (let [r (tools/edit-file* {:path (.getAbsolutePath f)
                               :original_content "DELETE ME\n" :new_content ""})]
      (check! "explicit new_content \"\" DOES delete" (false? (:error? r))
              (pr-str (first (str/split-lines (str (:text r))))))
      (check! "and the text is gone" (= "keep\nkeep2\n" (slurp f :encoding "UTF-8"))))
    (finally (.delete f))))

;; 6c. a missing `path` must never fall back to the working directory.
(let [table (tools/handlers (System/getProperty "user.dir"))]
  (let [r (tools/call table "edit_file" {:original_path "/tmp/x"
                                         :original_content "a" :new_content "b"})]
    (check! "missing `path` is refused" (true? (:error? r))
            (pr-str (first (str/split-lines (str (:text r))))))
    (check! "and the message NAMES the missing argument"
            (str/includes? (:text r) "`path`") (pr-str (:text r))))
  (let [r (tools/call table "edit_file" {:original_content "a" :new_content "b"})]
    (check! "no cwd substitution ('is a directory' is no longer the answer)"
            (not (str/includes? (:text r) "is a directory")) (pr-str (:text r)))))

;; 6d. CRLF: an LF anchor matches, and the file keeps ITS endings.
(let [f (java.io.File/createTempFile "grog-editverify-crlf" ".txt")]
  (try
    (spit f "one\r\ntwo\r\nthree\r\n" :encoding "UTF-8")
    (let [r (tools/edit-file* {:path (.getAbsolutePath f)
                               :original_content "one\ntwo" :new_content "ONE\nTWO"})
          after (slurp f :encoding "UTF-8")]
      (check! "LF anchor matches a CRLF file" (false? (:error? r))
              (pr-str (first (str/split-lines (str (:text r))))))
      (check! "and the file is still CRLF, with LF new_content converted"
              (= "ONE\r\nTWO\r\nthree\r\n" after) (pr-str after)))
    (finally (.delete f))))

;; 6e. The SAME file must not be re-ended: an untouched line's ending survives.
(let [f (java.io.File/createTempFile "grog-editverify-mixed" ".txt")]
  (try
    (spit f "a\r\nb\r\nANCHOR\r\nc\n" :encoding "UTF-8")
    (tools/edit-file* {:path (.getAbsolutePath f) :original_content "ANCHOR" :new_content "NEW"})
    (check! "editing one line does not rewrite other lines' endings"
            (= "a\r\nb\r\nNEW\r\nc\n" (slurp f :encoding "UTF-8"))
            (pr-str (slurp f :encoding "UTF-8")))
    (finally (.delete f))))

;; 6f. The parse guard: a readable .clj must not be left unreadable.
(doseq [[label new] [["unbalanced open paren" "(defn b [] (let [x 1]"]
                     ["unbalanced close paren" "(defn b [] 1))"]
                     ["unterminated string" "(defn b [] \"abc)"]]]
  (let [f (java.io.File/createTempFile "grog-editverify-parse" ".clj")]
    (try
      (spit f "(ns a)\n(defn b [] 1)\n(defn c [] 2)\n" :encoding "UTF-8")
      (let [before (slurp f :encoding "UTF-8")
            r (tools/edit-file* {:path (.getAbsolutePath f)
                                 :original_content "(defn b [] 1)" :new_content new})]
        (check! (str "REFUSED: " label " would break a readable file") (true? (:error? r))
                (pr-str (first (str/split-lines (str (:text r))))))
        (check! (str "REFUSED: " label " left the file untouched")
                (= before (slurp f :encoding "UTF-8"))))
      (finally (.delete f)))))

;; 6g. The parse guard must NOT refuse legitimate Clojure. Each case is a map, so
;; the fixture data cannot be mistaken for the code that reads it.
(defn- edit-case
  "Run one edit against a temp file and return {:error? :text :after}."
  [ext text anchor replacement]
  (let [f (java.io.File/createTempFile "grog-editverify-okparse" ext)]
    (try
      (spit f text :encoding "UTF-8")
      (let [r (tools/edit-file* {:path (.getAbsolutePath f)
                                 :original_content anchor
                                 :new_content replacement})]
        {:error? (:error? r) :text (str (:text r)) :after (slurp f :encoding "UTF-8")})
      (finally (.delete f)))))

(def legitimate-cases
  [{:label "a bracket inside a string"
    :ext ".clj" :text "(ns a)\n(defn b [] 1)\n"
    :anchor "(defn b [] 1)" :new "(defn b [] \"}\")"}
   {:label "a character literal"
    :ext ".clj" :text "(ns a)\n(defn b [] 1)\n"
    :anchor "(defn b [] 1)" :new "(defn b [] \\))"}
   {:label "#js in .cljs"
    :ext ".cljs" :text "#js [1 2 3]\n"
    :anchor "[1 2 3]" :new "[4 5]"}
   {:label "a tagged literal"
    :ext ".clj" :text "#foo {:x 1}\n"
    :anchor "{:x 1}" :new "{:x 2}"}
   {:label "a reader conditional"
    :ext ".cljc" :text "(defn f [] #?(:clj 1 :cljs 2))\n"
    :anchor "1" :new "9"}])

(doseq [{:keys [label ext text anchor new]} legitimate-cases]
  (let [r (edit-case ext text anchor new)]
    (check! (str "NOT refused: " label) (false? (:error? r))
            (pr-str (first (str/split-lines (:text r)))))))

;; 6h. An already-broken file is still editable (the caller may be repairing it).
(let [f (java.io.File/createTempFile "grog-editverify-broken" ".clj")]
  (try
    (spit f "(defn broken []\n" :encoding "UTF-8")
    (let [r (tools/edit-file* {:path (.getAbsolutePath f)
                               :original_content "broken" :new_content "fixed"})]
      (check! "an already-unbalanced file is EDITED, not refused" (false? (:error? r))
              (pr-str (first (str/split-lines (str (:text r))))))
      (check! "and the report warns that it was already unbalanced"
              (str/includes? (:text r) "ALREADY unbalanced") (pr-str (:text r))))
    (finally (.delete f))))

;; 6i. Non-UTF-8 bytes must be REFUSED, never rewritten as U+FFFD.
(let [f (java.io.File/createTempFile "grog-editverify-bin" ".bin")]
  (try
    (with-open [o (java.io.FileOutputStream. f)]
      (.write o (byte-array (map unchecked-byte [0xFF 0xFE 0x41 0x42 0x0D 0x0A]))))
    (let [r (tools/edit-file* {:path (.getAbsolutePath f)
                               :original_content "AB" :new_content "CD"})
          bytes (with-open [i (java.io.FileInputStream. f)]
                  (let [b (byte-array 16)] (vec (take (.read i b) b))))]
      (check! "a non-UTF-8 file is refused" (true? (:error? r))
              (pr-str (first (str/split-lines (str (:text r))))))
      (check! "and its bytes are untouched" (= [-1 -2 65 66 13 10] bytes) (pr-str bytes)))
    (finally (.delete f))))

;; 6j. `all_occurrences` as the string "false" must mean false.
(let [f (java.io.File/createTempFile "grog-editverify-false" ".txt")]
  (try
    (spit f "x x x\n" :encoding "UTF-8")
    (let [r (tools/edit-file* {:path (.getAbsolutePath f)
                               :original_content "x" :new_content "y"
                               :all_occurrences "false"})]
      (check! "\"false\" (string) is false: ambiguous anchor REFUSED" (true? (:error? r))
              (pr-str (first (str/split-lines (str (:text r))))))
      (check! "and no hit was replaced" (= "x x x\n" (slurp f :encoding "UTF-8"))))
    (try
      (let [r (tools/edit-file* {:path (.getAbsolutePath f)
                                 :original_content "x" :new_content "y"
                                 :all_occurrences "true"})]
        (check! "\"true\" (string) is true: all three replaced"
                (and (false? (:error? r)) (= "y y y\n" (slurp f :encoding "UTF-8")))
                (pr-str (slurp f :encoding "UTF-8"))))
      (finally (.delete f)))))

;; 6k. The anchor-not-found diagnostic must show the NEAREST region, not the head.
(let [f (java.io.File/createTempFile "grog-editverify-diag" ".txt")]
  (try
    (spit f (str (apply str (repeat 30 ";; banner ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;\n"))
                 "(defn the-target [x]\n  (inc x))\n")
          :encoding "UTF-8")
    (let [r (tools/edit-file* {:path (.getAbsolutePath f)
                               :original_content "(defn the-target [x]\n  (dec x))"
                               :new_content "x"})
          text (str (:text r))]
      (check! "diagnostic names the nearest line, not the banner"
              (and (str/includes? text "NEAREST REGION")
                   (str/includes? text "the-target"))
              (pr-str (take 160 text)))
      (check! "diagnostic includes line numbers"
              (boolean (re-find #"\s+\d+ \| " text)) (pr-str (take 200 text))))
    (finally (.delete f))))

;; 6l. Region mode: replace lines without reproducing them.
(let [f (java.io.File/createTempFile "grog-editverify-region" ".txt")]
  (try
    (spit f "one\ntwo\nthree\nfour\n" :encoding "UTF-8")
    (let [r (tools/edit-file* {:path (.getAbsolutePath f) :start_line 2 :end_line 3
                               :new_content "TWO\nTHREE\n"})]
      (check! "region mode replaces an inclusive line range" (false? (:error? r))
              (pr-str (first (str/split-lines (str (:text r))))))
      (check! "and only those lines changed"
              (= "one\nTWO\nTHREE\nfour\n" (slurp f :encoding "UTF-8"))
              (pr-str (slurp f :encoding "UTF-8"))))
    (finally (.delete f))))
(let [f (java.io.File/createTempFile "grog-editverify-region2" ".txt")]
  (try
    (spit f "one\ntwo\n" :encoding "UTF-8")
    (let [r (tools/edit-file* {:path (.getAbsolutePath f) :start_line 5 :end_line 9
                               :new_content "x"})]
      (check! "an out-of-range region is refused" (true? (:error? r)))
      (check! "and the file is untouched" (= "one\ntwo\n" (slurp f :encoding "UTF-8"))))
    (finally (.delete f))))

;; 6m. The report's biggest payloads were blamed for "silent truncation". There is
;; no cap; prove a large replacement lands byte-for-byte.
(let [f (java.io.File/createTempFile "grog-editverify-big" ".txt")]
  (try
    (spit f "HEAD\nANCHOR\nTAIL\n" :encoding "UTF-8")
    (let [big (apply str (repeat (* 256 1024) "x"))
          r (tools/edit-file* {:path (.getAbsolutePath f)
                               :original_content "ANCHOR" :new_content big})]
      (check! "a 256 KB replacement is accepted" (false? (:error? r))
              (pr-str (first (str/split-lines (str (:text r))))))
      (check! "and lands EXACTLY, byte for byte"
              (= (str "HEAD\n" big "\nTAIL\n") (slurp f :encoding "UTF-8"))
              (str "len=" (count (slurp f :encoding "UTF-8")))))
    (finally (.delete f))))

;; --- 7. the modes cannot be given contradictory arguments ---------------------
;;
;; Found by probing the rewrite itself, not by a user report: an anchor AND a line
;; range were resolved silently in favour of the region (so an anchor the caller
;; believed was protecting a one-line change was IGNORED), a line number sent as
;; the string "2" became a bare ClassCastException in the model's lap, and
;; `all_occurrences` alongside a region was accepted and then ignored.
(println)
(println "=== 7. contradictory or mistyped mode arguments are refused, not guessed ===")

(let [f (java.io.File/createTempFile "grog-editverify-bothmodes" ".txt")]
  (try
    (spit f "l1\nANCHOR\nl3\nl4\n" :encoding "UTF-8")
    (let [before (slurp f :encoding "UTF-8")
          r (tools/edit-file* {:path (.getAbsolutePath f) :original_content "ANCHOR"
                               :start_line 1 :end_line 2 :new_content "X\n"})]
      (check! "anchor + line range together is REFUSED" (true? (:error? r))
              (pr-str (first (str/split-lines (str (:text r))))))
      (check! "and the anchor is not silently ignored"
              (= before (slurp f :encoding "UTF-8"))))
    (finally (.delete f))))

;; A model that has just read a listing WILL send a line as a string.
(let [f (java.io.File/createTempFile "grog-editverify-strline" ".txt")]
  (try
    (spit f "a\nb\nc\n" :encoding "UTF-8")
    (let [r (tools/edit-file* {:path (.getAbsolutePath f) :start_line "2"
                               :new_content "B\n"})]
      (check! "start_line as the string \"2\" is accepted" (false? (:error? r))
              (pr-str (first (str/split-lines (str (:text r))))))
      (check! "and the right line changed" (= "a\nB\nc\n" (slurp f :encoding "UTF-8"))
              (pr-str (slurp f :encoding "UTF-8"))))
    (finally (.delete f))))

;; ...but a non-number must be a refusal, not a ClassCastException.
(let [f (java.io.File/createTempFile "grog-editverify-badline" ".txt")
      table (tools/handlers (System/getProperty "user.dir"))]
  (try
    (spit f "a\nb\nc\n" :encoding "UTF-8")
    (let [r (tools/call table "edit_file" {:path (.getAbsolutePath f)
                                           :start_line "two" :new_content "X\n"})]
      (check! "a non-numeric start_line is a clear refusal" (true? (:error? r)))
      (check! "and NOT a stringified ClassCastException"
              (not (str/includes? (:text r) "cannot be cast")) (pr-str (:text r)))
      (check! "and the file is untouched" (= "a\nb\nc\n" (slurp f :encoding "UTF-8"))))
    (finally (.delete f))))

;; `all_occurrences` is anchor-mode only; in region mode it must not be ignored.
(let [f (java.io.File/createTempFile "grog-editverify-regionall" ".txt")]
  (try
    (spit f "a\nb\n" :encoding "UTF-8")
    (let [r (tools/edit-file* {:path (.getAbsolutePath f) :start_line 1
                               :new_content "A\n" :all_occurrences true})]
      (check! "all_occurrences with region mode is REFUSED" (true? (:error? r))
              (pr-str (first (str/split-lines (str (:text r))))))
      (check! "and nothing was written" (= "a\nb\n" (slurp f :encoding "UTF-8"))))
    (finally (.delete f))))

;; --- 8. the per-turn prompt budget -----------------------------------------
;;
;; `edit_file`'s description rides EVERY request. Its first version after this
;; rewrite was 929 chars — 2.8x the next-longest tool — because it stated facts a
;; model only needs AFTER it gets something wrong (EOL tolerance, the delimiter
;; check, binary files). Paying per-turn for a fact needed once is the same waste
;; the loop's lazy toolbelt exists to avoid, so those facts live in the REFUSALS
;; and the description carries only what is needed BEFORE the call.
;;
;; This is a test and not a note because prose regrows: the next helpful edit
;; adds a sentence, then another, and nobody measures. The budget is a number so
;; that growth is a FAILURE rather than a review comment.
(println)
(println "=== 8. the description stays a BEFORE-the-call description ===")

(def ^:private desc-budget
  "Chars allowed for `edit_file`'s description. Set just above the measured size
  so a new sentence fails here; raise it only with a measured reason."
  520)

(def ^:private edit-schema
  (or (some #(when (= "edit_file" (:name %)) %) (tools/toolbelt))
      (throw (ex-info "edit_file is not in the belt" {}))))

(check! (format "description is within budget (%d chars, budget %d)"
                (count (:description edit-schema)) desc-budget)
        (<= (count (:description edit-schema)) desc-budget)
        (pr-str (first (str/split-lines (:description edit-schema)))))

;; What MUST be in it: the model cannot act correctly without these.
(doseq [needed ["ANCHOR mode" "REGION mode" "REFUSED" "required"]]
  (check! (str "it still states: " needed)
          (str/includes? (:description edit-schema) needed)
          (pr-str (first (str/split-lines (:description edit-schema))))))

;; What must NOT be: each of these is only needed after a refusal, and the
;; refusal says it. Requiring their ABSENCE is what stops the description
;; growing back, and each is the fact that a refusal was just verified to carry.
;; `start_line` is NOT in this list on purpose: it is how the model SELECTS
;; region mode, so it is needed BEFORE the call. Only facts needed after a
;; refusal are deferred. (The first version of this list included it, and the
;; test failed — which is the check doing its job on its own author.)
(doseq [deferred ["CRLF" "delimiter" "U+FFFD" "all_occurrences"]
         :let [d (:description edit-schema)]]
  (check! (str "the deferred fact is NOT in the description: " deferred)
          (not (str/includes? d deferred)) (pr-str deferred)))

;; Every deferred fact must be TAUGHT by the refusal instead, or it is simply
;; lost — the failure mode of an economy change made carelessly.
(println "  -- and each deferred fact is carried by a refusal instead --")

(let [f (java.io.File/createTempFile "grog-editverify-econ" ".txt")]
  (try
    (spit f "one\r\ntwo\r\n" :encoding "UTF-8")
    (let [r (tools/edit-file* {:path (.getAbsolutePath f)
                               :original_content "one\ntwo" :new_content "x"})]
      (check! "CRLF matching is discovered from an ACCEPT, not a refusal"
              (false? (:error? r)) (pr-str (first (str/split-lines (str (:text r)))))
              )
      (check! "and the file keeps CRLF"
              (= "x\r\n" (slurp f :encoding "UTF-8")) (pr-str (slurp f :encoding "UTF-8"))))
    (finally (.delete f))))

(let [f (java.io.File/createTempFile "grog-editverify-econ2" ".clj")]
  (try
    (spit f "(defn b [] 1)\n" :encoding "UTF-8")
    (let [r (tools/edit-file* {:path (.getAbsolutePath f)
                               :original_content "(defn b [] 1)"
                               :new_content "(defn b [] 1))"})]
      (check! "the delimiter check is explained when it FIRES"
              (str/includes? (:text r) "delimiter problem")
              (pr-str (first (str/split-lines (str (:text r)))))))
    (finally (.delete f))))

(let [f (java.io.File/createTempFile "grog-editverify-econ3" ".txt")]
  (try
    (spit f "a\n" :encoding "UTF-8")
    (let [r (tools/edit-file* {:path (.getAbsolutePath f) :original_content "a"})]
      (check! "absent-vs-empty is explained when it FIRES"
              (str/includes? (:text r) "ABSENT (not empty)")))
    (finally (.delete f))))

(let [f (java.io.File/createTempFile "grog-editverify-econ4" ".txt")]
  (try
    (spit f "x x\n" :encoding "UTF-8")
    (let [r (tools/edit-file* {:path (.getAbsolutePath f)
                               :original_content "x" :new_content "y"})]
      (check! "all_occurrences is named when the anchor is ambiguous"
              (str/includes? (:text r) "all_occurrences")))
    (finally (.delete f))))

(let [f (java.io.File/createTempFile "grog-editverify-econ5" ".txt")]
  (try
    (spit f "a\nb\n" :encoding "UTF-8")
    (let [r (tools/edit-file* {:path (.getAbsolutePath f) :start_line 1
                               :new_content "x"})]
      (check! "start_line is named in the region refusal that needs it"
              (or (false? (:error? r))
                  (str/includes? (:text r) "start_line"))))
    (finally (.delete f))))

(println)
(println (if (zero? @failures)
           "=== ALL PASS"
           (str "=== " @failures " FAILURE(S)")))
(when (pos? @failures) (System/exit 1))
