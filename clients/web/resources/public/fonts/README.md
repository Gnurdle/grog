# Fonts the web client ships

## `grog-text.woff2` — the transcript's text face (311 KB)

**Why it exists.** On 2026-11-29 a transcript came back with every Chinese
character drawn as an empty box (`□`). The data was fine — the session record
holds perfect UTF-8 — so it was a **display** failure: Chromium resolves
`monospace` through fontconfig, fontconfig answered with a font that has no Han
coverage, and every Chinese character boxed.

**What it is.** A **subset** of [Noto Sans SC](https://fonts.google.com/noto),
cut to the characters grog's own corpus actually contains:

| | |
|---|---|
| distinct non-ASCII codepoints in the corpus | **1 750** |
| — Han (frequency-ordered) | 611 — the top 1 000 cover 100% of every Han ever printed |
| — everything else (frequency-ordered) | 1 139 |
| full face (Noto Sans SC) | 17.7 MB |
| this subset | **311 KB** (1/56th) |

Derived from **737 real files** under `~/grog-projects/*/{state/sessions,dialog,notes}`
— 294 conversations, 245 461 non-ASCII characters. The list is a fact about that
corpus, not about Chinese in general.

It also carries the **structural ranges** a terminal UI needs regardless of what
was said: box drawing (the single most common non-ASCII character in grog's
transcripts — `─` and friends, 67 079 occurrences), arrows, general punctuation,
math operators, geometric shapes, dingbats (`✅ ⚠ ✕ ✔ ❌ ⚡`), fullwidth forms,
kana, Greek, Cyrillic, Latin-1/Extended, and the emoji planes.

**It is a fallback, and it goes LAST** in every font stack, so a real OS face (or
one you name yourself) always wins where it exists. This only fills in characters
the preferred faces lack.

**It is not Korean.** Noto Sans SC has no Hangul syllables at all (measured: U+D55C
and U+AD6D are absent from its cmap). A Korean user needs `GROG_FONT_FILE` pointing
at Noto Sans KR.

## Rebuilding it

```
# one-time: the 17.7 MB source face
curl -L -o /tmp/NotoSansSC.ttf \
  'https://github.com/google/fonts/raw/main/ofl/notosanssc/NotoSansSC%5Bwght%5D.ttf'

bb scripts/build-text-font.clj
```

It re-derives the character list from `~/grog-projects` (override with
`GROG_PROJECTS_HOME`), so running it on another machine yields a face for **that**
machine's text. Requires `pyftsubset` (fonttools) and `brotli`.

## Using a full face instead

```
GROG_FONT_FILE=~/fonts/NotoSansKR-Regular.otf   # one face
GROG_FONT_DIR=/usr/share/fonts/noto-cjk         # a directory of faces
```

Nothing is copied — the face is declared with a `file://` url. When one is named it
is preferred over the bundled subset. Unset is the common case and changes nothing.

## Licensing

**SIL Open Font License 1.1** — see `OFL.txt` (M PLUS 1p) and the licence text in
the font's own name table (id 13) for `grog-text`.

The subset is a **modified** version of Noto Sans SC, which carries `Reserved Font
Name 'Source'`. OFL 1.1 requires a modified version to be **renamed**, so the
subset is `grog text` / `grogtext-Regular` — see `scripts/rename-font.py`, which is
part of the build and not an optional step. Distributing it still called "Noto Sans
SC" would be a licence violation.

## `OFL.txt`

The SIL Open Font License 1.1 text that covers `grog-text.woff2`. Attribution for
the subset lives in the font's own name table (id 13) as well, because a licence
that travels only as a sidecar file gets separated from the font.

### A note on M PLUS 1p

M PLUS 1p (1.7 MB, also OFL) used to sit here unreferenced and was **removed**. It
is a *Japanese* face with partial Han coverage (69 of 110 distinct Han in a
realistic Chinese transcript), so as a fallback it produced a **mixture** of
readable and boxed characters — which reads as corrupted text rather than as a
missing font. `grog-text.woff2` supersedes it in every case.
