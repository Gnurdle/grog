(ns grog-web.perf
  "TEMPORARY instrumentation: where a TAB SWITCH spends its time.

  WHY A LOG LINE AND NOT A PROFILER. \"Switching tabs is slow\" is a claim about
  a duration, and every candidate is plausible on its own: the spine reading the
  record off disk (a 4 MB EDN parse, and `find-record` reading the WHOLE project
  to find one file), the wire carrying ~3 MB of history, the renderer rebuilding
  hundreds of Markdown segments, or the browser laying all of it out. The client
  whose window feels slow is the only machine the timing matters on, and a line
  in the log is what can be read there afterwards.

  WHERE THE LINES GO. `console.log` in the renderer is teed by the main process
  (`console-message` → `[renderer:…]`, main.js:805) into the CLIENT'S LOG FILE,
  so the evidence survives the session:

      ~/grog.<pid>.log

  A TRACE, NOT A COUNTER. A switch OPENS a trace; every point on the switch's
  path MARKS itself against it (and the expensive work — the Markdown segments —
  ACCUMULATES into it), and the first PAINT after the switch CLOSES it and
  prints ONE line. That line is the whole story of that switch:

      [perf] switch a#1 -> b#2 TOTAL 912.4ms | seg-ms=388.0ms/214 | select-tab/awake@0.2 ...

  Marks are `<label>@<mm since the trace opened>` with an optional `/<ms>` for a
  span that was measured on its own (an RPC round trip, a `js->clj`).

  WHAT IT COSTS WHEN NOBODY IS SWITCHING. Every hook checks `active?` first: with
  no trace open, a hook is one nil check. That matters because the transcript
  re-renders on EVERY streamed delta, and a timer or a log line per delta would
  be an instrumentation that changes the thing it measures.

  A TRACE ALWAYS ENDS. It closes on the paint after the switch; and because a
  trace that never sees a render would otherwise stay open (accumulating every
  streaming render into it), a watchdog closes it after `watchdog-ms` and says
  so (`no-paint`)."
  (:require [clojure.string :as str]))

(def ^:private max-marks
  "How many points one trace keeps. A switch has well under twenty; the cap is so
  that a trace which somehow stays open across a long stream (each render adding
  a mark) is bounded rather than unbounded."
  40)

(def ^:private watchdog-ms
  "Close a trace that has not seen a paint by now. A switch that takes longer
  than this is itself the finding, so the line prints it and the mode says why."
  3000)

(defonce ^:private !trace (atom nil))

(defonce ^:private !seq (atom 0))

(defn now
  "Monotonic ms for a duration. `performance.now` does not follow the wall clock
  (which can be stepped), so it is the one to subtract."
  []
  (.now js/performance))

(defn- fmt [ms] (.toFixed (double (or ms 0)) 1))

(defn- log! [s]
  (try (.log js/console (str "[perf] " s))
       (catch :default _ nil)))

(defn active?
  "Is a trace open? The ONE test every hook makes before doing anything."
  []
  (some? @!trace))

(declare finish! mark!)

(defn begin!
  "Open a trace, replacing any trace still open (which is printed first, with
  `preempted` — a second switch before the first painted is a fact worth
  keeping).

  `streaming?` is whether a TURN was running when the switch opened. That is not
  a detail about the sample, it is a different experiment: a running turn
  re-renders the transcript on every streamed delta, so a switch measured
  mid-stream is measuring the switch PLUS the widget trying to keep up. The line
  says `STREAMING` when that was the case, so a contaminated sample is never
  read as the plain cost of a switch. A clean figure wants a switch taken with
  nothing running."
  ([kind] (begin! kind nil false))
  ([kind id] (begin! kind id false))
  ([kind id streaming?]
   (finish! :preempted)
   (let [tok (swap! !seq inc)]
     (reset! !trace
             {:token tok
              :kind kind
              :id id
              :streaming? (boolean streaming?)
              :renders 0
              :t0 (now)
              :marks []
              :acc {}
              :waiting #{}
              :closing? false
              ;; the watchdog only closes THIS trace: a trace that has been
              ;; replaced must not be closed by the previous trace's timer
              :watchdog (js/setTimeout
                         (fn []
                           (when (= tok (:token @!trace))
                             (mark! "watchdog")
                             (finish! :no-paint)))
                         watchdog-ms)}))
   nil))

(defn ensure!
  "Open a trace of `kind` unless one is already open — for a path that starts
  without a `:select-tab` (an `open` from the picker, a `resume` from the
  sessions dialog)."
  [kind id]
  (when-not @!trace (begin! kind id))
  nil)

