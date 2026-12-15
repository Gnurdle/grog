# Scheduling (chron)

`chron` is a scheduled follow-up task, per project, **durable across restarts**.
It is for "do this again in a while" — not for "remind me once at 3pm" (that is
`task`'s scheduled entry).

## Ops

| Op | What it does |
|---|---|
| `list` | tasks for the bound project (all if none is set) |
| `add` | add a task — needs `yes=true` |
| `remove` | delete a stored task by id |

`add` needs `yes=true` because it writes durable state: only add a schedule when
the user asked for one.

## Pinning matters

A task's `:project` is the pin. Without it the task follows whatever project was
last active — which is why pinning matters. A task added while you were in the
wrong project will run in the wrong project later.

## Removal has a carve-out

`remove` deletes a *stored* task by id. Tasks that came from `grog.edn` cannot be
removed this way — edit `grog.edn` instead.

## Fields

| Field | Meaning |
|---|---|
| `instruction` | what to run on each tick |
| `every-minutes` | interval |
| `project` | the pin (override rarely) |
| `id` | task id, for add/remove |