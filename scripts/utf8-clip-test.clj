#!/usr/bin/env bb
;; A CUT MUST NOT LAND INSIDE A CHARACTER.
;;
;;   clojure -M scripts/utf8-clip-test.clj
;;
;; MEASURED 2026-11-29. Both of the loop's clippers (`grog.agent.tools/clip`,
;; which bounds a tool result at 24 000 chars, and `grog.agent.context/clip`,
;; which bounds a message to fit the window) used `(count s)` as the budget and
;; `(subs s 0 n)` as the cut. `count` and `subs` both count UTF-16 CODE UNITS, so
;; a cut can land BETWEEN the two halves of a surrogate pair — an emoji, or a Han
;; character outside the BMP:
;;
;;   (subs "ok 😀" 0 4)  =>  "ok ?"
;;
;; A LONE SURROGATE IS NOT TEXT. It has no UTF-8 encoding, and every encoder
;; downstream — a java.io.Writer, cheshire's JSON, the JDK's `getBytes` — silently
;; replaces it with `?`. So the tail of a long tool result containing an emoji
;; arrived at the model with a `?` where a character used to be, and the marker
;; that says "N more char(s) were cut" under/over-counted by the surrogate split.
;; There is no error to search for: the bytes come back, they are just `?`.
;;
;; The cut is now made on a CODE POINT boundary, and the count of what was cut is
;; in code points (the unit the marker names). This file proves both, and proves
;; the pre-fix build FAILS it.
;;
;; WHY IT MATTERS BEYOND EMOJI. It is the same class of defect as the display
;; problem in the screenshot that prompted it ("the model is writing UTF-8 and it
;; looks like boxes"): text that LOOKS fine where it was produced and is damaged
;; by one intervening layer. A clipper is such a layer, and it is grog's own code —
;; so it is grog's own bug to hold fixed, whatever the font situation is.

(require '[clojure.string :as str]
         '[grog.agent.tools :as tools]
         '[grog.agent.context :as ctx])

(def failures (atom 0))
(defn- check!
  ([label ok?] (check! label ok? nil))
  ([label ok? detail]
   (println (str (if ok? "  PASS  " "  FAIL  ") label (when detail (str "  — " detail))))
   (when-not ok? (swap! failures inc))))

;; --- the measurement ---------------------------------------------------------

(def ^:private lone-surrogate
  "A high surrogate not followed by a low one, or a low one not preceded by a
  high one. This is the shape that cannot be encoded."
  #"[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]")

(defn- encodable?
  "True when `s` survives a strict UTF-8 encode → decode round trip, i.e. it is
  real text. A lone surrogate throws here rather than becoming `?`."
  [s]
  (try
    (let [enc (.newEncoder java.nio.charset.StandardCharsets/UTF_8)]
      (.onMalformedInput enc java.nio.charset.CodingErrorAction/REPORT)
      (.onUnmappableCharacter enc java.nio.charset.CodingErrorAction/REPORT)
      (.encode enc (java.nio.CharBuffer/wrap ^String s))
      true)
    (catch Throwable _ false)))

(defn- codepoints [^String s] (.codePointCount s 0 (.length s)))

(defn- clean?
  "No lone surrogate, and it still encodes losslessly."
  [s]
  (and (not (re-find lone-surrogate (str s))) (encodable? (str s))))

;; --- A. the tool clipper (a 24 000-code-unit budget) -------------------------
(println "=== A. tools/clip cuts a tool result on a character boundary ===")

;; Put a 2-code-unit emoji at EVERY code-unit position around the limit, so one
;; of the four definitely straddles it. Before the fix every straddling case left
;; a lone surrogate.
(doseq [offset [23997 23998 23999 24000]]
  (let [s (str (apply str (repeat offset "a")) "😀" " tail")
        out (tools/clip s)]
    (check! (str "an emoji straddling the limit (at " offset ") is not split")
            (clean? out)
            (str "ends: " (pr-str (subs out (max 0 (- (count out) 34))))))))

(check! "…and a long emoji-only result is never left unencodable"
        (let [out (tools/clip (apply str (repeat 13000 "😀")))]
          (clean? out))
        "13 000 astral characters, past the 24 000 code-UNIT limit")

(check! "…and a result is still charged the same CODE UNITS as before"
        ;; THE BUDGET IS NOT A CHARACTER COUNT. It was `(count s)` (UTF-16 code
        ;; units) before this fix and it still is, deliberately: widening it to
        ;; code points would let an emoji-heavy result grow to twice the wire size
        ;; it was allowed. So 13 000 emoji (24 000 code points, 26 000 units) is
        ;; NOT cut — it fits the old charge — and 13 001 emoji IS cut, at a
        ;; character boundary, with the marker naming the CHARACTERS lost.
        (let [fits (tools/clip (apply str (repeat 12000 "😀")))          ; 24 000 units
              over (tools/clip (apply str (repeat 13000 "😀")))          ; 26 000 units
              marker (second (re-find #"truncated: (\d+) more char" over))
              n (when marker (parse-long marker))
              kept (when marker (codepoints (first (str/split over #"\n"))))]
          (and (= 12000 (codepoints fits))                    ; untouched
               (clean? over)
               (some? n)
               ;; 24 000 units kept ≈ 12 000 emoji, so ~1 000 characters lost
               (= n (- 13000 kept))
               (< n 1001)))
        "24 000 code units of emoji is not cut; 26 000 is, and the marker counts characters")

;; --- B. the context clipper (a budget, which is the one that runs every step) --
(println)
(println "=== B. grog.agent.context/clip cuts a message on a character boundary ===")

(doseq [budget (range 48 53)]
  (let [s (str (apply str (repeat 50 "a")) "😀😀")
        out (#'ctx/clip s budget)]
    (check! (str "budget " budget ": the cut is never mid-character")
            (clean? out) (pr-str out))))

(check! "a budget that fits everything changes NOTHING"
        (= "ok 😀" (#'ctx/clip "ok 😀" 100)))

(check! "a nil/zero budget is a no-op, not a crash or an empty string"
        (and (= "abc" (#'ctx/clip "abc" nil)) (= "abc" (#'ctx/clip "abc" 0))))

;; --- C. the ordinary cases are untouched ------------------------------------
(println)
(println "=== C. the common case is byte-for-byte unchanged ===")

(check! "a short ASCII string comes back identical" (= "hello" (tools/clip "hello")))
(check! "BMP CJK (one code unit per character) is untouched"
        (= "这是一段中文" (tools/clip "这是一段中文")))
(check! "a 24 001-char CJK string is cut at exactly 24 000 characters"
        (let [out (tools/clip (apply str (repeat 24001 "中")))]
          (and (clean? out)
               (= 24000 (count (first (str/split out #"\n"))))))
        "CJK is all BMP, so the old code was right about it — this pins that the fix did not move it")
(check! "an 800-line cut still counts LINES for the line marker"
        (let [out (tools/clip (str/join "\n" (repeat 900 "line")))]
          (boolean (re-find #"100 more line" out)))
        "the line cap and the character cap are two different ladders")

;; --- D. the pre-fix build fails this ----------------------------------------
(println)
(println "=== D. the old `subs`-based cut is what this test catches ===")

;; Reproduce the DEFECT explicitly rather than trusting the description: this is
;; the expression both clippers used, and it produces the corruption.
(let [s (str (apply str (repeat 23999 "a")) "😀" " tail")
      old-cut (subs s 0 24000)]
  (check! "the OLD `(subs s 0 (count s)-budget)` split the emoji"
          (not (clean? old-cut))
          (str "old cut ends " (pr-str (subs old-cut (- (count old-cut) 12)))))
  (check! "…and the new clipper, on the same input, does not"
          (clean? (tools/clip s))))

(println)
(if (zero? @failures)
  (do (println "utf8-clip-test: all checks passed") (System/exit 0))
  (do (println (str "utf8-clip-test: " @failures " FAILED")) (System/exit 1)))
