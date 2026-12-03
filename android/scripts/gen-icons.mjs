// Regenerates android/app/src/main/java/dev/tern/beta/ui/IconPaths.kt from ui/src/Icon.svelte
// (the desktop's icon set), so both apps draw the same icons. Run: node android/scripts/gen-icons.mjs
import { readFileSync, writeFileSync } from "node:fs";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
const root = join(dirname(fileURLToPath(import.meta.url)), "..", "..");
const s = readFileSync(join(root, "ui/src/Icon.svelte"), "utf8");
const obj = (from) => eval("(" + s.slice(s.indexOf("{", s.indexOf(from)), s.indexOf("};", s.indexOf(from)) + 1) + ")");
const P = obj("const PATHS"), R = obj("iconForRole");
let out = "package dev.tern.beta.ui\n\n// Generated from ui/src/Icon.svelte by android/scripts/gen-icons.mjs: the desktop app's own icon set\n// (24×24, stroke 1.8, round caps and joins). Do not edit by hand.\ninternal val ICON_PATHS: Map<String, String> = mapOf(\n";
for (const [k, v] of Object.entries(P)) out += `    ${JSON.stringify(k)} to ${JSON.stringify(v)},\n`;
out += ")\n\ninternal val ICON_FOR_ROLE: Map<String, String> = mapOf(\n";
for (const [k, v] of Object.entries(R)) out += `    ${JSON.stringify(k)} to ${JSON.stringify(v)},\n`;
out += ")\n";
writeFileSync(join(root, "android/app/src/main/java/dev/tern/beta/ui/IconPaths.kt"), out);
console.log(Object.keys(P).length, "icons");
