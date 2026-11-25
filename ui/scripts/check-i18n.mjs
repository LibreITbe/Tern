#!/usr/bin/env node
// Every t("…") / tn("…", "…") key used in ui/src must have a Dutch translation
// in ui/src/i18n/nl/*.ts, with the same {placeholders}. Run: node scripts/check-i18n.mjs
// (from ui/). Exits 1 on problems. Only literal string keys are checked.
import { readFileSync, readdirSync } from "node:fs";
import { join } from "node:path";
import ts from "typescript";

const SRC = new URL("../src/", import.meta.url).pathname;

function files(dir) {
  return readdirSync(dir, { withFileTypes: true }).flatMap((e) =>
    e.isDirectory() ? files(join(dir, e.name)) : /\.(svelte|ts)$/.test(e.name) ? [join(dir, e.name)] : [],
  );
}

// A JS string literal: "…" or '…' (with escapes), or a `…` without ${}.
const STR = String.raw`("(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'|\x60[^\x60$]*\x60)`;
const unquote = (s) => (s[0] === "`" ? s.slice(1, -1) : JSON.parse(s[0] === "'" ? `"${s.slice(1, -1).replace(/"/g, '\\"').replace(/\\'/g, "'")}"` : s));

// Dutch dictionary: load each i18n/nl/*.ts for real (transpiled with TypeScript).
const nl = new Map();
const conflicts = [];
const nlDir = join(SRC, "i18n", "nl");
for (const f of readdirSync(nlDir).filter((f) => f.endsWith(".ts")).sort()) {
  const js = ts.transpileModule(readFileSync(join(nlDir, f), "utf8"), {
    compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  const dict = (await import(`data:text/javascript;base64,${Buffer.from(js).toString("base64")}`)).default;
  for (const [key, value] of Object.entries(dict)) {
    const before = nl.get(key);
    if (before && before.value !== value)
      conflicts.push(`different Dutch for ${JSON.stringify(key)}: ${JSON.stringify(before.value)} (${before.file}) vs ${JSON.stringify(value)} (${f})`);
    nl.set(key, { value, file: f });
  }
}

const used = new Map(); // key -> first place used
const callRe = new RegExp(String.raw`\bt\(\s*${STR}|\btn\(\s*${STR}\s*,\s*${STR}`, "g");
for (const f of files(SRC)) {
  // The dictionaries themselves, and the helper (its doc comment shows examples).
  if (f.includes(join("i18n", "nl")) || f.endsWith("i18n.svelte.ts")) continue;
  const text = readFileSync(f, "utf8");
  for (const m of text.matchAll(callRe)) {
    for (const lit of [m[1], m[2], m[3]].filter(Boolean)) {
      let key;
      try {
        key = unquote(lit);
      } catch {
        continue; // not a plain literal
      }
      if (!used.has(key)) used.set(key, f.replace(SRC, ""));
    }
  }
}

const holders = (s) => [...s.matchAll(/\{(\w+)\}/g)].map((m) => m[1]).sort().join(",");
const problems = [...conflicts];
for (const [key, where] of used) {
  const tr = nl.get(key);
  if (!tr) problems.push(`missing Dutch: ${JSON.stringify(key)} (${where})`);
  else if (holders(tr.value) !== holders(key))
    problems.push(`placeholders differ: ${JSON.stringify(key)} → ${JSON.stringify(tr.value)} (${tr.file})`);
}
if (problems.length) {
  console.error(problems.join("\n"));
  console.error(`\n${problems.length} translation problem(s); ${used.size} keys in use.`);
  process.exit(1);
}
console.log(`Translations OK: ${used.size} keys in use, ${nl.size} Dutch entries.`);
