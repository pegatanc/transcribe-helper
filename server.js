import fs from "node:fs";
import os from "node:os";
import https from "node:https";
import { execFileSync } from "node:child_process";

process.chdir(import.meta.dirname); // .env, cert/ and public/ are relative to this folder
const { locate, nextPos, MODEL } = await import("./recognize.js");

const PORT = 8443;

// Phone browsers only allow the camera over HTTPS, so make a self-signed cert once.
if (!fs.existsSync("cert/key.pem") || !fs.existsSync("cert/cert.pem")) {
  fs.mkdirSync("cert", { recursive: true });
  const git = "C:\\Program Files\\Git\\usr\\bin\\openssl.exe";
  const openssl = fs.existsSync(git) ? git : "openssl";
  execFileSync(openssl, ["req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "825",
    "-keyout", "cert/key.pem", "-out", "cert/cert.pem", "-subj", "/CN=transcribe-helper"],
    { stdio: ["ignore", "ignore", "inherit"] });
}

const fresh = { conf: "", ms: 0, seen: 0, error: "" };
const state = { words: [], pos: 0, ...fresh };
let gen = 0;       // bumps on new text or Back/Next, so answers computed for the old position are dropped
let prev;          // last frame's answer, to confirm big jumps
let frameSeq = 0, applied = 0;
const clients = new Set();
const send = () => {
  const msg = `data: ${JSON.stringify(state)}\n\n`;
  for (const c of clients) c.write(msg);
};
setInterval(() => { for (const c of clients) c.write(": ping\n\n"); }, 15000); // keep Safari's (and other browsers') stream open

const body = (req, limit = 10e6) => new Promise((ok, fail) => {
  const parts = [];
  let n = 0;
  req.on("data", (d) => { n += d.length; if (n > limit) { fail(new Error("too big")); req.destroy(); } else parts.push(d); });
  req.on("end", () => ok(Buffer.concat(parts)));
  req.on("error", fail);
});

const page = (f) => (req, res) => {
  res.writeHead(200, { "content-type": "text/html; charset=utf-8" });
  res.end(fs.readFileSync(f));
};
const json = (res, obj, code = 200) => { res.writeHead(code, { "content-type": "application/json" }); res.end(JSON.stringify(obj)); };

const routes = {
  "GET /": page("public/display.html"),
  "GET /phone": page("public/phone.html"),
  "GET /events": (req, res) => {
    res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache" });
    res.flushHeaders();
    clients.add(res);
    req.on("close", () => clients.delete(res));
    res.write(`data: ${JSON.stringify(state)}\n\n`);
  },
  "POST /text": async (req, res) => {
    const { text } = JSON.parse(await body(req, 1e6));
    Object.assign(state, fresh, { words: String(text).trim().split(/\s+/).filter(Boolean), pos: 0 });
    gen++;
    prev = undefined;
    send();
    json(res, { ok: true });
  },
  "POST /move": async (req, res) => {
    const { delta } = JSON.parse(await body(req, 1e3));
    state.pos = Math.max(0, Math.min(state.words.length, state.pos + (delta | 0)));
    gen++;
    prev = undefined;
    send();
    json(res, { ok: true });
  },
  "POST /frame": async (req, res) => {
    const img = await body(req);
    if (!img.length) return json(res, { error: "empty frame" }, 400);
    if (!state.words.length) return json(res, { waiting: "no text yet" });
    // The phone keeps 2 frames in flight; answers can come back out of order, so only apply newer ones.
    const g = gen, seq = ++frameSeq, t0 = Date.now();
    try {
      const out = await locate(img.toString("base64"), state.words, state.pos);
      if (g === gen && seq > applied) {
        applied = seq;
        state.pos = nextPos(state.pos, out, state.words.length, prev);
        prev = out.last_written;
        Object.assign(state, { conf: out.confidence, ms: Date.now() - t0, seen: Date.now(), error: "" });
        send();
      }
      json(res, { ...out, pos: state.pos, ms: Date.now() - t0 });
    } catch (e) {
      if (g === gen) { state.error = e.message; send(); }
      json(res, { error: e.message }, 502);
    }
  },
};

https.createServer({ key: fs.readFileSync("cert/key.pem"), cert: fs.readFileSync("cert/cert.pem") }, async (req, res) => {
  const route = routes[`${req.method} ${req.url.split("?")[0]}`];
  if (!route) return json(res, { error: "not found" }, 404);
  try { await route(req, res); } catch (e) { if (!res.headersSent) json(res, { error: e.message }, 400); }
}).listen(PORT, () => {
  const nics = Object.entries(os.networkInterfaces());
  const lan = nics.filter(([name]) => /wi-?fi|wlan|ethernet/i.test(name) && !/vethernet/i.test(name));
  const ips = (lan.length ? lan : nics).flatMap(([, a]) => a).filter((i) => i.family === "IPv4" && !i.internal).map((i) => i.address);
  console.log(`model: ${MODEL}`);
  for (const ip of ips) console.log(`Display: https://${ip}:${PORT}/\nPhone:   https://${ip}:${PORT}/phone`);
  console.log("Both devices must be on this Wi-Fi. Accept the certificate warning once on each.");
});
