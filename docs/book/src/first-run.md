# The first run: ouroboros & bootstrap

A brand-new grog has no provider, model, or key, so it cannot think yet. Two
things happen on first launch, both fully offline.

## 1. The bootstrap page

Instead of a transcript you get a *getting-started* page: **Job 1 — get your LLM
online**. It names the three steps:

1. Set `:llm :url` and `:llm :model` in `grog.edn`.
2. Store the key: `/secret set LLM_API_KEY <value>`.
3. Restart grog.

The composer stays usable, because `/secret` is handled locally and needs no
model.

## 2. The `ouroboros` project

grog seeds **one** project, named after the snake that eats its tail — the
getting-started project. Its `SOUL.md` makes the agent your onboarding guide,
and grog's own documentation is mounted into it as a workspace folder named
`grog-docs/`. The agent therefore reads the *shipped* docs and walks you through
setup, `grog doctor`, and a first smoke test.

The docs are **referenced, never copied** — the app bundle is the single source
of truth, so upgrading grog upgrades the docs the agent reads.

`ouroboros` is (re)created when you have **no projects at all**, or when grog's
config home has just been seeded or reset — so deleting `~/.config/grog` and
relaunching brings the welcome back. It never displaces your own work.

## When the bootstrap page shows again

The bootstrap page shows again on any fresh config home, and it reports *grog's*
readiness only: the "three steps" retire once **grog** has its own key (or
points at a local endpoint).

> Guided setup is much easier with a capable model. On a small local model,
> expect to lean on `grog doctor` and the docs rather than the model's
> reasoning. The choice of model is yours.