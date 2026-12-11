# Grog Internals

How grog is wired together. For configuration and usage see `README.md` and
`USERS-GUIDE.md`; for the MCP tool surface see `mcp-servers.md`.

## Architecture: grog runs its own loop

grog implements **its own agentic loop** — `grog.agent.loop` (`src/grog/agent/`),
driven by the `grog.client.loop` adapter. The spine (`grog.server`) owns it along
with the sessions, the tool servers, the project locks and the API keys, and the
desktop app is **one client** of the spine.

> **ECA is legacy.** `src/grog/eca.clj` and `src/grog/client/local.clj` were
> deleted; the DSML tool-call recovery was ported into `grog.agent.dsml`. Some
> `grog.edn` keys (`:eca …`) survive as a fallback with no live consumer.

## The spine

`scripts/grog-server` runs the backend on its own: NDJSON JSON-RPC over a
**Unix-domain socket** (`$XDG_RUNTIME_DIR/grog-<user>.sock`, mode 0600 — the
filesystem is the credential) and **TCP** on `127.0.0.1:9640` (always
token-authenticated). It publishes both plus the token in
`~/.config/grog/endpoints/default.json` (JSON, 0600 — `grog.endpoint`), which is
how a client finds it without guessing a port. A bank of spines publishes into
the endpoint *directory* (`grog.registry`). Ownership rule: a client detaches
always and kills only a spine **it** spawned.

### A stale client is REFUSED, never served

The two halves ship separately, so their protocol is an explicit number
(`grog.wire/protocol-version`). Every request declares it beside the auth token;
every response echoes it. A mismatch — missing (any UI built before this),
older, **or newer** — gets JSON-RPC error **-32002**, and nothing else is
served. The desktop client shows a blocking sheet naming which half is stale and
the one command that fixes it (`bb dist`); it does **not** offer a retry,
because a protocol mismatch never recovers on its own.

That refusal exists because the alternative is worse than an outage: a
mismatched pair **answers everything and means something else** — a per-session
model pick rendered as a global one, a resumed tab painted blank over a full
conversation. Refusing to serve is the honest failure.

`scripts/wire-version-test.clj` reads that number out of every declaration
(Clojure + both JS clients), fails if they disagree, then proves the refusal
against a real spine; `scripts/wire-main-test.js` checks the Electron half;
`scripts/wire-two-way-proof.clj` re-proves both directions against a genuinely
stale binary. **Bump the number only for a change a client would MISREAD** — a
renamed/removed field, a changed meaning, a new required argument. Purely
additive keys must not bump it, or the check becomes noise and gets ignored.

## Sessions park

A session's conversation, model, trust and usage are written to
`~/grog-projects/<project>/state/sessions/<uuid>.edn` at every turn end
(`grog.session-store`), with a stable id `<project>#<uuid>`. `close` is a
**detach** (record stays), `park` unloads from memory, `destroy` is the only
removal. The state the UI sees is **derived at read time** (`running` /
`needs-input` / `parked` / `interrupted` — the last means a turn was in flight
when the process died). Idle sessions are auto-parked by `grog.auto-park` (a
daemon thread in the spine; `:sessions {:auto-park-idle-ms :auto-park-grace-ms}`,
0 disables). `grog.orchestrator` is the routing core for a bank; it has no `-main`
yet. Design: `doc/session-persistence.md`, `doc/agent-bank.md`.

## Workspace model

The agent's workspace (`workspaceFolders`) is the **active project's directory**;
falling back to the repo root (`grog.config/repo-root` → `grog.home` / `GROG_HOME`
/ cwd) when no project is active. The shell runs in the same place. There is no
workspace-root containment layer; tool paths are taken **as given**.

## Memory

`grog-memory` is a **Clojure** associative `assoc_*` store, served by the
`grog-mcp` bundle (`--server grog-memory`). Its durable form is a **text
snapshot** (`mem.edn`, see `src/grog/kv_store.clj`) — human-readable, diffable,
mergeable, git-friendly — NOT a SQLite binary. The default store's path comes
from the **file config**, not env; grog writes that file to point at the
**active project's** store, giving per-project isolation. On first use a legacy
`state/mem.db` is exported into that snapshot, verified, then renamed
`mem.db.deprecated` — never deleted. The CLI (`src/grog/assoc_memory.clj`) and
the bundle (`grog_mcp/src/grog_mcp/memory.clj`) share the SAME `grog.kv-store`
through `:local/root`, so one snapshot, one format. The server exposes **16**
`assoc_*` tools. The Python `grog-memory/` server has been removed.

## Language split

- imaging — JVM Clojure
- memory — JVM Clojure (SQLite via JDBC)
- odoo — JVM Clojure

## MCP servers

Each server is a self-contained **stdio** MCP server; the full per-server,
per-tool inventory is in [`mcp-servers.md`](mcp-servers.md).

- **MCP SDK gotcha:** the SDK passes tool `arguments` as a `java.util.Map`, so
  `map?` returns false — argument parsing must handle `java.util.Map` / Jackson
  nodes.
- The `grog_mcp/` bundle registers all of the servers' tools on a single JVM
  (one `McpServer`, one classpath, one process). It depends on the sibling
  projects directly via `:local/root` in `grog_mcp/deps.edn`, so the classpath
  always points at the live `grog-*/src` trees — no vendored copy, no sync step.

## MCP wiring

`grog.eca-config/grog-mcp-servers` builds the spec for a **single** `grog-mcp`
child (the bundle, one JVM, all servers), and `grog.agent.mcp` spawns it. The
generated `~/.config/grog/eca-config.generated.json` — which still starts from
`~/.config/eca/config.json`, merges the `mcpServers` block + tool-approval
allowlist + `defaultModel` — is now only an artifact for **external** MCP hosts;
nothing in grog launches ECA. The model sees tools as `grog-mcp__<tool>`.

## GUI

- Approval dialog options: **Approve / Approve tool / Reject / YOLO** (YOLO
  approves and turns trust on; Approve tool adds the bare tool name to
  `approved-tools.edn`).
- **`/clear`** and the Clear button wipe the transcript **and** reset YOLO off.
- **Sessions dialog** (`Ctrl+Shift+S`): every session the spine knows, live and
  parked, worst-first, with open/resume · park · ✕ (✕ asks first).
- **Logging is per-instance**: the Electron client main process writes its own
  `<base>.<pid>.log` (`~/grog.<pid>.log` on Linux,
  `%USERPROFILE%\grog.<pid>.log` on Windows) so concurrent instances never
  interleave. `<base>` is `$GROG_LOG` else `~/grog`; on startup the oldest
  instance logs are pruned, keeping `GROG_UI_LOG_KEEP` (default 5). The client
  tees its own messages and the backend's `stdout`/`stderr` into the file — no
  shell redirection, no rotation scripts. See `clients/web/src/main/log.js`.

## Invariant: the chat log is never standing context

The project's `dialog/thread.edn` must never be embedded as standing context.
`grog.projects/load-context` excludes it via `context-text-file?` /
`chat-log-filename` (the project's `notes/` context is unaffected), and
`read-text-file` caps individual context files at `max-context-file-bytes`
(256 KB) as defense-in-depth. Bounded dialog replay happens only where intended,
via `grog.project-dialog/thread-as-system-appendix`.

A `.edn` chat log treated as ordinary context text would be re-embedded on every
prompt and grow without bound: `grog.eca-config/project-rules-file` embeds
`load-context` into the ECA rules file and `grog.chat-context` embeds it as a
system message, so each prompt would carry the entire history in addition to the
live conversation, and the model's quoting of that history would be appended
back and re-embedded even larger next turn.
