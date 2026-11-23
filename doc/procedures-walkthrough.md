# How a deploy became a procedure, start to finish

A real one, with the real numbers. `engage-box`, 2026-11-18: build `cms-wavesim`
from GitLab, ship it to the cloud box, swap it in, verify it.

The call was one line:

```
build ready for the cloud server:
cms-wave branch lmp/mobile-work
cms-executive branch lmp/mobile-orientation
g550-5204 devices.edn config branch lmp/mobile-orientation
```

The agent took **82 tool calls** and about 40 minutes. The procedure is **7 steps
and 11 checks**, and it runs in about 22 minutes with no model — mostly
*waiting*, which you can leave.

Worked example: [`doc/example-wavesim-deploy.edn`](example-wavesim-deploy.edn).
It validates, and `scripts/walkthrough-test.clj` pins the behaviour this walks
through.

---

## Part 1 — what the agent actually did

Of the 82 calls:

| | count | what |
|---|---|---|
| **steps** | 12 | changed something |
| **checks** | 35 | looked at something to decide |
| **noise** | 35 | finding its feet, dead ends |

So **43% was thrown away.** That's the first job, not writing anything down.

### The noise, concretely

Calls 0–38 are how it found its feet. `pwd && ls -la`, then reading
`project.edn`, then `directory_tree`, then five documents, then a `skill {}` that
returned `"available skills: , , "` (a dead loader — fixed since), then a hunt for a
GitLab token that wasn't where it looked.

Calls 40, 42, 67 and 71 are `sleep 120; tail …` polls **killed at the tool
timeout**. They're not part of the deploy — they're a property of *the agent's* 60s
tool limit. Baking them in would make the procedure four times slower and no more
correct.

Calls 52, 64 and 79 are duplicate probes: it ran `docker run alpine ip link` again
after 50, `sed` again after 63, and grepped the runbook twice.

### The 12 steps, in the order it ran them

```
39  ./fetch            — download CI artifacts + devices.edn from GitLab
44  ./uncork           — assemble app/
46  make build         — build the image
54  docker run wtest    — test it locally
59  docker rm wtest     — tear the test down
62  docker tag … -prev  — keep the rollback image
66  docker save | ssh   — ship it (4.1 GB streamed)
69  docker tag … -prev  — again, on the box this time
70  ssh … swap         — stop+rename old, run new
76  write_file          — write the deploy note
77  edit_file           — update the runbook
81  edit_file           — fix the stale peer check in the runbook
```

**Six of the 12 do not become steps of the procedure**, and each is a judgement call:

| dropped / merged | why |
|---|---|
| 54 + 59 (`docker run wtest`, `docker rm wtest`) | a local smoke test of the image. It's a real safety step — but it needs a host with docker and 4 GB free, so a procedure that *ships* doesn't require it. Add them back if your build host is not the box. |
| 76–81 (write the note, update the runbook, fix the peer check) | bookkeeping *about* the deploy. A procedure that writes into your `notes/` is a procedure that dirties your repo on every run. |
| 69 (`docker tag … -prev` on the box) merged into 62 | 62 tags the *local* image; 69 tags the *running* one on the box. The procedure merges them into one `keep-prior` step that inspects the box and tags only when the ids collide — which is the case 69 was actually for. |

So: **12 session steps → 7 procedure steps.** Five are dropped outright (2, 4, 5, 11,
12 in the list above) and one merged into another (8 into 6). That is exactly the
judgement the classifier cannot make for you: it says which calls *changed something*,
not which changes belong in a repeatable procedure. It hands you 12 and you keep 7.

---

## Part 2 — writing it down

Start from the trajectory, not from a blank page. The commands are already there;
what isn't is why any of them are right.

### The gate — the checks that would have caught the last failure

Before writing a single step, ask: **what went wrong last time?** Three things,
from the runbook and the store:

```clojure
(check disk-on-box
  :why "the box's / is a 23G volume and this image is 4.1 GB, so a load with
        under ~6 GB free fails halfway and leaves a half-written image"
  :expect "ok"
  (sh "ssh -i ${key} ${box} 'df --output=avail -k / | tail -1' | awk '{exit !($1>6000000)}' && echo ok"))
```

That `:why` is not invented. It's from the store: *"a full disk fails the load
halfway and leaves a half-written image"* plus *"the box's / is a 23G volume"* and
the measured size of the image. That is what a `rules.edn` is for (Part 4).

### The steps — one per state change

Every one of these came from the session verbatim, with two fixes:

