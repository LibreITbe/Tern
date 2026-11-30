// Which space an address belongs to (`Space::matches` in Rust): the same rule for
// the chips in the message list, the reader and the composer.
import type { Address, AttachmentRow, Space } from "./api";
import { prefs } from "./prefs.svelte";

export function inSpace(space: Space, email: string): boolean {
  const e = email.trim().toLowerCase();
  const host = e.split("@")[1] ?? "";
  return space.addresses.includes(e) || space.domains.some((d) => host === d || host.endsWith("." + d));
}

/** The first space (in the user's order) that one of `addresses` belongs to. */
export function spaceFor(addresses: Address[]): Space | null {
  const spaces = prefs.value.spaces ?? [];
  if (!spaces.length) return null;
  for (const a of addresses) {
    const s = spaces.find((x) => inSpace(x, a.email));
    if (s) return s;
  }
  return null;
}

/** Every space that one of `addresses` belongs to (the composer's line). */
export function spacesFor(addresses: Address[]): Space[] {
  return (prefs.value.spaces ?? []).filter((s) => addresses.some((a) => inSpace(s, a.email)));
}

// --- Documents: versions of one document grouped ------------------------------

/** Words that mark a version, not a different document (English + Dutch). */
const VERSION_WORDS =
  /\b(v|ver|versie|version|rev|revision|final|finaal|definitief|definitieve|def|concept|draft|ontwerp|signed|getekend|ondertekend|copy|kopie|new|nieuw|nieuwe|updated|update|aangepast|corrected|gecorrigeerd|latest|laatste)\b/g;

/** "Offerte v2 (1).PDF" and "offerte_final.pdf" → "offerte.pdf". */
export function documentKey(name: string): string {
  const lower = name.trim().toLowerCase();
  const dot = lower.lastIndexOf(".");
  const ext = dot > 0 && lower.length - dot <= 6 ? lower.slice(dot + 1) : "";
  const base = ext ? lower.slice(0, dot) : lower;
  const stem = base
    .replace(/\(\d+\)/g, " ")
    .replace(/\b\d{4}[-_.]?\d{2}[-_.]?\d{2}\b/g, " ")
    .replace(/\b\d{1,2}[-_.]\d{1,2}[-_.]\d{2,4}\b/g, " ")
    .replace(/[-_.]+/g, " ")
    .replace(/\bv\s?\d+(\s\d+)*\b/g, " ")
    .replace(VERSION_WORDS, " ")
    .replace(/\s+/g, " ")
    .trim();
  return `${stem || base}.${ext}`;
}

export interface DocumentGroup {
  key: string;
  /** Newest first. */
  versions: AttachmentRow[];
}

/** Attachments grouped into documents (newest version first), newest documents first. */
export function groupDocuments(rows: AttachmentRow[]): DocumentGroup[] {
  const map = new Map<string, AttachmentRow[]>();
  for (const r of rows) {
    if (!r.name) continue;
    const k = documentKey(r.name);
    map.set(k, [...(map.get(k) ?? []), r]);
  }
  const groups: DocumentGroup[] = [];
  for (const [key, list] of map) {
    // The same file sent twice (same name and size) is one version.
    const seen = new Set<string>();
    const versions = list
      .sort((a, b) => b.receivedAt - a.receivedAt)
      .filter((r) => {
        const id = `${r.name}|${r.size}`;
        if (seen.has(id)) return false;
        seen.add(id);
        return true;
      });
    groups.push({ key, versions });
  }
  return groups.sort((a, b) => b.versions[0].receivedAt - a.versions[0].receivedAt);
}

/** Attachments from a space's people in the cache (at most 200 per domain or address). */
export async function spaceAttachments(space: Space, perTerm = 200): Promise<AttachmentRow[]> {
  const { listAttachments } = await import("./api");
  const lists = await Promise.all([...space.domains, ...space.addresses].map((x) => listAttachments(null, `from:${x}`, null, 0, perTerm).catch(() => null)));
  const seen = new Set<string>();
  return lists
    .flatMap((l) => l?.items ?? [])
    .filter((a) => a.from && inSpace(space, a.from.email))
    .filter((a) => !seen.has(a.account + a.blobId) && (seen.add(a.account + a.blobId), true))
    .sort((a, b) => b.receivedAt - a.receivedAt);
}
