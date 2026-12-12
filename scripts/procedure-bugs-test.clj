;; Regression tests for the two `procedure` defects in
;; ~/Downloads/grog-procedure-bugs-2026-12-12.md.
;;
;;   clojure -M scripts/procedure-bugs-test.clj
;;
;; Bug 2 - supplied inputs never reached a procedure: JSON keys became keywords,
;;         (str :repo) is ":repo", and merge-inputs compares against plain strings,
;;         so nothing matched and every procedure with an input was rejected.
;; Bug 1 - procedure-dir was captured once at session creation from a global atom,
;;         so it kept the directory of whichever project was active THEN.
;;
;; The procedure sources below are built with `str` rather than nested escaped
;; literals: escaping quotes inside a docstring-style literal is what made an
;; earlier version of this file fail to read.
(require '[grog.procedures :as p]
         '[grog.config :as cfg]
         '[clojure.java.io :as io])

(defn- proc-src [nm word]
  (str "(command " nm " :about \"in project " nm "\" "
       "(step s :why \"w\" (sh \"echo " word "\")))" "\n"))

(println "== BUG 2: keyword keys must be accepted ==")

(def proc
  {:id "gate"
   :inputs [{:id "repo" :attrs {:required true}}]
   :steps [{:id "s" :why "w" :sh "echo ${repo}"}]})

;; exactly the transformation the tool used to apply
(def old-keys (into {} (map (fn [[k v]] [(str k) (str v)]) {:repo "/data/x"})))
(println "  old coercion keys:" (pr-str (keys old-keys)))
(assert (= [":repo"] (vec (keys old-keys))) "sanity: str keeps the colon")

(let [r (try (p/merge-inputs proc old-keys) :accepted
             (catch Exception e [:threw (ex-message e)]))]
  (println "  old coercion ->" (pr-str (first r)))
  (assert (and (vector? r) (re-find #"unknown input" (second r)))
          "the old shape must still be rejected: that IS the bug"))

;; the fixed coercion
(def new-keys (into {} (map (fn [[k v]] [(name k) (str v)]) {:repo "/data/x"})))
(println "  fixed coercion keys:" (pr-str (keys new-keys)))
(let [r (try (p/merge-inputs proc new-keys) :accepted
             (catch Exception e [:threw (ex-message e)]))]
  (println "  fixed coercion ->" (pr-str r))
  (assert (= :accepted r) "keyword-keyed inputs must now be accepted"))

;; merge-inputs alone tolerates keyword keys, for ANY caller
(let [r (try (p/merge-inputs proc {:repo "/data/y"}) :accepted
             (catch Exception e [:threw (ex-message e)]))]
  (println "  raw keyword key ->" (pr-str r))
  (assert (= :accepted r) "merge-inputs normalises both sides"))

;; the safety must not regress
(let [r (try (p/merge-inputs proc {:typo "x"}) :accepted
             (catch Exception e [:threw (ex-message e)]))]
  (println "  unknown name ->" (pr-str (first r)))
  (assert (and (vector? r) (re-find #"unknown input" (second r)))
          "a typo must still be an error"))

(let [r (try (p/merge-inputs proc {}) :accepted
             (catch Exception e [:threw (ex-message e)]))]
  (println "  missing required ->" (pr-str (first r)))
  (assert (and (vector? r) (re-find #"missing required" (second r)))
          "required-with-no-value must not substitute a blank"))

(println)
(println "== BUG 1: the dir must follow the CURRENT project ==")

(let [base (io/file "/tmp/projtest-fix")
      a (doto (io/file base "a" "procedures") .mkdirs)
      b (doto (io/file base "b" "procedures") .mkdirs)]
  (spit (io/file a "pa.edn") (proc-src "pa" "A"))
  (spit (io/file b "pb.edn") (proc-src "pb" "B"))

  (cfg/set-active-project! "a")
  ;; the OLD behaviour: a File computed once
  (let [captured (p/procedures-dir (str (io/file base "a")))]
    (println "  captured dir:" (.getPath captured))
    (cfg/set-active-project! "b")
    (println "  after switching to b, captured is still:" (.getPath captured))
    (assert (.contains ^String (.getPath captured) "/a/") "captured File still points at a")
    (assert (= ["pa"] (mapv :id (p/list-procedures captured)))
            "a captured File cannot see the new project"))

  ;; the NEW behaviour: resolve per call
  (let [resolve (fn [] (when-let [n (cfg/active-project-name)]
                         (p/procedures-dir (str (io/file base (str n))))))]
    (println "  resolver now sees:" (.getPath (resolve)))
    (println "  ids visible:" (pr-str (mapv :id (p/list-procedures (resolve)))))
    (assert (.contains ^String (.getPath (resolve)) "/b/") "per-call resolution follows the switch")
    (assert (= ["pb"] (mapv :id (p/list-procedures (resolve))))
            "must see the CURRENT project's procedure")
    (cfg/set-active-project! "a")
    (println "  back to a, ids:" (pr-str (mapv :id (p/list-procedures (resolve)))))
    (assert (= ["pa"] (mapv :id (p/list-procedures (resolve))))
            "and back again")))

(println)
(println "ALL PASS")