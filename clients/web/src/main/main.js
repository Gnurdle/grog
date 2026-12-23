// grog web client — Electron main: the CLIENT HOST.
//
// THE SPINE STANDS ALONE. The GUI is one CLIENT of it, not its owner.
//
// Three transports, tried in this order (all one code path downstream):
//   1. LOCAL SPINE (default, no env needed) — dial the Unix socket a standing
//      spine published in ~/.config/grog/endpoints/default.json (else the
//      well-known `$XDG_RUNTIME_DIR/grog-<user>.sock`). No token: the socket is
//      mode 0600, so the filesystem is the credential.
//   2. TCP ATTACH (GROG_SERVER_HOST set) — dial a spine on another machine.
//      Always token-authenticated (`grog.endpoint`); the token comes from the
//      rendezvous file or GROG_SERVER_TOKEN.
//   3. EMBEDDED (fallback) — nothing is listening, so spawn the spine as OUR
//      CHILD over stdio (its stdin EOF is its designed shutdown) and remember
//      that WE own it: only a spine we spawned may be killed by `shutdown`.
//
// Why this order matters: closing the window used to end the spine and every
// session in it. Now the window closing is just... a client going away, and a
// turn that was running keeps running. `GROG_SPINE_NO_SPAWN=1` makes the client
// refuse to spawn at all — the "there is a service, the GUI is only a view"
// mode, where a missing spine is an error rather than a quiet respawn.
//
// It also forwards window focus, which the question-visibility rule needs
// (doc/clients/web-client-plan.md §3.4.1).
const { app, BrowserWindow, dialog, ipcMain, Menu, screen, session, shell, Tray, nativeImage } = require("electron");
const net = require("net");
const os = require("os");
const path = require("path");
const fs = require("fs");
const { execFile, spawn, spawnSync } = require("child_process");

// Logging first, so everything after it (including a failed spawn) is captured.
// One file per client instance: $GROG_LOG -> else ~/grog, as <base>.<pid>.log.
const log = require("./log");
const configSeed = require("./config-seed");
const desktopInstall = require("./desktop-install");
// The CJK / symbol fallback face. Chromium resolves `monospace` through
// fontconfig, and on a machine with no Han font every Chinese character draws as
// an empty box — the data is perfect UTF-8, but nobody can read the transcript.
// See cjk-fallback.js for why the bundled face is a last-resort fallback and not
// the primary, and for GROG_FONT_FILE / GROG_FONT_DIR.
const fontFallback = require("./cjk-fallback");
const LOG = log.install();
LOG.tee();
console.log(`[grog-client] log file: ${LOG.path}`);

// The socket path must be computed EXACTLY as `grog.endpoint/default-socket-path`
// does, or the client looks where the server never listened: GROG_SERVER_SOCKET
// wins; else $XDG_RUNTIME_DIR/grog-$USER.sock; else the config home (0700 —
// NOT /tmp, which is world-writable and would make the socket reachable by any
// user on the box).
const CONFIG_HOME =
  process.env.GROG_CONFIG_HOME
  || path.join(process.env.XDG_CONFIG_HOME || path.join(os.homedir(), ".config"), "grog");
const SOCKET_PATH =
  process.env.GROG_SERVER_SOCKET
  || path.join(process.env.XDG_RUNTIME_DIR || CONFIG_HOME,
                `grog-${process.env.USER || process.env.USERNAME || "user"}.sock`);

// --- transport configuration (see the header for the three modes) -----------
const FORCE_ATTACH = !!process.env.GROG_SERVER_HOST;      // remote/other-machine
const NO_SPAWN = process.env.GROG_SPINE_NO_SPAWN === "1"; // service-only mode
const ATTACH_HOST = process.env.GROG_SERVER_HOST || "127.0.0.1";
const ATTACH_PORT = Number(process.env.GROG_SERVER_PORT || 9640);
// Where a standing spine publishes how to reach it (grog.endpoint/rendezvous-file).
const RENDEZVOUS = path.join(CONFIG_HOME, "endpoints", "default.json");

// --- the wire protocol version ----------------------------------------------
//
// THIS MUST EQUAL `grog.wire/protocol-version` (src/grog/wire.clj). The number
// lives twice because the two halves are two languages and there is no codegen
// between them; `scripts/wire-version-test.clj` READS BOTH FILES and fails the
// build if they disagree, then proves the refusal against a real spine. A
// constant kept in two places is only safe when something checks it.
//
// What it buys: a renderer older than its spine can no longer be SERVED. Every
// frame declares this, the spine refuses a mismatch (error -32002) instead of
// answering in a dialect the UI will misread, and this side refuses a spine that
// answers with a different number — so "which half is stale" is a fact, not a
// debugging session. See grog/wire.clj for the full argument.
const WIRE = 1;

// The one instruction given to a user who is running a stale UI.
const UPDATE_HINT = "run `bb dist`, then relaunch the app";


let mode = null;        // "socket" | "tcp" | "spawned" — what we are running as
let ownSpine = false;   // did WE spawn it? only then may shutdown kill it
// THE TRAY, shown only while this window is DETACHED: the one way back
// (reattach) and the one way to close a spine the detach left running.
let tray = null;
// The child a detach forgot. `own` is the ownership rule: only a spine this
// window spawned may be closed from the tray.
let detachedChild = null;
// When the transport is a socket we spawned the spine for, the transport-up
// line names its pid (the smoke test reaps by it).
let spawnedLabel = null;
// The client lives INSIDE the tree it drives (clients/web/src/main), so the
// spine's working directory must be the TREE ROOT — the one with deps.edn and
// src/grog. Do not trust path arithmetic alone: verify each candidate — a wrong
// root makes the spine die instantly with "Could not locate grog/server.clj on
// classpath" and the UI report "server unavailable".
function looksLikeGrogRoot(dir) {
  try {
    return !!dir
      && fs.existsSync(path.join(dir, "deps.edn"))
      && fs.existsSync(path.join(dir, "src", "grog"));
  } catch { return false; }
}

// A packaged app has no source tree: the jars travel beside it, under
// resources/jars (electron-builder's extraResources — see package.json).
const PACKAGED = app.isPackaged;
const JARS_DIR = PACKAGED ? path.join(process.resourcesPath, "jars") : null;

function packagedJar(prefix) {
  try {
    return fs.readdirSync(JARS_DIR)
      .filter((f) => f.startsWith(prefix) && f.endsWith(".jar"))
      .sort()
      .map((f) => path.join(JARS_DIR, f))[0] || null;
  } catch { return null; }
}

function findGrogHome() {
  // Packaged: there is no tree to find. The backend runs from an absolute jar
  // path, and this is only its working directory.
  if (PACKAGED) return process.resourcesPath;
  const up4 = path.resolve(__dirname, "..", "..", "..", "..");
  const candidates = [process.env.GROG_HOME, up4, process.cwd()].filter(Boolean);
  for (const c of candidates) if (looksLikeGrogRoot(c)) return c;
  return process.env.GROG_HOME || up4;
}

const GROG_HOME = findGrogHome();
if (!PACKAGED && !looksLikeGrogRoot(GROG_HOME)) {
  console.warn(`[grog-client] GROG_HOME=${GROG_HOME} does not look like a grog tree ` +
               `(no deps.edn + src/grog) — set GROG_HOME explicitly`);
}

// The tool bundle the backend hands to the agent loop. A packaged install ships
// it beside the app; from a source tree the backend finds it itself.
const MCP_JAR = PACKAGED ? packagedJar("grog-mcp-") : null;

// The ECA the agent loop runs. Same story as MCP_JAR, and it matters more: ECA is
// resolved by the BACKEND at runtime, so an install with no ECA of its own falls
// through to whatever `eca` is on the user's PATH — an old release, or the copy
// some other editor's extension left behind — and then none of the ECA-side fixes
// grog carries are in play. The jar is built from the patched fork by
// scripts/eca-jar.sh and travels in resources/jars (see doc/eca-fork.md). The
// backend prefers it only when no explicit `:eca :binary` is configured, so a dev
// checkout pointing at live source still wins.
const ECA_JAR = PACKAGED ? packagedJar("eca") : null;

