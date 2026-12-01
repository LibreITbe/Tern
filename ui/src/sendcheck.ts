// Checks before sending (Composer): a mentioned attachment that isn't there, and
// a greeting to someone who isn't among the recipients. Only the text the user
// wrote counts: quotes, the signature and a forwarded message are left out.
import type { Address } from "./api";

export type SendWarning =
  | { kind: "attachment" }
  | { kind: "name"; name: string }
  | { kind: "asks"; asks: string[] }
  /** A likely typo in an address ("gmial.com"), from Rust `check_addresses`. */
  | { kind: "typo"; address: string; fix: string }
  /** Reply all to many people. */
  | { kind: "big"; count: number }
  /** People outside your organisation in a conversation that was internal so far. */
  | { kind: "external"; addresses: string[] };

/** Replying to all of this many people (To + Cc) asks first. */
export const BIG_REPLY_ALL = 10;

/** Mail services everyone uses: their domain says nothing about an organisation. */
const SHARED_DOMAIN =
  /^(gmail|googlemail|outlook|hotmail|live|msn|yahoo|icloud|me|mac|proton|protonmail|pm|gmx|web|aol|mail|zoho|telenet|skynet|proximus|scarlet|ziggo|kpnmail|planet|home|xs4all|orange|free|laposte|tutanota|tuta|fastmail|hey)\./;

const domainOf = (address: string) => address.trim().toLowerCase().split("@").pop() ?? "";

/** Recipients outside your organisation (the domains of your sending addresses,
 * not shared mail services) when everyone in the conversation so far was inside it. */
export function outsiders(recipients: Address[], conversation: Address[], own: string[]): string[] {
  const ours = new Set(own.map(domainOf).filter((d) => d && !SHARED_DOMAIN.test(d)));
  if (!ours.size || !conversation.length) return [];
  if (!conversation.every((a) => ours.has(domainOf(a.email)))) return [];
  return [...new Set(recipients.map((r) => r.email.trim().toLowerCase()).filter((e) => !ours.has(domainOf(e))))];
}

const ATTACHMENT =
  /\b(attach(ed|ment|ments|ing)?|enclosed|bijlagen?|bijgevoegd|meegestuurd|toegevoegd als bijlage|anbei|im anhang|ci-joint|en pièce jointe)\b/i;
const GREETING = /^\s*(hi|hello|hey|dear|morning|good (?:morning|afternoon|evening)|hallo|hoi|beste|dag|goedemorgen|goedemiddag|goedenavond|lieve)[,\s]+(\p{L}[\p{L}'’-]*)/u;
/** Greetings to a group, not a person. */
const GROUP = new Set(["all", "everyone", "everybody", "team", "there", "folks", "guys", "allemaal", "iedereen", "allen", "collega", "collega's", "collegas", "sir", "madam", "heer", "mevrouw", "klant", "i", "ik", "we", "wij", "just", "thanks", "bedankt", "even", "nogmaals"]);

/** The user's own words of an HTML draft, as text. */
export function ownText(html: string): string {
  const doc = new DOMParser().parseFromString(html, "text/html");
  doc.querySelectorAll("blockquote, .tern-signature").forEach((e) => e.remove());
  // Block elements end lines (innerText isn't available in an inert document).
  doc.querySelectorAll("p, div, br, li, h1, h2, h3, tr").forEach((e) => e.append("\n"));
  const text = doc.body.textContent ?? "";
  // A forwarded message starts with a dashed header line; replies "On … wrote:".
  const cut = text.search(/^-{5,}.*-{5,}\s*$/m);
  return cut >= 0 ? text.slice(0, cut) : text;
}

export function checkBeforeSend(html: string, subject: string, attachments: number, recipients: Address[]): SendWarning[] {
  const warnings: SendWarning[] = [];
  const text = ownText(html);
  if (attachments === 0 && (ATTACHMENT.test(text) || ATTACHMENT.test(subject))) warnings.push({ kind: "attachment" });
  const firstLine = text.split("\n").find((l) => l.trim()) ?? "";
  // The greeting in any case; the name must start with a capital ("Hoi, hoe gaat
  // het" greets nobody). The lower-cased line keeps the offsets.
  const m = firstLine.toLowerCase().match(GREETING);
  const name = m ? firstLine.slice(m.index! + m[0].length - m[2].length, m.index! + m[0].length) : undefined;
  if (name && /^\p{Lu}/u.test(name) && recipients.length && !GROUP.has(name.toLowerCase())) {
    const n = name.toLowerCase().normalize("NFD").replace(/\p{M}/gu, "");
    const plain = (s: string) => s.toLowerCase().normalize("NFD").replace(/\p{M}/gu, "");
    const known = recipients.some((r) => {
      const words = plain(r.name ?? "").split(/[\s.,'’-]+/);
      const local = plain(r.email.split("@")[0]);
      const parts = n.split(/['’-]/).filter(Boolean);
      return parts.every((p) => words.includes(p)) || parts.every((p) => local.split(/[._+-]/).includes(p)) || local.startsWith(parts[0] ?? n);
    });
    if (!known) warnings.push({ kind: "name", name });
  }
  return warnings;
}
