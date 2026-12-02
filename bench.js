// Replay a recorded clip through the recognizer, one frame per second.
// usage: node bench.js <video> "<target text>" [model]
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { locate, nextPos, MODEL } from "./recognize.js";

const [video, text, model = MODEL] = process.argv.slice(2);
if (!video || !text) throw new Error('usage: node bench.js <video> "<target text>" [model]');
const words = text.trim().split(/\s+/);
const dir = fs.mkdtempSync(path.join(os.tmpdir(), "bench-"));
// Same size the phone page sends.
execFileSync("ffmpeg", ["-v", "error", "-i", video, "-vf", "fps=1,scale='min(1568,iw)':-2", "-q:v", "4", path.join(dir, "%03d.jpg")]);

let pos = 0, prev;
const lat = [];
for (const [i, f] of fs.readdirSync(dir).sort().entries()) {
  const t0 = Date.now();
  let out;
  try {
    out = await locate(fs.readFileSync(path.join(dir, f)).toString("base64"), words, pos, model);
  } catch (e) {
    out = { last_written: "ERR", confidence: e.message.slice(0, 60) };
  }
  const ms = Date.now() - t0;
  lat.push(ms);
  if (out.last_written !== "ERR") {
    pos = nextPos(pos, out, words.length, prev);
    prev = out.last_written;
  }
  console.log(`t=${i}s  saw=${out.last_written} (${out.confidence}${out.p ? ` ${out.p.toFixed(2)}` : ""})  shows="${words[pos] ?? "DONE"}"  ${ms}ms`);
}
lat.sort((a, b) => a - b);
console.log(`${model}: median ${lat[lat.length >> 1]}ms, max ${lat.at(-1)}ms`);
fs.rmSync(dir, { recursive: true });
