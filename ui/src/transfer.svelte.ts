// Import / export of mail and printing. Files are chosen and written by Rust
// (dialogs); the UI starts jobs, shows their progress (`tern-transfer`
// events) and can cancel them. TransferPanel (mounted once in the main
// window) shows the import dialog and the jobs.
import { invoke } from "@tauri-apps/api/core";
import { listen, type UnlistenFn } from "@tauri-apps/api/event";
import { toCommandError } from "./api";

export type TransferPhase = "counting" | "running" | "waiting" | "done" | "cancelled" | "failed";

export interface TransferProgress {
  job: number;
  account: string;
  kind: "import" | "export" | "backup";
  phase: TransferPhase;
  done: number;
  total: number;
  failed: number;
  skipped: number;
  existing: number;
  file: string | null;
  message: string | null;
  errors: string[];
}

export const transfers = $state<{
  jobs: TransferProgress[];
  /** The import dialog: into which folder (null = new top-level folders). */
  importing: { account: string; mailboxId: string | null } | null;
  /** A failure to start (shown by the panel). */
  error: string | null;
}>({ jobs: [], importing: null, error: null });

export function openImport(account: string, mailboxId: string | null) {
  transfers.importing = { account, mailboxId };
}

export const finished = (p: TransferProgress) => p.phase === "done" || p.phase === "cancelled" || p.phase === "failed";

function track(job: number | null, account: string, kind: "import" | "export" | "backup", file: string | null) {
  if (job == null || transfers.jobs.some((j) => j.job === job)) return;
  transfers.jobs.push({
    job,
    account,
    kind,
    phase: "counting",
    done: 0,
    total: 0,
    failed: 0,
    skipped: 0,
    existing: 0,
    file,
    message: null,
    errors: [],
  });
}

/** Opens the file (or folder) dialog in Rust; false when cancelled there. Throws CommandError. */
export async function startImport(account: string, mailboxId: string | null, subfolders: boolean, directory: boolean): Promise<boolean> {
  const job = await invoke<number | null>("import_mail", { account, mailboxId, subfolders, directory });
  track(job, account, "import", null);
  return job != null;
}

export async function exportFolder(account: string, mailboxId: string): Promise<void> {
  try {
    const job = await invoke<number | null>("export_mailbox", { account, mailboxId });
    track(job, account, "export", null);
  } catch (e) {
    transfers.error = toCommandError(e).message;
  }
}

/** Back up a whole account into a folder the user picks (mail, contacts, calendars, files). */
export async function backupAccount(account: string): Promise<void> {
  try {
    const job = await invoke<number | null>("backup_account", { account });
    track(job, account, "backup", null);
  } catch (e) {
    transfers.error = toCommandError(e).message;
  }
}

export const cancelTransfer = (job: number): Promise<void> => invoke<void>("cancel_transfer", { job });

export function dismissTransfer(job: number) {
  transfers.jobs = transfers.jobs.filter((j) => j.job !== job);
}

export function listenTransfers(): Promise<UnlistenFn> {
  return listen<TransferProgress>("tern-transfer", (e) => {
    const p = e.payload;
    const i = transfers.jobs.findIndex((j) => j.job === p.job);
    if (i < 0) transfers.jobs.push(p);
    else transfers.jobs[i] = p;
  });
}

/** Save one message as .eml (save dialog in Rust); the file name, null when cancelled. */
export const saveEml = (account: string, emailId: string): Promise<string | null> =>
  invoke<string | null>("save_email_eml", { account, emailId });

export interface PrintRequest {
  account: string;
  threadId: string;
  /** Only these messages; omitted = the whole conversation. */
  emailIds?: string[];
  labels: { from: string; to: string; cc: string; date: string };
  /** Message id → its date as shown in the app. */
  dates: Record<string, string>;
}

/** Opens a print window with the system print dialog (Print to File = PDF). */
export const printMessages = (request: PrintRequest): Promise<void> => invoke<void>("print_messages", { request });