// grog's OWN documentation travels in the bundle (electron-builder
// extraResources -> resources/docs). A packaged AppImage mounts it read-only
// inside the squashfs, so the spine cannot find it by searching — the client
// tells it where the bundle put it. From a source tree there is no bundle, so
// the tree root IS the docs root. Nothing is copied: the bootstrap project
// REFERENCES this directory (grog.docs / grog.bootstrap), so a rebuild flows
// straight through. GROG_DOCS_DIR is what grog.docs/docs-dir reads.
const DOCS_DIR = PACKAGED ? path.join(process.resourcesPath, "docs") : GROG_HOME;

// The starter config examples. A packaged install ships them beside the app
// (electron-builder extraResources -> resources/config.examples); from a source
// tree they live in the repo's own resources/config.examples. Either way the
// client seeds the user's config home from them on first run, so a fresh
// install OR a factory reset is never left with an empty config home and no
// file to edit. `config-seed.js` appends "config.examples", so this is the
// directory that CONTAINS it.
const CONFIG_EXAMPLES_ROOT = PACKAGED ? process.resourcesPath : path.join(GROG_HOME, "resources");

// A client-owned spine: no TCP socket, no MCP HTTP endpoint (tools reach ECA
// through the generated config instead), and its own MCP port range.
const SPINE_ENV_EXTRA = Object.assign(
  {
    // A SPAWNED SPINE IS A DAEMON, NOT A STDIO CHILD. Its stdin EOF is its
    // designed shutdown, so closing its stdin (what a detach does) took it down
    // ~3s later — the opposite of "detach and leave it running". As a daemon
    // (GROG_SERVER_DAEMON=1) it binds its Unix socket and serves it while we
    // attach over that socket: a detach then closes only the connection, and
    // the tray is how the spine is closed from there.
    GROG_SERVER_DAEMON: "1",
    // NO TCP: a client-owned spine must not fight over a known port. But DO bind
    // the Unix socket — that is what lets a second window (or a CLI) attach to
    // the spine this app spawned instead of starting a twin that would fight it
    // for the project locks and the tool ports.
    GROG_SERVER_NO_TCP: "1",
    GROG_MCP_HTTP: "0",
    GROG_MCP_BASE_PORT: process.env.GROG_MCP_BASE_PORT || "9800",
    GROG_DOCS_DIR: DOCS_DIR,
  },
  MCP_JAR ? { GROG_MCP_JAR: MCP_JAR } : {},
  ECA_JAR ? { GROG_ECA_JAR: ECA_JAR } : {},
);

// Spine launch: prefer the self-contained spine jar when it exists (no Clojure
// CLI, no source tree on the machine — the installable shape); fall back to the
// CLI + tree for development checkouts.
const SPINE_JAR = PACKAGED
  ? (packagedJar("grog-spine") || path.join(JARS_DIR, "grog-spine.jar"))
  : path.join(GROG_HOME, "target", "grog-spine.jar");
const SPINE_JAVA_FLAGS = [
  "--add-opens=java.base/java.lang=ALL-UNNAMED",
  "--enable-native-access=ALL-UNNAMED",
];
const SPINE_HAS_JAR = fs.existsSync(SPINE_JAR);
const SPINE_CMD = process.env.GROG_SPINE_CMD
  || (SPINE_HAS_JAR ? "java" : "clojure");
const SPINE_ARGS = process.env.GROG_SPINE_ARGS
  ? process.env.GROG_SPINE_ARGS.split(/\s+/).filter(Boolean)
  : (SPINE_HAS_JAR
      ? [...SPINE_JAVA_FLAGS, "-cp", SPINE_JAR, "clojure.main", "-m", "grog.server"]
      : ["-M", "-m", "grog.server"]);
let spine = null;

let win = null;
let sock = null;
let connected = false;
let connecting = false;
// THE USER PULLED THIS WINDOW OFF THE SPINE (the spine control's "Detach").
// A detach is not "the spine went away": the retry ladder must not run, and the
// window must not say "unreachable" about something the user did on purpose.
// Cleared by `reattach` (or by the next `connect` the ladder is told to run).
let detached = false;
let buf = "";
let nextId = 1;
const pending = new Map();     // jsonrpc id -> {resolve, reject}
let retryTimer = null;
// reconnect backoff: quick at first (a restart is normally seconds away), then
// slowing to a cap — so a server that's down for a while isn't hammered every
// 2s forever (e.g. `systemctl --user stop grog-server`).
const RETRY_MIN_MS = 1000;
const RETRY_MAX_MS = 30000;
let retryDelay = RETRY_MIN_MS;
let retryAttempts = 0;
let nextRetryAt = 0;

function send(method, params) {
  if (win && !win.isDestroyed()) win.webContents.send("grog:notify", { method, params: params || {} });
}

function notifyRenderer() {
  send("server-status", {
    connected,
    // `detached` is the USER's choice and is a different fact from `connected
    // false`: one is "I pulled this window off it", the other is "it went away".
    detached,
    path: transportLabel(),
    mode: mode || (FORCE_ATTACH ? "tcp" : "socket"),
    retrying: !detached && !connected && retryTimer != null,
    attempts: retryAttempts,
    nextRetryAt,
  });
}

// DETACH — un-hook THIS WINDOW from the spine, and nothing else. Every session
// and every turn stays where it is: a window is a view, the spine is the agent.
//
//  * the socket is ENDED, not destroyed, for an ATTACHED spine: closing the
//    connection is all a client may do to somebody else's spine;
//  * for an EMBEDDED spine (a child we spawned) the socket is ended and the
//    child is NOT given EOF — closing its stdin is its DESIGNED SHUTDOWN (the
//    spine closes every session and exits on it), which is taking it down, not
//    detaching from it. The child keeps running; the next launch attaches to
//    it by its socket (a client-owned spine binds the Unix socket too).
//  * NO retry is scheduled. The ladder is for a spine that went away; this one
//    is still there and the user asked to be off it.
//  * `detach` is recorded so no `connect` re-attaches behind the user's back
//    (a renderer call arriving while detached must not respawn the ladder).
function detach() {
  detached = true;
  if (retryTimer) { clearTimeout(retryTimer); retryTimer = null; }
  if (sock) { try { sock.end(); } catch { /* already gone */ } }
  // THE SPINE KEEPS RUNNING, AND THIS IS THE HANDLE TO IT. A spawned spine is
  // a daemon (no stdio), so ending the socket does not touch it; the child is
  // remembered here so the TRAY can close it and a later `shutdown` still
  // knows whose it is.
  if (ownSpine && spine && spine.pid) detachedChild = { proc: spine, pid: spine.pid, own: true };
  spine = null;
  ownSpine = false;
  rejectAll("detached from the spine");
  // `down` would schedule a retry and report "unreachable"; this is a detach.
  connecting = false;
  connected = false;
  sock = null;
  buf = "";
  console.log("[grog-client] detached from the spine (it keeps running)");
  notifyRenderer();
  showTray();
  return { detached: true };
}

// REATTACH — run the ladder again NOW, instead of waiting out the backoff.
// The same `connect()` a dropped transport goes through, so a reattach and a
// reconnect cannot drift (attach → the well-known socket → spawn our own).
function reattach() {
  detached = false;
  hideTray();
  // OURS AGAIN: a spine this window spawned is still its child, so `shutdown`
  // may stop it (a spine this window only ATTACHED to is never ours).
  if (detachedChild && detachedChild.own) { spine = detachedChild.proc || null; ownSpine = true; }
  detachedChild = null;
  if (retryTimer) { clearTimeout(retryTimer); retryTimer = null; }
  retryDelay = RETRY_MIN_MS;
  retryAttempts = 0;
  nextRetryAt = 0;
  connect();
  notifyRenderer();
  return { detached: false };
}

// --- the tray (only while detached) ----------------------------------------
//
// WHEN DETACHED, THE SPINE IS STILL RUNNING and the window is off it — with no
// tab in this window there is nothing on screen to close it with. The tray is
// that surface: reattach the window, or close the spine. THE OWNERSHIP RULE
// HOLDS HERE TOO — a spine this window spawned is ours to close; a spine it
// only ATTACHED to (a systemd unit, another window) is not, and closing it
// would end sessions we never owned, so its item only quits this window.
function trayImage() {
  try {
    const img = nativeImage.createFromPath(WINDOW_ICON);
    return img.isEmpty() ? WINDOW_ICON : img.resize({ width: 16, height: 16 });
  } catch { return WINDOW_ICON; }
}

