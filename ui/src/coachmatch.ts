// Reply coach: does the reply being written cover what the message asked? A
// question or request counts as answered when the user's own text uses its
// telling words (`Ask.keywords`, word starts, accents ignored), when it was
// quoted in the reply with an answer under it ("Answer here"), or, for a single
// question, when the reply opens with yes / no.
import type { Ask } from "./api";
import { ownText } from "./sendcheck";

const plain = (s: string) => s.toLowerCase().normalize("NFD").replace(/\p{M}/gu, "");
const words = (s: string) => plain(s).split(/[^\p{L}\p{N}]+/u).filter(Boolean);
/** A keyword matches words starting with its first six letters ("budget" ~ "budgets"). */
const stem = (w: string) => (w.length > 6 ? w.slice(0, 6) : w);

const SHORT_ANSWER = /^(yes|yep|yeah|no|nope|sure|of course|absolutely|definitely|sounds good|fine|ok|okay|done|ja|nee|prima|zeker|akkoord|klopt|natuurlijk|graag|goed|in orde|komt in orde)\b/;
const GREETING_LINE = /^\s*(hi|hello|hey|dear|morning|hallo|hoi|beste|dag|goedemorgen|goedemiddag|goedenavond)\b[^\n]{0,40}$/i;

/** The reply's words and its first real sentence, computed once per draft change. */
export interface ReplyText {
  tokens: string[];
  opening: string;
  html: string;
}

export function readReply(html: string): ReplyText {
  const text = ownText(html);
  const lines = text.split("\n").map((l) => l.trim()).filter(Boolean);
  const opening = plain(lines.find((l) => !GREETING_LINE.test(l)) ?? "");
  return { tokens: words(text), opening, html };
}

/** The ask was quoted in the reply with the user's answer right under it. */
function answeredInline(ask: Ask, html: string): boolean {
  if (!html.includes("<blockquote")) return false;
  const doc = new DOMParser().parseFromString(html, "text/html");
  const probe = plain(ask.text).slice(0, 40);
  for (const q of doc.body.querySelectorAll(":scope > blockquote")) {
    if (!plain(q.textContent ?? "").includes(probe)) continue;
    for (let n = q.nextElementSibling; n && n.tagName !== "BLOCKQUOTE"; n = n.nextElementSibling) {
      if (n.classList.contains("tern-signature")) break;
      if ((n.textContent ?? "").trim().length >= 2) return true;
    }
  }
  return false;
}

export function covered(ask: Ask, reply: ReplyText, onlyOne: boolean): boolean {
  if (answeredInline(ask, reply.html)) return true;
  if (onlyOne && ask.kind === "question" && SHORT_ANSWER.test(reply.opening)) return true;
  const keys = ask.keywords.slice(0, 4);
  if (!keys.length) return false;
  const hits = keys.filter((k) => {
    const s = stem(plain(k));
    return reply.tokens.some((t) => (s.length < 4 ? t === s : t.startsWith(s)));
  }).length;
  return hits >= (keys.length <= 2 ? 1 : 2);
}
