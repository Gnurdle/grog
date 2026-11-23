# Procedures — a user guide

A **procedure** is a job written down once and run again on demand, **with no model**.
No conversation, no tokens, no minutes of the agent re-deriving something it already
did.

This guide covers what works today. Everything below was run before it was written.

---

## 1. The one-minute version

```sh
/procedure list                 # what this project can run
/procedure check deploy         # validate — runs NOTHING
/procedure run deploy tag=20261123
```

A procedure lives at `~/grog-projects/<proj>/procedures/<name>.edn`. If the project
has none:

```sh
/procedure list
# No procedures in /home/you/grog-projects/mysite/procedures
```

Write one (section 4), or have the agent draft one (section 6).

---

## 2. What a procedure looks like

Three kinds of form. That's the whole vocabulary.

```clojure
(command deploy
  :about "ship an image to the box and verify it"   ; the row in `list`
  :provenance :human                               ; :agent if a machine wrote it

  ;; a CHECK must pass, or NOTHING runs
  (check disk-space
    :why "the box's / is 23G and a load with <6G free fails halfway"
    :expect "ok"
    (sh "ssh box 'df --output=avail -k / | tail -1'"))

  ;; a STEP is the work. :mutating means it needs your OK.
  (step ship
    :why "stream, never a tarball on disk — the box has 4G free"
    :mutating true
    (sh "docker save myimage | ssh box 'gunzip | docker load'"))

  ;; a CLAIM is reported and never blocks — for an observation with no verdict
  (claim version
    :why "which version landed is worth printing even though nothing checks it"
    (sh "ssh box 'docker inspect myimage --format {{.Config.Labels}}'")))
```

**Why `:why` matters.** It's the sentence you want to read at 2am when the thing
fails. Not a restatement of the command — the *reason* the command is what it is.

**`check` vs `claim`** is the important distinction:
- **`check`** gates the run. It must pass or the steps never run.
- **`claim`** is printed and never stops anything. Use it when you want to see
  something but don't know what value to expect.

A `check` with no `:expect` can never fail. So if you're not sure what the output
should be, make it a `claim` — otherwise you have a gate that gates nothing.

---

## 3. The three commands

### `/procedure list`

```
deploy               ship an image and verify it  [2 check(s), 5 step(s)]
                     last run 2026-11-22T14:30:05Z — ok (5 step(s), 812 ms)
backup               BROKEN: ...
restore              INVALID (1) — /procedure check restore
```

Three states, and the difference matters:
- **nothing** — readable and runnable
- **`BROKEN`** — it doesn't even parse
- **`INVALID`** — it parses but would refuse to run; `/procedure check` says why

The second line is the run history: **when it last ran, and what happened**.

### `/procedure check <id>`

```sh
/procedure check deploy
# deploy is runnable: ship an image and verify it (3 input(s), 2 check(s), 5 step(s))
```

Or:

```
deploy will NOT run — 2 problem(s):
  procedures/deploy.edn:12 — (step ship) has 0 (sh …) forms; it needs exactly one
  uses ${tag} but no (input tag …) declares it
```

**This runs nothing.** It's the only way to find out a procedure is sound without
touching the systems it mutates. Always check before run; it costs nothing.

### `/procedure run <id> [k=v …]`

```sh
/procedure run deploy tag=20261123
```

Prints each form as it goes:

```
procedure deploy — deploy
  ship an image to the box and verify it
      disk-space → ok (140 ms)
      ship → ok (41203 ms)
      peers → ok (890 ms)

OK — 3 step(s) in 42300 ms
```

**`:mutating` steps ask you first:**

```
      about to run ship — this MUTATES. Run it? [y/N]
```

Per step, not once for all of them. If you want to approve everything up front:

```sh
/procedure run deploy yes=1     # only when you mean ALL of them
```

**When a step fails, it stops** and tells you where to resume from:

```
      ship → FAILED: exit 1

Stopped at step ship. Fix it, then resume with :from 3
FAILED at step ship — fix it, then: /procedure run deploy from=3
```

Nothing after the failure runs. A step that mutates and fails has left the system in
an unknown state, and carrying on would apply the next change to something nobody
verified.

---

## 4. Writing one

Put a file at `~/grog-projects/<proj>/procedures/<name>.edn`. **The file name and
the `(command …)` id must agree.**

Start from the smallest thing that works:

```clojure
(command hello
  :about "the smallest useful procedure"
  (step say-hi :why "prove the runner works"
    (sh "echo hello")))
```

Then:

```sh
/procedure check hello
/procedure run hello
```

### Inputs

Anything that changes between runs is an input:

```clojure
(command deploy
  :about "ship an image"
  (input tag    :required true :desc "the image tag to ship")
  (input prev   :required true :desc "the tag to keep for rollback")
  (input box    :default "engage"  :desc "the ssh host")
  (step ship :why "stream it" :mutating true
    (sh "docker save myimage:${tag} | ssh ${box} 'gunzip | docker load'")))
```

