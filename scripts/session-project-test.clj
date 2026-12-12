;; Does a session's project survive ANOTHER session setting the global?
;;
;;   clojure -M scripts/session-project-test.clj
;;
;; The root cause behind two shipped bugs: `!active-project` is ONE atom for the
;; whole process, so on a spine serving several projects at once, "the active
;; project" means whichever client set it LAST. `procedure` read another project's
;; procedures/ and a `chron` task ran against the wrong project, both from this.
;;
;; `config/*session-project*` is the per-session binding; `active-project-name`
;; prefers it and falls back to the atom.
(require '[grog.config :as cfg])

(println "== no session binding: falls back to the atom (old behaviour) ==")
(cfg/set-active-project! "global-proj")
(println "  active-project-name ->" (pr-str (cfg/active-project-name))
     " (session-project=" (pr-str cfg/*session-project*) ")")
(assert (= "global-proj" (cfg/active-project-name)) "fallback must still work")

(println "== two sessions, global set to something else in between ==")
;; Simulate two sessions interleaved, exactly as two clients on one spine would.
(let [results (atom {})]
  (binding [cfg/*session-project* "Obsidian"]
    ;; another client sets the global while THIS session is mid-turn
    (cfg/set-active-project! "christmas tree")
    (swap! results assoc :obsidian (cfg/active-project-name)))
  (binding [cfg/*session-project* "Home Assistant"]
    (cfg/set-active-project! "christmas tree")
    (swap! results assoc :ha (cfg/active-project-name)))
  (println "  Obsidian saw:" (pr-str (:obsidian @results)))
  (println "  Home Assistant saw:" (pr-str (:ha @results)))
  (assert (= "Obsidian" (:obsidian @results))
          "a session must NOT inherit another session's global")
  (assert (= "Home Assistant" (:ha @results))
          "and likewise for the second"))

(println "== with NO session binding, the global IS used (no regression) ==")
(cfg/set-active-project! "christmas tree")
(println "  ->" (pr-str (cfg/active-project-name)))
(assert (= "christmas tree" (cfg/active-project-name))
       "a caller with no session still sees the atom")

(println "== blank session binding falls back rather than binding nothing ==")
(binding [cfg/*session-project* "  "]
  (println "  blank ->" (pr-str (cfg/active-project-name)))
  (assert (= "christmas tree" (cfg/active-project-name))
          "blank is not a project"))

(println "== set-active-project! still cleans and returns ==")
(println "  '  x  ' ->" (pr-str (cfg/set-active-project! "  x  ")))
(assert (= "x" (cfg/set-active-project! "  x  ")) "trims")
(println "  nil ->" (pr-str (cfg/set-active-project! nil)))
(assert (nil? (cfg/set-active-project! nil)) "nil leaves project mode")
(println "  blank ->" (pr-str (cfg/set-active-project! "   ")))
(assert (nil? (cfg/set-active-project! "   ")) "blank is nil")

(println "== the binding does NOT leak past its scope ==")
(cfg/set-active-project! "leak-check")
(binding [cfg/*session-project* "inside"]
  (assert (= "inside" (cfg/active-project-name))))
(println "  after scope ->" (pr-str (cfg/active-project-name)))
(assert (= "leak-check" (cfg/active-project-name)) "must not leak")

(println)
(println "ALL PASS")