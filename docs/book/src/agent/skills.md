# Skills

A **skill** is a saved set of instructions you hand to the model. It goes into
the prompt; the model decides what to do with it.

`skill()` with no id lists what is available. `skill("deploy-checklist")` loads
that skill's instructions into the conversation.

## Where they live

| Scope | Path |
|---|---|
| Shared | `~/grog-config/config/skills/<name>.md` |
| Per project | `~/grog-projects/<name>/skills/` |

A shared skill is available to every project. A project skill is only in that
project's skill list.

## Skills vs procedures

The distinction is **who decides what runs next**, not whether judgment is
involved — a procedure interprets every step's outcome:

- **Skill** → instructions for the model. Use when the next action genuinely
  depends on what you found and cannot be written down in advance.
- **Procedure** → a predefined sequence run by the loop, where each step's
  result is judged against `:expect` / `:not-expect` and a failure stops the run.
  Use when the sequence is fixed even though each result needs interpreting.

See [Skills & procedures](procedures.md) for the full comparison.

## Writing a good skill

Write it the way you would brief a colleague who has never seen this project:
what to check, what not to touch, what to report back. Because it is read into
the prompt, brevity matters — a skill that is too long crowds out the
conversation the same way an un-deferred MCP tool does.