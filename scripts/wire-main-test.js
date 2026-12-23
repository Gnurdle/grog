// Exercise the Electron-main wire logic WITHOUT Electron: pull the pure pieces
// out of main.js textually and assert on them. If someone edits the constants or
// the mismatch sentence, this breaks.
const fs = require("fs");
const src = fs.readFileSync(require("path").join(__dirname, "..", "clients/web/src/main/main.js"), "utf8");

let fails = 0;
const check = (label, expected, actual) => {
  const ok = JSON.stringify(expected) === JSON.stringify(actual);
  console.log(`  ${ok ? "PASS " : "FAIL "} ${label}` + (ok ? `  — ${JSON.stringify(actual)}` : `   expected ${JSON.stringify(expected)}, got ${JSON.stringify(actual)}`));
  if (!ok) fails++;
};

console.log("=== the client's declaration ===");
const wireMatch = /^const WIRE = (\d+);/m.exec(src);
check("main.js declares a numeric WIRE", true, !!wireMatch);
const WIRE = Number(wireMatch[1]);

console.log("\n=== every frame carries it ===");
check("the request frame includes wire: WIRE", true, /wire: WIRE \}/.test(src));
// ONE egress point, not two. Electron main writes EVERY frame through `call`,
// so there is exactly one place a version could be forgotten. (The Clojure
// adapter has a second, fire-and-forget site for answer-question; it stamps
// there too — asserted in scripts/wire-version-test.clj's source checks.)
check("there is exactly ONE frame-construction site to get wrong",
      1, (src.match(/const frame = \{ jsonrpc/g) || []).length);
check("and it stamps the version", true, /const frame = \{ jsonrpc: "2\.0", id, method, params: params \|\| \{\}, wire: WIRE \}/.test(src));

console.log("\n=== the refusal is a hard stop, not a reconnect ===");
check("a -32002 or a mismatched stamp is detected", true,
      /msg\.error\.code === -32002\) \|\| msg\.wire !== WIRE/.test(src));
check("detecting it calls noteWireMismatch", true, /noteWireMismatch\(we\)/.test(src));
check("noteWireMismatch CANCELS the retry ladder", true,
      /if \(retryTimer\) \{ clearTimeout\(retryTimer\); retryTimer = null; \}/.test(src));
check("and pushes a wire-refused notification", true, /"wire-refused"/.test(src));

