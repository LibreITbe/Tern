// Typed wrappers around Tauri commands. All server and storage access goes
// through Rust; the UI only calls these.
import { invoke } from "@tauri-apps/api/core";
import { listen, type UnlistenFn } from "@tauri-apps/api/event";

export interface AppInfo {
  name: string;
  version: string;
}

export type AuthMethod =
  | { type: "basic" }
  | {
      type: "oAuth";
      issuer: string;
      authorizationEndpoint: string;
      tokenEndpoint: string;
      clientId: string;
      scopes: string[];
    };

export interface Account {
  key: string;
  auth: AuthMethod;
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
  | "cancelled"
  | "rejected"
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

export type OAuthProvider = { type: "stalwart" } | { type: "oidc"; issuer: string; clientId: string };

/** Sign in through the system browser; resolves when the user has finished there. */
export const loginOauth = (server: string, provider: OAuthProvider): Promise<Account> =>
  invoke<Account>("login_oauth", { server, provider });

export const cancelLogin = (): Promise<void> => invoke<void>("cancel_login");

/** Start background sync + push for the stored account; resolves at once. */
export const startAccount = (): Promise<Account> => invoke<Account>("start_account");

export type ConnStatus =
  | { state: "stopped" }
  | { state: "connecting" }
  | { state: "online" }
  | { state: "offline"; message: string; retryInSecs: number };

export type AppEvent =
  | { type: "status"; status: ConnStatus }
  | { type: "synced"; mailboxes: boolean; emails: boolean; threads: boolean }
  | { type: "authFailed"; error: CommandError }
  | { type: "actionFailed"; message: string };

export const connectionStatus = (): Promise<ConnStatus> => invoke<ConnStatus>("connection_status");

export const onAppEvent = (handler: (e: AppEvent) => void): Promise<UnlistenFn> =>
  listen<AppEvent>("tern-event", (e) => handler(e.payload));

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
  /** Remote images are allowed for this message or its sender (and were loaded). */
  remoteAllowed: boolean;
  truncated: boolean;
  attachments: Attachment[];
}

export const listMailboxes = (): Promise<Mailbox[]> => invoke<Mailbox[]>("list_mailboxes");

export const listThreads = (mailboxId: string, position: number, limit: number): Promise<ThreadPage> =>
  invoke<ThreadPage>("list_threads", { mailboxId, position, limit });

export const getThread = (threadId: string): Promise<EmailView[]> =>
  invoke<EmailView[]>("get_thread", { threadId });

/** Allow remote images for one message, or with `sender` for everything from them. */
export const allowRemoteContent = (emailId: string, sender: string | null): Promise<void> =>
  invoke<void>("allow_remote_content", { emailId, sender });

/** Thread actions; applied locally at once and synced in the background (works offline). */
export type Action =
  | { type: "markRead"; threadIds: string[]; mailboxId: string; seen: boolean }
  | { type: "flag"; threadIds: string[]; mailboxId: string; flagged: boolean }
  | { type: "move"; threadIds: string[]; mailboxId: string; toMailboxId: string }
  | { type: "archive"; threadIds: string[]; mailboxId: string }
  | { type: "delete"; threadIds: string[]; mailboxId: string };

export const emailAction = (action: Action): Promise<void> => invoke<void>("email_action", { action });

/** Actions not yet confirmed by the server. */
export const pendingActions = (): Promise<number> => invoke<number>("pending_actions");

/** Resolves to the saved path, or null if the user cancelled the dialog. */
export const saveAttachment = (blobId: string, name: string | null): Promise<string | null> =>
  invoke<string | null>("save_attachment", { blobId, name });

// --- Writing mail -------------------------------------------------------------

export interface Identity {
  id: string;
  name: string;
  email: string;
  textSignature: string;
  htmlSignature: string;
}

export interface DraftAttachment {
  id: string;
  name: string;
  mimeType: string;
  size: number;
  blobId: string | null;
}

export interface Draft {
  id: string;
  identityId: string | null;
  to: Address[];
  cc: Address[];
  bcc: Address[];
  subject: string;
  /** Sanitized HTML; inline images as data: URLs. */
  html: string;
  inReplyTo: string[];
  references: string[];
  attachments: DraftAttachment[];
  serverEmailId: string | null;
  updatedAt: number;
}