function showTray() {
  if (tray) return;
  try {
    tray = new Tray(trayImage());
    tray.setToolTip("grog — detached (the spine is still running)");
    const own = !!(detachedChild && detachedChild.own);
    tray.setContextMenu(Menu.buildFromTemplate([
      { label: "Reattach this window", click: () => { reopenWindow(); reattach(); } },
      { type: "separator" },
      own
        ? { label: "Close the spine", click: () => { closeFromTray(); } }
        : { label: "Quit grog (the spine keeps running)", click: () => { hideTray(); shutdown("tray"); } },
    ]));
    tray.on("click", () => { try { reopenWindow(); } catch { /* best effort */ } });
    console.log("[grog-client] tray icon shown (detached)");
  } catch (e) {
    console.warn("[grog-client] tray unavailable:", e && e.message);
    tray = null;
  }
}

function hideTray() {
  if (!tray) return;
  try { tray.destroy(); } catch { /* already gone */ }
  tray = null;
}

// Reopen the window (from the tray) — a fresh one if it was closed while detached.
function reopenWindow() {
  if (win && !win.isDestroyed()) { win.show(); win.focus(); return; }
  createWindow();
}

function closeFromTray() {
  hideTray();
  const c = detachedChild;
  detachedChild = null;
  if (c && c.own && c.pid) {
    killSpineTree(c.pid);
    console.log(`[grog-client] spine closed from the tray (pid ${c.pid})`);
  }
  LOG.close();
  app.quit();
}

function rejectAll(reason) {
  for (const { reject } of pending.values()) reject(new Error(reason));
  pending.clear();
}

// THE LADDER. Try what is already listening before creating anything: a spine
// that is standing (systemd unit, a previous launch, an explicit `grog-server`)
// is the normal case now, and spawning a second one would fight it for the
// project locks and the tool ports.
function connect() {
  // A USER DETACH IS NOT A LOST TRANSPORT: no ladder runs until the user
  // reattaches (or a fresh `reattach` clears the flag). Without this, a renderer
  // call arriving after the detach would re-connect and the "detach" would last
  // as long as the next call.
  if (detached) return;
  if (sock || connecting) return;
  // A backoff retry is already pending: don't let renderer calls respawn now.
  // (scheduleRetry clears retryTimer before calling connect(), so the retry
  // itself gets through.)
  if (retryTimer) return;

  if (FORCE_ATTACH) { mode = "tcp"; attachTcp({ host: ATTACH_HOST, port: ATTACH_PORT, token: process.env.GROG_SERVER_TOKEN }); return; }

  // 1. the published local endpoint. The socket must still EXIST — a rendezvous
  //    file can outlive the socket it points at, and attaching to a path that is
  //    not there loops (attachSocket unlinks it, we re-read the file, attach
  //    again). Checking existence here lets the ladder fall through to spawn.
  const ep = readRendezvous();
  if (ep && ep.socket && socketExists(ep.socket)) { mode = "socket"; attachSocket(ep.socket); return; }

  // 2. the well-known socket path (a spine that has not published yet, or whose
  //    file we cannot read)
  if (socketExists(SOCKET_PATH)) { mode = "socket"; attachSocket(SOCKET_PATH); return; }

  // 3. nothing listening: spawn, and remember that it is OURS
  if (NO_SPAWN) {
    down(`no spine listening at ${SOCKET_PATH} — start it (systemctl --user start grog-server), or unset GROG_SPINE_NO_SPAWN to let the app start one`);
    scheduleRetry();
    return;
  }
  mode = "spawned";
  spawnSpine();
}

function readRendezvous() {
  try {
    const raw = fs.readFileSync(RENDEZVOUS, "utf8");
    return JSON.parse(raw);
  } catch { return null; }
}

function socketExists(p) {
  try { return !!p && fs.statSync(p).isSocket(); } catch { return false; }
}

// Resolves once a transport is up, so a renderer call that arrives during
// start-up WAITS instead of failing silently (a prompt that goes nowhere and
// says nothing is the failure mode this prevents).
let readyResolve = null;
const ready = new Promise((r) => { readyResolve = r; });

// A tool approval BLOCKS the agent until the user answers, so raising the window
// is worth the intrusion. An LLM QUESTION deliberately does NOT: yanking focus
// mid-keystroke is hostile, and the renderer now surfaces a question as a BROWN
// TAB plus a non-modal prompt that paints whether or not the window is focused
// (core.cljs `question-panel`). So questions never reach `requestAttention`.
function needsAttention(msg) {
  if (msg.method === "event") {
    const t = msg.params && msg.params.type;
    return t === "approval";
  }
  return false;
}

function requestAttention() {
  if (!win || win.isDestroyed()) return;
  try {
    if (win.isMinimized()) win.restore();
    if (!win.isVisible()) win.show();
    if (!win.isFocused()) {
      win.focus();      // best effort
      win.moveTop();    // raise above other windows (no-op on some Linux WMs)
      // If focus() was refused, the taskbar flash is the only signal left.
      setTimeout(() => {
        try {
          if (win && !win.isDestroyed() && !win.isFocused()) win.flashFrame(true);
        } catch { /* best effort */ }
      }, 250);
    }
  } catch (e) {
    console.warn("[grog-client] could not raise window for attention:", e.message);
  }
}

function onLine(line) {
  if (!line.trim()) return;
  let msg; try { msg = JSON.parse(line); } catch (e) { return; }
  if (msg.id && pending.has(msg.id)) {
    const { resolve, reject } = pending.get(msg.id);
    pending.delete(msg.id);
    // THE HANDSHAKE FROM THIS SIDE. The spine stamps every response with its own
    // wire number; if it does not match ours, that answer was written in another
    // dialect and every field in it may mean something else. Fail the call with
    // a sentence instead of handing the renderer data it will misread. A spine
    // that predates versioning omits the field entirely — which is itself the
    // signal (undefined !== 1).
    //
    // A structured refusal (code -32002) is the same fact arriving the other way
    // round: the spine looked at OUR declaration and said no. Both paths land in
    // the same modal.
    if ((msg.error && msg.error.code === -32002) || msg.wire !== WIRE) {
      const we = msg.error && msg.error.code === -32002
        ? Object.assign(new Error(msg.error.message || "wire protocol mismatch"),
                        { name: "WireError", code: -32002,
                          spineWire: (msg.error.data || {})["spine-wire"] ?? msg.wire ?? null,
                          clientWire: WIRE })
        : new WireError(msg);
      noteWireMismatch(we);
      reject(we);
      return;
    }
    if (msg.error) reject(new Error(msg.error.message || "server error"));
    else resolve(msg.result);
  } else if (msg.method) {
    send(msg.method, msg.params);
    if (needsAttention(msg)) requestAttention();
  }
}

// The client-side wire refusal, as a throwable that carries the structured facts
// as well as the sentence (the renderer paints the sentence; the log gets both).
class WireError extends Error {
  constructor(msg) {
    const spineWire = msg && msg.wire;
    const staleSpine = spineWire === undefined || spineWire === null;
    super(`grog: wire protocol mismatch — ${staleSpine
      ? `this SPINE is stale (it declares no wire version; this UI needs ${WIRE}) — restart grog-server, or ${UPDATE_HINT}`
      : `this SPINE speaks wire ${spineWire}, this UI needs ${WIRE} — ${UPDATE_HINT}`}`);
    this.name = "WireError";
    this.code = -32002;
    this.spineWire = spineWire === undefined ? null : spineWire;
    this.clientWire = WIRE;
  }
}

// HOW BADLY TO SAY IT. A wire mismatch is not a transient outage, so the
// reconnect ladder and its "retrying…" banner are the WRONG advice — it will
// never come back on its own. So: stop retrying, and put a modal on screen that
// cannot be mistaken for a dialog. This is the "spank": the user is told which
// half is stale and given the one command that fixes it.
//
// Idempotent — every pending call fails through here, and a modal per failure
// would stack. The first is the one that matters; the rest are the same fact.
let wireRefused = null;   // {message, spineWire, clientWire} once detected
function noteWireMismatch(we) {
  if (wireRefused) return;          // already shouting; do not stack
  wireRefused = {
    message: we.message,
    spineWire: we.spineWire,
    clientWire: we.clientWire,
  };
  console.error(`[grog-client] ${we.message}`);
  // STOP THE LADDER. Retrying a protocol mismatch loops forever with a banner
  // that says "reconnecting", which is exactly the misleading state this whole
  // mechanism exists to end.
  if (retryTimer) { clearTimeout(retryTimer); retryTimer = null; }
  connected = false;
  try { if (sock) { sock.end(); sock = null; } } catch { /* best effort */ }
  if (win && !win.isDestroyed()) {
    win.webContents.send("grog:notify", { method: "wire-refused", params: wireRefused });
    // A stale UI is the user's blocker, not a background event: raise it.
    requestAttention();
  }
}



