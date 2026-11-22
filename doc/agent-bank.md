# A bank of agents: orchestrator, registry, auto-park

**Status:** 2026-11-05. Auto-park and the endpoint directory are DONE and tested.
The orchestrator's routing/relay core is DONE and tested against a fake bank; its
TRANSPORTS (a web face, a Slack adapter) are the next build, and §6 says what each
one owes.

Builds on `doc/session-persistence.md` (parked sessions, the endpoint file) and
`doc/multi-client-layout.md` (the spine stands alone).

---

## 1. The problem this solves

Three things arrived at once and they are the same thing:

- *"how to run a bank of orchestrated agents with this kind of a structure?"*
- *"auto-park when a request hasn't been done in a while and no LLM return is in
  progress"* — otherwise a bank is a pile of idle threads by evening.
- *"there needs to be an orchestrator that handles vectoring request/response …
  I don't think every spine needs to be in its own comm thread with Slack."*

That last sentence is the architecture. Without an orchestrator:

```
slack ──┐
web   ──┼──> spine 1 … spine N        N*M sockets; every surface re-implements
cli   ──┘                             routing, and each holds its own idea of
                                      what is running where.
```

With one:

```
slack ──┐                              one hop per surface, routing in ONE
web   ──┼──> ORCHESTRATOR ──> spine 1 … N
cli   ──┘      (no model, no            N+M, and the spines stay dumb
                conversation)
```

The split is the whole design, so state it plainly:

| owns | spine | orchestrator |
|---|---|---|
| the agent loop, MCP servers, tools, project locks, API keys | **yes** | no |
| a conversation's message list | **yes** | no |
| which spine a conversation lives on | no | **yes** |
| the reply address of each surface (channel, socket, url) | no | **yes** |
| policy: when to park, what to approve | **yes** | no |

A spine never learns what Slack is. The orchestrator never learns what a message
list is. Both stay small enough to reason about, and either can be restarted
without the other's state.

---

## 2. The endpoint directory (done)

`grog.registry` — `~/.config/grog/endpoints/<name>.json`, one JSON file per spine,
0600 (they carry bearer tokens), each with the endpoint shape plus what a bank
needs to route on:

```json
{"name":"bank-worker-1","role":"worker","labels":["gitlab","ci"],
 "max-sessions":8,"socket":"/run/user/1000/grog-chopper.sock",
 "host":"127.0.0.1","port":9641,"token":"…","pid":846134,
 "since":1794072955793,"grok-version":"0.4.3"}
```

A spine publishes it by being started with `GROG_SPINE_NAME` (plus optional
`GROG_SPINE_ROLE`, `GROG_SPINE_LABELS`, `GROG_SPINE_MAX_SESSIONS`) — so a systemd
template unit stands up N workers with no code change.

**Liveness is derived, never trusted** — the same lesson as a session record:

| verdict | meaning |
|---|---|
| `true` | a live pid, and it is the process that wrote the entry (recycled-pid test included) |
| `false` | same host, pid gone or recycled — the spine is down |
| `:unknown` | another machine, or no pid — **unreachable-from-here is not dead** |

A stale entry is **not** deleted on read (a shared config dir, a sleeping laptop);
`prune!` is explicit, and it keeps the `:unknown` ones.

---

## 3. Auto-park (done)

`grog.auto-park`, running as a daemon thread **inside the spine** — the policy
belongs to the process that owns the sessions, not to whichever client happens to
be open.

**Activity** is a prompt, a turn start/end, a client attaching, an approval or a
question. Deliberately *not* "a record was written": the record is written at
every turn end, so it would look freshly used every time it finished a turn.

**The four refusals** — each one is a way parking would destroy work:

| never park when | because |
|---|---|
| a turn is **running** | it would kill the work in flight |
| status is **needs-input** | it would hide the question, and the turn's blocking wait would then time out and REJECT — a decision made by a timer on the user's behalf |
| a client is **attached** (inside the grace) | the tab would vanish under you |
| quieter than the threshold | a session blipping out mid-thought |

**Two clocks:** unwatched → parked at `:auto-park-idle-ms` (default 1h);
watched → that **plus** `:auto-park-grace-ms` (default 15m), because an open tab is
what makes a long-idle session legitimate. `0` means **disabled**, which is a real
setting and must not be confused with absent.

Pinned by `scripts/auto-park-test.clj` (the refusals and the clocks, with a fixed
clock and no waiting) and `scripts/spine-bank-test.clj` (a real spine parks its own
idle session with nobody asking).

---

## 4. The orchestrator (core done)

`grog.orchestrator` — a process, not a client. It holds no conversation and no
model. Three jobs:

### 4.1 Intake

Any surface hands it plain data (`orchestrator/request`):

```clojure
{:surface :slack  :thread "1701234.5678"  :user "U123"  :text "what broke the build?"
 :reply-to {:channel "C42"}   ; adapter-opaque: a channel, a socket, a url
 :project "cms-wave"          ; optional: force a project
 :spine "bank-worker-2"}      ; optional: force a spine
```

