# Sessions that park: headless, resumable, and visible

**Status:** 2026-11-05 — the spine and the GUI halves are in, and the spine now
STANDS ALONE (§6 is resolved: it is no longer the GUI window's child).

**The ask, in the words it came in:** *"I get into a state where I have tabs open
for a long amount of time, and that has proved useful. Slow running, ongoing
things that want to keep in context, and do little drive-bys to iterate. What
exactly is the 'state' retained by that tab, and could it be serialized and
restored without having the tab open the entire time? And from that, why can't
these just be managed headlessly? IOW I'm connected or I'm not; I have a prompt
running, or I don't — why do I need to 'hold' it on the desktop via the UI? ...
these agents would come/go on request and park themselves for future use unless
explicitly cleared or destroyed."*

That is the whole design: **a tab is a view; a session is a file.** Once that is
true, "headless" is not a separate product — it is what a parked session already
is.

---

## 1. What a tab's state actually was

Four buckets, and only one of them was hard:

| bucket | what | serializable? |
|---|---|---|
| the conversation | `!messages` — a vector of `{:role :content …}` maps (`grog.client.loop`) | **yes**, it is already plain data the loop builds literally |
| the observability half | `grog.chat/make-state` — model, trust, usage, status, chat-id | **yes**, atoms of EDN-able scalars; `chat/snapshot` already dereferences them |
| the plumbing | the `LinkedBlockingQueue`, the worker `Thread`, the MCP transport, the approval/question `promise`s | **no**, and correctly so — a parked session has none of it |
| client-only | the renderer's `:transcript`, drafts, pasted attachments | no (drafts are not worth restoring; the transcript is rebuilt, §4) |

So the "expensive" state — the thing a tab was being held open to preserve — was
the cheapest part to write down. What was hard was that **nothing owned it**:
the record did not exist, `close` destroyed the session, the id named an *open*
rather than a *session*, and the spine died with the window.

## 2. The record

`grog.session-store`, at
`~/grog-projects/<project>/state/sessions/<uuid>.edn` — one file per session,
inside the project it belongs to, beside that project's other state (`mem.db`,
`jobs/`, `dialog/`).

```clojure
{:schema 1
 :id "my-project#3e940b2f-…"   ; STABLE: <project>#<uuid>
 :project "my-project"
 :pid 12345 :host "caney"      ; who wrote it — see §3
 :grog-version "0.4.3"
 :created-at … :updated-at …
 :status :parked               ; a CLAIM, checked at read time
 :pending nil                  ; :question / :approval when it stopped to ask
 :turns 3
 :last-user "which files are in the rpms dir?"   ; the list's one-line memory
 :last-assistant "three: a, b, c"
 :model … :model-label … :provider … :url …
 :trust false
 :usage {:session-tokens 4321 :session-cost "0.0123"}
 :chat-id "…"
 :messages [ … ]               ; THE conversation — what makes this worth doing
 :loaded-tools ["mcp__read_file" …]
 :elided? false}               ; true when big payloads were dropped (§2.1)
```

Written **at turn end** (in `finally`, so a turn that *failed* is still
resumable — losing the conversation because the last turn errored is the worst
moment to lose it), atomically (temp + `ATOMIC_MOVE`), so a reader never sees a
half-written record and a crash leaves the previous one intact.

The **file name is the UUID alone** because project names are not file names:
`Joe's Diner`, `ECO260036 Empire Composite Encoder`.

### 2.1 The size guard

Past 1.5 MB, oversized string payloads (a pasted screenshot is megabytes of
base64) are replaced with `<elided N chars>`, and the record says `:elided? true`
so the UI can admit it. Everything structural survives, in order. The trade is
stated in the code and repeated here: **a session that cannot be reopened is
worse than one that lost a picture.**

## 3. A record is a claim, not a fact

`:status "running"` in a file means *"a turn was in flight when this was
written"*. The writer may have been killed a week ago. Reporting that as "running"
is the same class of lie as a status bar stuck on "streaming" — so the state the
UI sees is **derived at read time** (`session-store/observed-state`):

| shown | meaning |
|---|---|
| `running` | a turn is in flight **and the process that wrote the record is still alive** (same recycled-pid test as the project lock — `grog.session/pid-alive-at?`) |
| `needs-input` | it stopped and asked something (a question or an approval) |
| `parked` | nothing running, ready for your next prompt |
| `interrupted` | **a turn was in flight when that process went away** |