function pump(stream) {
  stream.on("data", (b) => {
    buf += b.toString("utf8");
    let i;
    while ((i = buf.indexOf("\n")) >= 0) {
      const line = buf.slice(0, i); buf = buf.slice(i + 1);
      if (LOG.wire) LOG.write(`<- ${line}`);   // GROG_LOG_WIRE=1
      onLine(line);
    }
  });
}

function transportLabel() {
  if (mode === "spawned") return `${SPINE_CMD} ${SPINE_ARGS.join(" ")}`;
  if (mode === "tcp") return `${ATTACH_HOST}:${ATTACH_PORT}`;
  return SOCKET_PATH;
}

function onReady(label) {
  connecting = false;
  connected = true;
  retryDelay = RETRY_MIN_MS;
  retryAttempts = 0;
  nextRetryAt = 0;
  const full = spawnedLabel ? `${spawnedLabel} · ${label}` : label;
  console.log(`[grog-client] transport up: ${full}`);
  if (readyResolve) { readyResolve(true); readyResolve = null; }
  notifyRenderer();
}

function down(why) {
  connecting = false;
  connected = false;
  sock = null;
  buf = "";
  spawnedLabel = null;
  // Log it: without this, a failing spawn (e.g. `java` not on PATH) is silent
  // in the terminal while the renderer span and the UI just say "server
  // unavailable".
  console.error(`[grog-client] transport down: ${why}`);
  rejectAll(why);
  notifyRenderer();
  send("server-down", { text: `[grog] ${why}` });
}

// SPAWNED: the spine is our CHILD, but a DAEMON — there is no stdio channel.
// Its stdin EOF is its DESIGNED SHUTDOWN, and that is what a detach used to do
// (closing the pipe took the spine down ~3s later — measured). So a spawned
// spine is started with GROG_SERVER_DAEMON=1: it binds its Unix socket and
// publishes its rendezvous, and we ATTACH to it over the socket exactly as we
// would to a standing spine. A detach then closes only the connection, and the
// tray is the handle to the child that keeps it running.
function spawnSpine() {
  connecting = true;
  ownSpine = true;   // we created it, so `shutdown` may end it — nothing else may
  mode = "spawned";
  console.log(`[grog-client] spawning spine (${GROG_HOME}): ${SPINE_CMD} ${SPINE_ARGS.join(" ")}`);
  const child = spawn(SPINE_CMD, SPINE_ARGS, {
    cwd: GROG_HOME,
    env: Object.assign({}, process.env, SPINE_ENV_EXTRA),
    windowsHide: true,
    // No stdio: a daemon ignores stdin. stdout/stderr are pipes so its logs
    // still reach ours.
    stdio: ["ignore", "pipe", "pipe"],
    // POSIX only: make the spine lead its own process group so killSpineTree can
    // signal the WHOLE tree. Not on Windows (detached there would pop a console
    // despite windowsHide); Windows gets an explicit `taskkill /T` instead.
    detached: process.platform !== "win32",
  });
  spine = child;
  const tee = (b) => { const line = `[grog-spine] ${b}`; process.stderr.write(line); LOG.write(line); };
  child.stdout.on("data", tee);
  child.stderr.on("data", tee);
  // A spawn error (ENOENT: `java`/`clojure` missing from PATH) fires here with
  // NO 'spawn' event and NO 'exit' event. Left unhandled, nothing is logged or
  // rescheduled, so every renderer call re-enters connect() and respawns
  // instantly — a 1000/sec storm that looks like a hang. Report the reason and
  // back off like any other lost transport.
  child.on("error", (e) => {
    connecting = false;
    console.error(`[grog-client] spine SPAWN FAILED (${SPINE_CMD}): ${e.message}`);
    if (spine === child) { spine = null; ownSpine = false; }
    down(`spine failed to start: ${e.message}`);
    scheduleRetry();
  });
  child.on("exit", (code, sig) => {
    if (spine === child) { spine = null; ownSpine = false; }
    if (detachedChild && detachedChild.pid === child.pid) detachedChild = null;
    if (!connected && !sock) return;   // start-up failure already reported
    down(`spine exited (code ${code}${sig ? ", " + sig : ""})`);
    scheduleRetry();                   // client-owned spine died: bring it back
  });
  // WAIT FOR ITS SOCKET, THEN ATTACH. The daemon binds the socket a moment
  // after the process exists; attaching before that is ECONNREFUSED and the
  // ladder would spawn a SECOND spine. So poll, with a deadline: a spine that
  // never listens is a failed spawn, not a reason to wait forever.
  const deadline = Date.now() + 60000;
  const poll = setInterval(() => {
    if (spine !== child) { clearInterval(poll); return; }     // it exited
    const ep = readRendezvous();
    const path = (ep && ep.socket && socketExists(ep.socket)) ? ep.socket
               : (socketExists(SOCKET_PATH) ? SOCKET_PATH : null);
    if (path) {
      clearInterval(poll);
      spawnedLabel = `child pid ${child.pid}`;
      attachSocket(path);
      return;
    }
    if (Date.now() > deadline) {
      clearInterval(poll);
      down(`spine did not start listening within 60s (pid ${child.pid})`);
      try { killSpineTree(child.pid); } catch { /* best effort */ }
      if (spine === child) { spine = null; ownSpine = false; }
      scheduleRetry();
    }
  }, 100);
}

// ATTACH over the Unix-domain socket: the local spine, and the transport with no
// token (mode 0600 on the socket is the credential).
function attachSocket(socketPath) {
  connecting = true;
  const s = net.connect(socketPath);
  sock = s;
  let settled = false;                 // an error is followed by a close: act once
  s.on("connect", () => onReady(`unix ${socketPath}`));
  pump(s);
  const lost = (err) => {
    if (settled) return;
    settled = true;
    if (connected || err) console.log(`[grog-client] disconnected: ${err ? err.message : "closed"}`);
    // A socket FILE with nothing listening (ECONNREFUSED) — or one already gone
    // (ENOENT) — is a leftover from a spine that was killed before it could unlink
    // its socket. `shutdown` SIGKILLs a slow spine after 2.5s, which is exactly
    // enough to strand one. Attaching to that file can never succeed, so the
    // reconnect ladder retries a dead path forever and the app reads as "won't
    // start" (nothing is spawned, the window just says the spine is unreachable).
    //
    // Reclaim the dead file and re-run the ladder: it now finds nothing listening
    // and SPAWNS our own spine. Removing a stale file is safe — the spine reclaims
    // a stale socket on bind anyway (grog.server/bind-unix!), and we never touch a
    // LIVE spine (that would have connected, so `connected` would be true).
    if (!connected && !ownSpine && err
        && (err.code === "ECONNREFUSED" || err.code === "ENOENT")) {
      try { fs.unlinkSync(socketPath); } catch { /* already gone */ }
      if (socketExists(socketPath)) {          // could not reclaim: retry, don't loop
        down(`grog spine not reachable at ${socketPath} (stale socket, not removable)`);
        scheduleRetry();
        return;
      }
      sock = null;
      connecting = false;
      if (retryTimer) { clearTimeout(retryTimer); retryTimer = null; }
      down(`stale socket at ${socketPath} (no spine listening) — reclaimed`);
      connect();
      return;
    }
    down(`grog spine not reachable at ${socketPath}`);
    scheduleRetry();
  };
  s.on("error", lost);
  s.on("close", () => lost(null));
}

