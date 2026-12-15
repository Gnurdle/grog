# Persistent state

What grog keeps on disk, and why it is arranged this way.

## Two roots

**`GROG_CONFIG_DIR`** (`~/grog-config`) — the machine's configuration. Providers,
models, MCP servers, secrets, shared skills and procedures, per-project
`grog.edn` overrides.

**`GROG_STATE_DIR`** (`~/grog-projects`) — the agent's working state. Per
project: `SOUL.md`, `state/mem.db`, `dialog/`, `notes/`, `skills/`.

`GROG_STATE_DIR` is the one to redirect in tests. Pointing it at a temp dir is
what makes a test able to run a whole turn without touching real memory.

## Why the split

A test that can only write into a temp dir cannot corrupt a real store. That is
not a nicety: twice a test wrote into `~/grog-projects` — once a re-exec child
that recomputed its own temp dir, once two tests calling `run-procedure` with no
active project set. `scripts/test-sandbox-test.clj` now scans every real store
after the suite and fails if anything was written.

## Memory

The default `assoc_*` store is the active project's `state/mem.db`. The `global`
store follows you between projects. Namespaces in use: `grog-jobs`, `grog-diag`,
`grog-pending-calls`.

## Dialog

Turns live under `<project>/dialog/`. The spine owns them; clients read them
through the frame. Nothing else writes there.