# grog-homeassistant — Home Assistant over its REST API

`grog-homeassistant` is an MCP server (stdio) exposing the Home Assistant REST
API, built like the other `grog-*` servers: Clojure, the MCP SDK, `clj-http`, and
the **OS keyring** for the token. It replaces both earlier attempts — an npm
`ha-mcp` package and a hand-rolled Node stdio bridge — with the same shape as
`grog-gitlab` and `grog-odoo`.

## Configuration

`~/.config/grog/homeassistant.edn` — three accepted shapes, in order:

```clojure
;; 1. instances inline (most direct)
{:instances [{:name "home"
              :url "http://192.168.2.6"
              :token-secret "HA_TOKEN"
              :allow-write false}]}

;; 2. a single instance at the top level
{:url "http://192.168.2.6" :token-secret "HA_TOKEN"}

;; 3. name an instances file
{:config "~/.config/grog/homeassistant-instances.edn"}
```

- **`:url`** is the HA *base* URL. Home Assistant OS serves the frontend **and**
  the API on **port 80** — `http://192.168.2.6`. The `:8123` in every tutorial
  is the container port; use whichever your box publishes.
- **`:token-secret`** NAMES an account in grog's secret store. The token is never
  in this file:

  ```text
  /secret set HA_TOKEN <value>
  ```

  Mint it in Home Assistant under **Profile → Security → Long-lived access tokens**.
- **`:allow-write`** (default **false**) gates `homeassistant_call_service`, the
  only mutating tool. With it false the call is refused *before* HA is contacted.
- With more than one instance configured, every call must pass `instance`.

`${ENV}` / `${ENV:-default}` interpolation is honoured for `:url` only — never
for a credential.

## Tools

| Tool | What it does |
|---|---|
| `homeassistant_list_instances` | the configured instances (name/url/allow-write) |
| `homeassistant_use_instance` | select one for subsequent calls |
| `homeassistant_get_config` | version, location, time zone, unit system |
| `homeassistant_list_entities` | entity ids + state + friendly name; filter by `domain` / `q` |
| `homeassistant_get_states` | full state objects for many entities |
| `homeassistant_get_state` | full state + attributes for one id, or a list |
| `homeassistant_list_services` | service domains and their service names |
| `homeassistant_list_registry` | entity **registry** entries (display name, original_name, area, icon, hidden/disabled) |
| `homeassistant_get_registry` | registry metadata for one id, or a list |
| `homeassistant_update_entity` | **WRITE**: registry update — rename, icon, area, aliases, hide/disable |
| `homeassistant_call_service` | **WRITE**: invoke a service — needs `:allow-write true` |

### Two layers, and why the split matters

`/api/states` (the `*_entities` / `*_state(s)` tools) is the **state machine**:
what an entity currently *is*. The **registry** (`*_registry` tools) is the
metadata layer: what it is *called*, its `original_name`, `area_id`, `icon`, and
whether it is `hidden_by` / `disabled_by`. Renaming an entity is a registry write.

The registry has **no REST endpoint at all** — it is websocket-only — which is why
this server also carries a small websocket transport. It uses the JDK's built-in
`java.net.http.WebSocket` (Java 11+), so there is **no extra dependency**.

Renaming via `homeassistant_update_entity` with `name` sets the **display** name
and leaves `entity_id` untouched, so existing automations keep working. Home
Assistant renders the state's `friendly_name` as `<device name> <entity name>`.
The separate `new_entity_id` field re-slugs the id and WILL break references; it
is never sent implicitly. Both this and `call_service` are gated by `:allow-write`,
and the update command additionally requires an **owner/admin** token in HA.

The model sees them as `grog-mcp__<tool>`, because the single `grog-mcp` process
serves every server's tools.

## Why not Home Assistant's own MCP server

HA ships one (`Settings → System → AI`, `/api/mcp`) and it is the right long-term
answer, but it is **not** what this is, for two concrete reasons:

1. It authenticates by **OAuth in a browser**. A CLI-hosted MCP client cannot
   drive that flow, so it needs a bridge in front anyway.
2. It must be **enabled and configured on the box**, and it is not a replacement
   for REST access — numerous things (the companion app, HACS, scripts) use REST.

This server speaks REST with a long-lived token: no browser, no third-party code.

## Where the token lives, and why not in the env

Everything in an MCP server's env map is written **verbatim** into
`~/.config/grog/sessions/<project>.json`, so an env-injected token would sit on
disk in cleartext. This server therefore reads the OS keyring itself, at the
moment a tool needs it — exactly how `grog-gitlab` reads `GITLAB_TOKEN` and
`grog-search` reads `BRAVE_SEARCH_API`.

## Run it standalone

```sh
cd grog-homeassistant && clojure -M:mcp
```

## Verify

```sh
# the tools, over one handshake
printf '%s\n' \
 '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{},"clientInfo":{"name":"t","version":"0"}}}' \
 '{"jsonrpc":"2.0","method":"notifications/initialized"}' \
 '{"jsonrpc":"2.0","id":2,"method":"tools/list"}' \
 | clojure -M:mcp
```
