// grog web client — preload: the ONLY surface the renderer sees.
// No Node, no transport, no secrets in the renderer
// (doc/clients/web-client-plan.md §4).
const { contextBridge, ipcRenderer, webUtils } = require("electron");

contextBridge.exposeInMainWorld("grogAPI", {
  // client API (== grog.client + server control): open/close/sessions/session/
  // connect/prompt/steer/stop/answer/set-model/set-trust/projects/create-project/
  // delete-project (which needs {:confirm? true}) / set-pinned
  call: (method, params) => ipcRenderer.invoke("grog:call", method, params),
  // server notifications: {"method":"event","params":{...:sessionId}} and
  // {"method":"question", ...}
  onNotify: (f) => ipcRenderer.on("grog:notify", (_e, msg) => f(msg)),
  // the log pane: turn the live feed on/off (the invoke returns the current tail,
  // so the pane is never blank) and receive each new line. The log FILE is
  // written regardless — this only decides whether the client renders it.
  logSubscribe: (on) => ipcRenderer.invoke("grog:log-subscribe", on),
  onLogLine: (f) => ipcRenderer.on("grog:log-line", (_e, line) => f(line)),
  // window focus — required by the question-visibility rule (§3.4.1)
  onFocus: (f) => ipcRenderer.on("grog:focus", (_e, focused) => f(focused)),
  focused: () => ipcRenderer.invoke("grog:focused"),
  // the OS window title — the ACTIVE conversation, so the taskbar and alt-tab
  // say which grog window is which. `index.html`'s static <title> is only the
  // first paint, before any JS runs.
  setTitle: (text) => ipcRenderer.invoke("grog:set-title", text),
  // where we expect the grog-server unix socket (for "unreachable at …" UX)
  socketPath: () => ipcRenderer.invoke("grog:socket-path"),
  // open a shipped documentation file (docs-relative) in the OS handler; an
  // empty rel opens the docs folder. The main process confines it to DOCS_DIR.
  openDoc: (rel) => ipcRenderer.invoke("grog:open-doc", rel),
  // client-side voice input: status of the local STT engine, and transcribe a
  // captured 16 kHz mono WAV (Uint8Array) → { text }. Stays entirely local.
  voiceStatus: () => ipcRenderer.invoke("grog:voice-status"),
  voiceTranscribe: (bytes) => ipcRenderer.invoke("grog:voice-transcribe", bytes),
  // attach: native multi-file picker → absolute paths; and the absolute path of
  // a dropped File (Electron's webUtils; File.path was removed in Electron 32+).
  pickFiles: () => ipcRenderer.invoke("grog:pick-files"),
  pathForFile: (file) => { try { return webUtils.getPathForFile(file) || ""; } catch { return ""; } },
  // an assistant image: open it full-size in the OS viewer/browser (pan+zoom),
  // or save it to the Downloads folder. Both take (mediaType, base64).
  openImage: (mediaType, base64) => ipcRenderer.invoke("grog:open-image", mediaType, base64),
  saveImage: (mediaType, base64) => ipcRenderer.invoke("grog:save-image", mediaType, base64),
  // open an absolute path (e.g. an image the spine wrote into the project)
  openPath: (p) => ipcRenderer.invoke("grog:open-path", p),
  // dump the whole session to a standalone .html (renderer builds it, main
  // writes ~/grog-sessions/… and opens it)
  exportHtml: (payload) => ipcRenderer.invoke("grog:export-html", payload),
  // EXIT. Closing the last tab means the app is done, not that the app should
  // refuse — so the renderer asks for the window to close and lets
  // `window-all-closed` run the one teardown (`shutdown()`), which is where the
  // spine ownership rule lives. Deliberately NOT `app.quit()` from the renderer:
  // a second exit path is a second place to leak (or kill) a spine.
  quit: () => ipcRenderer.invoke("grog:quit"),
  // THE SPINE CONTROL: un-hook THIS WINDOW from the spine (the spine and its
  // sessions keep running) and hook it back. Neither stops, starts nor kills a
  // spine — only the window's attachment.
  spineDetach: () => ipcRenderer.invoke("grog:spine-detach"),
  spineReattach: () => ipcRenderer.invoke("grog:spine-reattach"),
});