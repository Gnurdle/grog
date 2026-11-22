# Architecture and layout

## How grog runs

Everything runs on the client machine. grog is a desktop app; it starts its own
backend and the backend starts the tools:

```
grog                                  the desktop app
 └─ java -cp target/grog-spine.jar                  the backend ("the spine")
     ├─ eca                                           the agent loop
     └─ bash -lc "cd grog_mcp && java -cp \
                   grog_mcp/target/grog-mcp-<v>.jar \
                   clojure.main -m grog_mcp.main --server <id>"    ×N   the tool servers
```

**The spine stands alone, and the app is one client of it.** The tools act on the
machine they run on — that is the point of grog — so they belong next to the
files, in one long-lived process that owns them. That process is `grog-server`
("the spine"); the desktop app attaches to it and is only a view.

```bash
scripts/grog-server --daemon          # or --install-unit for systemd --user
```

It binds a **Unix-domain socket** (`$XDG_RUNTIME_DIR/grog-<user>.sock`, mode
0600, no token — the filesystem is the credential) and **TCP** on
`127.0.0.1:9640` by default (always token-authenticated; widen it explicitly with
`GROG_SERVER_BIND`), and publishes both — plus the token — in
`~/.config/grog/endpoints/default.json` (JSON, 0600), which is where a client
looks. So *"I'm connected or I'm not"* is the whole model: closing the window
detaches a client, it does not end a turn, and a session keeps running until it
is done.

The app still spawns a spine when nothing is listening (so a fresh install works
with no setup) — and remembers which spine it created, because only a spine it
spawned may be killed by it. `GROG_SPINE_NO_SPAWN=1` turns that fallback off for
service-only installs. See `doc/session-persistence.md` §6.

**More than one spine.** Each spine publishes into an endpoint DIRECTORY
(`~/.config/grog/endpoints/<name>.json`) carrying its role, labels and capacity, so
a bank of workers is discoverable rather than a set of ports you remember:

```bash
GROG_SPINE_NAME=bank-1 GROG_SPINE_ROLE=worker GROG_SPINE_LABELS=gitlab \
GROG_SERVER_PORT=9701 scripts/grog-server --daemon
```

and an ORCHESTRATOR (`grog.orchestrator`) is the front door that routes
requests across them — one Slack/web/CLI hop instead of one socket per surface per
spine. Sessions that nobody uses are auto-parked by the spine itself. See
`doc/agent-bank.md`.

**The client seam lives in the app's main process.** Finding the backend (or
spawning one when there is none), owning the transports and fanning events out to
the interface belongs there; the
interface itself is a pure view over IPC. A different transport or runtime is
therefore a one-file change.

**The interface is a single window with tabs.** A tab can be torn off into its
own window: because the main process owns the session registry, a second window
is another subscriber to the same session — one set of backend and tool
processes, not two. Dialogs for questions and approvals are raised only when
their tab is selected and the window is focused; otherwise the tab carries a
badge.

**A tab is a view; a session is a file.** A session's state (the conversation,
the model, trust, usage, the `tool_search`-loaded tool set) is written to
`~/grog-projects/<proj>/state/sessions/<uuid>.edn` at every turn end, and the
session id is a stable `<project>#<uuid>`. So a session can be **parked**
(unloaded from memory, record kept), **resumed** (loaded back, conversation
intact) or **destroyed** (the only removal) — closing a tab is a *detach*, not a
delete. The spine merges live sessions with the records on disk and derives each
one's state (`running` / `needs-input` / `parked` / `interrupted`), which the
GUI's Sessions dialog shows; `interrupted` means a turn was in flight when that
process died. Design and open questions: `doc/session-persistence.md`.

## Where things live

**The tree is FLAT today.** The split below (`core/ server/ clients/ mcps/`) is a
target that has NOT happened — do not go looking for those directories:

```
grog/
  deps.edn            ; thin: aliases only, no heavy deps at top level
                      ;   :run :build :eca-test :jline-native :native

  src/grog/           ; the engine + wiring, flat:
                      ;   chat.clj, client.clj        (THE client contract)
                      ;   client/loop.clj            (the live adapter over grog.agent)
                      ;   client/remote.clj
                      ;   agent/*.clj                (the loop: loop, transport, tools…)
                      ;   server.clj, server/main.clj (JSON-RPC: stdio + unix + TCP)
                      ;   endpoint.clj, registry.clj, session_store.clj, auto_park.clj
                      ;   config.clj, models.clj, providers.clj, projects.clj,
                      ;   secrets.clj, session.clj (locks), mcp_http.clj, …

  clients/
    web/              ; the desktop app (Electron + ClojureScript) — the only client

  grog_mcp/           ; the ONE tool-server bundle (:local/root over the servers)
  grog-*/             ; the individual servers (still runnable standalone)

  doc/
```

Each future client is an addition, never a fork.

## Rules

1. **The engine has zero UI and zero tool dependencies.** A client that adds a
   toolkit must not be able to drag the engine's dependency surface with it. The
   seam checks (the `:import` form test in `chat.clj`) enforce this.
2. **`grog.client` is the only door.** The backend implements it (local and
   remote adapters); every client consumes it. A new client is a new adapter
   plus a skin.
3. **Tools live with the tools.** The bundle stays inside `grog_mcp` (and the
   `grog-*` servers it depends on) because it needs those dependencies; the rest
   of the tree only supervises it.
4. **Per-client dependencies are declared in the client's own project**, so the
   engine cannot see an office or OCR library.
5. **The spine stands alone; the app is ONE client of it.** `scripts/grog-server`
   runs the backend on its own and publishes an endpoint. The app ATTACHES to a
   running spine and spawns one only as a fallback — and then only kills a spine
   it created itself (`GROG_SPINE_NO_SPAWN=1` disables even the fallback).

## Configuration, install and release

* **Config home is `~/.config/grog` on every platform** — one code path.
  `grog doctor` prints the resolved location.
* **Installs are per-user** (`%LOCALAPPDATA%\grog`, `~/.local/share/grog`). The
  installer owns the jars. (ECA used to be user-provided and version-pinned; grog
  no longer runs it.)
* **Secrets live in the OS secret store** (Secret Service / Credential Manager);
  the interface never sees them.
* **Release is one script.** `bb dist` produces the collective: the jars (which
  ride inside the app) plus the installer. grog ships as **one version**, taken
  from `VERSION` and stamped into the jars as `grog-version.edn`. All updates
  are manual.
* **`grog doctor` is the guard rail**: dependency probing, config solvency with
  provenance, and version-mismatch reporting.

## Output limits

grog does not set an output-token limit for the agent loop; that is ECA's
setting. grog's own direct OpenAI-compatible client (used by the command-line
chat) honours `:llm :max-tokens`, but the desktop app's path does not use it.
