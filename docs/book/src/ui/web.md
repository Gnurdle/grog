# The Web UI

The web UI is a **read-only observer** on one project's dialog. It is the only
UI that can talk to the spine at all: `grog-spine` is where the web app lives.

## Endpoints

| Endpoint | Purpose |
|---|---|
| `GET /api/state?project=&since=` | the authoritative frame |
| `GET /events?project=` | the event stream |
| `POST /command` | submit one command (the write path) |
| `POST /approval` | approve or reject a pending tool call |
| `GET /api/search?q=` | search the project's dialog turns |

`GET /api/state` returns the whole frame — identity, pending, turn, jobs,
projects — and `since` gives you only what changed. That is the "read the frame,
do not replay events" rule expressed over HTTP.

## What it is not

It does not render tools. It does not render a live token count. It does not let
you type into a chat input. It shows what happened and lets you approve or
reject.

The event stream is a convenience for staying current; the frame is the truth.
If they disagree, the frame wins.