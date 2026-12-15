# Where config lives

grog merges several sources. **Later sources win.**

| Pick | File | Purpose |
|---|---|---|
| 1 | bundled defaults (`resources/config.examples/grog.edn.example`) | built-in defaults / template |
| 2 | **user `grog.edn`** | your personal setup |

There is deliberately **no** `./grog.edn` (working-directory) layer: it used to
override the user config, which made saved settings (model, appearance) revert
on reload.

## The user `grog.edn`

The location is **platform-aware** and can be overridden with `GROG_CONFIG_HOME`:

| OS | Default path |
|---|---|
| Linux / macOS / Windows | `${XDG_CONFIG_HOME:-~/.config}/grog/grog.edn` |
| Any (override) | `$GROG_CONFIG_HOME/grog.edn` |

On Windows grog uses `~/.config/grog` — the same path shape on every OS.

> `~/.config/grog/grog.edn` is honored even when `$GROG_CONFIG_HOME` points
> elsewhere.

## What lives in the config home

Generated files live in the **same** config home directory:

- IMAP / Odoo / GitLab / Home Assistant metadata
- approved-tools list
- per-project memory
- the endpoint file
- `sessions/<project>.json` (per-session MCP wiring — **generated, do not edit**)

So moving to a new machine is "copy one folder + set one env var." Secret
**values** are not there — they live in the OS keyring (see
[Secrets](secrets.md)).

## On first run

When there is no `grog.edn`, the client **writes one for you** from the bundled
example, names the exact path in its log, and leaves the optional examples
beside it:

```text
[grog-client] no grog.edn yet - seeded the config home from the example:
  ~/.config/grog/grog.edn
[grog-client] edit ~/.config/grog/grog.edn - at least :llm :url, :llm :model and
  an API key - then restart grog; until then it cannot reach a model.
```

Nothing is overwritten. The optional examples (odoo, imap, gitlab, imaging,
secrets) are left alongside as `*.example`; copy the ones you need.