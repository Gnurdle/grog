#!/usr/bin/env bb
;; Build the bundled text face grog's client ships.
;;
;;   bb scripts/build-text-font.clj            (or: clojure -M scripts/build-text-font.clj)
;;
;; WHY A SUBSET AT ALL. grog's transcript is plain UTF-8, but Chromium resolves
;; `monospace` through fontconfig and a machine with no Han font draws every
;; Chinese character as an empty box (measured 2026-11-29 — the session record was
;; perfect UTF-8; the DISPLAY had no glyphs). Shipping a face fixes it. The right
;; face, Noto Sans SC, is 17.7 MB — larger than the rest of the client together,
;; for an app that also runs where nobody types Chinese. So the face is SUBSET to
;; what a transcript actually contains, which measured 318 KB (1/56th).
;;
;; WHAT IS INCLUDED, AND WHY IT IS DERIVED RATHER THAN GUESSED:
;;
;;   * every CODEPOINT GROG HAS ACTUALLY SEEN. The list is frequency-sorted from
;;     294 real session/dialog/note files in this machine's grog-projects: 1 686
;;     distinct codepoints, and the top 1 000 Han cover 100% of every Han grog has
;;     ever printed. That is a fact about this corpus, not about Chinese in
;;     general — a user writing something new gets a box for a rare character, and
;;     the README says so and says how to fix it (GROG_FONT_FILE).
;;   * the STRUCTURAL RANGES a terminal UI needs regardless: box drawing (the
;;     single most common non-ASCII character in those transcripts — 67 079
;;     occurrences of `─` and friends), arrows, general punctuation, fullwidth
;;     forms, kana, hangul syllables, Cyrillic, Greek, Latin-1/Latin-Ext, blocks,
;;     geometric shapes, dingbats and the emoji planes.
;;
;; LICENSING. The source is Noto Sans SC, SIL Open Font License 1.1, with
;; Reserved Font Name 'Source'. The OFL requires a MODIFIED version to be
;; distributed under a DIFFERENT name — so the subset's name table is rewritten
;; (NOT 'Noto', NOT 'Source'), and the OFL text ships beside it. Building it
;; without that rename would be a licence violation, which is why the rename is
;; here in the script rather than left to whoever runs it.
;;
;; Requires `pyftsubset` (fonttools) and the source font. Neither is vendored:
;; this is a BUILD step, run when the corpus changes, not on every compile.

(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def source-font
  "The full face this subset is cut from. Not vendored (17.7 MB); fetch it once:
     curl -L -o /tmp/NotoSansSC.ttf \\
       'https://github.com/google/fonts/raw/main/ofl/notosanssc/NotoSansSC%5Bwght%5D.ttf'
  Override with GROG_FONT_SRC."
  (or (System/getenv "GROG_FONT_SRC") "/tmp/NotoSansSC.ttf"))

(def projects-home
  "Where the corpus lives. Frequencies are derived from it, so re-running this on
  a different machine yields a face for THAT machine's text."
  (or (System/getenv "GROG_PROJECTS_HOME")
      (str (System/getProperty "user.home") "/grog-projects")))

(def out-dir
  "Where the client loads it from."
  (or (System/getenv "GROG_FONT_OUT")
      "clients/web/resources/public/fonts"))

(def family-name
  "The name the subset is distributed under. Deliberately NOT 'Noto' and NOT
  'Source': the OFL's Reserved Font Name clause requires a modified version to be
  renamed, and this is a modified version."
  "grog text")

(def structural-ranges
  "The non-Han ranges a transcript needs whatever the corpus says: punctuation,
  symbols, box drawing, arrows, fullwidth, kana, hangul, Cyrillic, Greek, the emoji
  planes. Han is added separately, by measured frequency."
  (str/join ","
            ["U+0000-024F"   ; Basic Latin + Latin-1 Supplement + Latin Extended-A
             "U+0250-02FF"   ; Latin Extended-B + IPA
             "U+0300-036F"   ; combining marks
             "U+0370-03FF"   ; Greek
             "U+0400-04FF"   ; Cyrillic
             "U+1E00-1EFF"   ; Latin Extended Additional
             "U+2000-206F"   ; General Punctuation (… — ‘ ’ “ ”)
             "U+2070-209F"   ; super/subscripts
             "U+20A0-20CF"   ; currency
             "U+2100-214F"   ; letterlike (№ ™)
             "U+2150-218F"   ; number forms
             "U+2190-21FF"   ; Arrows  (→ ← ↑ ↓ ⇒)
             "U+2200-22FF"   ; math operators (− ≈ ≥ ≤ ≠ ±)
             "U+2300-23FF"   ; misc technical (⌘ ⌂)
             "U+2400-243F"   ; control pictures
             "U+2460-24FF"   ; enclosed alphanumerics (① ②)
             "U+2500-257F"   ; Box Drawing  (─ │ ┌ ┐ └ ┘ ├ ┤ ┬ ┴ ┼) — the most
                             ;   common non-ASCII character in grog's transcripts
             "U+2580-259F"   ; Block Elements (░ ▒ ▓ █)
             "U+25A0-25FF"   ; Geometric Shapes (● ○ ◆ ■ ▶ ◀)
             "U+2600-27BF"   ; Misc Symbols + Dingbats (★ ⚠ ✓ ✔ ✗ ✕ ⚙ ⚑ ⚡)
             "U+2B00-2BFF"   ; Misc Symbols and Arrows (⬜ ⬛ ⭐)
             "U+2E00-2E7F"   ; Supplemental Punctuation
             "U+3000-303F"   ; CJK punctuation (。 、 「 」)
             "U+3040-309F"   ; Hiragana
             "U+30A0-30FF"   ; Katakana
             ;; HANGUL IS DELIBERATELY ABSENT. Noto Sans SC (Simplified Chinese)
             ;; has no Hangul syllables at all — measured: U+D55C and U+AD6D are
             ;; not in its cmap — so listing the range would put nothing in the
             ;; subset while implying Korean was covered. A Korean user needs a
             ;; face that HAS it: Noto Sans KR, or GROG_FONT_FILE.
             "U+FE00-FE0F"   ; variation selectors (emoji presentation)
             "U+FE30-FE4F"   ; CJK compatibility forms
             "U+FF00-FFEF"   ; Halfwidth and Fullwidth Forms (（）？！：)
             "U+1F300-1F5FF" ; emoji
             "U+1F600-1F64F"
             "U+1F680-1F6FF"
             "U+1F900-1F9FF"]))

