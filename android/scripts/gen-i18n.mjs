// Collects the desktop app's Dutch translations (ui/src/i18n/nl/*.ts) plus the
// beta's own (android/i18n/nl*.json) into app/src/main/assets/i18n/nl.json.
// Run: node android/scripts/gen-i18n.mjs
import { readdirSync, readFileSync, writeFileSync, existsSync } from "node:fs";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..", "..");
const dir = join(root, "ui/src/i18n/nl");
const out = {};
for (const f of readdirSync(dir).filter((f) => f.endsWith(".ts")).sort()) {
  // The files are plain `export default { … }` objects: load them as JavaScript.
  const src = readFileSync(join(dir, f), "utf8").replace(/\n\}\s*(satisfies|as)\s+[^;\n]+;\s*$/, "\n};");
  const mod = await import("data:text/javascript;base64," + Buffer.from(src).toString("base64"));
  Object.assign(out, mod.default);
}
// The beta's own strings: android/i18n/nl*.json (one file per module: nl-calendar.json, …).
const ownDir = join(root, "android/i18n");
if (existsSync(ownDir)) {
  for (const f of readdirSync(ownDir).filter((f) => /^nl.*\.json$/.test(f)).sort()) {
    Object.assign(out, JSON.parse(readFileSync(join(ownDir, f), "utf8")));
  }
}
writeFileSync(join(root, "android/app/src/main/assets/i18n/nl.json"), JSON.stringify(out));
console.log(`${Object.keys(out).length} strings`);
