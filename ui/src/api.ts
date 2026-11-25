// Typed wrappers around Tauri commands. All server and storage access goes
// through Rust; the UI only calls these.
import { invoke } from "@tauri-apps/api/core";

export interface AppInfo {
  name: string;
  version: string;
}

export interface Account {
  key: string;
  server: string;
  username: string;
  displayName: string;
  jmapAccountId: string;
  sessionUrl: string;
  apiUrl: string;
  eventSourceUrl: string;
  uploadUrl: string;
  downloadUrl: string;
  capabilities: string[];
}

export type ErrorKind =
  | "invalidInput"
  | "unauthorized"
  | "twoFactorRequired"
  | "network"
  | "notJmap"
  | "noMailAccount"
  | "server"
  | "keyring"
  | "storage"
  | "needsLogin"
  | "alreadySignedIn"
  | "notConnected"
  | "internal";

export interface CommandError {
  kind: ErrorKind;
  message: string;
}

/** Normalise anything thrown by `invoke` into a CommandError. */
export function toCommandError(e: unknown): CommandError {
  if (typeof e === "object" && e !== null && "kind" in e && "message" in e) {
    return e as CommandError;
  }
  return { kind: "internal", message: String(e) };
}

export const appInfo = (): Promise<AppInfo> => invoke<AppInfo>("app_info");

export const getAccount = (): Promise<Account | null> => invoke<Account | null>("get_account");

export const loginBasic = (server: string, username: string, password: string): Promise<Account> =>
  invoke<Account>("login_basic", { server, username, password });

export const connectAccount = (): Promise<Account> => invoke<Account>("connect_account");

export const logout = (): Promise<void> => invoke<void>("logout");

// --- Mail -------------------------------------------------------------------

export interface Mailbox {
  id: string;
  name: string;
  parentId: string | null;
  role: string | null;
  sortOrder: number;
  totalEmails: number;
  unreadEmails: number;
  totalThreads: number;
  unreadThreads: number;
}

export interface Address {
  name: string | null;
  email: string;
}

export interface EmailSummary {
  id: string;
  threadId: string;
  mailboxIds: string[];
  from: Address[];
  to: Address[];
  subject: string;
  preview: string;
  receivedAt: number;
  seen: boolean;
  flagged: boolean;
  answered: boolean;
  hasAttachment: boolean;
  threadSize: number;
}

export interface ThreadPage {
  position: number;
  total: number | null;
  items: EmailSummary[];
}

export interface Attachment {
  blobId: string;
  name: string | null;
  mimeType: string;
  size: number;
}

export interface EmailView {
  id: string;
  threadId: string;
  from: Address[];
  to: Address[];
  cc: Address[];
  replyTo: Address[];
  subject: string;
  preview: string;
  receivedAt: number;
  sentAt: number | null;
  seen: boolean;
  flagged: boolean;
  /** Sanitized, self-contained document for a sandboxed iframe. */
  bodyDocument: string;
  remoteBlocked: number;
  truncated: boolean;
  attachments: Attachment[];
}

export const listMailboxes = (): Promise<Mailbox[]> => invoke<Mailbox[]>("list_mailboxes");

export const listThreads = (mailboxId: string, position: number, limit: number): Promise<ThreadPage> =>
  invoke<ThreadPage>("list_threads", { mailboxId, position, limit });

export const getThread = (threadId: string): Promise<EmailView[]> =>
  invoke<EmailView[]>("get_thread", { threadId });

/** Resolves to the saved path, or null if the user cancelled the dialog. */
export const saveAttachment = (blobId: string, name: string | null): Promise<string | null> =>
  invoke<string | null>("save_attachment", { blobId, name });
