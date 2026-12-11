#!/usr/bin/env node
// A THROWAWAY OpenAI-compatible fixture model, so a turn has a KNOWN duration
// and no API key is spent proving anything.
//
//   node scripts/fake-model.js <port> [chunk-delay-ms]
//
// Streams `chunk-delay-ms` per chunk, then a usage frame, then [DONE]. The gaps
// are the point: they are the window in which a client can detach mid-turn.
const net = require("net");

const port = Number(process.argv[2] || 9699);
const delay = Number(process.argv[3] || 400);
const chunks = ["Remote ", "UI ", "is ", "just ", "a ", "view. ", "The ", "spine ", "stays ", "up."];

const server = net.createServer((sock) => {
  let head = "";
  sock.on("data", (b) => {
    head += b.toString();
    if (!head.includes("\r\n\r\n")) return;
    sock.end(); // we never read the body; the fixture answers every request alike

    const frame = (o) => `data: ${JSON.stringify(o)}\n\n`;
    let i = 0;
    const step = () => {
      if (i < chunks.length) {
        sock.write(frame({ choices: [{ delta: { content: chunks[i++] } }] }));
        return setTimeout(step, delay);
      }
      sock.write(frame({ choices: [{ delta: {} }],
        usage: { prompt_tokens: 42, completion_tokens: 12, total_tokens: 54, cost: 0.0001 } }));
      sock.write("data: [DONE]\n\n");
      sock.end();
    };
    sock.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n" +
               "Cache-Control: no-cache\r\nConnection: close\r\n\r\n");
    step();
  });
  sock.on("error", () => {});
});

server.listen(port, "127.0.0.1", () => {
  console.log(`[fake-model] listening on 127.0.0.1:${port}, ${delay}ms/chunk`);
});
