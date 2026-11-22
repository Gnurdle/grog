# grog on Linux — install & verify

grog is an AI coding assistant that runs its tools **on your machine**: files,
shell, office documents, OCR, web search. Its backend ("the spine") is a server
that **stands on its own**; the desktop window is one client of it.

## What runs

```
scripts/grog-server                              the backend ("the spine", grog.server)
 ├─ grog.agent.loop                                 the agent loop (in-process)
 └─ java -cp <root>/grog_mcp/target/grog-mcp-<v>.jar \
         clojure.main -m grog_mcp.main             ONE child: every tool server in one JVM

scripts/grog-client                              the desktop app (Electron)
 └─ a JSON-RPC client: attaches to the spine, or spawns one if none is listening
```

The spine owns the sessions, the tool servers, the project locks and the API
keys. **Closing the window detaches a client — it does not stop the spine**, so a
turn keeps running. See `doc/session-persistence.md`.

## First run

With no configuration yet you get two offline things: a short **bootstrap page**
(*Job 1 — get your LLM online*: set a provider + model, then `/secret set
LLM_API_KEY <value>`, then restart), and a getting-started project named
**`ouroboros`** whose agent reads grog's own shipped documentation (mounted as
`grog-docs/`) and walks you through the rest. If it all goes sideways, `/reset`
(plan) and `/reset --yes` (do it) reset grog to a fresh install — see
`USERS-GUIDE.md` §10.

## 1. Prerequisites

| Need | Check | Notes |
|---|---|---|
| **Java 21+** | `java -version` | **required, on PATH** — runs the spine and the tool servers |
| **bash** | `bash --version` | **required, on PATH** — the tool servers are launched through it |
| **Node.js 24** | `node --version` | to build and run the app from source |
| Babashka | `bb --version` | `run_babashka`, and `bb dist` |
| LibreOffice | `soffice --version` | office render / convert / present |
| Tesseract | `tesseract --version` | OCR |
| Poppler | `pdftoppm -v` | PDF → PNG |
| ripgrep, jq | `rg --version`, `jq --version` | project search; shell one-liners |
| whisper-cli | `whisper-cli --help` | voice input (optional) — Arch: `sudo pacman -S whisper-cpp` |

List everything, with versions and install hints:

```sh
bb doctor
clojure -M -m grog.doctor --json
```

Optional tools are just that — a missing one disables the features that need it
and `grog doctor` says which.

**Voice input** needs two pieces, both yours: the whisper.cpp **engine** on
`PATH` (Arch packages it — `sudo pacman -S whisper-cpp` → `/usr/bin/whisper-cli`;
elsewhere build whisper.cpp or set `$GROG_VOICE_COMMAND`) and a **ggml model**,
which no package manager provides. Drop the model in **any directory on your
`PATH`** — that is the default search, no config parameter:

```sh
curl -L -o ~/.local/bin/ggml-base.en.bin \
  https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base.en.bin
```

grog ships neither half — no 148 MB blob rides in the installer. Sizes, the
fallback directories, and `$GROG_VOICE_MODEL`: `models/README.md`.

## 2. Install

```sh
git clone <remote> ~/grog && cd ~/grog

bb dist                   # build everything: both jars, the app bundle, dist/
bb dist:fast              # same, reusing already-built jars

cd clients/web && npm install   # first time only
```

`bb dist` builds four jars/artifacts and the installers into `dist/`. The two the
runtime needs:

| Artifact | Location |
|---|---|
| `grog-spine.jar` | `target/` |
| `grog-mcp-<version>.jar` | `grog_mcp/target/` |
| `eca.jar` (legacy, no longer run) | `target/` |

To build them alone:

```sh
bb dist --target linux --skip-web                # just the spine jar
clojure -T:build spine :version '"0.4.3"'
(cd grog_mcp && clojure -T:build uber :version '"0.4.3"')
```

Both locations matter: the client looks for the spine jar in `target/`, and the
config generator looks for the tool jar in `grog_mcp/target/` (**highest version
in the filename wins**; mtime only breaks ties).

## 3. Run

```sh
scripts/grog-server --daemon        # the backend on its own (recommended)
scripts/grog-server --status        # is it up, and where?
scripts/grog-server --stop

scripts/grog-client --console       # the window; --console also streams the log here
```

