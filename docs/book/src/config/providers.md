# Model providers & profiles

grog talks to any **OpenAI-compatible** `/v1` endpoint. That covers Ollama,
OpenRouter, OpenAI, Groq, and local servers like Strata and vLLM.

## The `:llm` block

```clojure
{:llm {:url "http://localhost:11434/v1"   ; required: the /v1 endpoint
       :model "qwen3.5:9b"                ; required: the model id
       :provider "ollama"                 ; optional: names the server kind
       :conn-timeout-sec 60               ; optional
       :socket-timeout-sec 300            ; optional
       :max-tool-result-chars 50000       ; optional: cap tool results
       :max-context-tokens 60000          ; optional: lower the context budget
       :temperature 0.7                   ; optional
       :max-tokens 4096}}                 ; optional
```

The context budget is **derived from the model's window** automatically. A
prompt that does not fit is distilled and retried, never fatal. You can lower
the ceiling with `:max-context-tokens`.

## Profiles

`:profiles` are named presets for `/model`:

```clojure
:profiles {:local  {:url "http://localhost:11434/v1"    :model "qwen2.5-coder:7b-instruct"}
           :remote {:url "https://openrouter.ai/api/v1" :model "moonshotai/kimi-k2.7-code"}}
```

Switch with `/model local` or `/model remote`.

## Local servers and ports

Local servers (Strata, vLLM, Ollama) run on whatever port you started them on,
and you may run two of a kind at once. Those differ **only** by port, so the
port goes **in the URL**:

```clojure
{:llm {:url "http://localhost:8081/v1" :model "..." :provider "strata"}}
```

Or set it at runtime with `/provider strata 8081`, or in the URL field of a
model in the Models dialog. The `:provider` key names the *kind* of server so
the picker and status line can label it.

## API keys

Never in this file. Store with `/secret set LLM_API_KEY <value>` — see
[Secrets](secrets.md).