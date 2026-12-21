# GROG - Gnurdle Reasoning Orchestration Gateway (shameless forced acronym)

> **One-line pitch:** because the job isn't a chat session — it's a working relationship
> that persists. Grog turns an LLM into a companion that lives inside your projects,
> keeps your tools and rules, remembers what you taught it across reboots, and does real
> work on your machine — recurring, on demand. It's modular (projects depend on reusable
> skills), so a teammate inherits the capability without inheriting your secrets. You
> stop re-teaching an agent every morning and start watching a system compound what it
> knows. Your assistant, your rules, your state — portable, persistent, genuinely yours.

> **New here?** Start with the [documentation map](#documentation-map), and read
> [`operating-model.md`](operating-model.md) for what this whole thing is *for*
> (the friend, projects, skills, and how a teammate inherits the capability).

# Why
I started this project about the time Openclaw came out, which I found it intriguing, but 
somewhat dangerous.  Took a stab with IronClaw, but found that unsatisfactory
because it seemed overly locked down.

Unable to find something that met my vision of how I wanted to use agents,
I decided to take a stab at Grog - which would hopefully would evolve to meet my needs.

Specifically, it was a discovery platform to see:
- learn a bit about how the ecosystem works
- how well models worked with the clojure/babashka ecosystem
- learn how MCPs work, and build a few
- come up with a paradigm for daily work, which for me is fragmented delerious
  demand-driven multitasking
- was tired of seeing everything agent generated doing things with python
  and/or javascript.

The code in this repo is about 99.9% untouched by human hands.  It was prompted 
into existance from absolutely nothing, and is maintained and developed similarly.

# Incorporation of ECA (https://github.com/editor-code-assistant)
I was using ECA as my coding agent daily driver in VS-code and found the experience
satisfying and useful.

Since I noticed that with grog I was spending too much time trying to ape ECA's behavior,
it eventually occured to me to simply co-opt it rather then try to clone it, and 
came up with a system that basically gets me extensibility into what ECA was already
doing.

Then, after having gone through all of that, I became disatisfied with that approach
when I started having to look at modifying ECA to support, in particular, things
like DSML tool tags.



A **GUI chat** with **OpenAI-compatible LLMs** and grog's **own agent loop**
(`grog.agent.loop`): the model calls tools, grog runs them on your machine (via a
local MCP bundle for babashka, search, web fetch, RSS, project memory, Odoo, IMAP,
…), and a turn ends when you get a plain-text answer (or an error). There is **no
tool-round cap by default**; set `:cli :chat-tool-loop-limit` to bound it. Behavior
is shaped by **`grog.edn`** and optional **SOUL.md** — no code changes required.

> **ECA is legacy.** grog used to attach to ECA as its agent loop; since v0.4 it
> runs its own (`src/grog/agent/`). ECA survives only as a fallback and is not
> required. Any doc in this repo that says "grog wraps ECA" predates that change.

---

## Contents

- [Overview](#overview)
- [Tools](#tools)
- [Chat commands](#chat-commands)
- [Configuration](#configuration)
  - [MCP servers](#mcp-servers)
- [Users guide (config + secrets)](#users-guide-config--secrets)
- [Jobs and chron](#jobs-and-chron)
- [Example `grog.edn`](#example-grogedn)
- [Quick start](#quick-start)
- [CLI usage](#cli-usage)
- [Documentation map](#documentation-map)

---

## Documentation map

If you're trying to answer a question, start here. The repo intentionally splits docs by
audience so nobody has to read everything.

| I want to… | Read this |
|---|---|
| Understand the *point* — friend / projects / skills / transfer | [`operating-model.md`](operating-model.md) |
| See every built-in MCP server + its tools (the full surface area) | [`mcp-servers.md`](mcp-servers.md) |
| Enable the grog MCP servers inside an external MCP host (e.g. ECA in VS Code) | [`eca-users-guide.md`](eca-users-guide.md) |
| Configure grog (config, secrets, providers) | [`USERS-GUIDE.md`](USERS-GUIDE.md) |
| Build a reusable skill | [`skills/SKILL-TEMPLATE.md`](skills/SKILL-TEMPLATE.md) |
| **Run a job again with no model** | **[`doc/procedures-guide.md`](doc/procedures-guide.md)** |
| **A real deploy, walked through end to end** | **[`doc/procedures-walkthrough.md`](doc/procedures-walkthrough.md)** |
| Know the agent's rules of behavior | [`SOUL.md`](SOUL.md) |
| Understand the internals / session history | [`state.md`](state.md) |

The rest of this README is the mechanics reference (commands, config, examples).

## Overview

| Topic | Detail |
| --- | --- |
| **Local-first** | Project files, skills, and memory live on disk; remote calls are explicit (Brave, `with_api_key`). |
| **Modest hardware** | Useful with smaller models (e.g. Qwen3.5-class on ~8 GB VRAM); tool use still buys you a lot. |
| **GUI** | Electron desktop client (`scripts/grog-client`, or `scripts\grog-client.bat` on Windows): streaming transcript, model picker, **project picker**, **sessions list**, appearance settings, export. |
| **Spine** | The backend ("the spine", `grog.server`) **stands alone**: `scripts/grog-server --daemon`. The window is one client of it — closing it detaches, it does not end a session. |
| **Sessions park** | A session's state is a file (`~/grog-projects/<proj>/state/sessions/<uuid>.edn`). Idle sessions are **auto-parked** and can be resumed; the Sessions dialog (`Ctrl+Shift+S`) shows all of them. |
| **Project-centric** | Grog is **always in a project**. Active project chosen via the GUI picker or `/project`; its context loads (notes/dialog/state), and its directory is the agent's workspace and the shell cwd — the source tree is no longer special. |
| **Jobs** | **`/jobs`** enqueues goals per project (needs an active project, not `:edn-store`); grog runs the full tool loop with **SOUL + project dialog** loaded, writes **findings** under `~/grog-projects/<proj>/jobs/`, and appends to **`thread.edn`**. |
| **Chron** | **`:chron`** runs scheduled **instruction** strings on a timer **while the spine runs** (stderr banner, same LLM+tools stack); respects **active project** and thread context when set. |
| **Skills** | Packaged `skill.edn` + `SKILL.md` directories; the model can list, read, create, and update skills. |
| **Babashka** | Always-on **`run_babashka`** for short scripted Clojure transforms (`bb` on `PATH`). |

Tool paths are taken as given — absolute, or relative to the repo/conversation root. There is no workspace-root containment check.

---

### Core runtime

- **OpenAI-compatible `/v1/chat/completions`** with **tool calling** (use a model that supports tools) — either local (Ollama) or remote (OpenRouter etc.).
- **Multi-step rounds** — **unlimited by default** (the agent loops until it returns text without `tool_calls`). Set `:cli :chat-tool-loop-limit` to cap round-trips.
- **Rich GUI transcript** — streaming assistant/thinking/tool cards, markdown, GFM tables, collapsible thinking, drag-to-select copy, and HTML preview/export.
- **Session history** — `:cli :chat-history-turns` plus **`/clear`** / **`/fresh`**.
- **Thinking streamed live** into collapsible sections; answer renders as markdown as it completes. (The old console ANSI streaming lives in the one-shot/background loop only.)
- **On-the-fly model switching** — via the GUI model picker / footer or **`/model`** (`<n>` | `<name>` | `<profile>` | `<id>`, plus `/model new` and `/model rm`). The named list is `:llm :choices`; picks are remembered in `:llm :recents` (LRU, `:llm :recents-max`, default 10).
- **One-shot** — `clojure -M:run "…"` uses the same tool stack, then exits (prints to stdout/stderr).
- **GUI** — `scripts/grog-client` (or `scripts\grog-client.bat` on Windows) launches the Electron client. There is no Swing GUI and no `-M:gui`/`./grog-ui`.

### Where the workspace points

The agent's workspace (`workspaceFolders`) is the **active project's directory**;
when no project is active it falls back to the repo root (`grog.config/repo-root`,
i.e. `grog.home` / `GROG_HOME` / cwd). The shell (`/shell`) runs in the same place.
The old `:workspace {:default-root …}` containment layer has been removed — tool
paths are taken as given.

---

## Tools

Active set depends on `grog.edn`. Use **`/tools`** in chat for the live list and descriptions.

<details>
<summary><strong>Tool reference (click to expand)</strong></summary>

| Area | Tools |
| --- | --- |
| **Files** | `read_office_document`, `read_pdf_document`, `ocr_pdf_document`, `analyze_pdf_line_drawings` |
| **Web** | `brave_web_search` — Brave Search API key in OS keyring |
| **HTTP + secrets** | `with_api_key` — allowlisted keyring names + optional URL prefixes |
| **Skills** | `list_skills`, `read_skill`, `save_skill`, `delete_skill` — needs `:skills {:roots […]}` |
| **Memory** | `assoc_store/get/keys/delete/search` (and `assoc_span/append/count/prune/write/rename/changed/namespaces/import`) — SQLite kv-store, **per active project** (`~/grog-projects/<proj>/state/mem.db`); named stores too (`<name>.db` beside it) |
| **Scripts** | `run_babashka` — always enabled; needs **`bb`** on `PATH` |
| **MCP** | **`/mcp`**; the model sees each server's tools as **`grog-mcp__<tool>`** (one bundle, one child process) |

</details>

---

## Chat commands

These are **user** commands, not model tools.

| Command | What it does |
| --- | --- |
| `/help` | Full in-app help |
| `/clear`, `/fresh` | Clear session history |
| `/tools`, `/skills` | Inspect tools / skill packs |
| `/project`, `/project <name>` | Projects: context from the project home `~/grog-projects/<name>/` (notes/dialog/state); `. = *` marks the active project. Also `/project new <name>` and `/project rm <name>`. The active project's dir is also the agent workspace + shell cwd. |
| `/jobs` | Project job queue in the project home (`~/grog-projects/<proj>/jobs/`): **`add` \| `list` \| `next` \| `status`** |
| `/tasks` | **Per-project tasks** (`~/grog-projects/<proj>/tasks.edn`), always user-instigated: **`add <title>`** (`|due +Nh` / `HH:mm` / `@epochms`, `|every Nh` for recurring), **`done <id>`**, **`rm <id>`**, **`due`**. Ask "what needs doing?" for reminders. |
| `/chron` | Show whether the **`:chron`** scheduler is running |
| `/model` | Show the current model + the numbered recents + the **named** list; **`<n>`** switches, **`<name>`** picks a named model (its url AND model), a bare id is a raw id on the current transport |
| `/model new <endpoint> [name]` | Create a named model from a **baked-in endpoint** (strata, ollama, openrouter, …) — the template fills the URL, grog reads the id off the running server, the name defaults to the endpoint |
| `/model rm <name>` | Delete a named model |
| `/model reset` | Clear the session model override |
| `/provider` | List the transport catalogue, marking the current one |
| `/provider <id>` | Set the transport (strata, vllm, ollama, openrouter, …) |
| `/provider <id> <port>` | Set it **and repoint a LOCAL server at `<port>`** — how a second Strata/vLLM launch is told from the first (the label then reads `strata:8081`) |
| `/provider url <base>` | Set an explicit base URL (non-catalogue endpoint) |
| `/secret` | Keyring **`grog`** (or file fallback) — `set <KEY> <value>` / `rm <KEY>` / `file` / `backend`; values never printed |
| `/shell` | `sh -lc` under the active project cwd (fallback: repo root), or interactive subshell |
| `/mcp` | MCP server list: **help** \| **status** \| **show** \| **load** \| **save** \| **reload** \| **set** *edn* |
| `/soul` | **show** \| **path** \| **add** *text* \| **reload** — SOUL.md management |
| `@path` | Inline files into the prompt (whitespace-separated tokens) |

> In the GUI, **Ctrl+Enter** sends and **Enter inserts a newline** — by default.
> Settings has a **send key** checkbox that reverses them (**Enter** sends,
> Ctrl+Enter is a newline), for people who would rather have the one-line habit.
> **Shift+Enter** is always a newline in either mode.

---

## Configuration

Config merges in order (later wins):

1. Code defaults — the classpath fragment `resources/grog.edn`, and
   `resources/config.examples/grog.edn.example` is the annotated template
2. Legacy `~/.config/grog/grog.edn` (skipped when it is the same file as the one below)
3. **Your config home** `${GROG_CONFIG_HOME:-${XDG_CONFIG_HOME:-~/.config}}/grog/grog.edn`
   (Windows: `C:\Users\you\.config\grog\grog.edn`) — **this one wins**

There is deliberately **no `./grog.edn`** (working-directory) layer: it used to
override the user config, which made saved settings revert on reload.

**Required:** `:llm {:url "…/v1" :model "…"}`. For local Ollama use `:url "http://localhost:11434/v1"`.

**Context budget — derived, not configured.** The budget comes from *the model you are running*: grog asks the endpoint's `/models` (or `/props`) for its window and keeps that answer in process memory per `(url, model)`—never on disk, because an endpoint's window can change across restarts. If the endpoint will not say, it sends the conversation intact and learns the ceiling from the provider's own refusal reply — then distills the conversation and **re-sends the same step**, rather than failing the turn. There is no default number any more, because a constant that fits one model cannot fit the next (`:llm :max-context-tokens` is now only an override that may *lower* the budget).

**Optional:** `:llm` also accepts `:max-context-tokens` (an override that may only lower the derived budget), `:max-tool-result-chars` (truncate oversized tool outputs; default 50000, set `nil` to disable), `:temperature`, `:max-tokens`, `:conn-timeout-sec` (default 60), `:socket-timeout-sec` (read timeout — how long a silent provider is tolerated on one attempt; default 300), `:stream-retries` (how many times a stalled stream that received *nothing* is re-sent before the turn fails; default 2 — a stall *after* the first token is never retried, since that would replay an answer the user already watched arrive), `:debug-payload` / `:debug-response` (print to stderr), `:provider-name` (human-readable label), and `:extra-payload` (provider-specific fields merged into every request — e.g. OpenRouter `{:transforms ["middle-out"]}` for context compression).

**Optional:** `:soul`, `:skills`, `:edn-store`, **`:projects`** (project home, default `~/grog-projects`), Brave / `:with-api-key`, `:babashka`, **`:chron`**, **`:jobs`**, `:appearance`, `:cli` (history, thinking, streaming, markdown, optional **`chat-tool-loop-limit`** only).

### MCP servers

MCP servers are **not** configured in `grog.edn`. grog spawns **one bundle child**
(`grog_mcp`, jar `grog-mcp-<version>.jar`) that serves every server in a single
JVM, and the model sees each server's tools as **`grog-mcp__<tool>`** (e.g.
`grog-mcp__fetch_url`). `grog.eca-config/grog-mcp-servers` builds the spec and
`grog.agent.mcp` spawns it.

`/mcp` (and the `mcp_*` admin tools) still exist for the legacy per-server
registry, which needs `:edn-store`: the list lives under the store as
`grog-memory/grog-mcp/servers.edn` (or `…/Projects/<project>/…` when a project is
active), with `tools/list` cached to `tools-cache.edn`. A server in *that* registry
starts lazily on its first `tools/call`. See **[`mcp-servers.md`](mcp-servers.md)**
for the full per-server and per-tool inventory.

### Baked-in MCP servers

The repo ships MCP servers under `grog-*` directories. They are the live sources
for the bundle (local/root deps), so an edit is picked up with no sync step.
Most are optional — the minimal useful set is `memory` + `babashka`.

<text/markdown>
| Server | Stack | Tools (representative) | Needs |
|---|---|---|---|
| `grog-babashka` | Clojure | `run_babashka` — sandboxed Clojure transform | `bb` on PATH |
| `grog-search` | Clojure | `brave_web_search` | Brave API key in keyring |
| `grog-fetch` | Clojure | `fetch_url` | — |
| `grog-rss` | Clojure | `fetch_feed` | — |
| `grog-project-search` | Clojure | `project_search` (current project's notes + dialog) | active project |
| `grog-imaging` | Clojure | `read_pdf_document`, `ocr_pdf_document`, `analyze_pdf_line_drawings`, `read_office_document`, `crop_workspace_image`, `show_image` | Tesseract, JVM deps |
| `grog-office` | Clojure | `import_document`, `list_blocks`, `get_text`, `find_text`, `replace_text`, `render`, `save`, `delete_table_row`, `close_document`, `list_handles` | LibreOffice (optional) |
| `grog-memory` | Clojure/SQLite | the `assoc_*` store (16 tools) — the Python `grog-memory/` tree is a standalone twin | — |
| `grog-odoo` | Clojure | `odoo_search_read`, `odoo_execute_sql`, … | Odoo creds in your instance config |
| `grog-imap` | Clojure | `imap_*` (13 tools) | IMAP creds |
| `grog-gitlab` | Clojure | `gitlab_get_file`, `gitlab_list_merge_requests`, … (17 tools, read-only) | GitLab token in keyring |
| `grog-alpaca` | Clojure | `alpaca_quote`, `alpaca_bars`, `alpaca_place_order`, … (12 tools) | Alpaca API keys |
<text/markdown/>

- `babashka` is always enabled; `memory` is the project-state store.
- Nothing here is spawned by an external agent any more: **grog's own loop spawns
  the bundle** (`grog.agent.mcp`), using the spec from
  `grog.eca-config/grog-mcp-servers`.
- A teammate that only wants Odoo can grab just `grog-odoo/` and follow
  [`eca-users-guide.md`](eca-users-guide.md) (which is about hosting these servers
  in an *external* MCP host — grog no longer needs one).

### Adding a third-party MCP server

If you want a server grog does not ship, the legacy per-server registry accepts:

- **Filesystem (Node):** `@modelcontextprotocol/server-filesystem` via **`npx`** — example entry: **`{:id "fs" :command ["npx" "-y" "@modelcontextprotocol/server-filesystem" "/abs/path"]}`**.
- **DataScript (Clojure):** [xlisp/datascript-mcp-server](https://github.com/xlisp/datascript-mcp-server) — clone the repo, set **`:cwd`** to that root, and run **`clojure -M -m datascript-mcp.core`** (needs **`clojure`** on `PATH` and a first-run dependency download). Tools include **`init_db`**, **`query`**, **`load_db`**, **`add_data`**, etc.

### Persistent text

- **SOUL.md** (`:soul {:path …}`) — prepended as a **system** message every request.  
- **Skills** — `<root>/<id>/skill.edn` + `SKILL.md`; preview with **`/skills <id>`**.

### Appearance

Fonts and colors for chat and terminal are configurable via **`:appearance`** in `grog.edn` or the GUI Settings panel. Example:

```clojure
:appearance {:chat {:font-family "Monospaced"
                    :font-size 18
                    :user {:rgb [165 138 25]}
                    :thinking {:rgb [55 165 95]}
                    :answer {:rgb [100 220 255]}
                    :tool-call {:rgb [255 0 255]}}
             :terminal {:font-family "Monospaced"
                        :font-size 18}}
```

The GUI also supports zoom (Ctrl+Shift+Plus/Minus) and transcript export (Ctrl+E).

---

## Users guide (config + secrets)

For a step-by-step walkthrough covering where `grog.edn` lives on Linux vs
Windows, how to store secrets (OS keyring + automatic file fallback for
headless/remote setups), and how to configure any OpenAI-compatible provider,
see **[`USERS-GUIDE.md`](USERS-GUIDE.md)**.

---

## Jobs and chron

Both use the **same agent stack** as normal chat (`run-tool-loop-on-messages`) and
store their state in the **project home** (`~/grog-projects/<project>/`).

### Jobs (`/jobs`)

- **Requires:** an **active project** (`/project <name>`). `:edn-store` is *not* required.
- **Queue:** `~/grog-projects/<project>/jobs/queue.edn`.
- **Findings:** `~/grog-projects/<project>/jobs/findings-<job-id>.edn`.
- **Commands:** `/jobs add <goal>`, `/jobs list`, `/jobs next`, `/jobs status` (see **`/help`**).

Each run loads **SOUL, skills, and recent project dialog** into the message list before the job prompt.

### Chron (`:chron`)

- **Requires:** **`:chron {:enabled true :tasks […]}`** in `grog.edn`.
- **Runs while the spine runs** — start it with `scripts/grog-server` (or a client that spawned one); it survives a client detaching. (The old `clojure -M:run chat` console loop was removed.)
- Each task: **`:id`**, **`:instruction`** (or **`:prompt`**), plus **`:every-minutes`** or **`:interval-seconds`** (minimum **15** seconds if using seconds).
- Output goes to **stderr** with a visible banner (it can interleave with typing). If a **project** is active, chron may append **`[chron] …`** turns to **`thread.edn`**.

### `:jobs` config

- **`:jobs {:max-thread-turns N}`** — how many prior dialog turns to inject for **jobs** and **chron** (default **40**).

---

## Example `grog.edn`

Save in your **user config home** (`${XDG_CONFIG_HOME:-~/.config}/grog/grog.edn` — Windows uses the same `.config` path — or `$GROG_CONFIG_HOME`). Adjust model names and paths. There is no `./grog.edn` layer; the config home wins over the legacy path.

**Secrets** (Brave, `with_api_key`, LLM key) normally live in the **OS keyring** — set with **`/secret set <ACCOUNT> <value>`** in chat, never in this file. If no OS secret backend is available (headless Linux, SSH/WSL, containers), grog automatically falls back to **`secrets.edn`** in your config home (created with owner-only permissions, outside the repo). `with_api_key` is gated by **`:with-api-key {:allowed-secrets […]}`**; additional named secrets that can be set with `/secret` are declared under **`:secrets {:accounts […]}`**.

```clojure
{:soul {:path "SOUL.md"}

 ;; Required: OpenAI-compatible chat/completions endpoint (Ollama, OpenRouter, OpenAI, etc.)
 :llm {:url "http://localhost:11434/v1"
       :model "qwen3.5:4b"
       ;; API keys are NOT a config field — store them in the OS keyring:
       ;;   /secret set LLM_API_KEY <key>
       ;; Optional: an OVERRIDE that may only LOWER the context budget. There is no
       ;; default: grog derives the budget from the endpoint's own window, and if a
       ;; prompt still does not fit it distills the conversation and re-sends the
       ;; same step instead of failing. Set this only to bound spend.
       ;; :max-context-tokens 60000
       ;; Optional: cap individual tool result length. Longer results are truncated with a note.
       ;; :max-tool-result-chars 50000
       ;; Optional: temperature (provider default when omitted).
       ;; :temperature 0.7
       ;; Optional: max output tokens (provider default when omitted).
       ;; :max-tokens 4096
       ;; Optional: connection/read timeouts in seconds (defaults: conn 60, socket 300).
       ;; :conn-timeout-sec 60
       ;; :socket-timeout-sec 300
       ;; Optional: how many times a stalled stream that received NOTHING is
       ;; re-sent before the turn fails (default 2). A stall AFTER the first
       ;; token is never retried — that would replay the answer you just watched.
       ;; :stream-retries 2
       ;; Optional: print full request/response to stderr for debugging.
       ;; :debug-payload true
       ;; :debug-response true
       ;; Optional: human-readable label for status lines.
       ;; :provider-name "My Ollama"
       ;; Optional: named presets for /model. Each profile overrides :llm keys for the session.
       ;; :profiles {:local    {:url "http://localhost:11434/v1" :model "qwen2.5-coder:7b-instruct" :api-key nil}
       ;;            :big      {:model "qwen3.5:32b"}
       ;;            :openai   {:url "https://api.openai.com/v1" :model "gpt-4o" :api-key "${OPENAI_API_KEY}"}}
       ;; Named models — THE list the Models dialog and /model <name> use (the
       ;; profiles above are the legacy form; a name written once replaces it).
       ;; Written by the dialog's Save, or `/model new strata`.
       ;; :choices [{:name "workstation" :url "http://localhost:8081/v1" :model "qwen3-32b"}
       ;;           {:name "cloud"       :url "https://openrouter.ai/api/v1" :model "aion-labs/aion-2.0"}]
       ;; Recents: the shortlist the picker and /model offer, newest first. grog
       ;; writes this on every pick and drops the least-recently-used past the cap
       ;; — it is listed here so you know it exists (and can hand-edit it).
       ;; :recents [{:url "http://localhost:8080/v1" :model "qwen3.8-flash-next-unsloth-ud-q4_k_xl"}
       ;;           {:url "https://openrouter.ai/api/v1" :model "aion-labs/aion-2.0"}]
       ;; :recents-max 10
       ;;
       ;; HOW A PICK DECIDES :url AND :model (the Models dialog, Ctrl+M):
       ;;   * A MODEL IS A NAME. `:llm :choices` holds the named list — each row
       ;;     is {:name "workstation" :url "http://localhost:8081/v1" :model
       ;;     "qwen3-32b"} — and the name is what you pick by, in the dialog or
       ;;     with /model workstation. One row, one Save; the GUI's transport
       ;;     combo, separate port box and Apply button are gone (they were three
       ;;     writers for one decision, which is what made picks not stick).
       ;;   * a RECENTS row carries its own url, so clicking one switches BOTH the
       ;;     transport and the model — that is why the pair is stored, not a bare id.
       ;;   * the SHIPPED PROVIDERS ARE A TEMPLATE, not a menu: picking "strata"
       ;;     pre-fills a NEW row's url (and the id a running server answers to),
       ;;     and every pre-filled value is editable.
       ;;   * a URL with no model id of its own is read from its /v1/models
       ;;     ("what this endpoint actually serves"), so a local launch records the
       ;;     id it was started with rather than a catalogue placeholder. Nothing
       ;;     answering leaves the id BLANK — a missing model is honest, a wrong
       ;;     one is worse than nothing.
       ;;   * a LOCAL server can run on any port (and two of a kind at once, e.g.
       ;;     two Strata launches) — the port lives IN THE URL, so there is no
       ;;     second control to desync. grog also keeps the kind as :llm :provider
       ;;     ("strata") so the label can say `strata:8081` rather than guess.
       ;;     `/provider strata 8081` is the console form of the same edit.
       }

 :skills {:roots ["skills"]}

 ;; Optional: structured memory + project dialog trees (absolute or repo-root-relative path)
 :edn-store {:root "edn-store"}

 ;; Optional: periodic checks while chat is running (stderr banner + LLM + tools)
 ;; :chron {:enabled true
 ;;         :tasks [{:id "heartbeat" :every-minutes 60 :instruction "Short status check; use memory_* if useful."}]}

 ;; Optional: dialog turns loaded for /jobs and chron (default 40)
  ;; :jobs {:max-thread-turns 40}
 
 
  ;; Babashka is always enabled — only the command is configurable (default `bb`)
  :babashka {;; :command "bb"
             }

 ;; Optional: MCP — not in this file; needs :edn-store, then /mcp or mcp_* tools (see README "MCP servers")

 ;; Optional: Brave web search — keyring BRAVE_SEARCH_API; uncomment:
 ;; :with-api-key {:allowed-secrets ["BRAVE_SEARCH_API"]
 ;;                :allowed-url-prefixes ["https://api.search.brave.com/"]}

 ;; Optional: Appearance theming (fonts, colors). Edit via the GUI Settings panel or directly.
 ;; :appearance {:chat {:font-family "Monospaced" :font-size 18
 ;;                     :user {:rgb [165 138 25]} :thinking {:rgb [55 165 95]}
 ;;                     :answer {:rgb [100 220 255]} :tool-call {:rgb [255 0 255]}}
 ;;              :terminal {:font-family "Monospaced" :font-size 18}}

 :cli {:chat-history-turns 96
       :chat-show-thinking true
       :chat-stream-live-thinking true
       :chat-stream-live-content true
       :chat-stream-live-markdown false
       :format-markdown true
       ;; :chat-tool-loop-limit 500  ;; optional safety cap only; omit for unlimited tool rounds
       }}
```

---

## Quick start

1. Run an **OpenAI-compatible server** (e.g., Ollama at `/v1`); pull a **tool-capable** model and name it in `grog.edn`.  
2. **JDK 21+** (see `deps.edn` / `:run` `:jvm-opts` if needed), **Node 24** for the client.  
3. Build once, then launch:

```bash
cd grog
bb dist --target linux --skip-web    # build the spine jar (see "CLI usage")
scripts/grog-server --daemon          # optional: run the backend on its own
scripts/grog-client                   # the desktop client (attaches, or spawns one)
```

`clojure -M:run "your message"` is a one-shot reply with no GUI. The old
`clojure -M:run chat` console loop was removed — it prints a pointer and exits.

At the prompt in the GUI:

```text
/help
```

> Config is written for you on first run: when there is no `grog.edn`, the client
> seeds one from `resources/config.examples/grog.edn.example` and names the exact
> path in its log. Edit it (at least `:llm :url` and `:llm :model`), then restart.

### Optional: Brave Search

1. [Brave Search API](https://brave.com/search/api/) subscription.  
2. Store token: service **`grog`**, account **`BRAVE_SEARCH_API`** — e.g. **`/secret set BRAVE_SEARCH_API <token>`** in chat, or your OS secret UI (e.g. GNOME Seahorse). On headless/remote setups it is stored in the config-home file store automatically.  
3. Grog uses [java-keyring](https://github.com/javakeyring/java-keyring).

### Optional: LLM API key

For cloud providers (OpenAI, OpenRouter, Groq, etc.), store the key in the OS
keyring as **`LLM_API_KEY`** (`:llm` has no `:api-key` field):

- **GUI:** no key field — type **`/secret set LLM_API_KEY <key>`** in the composer.
- **Chat:** `/secret set LLM_API_KEY <key>`.

---

## CLI usage

| Command | Effect |
| --- | --- |
| `scripts/grog-client` | The desktop client (Linux/macOS). Attaches to a standing spine, else spawns one |
| `scripts\grog-client.bat` | The same, on Windows |
| `scripts/grog-server [--daemon\|--status\|--stop\|--install-unit]` | Run the backend (the spine) on its own |
| `bb dist` / `bb dist:fast` / `bb release` | Build the jars, renderer and installers into `dist/` |
| `bb dev` | Run straight from the dev tree (needs `cd clients/web && npm run build` once) |
| `bb doctor` | Probe external deps + audit config |
| `clojure -M:run "your message"` | One-shot reply, then exit (no GUI) |
| `clojure -M:run help` | Print help |
| `clojure -M:run chat` | Removed — run the client instead (prints a pointer and exits) |

---
