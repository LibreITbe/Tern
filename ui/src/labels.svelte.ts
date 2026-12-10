// Labels: keywords on the server's emails, with names and colours from the
// (synced) preferences. Keywords without a definition still show, in grey.
import type { LabelDef } from "./api";
import { t } from "./i18n.svelte";
import { prefs } from "./prefs.svelte";

/** Thunderbird's default tags keep a translated name while unchanged. */
const DEFAULT_NAMES: Record<string, string> = {
  $label1: "Important",
  $label2: "Work",
  $label3: "Personal",
  $label4: "To Do",
  $label5: "Later",
};

export function labelDef(keyword: string): LabelDef {
  const k = keyword.toLowerCase();
  return prefs.value.labels.find((l) => l.keyword.toLowerCase() === k) ?? { keyword: k, name: k, color: "#8b93a3" };
}

export function labelName(def: LabelDef): string {
  return DEFAULT_NAMES[def.keyword] === def.name ? t(def.name) : def.name;
}

/** The keyword for a new label (like Rust's `keyword_for`). */
export function keywordFor(name: string): string {
  const k = name
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9._-]/g, "_")
    .replace(/^_+|_+$/g, "")
    .slice(0, 64);
  return k || "label";
}

/** Tern's "Reply later" keyword (cached like labels, never shown as a chip). */
export const REPLY_LATER = "$replylater";

/** The keywords of a row that show as label chips. */
export function shownLabels(keywords: string[] | undefined): string[] {
  return (keywords ?? []).filter((k) => !k.startsWith("$") || /^\$label[1-5]$/i.test(k));
}

/** Pinned to the top of its folder's list (Rust `tern_core::PINNED`, on the whole conversation). */
export const PINNED = "$tern-pinned";
export const isPinned = (keywords: string[] | undefined) => (keywords ?? []).includes(PINNED);

export const isReplyLater = (keywords: string[] | undefined) => (keywords ?? []).includes(REPLY_LATER);

/** Bills to pay: the conversation's bill is paid (Rust `tern_core::PAID`). */
export const PAID = "$tern-paid";
/** Team inbox: someone is writing a reply, `$tern-replying:<unix>:<address>`. */
export const REPLYING_PREFIX = "$tern-replying:";

/** A "someone is replying" mark is ignored after this long (seconds): a crash
 * or a closed laptop leaves it behind. */
export const REPLYING_FRESH = 30 * 60;

/** Someone else writing a reply in this conversation (fresh marks only), not
 * one of `mine` (own login addresses, lower case). */
export function replyingBy(keywords: string[] | undefined, mine: string[]): { who: string; at: number } | null {
  const now = Date.now() / 1000;
  for (const k of keywords ?? []) {
    if (!k.startsWith(REPLYING_PREFIX)) continue;
    const [stamp, ...rest] = k.slice(REPLYING_PREFIX.length).split(":");
    const who = rest.join(":");
    const at = Number(stamp);
    if (who && Number.isFinite(at) && now - at < REPLYING_FRESH && !mine.includes(who)) return { who, at };
  }
  return null;
}

/** A muted conversation (RFC 8621 keyword): new mail in it is archived on arrival. */
export const MUTED = "$muted";
export const isMuted = (keywords: string[] | undefined) => (keywords ?? []).includes(MUTED);

/** Colours offered for new labels. */
export const LABEL_COLORS = ["#e5484d", "#f59e0b", "#16a34a", "#0d9488", "#2563eb", "#4f46e5", "#9333ea", "#db2777", "#64748b"];

/** Team inbox: who a conversation is assigned to (`$assigned:<address>`). */
export const ASSIGNED_PREFIX = "$assigned:";
export const assigneeOf = (labels: string[] | undefined): string | null =>
  labels?.find((k) => k.toLowerCase().startsWith(ASSIGNED_PREFIX))?.slice(ASSIGNED_PREFIX.length) ?? null;
