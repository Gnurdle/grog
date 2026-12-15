# Secrets & the keyring

Secret **values** never live in `grog.edn` or any generated config file. They
live in the **OS keyring**, and grog reads them from there.

## Storing a secret

From the chat composer, or any UI that exposes `/secret`:

```
/secret set LLM_API_KEY <your-key>
/secret set GITLAB_TOKEN <your-token>
/secret set IMAP_GMAIL_PASSWORD <your-password>
```

grog reads `LLM_API_KEY` from its own keyring and nothing else — a key
inherited from some other tool's environment does **not** count.

## Why not env vars or files

Anything grog injects as an environment variable is written **verbatim** into
`~/.config/grog/sessions/<project>.json`. So a secret passed via env would end
up in a generated file on disk. The keyring avoids that: the server reads the
value from the keyring **itself**, so it never enters an env var or any
generated config file.

There is **no** `:token` literal, no `${ENV}` expansion, and no `:token-file`
for these integrations.

## Per-instance accounts

An integration instance can name its **own** keyring account instead of the
shared one, using a `*-secret` key:

| Integration | Key | Example account |
|---|---|---|
| Odoo | `:password-secret` | `ODOO_STAGE_PASSWORD` |
| IMAP (LOGIN/PLAIN) | `:password-secret` | `IMAP_GMAIL_PASSWORD` |
| IMAP (XOAUTH2) | `:refresh-secret` | `IMAP_GMAIL_REFRESH` |
| GitLab | `:token-secret` | `GITLAB_STAGE_TOKEN` |
| Home Assistant | (per-instance) | `HOMEASSISTANT_TOKEN` |
| Brave search | (shared) | `BRAVE_SEARCH_API` |

Each names the keyring account holding that instance's credential; the server
reads the value from grog's secret store. If the per-instance key is absent,
the integration falls back to the shared account (`GITLAB_TOKEN`, etc.).

## Headless / remote Linux

On a headless box your desktop's OS keyring is not reachable. grog handles this
by bounding keyring reads with a timeout (a hung Secret Service / D-Bus backend
cannot freeze the server's first tool call) and reporting the keyring as
unreachable rather than blocking forever. See
[the users guide](https://github.com/grog/grog) for the full headless setup.

## The example file is a template, not a manifest

`resources/config.examples/grog.edn.example` lists a number of `*-secret`
accounts (Brave, IMAP, Odoo, GitLab, Home Assistant, Alpaca, ...) as a **copy-me
template**. Most installs will not use all of them. If you add or remove an
integration, the example should be refreshed to match — see the refresh script
in the [MCP bundle](mcp.md) chapter.