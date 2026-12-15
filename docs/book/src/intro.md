# What grog is

grog is a **Clojure agent runtime**. It runs a language-model agent loop, gives
that loop a set of tools, and presents the whole thing through a UI. It is
*not* a chat wrapper around a single API call — it is a small runtime with
configuration, secrets, projects, memory, scheduling, and a plugin surface.

The runtime is organized around three things:

| Piece | What it is | Lives in |
|---|---|---|
| **The spine** | The agent loop: turns, tool dispatch, memory, scheduling, config | `grog/src/grog/client.clj` and its namespaces |
| **The MCP bundle** | The tools the agent can call, served over stdio MCP | `grog_mcp/` (one JVM, ~110 tools) |
| **The UI** | How you talk to the agent — a web app and a desktop client | `grog-client/`, `grog-ui/` |

## The shape of a grog install

```
~/.config/grog/            <- the config home (override with GROG_CONFIG_HOME)
  grog.edn                 <- your configuration (the only file you must edit)
  *.example                <- optional config examples (odoo, imap, gitlab, ...)
  projects/<name>/         <- each project's workspace (SOUL.md, notes/, ...)
  sessions/<proj>.json     <- per-session MCP wiring (generated, do not edit)
  ...                      <- memory DBs, approved-tools, endpoint
```

Secret **values** are not in that folder — they live in the OS keyring. Moving
to a new machine is "copy one folder, set one env var."

## Reading order

If you are new, read [Quick start](quickstart.md) then
[The first run](first-run.md). If you are configuring an existing install, go
straight to [Configuration](config/where.md). If you want to understand how the
system is put together, [The spine/UI split](ui/spine.md) is the key chapter.