# grog MCP servers — full surface area

The reference for every MCP server grog ships and every tool it exposes. Each
server is a self-contained **stdio** MCP server (one JSON-RPC-2.0-over-stdio
process). grog's OWN loop spawns the **consolidated bundle** (`grog.agent.mcp`,
spec from `grog.eca-config/grog-mcp-servers`): one `grog_mcp` child registers every
server's tools on a single JVM — see "Consolidated bundle" below.

Notation: the model sees a server's tools prefixed by its id, e.g.
`grog-mcp__odoo_search_read`.

## Per-server catalog

### grog-babashka — sandboxed Clojure execution
*Always enabled.* Runs short Babashka/Clojure transforms (stdin → stdout) in an
isolated, host-neutral sandbox. Python is off-limits.

| Tool | Description |
|---|---|
| `run_babashka` | Execute a Clojure/Babashka script in an isolated sandbox |

### grog-search — web search (Brave)
Public web search, current & source-linked. Needs a Brave API key in the OS keyring.

| Tool | Description |
|---|---|
| `brave_web_search` | Search the public web via Brave Search |

### grog-fetch — URL reader
Fetch a URL and return its readable text (articles, changelogs, docs).

| Tool | Description |
|---|---|
| `fetch_url` | Fetch a URL → readable text |

### grog-rss — feed reader
Fetch RSS/Atom feeds for monitoring news, blogs, release notes, calendar exports.

| Tool | Description |
|---|---|
| `fetch_feed` | Fetch an RSS/Atom feed → recent entries (JSON) |

### grog-project-search — current-project recall
Keyword search over the active project's `notes/` text files and `dialog/thread.edn`.

| Tool | Description |
|---|---|
| `project_search` | Ranked keyword search over the active project's notes + dialog |

### grog-imaging — PDF / OCR / computer vision
PDF text + raster OCR + line/geometry extraction + image ops. Needs Tesseract.

| Tool | Description |
|---|---|
| `read_pdf_document` | Extract text from a PDF |
| `ocr_pdf_document` | OCR raster PDF pages |
| `analyze_pdf_line_drawings` | BoofCV line/geometry extraction from a PDF |
| `read_office_document` | Extract text from .docx/.xlsx/.xls |
| `read_png_image` | Decode PNG/JPG → metadata/color stats |
| `ocr_image` | Tesseract OCR on an image |
| `analyze_image_shapes` | BoofCV geometry: lines/rects/blobs/arrows |
| `crop_workspace_image` | Crop an image/PDF → PNG |
| `write_workspace_png` | Write PNG bytes to disk |
| `draw_overlay_png` | Draw overlay geometry → annotated PNG |

### grog-office — structured document editing
Manipulate .docx with a block model (paragraphs/tables), find/replace, render.
Optional LibreOffice for rendering.

| Tool | Description |
|---|---|
| `import_document` | Open a .docx for structured manipulation → handle |
| `list_handles` | List open document handles |
| `list_blocks` | Enumerate body as a block model |
| `get_text` | Logical text of a block/cell |
| `find_text` | Locate string occurrences |
| `replace_text` | Replace text in place, preserving run formatting |
| `delete_table_row` | Remove a visible table row |
| `render` | Render to PDF/PNG (needs LibreOffice) |
| `save` | Flush edits to disk |
| `close_document` | Free a document handle |

### grog-memory — associative key/value store
Persistent SQLite key/value memory. **Clojure/SQLite (JVM)** — served by the
`grog-mcp` bundle (`--server grog-memory`), no Python. Per-project isolation via
the active project's `state/memory.edn` (`:db` points at that project's store; grog
writes it). The Python tree in `grog-memory/` is a standalone twin with the
original 7 tools; THESE are 16: Byte-compatible with the Python server in `grog-memory/` (same
schema), so existing `mem.db` files work as-is.

| Tool | Description |
|---|---|
| `assoc_open_store` | Open/create a store → handle |
| `assoc_close_store` | Close/release a store |
| `assoc_store` | Upsert key → value |
| `assoc_get` | Fetch a value |
| `assoc_keys` | List all keys |
| `assoc_delete` | Delete a key |
| `assoc_search` | Key/value substring search |
| `assoc_span` / `assoc_changed` | range / recency queries |
| `assoc_append` / `assoc_write` | timestamped / multi-entry writes |
| `assoc_import` / `assoc_count` / `assoc_prune` | bulk load / size / GC |
| `assoc_rename` / `assoc_namespaces` | key ops |

### grog-odoo — enterprise records (read-only)
Query Odoo records and metadata. **Strictly read-only**; SQL limited to
`SELECT/WITH/SHOW/EXPLAIN/DESCRIBE/VALUES/TABLE`. Each instance NAMES the store
account holding its password with `:password-secret`
(`/secret set ODOO_STAGE_PASSWORD <value>`) — never a password in the file.