(defn- corpus-files []
  (->> [projects-home]
       (mapcat (fn [root]
                 (try (fs/glob root "**/*.{edn,md}" {:max-depth 6})
                      (catch Throwable _ []))))
       (filter (fn [f]
                 (let [s (str f)]
                   (or (str/includes? s "/state/sessions/")
                       (str/includes? s "/dialog/")
                       (str/includes? s "/notes/")))))
       (remove fs/directory?)))

(defn- frequencies
  "Every non-ASCII codepoint in the corpus, with how often it appeared."
  [files]
  (reduce (fn [acc f]
            (try
              (reduce (fn [acc ch]
                        (let [cp (int ch)]
                          (if (and (> cp 0x7F)
                                   (not (<= 0xD800 cp 0xDFFF)))
                            (update acc ch (fnil inc 0))
                            acc)))
                      acc
                      (slurp (str f)))
              (catch Throwable _ acc)))
          {}
          files))

(defn- han
  "Frequency-ordered Han characters from `freqs`."
  [freqs]
  (->> freqs
       (filter (fn [[ch _]] (<= 0x4E00 (int ch) 0x9FFF)))
       (sort-by val >)
       (map key)))

(defn- extra
  "Every OTHER non-ASCII character the corpus actually used, so a dingbat or a
  math sign a model printed is not a box. Frequency order, and Han excluded (it is
  added by range-plus-list below)."
  [freqs]
  (->> freqs
       (filter (fn [[ch _]] (not (<= 0x4E00 (int ch) 0x9FFF))))
       (sort-by val >)
       (map key)))

(defn- rename-to!
  "Rewrite the name table so the derived font is NOT called \"Noto Sans SC\".

  THE OFL REQUIRES THIS. The source carries `Reserved Font Name 'Source'`, and
  OFL 1.1 says a MODIFIED version must not be distributed under the reserved
  name — so the rename is part of BUILDING the font, not a nicety. It lives in
  `scripts/rename-font.py` (fonttools, which the subset already needs) because a
  Python heredoc inside a Clojure string is a quoting trap that has already
  mangled one build."
  [font-file]
  (let [{:keys [exit err]}
        (p/shell {:continue true :err :string :out :string}
                 "python3" (str (fs/path (fs/parent (fs/file *file*)) "rename-font.py"))
                 font-file family-name)]
    (when-not (zero? exit)
      (throw (ex-info "renaming the font failed" {:err err})))))

(defn -main [& _]
  (when-not (fs/exists? source-font)
    (println (str "missing source font: " source-font "\n\n  " (:doc (meta #'source-font))))
    (System/exit 1))
  (let [files (do (println (str "corpus: " projects-home)) (vec (corpus-files)))]
    (when (empty? files)
      (println "no corpus files found — refusing to build a face with no Han in it")
      (System/exit 1))
    (println (str "scanning " (count files) " corpus files..."))
    (let [freqs (frequencies files)
          han-chars (vec (han freqs))
          extra-chars (vec (extra freqs))
          glyph-file (fs/create-temp-file {:suffix ".txt"})
          _ (spit (str glyph-file) (apply str (concat han-chars extra-chars)))
          out (fs/path out-dir "grog-text.woff2")]
      (println (str "  " (count freqs) " distinct non-ASCII codepoints; "
                    (count han-chars) " Han, " (count extra-chars) " other"))
      (fs/create-dirs out-dir)
      (let [{:keys [exit err]}
            (p/shell {:continue true :err :string :out :string}
                     "pyftsubset" source-font
                     (str "--unicodes=" structural-ranges)
                     (str "--text-file=" (str glyph-file))
                     (str "--output-file=" (str out))
                     "--flavor=woff2"
                     "--layout-features="
                     "--no-hinting"
                     "--desubroutinize")]
        (when-not (zero? exit)
          (println (str "pyftsubset failed:\n" err))
          (System/exit 1)))
      (rename-to! (str out))
      (println (str "wrote " out " (" (quot (fs/size out) 1024) " KB) as \"" family-name "\""))
      (let [ofl (fs/path out-dir "OFL.txt")]
        (when-not (fs/exists? ofl)
          (println (str "WARNING: no " ofl " — the OFL must ship beside the font")))))))

(apply -main *command-line-args*)
