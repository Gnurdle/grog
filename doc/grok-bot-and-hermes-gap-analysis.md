# grog vs. Grok Bot vs. Hermes — capability comparison, gap analysis, and optional plans

**Written:** 2026-11-19. **Version read:** grog `0.4.9` (`/d/gni/grog`, tip `3bad44f`).
**Sources:** xAI's own docs (`docs.x.ai/grok-bot/*`, fetched 2026-11-19: overview,
how-grok-bot-works, skills-routines-and-automations, approvals-security-and-privacy,
files-and-results, team-bots); **hermes-agent at its CURRENT head `9f4767748`
(2026-11-19 18:18, worktree `/d/hermes-current` — a first draft of this document read
`ca192cfb` from 2026-05-20, six months stale, and every mechanism it cited has since
changed: see §2.0); and grog's own source read directly.

> **A correction this document carries.** The first pass read the local `/d/hermes-agent`
> clone at `ca192cfb` (2026-05-20, v0.14.0) believing it was current. It was not. The
> re-read against `9f4767748` changed the *shape* of the recommendation in two places —
> the review fork now carries a **token budget** (0.75 of the fork's window, capped at 600k) and a **turn-supersede wait**, the curator now **defaults to
> offline** — and **added** two mechanisms the old tree did not have (lock, read-before-
> write) that grog should adopt *ahead of* self-authorship rather than after. §2.0 lists
> every difference, and the plans in Part 3 are written against the current tree.

This is the same question asked twice — *"how do we get to what they have?"* — with two
different answers, because the two products are **not** the same kind of thing:

- **Grok Bot is a managed product.** Own cloud computer per account, always-on,
  connected SaaS apps, approval cards, a marketplace. Copying it means **building a
  platform** (accounts, OAuth apps, browser automation, a scheduler that outlives the
  laptop). Most of what it has is *infrastructure grog deliberately does not want*.
- **Hermes is a peer.** Same shape as grog — a local agent loop, skills on disk, a
  memory file, cron, subagents. Copying it means **copying design decisions**, which is
  cheap, and there is exactly one of them grog genuinely lacks and should want: **the
  loop that writes its own skills.**

So the plan is asymmetric on purpose:

| | Grok Bot | Hermes |
|---|---|---|
| What the gap actually is | a **platform** grog isn't building | **specific mechanisms** grog could adopt |
| Copy the whole thing? | no — it contradicts grog's design | mostly yes, they are peers |
| Where the real work is | **2 exclusive plans** (9 mail-send, 13 approvals) + 4 shared (0, 5, 8, 11) | **8 exclusive plans** (1, 2, 3, 4, 6, 7, 10, 12) + the same 4 shared, **one urgent (0)** |
| Differentiation | grog's local-first + portability is the *reason to exist* | grog's write-side verification is *already better* — keep it and don't lose it |

---

# Part 0 — What grog actually is today (measured, not assumed)

Read from `/d/gni/grog` at `3bad44f`. Numbers here were checked by running code, not
by reading docs — where the docs and the code disagree, the disagreement is called out.

## Runtime

| Thing | Today |
|---|---|
| Agent loop | **grog's own** (`src/grog/agent/loop.clj`, 763 lines) — ECA is legacy, no live consumer |
| Transport | one OpenAI-compatible streaming `/v1/chat/completions` wire (`agent/transport.clj`) |
| Spine | `grog.server` (1192 lines) — NDJSON JSON-RPC over a **unix socket (0600)** + TCP loopback with a token; publishes endpoints in `~/.config/grog/endpoints/default.json` |
| Clients | Electron desktop only (`clients/web`) — one client of the spine; closing it detaches |
| Sessions | **files** — `~/grog-projects/<proj>/state/sessions/<uuid>.edn`, auto-parked, resumable, full tool log in the record |
| Projects | first-class: `~/grog-projects/<proj>/` with `notes/`, `dialog/`, `state/`, `jobs/`, `tasks.edn` |
| Tools | ~78 MCP tools in **one** `grog-mcp` JVM + 15 unprefixed loop tools, **lazily loaded** above 20 (`tool_search`) |
| Memory | `grog-memory` text-snapshot kv store (`mem.edn`), 16 `assoc_*` tools, **per-project**, with `${key}` references (depth 5, cycle-safe) and a reserved `global` store |
| Skills | directories `<root>/<id>/{skill.edn,SKILL.md}`; roots from `:skills :roots`; `list/read/save/delete_skill` |
| Scheduling | `:chron` — interval strings in `grog.edn`, **in-process**, stderr output |
| Jobs | `/jobs` — per-project queue, drained by **asking** (`/jobs next`), not autonomously |
| Tasks | per-project `tasks.edn`, `/tasks`, **never run on their own** (deliberate) |
| Subagents | `spawn_agent` — isolated message list, same approval gate, **same model**, returns only the answer |
| Approval | `:approval :none|:mutating|:all`; dialog **Approve / Approve tool / Reject / YOLO**; persistent allowlist in `~/.config/grog/approved-tools.edn` (bare tool names, no scope) |
| Secrets | OS keyring **only** (`service = "grog"`); no file fallback; `with_api_key` injects a secret into an HTTP call the model never sees |
| Verification | **writes re-read and report what was measured** — `write_file`, `edit_file` (`verified`, diff, or a hard error with the actual content) |
| Evals | `evals/` — trajectory + end-state scoring, with honest/cheat fixtures that must separate |

## On-demand vs. always-on — the honest summary

grog today is **on-demand with a persistence layer**: sessions, memory, notes, skills and
task lists all survive a reboot *by file*, but **nothing runs while the user is absent**
except `:chron`, which only ticks while the spine runs and prints to stderr. That is the
single biggest structural difference from both comparators, and the plan below does not
try to remove it wholesale — it makes the one part worth having (a routine with a real
output surface) real, and leaves the rest alone.

---

# Part 1 — grog vs. Grok Bot

## 1.1 What Grok Bot actually is (from xAI's own docs)

Not a chatbot: an **always-on agent with a cloud computer**, sold per-seat.

| Capability | Detail from the docs |
|---|---|
| **Cloud computer** | One **shared** persistent cloud computer per account — browser, filesystem, terminal. All your Bots share it. Each Bot gets its own *screen*; sign in once and every Bot is signed in. |
| **Always-on** | Routines run in the cloud while your laptop is closed. Runs continue after you close the lid and notify on completion. |
| **Multiple named Bots** | Each Bot: one job, its own memory, own routines. A **primary Bot** coordinates the rest; bots call each other and hand off work. |
| **Memory** | Per-Bot memory (preferences, rules, a **dated work log**). A few facts (name, time zone) are shared across all Bots. The Bot decides what to remember; you can ask it to remember/fix/forget. Logins and cards are kept **out** of memory, in Vault. |
| **Skills** | Reusable instruction sets. Saved by asking ("save the process we just used as a skill"), available across Bots. Publishable to a team with a **required description**; Sync/Copy link/Unpublish. **Private skills library is shared by all your Bots.** |
| **Teach a task** | Record a **browser** workflow (up to 10 min, no audio) → a draft skill → test → schedule. "Gradually enabled." |
| **Routines** | Schedule **or** event trigger: Slack message/phrase/reaction/any-message, GitHub/Linear/Sentry/PagerDuty events, email to the Bot's own address, **webhook** (URL + bearer key + header). ≥5 min apart; 50 routines/Bot; 300 runs/hour total, 200/routine. Run history (20/route). Test button. New routines don't run for past events. |
| **Approvals** | **Auto Review** (model-based) on every action, default on. **Custom Rules**: up to 20 "Allow automatically" + 20 "Ask first" (Ask first wins), each ≤1000 chars, described in **plain words** ("reply to emails"). Built-in safety checks always apply. Cards expire after 30 min for background work, never for chat. |
| **Vault / secure sign-in** | Saved logins + cards fill the page **without the model seeing them**. Order: Vault → 1Password → Secure Form (asks you). API keys via a masked secure-secret card. **Take over the computer** for SSO/passkey/CAPTCHA. |
| **Team Bots** | Owner / Manager / Collaborator. Shared apps, secrets, skills, files; **private per-person chats**. Learnings become suggestions a Manager approves. Shared connector = everyone acts as one account. |
| **Marketplace** | Prebuilt Bots (Overheard, Tradbot, Meeting Recap Deck, Pitch Deck Coach) + `tinkabot` (wraps an API into a plugin with an MCP server + skills, tests it, publishes on approval). |
| **Surfaces** | Desktop, mobile, **Slack** (channel/thread/DM), **Microsoft Teams**, **X** (`@bot`), group chats, **Google Meet / Zoom / Teams calls**, voice call / voice note. |
| **Files & results** | Attach up to 20/message (images 25 MB, docs 250 MB, video 1 GB); move files to/from Drive/OneDrive/SharePoint/Gmail/Outlook; image + video **generation**; artifact cards. |
| **Audit** | Records every tool call and how it ended, the decision that allowed/refused it, connector calls, shell commands, browser navigations, routine runs, guardrail interventions, skills read, work handed to subagents. |
| **Enterprise** | Org deploy, Okta Verify/FastPass, private networks, **TLS-inspecting proxies**, inference hooks, managed computers, Auto Review required by admin. |

## 1.2 The gap table

Legend: **●** has it · **◐** partial / a different shape · **○** does not have it.
"Deliberate" means grog's design says *no*, not *not yet*.

| # | Capability | Grok Bot | grog | Verdict |
|---|---|---|---|---|
| 1 | Runs while the user's machine is off | ● cloud | ○ (only `:chron`, in-process, stderr) | **gap** — worth closing once, narrowly (Plan 8) |
| 2 | Named persistent agents with their own memory and job | ● | ◐ projects are the unit; sessions persist but are not named agents with a standing job | **gap** — small, and grog's model is arguably better (#R2) |
| 3 | Scheduler with a real schedule language + run history | ● ≥5 min, tz-aware, run history | ◐ `:chron` interval strings, no history, stderr only | **gap** — cheap (Plan 8) |
| 4 | **Event triggers** (webhook / Slack / GitHub / email) | ● | ○ (`grog.orchestrator` intake exists, **no HTTP face**) | **gap** — cheap-ish; the orchestrator was built for exactly this (Plan 8) |
| 5 | Routines paused/resumed/tested from a UI | ● | ○ | **gap** — thin UI over #3/#4 |
| 6 | Connected SaaS apps (Gmail, Drive, Calendar, Slack, Notion) | ● managed connectors | ◐ IMAP **read** (13 tools, no SMTP), GitLab, Odoo, Alpaca — **no OAuth app-connector model** | **partial gap** — grog's are direct APIs, not connectors. Closing it is a platform decision (#R1) |
| 7 | Write-side actions in those apps (send mail, post to Slack) | ● | ○ IMAP is deliberately read-only ("outbound sending is SMTP, out of scope") | **gap with a reason** — mail *send* is the highest-value single one (Plan 9) |
| 8 | Browser automation of arbitrary sites (the "cloud computer") | ● shared Chromium + sign-in propagation | ○ none | **deliberate no** — grog is local-first (#R1). A *local* browser tool is a separate, cheap option (Plan 11) |
| 9 | Secure credential injection into a **page** | ● Vault fills without the model seeing it | ◐ `with_api_key` injects into an HTTP **call** — same principle, narrower surface | **grog is at parity in kind, narrower in reach** — and grog's version is the more honest one (see R3; reach is Plan 13) |
| 10 | Model-based approval review (Auto Review) + plain-word rules | ● | ○ (policy is `:mutating` / `:all` / `:none` + a bare-name allowlist) | **gap** — the *rules* are worth taking, the *classifier* is not (Plan 13) |
| 11 | Approval card with *scope* (target, values, "can't be undone") | ● | ◐ `summarize` gives one line; no scope, no irreversibility warning | **gap** — small, high value (Plan 13) |
| 12 | Approval cards that expire for **background** work only | ● 30 min background / never chat | ◐ one timeout for everything (`answer-timeout-ms`, rejects) | **gap** — small (Plan 13) |
| 13 | Approvals answerable from Slack/Teams by the asker only | ● | ○ (desktop only) | **gap** — falls out of Plan 5 |
| 14 | Skill can be **published to a team** with a required description | ● | ○ (roots are local paths) | **deliberate-ish** — grog's transfer model is `git`, which is better; but the *description is required to publish* is a good rule (#R4) |
| 15 | **Teach a task** by recording a browser workflow | ● (gradual) | ○ | **not worth it** — grog has no browser; the honest core is Plan 1b (a skill written from a completed task) |
| 16 | Bot-to-bot calls, handoff, primary coordinator | ● | ◐ `spawn_agent` is one-shot, same model, answer-only — **no** agent-to-agent call, no named coordinator | **gap** — and grog's `orchestrator` is the right home (Plan 5) |
| 17 | Multiple surfaces (mobile, Slack, Teams, X, voice) | ● | ○ desktop only; **orchestrator's transports are the designed-but-unbuilt part** | **gap** — one surface is worth building (Plan 5) |
| 18 | Group chat with an agent | ● | ○ | **gap** — needs #5 |
| 19 | Voice in *and* out | ● both, plus calls | ◐ push-to-talk **input only** (`grog.voice`, needs your own whisper) | **partial** — TTS is cheap (Plan 11) |
| 20 | Image / video **generation** | ● | ○ (imaging is read/analyse only) | **gap** — cheap, one API call behind a tool (Plan 11) |
| 21 | Artifact/file transfer into the apps you use | ● Drive/OneDrive/SharePoint/mail | ◐ files on disk only | **covered by rows 6–7 above** |
| 22 | **Audit trail** of every tool call + the decision that allowed it | ● (enterprise) | ◐ sessions persist the tool log; **the approval decision is not recorded** | **gap, small and important** (Plan 13) |
| 23 | Team roles (owner/manager/collaborator) + reviewed learnings | ● | ○ projects are files and git; **learning review is a human reviewing a diff** | **grog is different and defensible** (see R2; review is Plan 4) |
| 24 | Marketplace of prebuilt agents | ● | ○ (skills are directories you clone) | **deliberate no** |
| 25 | Inference hooks, TLS proxies, org policy | ● | ○ | **deliberate no** (single-user local) |
| 26 | Portable capability: secrets never travel, work does | ● config copy, but **not** portable state | ● **this is grog's core invariant** (`operating-model.md` §8) | **grog leads** (see R2) |

Counted honestly, of 26 rows: **15 are gaps grog could close** (rows 1–5, 7, 10–13, 16–18,
20, 22) · **5 are partial** in a way that is grog's own shape rather than a deficit (6, 9, 19,
23, and 21, which rows 6–7 cover) · **3 are deliberate no's** (8, 24, 25) · **1 is
deliberate-ish** (14) · **1 is not worth building** (15) · and **1 is a lead** (26).
Copying Grok Bot wholesale would delete grog's reason to exist; copying it **selectively**
would not.

## 1.3 Where grog is already ahead — do not lose these

These are not politeness; each is a property Grok Bot's docs *cannot* claim:

1. **The write is measured, not claimed.** `write_file` and `edit_file` re-read and
   report `verified` with a diff, or fail with the file's actual content. Grok Bot's docs
   describe an approval system for *actions*, not a verifier for *writes*. `evals/`
   extends the same idea to behaviour — including cases that **must fail** (`variant cheat`).
2. **The capability is data and it travels; secrets never do.**
   `operating-model.md` §8. Grok Bot's Team Bot shares apps, secrets, skills and files
   with everyone who can use it — by design, and its own docs warn about it. grog's
   project → skill promotion with a git diff is the stronger model.
3. **Nothing leaves the machine unless you said so.** No cloud computer, no account, no
   vendor in the path. `brave_web_search` and `with_api_key` are the only outbound calls,
   and both are explicit.
4. **The approval is in *your* trust model, not a vendor's classifier.** Grok Bot's Auto
   Review is model-based and on by default; grog's gate is a local policy plus a dialog
   you own (`:approval`, `approved-tools.edn`). Adding plain-word rules (Plan 13) gets the
   ergonomics **without** handing the decision to a remote model.
5. **A stale pair refuses rather than lies.** `grog.wire/protocol-version` — a mismatched
   client/server returns `-32002` and nothing else, because "answering everything and
   meaning something else" is worse than an outage. That is a maturity Grok Bot's
   always-on cloud cannot have, because there is no pair to mismatch.

---

# Part 2 — grog vs. Hermes (and writing its own skills)

## 2.0 What changed between the two readings (the correction)

The first pass read `ca192cfb` (2026-05-20, v0.14.0). The current head is `9f4767748`
(2026-11-19 18:18). Six months, 2305 files, +762k/−271k lines — and every file this
analysis rests on was rewritten (`agent/curator.py` 2259 lines changed,
`agent/background_review.py` 1919, `tools/skill_manager_tool.py` 1516,
`tools/skills_guard.py` 1682, `tools/skills_hub.py` 3666). What that changes, in the
order it matters to grog:

| Mechanism | At `ca192cfb` (what the first draft said) | At `9f4767748` (current) | What grog should take |
|---|---|---|---|
| **Review fork budget** | unbounded replay of the conversation snapshot | a **token budget**: 0.75 of the fork's resolved context window, capped at **600k** (`_REVIEW_MAX_INPUT_TOKENS_CAP`), 120k fallback when the window is unknown; **`None` = unlimited**; also a **digest tail** (`_digest_history`, last 24 messages) on the **routed** path (a different model) rather than the whole snapshot | the budget, not the fork alone — grog's `context.clj` already derives a budget, so this is a **reuse**, not a build |
| **Turn supersede** | the review ran after the turn, nothing bounded it | `turn_waits_for_background_work(...)` + `_TurnWait`: a turn **no person asked for** (a plugin-injected message) lets running background work finish for up to **120 s**; a person's turn **supersedes it at once**. A **2 s** cancel timeout | this is the rule grog would get wrong — an auto-triggered review must never make the user's next turn wait |
| **Review config** | always on, no gate | `background_review.enabled` **fail-open** (a broken config WARNs rather than silently disabling) **but off for a finite gateway turn** (`chat -q` / `-z`) and for a **safe worker** — because the exit takes the daemon thread with it | fail-open + the finite-turn carve-out, both for reasons grog shares |
| **Review routing** | the parent's runtime | a **separate resolved runtime** (`_resolve_review_runtime`): a cheap aux model by default with per-slot overrides and a **warn on fallback to the parent's route** | a `:skills :review-model` slot — grog has one model per session, and this is the one place a second is justified |
| **Provenance** | `created_by: "agent"` set only by the review fork | a **ContextVar write-origin** (`tools/skill_provenance.py`): `foreground` vs `background_review`, plus an **orthogonal attendedness** flag (`is_unattended_review()`) so a **user-requested `/refine`** is still a background review for every guard, but not "unattended" | the two-axis split. grog needs `:created-by "agent"` **and** "was a human watching" as separate facts |
| **Curator default** | forks an **aux-model** consolidation by default | **`DEFAULT_CONSOLIDATE = False`** — the deterministic prune **always** runs; the LLC fork is **opt-in** (`curator.consolidate`, or `--consolidate` per run) | this **confirms** grog's instinct: deterministic first, LLM second, off by default |
| **Curator cadence** | stale 30 d / archive 90 d | **stale 14 d / archive 30 d** — the same lifecycle, twice as aggressive | the cadence is a config value, not a mechanism; take the shape |
| **`skill_manage` shape** | one flat object with all actions' args | **per-action schemas** (`_op_schema`, `additionalProperties: false`) so a **grammar-constrained backend can refuse another action's text slot outright**; **atomic** across touched skills (any failure rolls every skill back) | the per-action schema, for a concrete reason grog has: a small local model picks the wrong arg slot |
| **Read-before-write** | none | **ENFORCED**: `skill_manage` refuses a `patch`/`edit` unless `skill_view(name)` was called **during this review**, and refuses overwriting an existing support file unless that file was read; **content quoted earlier in the transcript does not count** | the strongest idea in the current tree for grog — see Plan 2 |
| **Lock vs pin** | a single `pinned` flag | `pinned` (exempt from auto-transitions) **split from** `lock` (`hermes curator lock`): a locked skill refuses `skill_manage` writes **entirely**, and the review must **not recreate it under another name** — it puts the change in its **summary** instead | both, and the "do not recreate under another name" rule is the one grog's own history demands |
| **Review writes** | inline | **every touched skill rolled back on any failure** (atomic), and `delete` routed through `_background_review_delete_guard` | atomicity + the delete guard |
| **Hub trust** | 3 trusted repos | **10 trusted repos** (adds NVIDIA, wandb, qdrant, pinecone-io, makenotion, Airtable, Shopify) + **signed NVIDIA skill artifacts** (`skill.oms.sig`) + a **scanner version** (`skills-guard-v16`) + credential-aware patterns (`SKILL_ONLY_PATTERNS`, `raise_provider_key_reads`) + `mask_negated_forget` | still **R5 (build no hub)** — but the scanner's own docstring now states its **known gap**: regexes cannot tie a write call to a **dynamic destination**, and it names the fix as "a fourth *mechanical* tier". That is the argument, from Hermes itself, that a **reviewable diff** beats a scanner |
| **Session recall** | FTS5, 3 shapes | **4 shapes** (discovery / scroll / **read** whole-or-head-tail / browse), **adaptive detail** hydrating only the top hit, hidden `kanban|subagent|tool` sources, and **`cron` demoted not excluded** — bare BM25 starved user sessions behind cron vocabulary ("recall blindness", #19434) | the **demotion** rule. grog's `thread.edn` has the same pollution: a `[chron]` turn every hour would dominate a keyword scan |
| **Skills nudge trigger** | `_skill_nudge_interval` 10 **tool iterations** | unchanged (10), now read from `skills.creation_nudge_interval` | parity |
| **Terminal backends** | 7 | 7 (unchanged) | parity |
| **Tool count** | 64 | 64-ish + new `wake_word`, `voice_live`, `working_diff` modules | grog's ~78 is comparable; the gap is *kind*, not count |

**The three that change grog's plan**, stated plainly:

1. **Budget the review, and never let it block a person's turn.** The first draft implied a
   fork and a prompt. The current tree shows the fork needs a **token budget derived from the
   window**, a **digest tail instead of the whole snapshot**, and a **supersede rule** that
   distinguishes a turn a person asked for from one a plugin injected. Plan 1b is rewritten
   accordingly, and the safety half became Plan 1a.
2. **`lock` is not `pin`, and read-before-write is enforced.** These are two independent
   safety mechanisms, and both fix failures grog's own tree has already paid for: an
   agent re-deriving a file from a **stale transcript** (which is exactly
   `mistake.2026-10-14T11:41:11Z.eca-edit-file-silent-noop`'s family), and an agent
   **recreating a skill under a new name** to get around a refusal. Plans 2 and 3 absorb both.
3. **The curator defaults to deterministic-only and grog's instinct was right.** The first
   draft described an LLM consolidation pass as the main event. In the current tree the prune
   is what always runs, the LLC fork is **opt-in**, and the LLM's job is narrower than the
   first draft implied. Plan 4 is **smaller** than it was, and Plan 1b is the bigger one.

## 2.1 What Hermes actually has at `9f4767748`

Hermes is a peer: Python, local loop, skills on disk, a memory file, cron, subagents, a
messaging gateway. Read from the current worktree at `/d/hermes-current`.

| Area | Hermes (current) |
|---|---|
| **Skills** | `SKILL.md` with **YAML frontmatter** (agentskills.io-compatible); categories as directories; **support files** in `references/`, `templates/`, `scripts/`, **`assets/`** |
| **Skill tool** | one `skill_manage` whose ops are **per-action schemas** (`additionalProperties: false`, so a grammar-constrained backend refuses another action's slots): `create` / `patch` / `edit` / `delete` / `write_file` / `remove_file` / `write_file`+`assets/`; **atomic** across every touched skill (a failure rolls all back); **read-before-write ENFORCED** (a `patch`/`edit` needs `skill_view(name)` *during this review*; an existing support file must be read before overwrite; **earlier transcript content does not count**) |
| **Provenance** | a **ContextVar write-origin** (`foreground` vs `background_review`) **plus** an orthogonal **attendedness** flag: a user-requested `/refine` is still a background review for every guard, but not "unattended". `created_by: "agent"` set only by the review fork |
| **Telemetry** | sidecar `~/.hermes/skills/.usage.json` — `use_count`, `view_count`, `patch_count`, `last_activity_at`, `state`, `pinned`, `archived_at`, `created_by` |
| **Lifecycle** | **active → stale (14 d) → archived (30 d)** → **`lock`**; archive to `.archive/` (restorable), **never delete**; `pinned` exempt from auto-transitions; **`lock` refuses `skill_manage` writes entirely** and the review must **not recreate it under another name** — it puts the change in the **summary** instead |
| **Curator** | `agent/curator.py` (1208 lines) — **inactivity-triggered** (not cron): the **deterministic prune always runs**; the **LLM consolidation fork is opt-in** (`DEFAULT_CONSOLIDATE = False`, `curator.consolidate`, `--consolidate`). Verbs: pin / archive / consolidate / patch. `hermes curator status|run|pause|resume|pin|unpin|lock|archive|restore|prune|backup|rollback` |
| **Self-review** | `agent/background_review.py` (1499 lines) — after a turn, if `_iters_since_skill >= skills.creation_nudge_interval` (default **10** tool iterations), forks the agent with a **whitelist of memory + skill tools**, replays a **digest tail** (last ~24 messages), and asks "should any skill/memory be saved or updated?" Bounded by a **token budget** (0.75 of the fork's window, cap **600k**, 120k fallback). A turn **no person asked for** waits for running background work up to **120 s**; **a person's turn supersedes at once** |
| **The review prompt** | preference order: (1) **patch a currently-loaded skill** — *including hand-written, installed, bundled and pinned ones* (only `lock` refuses), (2) patch an existing umbrella, (3) **add a support file** under an umbrella, (4) create a new **class-level** umbrella. Plus **read-before-write**, plus a **lesson-layer block** (procedure first; a pitfall is a rule + one clause of WHY; no PR numbers/dates; **the same lesson twice is ONE rule**; always-on rules live in SKILL.md, `references/` is depth only, **named by topic never `<date>-<incident>.md`**; fix in place, don't append "UPDATE:"), plus a **do-not-capture** list that now also covers **unresolved failures** (never present an untested sequence of failures as "best practice") |
| **Hub** | `skills_hub.py` + `skills_guard.py` (**scanner v16**): **10** trusted repos, **signed NVIDIA artifacts** (`skill.oms.sig`), credential-aware patterns, `mask_negated_forget`, quarantine → scan → **trust-aware allow/block**, audit log. Its own docstring records the **known gap**: regexes cannot tie a write call to a **dynamic destination**, and names the fix as "a fourth *mechanical* tier" |
| **Recall** | `session_search` over the SQLite session DB — **4 shapes** (discovery via FTS5 deduped by lineage with **adaptive detail on the top hit** / scroll around an anchor / **read** whole-or-head-tail / browse); hides `kanban|subagent|tool` sources, **demotes `cron`** rather than excluding it; **zero LLM cost** |
| **Memory** | `MEMORY.md` + `USER.md`, bounded, `§`-delimited entries, **frozen snapshot in the system prompt** so the prefix cache survives (`agent/memory_manager.py`); one external provider at a time |
| **Cron** | real scheduler in the gateway daemon (`cron/scheduler_*.py`, split into tick / thread / worker-env / worker-failure / worktree-maintenance / store-health / unreachable-retry); duration / "every" phrase / 5-field cron / ISO one-shot; per-job `skills`, **`script` pre-run data collection**, `context_from` chaining, `no_agent`, **suggestions**; delivery to any platform |
| **Triggers** | `hermes webhook subscribe ... --events pull_request` (GitHub), API triggers |
| **Subagents** | `delegate_task` (3440 lines changed since the old read) — **batch/parallel**, per-child toolset restriction, **blocked tools** (no recursion, no clarify, no memory write, no send_message, no execute_code), `max_spawn_depth`, `max_concurrent_children`, **non-interactive approval callbacks** so a child can't deadlock the parent TUI |
| **Gateway** | Telegram, Discord, Slack, WhatsApp, Signal, Matrix, Mattermost, email, SMS, Feishu, DingTalk, WeCom, Home Assistant, webhook, API server |
| **Plugins/hooks** | ~20 lifecycle hooks (`pre_tool_call`, `post_tool_call`, `pre_llm_call`, `on_session_end`, `pre_approval_request`, `pre_gateway_dispatch`, …), custom tools, `hermes <plugin>` |
| **Terminal backends** | local, Docker, SSH, Singularity, Modal, Daytona, Vercel Sandbox — **serverless persistence** (hibernate when idle) |
| **Other** | browser, computer_use, kanban, image/video gen, vision, TTS (+ **streaming / speaker / delivery / lifecycle / local** split), transcription (+ whisper.cpp), **wake_word** (`hey_hermes.tflite`), voice_live, working_diff, MoA, HomeAssistant; context compression; skills slash-commands injected as a **user** message to keep the prefix cache |

## 2.2 The gap table

| # | Capability | Hermes | grog | Verdict |
|---|---|---|---|---|
| 1 | **The loop writes its own skills, unprompted** | ● `background_review`, every ~10 tool iters, whitelisted tools, aux model, token-budgeted | **○ — and see the defect below** | **the one urgent gap** (Plans 0, 1a, 1b) |
| 2 | Write **only** what the agent created; never touch the user's | ● `created_by: agent` provenance | ○ (no provenance at all) | **gap** — Plan 1a is exactly this, and it comes *before* Plan 1b |
| 3 | **Patch** a skill instead of rewriting it | ● `patch` by `old_string`/`new_string` — the preferred path | ○ `save_skill` **overwrites** the whole `SKILL.md` | **gap** (Plan 2) |
| 4 | Support files: `references/`, `templates/`, `scripts/` **read and used** | ● written via `write_file`, pointed at from SKILL.md | ◐ **written** (they exist under skills, e.g. `prove-it/scripts/key-order-check.bb`) but **the loader reads only SKILL.md** | **gap** (Plan 2) |
| 5 | Usage telemetry per skill | ● `.usage.json` | ○ | **gap** (Plan 3) |
| 5b | **Read-before-write** + **lock** vs **pin** + atomic rollback | ● enforced in `skill_manage` | ○ (`save_skill` overwrites from whatever is in context) | **gap — the highest-value one in this row set** (Plan 2) |
| 6 | Lifecycle + archive (never delete), pin | ● active/stale/archived/pinned | ○ (`delete_skill` is a hard recursive delete) | **gap** (Plan 3) |
| 7 | Background curator / consolidation | ● prune always, LLC fork **opt-in** + backups + rollback | ○ | **gap, and smaller than it first looked** (Plan 4) |
| 8 | Skill listing injected into the prompt | ● listing + trigger metadata | ◐ `grog.core` (main chat) injects an inventory; **the agent loop does NOT** — its prompt is fixed (see defect) | **gap** (Plan 1b) |
| 9 | YAML frontmatter, `platforms:`, `metadata.hermes.related_skills` | ● | ○ (`skill.edn` EDN map — fine, different shape) | **not a gap** — grog's EDN manifest is as good |
| 10 | Hub: install from GitHub + security scan | ● quarantine → scan → trust-aware install | ○ (skills are cloned by git) | **partial** — grog's git-clone-then-review is *safer*; don't build a hub (#R5) |
| 11 | `session_search` over past conversations | ● 4 shapes, FTS5, **cron demoted** | ◐ `project_search` is a keyword scan over notes + dialog — no FTS index, no anchors/bookends, **no source demotion** | **gap** — small (Plan 6) |
| 12 | Memory frozen in the system prompt to preserve the prefix cache | ● | ◐ memory is a **tool** (`assoc_*`), read on demand; **no frozen snapshot** — so no prefix-cache guarantee | **different, arguably better** (#R6) |
| 13 | Cron in a **daemon**, with delivery + per-job script + chaining | ● gateway daemon | ◐ `:chron` in the spine, stderr, no history; `/jobs` is drained by asking | **gap** (Plan 8) |
| 14 | Event triggers (GitHub webhook, API) | ● | ○ | **gap** (Plan 8) |
| 15 | Parallel subagents, per-child toolsets, spawn depth | ● batch, blocked tools, depths | ◐ `spawn_agent` is **serial, same model, no toolset restriction, no depth limit** | **gap** (Plan 7) |
| 16 | Messaging gateway (Telegram/Slack/WhatsApp/…) | ● 20+ platforms | ○ **designed** in `grog.orchestrator` (transports unbuilt) | **gap** (Plan 5) |
| 17 | Lifecycle hooks / plugins | ● ~20 hooks, custom tools | ○ | **gap** — arguably the cheapest big win (Plan 10) |
| 18 | Terminal backends (Docker/SSH/Modal/Daytona) | ● 7 | ◐ local only (`shell`) | **deliberate** for now — but Docker is cheap and is a real safety win (Plan 12) |
| 19 | Context compression / insights / usage | ● | ● derived budget + distill-and-retry (grog's own, arguably more correct) | **parity** |
| 20 | 64 tools incl. browser, computer_use, kanban, vision, TTS, image/video gen | ● | ◐ ~78 MCP tools, heavier on **documents/enterprise data**, no browser, no TTS, no generation | **partial** — fill the cheap ones (Plan 11) |
| 21 | Model fallback chains, provider breadth | ● | ● 24 providers + recents | **parity** |

Counted: of 22 rows, **14 are gaps** (1–8, 5b, 11, 13–17), **2 partial** (10, 20), **2 parity**
(19, 21), one is "not a gap / different shape" (9), one is **different and better** (12).
The sharpest reading: of the 14, **9 are skill-related** (1–8, 5b) — and those are the 9
that make a skill library *live* rather than just *exist*. grog has the storage; Hermes has
the **lifecycle**, and its two most recent additions (read-before-write, lock) are **safety**
mechanisms grog should adopt **before** self-authorship, not after it.

---

## 2.3 The defect this comparison found (fix before anything else)

This is not a gap — it is a **live contradiction** between grog's docs and grog's loop,
and it is the exact thing the user's question is about.

**What the docs and the main chat say:** `SOUL.md` (and `README.md`) say the four skill
tools `list_skills` / `read_skill` / `save_skill` / `delete_skill` are "grog's own local
toolbelt, enabled whenever `:skills :roots` is set". `grog.core` does attach them
(`core.clj:717–721`, the main-chat belt).

**What the agent loop actually has:** only **one** session tool, `skill`, wired at
`client/loop.clj:545–557`, whose loader is:

```
(requiring-resolve 'grog.skills/render-skill-for-prompt)
```

**`render-skill-for-prompt` does not exist** in `src/grog/skills.clj` — nor anywhere in
the tree. It was never defined; `git log -S` shows the symbol only entering with the
`require` that calls it (`0ee93df`, 2026-10-19). `requiring-resolve` throws, the `try`
catches it, and the fallback branch runs for every call.

**Measured** (run against the live tree, `clojure -M`):

```
:with-id  "no skill loader available for \"prove-it\" (grog.skills exposes no renderer)"
:no-id    "available skills: , , "
```

Both branches are broken:

- **Loading by id never works *on the loop*.** The agent asks for `prove-it` and is told
  the loader does not exist. All four skills on this machine are unreachable from a loop
  session — including `prove-it`, whose entire SKILL.md is a verification discipline.
  (The **main-chat** belt is fine: `read_skill` returns 3517 chars for `prove-it` and 7546
  for `procedures` — measured. So this is a *loop* defect, not a skills defect, which is
  exactly why nobody noticed it: the path that works is the one a human tries.)
- **Listing without an id prints empty names.** `(map :id recs)` is applied to the
  **result map** `{:by-id … :errors … :roots …}`, not to its `:by-id` **values** — so
  every id stringifies as `""`. The agent is handed `"available skills: , , "`.

And the loop carries **no `save_skill` at all**, which `SOUL.md` acknowledges in prose
("There is no `save_skill` there, so a skill is written the plain way") — but that prose
is a **workaround for a missing tool**, and it is only sound because `write_file` happens
to work. So on the agent loop today: **a skill cannot be read, cannot be listed correctly, and
cannot be written by the purpose-built tool** — while the *main chat* can do all three.
The two halves of grog disagree about whether skills work, and the agent half is the new
one (`v0.4`, the loop that replaced ECA).

The irony is exact: grog's documented habit — *"a tool that lies is worse than a tool
that fails"* (`agent/tools.clj` header) — is inverted here. This tool **fails correctly
and nobody noticed**, because nothing tested it. `evals/` has four cases; none is a skill.
That is the real finding: **the skill surface has no test and no eval**, which is why a
nine-day-old dead loader shipped twice (`v0.4`, `v0.4.9`).

Fix is small and is Plan 0 below.

---

# Part 3 — The plans

Each plan is **independent and shippable alone** (that is the point: no plan is a
prerequisite of another except where stated). Ordered by *evidence × cheapness*, the same
ordering rule as `improvements/README.md`. Every plan names the grog failure it prevents —
anything I could not name a failure for, I left out.

| # | Plan | Target | Size | Why first |
|---|---|---|---|---|
| **0** | **Fix the skill tool on the agent loop** | both | **S** | a shipped surface is broken and unmeasured |
| 1a | **Provenance + read-before-write + atomic rollback** on the skill write path | Hermes | **S** | safety must precede autopilot — and it is the one item grog's own incident record demands |
| 1b | The loop writes its own skills (budgeted, digest tail, supersede rule) | Hermes | **M** | the one capability asked about |
| 2 | Skill patch + support files | Hermes | **S** | a rewrite loses the lesson |
| 3 | Skill telemetry + lifecycle (archive, `pin` **and `lock`**) | Hermes | **S–M** | makes #1b safe at scale, and `lock` is what stops a refusal being routed around |
| 4 | Background curator — **deterministic prune first, LLC fork opt-in** | Hermes | **M** | the library rots without it; smaller than it first looked |
| 5 | A second surface: orchestrator over HTTP + one chat transport | both | **L** | nothing else can reach grog |
| 6 | Session recall over `thread.edn` (FTS) | Hermes | **S** | grog already keeps the data |
| 7 | Parallel subagents with real toolset scoping | Hermes | **M** | the one serial bottleneck |
| 8 | Routines: a real schedule language, run history, webhook trigger | both | **M** | `:chron` is a demo, not a scheduler |
| 9 | Mail *send* (SMTP) as an explicitly-gated tool | Grok Bot | **S–M** | the single highest-value write action |
| 10 | Lifecycle hooks (the event seam) | Hermes | **S** | cheapest big win; unlocks most of the rest |
| 11 | Cheap tool parity: TTS, image gen, browser | both | **M** | real, and each is one tool |
| 12 | Docker as a terminal backend | Hermes | **S** | a safety boundary you can add cheaply |
| 13 | Approval ergonomics: plain-word rules, scoped cards, audit | Grok Bot | **S–M** | the best idea in Grok Bot's docs, without its classifier |
| R1 | *Rejected:* cloud computer / per-Bot cloud VM | Grok Bot | — | contradicts local-first |
| R2 | *Rejected:* named Bots + team Bots + marketplace | Grok Bot | — | projects + git already do it, better |
| R3 | *Rejected:* Auto Review as a model-based classifier | Grok Bot | — | adopt the *rules*, not the classifier (Plan 13) |
| R4 | *Adopted as a rule:* a skill needs a description to be publishable | Grok Bot | — | free, and grog already requires `:description` |
| R5 | *Rejected:* a skill hub | Hermes | — | git clone + review is safer |
| R6 | *Keep:* memory as a tool, not a frozen prompt snapshot | Hermes | — | differs on purpose; note the trade-off |

---

## Plan 0 — Fix the skill tool on the agent loop (S)

**Prevents:** an agent asking for a skill by name being told the loader does not exist,
then writing the skill it could not read. Measured above.

**Do:**

1. Give `grog.skills` a real renderer — the loader's contract is *"instructions as text
   for the model"*, which is what `run-read-skill!` already produces:
   ```clojure
   (defn render-skill-for-prompt
     "SKILL.md text for `id`, or the id list when `id` is blank."
     [skill-id]
     ...)  ; delegate to skill-body-text! / run-read-skill!, return the :body
   ```
   Or, if the intent is that the loop must **not** depend on `grog.skills`, change
   `client/loop.clj:547` to call `run-read-skill!` and parse its JSON — **one of the
   two, never both**, or the dead symbol comes back.
2. Fix `(map :id recs)` → `(map :id (vals (:by-id (discover-skill-records!))))`.
3. Add the **four tools to the loop's session belt**, not just `skill`:
   `list_skills`, `read_skill`, `save_skill`, `delete_skill` — the loop namespace must
   not route around `grog.skills`, it must use it. Then `SOUL.md`'s workaround paragraph
   ("there is no `save_skill` there") is deleted, because the reason for it is gone.
4. **A test that would have caught it** — `scripts/skills-test.clj` (there is none today):
   discover on a fixture root; `read_skill` on a real id returns the body and **not** the
   error string; `skill` with no id lists **non-empty** ids; `save_skill` then
   `list_skills` shows it; `save_skill` **truncating** is refused; `delete_skill` on a
   folder with no manifest is refused. Assert the **error string is absent** — the test must
   fail if the loader goes missing again.
5. **An eval case** `evals/cases/skill-roundtrip.edn` — trajectory: the agent is asked to
   load a named skill then promote a lesson; check the state (a file exists under the first
   root, with a valid `skill.edn`). With `:cheat` = an agent that *says* it saved one and
   writes nothing — which must fail.

**Cost:** a day. **Risk:** near zero; it is a rename plus a test.

---

## Plan 1a — Provenance, read-before-write, atomic rollback (S)

**Prevents:** the failure grog's own record already contains, in a new place. `edit_file`
solved it for files on 2026-10-14 and again on 2026-11-18: *a write that reports success
and changes the wrong thing is worse than a write that fails.* The skill surface has the
same hole and has had it all along — `save_skill` takes a whole `SKILL.md` **from the
model's context** and overwrites the file, and nothing checks that the model's copy is the
file's current content.

**Do:**

1. **`skill.edn` provenance** — `:created-by "foreground"|"agent"`, and `:attended
   true|false`. Written by the current write-origin, never inferred from location.
2. **Read-before-write, enforced in the tool** — `save_skill` (and `patch_skill` from Plan
   2) refuses unless `read_skill(id)` was called **in the current turn**; overwriting an
   existing support file refuses unless that exact file was read this turn. **Content quoted
   earlier in the conversation does not count.** The refusal names what to read, so it is
   always safe to retry — the same contract `edit_file` already has.
3. **Atomic across the write.** Every file a single call touches lands, or none does. grog's
   `move_file` already verifies the destination afterwards; this is the same discipline
   applied to a multi-file write.
4. **A test that would have caught it** — in `scripts/skills-test.clj` (Plan 0): write
   `SKILL.md` A, then attempt a `save_skill` **without** reading, and assert it is
   **refused**; then `read_skill` and assert it succeeds and reads back as written. Assert
   the refusal names the id. A test that only checks the happy path is the reason
   `render-skill-for-prompt` shipped dead twice.

**Cost:** 1–2 days. **Risk:** low, and it makes every later plan safer. **Do this before
1b**, because an autopilot writing from stale context is the `silent-noop` incident with a
longer fuse.

---

## Plan 1b — The loop writes its own skills, budgeted (M)

**Prevents:** the thing `SOUL.md` calls out and does not enforce — *"A session that
learns something and stores nothing has thrown it away."* Today that is a **prayer in the
prompt**, and the prompt is what a small local model deprioritizes first.

**Adopt Hermes' design, sized for grog:**

1. **Provenance.** `skill.edn` gains **two** fields, not one, because Hermes' current tree
   found they are orthogonal: `:created-by "agent"` (written **only** by the review fork,
   never by a foreground `save_skill`) and `:attended` (was a human watching?). A
   user-requested `/refine` is still an *unattended-origin* write for every guard that keys
   on origin, but it is **attended**, so the stricter unattended-only rules do not apply. One
   flag would have forced a false choice between the two; grog should not inherit that.

   **The safety half of this plan is Plan 1a, and it comes first.**
2. **A post-turn review, in the spine, disabled by default — budgeted, and never in a
   person's way.** The current Hermes tree is the spec here, and three of its rules are not
   obvious:
   - **Trigger:** a turn ended with ≥ `:skills :review-after-tool-iterations` (default 10)
     tool calls — Hermes' `skills.creation_nudge_interval`, unchanged since the old read —
     **or** the user corrected the agent. Reset the counter after each fork
     (`_iters_since_skill = 0`), or a long session forks on every turn.
   - **Fork:** `loop/run-turn!` with a **restricted belt** (memory + skill tools only —
     Hermes' whitelist), the conversation **digest tail** rather than the whole snapshot
     (Hermes keeps the last ~24 messages **when it routes to a different model**; grog has no
     excuse to replay a 794 KB `thread.edn`), **no event fan-out** (one summary line, not a second conversation),
     and `:approval :none` **but** a `write-root` pinned to the first skills root.
   - **Budget:** derive an input-token budget exactly as `grog.agent.context` already
     derives the session budget — 0.75 of the fork's window, hard-capped, `nil` = unlimited.
     Hermes' numbers are one instance of that rule, not a constant grog should copy.
   - **Supersede rule (the one grog would get wrong):** a turn **no person asked for** — a
     `[chron]` task, a job, a routine — lets running background work finish for up to a
     bounded wait; **a turn the user typed supersedes it at once**. Hermes goes further and
     binds this only around unattended turns, because the failure is symmetric: a review that
     makes the user's next message wait is worse than no review, and a review killed by
     every cron tick never finishes.
   - **Never for a finite run:** Hermes disables the review for one-shot gateway turns
     (`chat -q`) because the process exit takes the daemon thread with it — a review that
     reports into a dead process is a lie about what it did.
   - Model: the session's model (grog has one model); an optional
     `:skills :review-model` for the small-model case, and a **WARN when it falls back to
     the parent's route** rather than silently costing the parent's price.
   - Prompt: **port Hermes' preference order and its do-not-capture list nearly
     verbatim** — it is the best-written part of that codebase and it encodes failures
     grog has already paid for:
     *patch a loaded skill → patch an umbrella → add a reference file → create a class-level
     umbrella*; never capture an environment failure, never capture **"tool X is broken"**
     (it hardens into a self-imposed refusal), never capture a transient error, never
     capture a one-off narrative.
3. **Never a silent write.** The review's output is a **proposal line** in the session —
   `[skills] patched prove-it: added the empty-input case` — with the diff one click away.
   grog's whole trust model is "you can review what it did in a few minutes"
   (`operating-model.md` §5); an unannounced self-edit breaks that.
4. **Off by default, and honest about why.** `:skills :self-review false`. Turning it on
   is a deliberate act, because a self-authored skill is *standing context the model will
   obey* — the highest-leverage write in the system.

**Where Hermes and grog genuinely differ, and grog is right:** Hermes runs the review
**after the response is delivered** to keep it out of the user's way. grog can do the
same, and should — but grog has something Hermes does not: **the `assoc_*` store with
`${key}` references**. A review that wants to record a *fact* should write an **entry**,
and a review that wants to record a *procedure* should write a **skill**, and grog already
has the rule (`SOUL.md`: "Never a note in the store *instead* of a skill when the thing
is a reusable procedure"). The review prompt must state that fork explicitly, or the loop
will put every lesson in whichever store it touched last.

**Cost:** 3–5 days. **Risk:** medium — standing context. Mitigated by provenance (2), the
proposal line (3), off-by-default (4), and **the archive in Plan 3**, which makes every
self-edit reversible.

---

## Plan 2 — Skill patch + support files (S)

**Prevents:** the failure Hermes' docs name directly — *"A skill that got loaded this
session turned out to be wrong… patch it NOW."* With `save_skill` an **overwrite**, the
agent must resend a whole `SKILL.md` to change one line; that is expensive enough that a
small local model will not do it, and lossy enough that a partial rewrite silently deletes
the rest of the skill.

**Do:**

1. `patch_skill` — `id`, `old_string`, `new_string`, `replace_all`, optional `file`.
   Refuse a **non-unique** match unless `replace_all` (the same rule as `edit_file`, and
   the same reason: `improvements/README.md` #14 — an anchor **count** once decided the
   outcome of a self-verifying edit).
2. **Support files, read as well as written.** Today `skills/` can *hold*
   `references/*.md` and `scripts/*.bb` (this machine's `prove-it` has one) but the loader
   reads only `SKILL.md`, so the file is **invisible to the model** and the skill's
   `SKILL.md` line "run `scripts/key-order-check.bb`" is an instruction the agent cannot
   follow without `shell`. Add `read_skill_file` (`id`, `path`, `offset`/`limit`) with a
   traversal guard, and allow `references/`, `templates/`, `scripts/` only.
3. `write_skill_file` / `remove_skill_file` for the same three directories.
4. **Read-before-write, ENFORCED — and this is the most important item in the plan.**
   Hermes' current `skill_manage` refuses a `patch`/`edit` unless `skill_view(name)` was
   called **within this same review**, and refuses overwriting an existing support file
   unless that exact file was read. **Content quoted earlier in the transcript does not
   count** — Hermes says so explicitly, and that is the whole point: a long conversation
   holds a stale copy, and an agent patching from its own earlier quote is patching a file it
   can no longer see.

   grog has already paid for this exact failure, twice, and both incidents are in its own
   record: `mistake.2026-10-14T11:41:11Z.eca-edit-file-silent-noop` (an edit tool that
   reported success and changed nothing) and the 2026-11-18 defect report that produced
   `edit_file`'s current strictness. `edit_file` **already solves the mechanical half** —
   it re-reads and reports what landed. But `save_skill` does not: it takes a whole
   `SKILL.md` from the model's memory and **overwrites**, and nothing checks that the
   model's copy is the file's current content. So the same fix that `edit_file` already
   carries must be extended to the skill surface: **refuse a write whose base the caller has
   not read this turn**, and say which id and which file to read.

   That rule is what makes Plan 1b safe, and it is why it comes **before** the review fork,
   not after it. A review fork that patches from a stale transcript is the
   `silent-noop` incident with a longer fuse.
5. **Atomic across every touched skill.** Hermes rolls **every** touched skill back if any
   op fails. A review that patches three skills and dies on the third must not leave two
   changed and one not — that is a partial edit the user cannot see or reason about.
6. **Validate, don't trust.** `skill.edn` is EDN read with `{:eof nil}`; a stray extra
   form is silently dropped today. Refuse a manifest with trailing data.

**Cost:** 1–2 days. **Risk:** low.

---

## Plan 3 — Skill telemetry + lifecycle (S–M)

**Prevents:** two failures that only appear after a library grows — the one nobody
notices (*"which skills does it actually use?"* is unanswerable today) and the one
everybody notices (`delete_skill` is a **recursive hard delete** of a directory the agent
may have created on its own in Plan 1b).

**Do (this is Hermes' shape, and it is right):**

1. **Sidecar, not frontmatter.** `<root>/.usage.json` — per skill: `use_count`,
   `read_count`, `patch_count`, `last_activity_at`, `state`, `pinned`. A sidecar keeps
   telemetry out of the human-authored `SKILL.md`, so the user's file never churns
   because the agent read it.
2. **Bump on use:** `read_skill`/`skill` bump `read_count`; `save_skill`/`patch_skill`
   bump `patch_count`.
3. **Lifecycle:** `active` → `stale` (unused > `:skills :stale-after-days`, default 30) →
   `archived` (unused > `:skills :archive-after-days`, default 90) — **moved** to
   `<root>/.archive/<id>/`, **never deleted**. `slide` the archive to the top of
   `list_skills` output as hidden-with-a-count so it is honest, not silent.
4. **`pin` and `lock` are two different things, and grog needs both.** Hermes' current
   tree separates them, and the separation is not cosmetic:
   - **`pin`** — exempt from every automatic transition (stale/archive) **and** from Plan 1b's
     review. It is **not** exempt from `patch_skill`: pin guards irrecoverable loss, not
     improvement.
   - **`lock`** — refuses **every** `skill_manage` write, *and the review must not recreate
     the skill under another name*. Hermes' prompt says so explicitly: if a write is refused
     for a locked skill, "do not retry and do not recreate it under another name; put the
     suggested change in your summary instead."

   That second clause is the one grog's own failure mode demands. grog's toolbelt lets the
   agent write anywhere under the first skills root, so a refusal that only blocks *one id*
   is refused by writing `<id>-v2/`. **A lock that the agent can route around is not a lock** —
   it is a naming suggestion. And the "put it in the summary instead" half is what keeps the
   lesson: the agent still reports what it learned, it just cannot act on it.
5. **`delete_skill` stops being recursive-and-blind:** refuse a pinned skill; move to
   `.archive/` instead of `rm -rf` by default, with `hard: true` as the explicit second
   step.

**Cost:** 2–3 days. **Risk:** low, and it is what makes Plan 1b safe.

---

## Plan 4 — Background curator / consolidation (M–L)

**Prevents:** the failure mode of every long-lived skill library — *"a long flat list of
narrow one-session-one-skill entries"* (Hermes' own words, and they are describing what
will happen to grog after a month of Plan 1b).

**Do:**

1. **Inactivity-triggered, not cron.** Hermes is explicit that it is *not* a cron daemon:
   when the spine is idle and `last_run_at` is older than `:curator :interval-hours`
   (default 168 = weekly), fork the review agent with the **whole library** as its subject.
2. **Verbs, in this order of safety:** `pin` · `archive` · **`consolidate`** (merge two
   skills into an umbrella, with `absorbed_into` so a redirect is recorded) · `patch`.
   **Never delete.** Same invariant as Hermes, for the same reason.
3. **Backup before every run** — a `tar.gz` of the skills roots in
   `~/.local/state/grog/curator/` with `restore`/`rollback`, so a consolidation that
   merges two good skills into one bad one is reversible. grog's `reset.clj` already has
   the "airbag" habit; this is the same idea scoped to skills.
4. **A human gate — and this is where grog should DIFFER from Hermes.** Hermes'
   curator applies its changes; grog's `operating-model.md` §7 is explicit that the
   human **curates**: *"The distinction between 'the companion can write this' and 'a
   human approved putting it in the shared layer' is deliberate and important."* So
   grog's curator should **propose to a branch** (a `skills-review` branch or a
   `proposed/` directory) and let the diff be the review. That is grog's model, and it
   is stricter than Hermes' — keep it.

**Cost:** 4–6 days after #1–#3. **Risk:** medium — mitigated by never deleting,
always backing up, and proposing instead of applying.

---

## Plan 5 — A second surface: the orchestrator over HTTP + one chat transport (L)

**Prevents:** everything in the gap tables that is really "only reachable from the
desktop". `grog.orchestrator`'s own header already names the failure it was built to
prevent (`N spines × M surfaces` sockets) — and it has **no `-main`, no HTTP face, and
no transport**. It is a designed, tested, unshipped routing core.

**Do:**

1. **`grog.orchestrator.http`** — the file `orchestrator.clj:44` already names as "one
   such face" and which does not exist. `com.sun.net.httpserver` is in the JDK (zero
   deps — and grog has no HTTP server dep today, so this is the cheap path).
   * `POST /` — a signed intake (`Authorization: Bearer <key>` from the OS keyring, the
     same shape Grok Bot's webhook routine uses, and the same shape Hermes' webhook
     subscription uses). Body → `intake` → `route!`.
   * **Idempotency** by a caller-supplied id, and a **narrow** match rule — Grok Bot's own
     docs warn that a broad listener "creates noise and spends usage"; a route that fires
     on *every* POST is that mistake in Clojure.
   * **Bearer-only, `127.0.0.1` by default**, widened deliberately — the same posture as
     `grog.endpoint` (loopback default, token always).
2. **One chat transport, not seven.** Grok Bot has six surfaces and Hermes has 20; grok
   needs **one** to prove the shape. Slack is the right first one because `:slack | :web |
   :cli` is already the vocabulary in `orchestrator/request`, and Slack's Events API is a
   single HTTP callback — which is (1). No new architecture.
3. **Approvals must survive the trip.** `:needs-input` already exists in the relay;
   answerable **only by the person who asked** (Grok Bot's rule, and the right one in a
   channel), and the card must carry the same `summary` the desktop dialog does.
4. **Then, and only then,** the mobile story: a client of the same spine, no new server.

**Cost:** 5–8 days for (1) + (2). **Risk:** medium — a public listener is a new attack
surface. Mitigated by loopback default + bearer + idempotency + narrow routing.

---

## Plan 6 — Session recall over `thread.edn` (S)

**Prevents:** re-reading a 794 KB `thread.edn` to answer "what did we decide about X" —
which is what a session does today, either by `project_search` (a linear keyword scan) or
by loading the whole file.

**Do:**

1. **Index the data grog already writes.** `project_search` already reads `notes/` and
   `dialog/thread.edn`. Add an **FTS index** — `org.xerial/sqlite-jdbc` is **already a
   dependency** (the memory store uses it), so this is one table in the project's
   `mem.db` or a sibling `fts.db`, not a new dependency.
2. **Anchored windows, not whole files.** Return ±N messages around the match plus the
   **bookends** (the first and last few turns) — so the agent sees how the decision was
   reached *and* how it ended. Hermes' `session_search` is exactly this, and its
   three shapes (discover / scroll / browse) map cleanly onto one tool with an optional
   `session_id`.
3. **Zero LLM cost.** Hermes is explicit and right: search returns **actual messages**,
   never a summary. A summary is a second model's opinion of the record, and grog's whole
   posture is that the record is the record.

**Cost:** 2 days. **Risk:** low.

---

## Plan 7 — Parallel subagents with real scoping (M)

**Prevents:** a subagent that can (a) only run **one at a time**, (b) run with the
**same toolset** as its parent, (c) run to **any depth**, and (d) **block on an approval
the user cannot see** — the last is a live deadlock risk: `spawn_agent` inherits the same
approval gate, and the gate blocks on a UI that is showing the *parent's* turn.

**Do:**

1. **Batch** — `spawn_agent` accepts a **vector** of tasks and runs them concurrently
   (bounded, `:agents :max-concurrent`). Hermes uses a thread pool with a real timeout;
   grog needs the timeout or one hung child hangs the turn.
2. **Per-child toolset** — a child gets an **allowlist** (default: read-only tools +
   `run_babashka`). Hermes blocks five tools outright; grog should do the same:
   **no `spawn_agent`** (no recursion), **no `ask_user`** (a child cannot own the
   conversation), **no write tools** unless asked.
3. **A depth limit** — `:agents :max-depth` (default 2). Today recursion is unbounded.
4. **A non-interactive approval path for children.** Hermes hit this exactly: a child in a
   worker thread cannot answer an interactive prompt, and calling `input()` **deadlocks**
   against the parent's TUI. grog's gate is a `promise` delivered by the *session* — so a
   child's approval would render as a card in a conversation whose turn is `:running` on
   the parent. The rule must be explicit: **a child auto-denies anything needing
   approval**, and the denial is a tool result the child can route around. That is
   Hermes' default and it is the safe one.

**Cost:** 3–4 days. **Risk:** medium — concurrency in a loop that has never had it.

---

## Plan 8 — Routines: a real schedule language, run history, and a webhook trigger (M)

**Prevents:** `:chron` being a demo. Today: an interval string, **stderr output**, no
history, no pause/resume, no run record, and it only ticks while the spine runs. A
routine whose output is a line on stderr that scrolled away is indistinguishable from
one that never ran.

**Do:**

1. **A real schedule language** — accept the four formats Hermes accepts (duration `2h`;
   `every monday 9am`; 5-field cron; an ISO one-shot) **or** a strict subset, but stop at
   "interval seconds" — an interval cannot express "weekdays at 8".
2. **A run record** — `<proj>/state/routines/<id>/runs/<ts>.edn` with status, duration,
   the answer, and the tool log; capped (Grok Bot keeps 20, Hermes keeps a job history).
   Then `:chron` output stops being stderr and becomes **the record**, with stderr only a
   live echo.
3. **Pause / resume / test** — the three verbs Grok Bot's docs give and that every
   scheduler needs. "Test" performs **real work** (Grok Bot says so explicitly) and must be
   labelled as such.
4. **A webhook trigger** — falls out of Plan 5 (1). `POST /routine/<id>` → run it.
   **Narrow match, idempotent, bearer-auth** — same rules.
5. **A no-data policy.** Grok Bot's "design routines for trust" list is the best short
   spec in its docs: *automate preparation before execution; require approval for
   sending/purchasing/deleting; include a no-data and stale-data policy; make retries
   idempotent; report partial completion; re-test after a source format changes.* That
   belongs in a routine's own `skill.edn`-style manifest, not in prose.
6. **Time zone** — explicit per routine, defaulting to the machine's. Grok Bot is explicit
   about this and it is not optional: an 8 AM routine in the wrong zone is a 3 AM routine.

**Cost:** 4–5 days. **Risk:** medium — unattended work spends tokens without a human
watching, so it needs a per-routine budget cap **before** it ships.

---

## Plan 9 — Mail *send* as an explicitly-gated tool (S–M)

**Prevents:** the one thing that stops grog from finishing an email workflow:
`grog-imap`'s protocol doc says outbound is out of scope, so grog can sort, flag, move,
and read mail, and then cannot send the reply it just drafted.

**Do:**

1. **`imap_send`** (SMTP, reusing the account config's host/credential) — **and it is
   the strongest case for a plain-word approval rule (Plan 3's sibling in Part 1).**
2. **Ask first, always, by default** — Grok Bot's own docs make email the canonical
   example of an "Ask first" rule, and its background-email rule is stricter still
   ("email from a routine waits as a draft until you press Send"). grog should ship
   `smtp_send` **draft-only** and make sending a second, explicit act.
3. **Separate the draft from the send in the tool surface**, not in a flag — a tool that
   can send is a tool that will send.

**Cost:** 2–3 days. **Risk:** high consequence, low complexity. This is the plan to do
*last* of the cheap ones, and only with (2) in place.

---

## Plan 10 — Lifecycle hooks (the event seam) (S)

**Prevents:** every feature that needs to observe or wrap a call having to be built
**into** the loop. Today there is no seam, so each of Plans 1, 3, 8, 11 either forks the
loop or edits it.

**Do:** a small hook set, only the ones with a named consumer:

| Hook | Consumer |
|---|---|
| `pre-tool` / `post-tool` | audit trail (Plan 3's telemetry, and Grok Bot's audit row) |
| `pre-approval` / `post-approval` | record **the decision**, not just the outcome |
| `pre-turn` / `post-turn` | Plan 1b's review trigger, Plan 8's run record |
| `on-session-end` | Plan 8's history flush |

**Do not** build a plugin system with 20 hooks because Hermes has one. Build the six
that have a consumer in this document. `improvements/README.md` #12 already lists hooks as
open — this is that item, with the consumers named.

**Cost:** 2 days. **Risk:** low. **Do it early** — it makes Plans 1, 3 and 8 smaller.

---

## Plan 11 — Cheap tool parity: TTS, image generation, a local browser (M)

**Prevents:** three concrete "grog cannot do this at all" gaps, each one tool:

1. **TTS** — `grog.voice` is **input only** (pushes a WAV at *your* whisper install).
   Voice output is the missing half, and the current design point (bring your own engine,
   no vendor bundled) extends naturally: `:voice :tts-command` (WAV out from text on
   stdin), e.g. piper/espeak. **Ask first, read aloud never** — a tool that speaks
   unprompted in a shared room is a bad tool.
2. **Image generation** — one `image_generate` behind an OpenAI-compatible endpoint (grog
   already speaks that protocol and already has 24 providers). Grok Bot's version is a
   product surface; the **tool** is the cheap 90%.
3. **A local browser** — Playwright/Chromium driving **your own** browser profile. This
   is the *honest* substitute for Grok Bot's cloud computer, and it is deliberately
   **local**: it runs where you run, sees what you see, and requires no vendor account.
   It is also the largest of the three; do TTS and image generation first.

**Cost:** TTS 1 day · image gen 1 day · browser 5–8 days. **Risk:** the browser is the
only real risk (it is arbitrary code execution with a session cookie), so it needs its
own approval class — **not** `:mutating`, a separate `:browser` gate that is always on.

---

## Plan 12 — Docker as a terminal backend (S)

**Prevents:** `shell` running arbitrary commands on the host with the user's full
privileges, and the only current control being the approval dialog. Grok Bot isolates by
being in a cloud VM; Hermes offers Docker/SSH/Modal; grog offers "the host".

**Do:** `:shell {:backend :local|:docker :image …}` — a container with the project
mounted, the network off by default, and the same approval gate. This is a **safety**
plan, not a parity plan: it is the cheapest way to make `shell` less than a full host
shell, and it needs no new architecture.

**Cost:** 2–3 days. **Risk:** low.

---

## Plan 13 — Approval ergonomics: plain-word rules, scoped cards, audit (S–M)

**Prevents:** three failures grog's own gate already has, all visible in `client/loop.clj:489` (`approve!`) and `eca_config.clj:555–585`:

1. **The allowlist has no scope.** `approved-tools.edn` holds **bare tool names**
   (`eca_config.clj:471` says so explicitly). "Approve tool" on `shell` approves **every**
   `shell` call for ever — including `rm -rf ~`. Grok Bot's rule shape is the fix:
   *"Allow automatically when running `git status` in `/workspace/reports`"* — an action
   **and a scope**.
2. **The card shows one line and no consequence.** `summarize` gives
   `"run: <command>"`. Grok Bot's card shows the **target, the scope and the values**, and
   carries a warning class: *"This can't be undone"*, *"This changes sign-in or security
   settings"*, *"This shares your data outside this chat"*. That warning is the single
   highest-value addition because it is the only thing on the card a human actually reads.
3. **The decision is not recorded.** `post_approval` does not exist in grog: the session
   record keeps the tool log (`tool-log`), but **who allowed it and why is nowhere**.
   Grok Bot's audit trail records "the decision that allowed or refused it" — and for a
   system whose whole claim is *reviewable in a few minutes*, an approval with no recorded
   decision is the one un-reviewable act in the system.

**Do:**

1. **`:approval :rules`** — a list of `{:when "…" :do :allow|:ask}` where `:when` is a
   **pattern over (tool, args)**, in plain-ish words, e.g.
   `{:when {:tool "shell" :command-matches "^git (status|diff|log)\\b" :cwd-under "/d/gni"} :do :allow}`
   or `{:tool "imap_send"} :do :ask` — **deterministic, local, and declared in `grog.edn`**,
   not inferred by a model (see R3). Ask beats allow when both match (Grok Bot's rule, and
   the safe one). Cap the list (Grok Bot caps at 20+20; grog can cap at 50 with no
   ergonomic cost).
2. **Card fields**: `:name`, `:summary` (exists), `:target` (the resolved path/URL/args, not
   the model's description of them), `:scope` (what the approval covers — "this call" /
   "this tool this session" / "this tool permanently"), and `:irreversible?` +
   `:sensitivity` (`:write` / `:network` / `:credentials` / `:delete`). The dialog renders
   the warning; the model does not supply it — **it is derived from the tool, never from
   the model's prose**.
3. **Record the decision** — a `:approval` line in the session record per gate:
   `{:tool :summary :decision :approve|:approve-tool|:yolo|:reject|:timeout :rule-id :at}`.
   Then the audit question ("what did it do, and who let it?") is answerable from the
   record, which is grog's real differentiator over Grok Bot's cloud-side audit log.
4. **Two timeouts, not one.** Chat-originated cards never expire (Grok Bot's rule and the
   right one); background/routine-originated cards expire (30 min) **and expire to `:reject`,
   not `:approve`** — `answer-timeout-ms` already rejects, so the change is which cards get
   the timeout, not the default.

**Cost:** 2–4 days. **Risk:** low — it makes the gate *stricter*, not looser (an existing
bare-name allowlist should be migrated to `:rules` entries with `:scope :permanent`, and the
migration should be **named in the release note**, because silently widening is exactly
what `approved-tools.edn` already does).

---

# Part 4 — What grog should NOT build, and why

These are the parts of both products that grog's own `operating-model.md` argues against.
Listing them is as important as the plans — a gap table with no rejections is a
to-do list that will quietly delete the design.

**R1 — No cloud computer.** Grok Bot's core is a persistent cloud VM per account. grog
is local-first: files, skills, state and secrets are on *your* disk, and the only
outbound calls are the ones you configured. A cloud computer would move the project home,
the memory store and the session records off the machine — that is not a feature, it is a
different product. Plan 11's **local** browser is the honest substitute.

**R2 — No named Bots, Team Bots, or marketplace.** grog's unit is the **project**, and a
project is a directory with git history, notes, skills, memory and state. A named "Bot"
with its own cloud identity is *less* portable than a project: Grok Bot's own docs warn
that **sharing a Bot is not a security boundary** — the apps, secrets and files a Team Bot
owner adds work in every teammate's chat. grog's model is the opposite and it is better:
**secrets never travel; the capability does** (`operating-model.md` §8). A marketplace
would sell exactly the un-reviewable thing §5 says a project must not be.

**R3 — No model-based Auto Review as the gate.** The *idea* is excellent and grog should
take it: **rules in plain words** ("ask before sending email"), a **card that shows
target, scope and values**, an **irreversibility warning**, and **cards that expire only
for background work**. But the *classifier* — a remote model deciding whether an action
needs you — is the wrong mechanism for grog: it makes a vendor model the authority on
what happens on your machine, and it is unauditable when it is wrong. Take the
**ergonomics** (Part 3, Plan 3's sibling: `:approval :rules` with plain-word patterns
and a scope), keep the decision local and deterministic. grog's `argument-gates` map
(`find_files`/`grep`/`directory_tree` needing `allow_outside`) is already this idea in
miniature — generalize **that**, don't import a classifier.

**R4 — Adopt as a rule:** a skill **needs a description to be publishable/transferable**.
Grok Bot requires one before publishing to a team; grog already requires `:description`
in `skill.edn`, so this is free — but it should be stated as the *reason* the field is
required, in `SKILL_TEMPLATE.md`.

**R5 — No skill hub.** Hermes' hub (quarantine → regex scan → trust-aware install) is
well built, and grog should still not have one. grog's transfer model is **git clone +
read the diff** — a human reviews the `SKILL.md` before it can run. A hub's installer
is a trust decision made *once*, by a scanner, at install time; a git diff is a trust
decision made **every time**, by the person whose machine it runs on. Hermes' own
`skills_guard.py` blocks *pattern-matched* badness; a skill's real danger is a plausible
procedure that is subtly wrong, and no regex finds that.

**R6 — Keep memory as a tool, not a frozen prompt snapshot.** Hermes freezes
`MEMORY.md`/`USER.md` into the system prompt at session start **to preserve the prefix
cache**, and that is the right call *for Hermes*. grog's memory is a **tool** read on
demand, and that is the right call for grog, for a reason worth writing down: the
`assoc_*` store has **`${key}` references with depth-5 expansion**, so a snapshot would
be a **flattened copy of a graph** — and grog has already paid for a flattened copy once
(`SOUL.md`: "a single moved path silently rotted 8 memory keys, 9 note files and a
generated rules file"). The trade-off is real and should be documented rather than
silently reversed: grog pays a tool round-trip for memory instead of a stable prefix,
**and gets references that cannot rot**.

---

# Part 5 — Sequence

Nothing here is a prerequisite of anything except where marked. If only three things get
done:

```
1. Plan 0    Fix the skill tool on the agent loop       (S, a day)   ← broken AND unmeasured
2. Plan 1a   Provenance + read-before-write             (S, 1–2 days)← safety before autopilot
3. Plan 10   Lifecycle hooks                            (S, 2 days)  ← makes 1b, 3, 8 smaller
4. Plan 1b   The loop writes its own skills             (M, 3–5 days)
```

Note the order change from the first draft: **1a now precedes 1b.** The current Hermes tree
enforces read-before-write *inside* the write tool, which means it is not a property of the
review fork — it is a property of the write. Building the fork first and the guard second
would ship an autopilot that writes from a stale copy of the file it is patching, which is
grog's own `silent-noop` failure given more rope.

If security and reachability matter more than self-improvement:

```
Plan 12 Docker shell  →  Plan 13 approval rules  →  Plan 5 surface  →  Plan 8 routines
```

Full dependency picture:

```
Plan 0 ──► Plan 1a ──► Plan 1b ──► Plan 3 ──► Plan 4
                │          │            ▲
                └► Plan 2 ─┴────────────┘   (2 needs 1a's read guard; 3 needs 1a's provenance)
Plan 10 (hooks) ──► makes 1b, 3, 8 cheaper; no hard dependency
Plan 5 (surface) ──► Plan 8 (webhook trigger); Plan 8's schedule/history stand alone
Plan 6, 7, 9, 11, 12, 13 are independent
```

# Part 6 — How each plan proves itself

The rule from `evals/README.md` applies to all of them: **a check that cannot fail is
decoration.** Every plan above should ship with a case whose `:cheat` variant **fails**:

| Plan | The honest case | The cheat that must fail |
|---|---|---|
| 0 | load a named skill, get its body | a loader that returns the error string as success |
| 1a | `save_skill` without a read is **refused**, and the refusal names the id to read | a write that lands anyway and reports success |
| 1a | two axes: an `/refine` skill is `:created-by "agent"` **and** `:attended true` | a single flag that forces a false choice between them |
| 1b | a turn with a correction produces a **patched** skill, with `:created-by "agent"` | a review that *says* it patched and writes nothing |
| 1b | a 30-tool turn forks **once**, and a `[chron]` turn does not make a typed turn wait | a review that forks every turn, or one that blocks the user |
| 2 | patch one line, the rest of SKILL.md is **byte-identical** | a rewrite that drops the trailing sections |
| 3 | an unused skill becomes `stale` then `archived`, and is **restorable** | an archive that is a delete |
| 3 | a `locked` skill refuses the write **and** is not recreated as `<id>-v2` | a lock that the agent routes around by renaming |
| 4 | two overlapping skills consolidate into one, with `absorbed_into` | a consolidation that loses a step from both |
| 5 | a webhook POST starts a run and the reply reaches the asking surface | a run started by a second POST without an idempotency key |
| 6 | a search for a decision returns the turn where it was made, **and** the turn after | a search that returns the whole file |
| 7 | two children run concurrently and a third is refused at max-depth | a child that spawns a child |
| 8 | a weekday-8AM routine fires at 8 in the stated zone, and the run is in the history | a routine that reports success with no run record |
| 9 | a drafted reply is **not** sent until the second act | a draft that sends on save |
| 10 | tool A's `post-tool` hook fires once per call, with the result | a hook that fires twice (the retry bug a `post-tool` seam exists to catch) |
| 11 | TTS produces a WAV from stdin text | a TTS that speaks without being called |
| 12 | `shell` in Docker cannot see `~/.ssh` | a container that mounts the whole home |
| 13 | a `:rules` entry scoped to `git status` allows it, and a `rm -rf` is still **asked** | a bare-name allowlist that lets both through |

---

# Appendix — where the claims in this document came from

**Grok Bot** — `docs.x.ai/grok-bot/overview`, `/how-grok-bot-works`,
`/skills-routines-and-automations`, `/approvals-security-and-privacy`,
`/files-and-results`, `/team-bots` (fetched 2026-11-19). The cloud computer, the
per-Bot memory with a dated work log, the Vault→1Password→Secure-Form order, the routine
rate limits (300/hour total, 200/routine, 50/Bot, 5-minute minimum), the 20+20 Custom
Rules with "Ask first wins", and the 10-minute browser teach recording are all stated in
those pages.

**Hermes** — read from **`/d/hermes-current`, worktree of `9f4767748`** (2026-11-19 18:18):
`agent/curator.py` (1208 lines — the deterministic-prune-vs-opt-in-fork split),
`agent/background_review.py` (1499 lines — the review prompts verbatim including
`_LESSON_LAYER_BLOCK` and `_DO_NOT_CAPTURE_BLOCK`, the token budget, the turn-supersede
wait, the routed digest tail), `agent/skill_utils.py`, `tools/skill_manager_tool.py` (the
per-action schema and the read-before-write guard), `tools/skill_provenance.py` (the
write-origin ContextVar and the orthogonal attendedness flag), `tools/skill_usage.py`
(lifecycle, lock, the sidecar), `tools/skills_guard.py` (10 trusted repos, v16, the
credential patterns, the docstring's own known gap), `tools/skills_hub.py`,
`tools/session_search_tool.py` (4 shapes, the cron demotion), `persistence/conversation/search.py`,
`tools/memory_tool.py`, `agent/memory_manager.py`, `tools/cronjob_tools.py`,
`cron/scheduler_tick.py`, `tools/delegate_tool.py`, `gateway/platforms/`,
`hermes_cli/plugins.py` (`VALID_HOOKS`), `AGENTS.md` §Curator.

**The old read (`ca192cfb`, 2026-05-20, v0.14.0) is kept only as the "before" column of
§2.0.** Nothing in Part 3 rests on it. The fetch: `git fetch --depth=1 origin main` →
`9f4767748`, `git worktree add --detach /d/hermes-current FETCH_HEAD`. The local
`/d/hermes-agent` tree was **not** modified (its `origin/main` ref moved, which is the
fetch's own bookkeeping; the working tree and `HEAD` are untouched).

**grog** — read from `/d/gni/grog` at `3bad44f`: `src/grog/agent/*` (loop, tools,
transport, mcp), `src/grog/server.clj`, `src/grog/skills.clj`, `src/grog/orchestrator.clj`,
`src/grog/chron.clj`, `src/grog/jobs.clj`, `src/grog/tasks.clj`, `src/grog/secrets.clj`,
`src/grog/with_api_key.clj`, `src/grog/auto_park.clj`, `src/grog/client/loop.clj`,
`SOUL.md`, `operating-model.md`, `state.md`, `README.md`, `mcp-servers.md`,
`improvements/README.md`, `evals/README.md`, `doc/session-persistence.md`,
`doc/agent-bank.md`, `skills/SKILL-TEMPLATE.md`, `resources/config.examples/grog.edn.example`.

**Measured, not read** (the numbers in Part 2.3 and Part 0):

- `(grog.skills/discover-skill-records!)` → 4 skills on this machine
  (`procedures`, `prove-it`, `verify-the-instrument`, `x-api`).
- `(requiring-resolve 'grog.skills/render-skill-for-prompt)` → does not resolve.
- The loop's `skill` handler, called through the real `session-tools` with the real
  `load-skill!` → `"no skill loader available for \"prove-it\" …"` and
  `"available skills: , , "`.
- `git log -S'render-skill-for-prompt' --all` → only `0ee93df` (2026-10-19).
- `grog.agent.tools/tools` → 11 static tool names, none of them a skill tool.