`interrupted` is the row a user cannot get from anywhere else: it is how you find
out your turn died while you were in another project. It is also why an in-memory
session in *this* spine beats the file — the caller passes `live?`.

## 4. Lifecycle

```
open ──► persist (immediately)  ──►  prompt ──► turn ──► persist (turn end)
                          │                                        │
                          ├── close  = DETACH: record stays ◄───────┘
                          │      (was: a quiet destroy that leaked the worker thread)
                          ├── park   = unload from memory; record stays
                          │      refused while running/needs-input, and the refusal is SHOWN
                          └── destroy = stop, detach, DELETE the record  ← the only removal
```

Two properties worth naming:

- **`open` reuses, it does not fork.** The id was `project#nanoTime` (an *open*),
  so a reconnect got a fresh, empty conversation and the server had to dedupe by
  project name to hide it. Now `open` on a live project returns the session that
  exists (`:reused? true`), and the id is stable.
- **Nothing is destroyed by accident.** A park is undoable (resume), a close is
  undoable (resume), and `destroy` is the only irreversible call — so it is the
  only one the GUI asks about.

### 4.1 Backgrounding: close the tab, keep the turn

Closing a tab is a DETACH. Two things had to become true for that to mean
"background it and come back later" rather than "and after an hour it is gone":

- **A detach writes the record**, always, before anything else. It used to be
  written only at TURN END, so closing a tab mid-turn left whatever an earlier
  turn wrote — the turn you had just paid for was not in the file. `persist!`
  records `:running` when a turn is in flight, and `observed-state` derives
  `:interrupted` for a record whose writer is gone, so a mid-turn record
  resumes rather than becoming a tombstone.
- **A session with work in flight is never parked, and stays stoppable.** The
  reaper's `parkable?` and the park seam both refuse a session whose queue has
  a prompt in it — `:running?` only becomes true once the worker has TAKEN the
  prompt off the queue, so between a send and the start a busy session reports
  itself `:parked` and idle, and a tick in that window unloaded the session the
  user had just asked to work. Detaching a tab lands in exactly that window:
  the client unwatches and sends in the same breath.

  So `close` on a session with work in flight keeps it IN the registry. That is
  what makes it findable (the sessions list) and stoppable (`stop`) — dropping
  it would leave a turn running that nothing can reach or call off, which is
  worse than killing it. When the turn ends the session is idle and unwatched,
  so the ordinary clock reaps it to its record and `resume` brings it back.

A detach also does NOT kill the MCP child while a turn is running: it used to
stop it unconditionally, which destroyed the tool server the turn was talking
to. A stop, a destroy and a shutdown still end everything at once — that is the
other word, and a child kept alive for a turn nobody wants is a leak.

**An approval or a question asked while you were away is not lost, but it is
not visible either.** Both are blocking waits with a 10-minute timeout, and
both now write `:needs-input` to the record AT THE ASK, so re-attaching a tab
sees that a tool call or a question is waiting and can answer it (the renderer
re-reads `:pending-approval` / `:pending-question` from the snapshot). What is
NOT built: an out-of-window notice, so a background turn that asks something
waits on a clock you cannot see. (There is a tray, but only while this window
is DETACHED from the spine — it offers reattach and close-the-spine; it is not
a badge for a pending question.)

**This is the one part of "reconnect later" that is still short of the ask**,
and it should be read as the boundary rather than a footnote. Everything else —
the turn surviving your absence, the answer being on disk, a later client
running another turn on it, the session surviving being unloaded, a client
attaching MID-TURN and getting the rest of the stream — is measured end to end
by `scripts/detach-reconnect-test.clj` against a real spine. A detached turn
that stops to ask a human has ten minutes and no way to tell you it is waiting.

## 5. The GUI: seeing the states

**Sessions** dialog — the **sessions** glyph at the top of the Projects rail, or `Ctrl+Shift+S`. It lists every
session **the spine knows**, live and parked, with the four states above, sorted
worst-first (needs-you, interrupted, running, parked) because a list sorted by
date buries the one row that wants you under twelve that do not.

Each row: state dot, project, the last thing **you** said, how long ago, model,
message count, YOLO flag — and `open` / `resume`, `park`, `✕` (which asks
`delete? yes / no` before it does anything).

Two smaller things that turned out to matter:

