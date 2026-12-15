# Glossary

**Frame** — the authoritative projection of one project's state: identity,
pending calls, turn, jobs, projects. Clients render the frame; they do not
replay events to build it.

**Spine** — `grog-spine`, the process that owns all state and mutation. One
frame, one event stream, one write path.

**Project** — grog's unit of isolation. Its own home directory, memory store,
skills, procedures, and `SOUL.md`.

**SOUL.md** — the identity document read at the start of every turn in a project.
It is also the cheapest place for a rule that must always hold.

**Pending call** — a tool call the spine is waiting on a decision for. Not a
failure; it waits indefinitely until approved or rejected.

**Skill** — instructions handed to the model. The model decides what to do.

**Procedure** — a work loop run on demand. The sequence is predefined, so the
loop decides what runs next, but each step's *outcome* is interpreted: a step
passes only if it exits 0, does not time out, and its output matches `:expect` /
`:not-expect`. `check` forms gate the whole run; a failure stops it and every
unreached step is still reported.

**Deferred tool** — an MCP tool whose schema is not in the prompt until you
`tool_search` for it. With 13 servers and ~110 tools this is what keeps the
conversation from being crowded out.

**Sandbox** — the redirected state dir a test runs in
(`GROG_TEST_SANDBOX` / `GROG_STATE_DIR`). Enforced by
`scripts/test-sandbox-test.clj`.

**Secret** — a key in `grog-config/config/secrets/`. A server with
`:allowed-secrets` is only exposed when its key is set.

**Identity banner** — the desktop UI's display of the frame's `:identity` field.
The only place project identity appears, so it cannot be silently wrong.