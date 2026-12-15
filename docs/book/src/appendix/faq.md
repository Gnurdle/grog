# Frequently asked questions

**Which project am I in?**
Look at the identity banner (desktop) or the prompt (CLI). It comes from the
frame, not from what you last typed. `/project <name>` changes it.

**Where did my memory go?**
The active project's `state/mem.db`. `/memory <query>` searches it. If you
switched projects, you switched stores — that is the point.

**Why can't I type in the desktop UI?**
Because a UI that can type makes "which project is this turn in?" a question you
can get wrong, and a turn in the wrong project writes to the wrong memory. The
desktop UI renders; the spine mutates. See [Separation of UI and spine](../ui/spine.md).

**Why is a tool I expected missing?**
MCP tools are deferred behind `tool_search` so their schemas do not crowd out the
conversation. Search for what you want in plain words and the schema attaches on
the next step. Some servers are also hidden because their secret is not set.

**A procedure refused to run. Why?**
Either a `check` form failed (nothing ran — that is the gate), or a step marked
`:mutating` needs `yes=true`. Never set `yes=true` to get past a refusal; ask the
user whether they approved it.

**Can two surfaces disagree about what happened?**
Not by design. One frame, one event stream, one write path. The frame is
authoritative; if the stream disagrees, the frame wins.

**How do I test without touching real state?**
Redirect `GROG_STATE_DIR` to a temp dir. The sandbox test fails the suite if
anything reached a real store.