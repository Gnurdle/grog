# Memory (assoc_*)

Associative memory is grog's durable store: key/value pairs that outlive a
conversation and are shared across the MCP servers that need them.

The default store is the **active project's** `state/mem.db`. There is also a
`global` store that follows you between projects.

## The API

| Tool | Use for |
|---|---|
| `assoc_store` | write a key. Value may reference other keys as `${key}` |
| `assoc_get` | read one key, expanding its references |
| `assoc_search` | every (key, value) whose key or value contains a substring — **unexpanded** |
| `assoc_keys` | all keys. Fine for a small store; use `assoc_span` for anything ordered |
| `assoc_span` | ordered, bounded scan: `prefix`, `from`/`to`, `limit`, `order` |
| `assoc_append` | timestamped key `<namespace>_YYYYMMDDTHHMMSSZ` — for logs |
| `assoc_prune` | keep the newest N under a prefix |
| `assoc_write` | several entries and/or deletes in ONE transaction |
| `assoc_import` | store a FILE's contents under a key without sending the bytes through the call |
| `assoc_open_store` / `assoc_close_store` | open a store by path or name, get a handle |

## Rules of thumb

**Use `assoc_append`, never a hand-formatted timestamp.** An un-padded hour
sorts after a padded one and silently reorders a log. Two appends in the same
second are disambiguated, not overwritten.

**Use `assoc_span` for anything bounded.** `assoc_keys` is fine for a dozen
keys and wrong for a time-keyed log. For "newest under this prefix":
`order=desc`, `limit=1`.

**Use `assoc_write` when an entry and its index must agree.** As two separate
calls they can half-apply.

**Values may reference each other.** An entry can thread several facts together
instead of duplicating (and later contradicting) them. `${key}` is expanded by
`assoc_get`, depth 5, cycle-safe. Write `$${key}` for the literal characters.

**`assoc_import` for anything large.** Handing over a 19 KB handoff as an
`assoc_store` value costs 19 KB of context; handing over a path costs nothing.

## Namespaces in use

| Namespace | What lives there |
|---|---|
| `grog-jobs` | the scheduled-job ledger |
| `grog-diag` | diagnostics and crash reports |
| `grog-pending-calls` | tool calls awaiting approval |

Because these are real stores, a test must never write into them — which is why
the sandbox exists and is pinned by `scripts/test-sandbox-test.clj`.