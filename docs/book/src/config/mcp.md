# The MCP bundle

The tools the agent can call are served by a **consolidated MCP bundle** in
`grog_mcp/`. It is a build/assembly that registers every server's tools on a
**single JVM** (one `McpServer`, one classpath, one process).

## How it is assembled

`grog_mcp/deps.edn` depends on each `grog-*` source tree directly with
`:local/root`, so the bundle always compiles against the **live** sources — no
vendored copy, no sync step. The individual `grog-*` trees stay canonical and
standalone; you can still run any one of them in isolation.

## Building and running

```bash
# Uberjar
clojure -T:build uber
# -> grog_mcp/target/grog-mcp-<version>.jar

# Run ALL tools (the consolidated bundle)
java -cp target/grog-mcp-<v>.jar clojure.main -m grog_mcp.main

# Run ONE server in isolation
java -cp target/grog-mcp-<v>.jar clojure.main -m grog_mcp.main --server grog-fetch
```

The model sees a server's tools prefixed by its id, e.g.
`grog-mcp__odoo_search_read`.

## What is registered

`grog_mcp/src/grog_mcp/main.clj` holds the registry — a map of server id to
`{:name :version :tools}`. As of this writing it registers **13 servers** and
**~110 tools**:

| Server | Tools | Domain |
|---|---|---|
| grog-babashka | 1 | sandboxed Clojure execution |
| grog-search | 1 | Brave web search |
| grog-fetch | 1 | URL → readable text |
| grog-rss | 1 | RSS/Atom feeds |
| grog-project-search | 1 | project notes + dialog recall |
| grog-office | 10 | .docx structured editing |
| grog-imaging | 11 | PDF / OCR / computer vision |
| grog-odoo | 5 | Odoo records (read-only) |
| grog-imap | 13 | email (IMAP) |
| grog-gitlab | 27 | GitLab REST |
| grog-homeassistant | 11 | Home Assistant |
| grog-alpaca | 12 | stocks + options (Alpaca) |
| grog-memory | 16 | associative KV store (SQLite) |

> **This table is generated, not hand-maintained.** Run
> `scripts/refresh-docs` (see below) to regenerate it from the live source. If
> you add a server or a tool, the table updates itself.

## Keeping the docs honest

Documentation drifts when it is hand-copied from source. Two scripts prevent
that:

- **`scripts/refresh-docs`** regenerates the MCP server catalog (and the
  `grog.edn.example` secret-account list) from the live source trees and the
  bundle registry. Run it after adding/removing a server or tool.
- **`scripts/build-docs`** builds this book with mdbook.

The catalog in [MCP server catalog](../ref/mcp-catalog.md) is the generated
output; do not edit it by hand.