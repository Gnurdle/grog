(ns grog.context-debug
  "Opt-in dumps of the exact JSON context sent to an LLM.

  Set `GROG_CONTEXT_DEBUG=1` (also accepts `true`, `yes`, or `on`,
  case-insensitively) to write each request under the project's
  `context-debug/` directory. Files are named `context-0001.json`,
  `context-0002.json`, and so on. After every write, the oldest files are
  removed so at most 100 remain.

  The dump is the request body itself, including messages and tool schemas;
  it does not include HTTP headers or API keys. Enable it only when you are
  comfortable with the conversation being written to disk."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io File)))

(def max-dumps
  "Maximum number of context request dumps retained in one project."
  100)

(def ^:private dump-name-pattern #"^context-(\d{4,})\.json$")
(def ^:private dump-lock (Object.))

(defn enabled?
  "Whether context debugging is enabled. With an argument, test that value
  directly; without one, read `GROG_CONTEXT_DEBUG`."
  ([value]
   (contains? #{"1" "true" "yes" "on"}
              (some-> value str str/trim str/lower-case)))
  ([] (enabled? (System/getenv "GROG_CONTEXT_DEBUG"))))

(defn- dump-files
  "The numbered dump files in `dir`, including their sequence numbers."
  [^File dir]
  (->> (or (.listFiles dir) (make-array File 0))
       (keep (fn [^File f]
               (when-let [[_ n] (re-matches dump-name-pattern (.getName f))]
                 {:file f :n (Long/parseLong n)})))
       vec))

(defn dump-json!
  "Write the exact JSON request `json-body` under `project-dir` and prune old
  dumps. Returns the new `java.io.File`. Numbering and pruning are serialized
  within this JVM so concurrent sessions cannot choose the same suffix."
  [project-dir json-body]
  (locking dump-lock
    (let [dir (io/file (str (or project-dir ".")) "context-debug")]
      (.mkdirs dir)
      (let [files (dump-files dir)
            next-n (if (seq files)
                     (inc (apply max (map :n files)))
                     1)
            target (io/file dir (str "context-" (format "%04d" next-n) ".json"))]
        (spit target json-body :encoding "UTF-8")
        (let [files (dump-files dir)
              excess (- (count files) max-dumps)]
          (when (pos? excess)
            (doseq [{:keys [file]} (take excess (sort-by :n files))]
              (.delete file))))
        target))))

(defn maybe-dump!
  "Dump `json-body` only when `GROG_CONTEXT_DEBUG` is enabled. A filesystem
  failure is reported to stderr but never prevents the model request."
  [project-dir json-body]
  (when (enabled?)
    (try
      (dump-json! project-dir json-body)
      (catch Throwable e
        (binding [*out* *err*]
          (println "grog: context debug dump failed:" (.getMessage e)))
        nil))))