- `${name}` is substituted from the input.
- `:required` **prompts** you when you don't pass it (`/procedure run` asks). A
  non-interactive caller that passes nothing gets a refusal naming the missing input,
  rather than a blank substituted into the command.
- `:default` is used when you don't pass it.
- A `${name}` with no `(input …)` is **an error at check time**, not a surprise at
  run time.
- Passing an input the procedure doesn't declare is **refused**, not ignored — a typo'd
  `tagg=…` must not silently ship yesterday's tag.

### Gates and steps

```clojure
(command deploy
  :about "…"
  (check disk :why "a full disk breaks the load halfway"
    :expect "ok"
    (sh "ssh box 'df -h /' | grep -q 6G && echo ok"))

  (step ship :mutating true :why "…" (sh "…")))   ; does not run if disk failed
```

Everything is one shell line. **`(sh "…")` is `bash -c`**, so pipes, `&&`, `;` and
heredocs all work — but that also means a multi-line pasted script hides which line
failed. One step, one command.

### `:when` — conditional steps

```clojure
(step tag-prev :when swap :why "only if the swap happened" (sh "…"))
```

Runs only if `swap` succeeded. `check` **rejects** a `:when` naming a step that
doesn't exist — because an unmatched guard would mean *always run*, the opposite of
what you asked.

### `:each` — a check per step

```clojure
(check healthy :each ship :why "each shipped service must be healthy"
  :expect "200" (sh "curl -s -o /dev/null -w '%{http_code}' http://${__step}/")
```

`ship` is a step-id **prefix**: the check re-runs once for every step whose id
starts with it (`ship-a`, `ship-b`), and `${__step}` is that step's id. The runner
supplies `__step` — you do not declare it as an input.

### A verbatim check you can copy

```sh
/procedure check <name>           # after every edit — it is free
```

---

## 5. Where a procedure's reasons come from

A **rule digest** at `~/grog-projects/<proj>/rules.edn` is the reason a step
exists, written down once:

```clojure
{:rules
 [(rule rollback-before-load
    :about   "re-tag the running image before a same-date load"
    :why     "docker load over a tag the box already holds MOVES the tag and
              leaves the previous content only as <none>, where a prune reaps it.
              Re-tag the running image as <tag>-prev FIRST."
    :matches ("docker\\s+load" "docker\\s+tag[^&|;]*-prev")
    :because "measured 2026-11-18")]
```

- **`:matches`** are regexes over the **command text**. They say which commands this
  rule is about.
- **`:why`** is what gets quoted into a drafted procedure.
- **`:expect`** is optional — and it's the *only* way a drafted observation becomes
  a real `check` instead of a `claim`.
- **`:because`** is the dated incident that earned the rule.

`/procedure` doesn't use the digest — it uses the file. The digest is for **drafting**
(section 6).

Write one when the same system bites you twice. It's a human document: the agent
**reads** it, never writes it.

---

## 6. Drafting one from a session

When you've done a job by asking the agent, you can turn that session into a
procedure. This is a **drafter, not a compiler** — measured on a real deploy:

| | result |
|---|---|
| commands recovered | **12 of 12** |
| reasons found | **38%** (with a rules digest; 17% without) |
| "did it work?" verdicts | **0** — deliberately |

So expect: the **commands** are there, some **reasons** are attached, and the rest is
an explicit TODO you fill in. It never invents a verdict.

Every line it couldn't fill says so:

```clojure
(claim sed-diff
  :why "TODO — no rule found in the memory store. The agent did this in session
        engage-box/4c8b5bf8; confirm WHY before relying on it."
  (sh "sed -n '80,151p' /tmp/devices.diff"))
```

Grep for `TODO` in a draft and you have your edit list.

Drafts are `:provenance :agent`, so a machine-written procedure can never pass for
yours.

---

## 7. What to actually do

**The first time you do a job twice**, write it down as a procedure. Start with the
three or four commands that matter and one check that would have caught the thing that
went wrong last time.

Then `check` it, `run` it, and keep `:why` honest — write the reason, not a
description.

**The second time the same system bites you**, add a `rule` to `rules.edn`. That's
what makes the next draft useful instead of a skeleton.

---

## 8. Things that will confuse you

| I expected | actually |
|---|---|
| a `check` with no `:expect` protects me | it can never fail — use `claim` instead |
| `yes=1` is the normal way to run | it's for when you mean *all* of them; leave it off and approve per step |
| `/procedure run` when there's no project | it picks one for you — grog is always in a project |
| an empty `(sh "")` | refused: a form that runs nothing and reports success |
| a `:when` typo is harmless | `check` rejects it, because it would mean *always run* |
| two procedures with the same name | the file name and the `(command …)` id must agree |

---

## 9. The one-line summary

**`check` is free and runs nothing. `run` stops at the first failure and asks before
it mutates. `:why` is the sentence you want at 2am.**

If a procedure is worth running twice, it's worth a `rules.edn` entry so the next
draft is not a skeleton.
