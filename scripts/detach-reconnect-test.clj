#!/usr/bin/env bb
;; DETACH FROM A RUNNING TURN, RECONNECT LATER — end to end, against a real spine.
;;
;;   clojure -M scripts/detach-reconnect-test.clj
;;
;; The question this answers, in the words it was asked: *"have we gotten yet to
;; the point that we can detach from a running thing and reconnect later?"*
;;
;; WHAT WAS ALREADY PINNED, and what was not. `background-tab-test.clj` proves a
;; detach PERSISTS the record, and that a queued prompt is never parked out from
;; under itself. `cold-restore-test.clj` proves a record can be resumed. Neither
;; proves the thing the question is actually about:
;;
;;   1. a turn started by client A KEEPS RUNNING after A has gone, and
;;   2. client B — a LATER connection — receives what that turn produced, even
;;      though B was not attached when it was generated, and
;;   3. the turn's final state is in the record B resumes from.
;;
;; That gap is not pedantry. Every part of "come back later" can be individually
;; true and the whole thing still be false: a turn that dies at the detach, a
;; session dropped from the registry, a record written before the answer, a
;; listener with no replay.
;;
;; HOW THIS IS MEASURED, and why it needs a real spine and a real socket:
;;
;;   * a FAKE model endpoint (`fixture-server`) streams an answer slowly, so
;;     there is a real window in which the turn is mid-flight.
;;   * client A opens a session, prompts it, and then CLOSES ITS SOCKET — the
;;     blunt version of "the window went away". It does not send `close`, because
;;     a clean close is exactly the case that already worked; a socket that just
;;     disappears is what a killed app looks like.
;;   * client B connects AFTER the answer has finished, subscribes, and asks for
;;     `history`. The turn's answer must be in the record ON DISK, and B must be
;;     able to run a second turn that sees the first.
;;
;; HERMETIC: own config home, own projects home, own runtime dir, ephemeral ports.
(require '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[grog.wire :as wire]
         '[grog.session-store :as ss])

(def failures (atom 0))
(defn- check! [label expected actual]
  (let [ok? (= expected actual)]
    (println (str (if ok? "  PASS  " "  FAIL  ") label
                  (if ok? (str "  — " (pr-str actual))
                      (str "   expected " (pr-str expected) ", got " (pr-str actual)))))
    (when-not ok? (swap! failures inc))))

(def ^:private site (or (System/getenv "GROG_DR_SITE")
                        ;; UNDER THE REPO, not `java.io.tmpdir`. This test spawns
                        ;; a spine and re-execs itself, so its site holds two
                        ;; JVMs' logs and a projects home — and `/tmp` on this
                        ;; machine is a quota'd tmpfs that fills up. When it
                        ;; did, the CHILD could not write its log, exited at
                        ;; once, and the suite reported nothing at all (an empty
                        ;; file, zero checks) rather than a failure.
                        (str (System/getProperty "user.dir") "/target/dr-"
                             (System/currentTimeMillis))))
(def ^:private cfg (str site "/config"))
(def ^:private run (str site "/run"))
(def ^:private projects-home (str site "/projects"))

(defn- link-warm-caches!
  "Link the REAL `~/.m2` and `~/.gitlibs` into `home`, which the child JVM is
  pointed at with `-Duser.home`. Those two are where the Clojure CLI reads its
  jars from, so an empty temp home means the child re-resolves every dependency
  from the network — even in an image where they are all baked. A jar cache is
  not config: linking it in keeps this test's isolation (the child still cannot
  read the developer's `~/.config/grog/grog.edn`) and stops the re-download.

  Best effort — a dev machine has both of these already, and a miss just means
  the child resolves what it needs the slow way, as it did before."
  [home]
  (let [real-home (System/getProperty "user.home")]
    (when (and real-home (not= real-home home))
      (doseq [d [".m2" ".gitlibs"]]
        (let [src (io/file real-home d)
              dst (io/file home d)]
          (when (and (.isDirectory src) (not (.exists dst)))
            (try
              (java.nio.file.Files/createSymbolicLink
               (.toPath dst) (.toPath src) (make-array java.nio.file.attribute.FileAttribute 0))
              (catch Throwable _ nil))))))))

(defn- delete-tree!
  "Recursively delete `f`, REMOVING A SYMLINK WITHOUT FOLLOWING IT.

  `file-seq` + `delete-file` cannot do this. `file-seq` descends through a
  symlinked directory (it lists the target's children), so a cleanup over a
  site containing `~/.m2 -> <real>` deleted every jar in the REAL cache — 259
  of them, measured 2026-12-14, which then broke every later test in the same
  job. A link is a file: unlink it and stop.

  Best effort; an undeletable file is not worth failing a test over."
  [f]
  (let [f (io/file f)]
    (cond
      (java.nio.file.Files/isSymbolicLink (.toPath f))
      (try (io/delete-file f true) (catch Throwable _ nil))

      (.isDirectory f)
      (do (doseq [c (.listFiles f)] (delete-tree! c))
          (try (io/delete-file f true) (catch Throwable _ nil)))

      :else (try (io/delete-file f true) (catch Throwable _ nil)))))

;; ===========================================================================
;; THE PARENT: set up, spawn the child in a hermetic environment, relay output.
;; ===========================================================================
(when-not (= "1" (System/getenv "GROG_DR_CHILD"))
  (.mkdirs (io/file site))
  (.mkdirs (io/file cfg "endpoints"))
  (.mkdirs (io/file run))
  (.mkdirs (io/file projects-home))
  (let [pb (doto (ProcessBuilder.
                  ["clojure" "-M" (str (System/getProperty "user.dir")
                                       "/scripts/detach-reconnect-test.clj")])
             (.redirectErrorStream true)
             (.redirectOutput (io/file site "out.log")))
        e (.environment pb)]
    (doseq [k (vec (.keySet e))] (when (str/starts-with? k "GROG_") (.remove e k)))
    (.put e "GROG_DR_CHILD" "1")
    (.put e "GROG_DR_SITE" site)
    (.put e "GROG_CONFIG_HOME" cfg)
    (.put e "XDG_CONFIG_HOME" cfg)
    (.put e "XDG_RUNTIME_DIR" run)
    (.put e "GROG_MCP_ENABLED" "0")
    (.put e "GROG_MCP_HTTP" "0")
    ;; the JVM's OWN home, so `grog.config` cannot merge the developer's real
    ;; `~/.config/grog/grog.edn` (its `~` comes from user.home, not $HOME)
    ;;
    ;; …BUT user.home ALSO DECIDES WHERE THE CLOJURE CLI LOOKS FOR JARS.
    ;; `~/.m2/repository` and `~/.gitlibs` are resolved from user.home, so
    ;; pointing it at an empty temp dir sends the CHILD back to Clojars for
    ;; every dependency — the parent resolved them, the child re-downloads
    ;; (measured 2026-12-14: this test hit repo1.maven.org in a CI where the
    ;; image had every jar baked). LINK the real caches into the temp home so
    ;; the child reuses them, and the isolation this needs — no developer
    ;; config — is unaffected: those are jar caches, not config.
    (.put e "JAVA_TOOL_OPTIONS" (str "-Duser.home=" site))
    (link-warm-caches! site)
    (let [pr (.start pb) code (.waitFor pr)]
      (with-open [r (io/reader (io/file site "out.log"))]
        (doseq [line (line-seq r)] (println line)))
      (when (zero? code)
        (delete-tree! site))
      (System/exit code))))
;; NO bare `(System/exit 0)` HERE. This file runs in BOTH modes, and an
;; unconditional exit after the parent's branch also ends the CHILD before it
;; runs a single check — the whole suite then "passes" having printed nothing.
;; The parent exits above, inside its `when-not`.

;; ===========================================================================
;; THE CHILD
;; ===========================================================================

;; --- a fake model endpoint ---------------------------------------------------
;;
;; An OpenAI-compatible SSE stream, because the spine talks to one and a fixture
;; is the only way to make a turn take a KNOWN amount of time. It streams
;; `DELAY-MS` per chunk, so the parent can detach in the middle with confidence
;; rather than by sleeping and hoping.
(def ^:private chunk-delay-ms 250)
(def ^:private chunks
  ["Detaching " "is " "the " "whole " "point " "of " "a " "spine."])

(defn- write-sse!
  "One `data: {...}` frame, flushed, so the client sees it arrive."
  [^java.io.Writer w obj]
  (.write w (str "data: " (json/generate-string obj) "\n\n"))
  (.flush w))

(defn- handle-one-request!
  "Serve ONE chat completion with the headers and the slow SSE body."
  [^java.net.Socket sock]
  (try
    (let [in (io/reader (.getInputStream sock))
          out (io/writer (.getOutputStream sock))]
      ;; CONSUME THE REQUEST HEAD, so the client is never blocked writing to a
      ;; socket nobody is reading. What it asked is irrelevant to this fixture.
      (loop []
        (when-let [line (try (.readLine ^java.io.BufferedReader in)
                             (catch Throwable _ nil))]
          (when-not (str/blank? line) (recur))))
      (.write out "HTTP/1.1 200 OK\r\n")
      (.write out "Content-Type: text/event-stream\r\n")
      (.write out "Cache-Control: no-cache\r\n")
      (.write out "Connection: close\r\n\r\n")
      (.flush out)
      ;; THE SLOW PART: each chunk is its own SSE frame with a real gap between,
      ;; so the turn has a measurable window in which to detach.
      (doseq [c chunks]
        (write-sse! out {:choices [{:delta {:content c}}]})
        (Thread/sleep (long chunk-delay-ms)))
      (write-sse! out {:choices [{:delta {}}]
                       :usage {:prompt_tokens 100 :completion_tokens 8
                               :total_tokens 108 :cost 0.0001}})
      (.write out "data: [DONE]\n\n")
      (.flush out)
      (try (.close sock) (catch Throwable _ nil)))
    (catch Throwable _ nil)))

(defn- start-fixture-server!
  "Serve chat completions on an ephemeral port. Returns {:port :stop!}.

  It answers EVERY request the same way: a slow streamed answer, then a usage
  frame. That is enough to make a turn take ~2s, which is the window this test
  needs."
  []
  (let [ss (java.net.ServerSocket. 0)
        port (.getLocalPort ss)
        !stop (atom false)
        accept-loop (fn []
                      (while (not @!stop)
                        (when-let [^java.net.Socket sock (try (.accept ss)
                                                              (catch Throwable _ nil))]
                          (doto (Thread. #(handle-one-request! sock))
                            (.setDaemon true)
                            (.start)))))]
    (doto (Thread. accept-loop) (.setDaemon true) (.start))
    {:port port
     :stop! (fn [] (reset! !stop true) (try (.close ss) (catch Throwable _ nil)))}))

;; --- a socket client --------------------------------------------------------
(defn- client-on!
  "A client over the spine's unix socket. Returns {:rpc f :close! f :events atom}.

  `events` collects every NOTIFICATION (no `:id`) — the live stream. That is what
  makes “client B received what the turn produced” measurable rather than
  inferred from a snapshot."
  [socket]
  (let [ch (java.nio.channels.SocketChannel/open java.net.StandardProtocolFamily/UNIX)
        _ (.connect ch (java.net.UnixDomainSocketAddress/of (str socket)))
        w (io/writer (java.nio.channels.Channels/newOutputStream ch))
        r (io/reader (java.nio.channels.Channels/newInputStream ch))
        !id (atom 0) !p (atom {}) !events (atom [])
        reader (doto (Thread.
                      (fn []
                        (loop []
                          (when-let [line (try (.readLine ^java.io.BufferedReader r)
                                               (catch Throwable _ nil))]
                            (when-not (str/blank? line)
                              (let [m (try (json/parse-string line true) (catch Exception _ nil))]
                                (when m
                                  (if-let [id (:id m)]
                                    (when-let [d (get @!p id)]
                                      (swap! !p dissoc id) (deliver d m))
                                    (swap! !events conj m)))))
                            (recur)))))
                 (.setDaemon true))]
    (.start reader)
    {:events !events
     :rpc (fn [method params]
            (let [id (str "c" (swap! !id inc)) d (promise)]
              (swap! !p assoc id d)
              (.write w (str (json/generate-string {:jsonrpc "2.0" :id id
                                                    :method method
                                                    :params (or params {})
                                                    :wire wire/protocol-version}) "\n"))
              (.flush w)
              (deref d 60000 {:error {:message "CLIENT TIMEOUT"}})))
     ;; THE BLUNT DETACH: no `close` call, the socket simply goes away, which is
     ;; what a killed window looks like. `close` (a clean detach) is the case
     ;; that already worked; this is the one worth testing.
     :close! (fn []
               (try (.close ch) (catch Throwable _ nil)))}))

(defn- result [rpc method params] (:result (rpc method params)))
(defn- wait-for [rpc id pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [row (first (filter #(= (str id) (str (:id %)))
                               (or (result rpc "sessions" {}) [])))]
        (cond
          (pred row) row
          (> (System/currentTimeMillis) deadline) row
          :else (do (Thread/sleep 500) (recur)))))))

;; --- fixtures ---------------------------------------------------------------
(println "\n=== 0. fixtures: a fake model, a real spine ===")
(def fixture (start-fixture-server!))
(println (str "     fixture model endpoint on port " (:port fixture)))
(def port (with-open [ss (java.net.ServerSocket. 0)] (.getLocalPort ss)))

(spit (io/file cfg "grog.edn")
      (pr-str {:projects {:dir projects-home}
               :llm {:url (str "http://127.0.0.1:" (:port fixture) "/v1")
                     :model "fixture"
                     :socket-timeout-sec 60}
               :sessions {:auto-park-idle-ms 3600000}}))

(let [pb (doto (ProcessBuilder. ["clojure" "-M" "-m" "grog.server"])
           (.directory (io/file (System/getProperty "user.dir")))
           (.redirectErrorStream true)
           (.redirectOutput (io/file site "spine.log")))
      e (.environment pb)]
  (doseq [k (vec (.keySet e))] (when (str/starts-with? k "GROG_") (.remove e k)))
  (.putAll e {"GROG_CONFIG_HOME" cfg "XDG_RUNTIME_DIR" run
              "GROG_SERVER_DAEMON" "1" "GROG_MCP_ENABLED" "0"
              "GROG_MCP_HTTP" "0" "GROG_SERVER_PORT" (str port)
              "GROG_SERVER_BIND" "127.0.0.1"
              "JAVA_TOOL_OPTIONS" (str "-Duser.home=" site)
              "HOME" site})
  ;; This spine is launched with `HOME` AND `user.home` both pointed at the
  ;; site, so the Clojure CLI looks for jars in `<site>/.m2` and finds an
  ;; empty directory — the spine then re-resolves every dependency from the
  ;; network. Link the real caches in; see link-warm-caches!.
  (link-warm-caches! site)
  (def spine (.start pb)))

(def rdv-file (io/file cfg "endpoints" "default.json"))
(loop [n 0] (when (and (< n 160) (not (.exists rdv-file))) (Thread/sleep 500) (recur (inc n))))
(def rdv (json/parse-string (slurp rdv-file) true))
(check! "the spine published an endpoint" true (some? (:socket rdv)))

;; ===========================================================================
;; 1. CLIENT A: open, connect, prompt — then DISAPPEAR mid-turn
;; ===========================================================================
(println "\n=== 1. client A starts a turn and then just goes away ===")
(def a (client-on! (:socket rdv)))
(def opened (result (:rpc a) "open" {:project "detach-probe"}))
(def sid (:id opened))
(check! "A opened a session" true (boolean sid))
(check! "…and it is live" true (boolean (:live? (first (filter #(= (str sid) (str (:id %)))
                                                              (or (result (:rpc a) "sessions" {}) []))))))
(result (:rpc a) "connect" {:id sid})
(result (:rpc a) "set-trust" {:id sid :on true})
;; the prompt that starts the turn (the fake endpoint streams ~2s of chunks)
(def prompt-res ((:rpc a) "prompt" {:id sid :text "say the thing"}))
(check! "the prompt was accepted" nil (:error prompt-res))
;; WAIT until the turn is genuinely IN FLIGHT — the only state in which
;; "detach from a RUNNING thing" means anything.
(def mid (wait-for (:rpc a) sid #(= "running" (str (:state %))) 15000))
(check! "the turn is RUNNING (so the detach is really mid-turn)" "running" (str (:state mid)))
;; the detach: no `close` call, no clean shutdown — the socket goes away
((:close! a))
(println "     client A has closed its socket, mid-turn")

;; ===========================================================================
;; 2. THE TURN KEEPS RUNNING WITH NOBODY ATTACHED
;; ===========================================================================
(println "\n=== 2. with no client at all, the turn finishes on its own ===")
(def b (client-on! (:socket rdv)))
;; give the fixture time to finish its 8 × 250ms of chunks
(Thread/sleep 1500)
(def finished (wait-for (:rpc b) sid #(= "parked" (str (:state %))) 30000))
(check! "the turn COMPLETED after client A left" "parked" (str (:state finished)))
(check! "…so the session is not stuck 'running' forever" true
        (not= "running" (str (:state finished))))
(check! "…and its record is on disk" true
        (boolean (and (.isDirectory (io/file projects-home "detach-probe" "state" "sessions"))
                      (seq (.listFiles (io/file projects-home "detach-probe" "state" "sessions"))))))

;; ===========================================================================
;; 3. CLIENT B RECONNECTS AND SEES WHAT THE TURN PRODUCED
;; ===========================================================================
(println "\n=== 3. a LATER client reconnects to the finished turn's answer ===")
(def hist (result (:rpc b) "history" {:id sid}))
(def answer (->> (or hist [])
                 (filter #(= "assistant" (:role %)))
                 (map :content)
                 (apply str)))
(check! "the conversation came back with the assistant's answer" true
        (str/includes? (str answer) "Detaching"))
(check! "…and the whole answer is intact, not a truncated chunk" true
        (str/includes? (str answer) "of a spine"))
(check! "…and the user's prompt is there too" true
        (boolean (some #(and (= "user" (:role %))
                             (str/includes? (str (:content %)) "say the thing"))
                       (or hist []))))
(println (str "     answer: " (pr-str (subs (str answer) 0 (min 90 (count (str answer)))))))

;; ===========================================================================
;; 4. B CAN CONTINUE THE CONVERSATION
;; ===========================================================================
;;
;; This is the half that a snapshot-only fix would miss: the answer being on
;; disk is not the same as the session being USABLE. A second turn must see the
;; first as context, which is the difference between "the record survived" and
;; "I came back to a working session".
(println "\n=== 4. the reconnected client can run ANOTHER turn on that session ===")
;; THE SESSION IS STILL LIVE HERE, and that is worth asserting rather than
;; assuming: `resume` on a live session is a no-op (`:reused?`) and NOT a load
;; from disk. A test that called `resume` and demanded `:resumed?` would be
;; testing a path the code rightly does not take.
;; ONE call, read once: calling `resume` twice would make the second one a
;; REUSE (the first woke it), and the assertion would then fail for the
;; assertion's own reason.
(def resumed-awake (result (:rpc b) "resume" {:id sid}))
(def cont (:id resumed-awake))
(check! "the session is already awake, so resuming REUSES it" true
        (boolean (:reused? resumed-awake)))
(result (:rpc b) "connect" {:id cont})
(def second-turn ((:rpc b) "prompt" {:id cont :text "and again"}))
(check! "a second prompt was accepted" nil (:error second-turn))
(def done2 (wait-for (:rpc b) cont #(= 2 (long (or (:turns %) 0))) 30000))
(def hist2 (result (:rpc b) "history" {:id cont}))
;; 1 system + (user, assistant) twice
(check! "the session holds BOTH exchanges (the first was context, not lost)"
        5 (count (or hist2 [])))
(check! "…including the very first answer" true
        (boolean (some #(and (= "assistant" (:role %))
                             (str/includes? (str (:content %)) "Detaching"))
                       (or hist2 []))))

;; ===========================================================================
;; 5. THE COLD PATH: unloaded from memory, then resumed from the file alone
;; ===========================================================================
;;
;; Everything above kept the session IN MEMORY. "Come back later" has to survive
;; memory going away, so this parks it — which unloads it and leaves only the
;; record on disk — and then resumes it and runs a third turn. That is the
;; strongest claim this test can make without restarting the spine, and
;; `cold-restore-test.clj` covers the restart.
(println "\n=== 5. unloaded from memory, the session comes back from its FILE ===")
(def parked (result (:rpc b) "park" {:id cont}))
(check! "the session parked (unloaded, record kept)" true (boolean (:ok parked)))
(check! "…and it is no longer in memory" false
        (boolean (:live? (first (filter #(= (str cont) (str (:id %)))
                                       (or (result (:rpc b) "sessions" {}) []))))))
(def back (result (:rpc b) "resume" {:id cont}))
(check! "resuming it is a real LOAD from disk, not a reuse" true (boolean (:resumed? back)))
(result (:rpc b) "connect" {:id (:id back)})
(def third ((:rpc b) "prompt" {:id (:id back) :text "once more"}))
(check! "a third prompt was accepted after the reload" nil (:error third))
(wait-for (:rpc b) (:id back) #(= 3 (long (or (:turns %) 0))) 30000)
(def hist3 (result (:rpc b) "history" {:id (:id back)}))
;; 1 system + 3 exchanges
(check! "the whole conversation survived being unloaded" 7 (count (or hist3 [])))
(check! "…including the very first answer, twice-round-tripped" true
        (boolean (some #(and (= "assistant" (:role %))
                             (str/includes? (str (:content %)) "Detaching"))
                       (or hist3 []))))

;; ===========================================================================
;; 6. the same, stated as the thing a user actually does
;; ===========================================================================
(println "\n=== 6. the session list still offers it, so it is findable ===")
(def rows (or (result (:rpc b) "sessions" {}) []))
(def row (first (filter #(= (str (:id %)) (str cont)) rows)))
(check! "the session appears in the list a user browses" true (boolean row))
(check! "…as parked, i.e. resumable, not gone" "parked" (str (:state row)))
;; THE MOST RECENT thing the user said — the row's one-line memory, which moves
;; with each turn. Asserting the FIRST turn's text here would have been wrong
;; once a later turn ran; this is the last one.
(check! "…with the most recent prompt, so the row is identifiable" true
        (str/includes? (str (:last-user row)) "once more"))

;; ===========================================================================
;; 7. RECONNECT *MID-TURN* AND RECEIVE THE LIVE OUTPUT
;; ===========================================================================
;;
;; Everything above reconnected AFTER the turn finished, where "the answer is in
;; the file" is the whole story. The harder question is whether a client that
;; comes back WHILE the turn is still running gets the rest of it — that is the
;; case where a lost subscriber set is invisible: the tab would connect, look
;; healthy, and simply never show another token.
;;
;; It is also the case the wire can get wrong in a way no snapshot reveals: an
;; event forwarder that is attached per-SESSION rather than per-client must
;; broadcast to whoever is listening NOW, not to whoever was there at the start.
(println "\n=== 7. reconnecting WHILE the turn runs, the rest streams to the new client ===")
(def c (client-on! (:socket rdv)))
(def mid-sess (:id (result (:rpc c) "open" {:project "detach-midturn"})))
(result (:rpc c) "connect" {:id mid-sess})
(result (:rpc c) "set-trust" {:id mid-sess :on true})
((:rpc c) "prompt" {:id mid-sess :text "stream to me"})
(wait-for (:rpc c) mid-sess #(= "running" (str (:state %))) 15000)
;; B here is a THIRD client: it never prompted, and it attaches in the middle.
((:close! c))
(println "     the prompting client is gone; the turn is still running")

(def d (client-on! (:socket rdv)))
;; give the fixture time to produce the rest of its chunks
(Thread/sleep 2500)
(def d-events (:events d))
;; the events this NEW client received, from the moment it connected
;; THE NOTIFICATION SHAPE is `{:method "event" :params <the event, :sessionId
;; stamped>}` — the event's own keys sit at `:params` directly, NOT nested under
;; an `:event` key. Reading `[:params :event]` finds nothing, and a test that does
;; that reports "the late client received nothing" while the client received
;; everything.
(def streamed (->> @d-events
                   (filter #(= "event" (:method %)))
                   (map :params)
                   (filter #(= "content" (:type %)))
                   (filter #(= (str mid-sess) (str (:sessionId %))))
                   (map #(get-in % [:content :text]))
                   (apply str)))
(println (str "     the late client received: " (pr-str (subs (str streamed) 0 (min 70 (count (str streamed)))))))
(check! "a client that attached MID-TURN received live output afterwards" true
        (pos? (count (str streamed))))
;; the tail of the answer arrives after it joined — "of a spine." is the last
;; chunk, so this is specifically the output generated AFTER the reconnect.
(check! "…and the part generated after it joined is there" true
        (str/includes? (str streamed) "spine"))
(check! "…and the session is still the one the user knows about" true
        (boolean (= (str mid-sess) (str (:id (first (filter #(= (str mid-sess) (str (:id %)))
                                                            (or (result (:rpc d) "sessions" {}) []))))))))

;; ===========================================================================
;; 8. THE LIMIT, MEASURED — a detached turn that needs a human
;; ===========================================================================
;;
;; This is the honest boundary of "reconnect later", and it is worse than the
;; rest of the picture, so it is measured rather than described. A turn that
;; stops to ask (an approval, a question) BLOCKS the spine's forwarder thread for
;; `question-timeout-ms` — ten minutes — and there is NO out-of-window notice: no
;; tray badge, no desktop notification. So a background turn that asks something
;; waits on a clock nobody can see, and then gives up.
;;
;; This test does not make a turn ask (that needs a model that calls a gated
;; tool). It pins the SHAPE of the limit so the claim cannot quietly improve
;; without the doc changing: an asking record derives `:needs-input` — which is
;; what a re-attaching client has to FIND — and the spine's wait for an answer is
;; FINITE, so a turn that asks nobody is cancelled rather than wedged forever.
(println "\n=== 8. the limit: a detached turn that asks a human ===")
;; COMPARED AS KEYWORDS. `(str :needs-input)` is ":needs-input" — colon
;; included — so a check written as `(= "needs-input" (str …))` fails against a
;; correct answer. The list's `:state` field is the stringified name, which is
;; what a client sends; both are asserted, each its own way.
(check! "a session that stopped to ask derives :needs-input (findable, not lost)"
        :needs-input
        (ss/observed-state
         {:status :needs-input :pid (long (.pid (java.lang.ProcessHandle/current)))
          :host "here" :updated-at 0}))
(check! "…which is NOT :interrupted, even from a writer that is gone"
        :needs-input
        (ss/observed-state {:status :needs-input :pid 999999999 :host "gone" :updated-at 0}))
(check! "…and the list row carries it as the string a client reads"
        "needs-input"
        (:state (ss/summarize {:id "p#x" :project "p" :status "needs-input"
                               :pid 1 :host "h" :updated-at 0 :messages []}
                              false)))
(println "     (the answer path is a plain `answer-question` RPC; what is NOT built")
(println "      is any out-of-window notice, so the 10-minute clock is invisible)")

;; ===========================================================================
;; 9. THE SESSIONS LIST SAYS WHICH TURNS ARE RUNNING WITH NOBODY WATCHING
;; ===========================================================================
;;
;; THE PROJECT PICKER'S "background" CHIP RESTS ON THIS, and the client cannot
;; work it out for itself: it can only see its own tabs, so a turn still running
;; for a tab that was CLOSED looks like an idle project from a client that never
;; had that tab. The spine knows, and `:live?` + `:watchers` is how it says it.
;;
;; `:watchers 0` on a LIVE session is exactly "detached" — the state the whole
;; design exists to make useful. A parked session is not live at all, so it gets
;; `:watchers 0` too but stays distinguishable by `:live?`.
(println "\n=== 9. the list distinguishes running, detached, and parked ===")
(def det (:id (result (:rpc b) "open" {:project "detach-listed"})))
(result (:rpc b) "connect" {:id det})
;; WATCHED, as the tab the user is looking at
(result (:rpc b) "watch" {:id det})
(def watched-row (first (filter #(= (str det) (str (:id %)))
                                (or (result (:rpc b) "sessions" {}) []))))
(check! "a watched live session reports its watcher count"
        1 (long (or (:watchers watched-row) -1)))
(check! "…and is live" true (boolean (:live? watched-row)))
;; NOW DETACH IT, exactly as closing the tab does
(result (:rpc b) "unwatch" {:id det})
(def detached-row (first (filter #(= (str det) (str (:id %)))
                                 (or (result (:rpc b) "sessions" {}) []))))
(check! "an UNWATCHED live session is the 'background' state"
        0 (long (or (:watchers detached-row) -1)))
(check! "…and it is STILL LIVE, so the chip does not lie about it" true
        (boolean (:live? detached-row)))
;; and a session with NO conversation is not a row at all once it is parked:
;; it is a ticket (so the id stays findable), and a ticket is not a row — the
;; list says nothing about a conversation that never happened. That is the
;; "duplicate sessions per project" this list used to show, one per (project,
;; process). A row that IS parked, with a conversation, is section 3's, and the
;; picker's `:parked` chip is pinned there and in the renderer's own test.
(result (:rpc b) "park" {:id det})
(def parked-row (first (filter #(= (str det) (str (:id %)))
                               (or (result (:rpc b) "sessions" {}) []))))
(check! "a PARKED session that never spoke is not a row" nil parked-row)
;; THE TIMESTAMP THE PICKER SORTS BY, on the LIVE shapes — which is where a
;; project's recency comes from while a session is awake. A parked row carries
;; the same field from its record (see `session-store/summarize`), and the
;; renderer's picker test pins the ordering itself.
(check! "a LIVE row carries the timestamp the picker orders by" true
        (pos? (long (or (:updated-at detached-row) 0))))
;; THE PICKER'S ORDERING IS PINNED WHERE IT CAN BE SEEN. A project's recency
;; comes from the newest `:updated-at` across its rows, and every row shape
;; carries it: the LIVE one above, and — in the renderer's own test
;; (`the project picker shows background work`) — the parked one, whose
;; `:updated-at` comes from its record (`session-store/summarize`). Asserting it
;; here again would need a record with a conversation, and this probe's sessions
;; got theirs destroyed by the sections above.

;; --- teardown ---------------------------------------------------------------
(println)
(.destroy spine)
(.waitFor spine)
((:stop! fixture))
(println (if (pos? @failures)
           (str "detach-reconnect-test: FAILED — " @failures " check(s)")
           "detach-reconnect-test: all checks passed"))
(System/exit (if (pos? @failures) 1 0))
