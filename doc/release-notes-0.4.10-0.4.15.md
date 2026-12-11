# grog — release notes (Nov 5, 2026 3:25pm → current, 0.4.10 → 0.4.15)

High-level summary of changes since 2026-11-05.

## 0.4.10 — the spine stands alone
- The agent loop stands on a standalone spine.
- The skill loader the loop never had is in place.

## 0.4.11 — procedures & teach (Nov 22–23)
- Work-loop runner ported in: procedures are runnable from a `/procedure` command, with a user guide that only documents what actually runs.
- Procedures gained: run history, provenance tracking, per-step approval (with per-step gating), and a tool for the agent so the runner is reachable.
- Teach: the agent can draft a procedure from a session, joined with the memory store.
- Projects now get a "rule digest" (a lookup-ready digest instead of a 5,000-char blob) so rules can be matched precisely.
- Docs: a real walkthrough of the wavesim deploy from session → runnable procedure.

## Slash-command routing & Home Assistant (Nov 23–25)
- Slash commands are now routed by the COMMAND, not by a handler's return value; `/proc` is the name, and a typo is answered rather than silently sent to the model.
- Home Assistant MCP server: websocket transport + entity registry tools.
- Rename semantics: an edit that changes a NAME retires the old row.

## 0.4.15 — UTF-8, pictures, rate limits (Nov 29)
- UTF-8 handling that only *looked* broken is fixed.
- Pictures shown once (no duplicate image rendering).
- Rate-limit retries with backoff.

## Background / tabs / title / CI (Nov 26)
- A closed background tab keeps its turn; auto-park no longer reaps in-flight work.
- Window title now shows which conversation it is.
- CI release now bumps its own version automatically.