// ATTACH over TCP: another machine, or a local spine whose socket we could not
// use. ALWAYS needs the token — a standing spine holds API keys and a shell, so
// an unauthenticated TCP path is not a thing any more (grog.endpoint).
let authToken = null;
function attachTcp({ host, port, token }) {
  connecting = true;
  authToken = token || (readRendezvous() || {}).token || null;
  const s = net.connect(port, host);
  sock = s;
  s.on("connect", () => {
    if (!authToken) {
      // Say WHY, once, instead of letting every call fail with "unauthorized".
      console.error(`[grog-client] TCP attach to ${host}:${port} has no token — set GROG_SERVER_TOKEN, or read ${RENDEZVOUS}`);
    }
    onReady(`${host}:${port}`);
  });
  pump(s);
  const lost = (err) => {
    if (connected || err) console.log(`[grog-client] disconnected: ${err ? err.message : "closed"}`);
    down(`grog-server unreachable at ${host}:${port}${authToken ? "" : " (no token)"}`);
    scheduleRetry();
  };
  s.on("error", lost);
  s.on("close", () => lost(null));
}

function scheduleRetry() {
  if (detached) return;   // the user asked to be off it: do not crawl back
  if (retryTimer || connected || connecting) return;
  retryAttempts += 1;
  const delay = retryDelay;
  nextRetryAt = Date.now() + delay;
  retryDelay = Math.min(retryDelay * 2, RETRY_MAX_MS);   // grow for next time
  console.log(`[grog-client] reconnect attempt #${retryAttempts} in ${delay}ms`);
  notifyRenderer();
  retryTimer = setTimeout(() => { retryTimer = null; connect(); }, delay);
}

const call = async (method, params) => {
  // A DETACHED WINDOW DOES NOT DIAL. It used to retry the ladder here, so a
  // renderer call after a detach silently re-attached the window; the error
  // says the user's own action is the reason, not an unreachable spine.
  if (detached) {
    throw new Error("detached from the spine — reattach in the spine control");
  }
  if (!connected || !sock) {
    connect();
    const ok = await Promise.race([
      ready,
      new Promise((r) => setTimeout(() => r(false), 30000)),
    ]);
    if (!ok || !connected || !sock) {
      throw new Error(`grog spine not reachable (${transportLabel()})`);
    }
  }
  const id = nextId++;
  return new Promise((resolve, reject) => {
    pending.set(id, { resolve, reject });
    // `wire` rides beside `token`: one self-describing frame, and impossible to
    // forget when a method is added — the same reason the token lives here
    // rather than inside `params`.
    const frame = { jsonrpc: "2.0", id, method, params: params || {}, wire: WIRE };
    // TCP is authenticated per frame (grog.endpoint): one self-describing line,
    // impossible to forget when a method is added.
    if (mode === "tcp" && authToken) frame.token = authToken;
    sock.write(JSON.stringify(frame) + "\n");
  });
};

// --- voice (client-side speech-to-text) -------------------------------------
// All voice processing stays on THIS machine: the renderer captures + encodes a
// 16 kHz mono WAV and hands the bytes here; we run the local engine
// (whisper.cpp) and return text. Nothing voice-related touches the grog-server
// socket — the server never sees a byte of audio.
const VOICE_ENABLED = process.env.GROG_VOICE_ENABLED !== "0";
const VOICE_MAX_SECONDS = Number(process.env.GROG_VOICE_MAX_SECONDS || 60);

// Any `ggml-*.bin` in `dir`, best-first. Reading the directory (instead of
// testing four hard-coded names) means the model the user ACTUALLY has is
// found — ggml-large-v3, ggml-small.bin, anything — instead of being ignored
// because it is not on our list.
const PREFERRED_MODELS = ["ggml-base.en.bin", "ggml-small.en.bin", "ggml-tiny.en.bin", "ggml-base.bin"];

function ggmlModelsIn(dir) {
  let names;
  try { names = fs.readdirSync(dir); } catch { return []; }
  return names
    .filter((n) => /^ggml-.*\.bin$/i.test(n))
    .sort((a, b) => {
      const ra = PREFERRED_MODELS.indexOf(a);
      const rb = PREFERRED_MODELS.indexOf(b);
      return (ra < 0 ? PREFERRED_MODELS.length : ra) - (rb < 0 ? PREFERRED_MODELS.length : rb);
    })
    .map((n) => path.join(dir, n));
}

function pathDirs() {
  return (process.env.PATH || "").split(path.delimiter).filter(Boolean);
}

// Where the whisper MODEL is looked for, in order:
//   $GROG_VOICE_MODEL          explicit override
//   every directory on PATH    <- the engine lives there, so a model dropped
//                                 beside `whisper-cli` needs no configuration;
//                                 this is the FIRST place we look after the
//                                 override
//   <data home>/grog/models/   where the docs say to put one — writable on
//                              every install, including an AppImage
//   <resourcesPath>/models     if a packager bundled one anyway
//   <repo>/models              a source tree
//   ~/whisper.cpp/models       a local whisper.cpp checkout
//
// The model is NOT bundled: no package manager ships one (Arch's `whisper-cpp`
// and scoop's are engine-only — scoop's manifest says so itself).
function voiceModelCandidates() {
  const cands = [];
  if (process.env.GROG_VOICE_MODEL) cands.push(process.env.GROG_VOICE_MODEL);

  // PATH first: that is where the engine is, so that is where a hand-placed
  // model most often is too.
  for (const d of pathDirs()) cands.push(...ggmlModelsIn(d));

  const dirs = [
    path.join(configSeed.dataHome(), "models"),
    path.join(process.resourcesPath || "", "models"),
    path.join(__dirname, "..", "..", "..", "..", "models"),
    path.join(os.homedir(), "whisper.cpp", "models"),
  ];
  for (const d of dirs) cands.push(...ggmlModelsIn(d));
  return cands;
}

function voiceModelPath() {
  const found = voiceModelCandidates().find((p) => {
    try { return fs.existsSync(p); } catch { return false; }
  });
  // Not found: name the DATA home. It is always writable — an AppImage's own
  // models/ dir is a read-only squashfs mount — and it is where the docs tell
  // the user to put one. Never a path under the config home.
  return found || path.join(configSeed.dataHome(), "models", "ggml-base.en.bin");
}

// Resolve an executable: an explicit path is checked directly, a bare name is
// looked up on PATH. Returns the path or null — used to say WHICH is missing.
//
// Windows does NOT append PATHEXT here (nor does CreateProcess): a bare
// `whisper-cli` never resolves to `whisper-cli.exe`, which is exactly why voice
// was dead on Windows. Try the executable extensions explicitly.
const EXE_EXTS = process.platform === "win32"
  ? [".exe", ".cmd", ".bat", ".com", ""]
  : [""];

function whichBin(bin) {
  if (!bin) return null;
  if (bin.includes("/") || bin.includes("\\")) {
    try { return fs.existsSync(bin) ? bin : null; } catch { return null; }
  }
  for (const d of (process.env.PATH || "").split(path.delimiter)) {
    if (!d) continue;
    for (const ext of EXE_EXTS) {
      try { if (fs.existsSync(path.join(d, bin + ext))) return path.join(d, bin + ext); }
      catch { /* ignore */ }
    }
  }
  return null;
}

