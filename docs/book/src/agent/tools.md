# Tools & tool-search

Grog has two kinds of tool.

**In-process** tools are defined in `src/grog/agent/tools.clj` and always
available: `task`, `ask_user`, `spawn_agent`, `chron`, `procedure`, `skill`,
the `assoc_*` memory family, and the MCP admin tools.

**MCP servers** are separate processes registered in
`grog_mcp/src/grog_mcp/main.clj`. See the [MCP server catalog](../ref/mcp-catalog.md)
for the full list.

## Tool-search, and why it exists

With 13 servers and ~110 tools, putting every schema in the prompt would crowd
out the conversation. So most MCP tools are **deferred**: the model sees a
`tool_search` tool and calls it with plain words describing what it wants.

```
tool_search("open a merge request")
  -> the matching tools' schemas are attached on the NEXT step
```

The tools you can see are therefore not the whole toolbelt. When a question's
answer is on an external system rather than on this filesystem, the move is to
`tool_search` for it, then call the tool that appears.

## What is always on

`run_babashka` is enabled unconditionally. `brave_web_search` is enabled when a
Brave key is configured. The `assoc_*` memory tools are always available.

## Secrets and tools

A server with `:with-api-key` and `:allowed-secrets` (or `:allowed-accounts`)
is only exposed when the key is set. This is why the catalog's secret table
matters: it says which servers will be visible on a given machine.