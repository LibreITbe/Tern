// Dutch names for special folders (see mailboxTree.ts mailboxName). Keyed
// "folder:…" so they don't clash with the same words used as actions.
export default {
  "folder:Inbox": "Inbox",
  "folder:Drafts": "Concepten",
  "folder:Sent": "Verzonden",
  "folder:Archive": "Archief",
  "folder:Junk": "Ongewenst",
  "folder:Trash": "Prullenbak",
  "folder:Scheduled": "Gepland",
  "folder:Snoozed": "Uitgesteld",
} satisfies Record<string, string>;
