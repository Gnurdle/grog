# Skills & procedures

Two different kinds of saved work, and the distinction matters.

## Skills

A **skill** is instructions you hand to the model. It goes into the prompt and
the model decides what to do with it.

```
skill("deploy-checklist")
  -> the skill's instructions appear in the conversation
```

`skill()` with no id lists what is available. Skills live per-project under
`~/grog-projects/<name>/skills/`.

## Procedures

A **procedure** is a work loop written down once and re-run on demand. The
*sequence* is predefined — that is what makes it repeatable — but each step is a
shell command whose **outcome is interpreted** before the run continues. The
model is not in the loop deciding *what to run next*; the loop decides that.

It is a sequence of `check`, `claim` and `step` forms:

- `check` forms are a gate. **All** of them must pass or nothing runs.
- `claim` forms are **reported, never blocking** — that is the whole
  distinction between a claim and a check.
- `step` forms run in order and stop at the first failure.

### How a step's outcome is judged

A step is one shell line, run via `bash -c` with a real timeout. It counts as
passed only if all of these hold:

| Condition | Failure message |
|---|---|
| did not time out | `timed out after N ms — a killed step has NOT passed` |
| exit status is 0 | `exit N` |
| output contains `:expect`, if declared | `expected the output to contain "…"` |
| output does NOT contain `:not-expect`, if declared | `expected the output NOT to contain "…"` |

A timed-out step is killed by destroying its whole process tree, because a
`bash -c` step spawns children of its own and killing only the shell leaves them
running — a timed-out step that keeps mutating after it "failed".

`:expect` / `:not-expect` are where interpretation lives: the step asserts
something about the *output*, not merely that the command exited cleanly. That
is judgement applied to a result, encoded in advance rather than improvised at
run time.

`:when <step-id>` runs a step only if an earlier one succeeded, and `:each`
re-runs a check once per matching step id.

`procedure` has three ops:

| Op | What it does |
|---|---|
| `list` | show the project's procedures |
| `check` | validate one against the format contract **without running anything** |
| `run` | run it |

**Always `check` before `run`.**

`inputs` fills a procedure's declared inputs. An undeclared name is an error,
not a silent default — a typo cannot quietly become `nil`.

A step marked `:mutating` needs either `yes=true` or it refuses to run.
Never set `yes=true` to get past a refusal; ask the user instead. That flag is
your claim that the user approved *all* of them.

## Choosing

The question is not "does this need judgment?" — a procedure applies judgment to
every step's outcome. The question is **who decides what runs next**:

- The **model** decides, from instructions, as it goes → a **skill**. Right when
  the next action genuinely depends on what you found and cannot be written down
  in advance.
- The **loop** decides, from a predefined sequence, with each step's result
  checked against what you asserted → a **procedure**. Right when the sequence is
  fixed even though each result needs interpreting.

Most real work is the second kind. "Fix the failing test" is not a procedure;
"deploy, and stop the moment any stage's output does not look right" is.

A procedure with a `check` gate is the right shape for anything that can
half-apply: it either runs whole or does not start. And because it still reports
every step it did *not* reach, an operator cannot conclude a run was complete
when it was not — a step that mutates a system and fails has left that system in
an unknown state, and carrying on applies the next mutation to a state nobody
verified.