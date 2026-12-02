import assert from "node:assert";
import { nextPos } from "./recognize.js";

assert.equal(nextPos(0, { last_written: -1, confidence: "high" }, 7), 0); // nothing written yet
assert.equal(nextPos(0, { last_written: 2, confidence: "high" }, 7), 3); // wrote 3 words
assert.equal(nextPos(3, { last_written: 4, confidence: "low" }, 7), 3); // unsure: hold
assert.equal(nextPos(3, { last_written: 1, confidence: "high" }, 7), 3); // never auto-back
assert.equal(nextPos(0, { last_written: 20, confidence: "high" }, 40), 0); // wild jump: hold
assert.equal(nextPos(0, { last_written: 20, confidence: "high" }, 40, 20), 21); // same jump twice: accept
assert.equal(nextPos(5, { last_written: 6, confidence: "medium" }, 7), 7); // last word: done
console.log("ok");