console.log("\n=== the sentence names the right half ===");
// TWO SOURCES, one shape. A stale UI is usually refused BY the spine (code
// -32002), whose message already names the stale half and the command — so the
// client forwards it verbatim rather than re-deriving it (and getting it wrong).
// The client's OWN sentence exists for the case the spine cannot report: an OLD
// spine that answers with no wire number at all. Both must name the half and the
// command.
check("the client-side sentence for an unversioned spine names the SPINE", true,
      /this SPINE is stale \(it declares no wire version/.test(src));
check("...and tells the user how to fix it", true, /restart grog-server, or \$\{UPDATE_HINT\}/.test(src));
check("a spine -32002 is forwarded verbatim, not re-worded", true,
      /msg\.error\.code === -32002\s*\?\s*Object\.assign\(new Error\(msg\.error\.message/.test(src));
check("the update command is defined once", true, /const UPDATE_HINT = "run `bb dist`, then relaunch the app"/.test(src));

console.log("\n=== the renderer receives kebab keys consistently ===");
const core = fs.readFileSync(require("path").join(__dirname, "..", "clients/web/src/renderer/grog_web/core.cljs"), "utf8");
check("the renderer normalizes spineWire -> :spine-wire", true, /:spineWire m\) \(:spine-wire m\)/.test(core));
check("the renderer routes the notification", true, /"wire-refused"\s+\{:dispatch \[:wire-refused/.test(core));
check("the shell gates on it", true, /\(or opened\? boot\? refused\)/.test(core));


console.log("\n=== the spine control is the WINDOW's attachment, not the spine's life ===");
// detach: no retry, no EOF to a child (closing a client-owned spine's stdin is
// its DESIGNED SHUTDOWN), and a recorded flag so a renderer call cannot re-dial.
check("detach does not schedule a retry", true,
      /function detach\(\)[\s\S]*?clearTimeout\(retryTimer\); retryTimer = null;[\s\S]*?console\.log\("\[grog-client\] detached/.test(src));
check("detach does NOT close a child's stdin (that is the spine's shutdown)", true,
      !/function detach\(\)[\s\S]{0,600}spine\.stdin\.end/.test(src));
check("a detached window's call refuses instead of re-dialling", true,
      /if \(detached\) \{\s*\n\s*throw new Error\("detached from the spine/.test(src));
check("connect() respects a user detach", true, /function connect\(\) \{\s*\n([\s\S]{0,400})?if \(detached\) return;/.test(src));
check("scheduleRetry() respects a user detach", true, /function scheduleRetry\(\) \{\s*\n\s*if \(detached\) return;/.test(src));
check("reattach runs the FIRST rung again (reset the backoff)", true,
      /function reattach\(\) \{\s*\n\s*detached = false;[\s\S]{0,900}retryDelay = RETRY_MIN_MS;/.test(src));

console.log("\n=== detaching leaves the spine running, and the tray can close it ===");
// A SPAWNED SPINE IS A DAEMON: stdio EOF is its designed shutdown, so a spawned
// spine must NOT be a stdio child any more — a detach would stop it.
check("a spawned spine is started as a DAEMON (no stdio EOF shutdown)", true,
      /GROG_SERVER_DAEMON: "1"/.test(src) && /stdio: \["ignore", "pipe", "pipe"\]/.test(src));
check("the tray is created only by detach(), and destroyed by reattach()", true,
      /function detach\(\)[\s\S]{0,1200}showTray\(\);/.test(src)
      && /function reattach\(\)[\s\S]{0,400}hideTray\(\);/.test(src));
check("the tray offers reattach and close-the-spine (owned) or quit (not ours)", true,
      /label: "Reattach this window"/.test(src) && /label: "Close the spine"/.test(src)
      && /Quit grog \(the spine keeps running\)/.test(src));
check("closing the spine from the tray respects ownership and kills the tree", true,
      /function closeFromTray\(\)[\s\S]{0,500}killSpineTree\(c\.pid\)/.test(src));
check("closing the window while detached stays in the tray", true,
      /window-all-closed[\s\S]{0,400}if \(detached && tray\)/.test(src));
check("shutdown still stops a spine we spawned and then detached from", true,
      /detachedChild && detachedChild\.own && detachedChild\.pid/.test(src));
check("server-status carries `detached` (it is not `connected false`)", true,
      /function notifyRenderer\(\) \{\s*\n\s*send\("server-status", \{\s*\n\s*connected,[\s\S]{0,200}detached,/.test(src));
check("the IPC pair exists", true,
      /ipcMain\.handle\("grog:spine-detach", \(\) => detach\(\)\)/.test(src)
      && /ipcMain\.handle\("grog:spine-reattach", \(\) => reattach\(\)\)/.test(src));
const preload = fs.readFileSync(require("path").join(__dirname, "..", "clients/web/src/main/preload.js"), "utf8");
check("the preload exposes the pair", true,
      /spineDetach: \(\) => ipcRenderer\.invoke\("grog:spine-detach"\)/.test(preload)
      && /spineReattach: \(\) => ipcRenderer\.invoke\("grog:spine-reattach"\)/.test(preload));
console.log("\n=== the renderer's spine control ===");
check("the status dot opens the spine dialog", true, /:dialog-open :spine ""/.test(core));
check("the banner words a DETACHED window separately from an unreachable spine", true,
      /this window is detached from the spine|This window is detached from the spine/.test(core));
check("`:detached?` is its own field", true, /:detached\? \(boolean \(:detached p\)\)/.test(core));
check("the dialog is wired in the shell", true, /\(when \(= :spine dialog\) \[spine-dialog\]\)/.test(core));
check("no spine lifecycle in the dialog", true, !/spine-(stop|start|restart)|spineStop|spineRestart/.test(src + preload + core));

console.log(`\n${fails ? "wire-main-test: " + fails + " FAILURE(S)" : "wire-main-test: all checks passed"}`);
process.exit(fails ? 1 : 0);
