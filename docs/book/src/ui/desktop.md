# The Desktop UI (GTK)

`grog-ui` is a GTK client that talks to the spine over a JSON-RPC socket. It
renders what happened. It does not render tools, does not show a live token
count, and has no chat input box.

## What is wired up

- **Identity banner** at the top of every tab, driven by the frame's
  `:identity` field. It is the only place project identity appears, so it is
  impossible to read the wrong project's dialog.
- **Projects** list in the sidebar, populated from `:projects`.
- **Pending** tab: every tool call awaiting approval, with an approve/reject
  control that POSTs to the spine.
- **Turns** tab: the dialog, rendered by `src/grog_ui/render.clj`.
- **Jobs** tab: the scheduled-job ledger, from `:jobs`.

## What it does not do

- It does **not** run a turn loop. The spine owns that.
- It does **not** interpret events. It reads frames.
- It does **not** know about MCP servers, providers, or config files. Those are
  spine and CLI concerns.

## Why it is read-only

Because a UI that can type invites the question "which project is this turn in?"
and the answer is only as good as the state you happened to load. Making the UI
an observer means identity cannot be silently wrong: the frame carries it and
the banner shows it.

The write path that *does* exist — approving a pending call — is a decision the
spine is already waiting on, not a new turn.