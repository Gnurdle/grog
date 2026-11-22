#!/usr/bin/env bb
;; THE SKILL LOADER — can the AGENT LOOP actually read a skill?
;;
;;   clojure -M scripts/skill-loader-test.clj
;;
;; Why this file exists. `client/loop.clj` has resolved
;; `grog.skills/render-skill-for-prompt` since 0ee93df (2026-10-19), and that var
;; was NEVER DEFINED. `requiring-resolve` threw, the loop's `catch` swallowed it,
;; and every call fell through to a fallback that (a) told the agent no loader
;; existed and (b) printed an empty listing, because `(map :id recs)` walked the
;; RESULT MAP `{:by-id … :errors …}` instead of its `:by-id` VALUES. So on the
;; agent loop — the v0.4 engine, the one that replaced ECA — a skill could not be
;; read, could not be listed correctly, and (no `save_skill` there) could not be
;; written by the purpose-built tool.
;;
;; It shipped TWICE (v0.4, v0.4.9) because nothing tested it: `evals/` had four
;; cases and none was a skill. A tool that fails correctly and silently is worse
;; than one that fails loudly, because nobody notices.
;;
;; What this pins:
;;   1. THE VAR RESOLVES — the exact call the loop makes.
;;   2. A LISTING — real ids, comma-joined. This is the regression for `", , "`.
;;   3. A BODY — a real SKILL.md comes back, non-empty, with its heading.
;;   4. DIAGNOSTICS, NOT SILENCE — unknown id / empty roots produce TEXT that says
;;      what happened. Never nil, never blank: the loop hands the result straight
;;      to the model, so nil reads as "no answer" and "" reads as success.
;;   5. DISCRIMINATION — the checks are re-run against the BROKEN behaviour to
;;      prove they can fail (per `evals/README.md`: a check that cannot fail is
;;      decoration).
;;
;; No model, no network. A throwaway config home, so this does not depend on the
;; developer's own :skills :roots.
(require '[clojure.java.io :as io]
         '[clojure.string :as str])

(def failures (atom 0))

(defn- check!
  [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

;; --- a throwaway config home with two skills -------------------------------
;; Re-exec so grog.config reads the temp home (same pattern as
;; scripts/session-store-test.clj and scripts/registry-test.clj).
(def ^:private tmp (str (System/getProperty "java.io.tmpdir")
                        "/grog-skill-loader-test-" (System/currentTimeMillis)))

(when-not (= "1" (System/getenv "GROG_SKILL_TEST_CHILD"))
  (let [root (io/file tmp "skills")]
    (.mkdirs (io/file root "alpha"))
    (.mkdirs (io/file root "beta"))
    (.mkdirs (io/file tmp "config"))
    (spit (io/file root "alpha" "skill.edn")
          (pr-str {:id "alpha" :description "the first test skill"}))
    (spit (io/file root "alpha" "SKILL.md")
          "# alpha\n\nalpha body marker ALPHA-BODY-MARKER\n")
    (spit (io/file root "beta" "skill.edn")
          (pr-str {:id "beta" :description "the second test skill"}))
    (spit (io/file root "beta" "SKILL.md")
          "# beta\n\nbeta body marker BETA-BODY-MARKER\n")
    (spit (io/file tmp "config" "grog.edn")
          (pr-str {:skills {:roots [(str root)]}})))
  (let [pb (doto (ProcessBuilder.
                  ["clojure" "-M" (str (System/getProperty "user.dir")
                                       "/scripts/skill-loader-test.clj")])
             (.redirectErrorStream true))]
    (.put (.environment pb) "GROG_SKILL_TEST_CHILD" "1")
    (.put (.environment pb) "GROG_CONFIG_HOME" (str tmp "/config"))
    (let [p (.start pb)
          out (slurp (.getInputStream p))
          rc (.waitFor p)]
      (print out)
      ;; System/exit does NOT flush Clojure's buffered *out*, so without this the
      ;; whole child report is silently discarded and the parent exits 0 looking
      ;; exactly like a pass. (Cost me a confusing green build.)
      (flush)
      (when-not (zero? rc)
        (println (str "skill-loader-test: FAILED — " rc " (child)"))
        (flush)
        (System/exit rc)))
    ;; cleanup from the parent, so even a failed run leaves nothing behind
    (doseq [f (reverse (file-seq (io/file tmp)))] (.delete f))
    (System/exit 0)))

;; ---- child: the real checks ---------------------------------------------
(require '[grog.skills :as skills])

(println "=== 1. the var the loop resolves ===")
;; This is EXACTLY what client/loop.clj:547 does. If this is nil, every skill
;; call on the agent loop answers "no skill loader available", which is what
;; happened for nine days.
(def loader
  (try (requiring-resolve 'grog.skills/render-skill-for-prompt)
       (catch Throwable _ nil)))
(check! "requiring-resolve finds the loader" true (some? loader))
(check! "it is the function grog.skills defines" true
        (identical? (var-get (resolve 'grog.skills/render-skill-for-prompt))
                    grog.skills/render-skill-for-prompt))

(println "\n=== 2. listing (the \", , \" regression) ===")
(def listing (skills/render-skill-for-prompt nil))
(check! "a listing is text" true (string? listing))
(check! "…not blank" true (not (str/blank? listing)))
(check! "…names the real ids, in order" true
        (str/includes? listing "alpha, beta"))
(check! "…and does NOT reproduce the empty-name bug" false
        (str/includes? listing ", , "))
;; the loop calls the loader with a possibly-nil id; blank must behave the same
(check! "blank id lists, like nil" listing
        (skills/render-skill-for-prompt ""))
(check! "an empty-string listing is not read as success" false
        (str/blank? (skills/render-skill-for-prompt "")))

(println "\n=== 3. a body ===")
(def alpha (skills/render-skill-for-prompt "alpha"))
(check! "a known id returns its SKILL.md" true
        (str/includes? alpha "ALPHA-BODY-MARKER"))
(check! "…starting at the heading" true (str/starts-with? alpha "# alpha"))
(check! "another id returns the OTHER skill" true
        (str/includes? (skills/render-skill-for-prompt "beta") "BETA-BODY-MARKER"))
(check! "the two bodies are not identical" false
        (= alpha (skills/render-skill-for-prompt "beta")))
;; a skill id arrives from the model as text; a keyword must not blow up
(check! "a keyword id behaves like its name" alpha
        (skills/render-skill-for-prompt :alpha))

(println "\n=== 4. diagnostics, not silence ===")
(def unknown (skills/render-skill-for-prompt "does-not-exist"))
(check! "an unknown id still returns text" true (string? unknown))
(check! "…that is not blank" true (not (str/blank? unknown)))
(check! "…saying it was not found" true (str/includes? (str/lower-case unknown) "no such skill"))
(check! "…and listing what IS available" true (str/includes? unknown "alpha"))
;; the rule the loop depends on: a loader answer is always actionable text
(doseq [[label v] [["nil id" (skills/render-skill-for-prompt nil)]
                   ["known id" alpha]
                   ["unknown id" unknown]]]
  (check! (str "never nil or blank: " label) true (and (string? v) (not (str/blank? v)))))

(println "\n=== 5. DISCRIMINATION — would these checks catch the bug? ===")
;; Re-run the two load-bearing assertions against the ORIGINAL broken behaviour.
;; If these "pass", the test above is decoration and this file is worthless.
(def broken-listing
  ;; the ORIGINAL code path, verbatim: `(map :id recs)` over the RESULT MAP.
  ;; `(map :id {...})` over a map yields its VALUES (which have no :id), so every
  ;; name stringifies to "" — hence "available skills: , , ".
  (fn [recs] (str "available skills: " (str/join ", " (map :id recs)))))
(def broken-body (fn [_] nil))
;; the defect that matters is not the comma count, it is that REAL IDS VANISH:
;; `(map :id recs)` over the result map yields the map's values, and `:id` is nil
;; on those, so every name becomes "" and the model is told the empty string.
;; (Measured live, with 3 discovered skills: "available skills: , , ".)
(check! "the OLD code path loses every real id" false
        (str/includes? (broken-listing {:by-id {"alpha" {:id "alpha"} "beta" {:id "beta"}}})
                       "alpha"))
(check! "…and the new one keeps them" true
        (str/includes? (skills/render-skill-for-prompt nil) "alpha"))
(check! "the OLD loader returning nil is caught by the never-blank check" false
        (not (str/blank? (broken-body "alpha"))))

(println)
(if (pos? @failures)
  (do (println (str "skill-loader-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "skill-loader-test: all checks passed") (System/exit 0)))
