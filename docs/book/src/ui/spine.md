# The Spine

`grog-spine` is the process that owns all state and all mutation. Everything else
— the CLI, the desktop UI, the web UI — is a client.

## What it owns

- The turn loop and the dialog.
- Every project's `state/mem.db`.
- The pending-call approvals and the job ledger.
- Which MCP servers are exposed, and with which credentials.

## The contract

The spine exposes three things and that is all:

| | Shape |
|---|---|
| One frame | `GET /api/state?project=&since=` — the authoritative projection |
| One event stream | `GET /events?project=` — a convenience for staying current |
| One write path | `POST /command`, plus `POST /approval` for pending calls |

**Clients render. The spine owns state and mutation.** A client that mutates
directly would let two surfaces disagree about what happened.

## The identity rule

Because the frame carries identity and every client reads the frame, identity is
never guessed. The desktop UI puts it in a banner; the CLI puts it in its prompt.
The rule exists because a UI that lets you type makes "which project is this in?"
a question the user can get wrong — and a turn submitted into the wrong project
writes to that project's memory.

See [Separation of UI and spine](../ui/spine.md) for the full account, including
the two real bugs it fixed and the invariant that is now checked.