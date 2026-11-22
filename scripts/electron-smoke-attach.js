#!/usr/bin/env node
// electron-smoke-attach.js -- the STANDALONE-SPINE regression test.
//
// The GUI used to own the spine: closing the window ended it, and every session
// in it. That is now the WRONG behaviour, so it needs a test that would fail if
// it came back. This one:
//
//   1. starts a spine ON ITS OWN (a daemon, exactly as the systemd unit does);
//   2. starts the real Electron client with nothing pointing it at that spine —
//      it must DISCOVER it from the rendezvous file and ATTACH, never spawn a
//      twin (a second spine would fight for the project locks and tool ports);
//   3. creates a session over the wire, THEN kills the client;
//   4. re-attaches with a plain RPC client and proves the session is still there
//      and still resumable — i.e. the spine outlived the window;
//   5. stops the daemon and checks it un-published itself.
//
// Needs a display for step 2. On a headless box: xvfb-run -a node scripts/electron-smoke-attach.js
//
// Usage: node scripts/electron-smoke-attach.js [--keep]
const { spawn, spawnSync } = require("child_process");

// MUST equal grog.wire/protocol-version; scripts/wire-version-test.clj checks it.
const WIRE = 1;
const net = require("net");
const fs = require("fs");
const os = require("os");
const path = require("path");
const http = require("http");

const WIN = process.platform === "win32";
const root = path.resolve(__dirname, "..");
const web = path.join(root, "clients", "web");
const electronBin = path.join(web, "node_modules", "electron", "dist", WIN ? "electron.exe" : "electron");
const KEEP = process.argv.includes("--keep");

const site = fs.mkdtempSync(path.join(os.tmpdir(), "grog-attach-"));
const cfg = path.join(site, "config");
const run = path.join(site, "run");
fs.mkdirSync(cfg, { recursive: true });
fs.mkdirSync(run, { recursive: true });
const rdvFile = path.join(cfg, "endpoints", "default.json");

const say = (s) => console.log(s);
function fail(msg) {
  console.error("ATTACH SMOKE FAIL: " + msg);
  try { say("--- spine log (tail) ---"); say(fs.readFileSync(path.join(site, "spine.log"), "utf8").split("\n").slice(-25).join("\n")); } catch {}
  cleanup();
  process.exit(1);
}

let spine = null, electron = null;
function cleanup() {
  try { if (electron && electron.pid) { try { process.kill(-electron.pid, "SIGTERM"); } catch { try { electron.kill(); } catch {} } } } catch {}
  try { if (spine) spine.kill("SIGTERM"); } catch {}
}

function freePort() { return 0; } // the spine picks its own via ServerSocket(0) below

// --- a minimal NDJSON client, so this test needs no Electron to talk ---------
function rpcClient(transport) {
  const sock = transport.socket
    ? net.connect(transport.socket)
    : net.connect(transport.port, transport.host);
  let buf = "", id = 0;
  const pending = new Map();
  sock.on("data", (b) => {
    buf += b.toString("utf8");
    let i;
    while ((i = buf.indexOf("\n")) >= 0) {
      const line = buf.slice(0, i); buf = buf.slice(i + 1);
      let m; try { m = JSON.parse(line); } catch { continue; }
      if (m.id && pending.has(m.id)) { const r = pending.get(m.id); pending.delete(m.id); r(m); }
    }
  });
  sock.on("error", () => {});
  return {
    call: (method, params) => new Promise((res) => {
      const myId = ++id;
      pending.set(myId, res);
      const frame = { jsonrpc: "2.0", id: myId, method, params: params || {}, wire: WIRE };
      if (transport.token) frame.token = transport.token;
      sock.write(JSON.stringify(frame) + "\n");
    }),
    close: () => { try { sock.destroy(); } catch {} },
  };
}

// --- 1. the spine, on its own ------------------------------------------------
say("== 1. start a STANDALONE spine ==");
const env = Object.assign({}, process.env, {
  GROG_CONFIG_HOME: cfg,
  XDG_RUNTIME_DIR: run,
  GROG_SERVER_DAEMON: "1",
  GROG_MCP_ENABLED: "0",
  GROG_MCP_HTTP: "0",
  GROG_SERVER_PORT: "0",            // ephemeral: never fight a real spine
  GROG_DOCS_DIR: root,
});
// strip inherited GROG_SERVER_* so this is hermetic (see spine-standalone-test)
for (const k of Object.keys(env)) if (k.startsWith("GROG_SERVER_") && k !== "GROG_SERVER_PORT") delete env[k];
env.GROG_SERVER_PORT = "0";
// A temp GROG_CONFIG_HOME does not hide the user's real `~/.config/grog/grog.edn`
// — grog.config loads it as the legacy fallback by design — so an explicit bind
// is what makes this hermetic (the first run inherited `:server :bind 0.0.0.0`).
env.GROG_SERVER_BIND = "127.0.0.1";
env.GROG_SERVER_DAEMON = "1";
env.GROG_CONFIG_HOME = cfg;
env.XDG_RUNTIME_DIR = run;