export type ComposeKind = "reply" | "replyAll" | "forward";

export interface ComposeContext {
  to: Address[];
  cc: Address[];
  subject: string;
  quotedHtml: string;
  originalFrom: Address[];
  originalTo: Address[];
  originalDate: number;
  originalSubject: string;
  inReplyTo: string[];
  references: string[];
  attachments: DraftAttachment[];
}

export interface NewDraft {
  draft: Draft;
  context: ComposeContext | null;
}

export const listIdentities = (): Promise<Identity[]> => invoke<Identity[]>("list_identities");

export const newDraft = (kind?: ComposeKind, emailId?: string, threadId?: string): Promise<NewDraft> =>
  invoke<NewDraft>("new_draft", { kind: kind ?? null, emailId: emailId ?? null, threadId: threadId ?? null });

export const saveDraft = (draft: Draft): Promise<Draft> => invoke<Draft>("save_draft", { draft });
export const listDrafts = (): Promise<Draft[]> => invoke<Draft[]>("list_drafts");
export const getDraft = (id: string): Promise<Draft | null> => invoke<Draft | null>("get_draft", { id });
export const discardDraft = (id: string): Promise<void> => invoke<void>("discard_draft", { id });
export const sendDraft = (id: string): Promise<void> => invoke<void>("send_draft", { id });

export const editServerDraft = (emailId: string, threadId: string): Promise<Draft> =>
  invoke<Draft>("edit_server_draft", { emailId, threadId });

export const addAttachments = (draftId: string): Promise<DraftAttachment[]> =>
  invoke<DraftAttachment[]>("add_attachments", { draftId });

export const addAttachmentBytes = (draftId: string, name: string, data: Uint8Array): Promise<DraftAttachment> =>
  invoke<DraftAttachment>("add_attachment_bytes", { draftId, name, data: Array.from(data) });

export const removeAttachment = (draftId: string, attachmentId: string): Promise<void> =>
  invoke<void>("remove_attachment", { draftId, attachmentId });

export const pickInlineImage = (): Promise<string | null> => invoke<string | null>("pick_inline_image");

export const imageDataUrl = (data: Uint8Array): Promise<string> =>
  invoke<string>("image_data_url", { data: Array.from(data) });

export const parseAddresses = (input: string): Promise<Address[]> =>
  invoke<Address[]>("parse_addresses", { input });

/** Sanitize pasted/dropped HTML: structure only, no inline styles. */
export const cleanPaste = (html: string): Promise<string> => invoke<string>("clean_paste", { html });

/** Sanitize HTML before it enters the editor. */
export const cleanHtml = (html: string): Promise<string> => invoke<string>("clean_html", { html });

// --- Search -------------------------------------------------------------------

export interface SearchResult {
  items: EmailSummary[];
  total: number | null;
  /** Answered from the local cache (offline, or the server search failed). */
  offline: boolean;
}

/** Search mail; `mailboxId` null = all folders. */
export const searchMail = (query: string, mailboxId: string | null, position: number, limit: number): Promise<SearchResult> =>
  invoke<SearchResult>("search_mail", { query, mailboxId, position, limit });

// --- Settings -------------------------------------------------------------------

export interface Settings {
  theme: "system" | "light" | "dark";
  accent: string;
  density: "comfortable" | "compact";
  previewLines: number;
  markRead: "immediately" | "afterDelay" | "manually";
  markReadDelay: number;
  defaultIdentity: string | null;
  replyPosition: "above" | "below";
  includeQuote: boolean;
}

export const ACCENTS = ["#4f46e5", "#2563eb", "#0d9488", "#16a34a", "#e11d48", "#d97706"];

export const getSettings = (): Promise<Settings> => invoke<Settings>("get_settings");
export const saveSettings = (settings: Settings): Promise<Settings> => invoke<Settings>("save_settings", { settings });
export const setSignature = (identityId: string, html: string): Promise<void> =>
  invoke<void>("set_signature", { identityId, html });
export const allowedSenders = (): Promise<string[]> => invoke<string[]>("allowed_senders");
export const removeAllowedSender = (sender: string): Promise<void> => invoke<void>("remove_allowed_sender", { sender });
export const resetCache = (): Promise<void> => invoke<void>("reset_cache");
