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

console.log(`\n${fails ? "wire-main-test: " + fails + " FAILURE(S)" : "wire-main-test: all checks passed"}`);
process.exit(fails ? 1 : 0);
