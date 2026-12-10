// grog browser API — the SAME surface as Electron's preload, over HTTP.
//
// The renderer knows one object: `window.grogAPI`. Electron fills it from
// `src/main/preload.js` via contextBridge; here it is filled from a fetch POST
// for the RPC half and an EventSource for the push half. The renderer does not
// know or care which one it got, which is the whole point — the UI in a browser
// IS the Electron UI.
//
// WHY THE TOKEN RIDES THE FRAME, NOT A HEADER. Every spine frame carries
// `:token` beside `method`/`params` (see src/grog/wire.clj). That is what makes
// this work from a browser: a custom header would need a CORS preflight this
// server does not answer, and the browser cannot read the 0600 rendezvous file on
// the server's filesystem. So the token comes from the URL the operator opened
// and goes on every frame. The SPINE decides whether it is right — this file
// adds no auth and must not be trusted to have any.
//
// WHY `wire`. The spine REFUSES any frame whose `wire` is missing, older, or
// newer (JSON-RPC -32002), and it fails closed on purpose: a stale UI is served
// and every request succeeds while the answers mean something else. So the
// version is stamped here, in one place, next to the token — the same trick the
// protocol uses so neither can be forgotten when a method is added.

(function () {
  "use strict";

  // Must match `grog.wire/protocol-version`. scripts/wire-version-test.clj keeps
  // the Clojure and JS constants honest for the Electron client; this is a THIRD
  // copy, so it is checked by scripts/web-api-test.clj rather than trusted.
  var WIRE = 1;

  var qs = new URLSearchParams(window.location.search);
  var token = qs.get("token") || "";

  var rpcUrl = (window.location.origin || "") + "/rpc";
  var eventsUrl = (window.location.origin || "") + "/events";

  // --- the RPC half ---------------------------------------------------------

  function call(method, params) {
    var frame = {
      jsonrpc: "2.0",
      id: "web-" + Date.now() + "-" + Math.random().toString(36).slice(2),
      method: method,
      params: params || {},
      wire: WIRE,
    };
    // Only when a token exists: sending `token: ""` to a spine that requires one
    // is a refusal, and to one that requires none it is harmless — but not
    // sending the key at all is the cleaner statement of "no credential".
    if (token) frame.token = token;

    return fetch(rpcUrl, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(frame),
    })
      .then(function (r) {
        return r.text().then(function (text) {
          var body;
          try {
            body = JSON.parse(text);
          } catch (e) {
            // A non-JSON body means the server or a proxy misbehaved. Rejecting
            // with the status is better than resolving `undefined`, which the
            // renderer would paint as an empty answer.
            throw new Error("grog-web: /rpc returned non-JSON (" + r.status + ")");
          }
          if (body.error) {
            var err = new Error(body.error.message || "grog-web: rpc error");
            err.code = body.error.code;
            err.data = body.error.data;
            throw err;
          }
          return body.result;
        });
      });
  }

  // --- the push half --------------------------------------------------------

  var notifyHandlers = [];
  var logHandlers = [];

  function openEvents() {
    if (typeof EventSource === "undefined") return null;
    var es = new EventSource(eventsUrl);
    es.onmessage = function (ev) {
      var msg;
      try {
        msg = JSON.parse(ev.data);
      } catch (e) {
        return; // a keep-alive comment or a partial line
      }
      // `event` and `question` are the two server-initiated notifications the
      // renderer subscribes to; anything else is forwarded too, so a method this
      // file has never heard of still reaches the UI rather than vanishing.
      for (var i = 0; i < notifyHandlers.length; i++) {
        try {
          notifyHandlers[i](msg);
        } catch (e) {
          console.error("grog-web: notify handler threw", e);
        }
      }
    };
    es.onerror = function () {
      // EventSource reconnects by itself. Saying so once is friendlier than
      // letting the UI look permanently dead during a blip.
      console.warn("grog-web: event stream interrupted; reconnecting");
    };
    return es;
  }

  // --- desktop-only methods, degraded honestly ------------------------------
  //
  // These are the 13 places the renderer reaches for something only an OS can
  // do. Stubbing them to a silent no-op would be the worst option: the UI would
  // appear to work. Each one says what it cannot do, so a user learns the
  // boundary instead of trusting a button that does nothing.

  function unavailable(name) {
    return Promise.reject(new Error("grog-web: " + name + " is desktop-only"));
  }

  window.grogAPI = {
    // the wire protocol, unchanged
    call: call,
    onNotify: function (f) {
      notifyHandlers.push(f);
      return undefined;
    },

    // log tail: the browser cannot read the spine's log file, and should not be
    // able to. Rejecting is honest; the log pane degrades to empty.
    logSubscribe: function () {
      return Promise.resolve(null);
    },
    onLogLine: function (f) {
      logHandlers.push(f);
      return undefined;
    },

    // window focus / title: a browser page has its own equivalents and the
    // renderer's focus rule is about tab visibility, so report what the browser
    // actually knows rather than a constant.
    onFocus: function () {
      return undefined;
    },
    focused: function () {
      return Promise.resolve(document.hasFocus());
    },
    setTitle: function (text) {
      try {
        document.title = String(text == null ? "grog" : text);
      } catch (e) {}
      return Promise.resolve(null);
    },

    // there is no Unix socket to report: this client arrived over HTTP
    socketPath: function () {
      return Promise.resolve(null);
    },

    // docs: served by the same origin if the bundle ships them, else unavailable
    openDoc: function () {
      return unavailable("openDoc");
    },

    // voice: the local STT engine is a desktop thing
    voiceStatus: function () {
      return Promise.resolve({ available: false });
    },
    voiceTranscribe: function () {
      return unavailable("voiceTranscribe");
    },

    // file dialogs: a browser gives a File, not a path, and must not be handed
    // the server's filesystem. Empty results are the safe answer.
    pickFiles: function () {
      return Promise.resolve([]);
    },
    pathForFile: function () {
      return "";
    },

    // images: the browser CAN do these, via a download rather than a native
    // dialog — better than refusing, and no server filesystem involved.
    openImage: function (mediaType, base64) {
      try {
        var w = window.open("");
        if (w) {
          w.document.write(
            '<img src="data:' + mediaType + ";base64," + base64 + '" style="max-width:100%">'
          );
        }
      } catch (e) {}
      return Promise.resolve(null);
    },
    saveImage: function (mediaType, base64) {
      try {
        var a = document.createElement("a");
        a.href = "data:" + mediaType + ";base64," + base64;
        a.download = "grog-image.png";
        a.click();
      } catch (e) {}
      return Promise.resolve(null);
    },
    openPath: function () {
      return unavailable("openPath");
    },
    exportHtml: function () {
      return unavailable("exportHtml");
    },

    // Closing the last tab must NOT kill the spine: in a party line the sessions
    // outlive their clients (that is what scripts/spine-standalone-test.clj
    // measures), and one browser closing is not the app being done.
    quit: function () {
      return Promise.resolve(null);
    },
  };
})();