function voiceCommand() {
  // GROG_VOICE_COMMAND: a JSON array (["whisper-cli","-m",…,"{wav}"]) or a plain
  // string; "{wav}" is replaced with the recorded file. Default: whisper-cli on
  // PATH, else the common local build, with a model located by voiceModelPath.
  const raw = process.env.GROG_VOICE_COMMAND;
  if (raw) {
    try {
      return (/^\s*\[/.test(raw) ? JSON.parse(raw) : raw.split(/\s+/))
        .map(String).filter(Boolean);
    } catch { return raw.split(/\s+/).map(String).filter(Boolean); }
  }
  const model = voiceModelPath();
  // The binary name differs by platform (`.exe`), and an MSVC build lands under
  // build/bin/Release — both were missed, so a Windows whisper.cpp install was
  // never found even when present.
  const name = process.platform === "win32" ? "whisper-cli.exe" : "whisper-cli";
  const built = [
    path.join(os.homedir(), "whisper.cpp", "build", "bin", name),
    path.join(os.homedir(), "whisper.cpp", "build", "bin", "Release", name),
    path.join(os.homedir(), "whisper.cpp", "build", "bin", "whisper-cli"),
  ].find((p) => { try { return fs.existsSync(p); } catch { return false; } });
  const bin = built || "whisper-cli";
  return [bin, "-m", model, "-f", "{wav}", "-nt"];
}

function voiceModelIn(argv) {
  const i = argv.indexOf("-m");
  return i >= 0 && i + 1 < argv.length ? argv[i + 1] : null;
}

function voiceStatus() {
  const argv = voiceCommand();
  const model = voiceModelIn(argv);
  let reason = null;
  if (!VOICE_ENABLED) reason = "voice disabled (GROG_VOICE_ENABLED=0)";
  else if (!argv.length) reason = "no transcription command configured";
  else if (!whichBin(argv[0]))
    reason = `engine not found: ${argv[0]} — install whisper.cpp, or set GROG_VOICE_COMMAND`;
  else if (model && !fs.existsSync(model))
    reason = `speech model not found: no ggml-*.bin in any directory on PATH — ` +
             `put one there (e.g. beside whisper-cli), or set GROG_VOICE_MODEL`;
  return {
    enabled: VOICE_ENABLED && argv.length > 0 && !reason,
    reason,
    maxSeconds: VOICE_MAX_SECONDS,
    engine: argv.length ? path.basename(argv[0]) : null,
    model: model || null,
  };
}

// whisper prints these when it hears no speech — treat as an empty transcript so
// nothing junk gets pasted into the prompt (mirrors grog.voice/clean-transcript).
function cleanTranscript(s) {
  const t = String(s || "").trim();
  if (!t) return "";
  if (/^[\s\[(]*(?:blank[ _]?audio|silence|music)[\s\])]*\.?$/i.test(t)) return "";
  return t;
}

function transcribe(bytes) {
  return new Promise((resolve, reject) => {
    const tpl = voiceCommand();
    if (!tpl.length) return reject(new Error("voice: no transcription command configured"));
    const tmp = path.join(os.tmpdir(), `grog-voice-${process.pid}-${Date.now()}.wav`);
    fs.writeFile(tmp, Buffer.from(bytes), (werr) => {
      if (werr) return reject(werr);
      const argv = tpl.map((a) => a.replace("{wav}", tmp));
      execFile(argv[0], argv.slice(1), { maxBuffer: 16 * 1024 * 1024 },
        (e, stdout, stderr) => {
          fs.unlink(tmp, () => {});
          if (e) return reject(new Error((stderr || e.message || "transcription failed").trim()));
          resolve({ text: cleanTranscript(stdout) });
        });
    });
  });
}

// Window / taskbar / Alt-Tab icon. Windows wants a multi-resolution `.ico`:
// handing it a plain PNG made the taskbar and Alt-Tab render a small,
// non-square bitmap INSTEAD of the crisp 256px icon baked into the exe. This
// `.ico` (256/128/64/48/32/16) ships inside the app under resources/public and
// is used on Windows; other platforms take the PNG.
const PUBLIC_DIR = path.join(__dirname, "..", "..", "resources", "public");
const WINDOW_ICON = (() => {
  const ico = path.join(PUBLIC_DIR, "icon.ico");
  if (process.platform === "win32" && fs.existsSync(ico)) return ico;
  return path.join(PUBLIC_DIR, "icon.png");
})();

function createWindow() {
  // Taller by default. 900px was cramped: the title bar and Windows display
  // scaling come off it, and the composer + status bar got squeezed. win32 asks
  // for more, and neither dimension may exceed the work area — otherwise the
  // window opens partly off-screen on a small display.
  const workArea = screen.getPrimaryDisplay().workAreaSize;
  const wantH = process.platform === "win32" ? 1200 : 1000;
  win = new BrowserWindow({
    width: Math.min(1280, workArea.width),
    height: Math.min(wantH, workArea.height),
    backgroundColor: "#020617",
    icon: WINDOW_ICON,
    webPreferences: { preload: path.join(__dirname, "preload.js"), contextIsolation: true },
  });
  // surface renderer console + load failures in the terminal — a blank window
  // is otherwise indistinguishable from a failed build or a thrown init
  let loadFailed = false;
  win.webContents.on("console-message", (_e, level, message, line, source) =>
    console.log(`[renderer:${level}] ${message} (${source}:${line})`));
  win.webContents.on("did-fail-load", (_e, code, desc, url) => {
    loadFailed = true;
    console.log(`[renderer] did-fail-load ${code} ${desc} ${url}`);
  });
  win.webContents.on("did-finish-load", () => {
    // did-finish-load also fires for an ERROR page, so don't claim success then
    // — printing "loaded ok" after a failure is exactly how a black window hid.
    console.log(loadFailed ? "[renderer] load FAILED (see did-fail-load above)"
                           : "[renderer] loaded ok");
    notifyRenderer();   // let the renderer paint the current attach state
  });
  // A BLACK/BLANK window has two very different causes and this is the only way
  // to tell them apart from the outside: the renderer process dying (logged
  // here) versus a live renderer that simply isn't painting (a GPU/compositor
  // problem — see GROG_DISABLE_GPU / --disable-gpu).
  win.webContents.on("render-process-gone", (_e, details) =>
    console.log(`[renderer] PROCESS GONE reason=${details && details.reason} exitCode=${details && details.exitCode}`));
  win.webContents.on("unresponsive", () => console.log("[renderer] unresponsive"));
  // Never let the renderer navigate away from the app. An <a href> (or a
  // markdown link) in a transcript would otherwise replace the whole window —
  // which looks exactly like a crash. Open http(s) in the OS browser instead,
  // and block everything else (file:, javascript:, unknown schemes).
  win.webContents.on("will-navigate", (e, url) => {
    if (win.isDestroyed()) return;
    if (url !== win.webContents.getURL()) {
      e.preventDefault();
      if (/^https?:\/\//i.test(url)) shell.openExternal(url).catch(() => {});
    }
  });
  win.webContents.setWindowOpenHandler(({ url }) => {
    if (/^https?:\/\//i.test(url)) shell.openExternal(url).catch(() => {});
    return { action: "deny" };
  });
  // So a blank window is inspectable on a machine with no terminal attached
  // (e.g. launched from the Start Menu): GROG_OPEN_DEVTOOLS=1 opens a detached
  // DevTools window whose Console tab shows whatever threw.
  if (process.env.GROG_OPEN_DEVTOOLS === "1") {
    win.webContents.openDevTools({ mode: "detach" });
  }
  // INSTALL THE FONT FALLBACK BEFORE THE FIRST PAINT. `insertCSS` outlives every
  // navigation (unlike `executeJavaScript`, whose styles can be lost when the page
  // reloads), and it applies to a `file://` page, which is what `loadFile` serves.
  // A failure here is a console warning and nothing more: an unreadable font must
  // never take the window down.
  try {
    const css = fontFallback.installFontFallback();
    if (css) {
      win.webContents.insertCSS(css, { cssOrigin: "user" })
        .then(() => console.log(
          "[grog-client] font fallback installed (" +
          (fontFallback.overrideFaces().length ? "with GROG_FONT_* override" : "bundled M PLUS 1p") +
          ")"))
        .catch((e) => console.warn("[grog-client] font fallback CSS not applied:", e && e.message));
    }
  } catch (e) {
    console.warn("[grog-client] font fallback not installed:", e && e.message);
  }
  // Packaged installs ALWAYS load the bundled page. Nothing in a shipped app may
  // depend on an env var being set: launching grog.exe directly (or from a Start
  // Menu shortcut) has no NODE_ENV at all, and the old test below pointed such a
  // window at the shadow-cljs dev server -> ERR_CONNECTION_REFUSED -> a black
  // window painted with only the BrowserWindow background colour.
  // Dev URL is for an UNPACKAGED tree only, and only when explicitly asked for.
  const devUrl = process.env.GROG_WEB_DEV_URL ||
    ((!PACKAGED && process.env.NODE_ENV !== "production") ? "http://localhost:9633" : null);
  if (devUrl) win.loadURL(devUrl);
  else win.loadFile(path.join(__dirname, "..", "..", "resources", "public", "index.html"));
  // guard against "Object has been destroyed" when the window is closing
  win.on("focus", () => {
    if (win.isDestroyed()) return;
    try { win.flashFrame(false); } catch { /* not flashing / unsupported */ }
    win.webContents.send("grog:focus", true);
  });
  win.on("blur",  () => { if (!win.isDestroyed()) win.webContents.send("grog:focus", false); });
}

// --- application-menu integration (AppImage) ---------------------------------
//
// An AppImage is a single file: nothing installs it, so nothing puts it in the
// menu. Rather than depend on AppImageLauncher/appimaged or a hand-written
// .desktop, the app writes its own entry — it knows the one thing a helper is
// needed for, its own absolute path ($APPIMAGE).
//
//   install -> no entry yet: ask once, then write entry + icon
//   update  -> an entry exists (we moved, or an OLDER grog installed it):
//              re-point it silently. The user already said yes once.
function maybeOfferDesktopIntegration() {
  let plan;
  try {
    plan = desktopInstall.plan({ resourcesPath: process.resourcesPath });
  } catch (e) {
    console.warn("[grog-client] desktop integration check failed:", e && e.message);
    return;
  }
  if (plan.state === "n/a" || plan.state === "ok" || plan.state === "foreign") return;

  const parent = win && !win.isDestroyed() ? win : undefined;

  if (plan.state === "update") {
    try {
      desktopInstall.install(plan);
      const refreshed = desktopInstall.refresh();
      console.log(`[grog-client] menu entry re-pointed: ${plan.previousProgram || "?"} -> ${plan.appImage}`
        + (refreshed.length ? ` (refreshed: ${refreshed.join(", ")})` : ""));
    } catch (e) {
      console.warn("[grog-client] could not re-point the menu entry:", e && e.message);
    }
    return;
  }

  // state === "install"
  if (plan.declined || process.env.GROG_DESKTOP_INSTALL === "0") return;
  const forced = process.env.GROG_DESKTOP_INSTALL === "1";
  if (!forced) {
    const answer = dialog.showMessageBoxSync(parent, {
      type: "question",
      buttons: ["Add to menu", "Not now"],
      defaultId: 0,
      cancelId: 1,
      title: "grog — application menu",
      message: "Add grog to your application menu?",
      detail: `grog is running from an AppImage:\n\n    ${plan.appImage}\n\n`
        + `This writes an entry and an icon:\n    ${plan.desktopFile}\n    ${plan.iconDest}\n\n`
        + "so grog shows up in your launcher. The entry follows the file if you move it later,\n"
        + "and it also takes over an entry written by an older copy of grog.",
    });
    if (answer !== 0) {
      try {
        desktopInstall.decline(plan);
      } catch (_e) { /* best effort */ }
      return;
    }
  }
  try {
    const written = desktopInstall.install(plan);
    const refreshed = desktopInstall.refresh();
    console.log(`[grog-client] menu entry installed: ${written.join(", ")}`
      + (refreshed.length ? ` (refreshed: ${refreshed.join(", ")})` : ""));
  } catch (e) {
    console.error("[grog-client] could not install the menu entry:", e && e.message);
  }
}

// --- first-run config --------------------------------------------------------
//
// grog needs `<config home>/grog.edn`, and the annotated examples that make it
// easy ship INSIDE the app bundle (electron-builder extraResources ->
// resources/config.examples) — for an AppImage, a read-only squashfs mount no
// user can browse. From a source tree they live in resources/config.examples.
//
// So the client SEEDS the config home on first run: it writes grog.edn (renamed
// from the example) plus the optional files as `*.example`, and names the exact
// path in the log. Nothing is asked and nothing is overwritten, so a fresh
// install — OR a factory reset — is left with a real file to edit instead of an
// empty directory. grog still runs on built-in defaults until you edit it, so
// expect model/provider errors until :llm :url, :llm :model and an API key are
// set; restart grog afterwards.
function offerConfigCreation() {
  let plan;
  try {
    plan = configSeed.planOffer({ resourcesPath: CONFIG_EXAMPLES_ROOT });
  } catch (e) {
    console.warn("[grog-client] could not inspect the config home:", e && e.message);
    return;
  }
  if (!plan.needsMain) return;   // already configured: say nothing, change nothing

  try {
    const written = configSeed.createConfig(plan);
    console.log("[grog-client] no grog.edn yet - seeded the config home from the example:");
    for (const f of written) console.log(`  ${f}`);
    console.log("[grog-client] fresh grog: requested getting-started onboarding (marker written)");
    console.log(`[grog-client] edit ${plan.grogEdn} - at least :llm :url, :llm :model and an`
      + ` API key - then restart grog; until then it cannot reach a model.`);
    if (plan.optional.length) {
      console.log(`[grog-client] optional examples (odoo, imap, gitlab, imaging, secrets) are in`
        + ` ${plan.home} as *.example - copy the ones you need.`);
    }
  } catch (e) {
    console.error("[grog-client] could not seed the config:", e && e.message);
  }
}

ipcMain.handle("grog:call", (_e, method, params) => call(method, params));
ipcMain.handle("grog:focused", () => !!(win && win.isFocused()));
ipcMain.handle("grog:socket-path", () => SOCKET_PATH);
// THE SPINE CONTROL's two actions: un-hook THIS WINDOW, and hook it back.
// They are the window's attachment, never the spine's lifecycle — nothing here
// stops, starts or kills a spine (that is `grog-server --stop`, systemd, and the
// one teardown `shutdown()` runs on exit).
ipcMain.handle("grog:spine-detach", () => detach());
ipcMain.handle("grog:spine-reattach", () => reattach());

// THE WINDOW TITLE is the ACTIVE CONVERSATION, so the OS taskbar, the window
// switcher and the alt-tab list say which of several grog windows you are
// looking at. `index.html`'s static <title> is only the FIRST PAINT — it names
// the app before any JS runs, which is exactly the moment nothing is open yet.
//
// The renderer OWNS the text: it is the only party that knows which tab is
// active, and a name is not session state (it is derived from the `[url model]`
// the tab runs). This is a transport, not a decision — so it takes whatever it
// is given and decides nothing. A window being torn down is not a window to
// retitle: `win` is null by then on the quit path, and `setTitle` on a destroyed
// window throws.
ipcMain.handle("grog:set-title", (_e, text) => {
  if (win && !win.isDestroyed()) win.setTitle(String(text || "grog"));
  return true;
});

// EXIT — "close the last tab" arrives here as "close the window". This is the
// SAME path as the titlebar ✕: `win.close()` fires `window-all-closed`, which
// calls `shutdown()`, which detaches from the spine and kills only a spine this
// client spawned. Doing the teardown here instead would be a second exit path,
// and the second one is where the ownership rule gets forgotten.
ipcMain.handle("grog:quit", () => {
  if (win && !win.isDestroyed()) win.close();
  return true;
});

// The in-client log pane (a toolbar toggle, off by default). The log FILE is
// always written — this only decides whether new lines are pushed to the
// renderer, so an unopened pane costs nothing.
let logStreaming = false;
LOG.onLine((line) => {
  if (logStreaming && win && !win.isDestroyed()) win.webContents.send("grog:log-line", line);
});
ipcMain.handle("grog:log-subscribe", (_e, on) => {
  logStreaming = !!on;
  return { path: LOG.path, lines: LOG.tail() };
});
// Open a documentation file that ships INSIDE the app bundle (the onboarding
// page and, later, the desktop entry point at these). `rel` is docs-relative and
// is CONFINED to DOCS_DIR, so the renderer cannot ask us to open arbitrary paths.
// An empty/absent `rel` opens the docs folder itself.
ipcMain.handle("grog:open-doc", (_e, rel) => {
  const base = path.resolve(DOCS_DIR);
  const target = rel ? path.resolve(base, String(rel)) : base;
  if (target !== base && !target.startsWith(base + path.sep)) {
    throw new Error("refusing to open outside the docs directory");
  }
  return shell.openPath(target);
});
// Native file picker for the composer's attach button. Returns absolute paths;
// the renderer turns each into an ECA FileContext ({type:"file", path}). Multiple
// selection allowed. Cancelled → [].
ipcMain.handle("grog:pick-files", async () => {
  const parent = win && !win.isDestroyed() ? win : undefined;
  const res = await dialog.showOpenDialog(parent, {
    title: "Attach files",
    properties: ["openFile", "multiSelections", "dontAddToRecent"],
  });
  return res.canceled ? [] : res.filePaths;
});
ipcMain.handle("grog:voice-status", () => voiceStatus());
ipcMain.handle("grog:voice-transcribe", (_e, bytes) => transcribe(bytes));

// Assistant images arrive as base64 in the transcript event, with no path. To
// let a user see one FULL SIZE (the in-app <img> is capped) or keep it, we write
// the bytes to disk: open → a temp file handed to the OS default handler
// (browser/image viewer → real pan+zoom); save → the Downloads folder, revealed.
const IMAGE_EXT = { "image/png": "png", "image/jpeg": "jpg", "image/webp": "webp", "image/gif": "gif" };
function writeImageTo(dir, mediaType, base64) {
  const ext = IMAGE_EXT[mediaType] || "png";
  const file = path.join(dir, `grog-image-${Date.now()}.${ext}`);
  fs.writeFileSync(file, Buffer.from(String(base64), "base64"));
  return file;
}
ipcMain.handle("grog:open-image", async (_e, mediaType, base64) => {
  const file = writeImageTo(app.getPath("temp"), mediaType, base64);
  const err = await shell.openPath(file);
  if (err) throw new Error(err);
  return file;
});
ipcMain.handle("grog:save-image", (_e, mediaType, base64) => {
  const file = writeImageTo(app.getPath("downloads"), mediaType, base64);
  shell.showItemInFolder(file);
  return file;
});
// Open an absolute path the renderer already knows about — an assistant image
// that the SPINE wrote into the project's images/ dir (grog:call "save-image").
// Deliberately simple (the renderer is our own code), but it refuses to open
// something that is not there, so a stale path reports an error instead of
// silently doing nothing.
ipcMain.handle("grog:open-path", async (_e, p) => {
  const target = String(p || "");
  if (!target || !fs.existsSync(target)) throw new Error(`no such file: ${target}`);
  const err = await shell.openPath(target);
  if (err) throw new Error(err);
  return target;
});
// Dump the whole session to a standalone .html and open it in the browser — the
// "hand it to somebody" artifact. The renderer BUILDS the HTML (pure,
// grog-web.export); main owns the filesystem and the browser. No dialog:
// ~/grog-sessions/<project>-<yyyyMMdd-HHmm>.html.
function htmlStamp() {
  const d = new Date();
  const p = (n) => String(n).padStart(2, "0");
  return `${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}`;
}
ipcMain.handle("grog:export-html", async (_e, payload) => {
  const { project, html } = payload || {};
  const dir = path.join(os.homedir(), "grog-sessions");
  const safe = String(project || "session").replace(/[^A-Za-z0-9._-]+/g, "-").replace(/^-+|-+$/g, "") || "session";
  const file = path.join(dir, `${safe}-${htmlStamp()}.html`);
  fs.mkdirSync(dir, { recursive: true });
  fs.writeFileSync(file, String(html || ""), "utf8");
  const err = await shell.openPath(file);   // .html -> the default browser
  if (err) throw new Error(err);
  return file;
});

// Chromium's PRIVATE profile — HTTP cache, GPU cache, Code Cache, Local
// Storage (the font-size pref), cookies, network state — must NOT go to
// Electron's default `%APPDATA%\grog` (ROAMING). It is machine-specific and
// cache-heavy, so on a domain machine a roaming profile would sync megabytes of
// it at every logon. grog's own config deliberately lives elsewhere
// (`%USERPROFILE%\.config\grog`); this is not that. Local AppData is the right
// home. Must run before the app is ready (the path is read when the first
// session is created).
if (process.platform === "win32") {
  try {
    const localData = path.join(app.getPath("localAppData"), "grog");
    app.setPath("userData", localData);
    console.log(`[grog-client] profile dir: ${localData}`);
  } catch (e) {
    console.warn("[grog-client] could not relocate userData (staying in Roaming):", e.message);
  }
  // Give the process the same AppUserModelID the installer's shortcut uses
  // (package.json `appId`). Without it the taskbar groups/identifies the window
  // by electron.exe, which muddies the pinned icon and jump list.
  try {
    app.setAppUserModelId("dev.grog.client");
  } catch (e) {
    console.warn("[grog-client] could not set AppUserModelId:", e.message);
  }
}

// A VM (or any box without working GPU acceleration) can hard-fail Electron's
// compositor before a window ever appears; GROG_DISABLE_GPU=1 forces the safe
// software path. Must be called before the app is ready.
if (process.env.GROG_DISABLE_GPU === "1") {
  try {
    app.disableHardwareAcceleration();
    console.log("[grog-client] GPU acceleration disabled (GROG_DISABLE_GPU=1)");
  } catch (e) {
    console.warn("[grog-client] disableHardwareAcceleration failed:", e.message);
  }
} else {
  console.log("[grog-client] GPU acceleration enabled (if the window is black,"
    + " relaunch with GROG_DISABLE_GPU=1 or --disable-gpu)");
}

app.whenReady().then(() => {
  // No default menu: its accelerators (Ctrl+W close-window, Ctrl+± page zoom,
  // Ctrl+0) would shadow the client's own shortcuts (close-tab, font-zoom).
  Menu.setApplicationMenu(null);
  // Allow microphone capture for the renderer. Chromium asks; Electron grants
  // by default, but be explicit so getUserMedia can't silently fail.
  session.defaultSession.setPermissionRequestHandler((_wc, permission, cb) =>
    cb(permission === "media"));
  // Seed the config home FIRST: it writes grog.edn and — on a fresh home — the
  // onboarding marker the spine reads at `startup`. It must land before the
  // spine is spawned and the renderer asks which project to open.
  offerConfigCreation();
  connect();
  createWindow();
  // The desktop-integration prompt is parented to the window.
  maybeOfferDesktopIntegration();
});
// Kill the spine AND everything it spawned. Necessary because the MCP servers
// are GRANDCHILDREN: spine (java) -> eca -> bash -> java. Killing only the spine
// pid leaves those running, and being orphaned they also keep whatever handles
// they inherited — including our log file, which then makes the NEXT launch's
// stdout redirect fail (cmd will not run a command whose redirect failed, so
// the app "closes right after launch"). Measured: 32 leftover JVMs, ~5.4 GB.
function killSpineTree(pid) {
  if (!pid) return;
  try {
    if (process.platform === "win32") {
      spawnSync("taskkill", ["/pid", String(pid), "/T", "/F"], { windowsHide: true });
    } else {
      // The spine was spawned detached, so -pid addresses its whole group.
      try { process.kill(-pid, "SIGTERM"); }
      catch { try { process.kill(pid, "SIGTERM"); } catch {} }
      setTimeout(() => { try { process.kill(-pid, "SIGKILL"); } catch {} }, 2000);
    }
  } catch { /* already gone */ }
}

// One teardown, used by every exit path. Closing stdin is the DESIGNED
// shutdown (the spine sees EOF, closes sessions, releases locks, exits); the
// tree kill is the fallback for a slow teardown and for the grandchild MCP JVMs
// that neither Windows nor POSIX cascades to.
// THE OWNERSHIP RULE. A spine we spawned is a child we must not leak (its MCP
// grandchildren would keep running). A spine we ATTACHED to is somebody else's —
// a systemd unit, another window, another machine — and killing it would end
// sessions we never owned. So: detach always, kill only what we created.
function shutdown(reason) {
  if (sock) sock.end();
  hideTray();
  // A spine we spawned and then detached from is STILL OURS TO STOP on exit
  // (the ownership rule: never a spine we only attached to).
  const pid = (ownSpine && spine && spine.pid)
    || (detachedChild && detachedChild.own && detachedChild.pid);
  console.log(`[grog-client] shutdown (${reason})${pid ? "" : " — attached, not ours to stop"} (mode ${mode})`);
  if (!pid) { LOG.close(); app.quit(); return; }
  // THE SPINE IS A DAEMON NOW: closing our socket does not stop it, so signal it
  // straight away (SIGTERM → its shutdown hook un-publishes and closes sessions;
  // killSpineTree escalates to SIGKILL only if it outlives 2s).
  killSpineTree(pid);
  setTimeout(() => {
    LOG.close();          // flush the log before the process goes away
    app.quit();
  }, 2500);
}

app.on("window-all-closed", () => {
  // DETACHED, WITH THE TRAY UP: the window went away, but this process is now
  // the TRAY — that is the whole point of detaching and leaving the spine
  // running. Closing the window must not quit the tray (the spine would be
  // left with no way back to it from here).
  if (detached && tray) { console.log("[grog-client] window closed while detached; staying in the tray"); return; }
  shutdown("window-all-closed");
});

// A signalled client (Ctrl-C in the launcher console, a test harness, a task
// manager kill) must ALSO reap — the spine leads its own process group, so a
// bare SIGTERM to Electron would leave it (and its MCP JVMs, and any inherited
// handles) orphaned. Without this, scripts/electron-smoke.js left orphans.
process.on("SIGTERM", () => shutdown("SIGTERM"));
process.on("SIGINT", () => shutdown("SIGINT"));
