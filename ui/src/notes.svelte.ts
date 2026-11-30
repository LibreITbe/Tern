// Private notes on conversations, for every own account (Rust keeps them and
// syncs them through Files). Reloaded when a note changes, here or elsewhere.
import { listNotes, onAppEvent, saveNote, type NoteRow } from "./api";

export const notes = $state<{ rows: NoteRow[]; loaded: boolean }>({ rows: [], loaded: false });

let pending: ReturnType<typeof setTimeout> | null = null;
export function reloadNotes() {
  if (pending) clearTimeout(pending);
  pending = setTimeout(() => {
    pending = null;
    listNotes(null)
      .then((rows) => {
        notes.rows = rows;
        notes.loaded = true;
      })
      .catch(() => {});
  }, 150);
}

let started = false;
/** Load once and follow changes (called by the views that show notes). */
export function startNotes() {
  if (started) return;
  started = true;
  reloadNotes();
  void onAppEvent((e) => {
    if (e.type === "notesChanged" || e.type === "accountsChanged") reloadNotes();
  });
}

/** Notes on conversations (meeting notes, keyed `event:…`, live on the meeting page). */
export const conversationNotes = () => notes.rows.filter((n) => !n.threadId.startsWith("event:"));

export const noteFor = (account: string, threadId: string) => notes.rows.find((n) => n.account === account && n.threadId === threadId);

export async function setNote(account: string, threadId: string, text: string, subject: string, emailId: string) {
  await saveNote(account, threadId, text, subject, emailId);
  reloadNotes();
}