```clojure
(step fetch
  :why "devices.edn comes from GitLab configurations/g550-5204 @ lmp/mobile-orientation,
        fetched as a raw repo file — NEVER from a local copy, which goes stale
        silently and yields an image whose stamp lies"
  :mutating true
  (sh "cd ${builddir} && ./fetch > /tmp/fetch.log 2>&1 && tail -20 /tmp/fetch.log"))
```

Two fixes to the session's version, both because the session was **interactive** and
a procedure is not:

| the session | the procedure | why |
|---|---|---|
| `nohup ./fetch &` then `sleep 45; tail` | `./fetch && tail` | no backgrounding: a procedure runs one thing at a time, and `nohup` in a step is how a failure goes unnoticed |
| `sleep 100; tail -5 build.log` | `make build … && tail -5` | same |
| tag `20261118` hardcoded | `${tag}` | it differs every build |

A `:timeout` on the slow ones, because `fetch` and `build` can run for 20 minutes and
the runner's default kills at 60 minutes.

### The order that is the whole point

```clojure
(step keep-prior              ; BEFORE the load, not after
  :why "docker load over a colliding tag MOVES the tag and leaves the previous
        content only as <none>, where nothing references it and a prune reaps it.
        Re-tag FIRST, and only after proving the tag id equals the running
        container's .Image"
  :mutating true
  (sh "ssh … 'run=$(docker inspect wavesim --format {{.Image}}); id=$(docker inspect cms-wavesim:${tag} --format {{.Id}}); if [ \"$id\" = \"$run\" ]; then docker tag \"$run\" cms-wavesim:${tag}-prev; fi'"))
```

The agent learned this the hard way: it shipped, *then* found the tag had moved. The
`:why` records the mechanism so the next person doesn't re-learn it.

### The verification — where "it worked" is measured, not claimed

```clojure
(step settle
  :why "three peers must elect a raft leader; a check run too early reports
        'Restarting' and looks exactly like a failed deploy"
  (sh "sleep 80; echo settled"))

(check changed-image
  :why "the deploy question in one line: the running image IS the tag that was
        shipped, not the one that was replaced"
  :expect "CHANGED-IMAGE"
  :not-expect "SAME-AS-REPLACED"
  (sh "ssh … 'run=$(docker inspect wavesim --format {{.Image}}); …'"))
```

`settle` is a step and not a check because it *waits* — it isn't verifying
anything, it's making the next thing verifiable. And `changed-image` needs **both**
`:expect` and `:not-expect`: the value is one of three, and `OTHER` must not pass
either.

That's 7 steps and 11 checks. Everything used a `${ref}` that is a declared input:

```clojure
(input tag     :required true :desc "the image tag, e.g. 20261118")
(input prev    :required true :desc "the tag to keep as rollback, e.g. 20261117")
(input box     :default "engage"            :desc "the ssh host alias")
(input key     :default "~/.ssh/cms-gitlab" :desc "the ssh key")
(input builddir :default "/d/cms-aero/…"    :desc "the build tree")
(input box-ip  :required true :desc "the box's PUBLIC address, for the proxy checks")
```

---

## Part 3 — invoking it later

That's the whole point, so here it is in one command.

```sh
/procedure run wavesim-deploy tag=20261123 prev=20261118 box-ip=144.202.65.138
```

### First, always:

```sh
/procedure check wavesim-deploy
# wavesim-deploy is runnable: build cms-wavesim from GitLab, ship it, swap, verify
#   (6 input(s), 11 check(s), 7 step(s))
```

That **touched nothing**. It is the only way to find a typo in a `${ref}` without
touching the box.

### Then it runs, and this is what you see:

```
procedure wavesim-deploy — build cms-wavesim from GitLab, ship it, swap, verify
  build cms-wavesim from GitLab, ship it to the box, swap it in, verify
      disk-on-box → ok (240 ms)
      rollback-image-exists → ok (310 ms)
      fetch → ok (412903 ms)
      uncork → ok (88341 ms)
      build → ok (611022 ms)
      provenance-baked → ok (410 ms)
      devices-md5 → ok (430 ms)
      keep-prior → ok (620 ms)
      ship → ok (142004 ms)
      swap → ok (4110 ms)
      settle → ok (80003 ms)
      changed-image → ok (390 ms)
      peers → ok (280 ms)
      no-mult-tap → ok (300 ms)
      raft → ok (290 ms)
      on-box → ok (410 ms)
      through-nginx → ok (250 ms)
      mobile-urls → ok (240 ms)

OK — 7 step(s) in 1341000 ms
```

**About 22 minutes, no model, no tokens.** Read that number honestly: the four big
ones are waits, not work —

