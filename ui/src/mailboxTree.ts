import { lang, t } from "./i18n.svelte";
import type { Mailbox } from "./api";

export interface MailboxNode {
  mailbox: Mailbox;
  depth: number;
}

const ROLE_ORDER = ["inbox", "snoozed", "drafts", "scheduled", "sent", "archive", "junk", "trash"];

function rank(m: Mailbox): number {
  const i = m.role ? ROLE_ORDER.indexOf(m.role) : -1;
  return i === -1 ? ROLE_ORDER.length : i;
}

function compare(a: Mailbox, b: Mailbox): number {
  return rank(a) - rank(b) || a.sortOrder - b.sortOrder || a.name.localeCompare(b.name);
}

/**
 * Flatten the mailbox hierarchy into display order (depth-first), role
 * mailboxes first at the top level. Orphans (unknown parent) become roots.
 */
export function flattenMailboxes(mailboxes: Mailbox[]): MailboxNode[] {
  const ids = new Set(mailboxes.map((m) => m.id));
  const children = new Map<string | null, Mailbox[]>();
  for (const m of mailboxes) {
    const parent = m.parentId && ids.has(m.parentId) ? m.parentId : null;
    const list = children.get(parent) ?? [];
    list.push(m);
    children.set(parent, list);
  }
  const out: MailboxNode[] = [];
  const placed = new Set<string>(); // guards against parent cycles from a buggy server
  const visit = (parent: string | null, depth: number) => {
    for (const m of (children.get(parent) ?? []).sort(compare)) {
      if (placed.has(m.id)) continue;
      placed.add(m.id);
      out.push({ mailbox: m, depth });
      visit(m.id, depth + 1);
    }
  };
  visit(null, 0);
  return out;
}

const ROLE_NAMES: Record<string, string> = {
  inbox: "Inbox",
  drafts: "Drafts",
  sent: "Sent",
  archive: "Archive",
  junk: "Junk",
  trash: "Trash",
  scheduled: "Scheduled",
  snoozed: "Snoozed",
};

/** A folder's name as shown: special folders (inbox, sent, …) in the user's
 * language when it isn't English; otherwise the name the server gives. */
export function mailboxName(m: { name: string; role: string | null }): string {
  const role = m.role ? ROLE_NAMES[m.role] : undefined;
  return role && lang.value !== "en" ? t(`folder:${role}`) : m.name;
}
