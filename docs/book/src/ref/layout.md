# What lives where

Every durable byte grog writes has a location. This is the map.

## Configuration

| File | Scope | Purpose |
|---|---|---|
| `grog-config/config/grog.edn` | machine | providers, models, MCP servers, overrides |
| `grog-config/config/secrets/` | machine | `llm.txt`, `api-keys.txt`, `mcp-<name>.txt`, `mcp-<name>.json` |
| `grog-config/config/projects/grog.edn` | per project | project overrides |
| `grog-config/config/skills/<name>.md` | shared skill | available to every project |
| `grog-config/config/procedures/<name>.edn` | shared procedure | available to every project |

## Per-project state

`~/grog-projects/<name>/`

| Path | Purpose |
|---|---|
| `SOUL.md` | the agent's identity for this project |
| `state/mem.db` | the associative memory store |
| `dialog/` | the dialog turns |
| `notes/` | files `project_search` can find |
| `skills/` | project-local skills |

## Test state

`GROG_STATE_DIR` redirects everything. The sandbox is `GROG_TEST_SANDBOX`; the
temp dir is per-process. **A test must never write into `~/grog-projects` or
`~/grog-config`** — that is what `scripts/test-sandbox-test.clj` exists to catch.

## Why the split

`grog-config` is the machine's configuration; `~/grog-projects` is the agent's
working state. Keeping them apart means you can back up, diff, or delete one
without touching the other, and it means a test that redirects `GROG_STATE_DIR`
cannot accidentally reach real credentials.