`:thread` is the only field with real semantics — see 4.2.

### 4.2 Routing, and why a thread is sticky

**A conversation is sticky to one session on one spine for its whole life.** A
bank must never split one conversation across two message lists: that is how a
model forgets what it was told two messages ago, and no amount of retrying fixes
it. So the thread → `{spine, session}` map is the orchestrator's entire durable
state (small; losing it costs a *new session*, not a lost conversation, because
the records are on disk).

**New threads pick a spine deterministically** — least-loaded healthy spine, ties
broken by name — so a bank spreads work evenly and **two orchestrators looking at
one registry make the SAME choice**: no lock, no election, no coordination.

**A label hint narrows first** (route git work to the worker that declares
`gitlab`) and **is ignored if it matches nothing**: a mislabelled request should
still run somewhere.

**A dead spine holding a thread** is the interesting case. The orchestrator drops
the assignment, **tells the user** ("the spine that held this conversation (a) is
not reachable — starting a new session here"), and re-routes — rather than
silently starting a contextless conversation that looks identical to the old one.

### 4.3 The relay

| spine event | outbound |
|---|---|
| `:content` | streamed to the surface (a chat surface wants `text`; a web client may want the whole event) |
| `:question` | **must** reach the surface, with its options — a surface that drops it hangs the turn until the question times out |
| `:approval` | a tool is blocked on a yes/no |
| `:status "idle"` | **`:done`** — the one signal every surface needs: the difference between a bot that replies and one that types forever |

And an answer routes **back to the spine that asked** — not to whichever client the
user happens to be using. That is the piece that makes N spines x M surfaces work.

Pinned by `scripts/orchestrator-test.clj` against a fake bank: stickiness, spread,
the three degradations, the relay, and "an answer to a dead spine is refused, not
swallowed".

---

## 5. Running a bank

```bash
# three workers, same box, distinct roles/labels
for i in 1 2 3; do
  GROG_SPINE_NAME=bank-$i GROG_SPINE_ROLE=worker \
  GROG_SPINE_LABELS=gitlab GROG_SPINE_MAX_SESSIONS=8 \
  GROG_SERVER_PORT=$((9700+i)) scripts/grog-server --daemon
done
```

Each publishes into `~/.config/grog/endpoints/`; `grog.registry/summary` prints
the state of all of them; the desktop app still attaches to `default.json`. A
systemd **template** unit (`grog-worker@.service`) is the natural next step and is
listed in §6.

---

## 6. What is NOT done

1. **A real orchestrator PROCESS.** `grog.orchestrator` is the routing core; it has
   no `-main`, no HTTP face, and no Slack adapter. What each owes:
   - **web face** — a POST that takes `{thread, text}` and an SSE/websocket stream
     out; `reply-to` is the stream. This is the smallest useful one and it proves
     the relay.
   - **Slack** — Socket Mode (no public URL), `reply-to` = `{:channel … :thread_ts
     …}`; render `:question` options as buttons and send answers back through
     `:answer-question!`.
   - Both are ~one file each against the existing seams, and neither changes this
     namespace.
2. **Durable thread→session map.** Currently in-memory: an orchestrator restart
   forgets which session a Slack thread owns (the *sessions* survive; the mapping
   does not). A small EDN/SQLite store behind the existing `:store` hook is the
   fix, and the hook is already the seam.
3. **Pushing events.** The orchestrator gets events from a spine by subscribing.
   The wire has `subscribe` only implicitly (the server subscribes per session when
   it opens one), so the orchestrator needs a `watch` RPC: "send me events for
   these sessions". Without it a relay would have to poll.
4. **A supervisor** — nothing restarts a dead worker yet. `registry/entries` +
   `:alive?` is the input; a loop that re-registers or restarts is ~40 lines and
   should be its own small process, not part of the orchestrator.
5. **`grog-worker@.service`** systemd template + `--labels` from the instance name.
6. **Turn-in-flight persistence** (from `session-persistence.md` §6.4): a
   `:running` session interrupted by death is still a tombstone, so a bank that
   loses a worker loses that turn — the record survives, the turn does not.
7. **`approve-tool`'s whitelist is process-wide**, so a worker's approvals are not
   per-session. Matters more in a bank than on a desktop.

---

## 7. Where it is pinned

| what | how |
|---|---|
| a named spine registers itself with role/labels/capacity | `scripts/spine-bank-test.clj` |
| liveness derived (alive / dead / **unknown**), prune keeps the unknown, 0600 JSON | `scripts/registry-test.clj` |
| the four refusals and the two clocks; `0` disables | `scripts/auto-park-test.clj` |
| a real spine auto-parks its own idle session | `scripts/spine-bank-test.clj` |
| stickiness, least-loaded + deterministic, degradation with a notice, the relay, dead-spine answers refused | `scripts/orchestrator-test.clj` |

All wired into `.gitlab-ci.yml`'s offline step.