// grog web client — the text face for anything the OS stack cannot draw.
//
// WHY THIS FILE EXISTS. On 2026-11-29 a transcript came back with every Han
// character drawn as an empty box (□). The DATA was perfect — the session record
// holds correct UTF-8 — so this is a DISPLAY failure: Chromium asks fontconfig
// for `monospace`, fontconfig answers with a font that has no Han coverage, and
// every Chinese character boxes. A transcript nobody can read is a transcript
// grog failed to show, so grog ships a face instead of leaving it to the OS.
//
// WHAT IS SHIPPED. `fonts/grog-text.woff2` — 311 KB, built by
// `scripts/build-text-font.clj` from Noto Sans SC, subset to the 1 750 non-ASCII
// codepoints grog's own corpus actually contains (611 Han + 1 139 symbols), plus
// the structural ranges a terminal UI always needs: box drawing (the single most
// common non-ASCII character in grog's transcripts — 67 079 occurrences of `─`
// and friends), arrows, general punctuation, math, geometric shapes, dingbats,
// fullwidth forms, kana, Greek, Cyrillic and emoji.
//
// THE FULL FACE IS 17.7 MB and this is 311 KB (1/56th). Not bundling the full
// one is a decision, not an oversight: grog runs on machines with no CJK text at
// all, and 17.7 MB would be larger than the rest of the client together.
//
// IT IS STILL A FALLBACK, AND GOES LAST. It sits at the end of each stack, so a
// real OS face (or a user's own) always wins where it exists; this only fills in
// characters the preferred faces lack. That is what stops a bundled face
// typographically owning text on a machine that already has a good one.
//
// A FULL FACE WINS WHEN ONE IS NAMED:
//   GROG_FONT_FILE=~/fonts/NotoSansKR-Regular.otf   one face (e.g. Korean)
//   GROG_FONT_DIR=/usr/share/fonts/noto-cjk         a directory of faces
// Nothing is copied: the face is declared with a file:// url, which Chromium
// honours for a local page. Unset is the common case and changes nothing.
//
// LICENSING. The subset is SIL Open Font License 1.1 (see fonts/OFL.txt) and is
// RENAMED, as the OFL requires of a modified version — see scripts/rename-font.py.

const fs = require("fs");
const path = require("path");

const STYLE_ID = "grog-font-fallback";

// `monospace` / `sans-serif` are GENERIC families resolved by the browser and
// fontconfig, so a custom face appended to a custom stack is never consulted by a
// page that asks only for `monospace`. grog's own CSS uses these variables, and
// the generic names stay in the stack so an OS face still wins where it exists.
const BUNDLED = '"grog-text"';

const MONO_STACK = [
  "ui-monospace", '"SF Mono"', '"SFMono-Regular"', "Menlo", "Monaco",
  '"Fira Code"', '"DejaVu Sans Mono"', '"Liberation Mono"', "Consolas",
  "monospace", '"grog-cjk-override"', BUNDLED,
].join(",");

const SANS_STACK = [
  "ui-sans-serif", "system-ui", "-apple-system", '"Segoe UI"', "Roboto",
  "sans-serif", '"grog-cjk-override"', BUNDLED,
].join(",");

function isFontFile(p) {
  return /\.(otf|ttf|ttc|woff2?)$/i.test(p);
}

function usableFile(p) {
  try {
    return !!p && fs.existsSync(p) && fs.statSync(p).isFile() && isFontFile(p);
  } catch (_) {
    return false;
  }
}

// The faces a user pointed at, in preference order. Never throws: an unreadable
// path is simply not used, because a bad env var must not take the window down.
function overrideFaces() {
  const out = [];
  const file = (process.env.GROG_FONT_FILE || "").trim();
  const dir = (process.env.GROG_FONT_DIR || "").trim();
  if (file && usableFile(file)) out.push(file);
  if (dir) {
    try {
      fs.readdirSync(dir)
        .filter(isFontFile)
        .sort()
        .forEach((n) => {
          const p = path.join(dir, n);
          if (usableFile(p)) out.push(p);
        });
    } catch (_) { /* a missing directory is simply not used */ }
  }
  return out;
}

// A path as a CSS url(). `encodeURI` leaves `/` and `:` alone, which is what a
// file:// url needs, and escapes a space or `#` in a home directory that would
// otherwise truncate the url.
function fileUrl(p) {
  return "file://" + encodeURI(p.replace(/\\/g, "/"));
}

function stylesheet() {
  const parts = [];

  // A full face, when the user named one. `format()` is left off deliberately: a
  // .ttc is a collection and naming the wrong format makes Chromium skip the face
  // silently — which is the failure this file exists to end.
  overrideFaces().forEach((p) => {
    parts.push('@font-face{font-family:"grog-cjk-override";' +
               'src:url("' + fileUrl(p) + '");font-display:swap;}');
  });

  // The bundled subset. `fonts/…` is relative to index.html, which is what
  // `loadFile` serves.
  parts.push('@font-face{font-family:"grog-text";' +
             'src:url("fonts/grog-text.woff2") format("woff2");font-display:swap;}');

  parts.push(":root{--grog-mono:" + MONO_STACK + ";--grog-sans:" + SANS_STACK + ";}");
  parts.push("body{font-family:var(--grog-sans);}");
  return parts.join("\n");
}

// Called ONCE, from the window's create hook, before the page loads. A failure
// here is a console warning and nothing more: the transcript matters more than
// the font.
function installFontFallback() {
  try {
    return stylesheet();
  } catch (e) {
    console.warn("[grog] font fallback not installed:", e && e.message);
    return "";
  }
}

module.exports = {
  installFontFallback, STYLE_ID, MONO_STACK, SANS_STACK, overrideFaces,
};
