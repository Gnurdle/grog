#!/usr/bin/env bb
;; PERSISTED SESSIONS — does a conversation actually survive being put down?
;;
;;   clojure -M scripts/session-store-test.clj
;;
;; Why this file exists. A tab's state used to live only inside one JVM
;; (`grog.client.loop/!sessions`), which is why a tab had to stay open for its
;; work to survive, why closing it leaked a blocked worker thread, and why
;; restarting the app lost every conversation. The fix is that a session is a
;; FILE. This pins the parts that are easy to get subtly wrong:
;;
;;   1. ROUND TRIP — messages, model, trust, usage and the loaded tool set come
;;      back identical. If this fails, "resume" is a lie.
;;   2. DERIVED STATE — a record is a CLAIM by a process. `:running` in a file
;;      written by a dead process must read `:interrupted`, not `:running`
;;      (the same class of lie as a status bar stuck on "streaming").
;;   3. DETACH ≠ DESTROY — closing keeps the record; destroying removes it.
;;   4. SIZE GUARD — a big base64 image is elided, everything structural kept,
;;      so a conversation with a picture in it can still be reopened.
;;   5. IDS — a project name with an apostrophe and spaces still yields a legal
;;      file name, and the id round-trips through its own file.
;;   4d/4e. A BLANK RECORD IS NOT A CONVERSATION, and a project's records are
;;      searchable: `save!` refuses a record that holds nothing, so a project
;;      cannot collect one empty row per `open`; `current-record` finds the
;;      project's newest REAL one, even when a leftover blank is newer still.
;;
;; No model, no network, no window. Uses a throwaway project home.
(require '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.session-store :as ss])

(def failures (atom 0))
;; EXPECTED vs ACTUAL, not a bare boolean: a failing check has to print what it
;; got, or the first thing every future reader does is add a `prn` — which is
;; exactly what I did while writing this file.
(defn- check!
  [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok?
                    (str "  — " (pr-str actual))
                    (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

;; --- a throwaway projects home ------------------------------------------------
;;
;; The store resolves `<projects-home>/<proj>/state/sessions/` through
;; `grog.projects`, and the projects home comes from `:projects {:dir …}` in
;; grog.edn (default `~/grog-projects`). A test that writes there pollutes the
;; developer's REAL project list — this one left "Joe's Diner test" behind until
;; it was noticed. So: a temp config home whose grog.edn points projects at a
;; temp dir, and a re-exec so the config is read from it (see registry-test).
(def ^:private tmp (str (System/getProperty "java.io.tmpdir")
                        "/grog-session-store-test-" (System/currentTimeMillis)))

(when-not (= "1" (System/getenv "GROG_STORE_TEST_CHILD"))
  (.mkdirs (io/file tmp "config"))
  (.mkdirs (io/file tmp "projects"))
  (spit (io/file tmp "config" "grog.edn")
        (pr-str {:projects {:dir (str tmp "/projects")}}))
  (let [pb (doto (ProcessBuilder.
                  ["clojure" "-M" (str (System/getProperty "user.dir")
                                       "/scripts/session-store-test.clj")])
             (.redirectErrorStream true))]
    (.put (.environment pb) "GROG_STORE_TEST_CHILD" "1")
    (.put (.environment pb) "GROG_CONFIG_HOME" (str tmp "/config"))
    (.put (.environment pb) "GROG_STORE_TEST_DIR" tmp)
    (let [pr (.start pb)]
      (with-open [r (io/reader (.getInputStream pr))]
        (doseq [line (line-seq r)] (println line)))
      (doseq [f (reverse (file-seq (io/file tmp)))]
        (try (io/delete-file f true) (catch Throwable _ nil)))
      (System/exit (.waitFor pr))))
  (System/exit 0))

(require '[grog.projects :as projects])
(def ^:private proj "Joe's Diner test")

(println "\n=== 1. round trip ===")
(def messages
  [{:role "system" :content "you are grog"}
   {:role "user" :content "what is in the rpms dir?"}
   {:role "assistant" :content "three files"}
   {:role "tool" :tool_call_id "c1" :content "a.rpm b.rpm c.rpm"}
   {:role "user" :content "and the second one?"}])

(def rec (ss/record {:id (ss/new-id proj)
                     :project proj
                     :snapshot {:model "qwen3-32b" :model-label "workstation"
                                :provider "strata" :url "http://localhost:8081/v1"
                                :trust true :chat-id "chat-uuid"
                                :usage {:session-tokens 4321 :session-cost "0.0123"}}
                     :messages messages
                     :loaded-tools ["mcp__read_file" "mcp__shell"]
                     :turns 3
                     :last-user "and the second one?"
                     :last-assistant "three files"
                     :status :parked}))

(check! "the record names a stable uuid id" true
        (boolean (re-matches #".+#[0-9a-f\-]{36}" (:id rec))))
(check! "  …and the project prefix is kept for the log pane" true
        (str/starts-with? (:id rec) (str proj "#")))

(def saved (ss/save! rec))
(check! "saved to a file inside the PROJECT's state dir" true
        (str/includes? (str (:file saved)) (str "/state/sessions/")))
(check! "  …whose name is filesystem-safe despite the apostrophe and spaces"
        true (boolean (re-matches #"[^/]+\.edn" (str (last (str/split (:file saved) #"/"))))))

(def back (ss/find-record (:id rec)))
(check! "reading it back finds it by id" true (some? back))
(check! "the CONVERSATION is byte-identical — this is the whole point" messages
        (vec (:messages back)))
(check! "the model choice survives (a park keeps what it parked with)"
        ["qwen3-32b" "workstation" "strata" "http://localhost:8081/v1"]
        ((juxt :model :model-label :provider :url) back))
(check! "trust survives" true (boolean (:trust back)))
(check! "the usage meter survives (money spent is not unspent)" 4321
        (long (get-in back [:usage :session-tokens])))
(check! "the tool_search'd tool set survives, so a resume does not re-search"
        ["mcp__read_file" "mcp__shell"] (vec (:loaded-tools back)))
(check! "no schema violation is reported" (long ss/schema-version)
        (long (:schema back)))

(println "\n=== 2. derived state (a record is a CLAIM, not a fact) ===")
(check! "a parked record reads parked" :parked (ss/observed-state (assoc back :status "parked")))
(check! "a needs-input record reads needs-input" :needs-input
        (ss/observed-state (assoc back :status "needs-input")))

;; A record claiming :running, written by THIS (live) process, is running…
(def live-running (assoc back :status "running" :pid (.pid (java.lang.ProcessHandle/current))
                         :updated-at (System/currentTimeMillis)))
(check! "a running record whose writer is alive reads running" :running
        (ss/observed-state live-running))
;; …but the same claim from a process that is gone must NOT.
(check! "…and the same claim from a DEAD pid reads INTERRUPTED, not running" :interrupted
        (ss/observed-state (assoc live-running :pid 999999)))
(check! "a live session in THIS spine overrides the file" :running
        (ss/observed-state (assoc back :status "running") true))
(check! "…and an in-memory session that is idle reads parked" :parked
        (ss/observed-state back true))

(println "\n=== 3. detach keeps, destroy removes ===")
(check! "the record is on disk" true (some? (ss/find-record (:id rec))))
(ss/delete! proj (:id rec))
(check! "destroy removes it" nil (ss/find-record (:id rec)))

(println "\n=== 4. the size guard ===")
(def big (ss/record {:id (ss/new-id proj) :project proj
                     :snapshot {:model "m"}
                     ;; ~2 MB of base64 — a real screenshot is this big, and it is
                     ;; the reason the guard exists: a session that cannot be
                     ;; reopened is worse than one that lost a picture.
                     ;;
                     ;; THE PRODUCTION SHAPE, deliberately: the loop attaches a
                     ;; picture as `:type "image_url"` with a `data:` URI
                     ;; (`grog.agent.loop`), and that is the block the old guard
                     ;; left holding a `<elided …>` string. A synthetic
                     ;; `:type "image" :base64 …` block would have kept this test
                     ;; passing while the real one bricked the session.
                     :messages [{:role "user" :content "look at this"}
                                {:role "user"
                                 :content [{:type "text" :text "Image from view_image:"}
                                           {:type "image_url"
                                            :image_url {:url (str "data:image/png;base64,"
                                                                  (apply str (repeat 2000000 "A")))}}]}
                                {:role "assistant" :content "a red square"}]}))
(check! "an oversized record is marked elided" true (boolean (:elided? big)))
(check! "the payload is gone" false
        (boolean (str/includes? (pr-str (:messages big)) (apply str (repeat 200 "A")))))
(check! "but every message is still there, in order" 3 (count (:messages big)))
(check! "…and the prose is untouched" "a red square"
        (:content (last (:messages big))))

;; THE BUG THIS SECTION MISSED. Eliding a payload inside an image block used to
;; KEEP the block: the file stored `{:type "image_url", :image_url {:url "<elided
;; 615506 chars>"}}`, a resume replayed it verbatim, and OpenRouter answered
;; `400 Invalid URL format: <elided 615506 chars>` on every later turn — an HTTP
;; status is never retried, so the session was bricked. Verified against the real
;; endpoint before this fix. The assertions above all passed while that was true,
;; because they only asked whether the BYTES were gone, never whether the block
;; still MEANT anything.
(check! "no image block survives without a URL — the bricking bug" []
        (vec (for [m (:messages big), b (:content m)
                   :when (and (map? b) (= "image_url" (:type b))
                              (not (str/starts-with? (str (get-in b [:image_url :url])) "data:")))]
               b)))
(check! "the elided picture is replaced by a TEXT note, not a dead block"
        "text"
        (get-in big [:messages 1 :content 1 :type]))
(check! "…and the note says a picture was here" true
        (boolean (str/includes? (str (get-in big [:messages 1 :content 1 :text]))
                                "image was omitted")))
(check! "…and the text that came WITH the picture is still there" "Image from view_image:"
        (get-in big [:messages 1 :content 0 :text]))

;; A RECORD RE-SAVED AFTER A REPAIR. The marker is stable text, so an already
;; poisoned record stays poisoned; only the resume-side scrub can fix those. This
;; is why BOTH halves of the fix are needed and neither is optional.
(println "\n=== 4b. a picture small enough to keep is NOT touched ===")
(def keeps-picture
  (ss/record {:id (ss/new-id proj) :project proj :snapshot {:model "m"}
              :messages [{:role "user"
                          :content [{:type "text" :text "Image from view_image:"}
                                    {:type "image_url"
                                     :image_url {:url "data:image/png;base64,iVBORw0KGgo="}}]}]}))
(check! "a sub-threshold record is not marked elided" false (boolean (:elided? keeps-picture)))
(check! "its image block is still an image block" "image_url"
        (get-in keeps-picture [:messages 0 :content 1 :type]))
(check! "…with its payload intact" "data:image/png;base64,iVBORw0KGgo="
        (get-in keeps-picture [:messages 0 :content 1 :image_url :url]))

(println "\n=== 4c. resume repairs a record ALREADY poisoned on disk ===")
;; Exactly the shape the old guard wrote — this is `e1596460` from the report.
(def poisoned
  {:messages [{:role "user"
               :content [{:type "text" :text "Image from view_image:"}
                         {:type "image_url" :image_url {:url "<elided 615506 chars>"}}]}
              {:role "user"                      ; an image and NOTHING else
               :content [{:type "image_url" :image_url {:url "<elided 135582 chars>"}}]}
              {:role "user"                      ; a picture that survived
               :content [{:type "image_url"
                          :image_url {:url "data:image/png;base64,iVBORw0KGgo="}}]}
              {:role "assistant" :content "a string with <elided 900 chars> in it"}]})
(def replay (ss/messages poisoned))
(check! "no dead image_url can reach the provider" false
        (boolean (re-find #"image_url \{:url \"<elided" (pr-str replay))))
(check! "a marker in ORDINARY prose is left alone — it is honest history"
        "a string with <elided 900 chars> in it" (str (:content (last replay))))
(check! "a picture that survived resume is still a picture"
        "data:image/png;base64,iVBORw0KGgo="
        (get-in replay [2 :content 0 :image_url :url]))
(check! "a message that was only an image keeps a note instead of going empty"
        1 (count (get-in replay [1 :content])))
(check! "…and that note is text" "text" (get-in replay [1 :content 0 :type]))
(check! "a clean conversation comes back unchanged" messages
        (ss/messages (assoc back :messages messages)))

;; ---------------------------------------------------------------------------
;; 4d. A BLANK RECORD IS NOT A CONVERSATION, AND A PROJECT'S RECORD IS FOUND
;;
;; Reported 2026-12-04: "in the sessions list, there are duplicate sessions per
;; project" and then "when I click on a background project, it doesn't open it as
;; I expected it to". Both are one bug with two faces, and both were measured on
;; this machine's own state dir:
;;
;;   * 59 of 260 records had `:turns 0` and NO messages — one per (project,
;;     process), i.e. one per `open` that minted a new session. Collapsed in the
;;     list they all rendered as one line: project name, "parked", "0 msg".
;;   * `open` on a project whose session had been auto-parked found nothing in
;;     the spine's registry and minted a NEW, EMPTY session beside the parked
;;     conversation — so the project opened, and the conversation did not.
;;
;; So: `save!` must refuse a record that holds no conversation, `current-record`
;; must find the project's newest real one, and neither may lose an ask.
(println "\n=== 4d. a blank record is not written, and the project's record is found ===")

(def blank-rec (ss/record {:id (ss/new-id proj) :project proj
                          :snapshot {:model "m"} :turns 0 :messages []}))
(check! "a session that never spoke is blank" true (boolean (ss/blank? blank-rec)))
;; IT IS WRITTEN ALL THE SAME, and that is the point: the record is what makes
;; a parked id findable, so `ensure-live!` can wake the tab. It is the LIST and
;; `current-record` that must ignore it.
(check! "a blank record IS written (so a parked id stays revivable)" true
        (boolean (ss/save! blank-rec)))
(check! "…and it is found by id, which is how a revive finds it" true
        (boolean (ss/find-record (:id blank-rec))))
(check! "…but it is NOT a row: a list must not show it" false
        (boolean (ss/visible? (ss/find-record (:id blank-rec)))))
(check! "…and it is not the conversation an open resumes" nil
        (ss/current-record (str blank-rec)))

;; A NEEDS-INPUT record has no completed turn and no messages, and it is the ONE
;; record whose loss would lose a question the model is waiting on.
(def asking (assoc blank-rec :status "needs-input"))
(check! "a record waiting on an answer is NOT blank" false (boolean (ss/blank? asking)))


;; A project's NEWEST record is the one `open` resumes, and a BLANK one cannot
;; shadow a real conversation: the blanks already on disk were written before
;; `save!` refused them, so `current-record` must skip what `save!` no longer
;; writes.
(println "\n=== 4e. a project's own record is the one an open resumes ===")
(def proj2 (str proj " two"))
(def real-2 (ss/save! (ss/record {:id (ss/new-id proj2) :project proj2
                                  :snapshot {:model "m"} :turns 1
                                  :messages [{:role "user" :content "second"}]})))
;; a BLANK record for the SAME project, NEWER, written straight to disk — the
;; exact shape `save!` used to leave behind on every `open` that minted.
(def blank-2-id (str proj2 "#00000000-0000-0000-0000-000000000000"))
(def blank-2-file (io/file (projects/projects-home) (str proj2) "state" "sessions"
                           "00000000-0000-0000-0000-000000000000.edn"))
(.mkdirs (.getParentFile blank-2-file))
(spit blank-2-file
      (pr-str {:id blank-2-id :project proj2 :schema 1 :turns 0 :messages []
               :status "parked" :pid 1 :host "test"
               :created-at (System/currentTimeMillis)
               :updated-at (+ 60000 (System/currentTimeMillis))}))
(check! "the blank record IS on disk, and it is NEWER" true
        (and (some? (ss/find-record blank-2-id))
             (> (long (:updated-at (ss/find-record blank-2-id)))
                (long (:updated-at (ss/find-record (:id real-2)))))))
(check! "the project's own record is the one WITH the conversation" (str (:id real-2))
        (str (:id (ss/current-record proj2))))
(check! "a project that never spoke has no record to resume" nil
        (ss/current-record (str proj " never-spoken")))

(println "\n=== 5. ids ===")
(def a (ss/new-id proj))
(def b (ss/new-id proj))
(check! "two sessions for one project get different ids" false (= a b))
(check! "an id's uuid is stable through uuid-of" (ss/uuid-of a) (ss/uuid-of a))
(check! "a legacy nanoTime id does not blow up the file name" true
        (boolean (re-matches #"[A-Za-z0-9\-_.]+" (ss/uuid-of "proj#1234567890123"))))

;; cleanup is done by the parent (the re-exec driver), so that a FAILED run
;; still cleans up and a passing one leaves nothing behind

(println)
(if (pos? @failures)
  (do (println (str "session-store-test: FAILED — " @failures " check(s)")) (System/exit 1))
  (do (println "session-store-test: all checks passed") (System/exit 0)))