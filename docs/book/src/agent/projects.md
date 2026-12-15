# Projects, SOUL.md & identity

A **project** is grog's unit of isolation. Each has its own home directory,
its own memory store, its own skills and procedures, and its own identity file.

## Where a project lives

`~/grog-projects/<name>/`

```
~/grog-projects/website/
├── SOUL.md          the agent's identity for this project
├── notes/           files project_search can find
├── skills/          saved skills
└── grog.edn         project overrides
```

Set the active project with `/project <name>`, or in `grog.edn` with
`:active-project`.

## SOUL.md

`SOUL.md` is the document that tells grog who it is working as, for which
project, and what matters here. It is read at the start of every turn in that
project.

Because it is read every turn, it is also the cheapest place to put a rule that
must always be honoured. A constraint written in `SOUL.md` outranks a habit
formed in a different project.

## Per-project state

| What | Where |
|---|---|
| Memory (assoc_* keys) | `<project>/state/mem.db` |
| Dialog turns | `<project>/dialog/` |
| Notes for `project_search` | `<project>/notes/` |
| Jobs | memory namespace `grog-jobs` |

**No test may write into a real project.** This is enforced by
`scripts/test-sandbox-test.clj`, which pins the shared sandbox and scans every
real store afterwards. Twice in one session a test wrote into `~/grog-projects`
before that check existed — a re-exec child recomputing its temp dir, and two
tests calling `run-procedure` with no active project set.