- **Replay-on-join.** The spine's event stream is live and has no backlog, so a
  resumed tab would have opened *blank* and read as "it forgot everything" — the
  worst possible failure mode for a restore feature. The renderer now asks for
  the stored conversation (`history` RPC) and paints it, marked
  `— resumed: N message(s) from this session's saved conversation —`. It only
  ever fills an **empty** transcript: a late replay must never rewind a tab that
  already has live output. (`system` and orphaned `tool` rows are dropped;
  the mapping is lossy the same way a park is — what was *said*, not the tool
  calls that produced it.)
- **Tab dots** keep their five states. A turn that finishes in a tab you are not
  looking at flags it (`:your-turn?`); when the session list lands, that flag is
  the *client-side* rendering of the same `needs-input`/`parked` distinction the
  spine now owns.

## 6. The spine stands alone

**Resolved 2026-11-05.** The requirement was blunt: *"the spine needs to be
decoupled from the GUI window. The spine has to stand alone."* Before this it did
not, in three specific ways.

### 6.1 What was actually wrong

1. **No way to find it.** Daemon mode existed (`GROG_SERVER_DAEMON=1`) but the
   only discovery was a hard-coded TCP port, so a client could not tell *which*
   spine was on it, or on which of the transports.
2. **No way to trust it.** `server-bind` defaulted to `0.0.0.0` with, in its own
   words, *"no auth"*. A standing spine holds API keys and a shell — that default
   is not defensible once the process is long-lived.
3. **No client that would use one.** The Electron main process spawned the spine
   as a child, unconditionally, and killed the whole process group on window
   close. So `the spine` and `the window` had the same lifetime by construction.

### 6.2 What is there now

**One rendezvous, published, in JSON** — `grog.endpoint`, file
`~/.config/grog/endpoints/default.json`, mode 0600:

```json
{"socket": "/run/user/1000/grog-chopper.sock",
 "host": "127.0.0.1", "port": 9640,
 "token": "…base64url 256-bit…",
 "pid": 12345, "daemon?": true, "grog-version": "0.4.3"}
```

It is **JSON, not EDN**, because its readers are not Clojure: the Electron main
process reads it with `JSON.parse`. The first version wrote EDN (the obvious
thing in a Clojure program) and the two halves of the same product could not read
each other's file — caught by `scripts/electron-smoke-attach.js` on its first run.
`read-rendezvous` still accepts EDN so a client mid-upgrade finds an older spine.

**Two transports, one hub:**
- **Unix-domain socket** (`$XDG_RUNTIME_DIR/grog-<user>.sock`, mode 0600) — the
  local client's path. **No token**: the filesystem is the credential. This is
  the transport the ns docstring had promised since it was written and had never
  implemented (every bind went through `InetSocketAddress`).
- **TCP** (`127.0.0.1:9640` by default) — other machines, and Windows. **Always
  token-authenticated**: the token rides on the JSON-RPC frame (`:token`), checked
  in `handle-request` so every method — present and future — is covered by
  construction, compared with `MessageDigest/isEqual`. An unauthenticated request
  is refused with an error that says how to get the token.

**The client ladder** (`clients/web/src/main/main.js`): published endpoint →
well-known socket path → *spawn as a child* (and remember that we own it).
`GROG_SPINE_NO_SPAWN=1` makes step 3 an error instead — the "there is a service,
the GUI is only a view" mode. And the ownership rule, which is the whole point:

> `shutdown` detaches always, and **kills only a spine this client spawned**.
> A spine we attached to is somebody else's — a systemd unit, another window,
> another machine — and killing it would end sessions we never owned.

**A client-owned spine now binds the Unix socket too** (just not TCP): that is
what lets a second window attach to the spine the first one spawned instead of
starting a twin that would fight it for the project locks and the tool ports.

### 6.3 Running it

```bash
scripts/grog-server                  # foreground
scripts/grog-server --daemon         # background; logs to $XDG_STATE_HOME/grog/spine.log
scripts/grog-server --status         # is one up, and where?
scripts/grog-server --stop
scripts/grog-server --install-unit   # systemd --user unit, enabled now and at login
```

The desktop app then just attaches. `systemctl --user status grog-server`, or
`journalctl --user -u grog-server -f`, and the app is a window onto it.

### 6.3.1 Seeing a detached turn without looking for it

