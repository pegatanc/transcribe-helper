import fs from "node:fs";
import { randomUUID } from "node:crypto";
import Anthropic from "@anthropic-ai/sdk";

// Keys from env, or KEY=value lines in a local .env file.
if (fs.existsSync(".env")) {
  for (const [, k, v] of fs.readFileSync(".env", "utf8").matchAll(/^(\w+)=(.+)$/gm)) {
    process.env[k] ??= v.trim().replace(/^["']|["']$/g, "");
  }
}

// No TypeSafe key: OpenCode Zen serves Jev 1.13 free and keyless (limited-time offer, no end date given).
export const MODEL = process.env.MODEL || (process.env.TYPESAFE_API_KEY ? "jev-latest" : "jev-1.13-free");

const TASK = `The image is a phone camera view of a notebook while a student copies a target text by hand.
The camera may be at any angle, rotated, or upside down. The handwriting may be messy cursive, in English or Spanish.
Ignore printed text, the source sheet, and older handwriting that is not part of the current copy.
A word the pen is still writing does not count as written.`;

// words: the whole target text split on spaces; pos: index of the word the app currently shows.
// Returns { last_written, confidence: "high" | "medium" | "low" }.
export function locate(jpegBase64, words, pos, model = MODEL) {
  return model.startsWith("jev") ? locateJev(jpegBase64, words, pos, model) : locateClaude(jpegBase64, words, pos, model);
}

// Jev (TypeSafe System One): one Choice question, one option per "copy ends after word i".
async function locateJev(jpegBase64, words, pos, model) {
  const free = model.endsWith("-free");
  if (!free && !process.env.TYPESAFE_API_KEY) throw new Error("TYPESAFE_API_KEY missing (put it in .env)");
  const ref = randomUUID();
  const criteria = {
    none: "No word of the target text is handwritten yet.",
    hidden: "The hand, pen, or blur hides the end of the writing, so it can't be told.",
  };
  // ponytail: options from 2 behind to 10 ahead of pos; nextPos confirms bigger jumps over two frames.
  for (let i = Math.max(0, pos - 2); i < Math.min(words.length, pos + 10); i++) {
    const tail = words.slice(Math.max(0, i - 3), i + 1).join(" ");
    criteria[`w${i}`] = `The handwritten copy ends right after word ${i} "${words[i]}" (…${tail}).`;
  }
  const r = await fetch(free ? "https://opencode.ai/zen/v1/systemone" : "https://api.typesafe.ai/v1/systemone", {
    method: "POST",
    headers: {
      ...(free ? {} : { authorization: `Bearer ${process.env.TYPESAFE_API_KEY}` }),
      "content-type": "application/json",
      "TypeSafe-Danger-Zone-Images": "true",
    },
    body: JSON.stringify({
      model,
      state: { photo: ref, target_words: words.map((w, i) => `${i}: ${w}`).join("\n") },
      assets: { [ref]: { type: "image", format: "jpg", data_base64: jpegBase64 } },
      questions: {
        progress: {
          type: "choice",
          instructions: `${TASK}\n\`photo\` is the camera view. \`target_words\` is the text being copied, numbered. How far has the handwritten copy got?`,
          criteria,
        },
      },
    }),
  });
  if (!r.ok) throw new Error(`Jev ${r.status}: ${(await r.text()).slice(0, 200)}`);
  const { choice, confidence } = (await r.json()).answers.progress;
  // ponytail: confidence cut-offs are a calibration knob; tune them on real sessions.
  const level = choice === "hidden" || confidence < 0.45 ? "low" : confidence < 0.7 ? "medium" : "high";
  return { last_written: choice.startsWith("w") ? Number(choice.slice(1)) : -1, confidence: level, p: confidence };
}

// Claude: slower and paid per token, kept to compare against Jev with bench.js.
let claude;
async function locateClaude(jpegBase64, words, pos, model) {
  claude ??= new Anthropic();
  const from = Math.max(0, pos - 15);
  const list = words.slice(from, pos + 40).map((w, i) => `${from + i}: ${w}`).join("\n");
  const res = await claude.beta.messages.create({
    model,
    max_tokens: 4000,
    betas: ["server-side-fallback-2026-07-01"],
    fallbacks: "default",
    system: `${TASK}\nFind the LAST word of the target text that is completely handwritten so far. Return -1 if none. Use low confidence when the hand hides the writing or you are unsure.`,
    output_config: {
      effort: "low",
      format: {
        type: "json_schema",
        schema: {
          type: "object",
          properties: { last_written: { type: "integer" }, confidence: { type: "string", enum: ["high", "medium", "low"] } },
          required: ["last_written", "confidence"],
          additionalProperties: false,
        },
      },
    },
    messages: [{
      role: "user",
      content: [
        { type: "image", source: { type: "base64", media_type: "image/jpeg", data: jpegBase64 } },
        { type: "text", text: `Target words (index: word):\n${list}\n\nThe app currently expects word ${pos} next.` },
      ],
    }],
  });
  if (res.stop_reason !== "end_turn") throw new Error(`stop_reason ${res.stop_reason}`);
  const out = JSON.parse(res.content.find((b) => b.type === "text")?.text);
  if (!Number.isInteger(out.last_written)) throw new Error(`bad output ${JSON.stringify(out)}`);
  return out;
}

// Only move forward. Back is manual. A jump of more than 8 words needs the
// same answer on two frames in a row (prev = last frame's last_written).
export function nextPos(pos, { last_written, confidence }, total, prev) {
  const cand = last_written + 1;
  if (confidence === "low" || cand <= pos) return pos;
  if (cand > pos + 8 && last_written !== prev) return pos;
  return Math.min(cand, total);
}
