// The meeting companion's notes pad: plain text in, a summary and tasks out.
//   - "[ ] Send the quote @Eva"  → an action item for Eva (an attendee, matched by
//     first name, full name or the start of the address); without @ it's yours
//   - "[x] …"                    → an action item already done
//   - any other line             → a note (a leading "- " or "* " is dropped)
import type { MeetingAttendee } from "./api";

export interface Action {
  text: string;
  /** The attendee it's for; null = you. */
  owner: MeetingAttendee | null;
  /** "@Someone" who isn't an attendee. */
  ownerName: string | null;
  done: boolean;
}
export interface ParsedNotes {
  notes: string[];
  actions: Action[];
}

const ACTION = /^\s*(?:[-*]\s*)?\[( |x|X)?\]\s*(.*)$/;
const MENTION = /(^|\s)@([\p{L}\p{N}._-]+)/u;

/** First name, as written in mail ("Eva Smit" → "Eva"; "eva.smit@x" → "eva"). */
export const firstName = (a: MeetingAttendee) => (a.name.trim().split(/\s+/)[0] || a.email.split(/[.@_-]/)[0]).trim();

function findAttendee(name: string, attendees: MeetingAttendee[]): MeetingAttendee | null {
  const n = name.toLowerCase();
  return (
    attendees.find((a) => firstName(a).toLowerCase() === n) ??
    attendees.find((a) => a.name.toLowerCase().replace(/\s+/g, "") === n) ??
    attendees.find((a) => a.email.toLowerCase().startsWith(n)) ??
    null
  );
}

export function parseNotes(text: string, attendees: MeetingAttendee[]): ParsedNotes {
  const out: ParsedNotes = { notes: [], actions: [] };
  for (const raw of text.split("\n")) {
    const line = raw.trim();
    if (!line) continue;
    const m = ACTION.exec(line);
    if (!m) {
      out.notes.push(line.replace(/^[-*•]\s+/, ""));
      continue;
    }
    let body = m[2].trim();
    if (!body) continue;
    const mention = MENTION.exec(body);
    let owner: MeetingAttendee | null = null;
    let ownerName: string | null = null;
    if (mention) {
      const who = findAttendee(mention[2], attendees);
      if (who && !who.me) owner = who;
      else if (!who) ownerName = mention[2];
      body = body.replace(mention[0], mention[1]).replace(/\s{2,}/g, " ").trim();
    }
    out.actions.push({ text: body, owner, ownerName, done: (m[1] ?? " ").toLowerCase() === "x" });
  }
  return out;
}

const esc = (s: string) => s.replaceAll("&", "&amp;").replaceAll("<", "&lt;").replaceAll(">", "&gt;");

/** The summary mail's body (HTML for the composer, sanitized again in Rust). */
export function summaryHtml(
  parsed: ParsedNotes,
  words: { intro: string; notes: string; actions: string; you: string; done: string; thanks: string },
): string {
  const parts = [`<p>${esc(words.intro)}</p>`];
  if (parsed.notes.length) parts.push(`<p><b>${esc(words.notes)}</b></p><ul>${parsed.notes.map((n) => `<li>${esc(n)}</li>`).join("")}</ul>`);
  if (parsed.actions.length) {
    const who = (a: Action) => (a.owner ? a.owner.name || a.owner.email : a.ownerName ?? words.you);
    const items = parsed.actions.map((a) => `<li><b>${esc(who(a))}</b>: ${esc(a.text)}${a.done ? ` (${esc(words.done)})` : ""}</li>`);
    parts.push(`<p><b>${esc(words.actions)}</b></p><ul>${items.join("")}</ul>`);
  }
  parts.push(`<p>${esc(words.thanks)}</p>`);
  return parts.join("");
}