| | |
|---|---|
| `build` | 611 s |
| `fetch` | 413 s |
| `ship` | 142 s |
| `uncork` | 88 s |
| `settle` | 80 s |
| everything else (11 checks + 2 steps) | ~7 s |

So the traffic is **~1350 seconds of waiting and 7 seconds of anything else.** The
point is not that a procedure is faster than the agent — the agent also waited. The
point is:

  * you can walk away. Nothing asks you a question at minute 25.
  * it is the same 40 commands every time, not a new 82-call trajectory.
  * when it fails at `build`, you resume at `build` — the 413-second fetch is not
    repeated.
  * it costs no tokens, and it cannot decide to do something else.

### When it fails

**A check fails** — nothing runs:

```
      disk-on-box → FAILED: expected the output to contain "ok" (240 ms)

Nothing was run: 1 check(s) failed.
```

Nothing was built, nothing was shipped. Fix the disk, run it again.

**A step fails** — it stops there and tells you where to resume:

```
      build → FAILED: exit 2 (611022 ms)

Stopped at step build. Fix it, then resume with :from 5
```

```sh
/procedure run wavesim-deploy tag=20261123 prev=20261118 from=5
```

It resumes at `build` — and **skips the fetch**, because that already succeeded. The
`.edn` file is the state: you don't lose the 7 minutes of fetching (`from=5`
is the fifth form — `build` — and forms 1-4 are skipped because they succeeded).

**A `:mutating` step** — it asks, one at a time:

```
      about to run ship — this MUTATES. Run it? [y/N]
```

Answer `n` and the run stops with nothing shipped. That is what `--yes` would have
skipped for all 7 steps at once; there is no `yes=1` unless you mean all of them.

### The history, which is why you can trust it

```sh
/procedure list
```

```
wavesim-deploy    a deploy that was tested  [11 check(s), 7 step(s)]
                  last run 2026-11-23T09:14:02Z — ok (7 step(s), 1341000 ms)
rollback-wave     BROKEN: …
```

**A failed run is recorded too**, with the step it stopped at — so "when did this
last pass" is answered honestly, not by omission.

---

## Part 4 — where the `:why` came from

Two of the eleven `:why` came from the store. Nine came from the trajectory (the
order things happened) or from the runbook. That was 17% and it was too low.

The fix is `rules.edn` — the reasons, written down once, each with its trigger:

```clojure
(rule rollback-before-load
  :about "re-tag the running image before a same-date load"
  :why "docker load over a tag the box already holds MOVES the tag and leaves the
        previous content only as <none>, where a prune reaps it"
  :matches ("docker\\s+load" "-prev")
  :expect "CHANGED-IMAGE")
```

`engage-box/rules.edn` in that project has all nine, and with it **38% of forms get a
real rule** in a draft, up from 17%. And a rule with `:expect` is the only way a
drafted observation becomes a real `check` instead of a `claim`.

### What it actually matches, on this example

Run against the eleven commands from the example above, the nine rules match six:

| form | rule | verdict |
|---|---|---|
| `disk-on-box` | `disk-before-large-load` | — |
| `uncork` | `device-config-from-gitlab` | — |
| `keep-prior` | `rollback-before-same-tag-load` | — |
| `ship` | `rollback-before-same-tag-load` | — |
| `no-mult-tap` | `no-mult-tap-in-logs` | — |
| `on-box` | `port-4444-is-filtered` | `"200"` |
| `through-nginx` | `port-4444-is-filtered` | `"200"` |

**Five get nothing**: `fetch`, `build`, `settle`, `peers`, `changed-image`. Two of
those are real gaps — there is no rule yet for "the fetch writes `stamp.edn` only at the
end, so a killed fetch leaves a stamp that lies", and none for "a container that just
started says Restarting". Those are the next two `rule` forms to write, and they exist
because this table shows them missing.

Note what `keep-prior` and `ship` share: one rule covers both, which is right — it is
the same mechanism (the tag collides), met from two directions. That is the difference
between a rule about a *system* and a rule about a *command*.

---

## The short version

1. **Do the job by asking.** It takes 40 minutes and 82 tool calls.
2. **Throw away 43% of it.** The orientation and the dead ends — the classifier does
   this, and it never drops a step.
3. **Write 7 steps and 11 checks.** Checks first: they're what catches the last
   failure.
4. **Give every reason a `:why`** — the mechanism, not a description.
5. **`check`, then `run`** — 40 minutes of turn becomes 22 minutes of mostly
   waiting, and it verifies itself.

**The only thing you're really writing down is the reasons.** The commands were
already in the session.
