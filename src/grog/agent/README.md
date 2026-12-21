# grog's own agent loop

**Status: this IS the engine.** What began as a 2026-10-14 spike is now what a
grog session runs: `grog.client.loop` is the adapter over `grog.agent.loop`, and
the spine installs it at startup (`grog.server`). **ECA is a legacy fallback** —
`src/grog/eca.clj` and `src/grog/client/local.clj` were deleted, and the DSML
tool-call recovery was ported in here (`dsml.clj`). The sections below the design
notes are dated measurements from the spike; keep them as history.

What the namespace covers: **transport** (one OpenAI-compatible streaming call),
**loop** (messages → completion → tool calls → results), **MCP client** (spawn
grog's tool-server bundle, list tools, call them), **the coding tools** the loop
hands the model, plus **budget/compaction**, **tool search** (lazy loading),
**DSML/JSON tool-call recovery** and **session persistence**.

## Run it

```sh
# against grog's configured model (key comes from grog's own secret lookup)
clojure -M -m grog.agent.main --prompt "…" --cwd /d/gni/grog

# no key, no cost, local:
clojure -M -m grog.agent.main --url http://localhost:11434/v1 --model qwen3:8b \
  --prompt "list src/grog/agent and read the longest file" --cwd /d/gni/grog

# local tools only, no MCP process:
clojure -M -m grog.agent.main --prompt "…" --no-mcp
```

Flags: `--prompt` (required) · `--url` `--model` `--key` · `--cwd` ·
`--max-steps` · `--no-mcp` · `--quiet` · `--system FILE`.

## Context request dumps

Set `GROG_CONTEXT_DEBUG=1` to write every actual model request to
`<project>/context-debug/context-0001.json`, `context-0002.json`, and so on.
The files contain the exact JSON body sent to the provider, including compacted
messages and tool schemas, but not HTTP headers or API keys. Only the newest
100 files are kept; older dumps are deleted as new ones are written. Values
`true`, `yes`, and `on` also enable the flag case-insensitively. The dumps can
contain sensitive conversation and tool output, so enable them deliberately.

## Files

| File | What |
|---|---|
| `transport.clj` | one streaming chat call: SSE parsing, tool-call deltas accumulated by index, reasoning passthrough, usage. `:post` is injectable → a canned SSE stream can drive the whole loop with no network (the eval fixture seam). |
| `mcp.clj` | MCP over stdio: spawn (using grog's OWN spec from `grog.eca-config/grog-mcp-servers`, so the jar/source choice and every per-server env stay in one place), handshake, `tools/list` (paged), `tools/call`. Refuses a string `inputSchema` by name. |
| `tools.clj` | `read_file` `write_file` `edit_file` `list_dir` `grep` `shell`. Schemas out, `{:text :error?}` back, explicit truncation markers. |
| `loop.clj` | the turn loop; emits grog's own segment kinds (`:answer` `:thinking` `:tool` `:usage`) so the client wire protocol is a translation, not a redesign. |
| `main.clj` | the CLI. |
| `dsml.clj` | DSML tool-call recovery (ported from the ECA fork). |
| `tool_search.clj` | lazy tool loading: keep most schemas deferred, surface them by search. |
| `context.clj` | budget, distillation and overflow recovery. |
| `json_tool.clj` | free-text/JSON tool-call recovery. |

## The one design decision to keep

**`edit_file` verifies itself.** It re-reads the file after writing and reports
`verified: true` with a diff, or a hard failure carrying what is actually there.
An edit tool that says "Successfully replaced content" and changes nothing is a
failure this project already paid for
(`mistake.2026-10-14T11:41:11Z.eca-edit-file-silent-noop`), and the fix is not
discipline — it is making the lie inexpressible. A write that does not land is
*catchable*: `write_file` against `/dev/null` reports the mismatch instead of a
byte count.

## Every "not built" item from the spike has since shipped

The list that used to live here (client integration, approvals/questions/trust,
per-session state and cancel, subagents, budget and compaction, images as model
input, evals) is now **all built**. Kept as a checklist with where each landed:

| Was "not built" | Now |
|---|---|
| Client integration | the spine's engine: `grog.client.loop` + `grog.server` |
| Approvals / questions / trust | `:approve` gate (`loop.clj`) + `ask_user` (`tools.clj`); bridged to the wire in `client/loop.clj` (`!approvals`, `approve!`, `answer!`) |
| Per-session state, cancel | `client/loop.clj` passes `:cancel` / `:steer`; the transport polls the flag per SSE line AND runs a watchdog that closes the live response when the stream is quiet, so Stop interrupts mid-completion (`agent/transport.clj`, pinned by `scripts/cancel-test.clj`); sessions persist via `grog.session-store` |
| Subagents | `spawn_agent` (`tools.clj`) + a child `run-turn!` (`client/loop.clj`) |
| Budget and compaction | `compact-messages`, distill-and-retry, budget derived from the endpoint window |
| Images as model input | a tool-produced image rides as a `user` message with an `image_url` block |
| Evals | `scripts/eval.clj` + `evals/cases/*.edn`, run in CI |

Still genuinely open, for the honest list: **multi-provider quirks** (only the
OpenAI-compatible shape is implemented — the dialects in `providers.edn` that
differ are where bugs would live) and **tool-call streaming** (execution is
sequential per step; see `improvements/README.md` #23).

## What it proved (2026-10-14, measured)

| Run | What | Result |
|---|---|---|
| MCP client alone (`scripts/agent-loop-test.clj`) | handshake, `tools/list`, one store round-trip against grog's real server | **59 tools**, every `inputSchema` a JSON object; `assoc_store` → `assoc_get` returned the value |
| live, local model (ollama `qwen3.5:4b`), local tools only | write a file, read it back | `:done` in **3 steps / 8.7 s**; the write reported *verified by reading it back* |
| live, grog's configured model, **59 MCP tools + 6 local** | write + verify a file, store + fetch a memory key | `:done` in **3 steps / 7.9 s / $0.0052**; the model issued two tool calls in parallel |

Prompt tokens are the number to note: with 65 tool schemas attached, **8 611 of the
8 611-token prompt was schema and conversation** (8 384 cached). That is the
measurable case for lazy tool loading — ECA's `:mcpToolSearch`, or a routing layer
here — i.e. the Q2 argument with a number attached.

Verified afterwards, from outside the loop: the file on disk contains what the loop
claimed, and the memory key reads back through a **different** MCP client (the
agent's own toolbelt) — a round trip across two clients, not a self-report.

Four bugs were found by *running* it, none by compilation: JSON string keys vs
keyword destructuring twice (tool arguments, then the MCP spec), a missing paren,
and a `dispatch!` branch that returned nil for every local tool whenever an MCP
connection was attached. The last is the instructive one — the model noticed the
blank results, said so, and **refused to claim the write had succeeded**, which is
exactly what honest tools are supposed to buy.