| Tool | Description |
|---|---|
| `odoo_list_instances` | List configured instances |
| `odoo_authenticate` | Authenticate an instance → uid |
| `odoo_search_read` | Search/read records |
| `odoo_get_fields` | Field metadata for a model |
| `odoo_execute_sql` | SQL via the Select-O-Matic addon (read-only unless the instance allows writes) |

### grog-imap — email (IMAP)
Email account setup, read/search, flag, move/copy/append, with OAuth. Each
account NAMES the store account holding its credential with `:password-secret`
(LOGIN/PLAIN) or `:refresh-secret` (XOAUTH2); the server reads the value from
grog's secret store (`/secret set IMAP_GMAIL_PASSWORD <value>`).

| Tool | Description |
|---|---|
| `imap_list_accounts` | List configured IMAP accounts |
| `imap_use_account` | Select an account |
| `imap_authenticate` | Authenticate |
| `imap_list_mailboxes` | List mailboxes/folders |
| `imap_count` | Message count |
| `imap_search` | Search messages |
| `imap_fetch` | Fetch a message |
| `imap_append` | Append a message |
| `imap_copy` | Copy a message |
| `imap_move` | Move a message |
| `imap_move_sender` | Move by sender |
| `imap_delete` | Delete a message |
| `imap_set_flags` | Set message flags |

### grog-gitlab — GitLab REST API (read-only)
Wraps the GitLab v4 API; read-only.
Config in `~/.config/grog/gitlab.edn` (`:url` only — the token is separate).
The token is a **system secret**: store it with `/secret set GITLAB_TOKEN <value>`
(OS keyring). The server reads it from the keyring **itself**, so it never enters
an env var or any generated config file — anything grog injects as env is written
verbatim into `~/.config/grog/sessions/<project>.json`. Give an instance its own
account with `:token-secret` (`/secret set GITLAB_STAGE_TOKEN <value>`), or let it
use the shared `GITLAB_TOKEN`. There is no `:token` literal, no `${ENV}` and no
`:token-file`.

| Tool | Description |
|---|---|
| `gitlab_get_project` | Get a project by id or name |
| `gitlab_list_group_projects` | List projects in a group (paginated) |
| `gitlab_list_subgroups` | List direct subgroups of a group |
| `gitlab_list_branches` | List project branches |
| `gitlab_list_tags` | List project tags |
| `gitlab_list_commits` | List commits at a ref |
| `gitlab_get_file` | Raw contents of a file at a ref |
| `gitlab_file_exists` | Check a file exists (lightweight HEAD) |
| `gitlab_list_pipelines` | List pipelines (optionally by ref) |
| `gitlab_last_successful_pipeline` | Last `success` pipeline for a ref |
| `gitlab_list_jobs` | List jobs for a pipeline |
| `gitlab_last_successful_job` | Last successful job for a pipeline |
| `gitlab_compare_refs` | Compare two refs (commits in `to` not `from`) |
| `gitlab_list_merge_requests` | List MRs (state default `opened`) |
| `gitlab_list_issues` | List issues (state default `opened`) |

## Consolidated bundle (`grog_mcp/`)

`grog_mcp/` is a **build/assembly** that registers all of the above tools on a
**single JVM** (one `McpServer`, one classpath, one process) — the runtime
consolidation. The individual `grog-*` source trees stay canonical and standalone;
`grog_mcp/deps.edn` depends on them directly with `:local/root`, so the bundle
always compiles against the LIVE sources — no vendored copy, no sync step.

- **Uberjar:** `grog_mcp/target/grog-mcp-<version>.jar` (build with `clojure -T:build uber`).
- **Run all:** `java -cp target/grog-mcp-<v>.jar clojure.main -m grog_mcp.main`
- **Run one (isolation):** `... -m grog_mcp.main --server grog-fetch`

The bundle delivers ~52 tools including the SQLite `assoc_*` memory store.

## Summary

| Server | Lang | Count | Tools (total) |
|---|---|---|---|
| grog-babashka | Clojure | 1 | `run_babashka` |
| grog-search | Clojure | 2 | `brave_web_search` |
| grog-fetch | Clojure | 1 | `fetch_url` |
| grog-rss | Clojure | 1 | `fetch_feed` |
| grog-project-search | Clojure | 1 | `project_search` |
| grog-imaging | Clojure | 11 | pdf/ocr/vision |
| grog-office | Clojure | 10 | docx editing |
| grog-memory | Clojure/SQLite | 16 | assoc kv-store |
| grog-odoo | Clojure | 6 | read-only Odoo |
| grog-imap | Clojure | 13 | email |
| grog-gitlab | Clojure | 17 | GitLab REST (read-only) |
| grog-alpaca | Clojure | 12 | stocks + options (Alpaca) |
| **TOTAL** | | **~78** | |

*See also:* [`eca-users-guide.md`](eca-users-guide.md) (hosting these in an
external MCP host), [`README.md`](README.md) (config mechanics), `state.md`
(implementation).