`grog-server` prefers the **source tree** over a jar when both exist, so a
checkout runs today's code; set `GROG_SPINE_JAR=1` to force the jar. Without a
running spine the client spawns one and then owns it — set `GROG_SPINE_NO_SPAWN=1`
to make "no spine" an error instead.

To add grog to the application menu, the dock and the taskbar with its icon:

```sh
./install-desktop.sh
./install-desktop.sh --uninstall
```

Icons, the Windows side, and how to verify an install: `doc/desktop-kit.md`.

## 4. Verify

```sh
scripts/grog-server --status                 # pid + the published endpoint JSON
tail -f $XDG_STATE_HOME/grog/spine.log       # the spine's own log
```

The client's log is `$XDG_STATE_HOME/grog/client.log` (or `<base>.<pid>.log` when
`$GROG_LOG` is set). Success looks like, in order:

1. `grog spine up: pid <N>` and an endpoint JSON — the backend is running and
   published (`~/.config/grog/endpoints/default.json`).
2. `[renderer] loaded ok` — the interface loaded.
3. `[grog-debug] loop: MCP up, N tools` — the one tool-server child is up.
4. A model line that is **not** "no model" — a model is reachable. Otherwise store
   a credential with `/secret set LLM_API_KEY <key>`.
5. Ask for something that needs a tool: the transcript shows it as a **tool
   segment** named `grog-mcp__<tool>` (e.g. `grog-mcp__fetch_url`) with its args.

## 5. When something is wrong

| Symptom | Check |
|---|---|
| The backend never starts | `java -version` — it must be on PATH. |
| Every tool server reports a spawn failure | `bash --version` — it must be on PATH. |
| Config errors mentioning `clojure.lang.Symbol` | `grog.edn` starts with a byte-order mark. Save it as UTF-8 **without** a BOM. |
| The tool jar is missing | Run `bb dist` (or copy `grog-mcp-<version>.jar` into `grog_mcp/target/`). |
| Leftover `java` processes | `scripts/grog-server --stop`, or `grog doctor --reap`. A standing spine outlives any window. |
| `/doctor` shows a tool as missing | Install it, or ignore it if you don't need that feature. |
| OCR or office tools fail | Install Tesseract / LibreOffice, or set `:tessdata` in `imaging.edn` / `:bin` in `office.edn`. |
| Model or provider errors | Check `:llm {:model … :url …}` in `grog.edn`. |

## 6. Where things live

| Thing | Path |
|---|---|
| settings | `~/.config/grog/grog.edn` |
| first run | If `grog.edn` is missing the client **writes one** from the bundled example (and logs the exact path). Edit it — model, provider, then `/secret set LLM_API_KEY` — and restart; until then grog runs on defaults and cannot reach a model. The optional examples (`gitlab.edn.example`, `gitlab-instances.edn.example`, `imaging.edn.example`, `imap-accounts.edn.example`, `odoo-instances.edn.example`) are left beside it as `*.example`. |
| other config | `~/.config/grog/{odoo-instances.edn, imap-accounts.edn, gitlab.edn, imaging.edn, office.edn, memory.edn}` |
| secrets | the OS secret store (Secret Service) — values are never written to a file |
| projects | `~/grog-projects/<project>/{notes,dialog,state}` |
| sessions | `~/grog-projects/<project>/state/sessions/<uuid>.edn` (parked/resumable conversations) |
| endpoint | `~/.config/grog/endpoints/default.json` — how a client finds the spine (0600) |
| spine log | `$XDG_STATE_HOME/grog/spine.log`; client log `$XDG_STATE_HOME/grog/client.log` |
| version | `VERSION` at the tree root; stamped into the jars as `grog-version.edn`, and shown on the client's startup screen |

## 7. Things worth knowing

**Output limits are the loop's business, but `:llm :max-tokens` is read.** It
sizes the answer reserve, which shrinks the prompt budget; grog otherwise derives
the budget from the endpoint's own window and distills-and-retries if a prompt
still will not fit. There is no ECA-side setting any more.

**The spine prefers the source tree over a jar.** `scripts/grog-server` runs
today's `.clj` when a checkout is present; a stale `target/grog-spine.jar` will
otherwise silently run last week's code. That divergence is the #1 cause of "the
feature is missing".

**The tool schemas are verified by a test.** `cd grog_mcp && clojure -M:test`
asserts that every tool advertises its parameters as a JSON-Schema object. If a
tool ever reports a *missing* argument it should have received, run that test.
