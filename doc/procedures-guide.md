# Procedures — a user guide

A **procedure** is a job written down once and run again on demand, **with no model**.
No conversation, no tokens, no minutes of the agent re-deriving something it already
did.

This guide covers what works today. Everything below was run before it was written.

---

## 1. The one-minute version

```sh
/proc list                       # what this project can run
/proc check deploy               # validate — runs NOTHING
/proc run deploy tag=20261123
```

A procedure lives at `~/grog-projects/<proj>/procedures/<name>.edn`. If the project
has none:

```sh
/proc list
# No procedures in /home/you/grog-projects/mysite/procedures
```

`/proc` is the command — it is short because a command you half-remember must be
cheap to spell. `/procedure` is a longer alias that still works everywhere, and
nothing about the format depends on the name.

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

**`check` vs `claim`** — this is the one distinction to get right:

- **`check`** has a verdict (`:expect`). It gates the run: fail it and no step runs.
- **`claim`** has no verdict. It's printed and never stops anything.

Rule: **if you cannot say what the output should contain, use `claim`.** A `check`
with no `:expect` can never fail, so it looks like a gate and gates nothing.

### `:why` — the only part that is not mechanical

`:why` is a sentence, and the difference between a useful one and a useless one is
whether it survives being read a year from now by someone who wasn't there.

**Useless** — restates the command:

```clojure
(step load-image :why "load the docker image"
  (sh "ssh box 'gunzip | docker load'"))
```

**Useful** — says why *this* command and not the obvious one:

```clojure
(step stream :why "stream, never a tarball on disk — the box has ~4 GB free and an image is ~4 GB"
  (sh "docker save myimg | gzip -1 | ssh box 'gunzip | docker load'"))
```

That second one tells you what the constraint is, so when the box gets a bigger disk
you know the step can change. The first one tells you nothing, and you'll keep it out
of superstition.

The test: **does it name a fact you could check?** Real ones from a working deploy:

| `:why` | names |
|---|---|
| "a full disk fails the load halfway and leaves a half-written image" | a consequence |
| ":4444 is filtered from outside by the Vultr firewall; :80 is the only entry point" | an external constraint |
| "standing rule (2026-09-21): always leave one prior image, or a bad deploy is a rebuild" | a policy, dated |
| "the months-old pre-rework demo is dead weight; NOT ${prev} — the rollback image must stay" | a distinction that looks like a contradiction |

Sizes and dates are good. "Important" and "carefully" are not.

---
---

## 3. The three commands

### `/proc list`

```
deploy               ship an image and verify it  [2 check(s), 5 step(s)]
                     last run 2026-11-22T14:30:05Z — ok (5 step(s), 812 ms)
backup               BROKEN: ...
restore              INVALID (1) — /proc check restore
```

Three states, and the difference matters:
- **nothing** — readable and runnable
- **`BROKEN`** — it doesn't even parse
- **`INVALID`** — it parses but would refuse to run; `/proc check` says why

The second line is the run history: **when it last ran, and what happened**.

### `/proc check <id>`

```sh
/proc check deploy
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

### `/proc run <id> [k=v …]`

```sh
/proc run deploy tag=20261123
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
/proc run deploy yes=1     # only when you mean ALL of them
```

**When a step fails, it stops** and tells you where to resume from:

```
      ship → FAILED: exit 1

Stopped at step ship. Fix it, then resume with :from 3
FAILED at step ship — fix it, then: /proc run deploy from=3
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
/proc check hello
/proc run hello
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
- `:required` **prompts** you when you don't pass it (`/proc run` asks). A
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
/proc check <name>           # after every edit — it is free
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

`/proc` doesn't use the digest — it uses the file. The digest is for **drafting**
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

## 7. Doing it for real, step by step

Not advice — the sequence, with what you should see.

### Turn a job you just did into a procedure

```sh
/proc list                      # confirm there isn't one already
# No procedures in /home/you/grog-projects/mysite/procedures
```

Write the file. Start with **the one command that changed the world** and **the one
check that would have caught the last failure**. Not everything — two forms.

```clojure
(command deploy
  :about "ship mysite to the box"
  (check disk :why "a full disk fails the load halfway" :expect "ok"
    (sh "ssh box 'df --output=avail -k / | tail -1' | awk '{exit !($1>6000000)}' && echo ok"))
  (step ship :why "stream, the box has 4G free" :mutating true
    (sh "docker save mysite | ssh box 'gunzip | docker load'")))
```

Then, in order:

```sh
/proc check deploy
```

You are looking for `deploy is runnable`. If it isn't, it tells you the line and the
problem — fix that before going on. **This touched nothing.**

```sh
/proc run deploy
```

You are looking for `disk → ok`, then a prompt before `ship`. Answer `n` the first
time just to prove the gate works — the run stops and nothing ships.

```sh
/proc run deploy        # this time, yes
```

You are looking for `OK — 1 step(s) in …`.

### Add the next form only when you have a reason

Every form you add should be there because a specific thing went wrong. Then its
`:why` writes itself:

| what happened | the form you add |
|---|---|
| shipped, but the peers weren't healthy | `(check peers :expect "3" (sh "ssh box 'ps ax \| grep -c node'"))` |
| it was healthy, then died an hour later | `(claim logs :why "the crash is 40 lines in" (sh "ssh box 'docker logs --tail 40'"))` |
| the rollback image was gone when you needed it | `(step keep-prior :mutating true :why "…" (sh "…"))` **before** the ship |

That's the whole method: **the procedure grows one failure at a time.**

### Add a rule when the same thing bites you twice

```clojure
(rule disk-halfway
  :about   "a full disk leaves a half-written image"
  :why     "a full disk fails the load halfway and leaves a half-written image,
            so the disk check must come BEFORE the stream, not after it fails"
  :matches ("docker\\s+load" "df\\s+-h")
  :expect  "ok"
  :because "2026-11-18: load died at 60%, image was unusable and took an hour to clean")
```

Now the next time you draft a procedure from a session, that step arrives with a real
reason and a real verdict instead of a TODO. Measured: this took a draft from 17% to
38% of forms carrying a real rule.

### When to stop

A procedure is done when it has the checks that would have caught the failures you've
actually had. Not the ones you can imagine. Two checks and five steps that run every
week beat twenty that nobody trusts.

---

---

## 8. Things that will confuse you

| I expected | actually |
|---|---|
| a `check` with no `:expect` protects me | it can never fail — use `claim` instead |
| `yes=1` is the normal way to run | it's for when you mean *all* of them; leave it off and approve per step |
| `/proc run` when there's no project | it picks one for you — grog is always in a project |
| an empty `(sh "")` | refused: a form that runs nothing and reports success |
| a `:when` typo is harmless | `check` rejects it, because it would mean *always run* |
| two procedures with the same name | the file name and the `(command …)` id must agree |

---

## 9. The one-line summary

**`check` is free and runs nothing. `run` stops at the first failure and asks before
it mutates. `:why` is the sentence you want at 2am.**

If a procedure is worth running twice, it's worth a `rules.edn` entry so the next
draft is not a skeleton.