The **project picker** (`+`, or `Ctrl+T`) reports what each project is *doing*,
not just that it exists. A projection of the spine's session list, one row per
project, most urgent first:

| chip | meaning | colour |
|---|---|---|
| `⚠ waiting on you` | a turn stopped to ask — an approval or a question, on a 10-minute clock | amber |
| `● background` | **live, and nobody is watching** — a turn still running for a tab that was closed | emerald |
| `● running` | live, and a tab (in any window) is watching it | sky |
| `live` / `parked` | present, nothing in flight | sky / slate |

`● background` is the one the **client cannot compute for itself**: it only sees
its own tabs, so a turn running for a tab closed in another window — or never
open in this one — looks like an idle project from here. So the spine reports
`:live?` and `:watchers` on every session row, and `live?` + `watchers 0` is
exactly detached. A parked session also reports `watchers 0`, which is why
`:live?` has to come with it — otherwise "still working" and "put away" would
look identical.

The list is ordered **most recently used first**, by the newest `:updated-at`
across each project's sessions — the spine stamps that on every turn and every
detach, so it moves when you *work* in a project rather than when you glance at
it. A project with no sessions at all has no timestamp and sorts **last**: an
empty directory you made once is not "recent", and floating it to the top would
push down the project you were in five minutes ago.

### 6.4 Still open

1. ~~Idle auto-park~~ — **DONE** (`grog.auto-park`, `:sessions` in grog.edn). See
   `doc/agent-bank.md` §3: a session idle past `:auto-park-idle-ms` (1h default,
   `0` disables) is unloaded with its record kept, and it will not park a session
   that is running, waiting on a human, or has a client attached inside the grace.
2. **Turn-in-flight persistence.** A 40-minute turn persists only at its end,
   so `interrupted` is currently a tombstone rather than a resumable state.
   Improvement #3 in `improvements/README.md` (the loop as a state machine) is
   the enabler.
3. **`approve-tool`'s whitelist is still process-wide**, so a resumed session
   does not get its approved-tool set back.
4. **Windows** gets no Unix socket (no such thing there), so a Windows client is
   TCP-only and therefore token-only. `endpoint/write-rendezvous!` already
   publishes the token for exactly that case; the client reads it from the same
   file. Untested on Windows in this change — `scripts/electron-smoke-attach.js`
   is the harness to run there.
5. **A second machine** needs `GROG_SERVER_BIND` widened plus a token chosen by
   the user (`GROG_SERVER_TOKEN`); a shared secret is not a great story and TLS
   is absent. Fine over SSH port-forwarding, which is the honest recommendation.

## 7. Where it is pinned

| what | how |
|---|---|
| the record round-trips: conversation, model, trust, usage, loaded tools | `scripts/session-store-test.clj` |
| a `running` claim from a dead pid reads **interrupted**; ids are project-safe; the size guard keeps structure and drops payload | same |
| detach keeps, destroy removes, `open` reuses, resume reloads the message list | `scripts/session-park-test.clj` (drives the real adapter) |
| a detach WRITES the record (so a mid-turn close is resumable), and a queued prompt is never parked — by the policy or by the seam | `scripts/background-tab-test.clj` (drives the real adapter) |
| **the whole loop closes**: a real spine + a slow fake model, a client whose SOCKET DISAPPEARS mid-turn, the turn finishing with nobody attached, a LATER client finding the answer on disk, running another turn on it, surviving being unloaded to its file, and receiving the REST of the stream when it attaches MID-TURN | `scripts/detach-reconnect-test.clj` |
| the dialog loads from the spine, all four states, park refusal shown, destroy asks, replay-on-join does not rewind | `clients/web/test/grog_web/renderer_test.cljs` (`npm run test:renderer`) |
| **the picker says a project has work running with nobody watching**, and orders by most-recently-used | same (`the project picker shows background work`) |
| `:watchers` is the spine's own answer: watched = 1, unwatched-but-live = 0 (**background**), parked = 0 *and not live* | `scripts/detach-reconnect-test.clj` §9 |
| a standalone daemon publishes an endpoint, outlives the client that created a session, refuses unauthenticated TCP, and un-publishes on stop | `scripts/spine-standalone-test.clj` |
| the real Electron client ATTACHES to a standing spine instead of spawning a twin, and a closed window kills nothing | `scripts/electron-smoke-attach.js` |

All wired into `.gitlab-ci.yml`'s offline JS/spine steps.