// THE SOURCE TREE, not the packaged jar: this test exists to check the code in
// front of you, and a stale `target/grog-spine.jar` would silently test last
// week's spine (it did — the first run reported "listening on tcp 0.0.0.0 0"
// from a jar that predates the whole change). Set GROG_SPINE_JAR=1 to test the
// packaged artifact on purpose.
const spineJar = path.join(root, "target", "grog-spine.jar");
const useJar = fs.existsSync(spineJar) && process.env.GROG_SPINE_JAR === "1";
const spineCmd = useJar ? "java" : "clojure";
const spineArgs = useJar
  ? ["--add-opens=java.base/java.lang=ALL-UNNAMED", "--enable-native-access=ALL-UNNAMED",
     "-cp", spineJar, "clojure.main", "-m", "grog.server"]
  : ["-M", "-m", "grog.server"];
spine = spawn(spineCmd, spineArgs, {
  cwd: root, env, windowsHide: true,
  stdio: ["ignore", fs.openSync(path.join(site, "spine.log"), "a"), fs.openSync(path.join(site, "spine.log"), "a")],
});
spine.on("exit", (c) => { if (!KEEP) { /* reported by the checks */ } });

// wait for the rendezvous file (only written once a listener is bound)
const deadline = Date.now() + 120000;
function waitRdv(cb) {
  if (fs.existsSync(rdvFile)) return cb();
  if (Date.now() > deadline) return fail("the spine never published a rendezvous file");
  setTimeout(() => waitRdv(cb), 500);
}

waitRdv(() => {
  const rdv = JSON.parse(fs.readFileSync(rdvFile, "utf8"));
  say(`   spine up: unix ${rdv.socket}  tcp ${rdv.host}:${rdv.port}`);
  if (!rdv.socket) fail("no unix socket published — the GUI would have nothing to attach to");

  // create a session BEFORE the GUI exists, as a service would
  const seed = rpcClient({ socket: rdv.socket });
  seed.call("open", { project: "attach-smoke" }).then((r) => {
    const id = r.result && r.result.id;
    if (!id) return fail("could not create a session on the standalone spine");
    say(`   seeded session ${id}`);

    // --- 2. the GUI attaches, and does NOT spawn a twin ---------------------
    say("== 2. the GUI attaches to the standing spine ==");
    electron = spawn(electronBin, ["."], {
      cwd: web,
      env: Object.assign({}, env, {
        NODE_ENV: "production",
        GROG_DISABLE_GPU: "1",
        // NOTHING tells it where the spine is: discovery is the feature under test.
        GROG_SPINE_NO_SPAWN: "1",
        GROG_MCP_BASE_PORT: "9941",
      }),
      windowsHide: true,
      detached: !WIN,
    });
    let out = "";
    const onChunk = (b) => { out += b.toString("utf8"); };
    electron.stdout.on("data", onChunk);
    electron.stderr.on("data", onChunk);

    const eDeadline = Date.now() + 90000;
    const poll = setInterval(() => {
      if (/transport up: unix /.test(out)) {
        clearInterval(poll);
        say("   GUI attached over the unix socket");
        if (/spawning spine/.test(out)) fail("the GUI SPAWNED a twin instead of attaching");
        afterAttach();
      } else if (/transport up: child pid/.test(out)) {
        clearInterval(poll);
        fail("the GUI spawned its own spine — it must attach to the standing one");
      } else if (Date.now() > eDeadline) {
        clearInterval(poll);
        say("--- client output (tail) ---");
        say(out.split("\n").slice(-25).join("\n"));
        fail("the GUI never attached to the standing spine");
      }
    }, 250);
  });
});

function afterAttach() {
  // --- 3. kill the client; the spine must survive ---------------------------
  say("== 3. close the window (kill the client) — the spine must live on ==");
  try { process.kill(-electron.pid, "SIGTERM"); } catch { try { electron.kill(); } catch {} }
  setTimeout(() => {
    if (!fs.existsSync(rdvFile)) return fail("the spine un-published when the CLIENT closed — it is still the client's child");
    const rdv = JSON.parse(fs.readFileSync(rdvFile, "utf8"));
    const c = rpcClient({ socket: rdv.socket });
    c.call("sessions", {}).then((r) => {
      const rows = (r.result || []);
      const mine = rows.filter((x) => x.project === "attach-smoke");
      if (!mine.length) return fail("the session vanished when the client closed — the spine did not stand alone");
      say(`   session still there after the window closed: ${mine[0].id} (${mine[0].state})`);

      // --- 5. a clean stop un-publishes ------------------------------------
      say("== 4. stop the spine; it un-publishes ==");
      c.close();
      spine.kill("SIGTERM");
      spine.on("exit", () => {
        setTimeout(() => {
          if (fs.existsSync(rdvFile)) return fail("a stopped spine left a stale rendezvous file");
          say("SMOKE OK: the spine stands alone, the GUI attaches, and a closed window kills nothing");
          cleanup();
          process.exit(0);
        }, 1200);
      });
    });
  }, 3000);
}

setTimeout(() => fail("hard timeout"), 240000);