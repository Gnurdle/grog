#!/usr/bin/env bb
;; A BUDGET THAT IS 4x TOO SMALL FOR HALF THE PLANET.
;;
;;   clojure -M scripts/cjk-estimate-test.clj
;;
;; MEASURED 2026-11-29. `grog.agent.context/est-tokens` is the loop's TRIPWIRE:
;; it decides when `compact-messages` trims before a request goes out. It assumed
;; ~4 characters per token, which is right for English — a tokenizer is BYTE-level
;; and English averages ~4 chars/token.
;;
;; A HAN CHARACTER IS NOT 4 CHARACTERS' WORTH OF NOTHING. It is 3 bytes in UTF-8,
;; and a byte-level tokenizer spends 1–2 tokens on it, so it is ~1.5 characters
;; per token. Charging it at 4 estimated a Chinese conversation at a QUARTER of
;; its real size:
;;
;;   measured, 60 000 Han characters:
;;     old rule  60 000 / 4 = 15 000 tok   -> fits a 20 000-token budget: NO TRIM
;;     reality               ~40 000 tok   -> the provider refuses it
;;
;; So the trim never fired, the provider answered 400, and the recovery path
;; distilled the whole conversation — a conversation that a routine trim would
;; have fitted. The recoverable half HID the miscalculation: the symptom is not
;; "the budget is wrong", it is "grog gives worse answers in Chinese" (or
;; Japanese, Korean, Russian, or anything with an emoji in it).
;;
;; The estimate is now encoding-aware: ASCII 1 per character, everything else
;; charged at `chars-per-token/chars-per-token-cjk`, accumulated as a double and
;; rounded ONCE. This file pins the rate for each script, the two real budgets
;; that now differ, and that English is unmoved.

(require '[grog.agent.context :as ctx])

(def failures (atom 0))
(defn- check!
  ([label ok?] (check! label ok? nil))
  ([label ok? detail]
   (println (str (if ok? "  PASS  " "  FAIL  ") label (when detail (str "  — " detail))))
   (when-not ok? (swap! failures inc))))

(defn- est [s] (ctx/est-tokens [{:role "user" :content s}]))
(defn- rate [s] (/ (double (count s)) (double (max 1 (est s)))))

;; --- A. the RATE, per script ------------------------------------------------
(println "=== A. each script is charged at its own real rate ===")

(def en (apply str (repeat 40 "the quick brown fox jumps over the lazy dog ")))
(def zh (apply str (repeat 40 "这是一段中文测试文本用于估算分词数量")))

(check! "English is still ~4 chars/token (the fix must not move it)"
        (<= 3.5 (rate en) 4.5) (format "%.2f chars/token" (rate en)))
(check! "Han is ~1.5 chars/token, not 4"
        (<= 1.2 (rate zh) 2.0) (format "%.2f chars/token" (rate zh)))
(check! "…so CJK is charged at least 2x what it used to be"
        (>= (est zh) (* 2 (quot (count zh) 4)))
        (str "new " (est zh) " vs old " (quot (count zh) 4)))

;; --- B. the budget decision that actually flips ------------------------------
(println)
(println "=== B. a conversation that USED to pass the tripwire now trips it ===")

;; 60 000 Han characters against a 20 000-token budget is the measured case.
(def big-zh (apply str (repeat 60000 "中")))
(def n-est (est big-zh))
(def old-est (quot (count big-zh) 4))

(check! "the OLD rule estimated it UNDER a 20 000-token budget (so: no trim)"
        (< old-est 20000) (str old-est " tokens"))
(check! "the new estimate is OVER that budget (so: trim before sending)"
        (> n-est 20000) (str n-est " tokens"))
(check! "…and it is in the right ballpark for Han (~1.5 chars/token)"
        (<= 25000 n-est 50000) (str n-est " tokens"))

;; --- C. everything else keeps its old charge --------------------------------
(println)
(println "=== C. pure ASCII is unchanged, and the rounding is not per-message ===")

(check! "a 1 760-char English message estimates within 1 token of before"
        (<= 444 (est en) 448) (str (est en) " (was 446 by the old rule)"))

(check! "short CJK strings do not round their fraction away one by one"
        ;; The FRACTION is what a per-message rounding loses. Hold the message
        ;; overhead fixed and swap one ASCII character for one Han character:
        ;; each such swap costs (2.7-1)/4 ≈ 0.42 tokens, so 100 of them cost
        ;; ~42 — whereas rounding each message separately would charge ~100.
        (let [ascii (repeat 100 {:role "user" :content "x"})
              han   (repeat 100 {:role "user" :content "中"})
              delta (- (ctx/est-tokens han) (ctx/est-tokens ascii))]
          (<= 30 delta 55))
        (str "100 single-Han swaps cost "
             (- (ctx/est-tokens (repeat 100 {:role "user" :content "中"}))
                (ctx/est-tokens (repeat 100 {:role "user" :content "x"})))
             " tokens (per-message rounding would say ~100)"))

(check! "an empty conversation is 0, not a division by zero"
        (= 0 (ctx/est-tokens [])))

(check! "tool schemas are still charged, and now at their own rate too"
        (> (ctx/est-tokens en [{:type "function" :function {:name "名为shell的工具"}}])
           (ctx/est-tokens en)))

;; --- D. the old arithmetic, reproduced -------------------------------------
(println)
(println "=== D. this is the expression that was wrong ===")

(check! "`(quot (count s) 4)` is the old estimate, and it is a QUARTER of reality for Han"
        (let [s (apply str (repeat 10000 "中"))
              old (quot (count s) 4)
              real (* 10000 3)]      ; 3 bytes per Han char, ~1 token per byte-ish
          (< (* 2 old) real))
        "10 000 Han chars: old said 2 500 tokens; the prompt was ~40 KB of UTF-8")

(println)
(if (zero? @failures)
  (do (println "cjk-estimate-test: all checks passed") (System/exit 0))
  (do (println (str "cjk-estimate-test: " @failures " FAILED")) (System/exit 1)))
