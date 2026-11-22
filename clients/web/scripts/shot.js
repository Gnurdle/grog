#!/usr/bin/env node
// shot.js — rasterise an html file with the electron/chromium already vendored in
// clients/web, so a claim about LAYOUT is something I looked at.
//
// Usage: xvfb-run -a electron --no-sandbox shot.js <in.html> <out.png> [height] [width]
//
// TWO BUGS this file exists to not repeat (both bitten once):
//   1. argv indices shift under electron, so args are taken from the END;
//   2. a wrong index made an earlier version write the PNG ONTO ITS OWN INPUT,
//      after which every screenshot was a picture of PNG bytes. Hence the guard
//      below: refuse to shoot anything that is not html, and never write to the
//      input path.
const { app, BrowserWindow } = require("electron");
const fs = require("fs");
const path = require("path");

const a = process.argv;
const file = a[a.length - 4];
const out = a[a.length - 3];
const h = Number(a[a.length - 2] || 900);
const w = Number(a[a.length - 1] || 1100);

function die(m) { console.error("SHOT-FAIL: " + m); process.exit(1); }

if (!file || !out) die("usage: shot.js <in.html> <out.png> [h] [w]");
if (path.resolve(file) === path.resolve(out)) die("refusing to write the screenshot over its input");
if (!fs.existsSync(file)) die("no such input: " + file);
const head = fs.readFileSync(file).slice(0, 15).toString("utf8");
if (!head.startsWith("<!doctype") && !head.startsWith("<html")) {
  die("input is not html (starts with " + JSON.stringify(head) + ") — refusing to screenshot it");
}

app.disableHardwareAcceleration();
app.whenReady().then(async () => {
  try {
    const win = new BrowserWindow({ width: w, height: h, show: false });
    await win.loadFile(path.resolve(file));
    await new Promise(r => setTimeout(r, 900));
    const img = await win.capturePage();
    const png = img.toPNG();
    fs.writeFileSync(out, png);
    console.log("WROTE " + out + " bytes=" + fs.statSync(out).size + " (" + w + "x" + h + ")");
  } catch (e) {
    console.error("SHOT-FAIL: " + e.stack);
  }
  app.quit();
});