(defn mark!
  "Record a point on the open trace. `ms` (optional) is a span measured on its
  own — an RPC's round trip — and is printed beside the point."
  ([label] (mark! label nil))
  ([label ms]
   (when-let [t @!trace]
     (let [at (- (now) (:t0 t))
           point (cond-> {:label label :at at}
                   (some? ms) (assoc :ms ms))]
       (swap! !trace
              (fn [tr]
                (when tr
                  (let [m (conj (vec (:marks tr)) point)]
                    (assoc tr :marks (if (> (count m) max-marks)
                                       (subvec m (- (count m) max-marks))
                                       m))))))))
   nil))

(defn add!
  "Accumulate `ms` across `n` occurrences (default 1) under `k` on the open
  trace. This is for work that happens many times per switch — one
  `segment-view` render is a fraction of a millisecond and only the total says
  anything."
  ([k ms] (add! k ms 1))
  ([k ms n]
   (when @!trace
     (swap! !trace
            (fn [tr]
              (when tr
                (update
                 tr :acc
                 (fn [a]
                   (-> a
                       (update-in [k :ms] (fnil + 0) (double (or ms 0)))
                       (update-in [k :n] (fnil + 0) (long (or n 1))))))))))
   nil))

(defn waiting-for!
  "Hold the trace open until `k` arrives (a history reply the switch is waiting
  on). Without this the first paint after `:open-ok` would close the trace
  BEFORE the history RPC it just fired had answered, which is the half of the
  switch most likely to be slow."
  [k]
  (when @!trace (swap! !trace update :waiting (fnil conj #{}) k))
  nil)

(defn got!
  "`k` arrived — the trace may close on the next paint."
  [k]
  (when @!trace (swap! !trace update :waiting (fnil disj #{}) k))
  nil)

(defn rendered!
  "The transcript has rendered and React committed it. Close the trace once the
  browser has had a chance to PAINT this frame: layout and paint are not in the
  render time and they ARE part of what a switch feels like, so the total is
  taken after the next animation frame + a macrotask.

  EACH render is counted (`:renders`), not only the first: a switch that spans
  three renders is a switch that was sharing the main thread with something else
  (a streaming turn), and that is the number that says whether the sample was
  clean. The count is in the printed line."
  []
  (let [t @!trace]
    (when t (swap! !trace update :renders (fnil inc 0)))
    (when (and t (not (:closing? t)) (empty? (:waiting t)))
      (swap! !trace assoc :closing? true)
      (let [tok (:token t)
            done (fn [] (when (= tok (:token @!trace)) (finish!)))
            raf (try (.-requestAnimationFrame js/window) (catch :default _ nil))]
        (if raf
          (.call raf js/window (fn [] (js/setTimeout done 0)))
          (js/setTimeout done 0)))))
  nil)

(defn finish!
  "Close the open trace and print it. `reason` (optional) is printed when the
  trace did NOT end on a paint: `no-paint` (the watchdog) or `preempted` (a
  newer switch arrived first)."
  ([] (finish! nil))
  ([reason]
   (let [{:keys [kind id t0 marks acc waiting watchdog streaming? renders]} @!trace]
     (reset! !trace nil)
     (when t0
       (when watchdog (try (js/clearTimeout watchdog) (catch :default _ nil)))
       (let [total (- (now) t0)
             acc-str (str/join " "
                               (for [[k v] (sort-by (comp str key) acc)]
                                 (str (name k) "=" (fmt (:ms v)) "ms/" (:n v) "x")))
             marks-str (str/join " "
                                 (map (fn [{:keys [label at ms]}]
                                        (str label "@" (fmt at)
                                             (when ms (str "/" (fmt ms) "ms"))))
                                      marks))]
         (log! (str (name (or kind :trace)) " " (or id "?")
                    " TOTAL " (fmt total) "ms"
                    ;; A SAMPLE TAKEN DURING A TURN IS NOT A CLEAN SWITCH: the
                    ;; transcript is re-rendered for every streamed delta, so the
                    ;; switch shares the main thread with the widget catching up.
                    ;; Saying so is the difference between "a switch costs
                    ;; 400 ms" and "a switch costs 400 ms while the model is
                    ;; talking" — two different claims, and only the second one
                    ;; is in the log.
                    (when streaming? " STREAMING")
                    (when (pos? (long (or renders 0)))
                      (str " renders=" renders))
                    (when reason (str " (" (name reason) ")"))
                    (when (seq waiting)
                      (str " WAITING " (str/join "," (map name waiting))))
                    (when (seq acc-str) (str " | " acc-str))
                    (when (seq marks-str) (str " | " marks-str)))))))
   nil))
