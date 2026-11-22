(ns grog.project-dialog
  "Append chat turns to the active project's `dialog/thread.edn` under its project
  home (`~/grog-projects/<proj>/dialog/thread.edn`). Each project owns its own
  dialog — no more edn-store `grog-memory/Projects/<proj>` indirection."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [grog.projects :as projects])
  (:import (java.io File)))

(defn- thread-file
  "The project's `dialog/thread.edn` File (creates the dialog dir)."
  ^File [^String project-name]
  (let [d (projects/dialog-dir project-name)]
    (io/file d "thread.edn")))

(defn- read-thread-file
  "Parse thread.edn (map with :turns), or {} / {:turns []} if missing/invalid."
  [^File f]
  (try
    (let [s (slurp f :encoding "UTF-8")
          m (when (seq (str/trim s)) (edn/read-string {:eof nil} s))]
      (cond
        (nil? m) {}
        (map? m) m
        :else {}))
    (catch Exception _ {})))

(defn read-thread-raw
  "Read `{:turns […]}` for `project-name`, or `nil` if the file is missing."
  [^String project-name]
  (when (and project-name (not (str/blank? (str project-name))))
    (let [^File f (thread-file (str/trim project-name))]
      (when (.exists f)
        (read-thread-file f)))))

(defn thread-as-system-appendix
  "Format prior dialog turns as markdown for an extra `system` message (jobs/chron reload context)."
  [^String project-name & {:keys [max-turns] :or {max-turns 40}}]
  (when-let [m (read-thread-raw project-name)]
    (let [turns (vec (or (:turns m) []))
          cap (max 1 (long max-turns))
          slice (if (> (count turns) cap) (vec (take-last cap turns)) turns)]
      (when (seq slice)
        (str "## Prior dialog in this project (last " (count slice) " turns)\n\n"
             (str/join "\n\n---\n\n"
                       (map (fn [x]
                              (str "**" (str/trim (str (:role x))) "**\n\n"
                                   (str/trim (str (:content x)))))
                            slice)))))))

(defn append-turn!
  "Append one message to a project's dialog log. No-op when no project resolves.

  `role` is `:user` or `:assistant` (or strings). `content` is coerced to string.

  `project` IS THE SESSION'S PROJECT, and passing it is what keeps one tab's
  conversation out of another project's file. This used to resolve the
  PROCESS-GLOBAL active project instead, so a session belonging to project B
  wrote its turns into project A's `dialog/thread.edn` whenever A happened to be
  the tab the user looked at last — a transcript in the wrong project, and (on a
  later `thread-as-system-appendix`) another project's conversation offered back
  as context. A per-session write must name its session's project. Callers with
  no session in hand (the CLI, jobs, chron) still get the active project as the
  default, which is the right answer for them."
  ([role content] (append-turn! role content nil))
  ([role content project]
   (when-let [pn (or (some-> project str str/trim not-empty)
                     (projects/resolve-active-project))]
     (let [^File f (thread-file pn)
          raw (read-thread-file f)
          turns (vec (if (sequential? (:turns raw)) (:turns raw) []))
          base (if (map? raw) raw {})
          r (cond
              (keyword? role) (name role)
              (string? role) role
              :else (str role))
          entry {:role r
                 :content (str content)
                 :at (System/currentTimeMillis)}]
      (spit f (with-out-str (pprint/pprint (assoc base :turns (conj turns entry))))
            :encoding "UTF-8")))))
