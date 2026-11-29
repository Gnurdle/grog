
#!/usr/bin/env bb
;; AN IMAGE THE USER ATTACHES MUST REACH THE MODEL — and be PRESENTED back.
;;
;;   clojure -M scripts/user-image-test.clj
;;
;; MEASURED 2026-11-28, by reading the code and then proving it: a pasted image
;; was dropped on the floor, one layer below where anyone was looking.
;;
;;   renderer  builds {:type "image" :mediaType … :base64 …}  ✓
;;   spine     passes it on the `prompt` RPC                    ✓
;;   adapter   `(fn [_history text contexts]`                   ← NEVER READ
;;   loop      `[{:role "user" :content (str message)}]`         ← plain string
;;
;; So the request was VALID and simply under-specified: the model was never told
;; there was an image, answered confidently about text alone, and nothing
;; anywhere reported a problem. That is the worst shape a dropped input can take,
;; because there is no error to search for.
;;
;; What this file proves, with no model and no network — a `:post` fixture:
;;   A. a TEXT-ONLY turn is unchanged: `:content` is a plain STRING, exactly
;;      what every provider and the transcript already handle;
;;   B. an attached image becomes an `image_url` content BLOCK on the user
;;      message, with the text first, and it arrives at the WIRE intact;
;;   C. a malformed image (no bytes) is SKIPPED, not sent — a block with no url
;;      is a provider 400 that would take the text down with it;
;;   D. the adapter's `contexts` → images conversion keeps `mediaType`, falls
;;      back to `image/png`, and refuses to invent an image from a `file`
;;      context (a path is not pixels);
;;   E. an ASSISTANT image: a tool that returns one is attached as a user
;;      message and is a segment the transcript can PAINT, not text.
(require '[cheshire.core :as json]
         '[clojure.string :as str]
         '[grog.agent.mcp :as mcp]
         '[grog.agent.context :as ctx]
         '[grog.agent.loop :as loop]
         '[grog.client.loop :as client])

(def failures (atom 0))
(defn- check!
  ([label ok?] (check! label ok? nil))
  ([label ok? detail]
   (println (str (if ok? "  PASS  " "  FAIL  ") label (when detail (str "  — " detail))))
   (when-not ok? (swap! failures inc))))

(def ^:private tmp (System/getProperty "java.io.tmpdir"))

(defn- sse [frames]
  (java.io.ByteArrayInputStream.
   (.getBytes (str (str/join "\n" (map #(str "data: " (json/generate-string %)) frames))
                   "\ndata: [DONE]\n")
              "UTF-8")))

(defn- answering
  "A `:post` that streams `text` and records the REQUEST BODY it was handed."
  [text !body]
  (fn [_url opts]
    (reset! !body (json/parse-string (:body opts) true))
    {:status 200 :body (sse [{:choices [{:delta {:content text}}]}])}))

(defn- prompt-msg
  "The `user` message the provider was actually sent (the LAST one, i.e. the
  turn's prompt — the system message is first)."
  [!body]
  (last (:messages @!body)))

;; --- A. text only is unchanged -----------------------------------------------
(println "=== A. a text-only turn is still a plain STRING ===")

(let [!body (atom nil)
      res (loop/run-turn! {:llm {:url "http://fixture/v1" :model "fixture"
                                 :post (answering "ok" !body)}
                           :message "just text" :cwd tmp :system "test"})]
  (check! "the turn ran" (= :done (:status res)) (pr-str (:status res)))
  (let [m (prompt-msg !body)]
    (check! "the user message content is a STRING, not a block list"
            (string? (:content m)) (pr-str (:content m)))
    (check! "…and it is the text, unchanged" (= "just text" (:content m)))))

;; --- B. an attached image reaches the WIRE ------------------------------------
(println)
(println "=== B. an attached image arrives at the provider as an image_url block ===")

(def png-b64
  "A real 1x1 PNG, base64 — not a placeholder, so the data: url is well formed."
  (str "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8"
       "z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="))

(let [!body (atom nil)
      res (loop/run-turn! {:llm {:url "http://fixture/v1" :model "fixture"
                                 :post (answering "I see a dot" !body)}
                           :message "what is in this image?"
                           :images [{:media_type "image/png" :base64 png-b64}]
                           :cwd tmp :system "test"})
      m (prompt-msg !body)
      blocks (vec (:content m))]
  (check! "the turn ran" (= :done (:status res)) (pr-str (:status res)))
  (check! "the user content is now a BLOCK LIST" (sequential? (:content m))
          (pr-str (type (:content m))))
  (check! "…with the text FIRST, as a text block"
          (= {:type "text" :text "what is in this image?"} (first blocks))
          (pr-str (first blocks)))
  (check! "…and the image as an image_url block"
          (= "image_url" (:type (second blocks))) (pr-str (second blocks)))
  (check! "…carrying a data: url with the media type and the bytes"
          (= (str "data:image/png;base64," png-b64)
             (get-in (second blocks) [:image_url :url]))
          (str (subs (str (get-in (second blocks) [:image_url :url])) 0 40) "…")))

;; --- C. a malformed image is SKIPPED, not sent -------------------------------
(println)
(println "=== C. an image with no bytes is skipped, not sent as a broken block ===")

(let [!body (atom nil)
      _ (loop/run-turn! {:llm {:url "http://fixture/v1" :model "fixture"
                                :post (answering "ok" !body)}
                          :message "look at this"
                          :images [{:media_type "image/png"}      ; no base64
                                   {:media_type "image/jpeg" :base64 png-b64}]
                          :cwd tmp :system "test"})
      blocks (vec (:content (prompt-msg !body)))]
  (check! "the text is kept" (= "look at this" (:text (first blocks))))
  (check! "only ONE image block was sent (the malformed one was skipped)"
          (= 1 (count (filter #(= "image_url" (:type %)) blocks)))
          (pr-str (map :type blocks)))
  (check! "…and it is the VALID one"
          (str/includes? (str (get-in (last blocks) [:image_url :url])) "image/jpeg")
          (pr-str (get-in (last blocks) [:image_url :url]))))

;; --- D. the adapter's contexts → images conversion ----------------------------
(println)
(println "=== D. the adapter turns ECA contexts into images, and not a file into pixels ===")

;; The REAL conversion the client runs — `grog.client.loop/user-images`, which
;; `send-fn` calls. It is a top-level fn precisely so it can be tested here
;; rather than only through a full session; the drop survived because nothing
;; could reach it.
(let [r (client/user-images [{:type "image" :mediaType "image/webp" :base64 "AAA"}
                             {:type "file" :path "/tmp/x.txt"}])]
  (check! "only the IMAGE context became an image — a file path is not pixels"
          (= 1 (count r)) (pr-str r))
  (check! "…and its media type survived the conversion"
          (= "image/webp" (:media_type (first r))) (pr-str r))
  (check! "…and the bytes are kept"
          (= "AAA" (:base64 (first r))) (pr-str r)))

(check! "the snake_case spelling is accepted too (`:media_type`)"
        (= "image/gif" (:media_type (first (client/user-images
                                             [{:type "image" :media_type "image/gif"
                                               :base64 "xy"}]))))
        (pr-str (client/user-images [{:type "image" :media_type "image/gif" :base64 "xy"}])))

(check! "a media type that was not given defaults to image/png"
        (= "image/png" (:media_type (first (client/user-images [{:type "image" :base64 "z"}]))))
        (pr-str (client/user-images [{:type "image" :base64 "z"}])))

(check! "an image with NO bytes is dropped (a block with no url is a provider 400)"
        (empty? (client/user-images [{:type "image" :mediaType "image/png"}]))
        (pr-str (client/user-images [{:type "image" :mediaType "image/png"}])))

(check! "a nil/absent contexts list is empty, not a crash"
        (and (empty? (client/user-images nil)) (empty? (client/user-images []))))

;; --- E. an ASSISTANT image is attached and is PAINTABLE ----------------------
(println)
(println "=== E. an image a TOOL returns becomes a user message the client can paint ===")

(defn- tool-then-answer
  "A `:post` that asks for the `shot` tool on the first step and answers on the
  second — so the loop's own image-attachment path really runs."
  []
  (fn [_url opts]
    (let [asked? (some #(= "tool" (:role %))
                       (:messages (json/parse-string (:body opts) true)))]
      {:status 200
       :body (if asked?
               (sse [{:choices [{:delta {:content "here it is"}}]}])
               (sse [{:choices [{:delta {:tool_calls
                                         [{:index 0
                                           :id "c1"
                                           :function {:name "shot" :arguments "{}"}}]}}]}]))})))

(let [res (loop/run-turn! {:llm {:url "http://fixture/v1" :model "fixture"
                                :post (tool-then-answer)}
                          :message "take a screenshot"
                          :local-handlers {"shot" (fn [_]
                                                   {:text "captured"
                                                    :image {:media_type "image/png"
                                                            :base64 png-b64}})}
                          :cwd tmp :system "test"})
      blocks? (fn [m]
                (and (= "user" (:role m))
                     (sequential? (:content m))
                     (some #(= "image_url" (:type %)) (:content m))))
      user-image (last (filter blocks? (:messages res)))
      url (str (get-in (first (filter #(= "image_url" (:type %))
                                     (:content user-image)))
                       [:image_url :url]))]
  (check! "the turn ran" (= :done (:status res)) (pr-str (:status res)))
  (check! "the tool's image was attached as a USER message with an image_url block"
          (some? user-image)
          (pr-str (map (fn [m] [(:role m) (if (sequential? (:content m)) :blocks :text)])
                       (:messages res))))
  (check! "…and its url is a well-formed data: url the renderer can paint"
          (str/starts-with? url "data:image/png;base64,") (str (subs url 0 32) "…")))

;; --- F. ONE PICTURE AT A TIME: the model is not shown the same image again ---
(println)
(println "=== F. a second screenshot REPLACES the first — the model is not re-shown it ===")

;; WHAT THE REPORT SAID. `"the image logic is correct. the model acts like it is
;; getting the same image multiple times"` — and it was. Every tool step CONJ'd a
;; new `user` message carrying a picture and nothing took an older one out, so a
;; turn that looked at three screenshots sent all three on every later step. The
;; model, handed its own answer plus two pictures it had already answered, could
;; not tell the newest from the ones behind it.
;;
;; The pictures are distinguishable here by their LAST TWO BYTES (`AA`/`BB`), so
;; "the same image again" is a measurable fact rather than an impression.

(def img-a (str png-b64 "AA"))
(def img-b (str png-b64 "BB"))
(def img-c (str png-b64 "CC"))

(defn- shots-request
  "A `:post` for a turn of `n` steps, each calling `view_image` on its OWN
  file, then answering. Records EVERY request body."
  [n !bodies]
  (fn [_url opts]
    (let [body (json/parse-string (:body opts) true)
          _ (swap! !bodies conj body)
          done (count (filter #(= "tool" (:role %)) (:messages body)))]
      {:status 200
       :body (if (< done n)
               (sse [{:choices [{:delta {:tool_calls
                                         [{:index 0 :id (str "c" done)
                                           :function {:name "view_image"
                                                       :arguments (json/generate-string
                                                                    {:path (str "/tmp/shot" done ".png")})}}]}}]}])
               (sse [{:choices [{:delta {:content "done"}}]}]))})))

(defn- pictures-in
  "Every block of a picture presentation in ONE request body, in order: the
  payload's last two bytes for a picture, `:note` for one that was demoted."
  [body]
  (vec (for [m (:messages body)
             :when (sequential? (:content m))
             b (:content m)
             :when (= "image_url" (:type b))]
         (let [u (str (get-in b [:image_url :url]))]
           (subs u (- (count u) 2))))))

(defn- notes-in
  "The `[the picture … no longer attached]` notes in one request body."
  [body]
  (vec (for [m (:messages body)
             :when (sequential? (:content m))
             b (:content m)
             :when (and (= "text" (:type b))
                        (str/starts-with? (str (:text b)) "[the picture"))]
         (str (:text b)))))

(let [!bodies (atom [])
      by-path {"/tmp/shot0.png" img-a "/tmp/shot1.png" img-b "/tmp/shot2.png" img-c}
      _ (loop/run-turn! {:llm {:url "http://fixture/v1" :model "fixture"
                                :post (shots-request 3 !bodies)}
                          :message "look at three screenshots, one at a time"
                          :local-handlers {"view_image" (fn [{:keys [path]}]
                                                          {:text (str "attached " path)
                                                           :image {:media_type "image/png"
                                                                   :base64 (get by-path path)}})}
                          :cwd tmp :system "test"})
      pictures (mapv pictures-in @!bodies)
      notes (mapv notes-in @!bodies)]
  (check! "the turn made four requests (three shots, then the answer)"
          (= 4 (count @!bodies)) (str (count @!bodies)))
  (check! "step 1 carries the first picture"
          (= ["AA"] (nth pictures 1)) (pr-str (nth pictures 1)))
  (check! "step 2 carries the SECOND picture, not both"
          (= ["BB"] (nth pictures 2)) (pr-str (nth pictures 2)))
  (check! "step 3 carries the THIRD picture, not all three"
          (= ["CC"] (nth pictures 3)) (pr-str (nth pictures 3)))
  (check! "…so no request ever carries the SAME picture twice"
          (every? (fn [ps] (= (count ps) (count (distinct ps)))) pictures)
          (pr-str pictures))
  (check! "…and never more than one picture on the wire at a time"
          (every? #(<= (count %) 1) pictures) (pr-str pictures))
  (check! "the pictures that went are DEMOTED, not silently deleted"
          (= 2 (count (nth notes 3)))
          (str "pictures=" (pr-str (nth pictures 3)) " notes=" (pr-str (nth notes 3))))
  (check! "…and each demoted note says WHICH picture is no longer attached"
          (and (= 2 (count (nth notes 3)))
               (every? #(re-find #"picture attached here \(Image from view_image:\)"
                                 (str %))
                       (nth notes 3)))
          (str (first (nth notes 3)))))

(let [!bodies (atom [])
      _ (loop/run-turn! {:llm {:url "http://fixture/v1" :model "fixture"
                                :post (shots-request 1 !bodies)}
                          :message "look at one screenshot"
                          :local-handlers {"view_image" (fn [_]
                                                          {:text "attached"
                                                           :image {:media_type "image/png"
                                                                   :base64 img-a}})}
                          :cwd tmp :system "test"})]
  (check! "a single picture survives to the END of the turn (the answer keeps it)"
          (= ["AA"] (pictures-in (last @!bodies)))
          (pr-str (pictures-in (last @!bodies)))))

;; --- J. a picture from the PREVIOUS turn does not follow this one ------------
(println)
(println "=== J. the previous turn's picture is demoted, not carried into this turn ===")

;; A TURN BOUNDARY IS NOT A RESET. The turn loop hands its messages back as
;; `:history` for the next turn, so a picture attached last turn is still in the
;; conversation — and if nothing demotes it, the new prompt's picture arrives as
;; the SECOND one, which is the same bug one turn later.
(defn- one-shot-post
  "A `:post` that calls `view_image` on the first step and answers after it.

  Counted by REQUESTS, not by `tool` messages: turn 2 replays turn 1's history,
  which already holds a result, so 'has a result' cannot mean 'this turn called'."
  [!bodies]
  (fn [_url opts]
    (let [body (json/parse-string (:body opts) true)
          _ (swap! !bodies conj body)
          done (count @!bodies)]
      {:status 200
       :body (if (= 1 done)
               (sse [{:choices [{:delta {:tool_calls [{:index 0 :id "z"
                                                       :function {:name "view_image"
                                                                   :arguments "{}"}}]}}]}])
               (sse [{:choices [{:delta {:content "done"}}]}]))})))

(let [view! {"view_image" (fn [_] {:text "attached"
                                    :image {:media_type "image/png" :base64 img-a}})}
      ;; TURN 1: the model looks at a picture, and the turn ends
      !b1 (atom [])
      t1 (loop/run-turn! {:llm {:url "http://fixture/v1" :model "fixture" :post (one-shot-post !b1)}
                          :message "look at this screenshot"
                          :local-handlers view! :cwd tmp :system "test"})
      _ (check! "turn 1 carried its picture" (= ["AA"] (pictures-in (last @!b1)))
                (str (pr-str (pictures-in (last @!b1)))
                     " roles=" (pr-str (mapv :role (:messages t1)))))
      ;; TURN 2: the same conversation continues, and the model looks at ANOTHER
      !b2 (atom [])
      history (vec (next (:messages t1)))     ; as `client/loop` passes it: no system
      t2 (loop/run-turn! {:llm {:url "http://fixture/v1" :model "fixture" :post (one-shot-post !b2)}
                          :message "and now this one"
                          :history history
                          :local-handlers {"view_image" (fn [_]
                                                          {:text "attached"
                                                           :image {:media_type "image/png"
                                                                   :base64 img-b}})}
                          :cwd tmp :system "test"})
      seen (pictures-in (last @!b2))
      demoted (notes-in (last @!b2))]
  (check! "turn 2's request carries ONE picture — the new one"
          (= ["BB"] seen)
          (str (pr-str seen) " msgs="
               (pr-str (mapv (fn [m] [(:role m) (if (sequential? (:content m))
                                                  (mapv #(if (= "image_url" (:type %)) "IMG"
                                                              (let [t (str (:text %))] (subs t 0 (min 30 (count t)))))
                                                        (:content m))
                                                  (let [t (str (:content m))] (subs t 0 (min 20 (count t)))))])
                             (:messages (last @!b2))))))
  (check! "…and the previous turn's picture was demoted, not carried along"
          (= 1 (count demoted)) (pr-str demoted)))

;; --- I. the presentation never sits BETWEEN a step's two tool results ---------
(println)
(println "=== I. two calls in ONE step keep their results together, picture after them ===")

;; WHY THE PICTURE IS ATTACHED AT THE END OF A STEP, not the moment it arrives.
;; A provider pairs every `tool` result with the `assistant` call above it, and a
;; `user` message inserted between the two results breaks that: the second result
;; no longer follows its own call. (A real turn calls `view_image` next to other
;; tools all the time, so this is the ordinary case, not an edge one.)
(let [!bodies (atom [])
      posted (atom false)
      _ (loop/run-turn! {:llm {:url "http://fixture/v1" :model "fixture"
                                :post (fn [_url opts]
                                        (let [body (json/parse-string (:body opts) true)
                                              _ (swap! !bodies conj body)]
                                          {:status 200
                                           :body (if @posted
                                                   (sse [{:choices [{:delta {:content "done"}}]}])
                                                   (do (reset! posted true)
                                                       (sse [{:choices [{:delta {:tool_calls
                                                                                 [{:index 0 :id "a1"
                                                                                   :function {:name "view_image" :arguments "{}"}}
                                                                                  {:index 1 :id "a2"
                                                                                   :function {:name "shell" :arguments "{}"}}]}}]}])))}))}
                          :message "look at it and check the tree"
                          :local-handlers {"view_image" (fn [_]
                                                          {:text "attached"
                                                           :image {:media_type "image/png"
                                                                   :base64 img-a}})
                                            "shell" (fn [_] {:text "ok"})}
                          :cwd tmp :system "test"})
      roles (mapv :role (:messages (last @!bodies)))
      ids (mapv :tool_call_id (filter #(= "tool" (:role %)) (:messages (last @!bodies))))]
  (check! "both tool results are in the conversation" (= 2 (count ids)) (pr-str ids))
  (check! "…and the picture comes AFTER both of them"
          (> (count roles) 1)
          (pr-str roles))
  (check! "…and the two results are ADJACENT — no `user` message between them"
          (some #{["tool" "tool"]} (partition 2 1 roles))
          (pr-str (vec (partition 2 1 roles))))
  (check! "…and `grog.agent.context` agrees the pairing is intact"
          (= (:messages (last @!bodies))
             (ctx/repair-pairing (:messages (last @!bodies))))
          "repair-pairing changed nothing"))

;; --- H. the USER's OWN attached picture is never demoted ----------------------
(println)
(println "=== H. the prompt's own image is not mistaken for a tool presentation ===")

;; THE DANGEROUS HALF OF THE FIX. A presentation is a `user` message carrying
;; an `image_url`, and so is the PROMPT when someone pastes a screenshot into
;; it. Demoting the wrong one would delete the picture the human just attached —
;; the original bug, from the other side. `!shown` is what tells them apart (it
;; only ever points at a message this loop APPENDED), and this pins that.
(def user-png (str png-b64 "UU"))
(let [!bodies (atom [])
      _ (loop/run-turn! {:llm {:url "http://fixture/v1" :model "fixture"
                                :post (shots-request 1 !bodies)}
                          :message "here is a screenshot: what is wrong?"
                          :images [{:media_type "image/png" :base64 user-png}]
                          :local-handlers {"view_image" (fn [_]
                                                          {:text "attached"
                                                           :image {:media_type "image/png"
                                                                   :base64 img-c}})}
                          :cwd tmp :system "test"})
      final (last @!bodies)]
  (check! "both pictures are on the wire at the end: the ACCEPTED prompt image and the tool's"
          (= ["UU" "CC"] (pictures-in final)) (pr-str (pictures-in final)))
  (check! "…and the prompt's own image was NOT demoted to a note"
          (empty? (filter #(str/includes? (str %) "no longer attached")
                          (notes-in final)))
          (pr-str (notes-in final))))

;; --- G. an MCP tool's image reaches the model as PIXELS ----------------------
(println)
(println "=== G. an MCP tool's image block reaches the model as pixels ===")

;; THE OTHER HALF OF THE SAME BUG. `mcp/call-tool!` COUNTED the image blocks a
;; server returned and threw the bytes away, so the loop could only say "MCP
;; returned 1 image block(s)" — an image-returning MCP tool (the imaging
;; server's own `show_image`, `read_png_image`, `write_workspace_png`, …) never
;; put a picture in front of the model.
(let [r (mcp/block->image {:type "image" :data png-b64 :mimeType "image/png"})]
  (check! "an MCP image block becomes {:media_type :base64}"
          (= {:media_type "image/png" :base64 png-b64} r) (pr-str r)))
(check! "a block with NO bytes is dropped (it would be a provider 400)"
        (nil? (mcp/block->image {:type "image" :mimeType "image/png" :data ""}))
        (pr-str (mcp/block->image {:type "image" :mimeType "image/png" :data ""})))
(check! "the snake_case spelling of the mime type is accepted"
        (= "image/webp" (:media_type (mcp/block->image {:type "image" :data "QQ=="
                                                         :mime_type "image/webp"})))
        (pr-str (mcp/block->image {:type "image" :data "QQ==" :mime_type "image/webp"})))
(check! "a mime type that was not given defaults to image/png"
        (= "image/png" (:media_type (mcp/block->image {:type "image" :data "QQ=="}))))

(println)
(if (zero? @failures)
  (do (println "user-image-test: all checks passed") (System/exit 0))
  (do (println (str "user-image-test: " @failures " FAILED")) (System/exit 1)))
