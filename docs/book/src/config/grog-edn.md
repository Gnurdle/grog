# The grog.edn file

Everything is optional except `:llm :url` and `:llm :model`.

## The minimum

```clojure
{:llm {:url "http://localhost:11434/v1"      ; OpenAI-compatible /v1 endpoint
       :model "qwen3.5:9b"}}                 ; model id
```

## The full shape

```clojure
{:llm {:url "http://localhost:11434/v1"
       :model "qwen3.5:9b"
       ;; no :api-key — keys live in the OS keyring: /secret set LLM_API_KEY
       ;; optional: connection/read timeouts (seconds)
       ;; :conn-timeout-sec 60
       ;; :socket-timeout-sec 300
       ;; optional: cap individual tool results
       ;; :max-tool-result-chars 50000
       ;; optional: LOWER the context budget (derived from the model's window
       ;; automatically; a prompt that does not fit is distilled and retried)
       ;; :max-context-tokens 60000
       ;; optional: temperature, max output tokens
       ;; :temperature 0.7
       ;; :max-tokens 4096
       ;; optional: named presets for /model
       ;; :profiles {:local  {:url "http://localhost:11434/v1" :model "qwen2.5-coder:7b-instruct"}
       ;;            :remote {:url "https://openrouter.ai/api/v1" :model "moonshotai/kimi-k2.7-code"}}
       ;; LOCAL servers (Strata, vLLM, ollama…) run on whatever port you started
       ;; them on, and you may run two of a kind at once — those differ ONLY by
       ;; port, so the port goes IN THE URL (or `/provider strata 8081`, or the
       ;; URL field of a model in the Models dialog).
       ;; :provider "strata"   ; the kind, kept alongside a non-default url so the
       ;;                      ; picker/status line can name the server you chose
       }}
```

## Profiles

`:profiles` are named presets you can switch between with `/model`. Each profile
is just a `:url` + `:model` pair (and optionally a `:provider`):

```clojure
:profiles {:local  {:url "http://localhost:11434/v1"      :model "qwen2.5-coder:7b-instruct"}
           :remote {:url "https://openrouter.ai/api/v1"   :model "moonshotai/kimi-k2.7-code"}}
```

## Ports and local servers

Local servers (Strata, vLLM, Ollama) run on whatever port you started them on,
and you may run two of a kind at once. Those differ **only** by port, so the
port goes **in the URL** — or set it with `/provider strata 8081`, or in the URL
field of a model in the Models dialog. The `:provider` key names the *kind* of
server so the picker/status line can label it.

## What is NOT in grog.edn

- **Secret values.** Keys, tokens, and passwords live in the OS keyring. See
  [Secrets](secrets.md).
- **Per-server MCP config.** The consolidated bundle is assembled from
  `grog_mcp/deps.edn`, which depends on each `grog-*` source tree with
  `:local/root`. You do not hand-edit a server list; see
  [The MCP bundle](mcp.md).