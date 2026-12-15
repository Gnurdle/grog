# Quick start

## 1. Prerequisites

- **JDK 21+**
- **Clojure CLI** (`clojure`)
- An **OpenAI-compatible** model server — for local use, [Ollama](https://ollama.com)
- (optional) **mdbook**, if you want to build this book: `cargo install mdbook`

## 2. Create your config

grog writes a starter `grog.edn` for you on first run if none exists. To set it
up yourself, create `~/.config/grog/grog.edn` (or `$GROG_CONFIG_HOME/grog.edn`):

```clojure
{:llm {:url "http://localhost:11434/v1"   ; OpenAI-compatible /v1 endpoint
       :model "qwen3.5:9b"}}              ; model id
```

That is the minimum. Everything else is optional. If your provider needs an API
key, store it in the keyring (step 3) — never put it in this file.

## 3. Store your API key

Keys live in the OS keyring, not in config files:

```
/secret set LLM_API_KEY <your-key>
```

grog reads `LLM_API_KEY` from its own keyring and nothing else, so a key
inherited from some other tool's environment does **not** count.

## 4. Run it

```bash
cd <repo>
scripts/grog-client --console    # desktop app (Linux)
# Windows: scripts\grog-client.bat
```

Or run the web UI directly:

```bash
clojure -M:mcp                   # the MCP bundle
clojure -M:web                   # the web server
```

## 5. Talk to it

Open the UI and send a message. If the model is reachable and the key is
stored, the agent will respond and can call its tools.

## Where to go next

- [The first run](first-run.md) — what happens on a brand-new install.
- [Configuration](config/where.md) — every knob in `grog.edn`.
- [Slash commands](ref/slash.md) — `/secret`, `/model`, `/doctor`, and friends.