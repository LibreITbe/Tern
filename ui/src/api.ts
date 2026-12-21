// Typed wrappers around Tauri commands. All server and storage access goes
// through Rust; the UI only calls these.
import { t } from "./i18n.svelte";
import { invoke } from "@tauri-apps/api/core";
import { emitTo, listen, type UnlistenFn } from "@tauri-apps/api/event";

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
  /** Someone else's mail shared with this account's user (mail only). */
  sharedFrom?: string | null;
}

export const SHARE_CAPABILITY = "urn:ietf:params:jmap:mail:share";

export type ShareAccess = "read" | "organize";

export interface Share {
  principalId: string;
  name: string;
  access: ShareAccess;
}

/** What is shared: a mail folder or a calendar. */
export type ShareKind = "mailbox" | "calendar";

export const listShares = (account: string, kind: ShareKind, id: string): Promise<Share[]> =>
  invoke<Share[]>("list_shares", { account, kind, mailboxId: id });

export const shareFolder = (account: string, kind: ShareKind, id: string, email: string, access: ShareAccess): Promise<Share[]> =>
  invoke<Share[]>("share_folder", { account, kind, mailboxId: id, email, access });

/** Change someone's access, or stop sharing (null). */
export const setShare = (account: string, kind: ShareKind, id: string, principalId: string, access: ShareAccess | null): Promise<Share[]> =>
  invoke<Share[]>("set_share", { account, kind, mailboxId: id, principalId, access });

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
  | "notConnected"
  | "cancelled"
  | "rejected"
  | "pgpLocked"
  | "internal";

export interface CommandError {
  kind: ErrorKind;
  message: string;
}

/** Normalise anything thrown by `invoke` into a CommandError. */
export function toCommandError(e: unknown): CommandError {
  if (typeof e === "object" && e !== null && "kind" in e && "message" in e) {
    const err = e as CommandError;
    return { ...err, message: translateMessage(err.message) };
  }
  return { kind: "internal", message: String(e) };
}

/** Messages from Rust are English; translate them whole, or as "part: part". */
export function translateMessage(m: string): string {
  const whole = t(m);
  if (whole !== m) return whole;
  return m
    .split(": ")
    .map((part) => t(part))
    .join(": ");
}

export const appInfo = (): Promise<AppInfo> => invoke<AppInfo>("app_info");

/** Linux AppImage desktop integration (applications menu, window icon, mail links). */
export interface IntegrationStatus {
  appimage: boolean;
  integrated: boolean;
}
/** Integrated title bar: window actions (Rust; the webview has no window permissions). */
export type WindowButton = "minimize" | "maximize" | "close";
export const windowMinimize = (): Promise<void> => invoke<void>("window_minimize");
export const windowToggleMaximize = (): Promise<void> => invoke<void>("window_toggle_maximize");
export const windowClose = (): Promise<void> => invoke<void>("window_close");
export const windowDrag = (): Promise<void> => invoke<void>("window_drag");
export const windowFrame = (): Promise<{ maximized: boolean; rounded: boolean; mica: boolean }> =>
  invoke<{ maximized: boolean; rounded: boolean; mica: boolean }>("window_frame");
/** Why Mica shows or not: unsupported | off | system | look | restart | active | "error: …". */
export const micaStatus = (): Promise<string> => invoke<string>("mica_status");
/** The desktop's accent colour (`#rrggbb`), for the "Automatic" accent. */
export const systemAccent = (): Promise<string | null> => invoke<string | null>("system_accent");
export const titleBarLayout = (): Promise<{ left: WindowButton[]; right: WindowButton[] }> =>
  invoke<{ left: WindowButton[]; right: WindowButton[] }>("title_bar_layout");

/** Mail › Clean up: who fills the Inbox (counted on the server). */
export interface SenderRow {
  account: string;
  email: string;
  name: string | null;
  count: number;
  unread: number;
  newestAt: number;
  newestId: string;
  /** Their newest message has an unsubscribe link. */
  list: boolean;
}
export interface CleanupList {
  senders: SenderRow[];
  scanned: number;
  offline: string[];
}
export const inboxSenders = (account: string | null = null): Promise<CleanupList> => invoke<CleanupList>("inbox_senders", { account });
export const clearSender = (account: string, address: string, del: boolean): Promise<number> =>
  invoke<number>("clear_sender", { account, address, delete: del });
/** Clean up › Biggest messages. */
export interface BigAttachment {
  name: string | null;
  mimeType: string;
  size: number;
}
export interface BigRow {
  account: string;
  id: string;
  threadId: string;
  subject: string;
  fromName: string | null;
  fromEmail: string;
  receivedAt: number;
  size: number;
  mailboxIds: string[];
  attachments: BigAttachment[];
}
export interface LargeList {
  mail: BigRow[];
  offline: string[];
}
export const largestMail = (account: string | null = null): Promise<LargeList> => invoke<LargeList>("largest_mail", { account });
/** To Trash, or for good when already there; returns how many went for good. */
export const removeLarge = (account: string, items: { id: string; mailboxId: string }[]): Promise<number> =>
  invoke<number>("remove_large", { account, items });
export const unsubscribeSender = (account: string, address: string): Promise<"unsubscribed" | "pageOpened"> =>
  invoke<"unsubscribed" | "pageOpened">("unsubscribe_sender", { account, address });

/** Settings › Accounts › App passwords (Stalwart; the user's own). */
export interface AppPassword {
  id: string;
  description: string;
  createdAt: string | null;
  expiresAt: string | null;
}
/** Settings › Accounts › Sign-in and security (Stalwart, the user's own). */
export interface OAuthGrant {
  id: string;
  clientName: string;
  clientId: string;
  clientKind: string;
  createdAt: string | null;
  lastUsedAt: string | null;
  remoteIp: string | null;
}
export interface Passkey {
  id: string;
  description: string;
  createdAt: string | null;
}
export interface Security {
  twoFactor: boolean | null;
  grants: OAuthGrant[];
  passkeys: Passkey[];
  ownClientId: string | null;
  signsInWithPassword: boolean;
  manageUrl: string;
}
/** A deleted item the server still keeps (Stalwart Enterprise). */
export interface ArchivedItem {
  id: string;
  kind: string;
  title: string;
  from: string | null;
  date: string | null;
  size: number | null;
  archivedAt: string | null;
  archivedUntil: string | null;
  restoring: boolean;
}
export type Archive = "unavailable" | { items: ArchivedItem[] };
export const archivedItems = (account: string): Promise<Archive> => invoke<Archive>("archived_items", { account });
export const restoreArchived = (account: string, id: string): Promise<void> => invoke<void>("restore_archived", { account, id });

export const securityOverview = (account: string): Promise<Security> => invoke<Security>("security_overview", { account });
/** True when Tern's own stored password was updated too (it signs in with it). */
export const changePassword = (account: string, current: string, next: string): Promise<boolean> =>
  invoke<boolean>("change_password", { account, current, new: next });
export const revokeGrant = (account: string, id: string): Promise<void> => invoke<void>("revoke_grant", { account, id });
export const deletePasskey = (account: string, id: string): Promise<void> => invoke<void>("delete_passkey", { account, id });

export const listAppPasswords = (account: string): Promise<AppPassword[]> => invoke<AppPassword[]>("list_app_passwords", { account });
/** The secret is returned once, to show the user. */
export const createAppPassword = (account: string, description: string): Promise<{ id: string; secret: string }> =>
  invoke<{ id: string; secret: string }>("create_app_password", { account, description });
export const deleteAppPassword = (account: string, id: string): Promise<void> => invoke<void>("delete_app_password", { account, id });

/** Calendar quick add: "lunch with Carol friday 12:30" (English and Dutch, parsed in Rust). */
export interface QuickEvent {
  title: string;
  /** Local "YYYY-MM-DDTHH:MM:SS". */
  start: string;
  end: string;
  allDay: boolean;
  location: string | null;
}
/** Spaces (`tern_core::Space`): a client or project, by its domains and addresses. */
export interface SpaceFolder {
  account: string;
  id: string;
  name: string;
}
export interface Space {
  id: string;
  name: string;
  /** `#rrggbb` or "". */
  color: string;
  domains: string[];
  addresses: string[];
  folder: SpaceFolder | null;
  /** Unix seconds. */
  created: number;
  /** Keep in touch: Today reminds after this many days without mail (0 = off). */
  cadenceDays?: number;
}
/** Keep in touch with one person (`Settings::keep_in_touch`). */
export interface KeepInTouch {
  email: string;
  name: string | null;
  days: number;
}
export interface SpaceOverview {
  threads: Row[];
  total: number;
  thisYear: number;
  last: number | null;
  waiting: Row[];
  meetings: OccurrenceRow[];
  contacts: ContactRow[];
}
export interface SpaceSuggestion {
  domain: string;
  name: string | null;
  conversations: number;
  people: number;
}
export const spaceOverview = (space: Space): Promise<SpaceOverview> => invoke<SpaceOverview>("space_overview", { space });
export const spaceSuggestions = (existing: Space[]): Promise<SpaceSuggestion[]> => invoke<SpaceSuggestion[]>("space_suggestions", { existing });

/** Flock (`tern_store::Flock`): everyone you mail with in a period. */
export interface FlockPerson {
  email: string;
  name: string | null;
  conversations: number;
  previous: number;
  received: number;
  sent: number;
  last: number;
}
export interface FlockLink {
  a: string;
  b: string;
  weight: number;
}
export interface Flock {
  people: FlockPerson[];
  links: FlockLink[];
}
/** With a space: only the conversations that involve its people. */
export const flock = (from: number, until: number, space: Space | null = null): Promise<Flock> => invoke<Flock>("flock", { from, until, space });

/** A space's Pulse (`tern_store::SpacePulse`). Reply times in minutes. */
export interface SpacePulse {
  weeks: { start: number; received: number; sent: number }[];
  conversationsNow: number;
  conversationsBefore: number;
  youReply: number | null;
  youReplyBefore: number | null;
  theyReply: number | null;
  theyReplyBefore: number | null;
  last: number | null;
  /** When their messages came in (last 182 days, newest first). */
  theirs: number[];
}
export const spacePulse = (space: Space): Promise<SpacePulse> => invoke<SpacePulse>("space_pulse", { space });

/** A promise in mail with a space ("I'll send it Friday"). */
export interface SpacePromise {
  account: string;
  emailId: string;
  threadId: string;
  subject: string;
  at: number;
  mine: boolean;
  from: Address | null;
  text: string;
  due: number | null;
  /** The promiser wrote again in the conversation afterwards (unix seconds). */
  followed: number | null;
}
/** Promises in all your mail (last 60 days), Today's promise keeper. */
export const allPromises = (): Promise<SpacePromise[]> => invoke<SpacePromise[]>("promises");

/** A space or person you wanted to keep in touch with, now due. */
export interface TouchDue {
  id: string;
  isSpace: boolean;
  name: string;
  email: string | null;
  days: number;
  /** Days since the last mail (null: none on this device). */
  sinceDays: number | null;
  last: Row | null;
}
export const keepInTouchDue = (): Promise<TouchDue[]> => invoke<TouchDue[]>("keep_in_touch");

/** The digest of a long conversation (`tern_calendar::Digest`). */
export interface DigestLine {
  emailId: string;
  at: number;
  /** "" = you. */
  who: string;
  mine: boolean;
  text: string;
  due: number | null;
  followed: number | null;
}
export interface Digest {
  questions: DigestLine[];
  promises: DigestLine[];
  dates: DigestLine[];
  joined: { name: string | null; email: string; at: number }[];
  unreadTexts: number;
}
export const threadDigest = (account: string, threadId: string): Promise<Digest> => invoke<Digest>("thread_digest", { account, threadId });

/** Week in review (`src-tauri/src/spaces.rs`). */
export interface WeekReview {
  from: number;
  until: number;
  mail: { received: number; receivedPeople: number; sent: number; replyMinutes: number | null; usualReplyMinutes: number | null; usualSent: number };
  spaces: { id: string; received: number; sent: number }[];
  meetingsWithoutFollowUp: OccurrenceRow[];
  meetings: number;
  waiting: Row[];
}
/** Welcome back (`spaces::catch_up`): one conversation and why it's in its group. */
export interface CatchItem {
  row: Row;
  bucket: "needs" | "solved" | "fyi";
  reason: "question" | "onlyYou" | "youReplied" | "sorted" | "answeredBy" | "notYou" | "group" | "newsletters" | "notifications";
  detail: string | null;
  newMessages: number;
}
export interface CatchUp {
  since: number;
  needs: CatchItem[];
  solved: CatchItem[];
  fyi: CatchItem[];
  meetings: OccurrenceRow[];
}
/** The inbox radar (`spaces::radar`): one thing that needs you, scored. */
export type RadarKind = "question" | "forYou" | "noReply" | "myPromise" | "theirPromise" | "invite";
export interface Blip {
  kind: RadarKind;
  /** 0.05..1, 1 = the centre (now). */
  urgency: number;
  vip: boolean;
  /** Marked Reply later. */
  parked: boolean;
  at: number;
  /** A promise's date, an invitation's start, a follow-up's return. */
  due: number | null;
  /** The question or the promise. */
  detail: string | null;
  who: Address | null;
  subject: string;
  row: Row | null;
  promise: SpacePromise | null;
  meeting: OccurrenceRow | null;
}
/** Reply coach (`tern_calendar::find_asks`): something the message you answer asks of you. */
export interface Ask {
  kind: "question" | "request";
  text: string;
  /** Telling words (lower case): a reply using them probably covers it. */
  keywords: string[];
}
/** Smart reply drafts: what the open message asks, and whether it is written in Dutch. */
export const messageAsks = (account: string, emailId: string, threadId: string, dutch: boolean): Promise<{ asks: Ask[]; dutch: boolean }> =>
  invoke<{ asks: Ask[]; dutch: boolean }>("message_asks", { account, emailId, threadId, dutch });
export const replyAsks = (html: string, subject: string): Promise<Ask[]> => invoke<Ask[]>("reply_asks", { html, subject });
export const radar = (): Promise<Blip[]> => invoke<Blip[]>("radar");
export const catchUp = (since: number): Promise<CatchUp> => invoke<CatchUp>("catch_up", { since });
export const weekReview = (weeksBack: number): Promise<WeekReview> => invoke<WeekReview>("week_review", { weeksBack });
/** An agreement in mail with a space ("as agreed, the price is …"). */
export interface SpaceAgreement {
  account: string;
  emailId: string;
  threadId: string;
  subject: string;
  at: number;
  mine: boolean;
  from: Address | null;
  text: string;
}
export const spaceAgreements = (space: Space): Promise<SpaceAgreement[]> => invoke<SpaceAgreement[]>("space_agreements", { space });

/** Snoozed mail waking up or scheduled mail going out (Today's "Back today"; online). */
export interface ComingBackRow {
  account: string;
  emailId: string;
  threadId: string;
  subject: string;
  from: Address[];
  to: Address[];
  at: number;
  kind: "snoozed" | "scheduled";
}
export const comingBack = (from: number, until: number): Promise<ComingBackRow[]> => invoke<ComingBackRow[]>("coming_back", { from, until });

export const spacePromises = (space: Space): Promise<SpacePromise[]> => invoke<SpacePromise[]>("space_promises", { space });

export interface HandoverDocument {
  account: string;
  blobId: string;
  name: string;
  size: number;
}
export interface HandoverResult {
  folder: string;
  written: number;
  failed: number;
}
/** Null: the folder dialog was cancelled. */
export const spaceHandover = (space: Space, summary: string, emails: [string, string][], documents: HandoverDocument[]): Promise<HandoverResult | null> =>
  invoke<HandoverResult | null>("space_handover", { space, summary, emails, documents });

/** The meeting companion (`src-tauri/src/meetings.rs`): the people in a meeting. */
export interface MeetingAttendee {
  name: string;
  email: string;
  status: ParticipationStatus | null;
  organizer: boolean;
  me: boolean;
  contact: ContactRow | null;
  spaces: string[];
  last: number | null;
  conversations: number;
  waiting: Row[];
}
export interface MeetingContext {
  attendees: MeetingAttendee[];
  conversations: Row[];
}
export const meetingContext = (account: string, eventId: string): Promise<MeetingContext> =>
  invoke<MeetingContext>("meeting_context", { account, eventId });
/** The private note of a meeting (or one occurrence of a repeating one), kept with conversation notes. */
export const meetingNoteKey = (r: { eventId: string; recurrenceId: string | null }) => `event:${r.eventId}${r.recurrenceId ? "@" + r.recurrenceId : ""}`;

/** Today's nudges (cache only): see `tern_store::Nudges`. */
export interface FrequentSender {
  name: string | null;
  email: string;
  count: number;
  latest: Row;
}
export interface Nudges {
  waiting: Row[];
  frequent: FrequentSender[];
}
export const nudges = (): Promise<Nudges> => invoke<Nudges>("nudges");

/** Plain words in the search box as search operators (`null`: search as typed). */
export const interpretSearch = (text: string): Promise<string | null> => invoke<string | null>("interpret_search", { text });
export const parseQuickEvent = (text: string): Promise<QuickEvent> => invoke<QuickEvent>("parse_quick_event", { text });

/** The next 09:00 (weekdays) in the recipient's timezone, from their last email; null if unknown. */
export const theirMorning = (account: string, address: string): Promise<{ at: number; offsetMinutes: number } | null> =>
  invoke<{ at: number; offsetMinutes: number } | null>("their_morning", { account, address });

/** Statistics module (from the cache; nothing leaves the computer). */
export interface MailStats {
  weeks: { start: number; received: number; sent: number }[];
  hours: number[];
  weekdays: number[];
  topSenders: { name: string | null; email: string; count: number }[];
  received30: number;
  sent30: number;
  replyMinutes: number | null;
  replies: number;
  since: number | null;
}
export const mailStats = (): Promise<MailStats> => invoke<MailStats>("mail_stats");

export const desktopIntegration = (): Promise<IntegrationStatus> => invoke<IntegrationStatus>("desktop_integration");
export const integrateDesktop = (add: boolean): Promise<IntegrationStatus> => invoke<IntegrationStatus>("integrate_desktop", { add });

/** An account as listed in the sidebar: its data plus its colour. */
export interface AccountInfo extends Account {
  color: string;
}

export const listAccounts = (): Promise<AccountInfo[]> => invoke<AccountInfo[]>("list_accounts");
export const setAccountColor = (account: string, color: string): Promise<void> =>
  invoke<void>("set_account_color", { account, color });
export const setAccountOrder = (accounts: string[]): Promise<void> => invoke<void>("set_account_order", { accounts });

export const loginBasic = (server: string, username: string, password: string): Promise<Account> =>
  invoke<Account>("login_basic", { server, username, password });

/** The JMAP server found for an email address; nothing secret is sent while looking. */
export type FoundServer = {
  server: string;
  host: string;
  via: "pacc" | "domain" | "autoconfig" | "autodiscover" | "guess";
  /** Sign-in methods the domain announces (PACC), when it does. */
  signIn: { password: boolean; oauth: boolean } | null;
};
export const discoverServer = (email: string): Promise<FoundServer | null> =>
  invoke<FoundServer | null>("discover_server", { email });

export type OAuthProvider = { type: "stalwart" } | { type: "oidc"; issuer: string; clientId: string };

/** Sign in through the system browser; resolves when the user has finished there. */
export const loginOauth = (server: string, provider: OAuthProvider): Promise<Account> =>
  invoke<Account>("login_oauth", { server, provider });

export const cancelLogin = (): Promise<void> => invoke<void>("cancel_login");

/** Start background sync + push for all accounts; resolves at once. */
export const startAccounts = (): Promise<AccountInfo[]> => invoke<AccountInfo[]>("start_accounts");

export type ConnStatus =
  | { state: "stopped" }
  | { state: "connecting" }
  | { state: "online" }
  | { state: "offline"; message: string; retryInSecs: number };

export type AppEvent =
  | { type: "status"; account: string; status: ConnStatus }
  | {
      type: "synced";
      account: string;
      mailboxes: boolean;
      emails: boolean;
      threads: boolean;
      contacts: boolean;
      files: boolean;
      calendars: boolean;
      /** Sending identities / signatures changed on the server. */
      identities: boolean;
    }
  | { type: "authFailed"; account: string; error: CommandError }
  | { type: "actionFailed"; account: string; message: string }
  | { type: "accountsChanged" }
  /** New Gravatar pictures were fetched. */
  | { type: "avatarsChanged" }
  /** Cached bodies showed these emails' senders verified (email id → From domain). */
  | { type: "brandsKnown"; account: string; brands: Record<string, string> }
  /** The attachments view's cache of this account was refreshed. */
  | { type: "attachmentsChanged"; account: string }
  /** Preferences were taken from another device (settings sync): reload them. */
  | { type: "settingsChanged" }
  /** Conversation notes of this account changed (here or from another device). */
  | { type: "notesChanged"; account: string }
  /** The invoice collector filed invoices in Files. */
  | { type: "invoicesFiled"; account: string; count: number }
  /** New order, parcel or booking data was found (Orders view). */
  | { type: "ordersChanged"; account: string };

export const connectionStatuses = (): Promise<Record<string, ConnStatus>> =>
  invoke<Record<string, ConnStatus>>("connection_statuses");

export const onAppEvent = (handler: (e: AppEvent) => void): Promise<UnlistenFn> =>
  listen<AppEvent>("tern-event", (e) => handler(e.payload));

export const logout = (account: string): Promise<void> =>
  invoke<void>("logout", { account });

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
  /** `myRights`; null when not known (cached before rights were stored). */
  rights: MailboxRights | null;
}

export interface MailboxRights {
  maySetSeen: boolean;
  mayCreateChild: boolean;
  mayRename: boolean;
  mayDelete: boolean;
}

/** New folder below `parent` (null = top level); resolves with its id. Online only. */
export const createMailbox = (account: string, parent: string | null, name: string): Promise<string> =>
  invoke<string>("create_mailbox", { account, parent, name });
export const renameMailbox = (account: string, mailboxId: string, name: string): Promise<void> =>
  invoke<void>("rename_mailbox", { account, mailboxId, name });
/** Deletes the folder, its subfolders and the mail in them. Online only. */
export const deleteMailbox = (account: string, mailboxId: string): Promise<void> =>
  invoke<void>("delete_mailbox", { account, mailboxId });
export const markMailboxRead = (account: string, mailboxId: string): Promise<void> =>
  invoke<void>("mark_mailbox_read", { account, mailboxId });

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
  /** Sent mail that came back because nobody replied ($followup). */
  followUp?: boolean;
  /** A follow-up reminder waits until then (unix seconds). */
  followUpAt?: number | null;
  /** Inbox tab (smart inbox split). */
  category?: MailCategory;
  /** Label keywords (`$label1`, `work`, …), sorted. */
  labels?: string[];
  /** A one-time code in the subject or preview. */
  code?: string | null;
  /** The From domain when the server's DMARC check passed (brand logos). */
  brand?: string | null;
}

/** A label's name and colour; the keyword is what the server stores on the emails. */
export interface LabelDef {
  keyword: string;
  name: string;
  color: string;
}

/** A search kept as a smart folder. */
export interface SavedSearch {
  name: string;
  query: string;
  /** Only this account (null: all mail). */
  account?: string | null;
}

/** Inbox tabs: everything else is "people". */
export type MailCategory = "people" | "newsletters" | "notifications";

export interface TabCount {
  total: number;
  unread: number;
}

export interface CategoryCounts {
  all: TabCount;
  people: TabCount;
  newsletters: TabCount;
  notifications: TabCount;
}

/** Per-tab counts of a mailbox, or of all inboxes (no account/mailbox), from the cache. */
export const categoryCounts = (account: string | null, mailboxId: string | null): Promise<CategoryCounts> =>
  invoke<CategoryCounts>("category_counts", { account, mailboxId });

/** How Tern would unsubscribe: POST (one-click), a message, or the list's web page. */
export type UnsubscribeMethod =
  | { kind: "oneClick"; url: string }
  | { kind: "mailto"; to: string; subject: string; body: string }
  | { kind: "openPage"; url: string };

/** Leave the list (ask the user first). "pageOpened": the browser shows the list's page. */
export const unsubscribe = (account: string, emailId: string): Promise<"unsubscribed" | "pageOpened"> =>
  invoke<"unsubscribed" | "pageOpened">("unsubscribe", { account, emailId });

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

/** Details from a sender's signature to add to their contact (null id: not a contact yet). */
export interface SignatureOffer {
  contactId: string | null;
  phones: ContactEntry[];
  title: string | null;
  organization: string | null;
}

/** A date mentioned in a mail ("Thursday at 3 pm"), read in Rust. */
export interface MailDate {
  phrase: string;
  startUtc: number;
  endUtc: number;
  allDay: boolean;
}

/** When and where for a new event made from a mail (smart cards). */
/** A scheduling poll in a conversation and its answers (`poll_results`). */
export interface PollTally {
  emailId: string;
  subject: string;
  options: { start: number; end: number; yes: Address[] }[];
  waiting: Address[];
  unclear: Address[];
  answers: number;
}
export const pollResults = (account: string, threadId: string): Promise<PollTally | null> =>
  invoke<PollTally | null>("poll_results", { account, threadId });

export interface EventHint {
  start?: Date;
  end?: Date;
  allDay?: boolean;
  location?: string;
  /** Invite these people (the meeting companion's "Plan the next one"). */
  participants?: EventParticipant[];
}

export type CardKind = "flight" | "train" | "bus" | "hotel" | "restaurant" | "event" | "rentalCar" | "parcel" | "order";

/** schema.org data in a mail (reservations, parcels, events), read locally. */
export interface SmartCard {
  kind: CardKind | null;
  title: string | null;
  provider: string | null;
  from: string | null;
  to: string | null;
  /** ISO 8601 as the sender wrote it. */
  start: string | null;
  end: string | null;
  location: string | null;
  reference: string | null;
  partySize: number | null;
  trackingNumber: string | null;
  /** https only. */
  trackingUrl: string | null;
  status: string | null;
  /** Orders: how many more items than `title`. */
  moreItems?: number;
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
  /** SPF / DKIM / DMARC as the server recorded them; null for local or older cached mail. */
  senderCheck: SenderCheck | null;
  /** The sender asks for a read receipt (not answered yet): it would go here. */
  receiptRequested: Address | null;
  /** Sent to one of my masked addresses (`me+tag@…`): the tag. */
  maskedTag: string | null;
  /** An internal team note (imported by Tern, `$tern-note`). */
  teamNote: boolean;
  /** Dates mentioned in the text, to add to the calendar. */
  dates: MailDate[];
  /** Contact details from the sender's signature their contact lacks. */
  signature: SignatureOffer | null;
  /** This message is a read receipt: see `readReceipt`. */
  isReceipt: boolean;
  /** This message is a bounce: who wasn't reached and why. */
  bounce?: Bounce | null;
  /** Message-ID and References (without <>), for the reply tree. */
  messageId: string | null;
  references: string[];
  /** In Drafts: an unsent message (e.g. a reply being written). */
  isDraft: boolean;
  /** Sets its own colours (designed mail): always shown on white. */
  ownColors: boolean;
  /** From a mailing list that can be left (List-Unsubscribe). */
  unsubscribe?: UnsubscribeMethod | null;
  /** Sent mail that came back because nobody replied ($followup). */
  followUp?: boolean;
  /** Links whose text names another site than they open (or IP / lookalike hosts); marked in the body. */
  linkWarnings?: number;
  /** Domains of tracking pixels (never loaded). */
  trackers?: string[];
  /** A one-time code in the message. */
  code?: string | null;
  cards?: SmartCard[];
  /** A scheduling poll Tern sent: the reader shows the answers. */
  poll?: boolean;
  /** Stalwart's spam verdict: score and the rules that added points. */
  spam?: { spam: boolean; score: string | null; rules: [string, string][] } | null;
  /** Blob ids of attachments that can run code when opened. */
  riskyAttachments?: string[];
  /** OpenPGP encryption / signature (see pgp.ts). */
  pgp?: import("./pgp").PgpView | null;
}

/** A read receipt someone sent back. */
export interface Receipt {
  reader: string;
  kind: string;
  originalMessageId: string | null;
  subject: string | null;
}

/** Send a read receipt (or decline); either way it isn't asked again. */
export const answerReceipt = (account: string, emailId: string, send: boolean): Promise<void> =>
  invoke<void>("answer_receipt", { account, emailId, send });

export const readReceipt = (account: string, emailId: string): Promise<Receipt | null> =>
  invoke<Receipt | null>("read_receipt", { account, emailId });

/** A reusable message body, kept in the server's "Templates" folder. */
export interface Template {
  id: string;
  name: string;
  /** Sanitized HTML, ready to insert into the composer. */
  html: string;
}

/** Fresh from the server when online, else cached. */
export const listTemplates = (account: string): Promise<Template[]> =>
  invoke<Template[]>("list_templates", { account });

/** Online only; a template with the same name is replaced. */
export const saveTemplate = (account: string, name: string, html: string): Promise<Template> =>
  invoke<Template>("save_template", { account, name, html });

export const deleteTemplate = (account: string, id: string): Promise<void> =>
  invoke<void>("delete_template", { account, id });

export interface CheckResult {
  result: string;
  domain: string | null;
}

export interface SenderCheck {
  verdict: "verified" | "failed" | "unverified";
  spf: CheckResult | null;
  dkim: CheckResult | null;
  dmarc: CheckResult | null;
  fromDomain: string | null;
}

/** The From domain a brand logo may show for: DMARC passed for exactly that
 *  domain (same rule as Rust's `SenderCheck::brand_domain`). */
export function brandDomain(c: SenderCheck | null | undefined): string | null {
  const from = c?.fromDomain;
  if (!from || c?.dmarc?.result !== "pass") return null;
  return !c.dmarc.domain || c.dmarc.domain === from ? from : null;
}

export const listMailboxes = (account: string): Promise<Mailbox[]> =>
  invoke<Mailbox[]>("list_mailboxes", { account });

export const listThreads = (
  account: string,
  mailboxId: string,
  position: number,
  limit: number,
  category: MailCategory | null = null,
): Promise<ThreadPage> => invoke<ThreadPage>("list_threads", { account, mailboxId, position, limit, category });

export const getThread = (account: string, threadId: string): Promise<EmailView[]> =>
  invoke<EmailView[]>("get_thread", { account, threadId });

/** Allow remote images for one message, or with `sender` for everything from them. */
export const allowRemoteContent = (account: string, emailId: string, sender: string | null): Promise<void> =>
  invoke<void>("allow_remote_content", { account, emailId, sender });

/** Thread actions; applied locally at once and synced in the background (works offline). */
export type Action =
  | { type: "markRead"; threadIds: string[]; mailboxId: string; seen: boolean }
  | { type: "flag"; threadIds: string[]; mailboxId: string; flagged: boolean }
  | { type: "move"; threadIds: string[]; mailboxId: string; toMailboxId: string }
  | { type: "archive"; threadIds: string[]; mailboxId: string }
  | { type: "delete"; threadIds: string[]; mailboxId: string }
  /** Until `until` (unix seconds): moves to Snoozed, back to the Inbox when due. */
  | { type: "snooze"; threadIds: string[]; mailboxId: string; until: number }
  /** Dismiss the "Follow up" mark of sent mail that came back unanswered. */
  | { type: "followUpDone"; threadIds: string[]; mailboxId: string }
  /** Put a label on the conversation, or take it off. */
  | { type: "label"; threadIds: string[]; mailboxId: string; keyword: string; value: boolean }
  /** Report as spam (to Junk) or not spam (to the Inbox); trains the server's filter. */
  | { type: "spam"; threadIds: string[]; mailboxId: string; spam: boolean };

/** `emailIds`: only these messages of the conversations (single-message view). */
export const emailAction = (account: string, action: Action, emailIds?: string[]): Promise<number | null> =>
  invoke<number | null>("email_action", { account, action, emailIds: emailIds ?? null });
/** Take back an archive / delete / move / snooze (`token` from `emailAction`). */
export const undoAction = (account: string, token: number): Promise<void> => invoke<void>("undo_action", { account, token });

/** Actions not yet confirmed by the server. */
/** Actions not yet confirmed by the server, per account key. */
export const pendingActions = (): Promise<Record<string, number>> => invoke<Record<string, number>>("pending_actions");
/** Sync every account now (push and the periodic sync do it anyway). */
export const syncNow = (): Promise<void> => invoke<void>("sync_now");

/** Resolves to the saved path, or null if the user cancelled the dialog. */
export const saveAttachment = (account: string, blobId: string, name: string | null): Promise<string | null> =>
  invoke<string | null>("save_attachment", { account, blobId, name });

// --- Attachments view ----------------------------------------------------------

export type AttachmentKind = "image" | "pdf" | "document" | "spreadsheet" | "archive" | "other";

/** One attachment of one email (Rust `AttachmentRow`). */
export interface AttachmentRow {
  account: string;
  emailId: string;
  threadId: string;
  partId: string;
  blobId: string;
  name: string | null;
  mediaType: string;
  size: number;
  kind: AttachmentKind;
  from: Address | null;
  subject: string;
  /** Unix seconds. */
  receivedAt: number;
  mailboxIds: string[];
}

export interface AttachmentList {
  items: AttachmentRow[];
  /** Matching attachments cached so far. */
  total: number;
  /** Older mail not cached yet (asking past `total` fetches it). */
  more: boolean;
}

/** `account` null = all accounts; `query` uses the search syntax (from:, subject:, before:/after:). */
export const listAttachments = (
  account: string | null,
  query: string,
  kind: AttachmentKind | null,
  position: number,
  limit: number,
): Promise<AttachmentList> => invoke<AttachmentList>("list_attachments", { account, query, kind, position, limit });

/** A small raster image attachment as a `data:` URL, or null. */
/** An image attachment for the reader's gallery (checked raster `data:` URL, ≤ 10 MB). */
/** Open a PDF attachment in Tern's viewer window (pdf.js; a window without commands). */
/** `from`: the message it's attached to (offers "Reply with signed copy"). */
export const viewPdf = (
  account: string,
  blobId: string,
  name: string | null,
  size: number,
  dark: boolean,
  lang: string,
  from?: { emailId: string; threadId: string },
): Promise<void> =>
  invoke<void>("view_pdf", { request: { account, blobId, name, size, dark, lang, emailId: from?.emailId ?? null, threadId: from?.threadId ?? null } });

export const attachmentPreview = (account: string, blobId: string, name: string | null | undefined, mediaType: string, size: number): Promise<FilePreview> =>
  invoke<FilePreview>("attachment_preview", { account, blobId, name: name ?? null, mediaType, size });
export const galleryImage = (account: string, blobId: string, mediaType: string, size: number): Promise<string | null> =>
  invoke<string | null>("gallery_image", { account, blobId, mediaType, size });

export const attachmentThumbnail = (account: string, blobId: string, mediaType: string, size: number): Promise<string | null> =>
  invoke<string | null>("attachment_thumbnail", { account, blobId, mediaType, size });

// --- Writing mail -------------------------------------------------------------

export interface Identity {
  id: string;
  name: string;
  email: string;
  textSignature: string;
  htmlSignature: string;
  /** Replies go here (Reply-To). */
  replyTo?: Address[];
  /** Always a blind copy to these. */
  bcc?: Address[];
  mayDelete?: boolean;
}

/** A sending identity as edited in Settings (id null: a new one). */
export interface IdentityEdit {
  id: string | null;
  name: string;
  email: string;
  replyTo: Address[];
  bcc: Address[];
}
export const saveIdentity = (account: string, identity: IdentityEdit): Promise<Identity[]> => invoke<Identity[]>("save_identity", { account, identity });
export const deleteIdentity = (account: string, id: string): Promise<Identity[]> => invoke<Identity[]>("delete_identity", { account, id });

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
  /** Ask the recipients for a read receipt. */
  requestReceipt?: boolean;
  /** Remind me if nobody replies by then (unix seconds). */
  followUpAt?: number | null;
  /** OpenPGP: sign / encrypt (an encrypted draft stays on this device). */
  pgpSign?: boolean;
  pgpEncrypt?: boolean;
  /** Sign / encrypt with S/MIME instead of OpenPGP. */
  smime?: boolean;
  /** Mail merge: each To recipient gets their own copy, placeholders filled in. */
  merge?: boolean;
  /** A scheduling poll's times (sent as a header; Tern counts the replies). */
  poll?: string | null;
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
  /** Where the draft lives (replies to shared mail come from your own account). */
  account: string;
}

export const listIdentities = (account: string): Promise<Identity[]> =>
  invoke<Identity[]>("list_identities", { account });

export const newDraft = (account: string, kind?: ComposeKind, emailId?: string, threadId?: string): Promise<NewDraft> =>
  invoke<NewDraft>("new_draft", { account, kind: kind ?? null, emailId: emailId ?? null, threadId: threadId ?? null });

export const saveDraft = (account: string, draft: Draft): Promise<Draft> =>
  invoke<Draft>("save_draft", { account, draft });
export const listDrafts = (account: string): Promise<Draft[]> =>
  invoke<Draft[]>("list_drafts", { account });
export const getDraft = (account: string, id: string): Promise<Draft | null> =>
  invoke<Draft | null>("get_draft", { account, id });
export const discardDraft = (account: string, id: string): Promise<void> =>
  invoke<void>("discard_draft", { account, id });
export interface SendResult {
  emailId: string;
  threadId: string;
  submissionId: string;
  /** Unix seconds when it leaves the server; null: sent right away (no undo). */
  sendAt: number | null;
  /** A mail merge: how many copies went, and the undo token. */
  merge?: MergeResult;
}

/** A mail merge that went out (see `sendMerge`). */
export interface MergeResult {
  sent: number;
  total: number;
  /** Why it stopped early (the draft keeps the people not reached yet). */
  stopped: string | null;
  undo: string | null;
  sendAt: number | null;
}
/** Mail merge: the draft goes to each To recipient on their own, placeholders filled in. */
export const sendMerge = (account: string, id: string): Promise<MergeResult> => invoke<MergeResult>("send_merge", { account, id });
export const undoMerge = (account: string, token: string): Promise<Draft> => invoke<Draft>("undo_merge", { account, token });

/** Send now (held for undo, per settings) or at `sendAt` (unix seconds). */
export const sendDraft = (account: string, id: string, sendAt: number | null = null): Promise<SendResult> =>
  invoke<SendResult>("send_draft", { account, id, sendAt });

/** "Running late": a note to everyone else in the meeting, held for undo send (`sent.sendAt`). */
export const runningLate = (account: string, eventId: string, minutes: number, dutch: boolean): Promise<{ account: string; sent: SendResult; people: number }> =>
  invoke<{ account: string; sent: SendResult; people: number }>("running_late", { account, eventId, minutes, dutch });

/** Stop a held message (undo, or a scheduled one) and reopen it as a draft. */
export const cancelSend = (account: string, emailId: string, threadId: string, submissionId: string | null = null): Promise<Draft> =>
  invoke<Draft>("cancel_send", { account, emailId, threadId, submissionId });

/** When a scheduled message goes out (unix seconds), or null. */
export const scheduledSend = (account: string, emailId: string): Promise<number | null> =>
  invoke<number | null>("scheduled_send", { account, emailId });

export const editServerDraft = (account: string, emailId: string, threadId: string): Promise<Draft> =>
  invoke<Draft>("edit_server_draft", { account, emailId, threadId });

export type BounceReason = "noSuchUser" | "noSuchDomain" | "mailboxFull" | "tooBig" | "refused" | "delayed" | "other";
export interface BouncedRecipient {
  address: string;
  reason: BounceReason;
  /** The server's own words. */
  detail: string;
  /** The address with a likely typo fixed. */
  suggestion: string | null;
}
export interface Bounce {
  recipients: BouncedRecipient[];
  originalMessageId: string | null;
  originalSubject: string | null;
  originalEmailId: string | null;
  originalThreadId: string | null;
}

/** Where a search matched inside an attachment; the matched words are
 * between \u0002 and \u0003 in `snippet`. */
export interface AttachmentHit {
  emailId: string;
  blobId: string;
  name: string | null;
  snippet: string;
}
/** Search results: which attachments hold the words (reads unread ones first, online). */
export const attachmentHits = (account: string, emailIds: string[], query: string): Promise<AttachmentHit[]> =>
  invoke<AttachmentHit[]>("attachment_hits", { account, emailIds, query });

/** Bills to pay and contracts that renew (read on this device; Rust `money.rs`). */
export interface Bill {
  /** Cents. */
  amount: number | null;
  currency: string;
  /** "YYYY-MM-DD". */
  due: string | null;
  iban: string | null;
  /** Belgian structured reference, +++123/4567/89012+++. */
  reference: string | null;
  invoiceNumber: string | null;
  /** Amount and due date both found. */
  sure: boolean;
}
export interface BillRow extends Bill {
  account: string;
  emailId: string;
  threadId: string;
  subject: string;
  from: Address | null;
  receivedAt: number;
  paid: boolean;
}
export interface RenewalRow {
  account: string;
  emailId: string;
  threadId: string;
  subject: string;
  from: Address | null;
  receivedAt: number;
  /** "YYYY-MM-DD": when it renews or ends. */
  date: string;
  automatic: boolean;
  noticeDays: number | null;
  /** The last day to cancel. */
  cancelBy: string | null;
  phrase: string;
}
export interface Money {
  bills: BillRow[];
  renewals: RenewalRow[];
  /** Candidates not read yet (not on this device). */
  unread: number;
}
export const money = (): Promise<Money> => invoke<Money>("money");
/** Fetches and reads candidates not on this device yet first (online). */
export const moneyRefresh = (): Promise<Money> => invoke<Money>("money_refresh");

/** A sent message again as a new draft, to `to` only. */
export const resendDraft = (account: string, emailId: string, threadId: string, to: Address[]): Promise<Draft> =>
  invoke<Draft>("resend_draft", { account, emailId, threadId, to });

/** Likely typos among these addresses: [address, fixed]. */
export const checkAddresses = (addresses: string[]): Promise<[string, string][]> =>
  invoke<[string, string][]>("check_addresses", { addresses });

export const addAttachments = (account: string, draftId: string): Promise<DraftAttachment[]> =>
  invoke<DraftAttachment[]>("add_attachments", { account, draftId });

export const addAttachmentBytes = (account: string, draftId: string, name: string, data: Uint8Array): Promise<DraftAttachment> =>
  invoke<DraftAttachment>("add_attachment_bytes", { account, draftId, name, data: Array.from(data) });

export const removeAttachment = (account: string, draftId: string, attachmentId: string): Promise<void> =>
  invoke<void>("remove_attachment", { account, draftId, attachmentId });

export const pickInlineImage = (): Promise<string | null> => invoke<string | null>("pick_inline_image");

export const imageDataUrl = (data: Uint8Array): Promise<string> =>
  invoke<string>("image_data_url", { data: Array.from(data) });

export const parseAddresses = (input: string): Promise<Address[]> =>
  invoke<Address[]>("parse_addresses", { input });

/** Sanitize pasted/dropped HTML: structure only, no inline styles. */
export const cleanPaste = (html: string): Promise<string> => invoke<string>("clean_paste", { html });

/** Sanitize HTML before it enters the editor. */
/** Sanitize HTML for the editor; `signature`: the signature editor (web images allowed). */
export const cleanHtml = (html: string, signature = false): Promise<string> => invoke<string>("clean_html", { html, signature });
/** A signature's web image as a `data:` URL for the editor's preview (null if it can't be fetched). */
export const signatureImage = (url: string): Promise<string | null> => invoke<string | null>("signature_image", { url });

// --- Search -------------------------------------------------------------------

export interface SearchResult {
  items: EmailSummary[];
  total: number | null;
  /** Answered from the local cache (offline, or the server search failed). */
  offline: boolean;
}

/** Search mail; `mailboxId` null = all folders. */
export const searchMail = (account: string, query: string, mailboxId: string | null, position: number, limit: number): Promise<SearchResult> =>
  invoke<SearchResult>("search_mail", { account, query, mailboxId, position, limit });

// --- Settings -------------------------------------------------------------------

/** What a sideways swipe on a message row does (tern_core::SWIPE_ACTIONS). */
export type SwipeAction = "archive" | "delete" | "read" | "flag" | "snooze" | "later" | "none";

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
  spellCheck: boolean;
  unifiedViews: boolean;
  /** Seconds a sent message can still be undone (0 = off). */
  undoSendSecs: number;
  readReceipts: "ask" | "always" | "never";
  /** Lists show conversations, or every message on its own. */
  threaded: boolean;
  /** The calendar & tasks panel on the right of Mail. */
  agendaPanel: boolean;
  language: "system" | "en" | "nl";
  /** Text size in percent (80–150). */
  textScale: number;
  /** Mail sidebar width in px (0 = default). */
  sidebarWidth: number;
  /** Dark theme: simple messages and the composer are dark too. */
  darkMessages: boolean;
  /** The app's look (theme); light/dark and accent apply to each. */
  style: "aurora" | "glass" | "business" | "classic" | "minimal";
  /** Opt-in: profile pictures from Gravatar (people written to and contacts only). */
  gravatar: boolean;
  brandLogos: boolean;
  /** A desktop notification when new mail arrives in an inbox. */
  notifyNewMail: boolean;
  /** Closing the main window hides it to the tray instead of quitting. */
  closeToTray: boolean;
  /** Android: keep the server connection open in the background (per device). */
  stayConnected: boolean;
  /** Android: fingerprint / face / screen lock to open Tern (per device). */
  appLock: boolean;
  /** Seconds away before it locks again: 0, 60 or 300. */
  lockAfter: number;
  offlineDays: number;
  offlineWifiOnly: boolean;
  /** This device keeps its own look instead of sharing it (settings sync). */
  ownLook: boolean;
  /** This device keeps its own notification preferences (settings sync). */
  ownNotifications: boolean;
  titleBar: "integrated" | "system";
  labels: LabelDef[];
  savedSearches: SavedSearch[];
  /** Spaces: a page per client or project (synced). */
  spaces: Space[];
  keepInTouch: KeepInTouch[];
  /** A sound with new-mail notifications. */
  newMailSound: boolean;
  /** Two-finger swipe on a row: left archives, right snoozes. */
  swipeActions: boolean;
  swipeLeft: SwipeAction;
  swipeRight: SwipeAction;
  /** Important people (lower-case addresses): their mail never waits for a delivery time. */
  vips: string[];
  /** Notify only for VIPs. */
  vipNotifyOnly: boolean;
  /** Notify only for mail in the People category (and VIPs). */
  notifyPeopleOnly: boolean;
  /** Folders that notify per account key (absent: Inbox only; empty: none). */
  notifyFolders: Record<string, string[]>;
  /** New-mail sound per account key: "bell" | "none" (absent: the normal one). */
  notifySounds: Record<string, string>;
  /** Batched delivery: new mail shows at these times ("HH:MM"); empty = as it arrives. */
  deliveryTimes: string[];
  /** Do not disturb: no new-mail notifications from quietFrom to quietTo ("HH:MM"), and at weekends. */
  quietHours: boolean;
  quietFrom: string;
  quietTo: string;
  quietWeekends: boolean;
  /** VIPs still notify during quiet hours. */
  quietVips: boolean;
  /** World clocks in the calendar (IANA zone names). */
  worldClocks: string[];
  /** Invoice collector: invoices' PDFs into Files (and optionally forwarded). */
  invoices: { enabled: boolean; folder: string; forwardTo: string };
  /** Morning briefing time ("HH:MM"; "" = off). */
  briefing: string;
  /** Jitsi Meet server for new video calls ("https://meet.jit.si" by default). */
  videoServer: string;
  /** Quick compose from anywhere ("Ctrl+Alt+M"); "" = off. Per device. */
  composeShortcut: string;
  aiAccess: boolean;
  aiDrafts: boolean;
  aiAccounts: string[];
  /** Windows 11: Mica (the desktop shows through) in Glass and Aurora. Per device. */
  mica: boolean;
  /** Inbox tabs: All / People / Newsletters / Notifications. */
  splitInbox: boolean;
  /** Keep the preferences that aren't about this device in the server's Files (`.tern/settings.json`). */
  syncSettings: boolean;
  /** Account key whose Files hold them (null: the first own account with Files). */
  syncAccount: string | null;
  /** Where conversations open. */
  readingPane: "right" | "bottom" | "off";
  /** Reading pane at the bottom: the list's share of the height in % (0 = default). Per device. */
  readingSplit: number;
  /** Under Aurora's glows: nothing, the picture picked on this device, or a built-in gradient. */
  auroraBackdrop: "" | "image" | "northern" | "sunset" | "deepSea";
  /** The welcome tour was shown on this device. */
  tourSeen: boolean;
  /** Look for new versions on start and every 6 hours (this device). */
  checkUpdates: boolean;
}

export const ACCENTS = ["#4f46e5", "#2563eb", "#0d9488", "#16a34a", "#e11d48", "#d97706", "#475569"];

export const getSettings = (): Promise<Settings> => invoke<Settings>("get_settings");
export const saveSettings = (settings: Settings): Promise<Settings> => invoke<Settings>("save_settings", { settings });
/** Android: a tapped notification (its id from MainActivity); Rust opens what it was about. */
export const notificationTapped = (id: number): Promise<void> => invoke("notification_tapped", { id });
/** Mail kept offline: [emails with contents, bytes stored]. */
export const offlineStatus = (): Promise<[number, number]> => invoke("offline_status");
export const setSignature = (account: string, identityId: string, html: string): Promise<void> =>
  invoke<void>("set_signature", { account, identityId, html });
export const allowedSenders = (account: string): Promise<string[]> =>
  invoke<string[]>("allowed_senders", { account });
export const removeAllowedSender = (account: string, sender: string): Promise<void> =>
  invoke<void>("remove_allowed_sender", { account, sender });
/** Aurora background picture (checked `data:` URL; null = none / cancelled). */
export const pickBackdrop = (): Promise<string | null> => invoke<string | null>("pick_backdrop");
export const backdropImage = (): Promise<string | null> => invoke<string | null>("backdrop_image");
export const removeBackdrop = (): Promise<void> => invoke<void>("remove_backdrop");
export const resetCache = (account: string): Promise<void> =>
  invoke<void>("reset_cache", { account });

// --- Several accounts -------------------------------------------------------------

export type UnifiedView = "inboxes" | "unread" | "flagged";

/** A list row that knows its account (unified views, or any row in the UI). */
export interface Row extends EmailSummary {
  account: string;
}

export interface UnifiedPage {
  items: Row[];
  total: number | null;
  offline: boolean;
}

export const listUnified = (
  view: UnifiedView,
  position: number,
  limit: number,
  category: MailCategory | null = null,
): Promise<UnifiedPage> => invoke<UnifiedPage>("list_unified", { view, position, limit, category });

export const searchAll = (query: string, position: number, limit: number): Promise<UnifiedPage> =>
  invoke<UnifiedPage>("search_all", { query, position, limit });

export interface Quota {
  used: number;
  /** null: the server sets no limit; `used` is then Tern's estimate (all mail + files). */
  limit: number | null;
}

/** Storage use and limit of the account (null: not known yet, or a shared account). */
export const getQuota = (account: string): Promise<Quota | null> => invoke<Quota | null>("get_quota", { account });

/** The mail server's logo as a `data:` URL (null: none). `refresh`: ask the server
 *  when the cached answer is a day old (online only). Only ever show it in an `<img>`. */
export const accountLogo = (account: string, refresh: boolean): Promise<string | null> =>
  invoke<string | null>("account_logo", { account, refresh });

/** The sending address now belongs to another account: move the draft there. */
export const moveDraft = (from: string, to: string, draft: Draft): Promise<Draft> =>
  invoke<Draft>("move_draft", { from, to, draft });

// --- Contacts -----------------------------------------------------------------

export const CONTACTS_CAPABILITY = "urn:ietf:params:jmap:contacts";

export interface AddressBook {
  id: string;
  name: string;
  isDefault: boolean;
  sortOrder: number;
  mayWrite: boolean;
}

export type ContactLabel = "work" | "home" | "mobile" | "other";

export interface ContactEntry {
  key: string | null;
  value: string;
  label: ContactLabel;
}

export interface Contact {
  /** Server id, or `local-…` until synced. Empty for a new contact. */
  id: string;
  addressBookIds: string[];
  displayName: string;
  given: string;
  surname: string;
  emails: ContactEntry[];
  phones: ContactEntry[];
  organization: string;
  /** Job title. */
  title?: string;
  note: string;
  photo: { key: string; blobId: string | null; uri: string | null; mediaType: string | null } | null;
  /** New photo (`data:` URL); "" removes it. */
  newPhoto: string | null;
  /** The card's uid (what groups list as members); set by Rust for new cards. */
  uid?: string;
  /** A contact group: `displayName` is its name, `members` its member uids. */
  isGroup?: boolean;
  members?: string[];
  /** "YYYY-MM-DD", or "--MM-DD" without a year; "" for none. */
  birthday?: string;
}

export interface ContactRow extends Contact {
  account: string;
}

export interface Suggestion {
  name: string | null;
  email: string;
  contact: boolean;
  /** A contact group: choosing it adds these members (`email` is ""). */
  members?: Address[];
}

/** A contact known for an address. */
export interface Person {
  email: string;
  account: string;
  contactId: string;
  name: string;
  hasPhoto: boolean;
}

export const emptyContact = (): Contact => ({
  id: "",
  addressBookIds: [],
  displayName: "",
  given: "",
  surname: "",
  emails: [],
  phones: [],
  organization: "",
  note: "",
  photo: null,
  newPhoto: null,
});

export const listAddressBooks = (account: string): Promise<AddressBook[]> =>
  invoke<AddressBook[]>("list_address_books", { account });
export const listContacts = (
  account: string | null,
  addressBook: string | null,
  query: string,
  limit: number,
): Promise<ContactRow[]> => invoke<ContactRow[]>("list_contacts", { account, addressBook, query, limit });
export const getContact = (account: string, id: string): Promise<Contact | null> =>
  invoke<Contact | null>("get_contact", { account, id });
export const saveContact = (account: string, contact: Contact): Promise<Contact> =>
  invoke<Contact>("save_contact", { account, contact });
export const deleteContact = (account: string, id: string): Promise<void> => invoke<void>("delete_contact", { account, id });
export const addToContacts = (account: string, name: string | null, email: string): Promise<Contact> =>
  invoke<Contact>("add_to_contacts", { account, name, email });
export const suggestAddresses = (query: string, limit = 8): Promise<Suggestion[]> =>
  invoke<Suggestion[]>("suggest_addresses", { query, limit });
export const findPeople = (addresses: string[]): Promise<Person[]> => invoke<Person[]>("find_people", { addresses });
/** Gravatar pictures (`data:` URLs) by address, from the cache; missing ones are
 *  fetched in the background (`avatarsChanged` follows). Empty when the setting is off. */
export const gravatars = (addresses: string[]): Promise<Record<string, string>> =>
  invoke<Record<string, string>>("gravatars", { addresses });
/** Verified brand logos (BIMI, `data:` SVG URLs) by From domain, from the cache;
 *  missing ones are looked up in the background (`avatarsChanged` follows). Empty when off. */
export const brandLogos = (domains: string[]): Promise<Record<string, string>> =>
  invoke<Record<string, string>>("brand_logos", { domains });
export const contactPhoto = (account: string, id: string): Promise<string | null> =>
  invoke<string | null>("contact_photo", { account, id });

export const listContactGroups = (account: string | null): Promise<ContactRow[]> =>
  invoke<ContactRow[]>("list_contact_groups", { account });
export interface GroupMembers {
  members: Contact[];
  /** Member uids that match no contact here. */
  unknown: number;
}
export const contactGroupMembers = (account: string, id: string): Promise<GroupMembers> =>
  invoke<GroupMembers>("contact_group_members", { account, id });

export type ImportAction = "skip" | "merge" | "import";
export interface ImportCard {
  index: number;
  name: string;
  emails: string[];
  isGroup: boolean;
  duplicate: { id: string; name: string } | null;
}
export interface ImportPreview {
  account: string;
  fileName: string;
  cards: ImportCard[];
}
export interface ImportSummary {
  created: number;
  merged: number;
  skipped: number;
  failed: string[];
}
/** Pick a .vcf (dialog in Rust) and let the server read it; null when cancelled. */
export const importContactsOpen = (account: string): Promise<ImportPreview | null> =>
  invoke<ImportPreview | null>("import_contacts_open", { account });
export const importContactsRun = (
  account: string,
  addressBook: string,
  choices: { index: number; action: ImportAction }[],
): Promise<ImportSummary> => invoke<ImportSummary>("import_contacts_run", { account, addressBook, choices });
/** Save contacts as a vCard file (all, one account's, or one group). Returns the path, null when cancelled. */
export const exportContacts = (account: string | null, group: string | null): Promise<string | null> =>
  invoke<string | null>("export_contacts", { account, group });

// --- Filters & out of office ------------------------------------------------------

export interface Vacation {
  enabled: boolean;
  fromDate: string | null;
  toDate: string | null;
  subject: string;
  text: string;
}

export type FilterField = "from" | "to" | "subject" | "body";
export type FilterOp = "contains" | "notContains" | "is" | "isNot";

export interface FilterCondition {
  field: FilterField;
  op: FilterOp;
  value: string;
}

export type FilterAction =
  | { type: "move"; mailboxId: string; mailboxName: string }
  | { type: "markRead" }
  | { type: "flag" }
  | { type: "forward"; address: string; keep: boolean }
  | { type: "delete" }
  | { type: "stop" };

export interface FilterRule {
  name: string;
  enabled: boolean;
  any: boolean;
  conditions: FilterCondition[];
  actions: FilterAction[];
}

export interface Filters {
  rules: FilterRule[];
  vacation: Vacation;
  extra: string;
  screener: Screener;
}

export interface FilterState {
  filters: Filters;
  filtersSupported: boolean;
  vacationSupported: boolean;
  otherActive: string | null;
}

export const getFilters = (account: string): Promise<FilterState> => invoke<FilterState>("get_filters", { account });

/** Stalwart's own sender lists: blocked (Junk) and trusted (never Junk). */
export type SenderListKind = "blocked" | "safe";
export interface ListedSender {
  id: string;
  /** "ann@example.org" or "@example.org". */
  address: string;
}
export interface SenderLists {
  blocked: ListedSender[];
  safe: ListedSender[];
}
/** A masked address made by Stalwart (x:MaskedEmail). */
export interface MaskedEmail {
  id: string;
  email: string;
  description: string;
  forDomain: string | null;
  enabled: boolean;
  createdAt: string | null;
  expiresAt: string | null;
}
export const serverMasked = (account: string): Promise<MaskedEmail[]> => invoke<MaskedEmail[]>("server_masked", { account });
export const createServerMasked = (account: string, description: string): Promise<MaskedEmail> =>
  invoke<MaskedEmail>("create_server_masked", { account, description });
export const updateServerMasked = (account: string, id: string, change: { enabled?: boolean; remove?: boolean }): Promise<MaskedEmail[]> =>
  invoke<MaskedEmail[]>("update_server_masked", { account, id, enabled: change.enabled ?? null, remove: !!change.remove });

export const senderLists = (account: string): Promise<SenderLists> => invoke<SenderLists>("sender_lists", { account });
export const addSender = (account: string, list: SenderListKind, entry: string): Promise<SenderLists> =>
  invoke<SenderLists>("add_sender", { account, list, entry });
export const removeSender = (account: string, list: SenderListKind, id: string): Promise<SenderLists> =>
  invoke<SenderLists>("remove_sender", { account, list, id });
export const saveFilters = (account: string, filters: Filters): Promise<FilterState> =>
  invoke<FilterState>("save_filters", { account, filters });

/** First-time senders wait in a Screener folder until let in or blocked (stored with the filters). */
export interface Screener {
  enabled: boolean;
  /** Addresses or whole domains (`example.com`). */
  allowed: string[];
  /** Same forms; their mail goes to Trash. */
  blocked: string[];
  /** The Screener folder (filled in by the server side when saving). */
  mailboxId: string;
  mailboxName: string;
}

/** A sender with mail waiting in the Screener folder. */
export interface ScreenedSender {
  address: string;
  name: string | null;
  count: number;
  latest: EmailSummary;
  emailIds: string[];
}

export const screenedSenders = (account: string, mailboxId: string): Promise<ScreenedSender[]> =>
  invoke<ScreenedSender[]>("screened_senders", { account, mailboxId });
/** Let in (`allow`) or block a sender; their waiting mail moves to the Inbox / Trash. */
export const screenSender = (account: string, address: string, allow: boolean): Promise<FilterState> =>
  invoke<FilterState>("screen_sender", { account, address, allow });
/** "Always … mail from {address}": a filter rule (online only); optionally also for their mail already here. */
export const ruleFromSender = (
  account: string,
  address: string,
  name: string,
  action: FilterAction,
  applyExisting: boolean,
): Promise<{ added: boolean; applied: number }> =>
  invoke<{ added: boolean; applied: number }>("rule_from_sender", { account, address, name, action, applyExisting });

// --- Files --------------------------------------------------------------------------

export const FILES_CAPABILITY = "urn:ietf:params:jmap:filenode";

export interface FileNode {
  id: string;
  parentId: string | null;
  name: string;
  isFolder: boolean;
  blobId: string | null;
  size: number;
  mediaType: string | null;
  /** Unix seconds. */
  modified: number;
}

export interface FolderView {
  path: FileNode[];
  items: FileNode[];
}

export interface FolderChoice {
  id: string;
  path: string;
}

export type FilePreview =
  | { kind: "image"; dataUrl: string }
  | { kind: "text"; text: string }
  | { kind: "document"; text: string }
  | { kind: "none" };

export const listFiles = (account: string, parent: string | null): Promise<FolderView> =>
  invoke<FolderView>("list_files", { account, parent });
export const listFileFolders = (account: string): Promise<FolderChoice[]> =>
  invoke<FolderChoice[]>("list_file_folders", { account });
export const createFileFolder = (account: string, parent: string | null, name: string): Promise<string> =>
  invoke<string>("create_file_folder", { account, parent, name });
/** File dialog in Rust; resolves with the names used (empty if cancelled). */
export const uploadFiles = (account: string, parent: string | null): Promise<string[]> =>
  invoke<string[]>("upload_files", { account, parent });
export const uploadFileBytes = (account: string, parent: string | null, name: string, data: Uint8Array): Promise<string> =>
  invoke<string>("upload_file_bytes", { account, parent, name, data: Array.from(data) });
export const renameFile = (account: string, id: string, name: string): Promise<void> =>
  invoke<void>("rename_file", { account, id, name });
export const moveFiles = (account: string, ids: string[], parent: string | null): Promise<void> =>
  invoke<void>("move_files", { account, ids, parent });
export const deleteFiles = (account: string, ids: string[]): Promise<void> => invoke<void>("delete_files", { account, ids });
export const downloadFile = (account: string, id: string): Promise<string | null> =>
  invoke<string | null>("download_file", { account, id });
export const previewFile = (account: string, id: string): Promise<FilePreview> =>
  invoke<FilePreview>("preview_file", { account, id });
export const saveAttachmentToFiles = (
  account: string,
  blobId: string,
  name: string | null,
  mediaType: string,
  parent: string | null,
): Promise<string> => invoke<string>("save_attachment_to_files", { account, blobId, name, mediaType, parent });
export const attachFromFiles = (account: string, draftId: string, filesAccount: string, ids: string[]): Promise<DraftAttachment[]> =>
  invoke<DraftAttachment[]>("attach_from_files", { account, draftId, filesAccount, ids });

// --- Calendar ------------------------------------------------------------------------

export const CALENDARS_CAPABILITY = "urn:ietf:params:jmap:calendars";

export type ParticipationStatus = "needs-action" | "accepted" | "declined" | "tentative" | "delegated";

export interface CalendarInfo {
  account: string;
  id: string;
  name: string;
  color: string | null;
  isDefault: boolean;
  sortOrder: number;
  mayWrite: boolean;
  isVisible: boolean;
  /** A subscribed feed's URL (the calendar is read-only then). */
  subscription: string | null;
}

/** A video call to join (found by Rust: the event's virtual location, else a
 *  known service's link in its location or description; https only). */
export interface MeetingLink {
  url: string;
  provider: "jitsi" | "zoom" | "teams" | "meet" | "webex" | "whereby" | "other";
}

export interface OccurrenceRow {
  account: string;
  calendarId: string;
  eventId: string;
  recurrenceId: string | null;
  startUtc: number;
  endUtc: number;
  allDay: boolean;
  startDate: string | null;
  endDate: string | null;
  title: string;
  location: string;
  status: string;
  recurring: boolean;
  meeting: MeetingLink | null;
  myStatus: ParticipationStatus | null;
}

/** A contact's birthday on a day (the computed "Birthdays" calendar). */
export interface BirthdayRow {
  account: string;
  contactId: string;
  name: string;
  date: string;
  endDate: string;
  startUtc: number;
  endUtc: number;
  age: number | null;
}

/** A message's original text ("Show original"). */
export interface EmailSource {
  headers: string;
  text: string;
  size: number;
  truncated: boolean;
}
export const emailSource = (account: string, emailId: string): Promise<EmailSource> => invoke<EmailSource>("email_source", { account, emailId });

/** Why the quick compose shortcut isn't working (null: it is, or it's off). */
export const shortcutStatus = (): Promise<string | null> => invoke<string | null>("shortcut_status");

export const listBirthdays = (from: number, to: number): Promise<BirthdayRow[]> => invoke<BirthdayRow[]>("list_birthdays", { from, to });

export interface EventParticipant {
  key: string | null;
  name: string;
  email: string;
  role: "owner" | "required" | "optional";
  status: ParticipationStatus;
}

export interface Recurrence {
  frequency: "daily" | "weekly" | "monthly" | "yearly";
  interval: number;
  count: number | null;
  until: string | null;
  byDay: string[];
}

export interface CalendarEvent {
  id: string;
  uid: string;
  calendarIds: string[];
  title: string;
  description: string;
  location: string;
  /** The video call's link ("" = none). */
  videoCall: string;
  start: string;
  timeZone: string | null;
  allDay: boolean;
  durationSecs: number;
  recurrence: Recurrence | null;
  recurrenceCustom: boolean;
  hasOverrides: boolean;
  alerts: { key: string | null; minutesBefore: number }[];
  useDefaultAlerts: boolean;
  participants: EventParticipant[];
  organizer: string | null;
  status: string;
  busy: boolean;
}

export interface Invitation {
  method: string;
  title: string;
  startUtc: number;
  endUtc: number;
  allDay: boolean;
  location: string;
  meeting: MeetingLink | null;
  organizer: string | null;
  invited: boolean;
  myStatus: ParticipationStatus | null;
  eventId: string | null;
}

export const listCalendars = (): Promise<CalendarInfo[]> => invoke<CalendarInfo[]>("list_calendars");
/** A task (kept in a calendar on the server). */
export interface Task {
  id: string;
  calendarId: string;
  title: string;
  /** Local "YYYY-MM-DDTHH:MM:SS" (in timeZone, or floating). */
  due: string | null;
  timeZone: string | null;
  done: boolean;
  description: string;
}
export interface TaskRow extends Task {
  account: string;
}
/** A follow-up reminder: Tern checks sent mail for a reply at `at`. */
export interface FollowUpDue {
  account: string;
  emailId: string;
  threadId: string;
  subject: string;
  to: Address[];
  at: number;
}
export const followUpsDue = (from: number, until: number): Promise<FollowUpDue[]> => invoke<FollowUpDue[]>("follow_ups_due", { from, until });
export const listTasks = (): Promise<TaskRow[]> => invoke<TaskRow[]>("list_tasks");
export const saveTask = (account: string, task: Task): Promise<string> => invoke<string>("save_task", { account, task });
export const deleteTask = (account: string, id: string): Promise<void> => invoke<void>("delete_task", { account, id });

export const listOccurrences = (from: number, to: number): Promise<OccurrenceRow[]> =>
  invoke<OccurrenceRow[]>("list_occurrences", { from, to });
export const getEvent = (account: string, id: string): Promise<CalendarEvent | null> =>
  invoke<CalendarEvent | null>("get_event", { account, id });
export const saveEvent = (account: string, event: CalendarEvent, recurrenceId: string | null, notify: boolean): Promise<string> =>
  invoke<string>("save_event", { account, event, recurrenceId, notify });
export const deleteEvent = (account: string, id: string, recurrenceId: string | null, notify: boolean): Promise<void> =>
  invoke<void>("delete_event", { account, id, recurrenceId, notify });
export const respondEvent = (account: string, id: string, status: ParticipationStatus): Promise<void> =>
  invoke<void>("respond_event", { account, id, status });
export const readInvitation = (account: string, blobId: string): Promise<Invitation> =>
  invoke<Invitation>("read_invitation", { account, blobId });
export const answerInvitation = (account: string, blobId: string, status: ParticipationStatus): Promise<void> =>
  invoke<void>("answer_invitation", { account, blobId, status });

/** What an import or a subscription refresh did. */
export interface CalendarImportSummary {
  created: number;
  updated: number;
  unchanged: number;
  deleted: number;
  skipped: number;
  failed: number;
  errors: string[];
}
export interface PickedCalendarFile {
  token: string;
  fileName: string;
  events: number;
}
/** Pick an .ics file (Rust reads it); null if cancelled. */
export const pickCalendarFile = (): Promise<PickedCalendarFile | null> =>
  invoke<PickedCalendarFile | null>("pick_calendar_file");
export const importCalendarFile = (account: string, calendarId: string, token: string): Promise<CalendarImportSummary> =>
  invoke<CalendarImportSummary>("import_calendar_file", { account, calendarId, token });
/** Save a calendar as .ics (save dialog); the path, or null if cancelled. */
export const exportCalendar = (account: string, calendarId: string): Promise<string | null> =>
  invoke<string | null>("export_calendar", { account, calendarId });
export const subscribeCalendar = (
  account: string,
  url: string,
  name: string | null,
  color: string | null,
): Promise<{ calendarId: string; name: string; summary: CalendarImportSummary }> =>
  invoke("subscribe_calendar", { account, url, name, color });
export const refreshSubscription = (account: string, calendarId: string): Promise<CalendarImportSummary> =>
  invoke<CalendarImportSummary>("refresh_subscription", { account, calendarId });
export const unsubscribeCalendar = (account: string, calendarId: string): Promise<void> =>
  invoke<void>("unsubscribe_calendar", { account, calendarId });

export interface PersonBusy {
  email: string;
  /** False: their calendar can't be seen ("availability unknown"). */
  known: boolean;
  busy: { start: number; end: number }[];
}
export interface Availability {
  /** Me first, then the attendees. */
  people: PersonBusy[];
  /** First time from the event's start when everyone known is free (unix seconds). */
  suggestion: number | null;
}
export const calendarAvailability = (
  account: string,
  attendees: string[],
  from: number,
  to: number,
  start: number,
  duration: number,
): Promise<Availability> => invoke<Availability>("calendar_availability", { account, attendees, from, to, start, duration });

export const emptyEvent = (): CalendarEvent => ({
  id: "",
  uid: "",
  calendarIds: [],
  title: "",
  description: "",
  location: "",
  videoCall: "",
  start: "",
  timeZone: Intl.DateTimeFormat().resolvedOptions().timeZone ?? null,
  allDay: false,
  durationSecs: 3600,
  recurrence: null,
  recurrenceCustom: false,
  hasOverrides: false,
  alerts: [{ key: null, minutesBefore: 10 }],
  useDefaultAlerts: false,
  participants: [],
  organizer: null,
  status: "confirmed",
  busy: true,
});

// --- Windows ------------------------------------------------------------------

/** What an extra window shows (see `src-tauri/src/windows.rs`). */
export interface WindowRequest {
  kind: "thread" | "email" | "compose";
  account: string;
  threadId?: string;
  emailId?: string;
  /** The folder the conversation is shown in. */
  mailboxId?: string;
  /** Compose: an existing local draft, a new reply/forward of `emailId`, or a server draft. */
  draftId?: string;
  compose?: ComposeKind;
  editServerDraft?: boolean;
  title?: string;
}

/** Open a conversation, message or draft in its own window (a draft open elsewhere is focused instead). */
export const openWindow = (request: WindowRequest): Promise<void> => invoke<void>("open_window", { request });
/** This window edits draft `id`; false (and the other window comes to the front) when another one does. */
export const claimDraft = (id: string): Promise<boolean> => invoke<boolean>("claim_draft", { id });
export const releaseDraft = (id: string): Promise<void> => invoke<void>("release_draft", { id });
/** Close this window (extra windows only). */
export const closeWindow = (): Promise<void> => invoke<void>("close_window");
export const setWindowTitle = (title: string): Promise<void> => invoke<void>("set_window_title", { title });

/** Read the window's parameters from its URL (`#window=…`); null for the main window. */
export function windowParams(): { kind: "thread" | "email" | "compose"; params: URLSearchParams } | null {
  const params = new URLSearchParams(location.hash.slice(1));
  const kind = params.get("window");
  return kind === "thread" || kind === "email" || kind === "compose" ? { kind, params } : null;
}

/** A message window sent something: the main window shows the toast (with Undo). */
export const SENT_EVENT = "tern-sent";
export interface SentNotice {
  account: string;
  sent: SendResult;
}
export const announceSent = (notice: SentNotice): Promise<void> => emitTo("main", SENT_EVENT, notice);
export const onSent = (handler: (n: SentNotice) => void): Promise<UnlistenFn> =>
  listen<SentNotice>(SENT_EVENT, (e) => handler(e.payload));

// --- "My server" health page (Settings › Server; read-only) -----------------------

export type HealthLevel = "ok" | "info" | "warning" | "problem";

/** One check's result: `code` is worded by the UI (`ServerHealth.svelte`), `detail` is raw data. */
export interface Finding {
  level: HealthLevel;
  code: string;
  detail?: string;
}

export interface CertInfo {
  issuer: string;
  subject: string;
  notBefore: number;
  notAfter: number;
}

export interface ZoneRecord {
  name: string;
  rtype: DnsRecordType;
  value: string;
}

export type DnsRecordType = "A" | "AAAA" | "CNAME" | "MX" | "TXT" | "SRV";

export interface AdminOverview {
  domains: { name: string; certificateManagement: string; dnsManagement: string; dkimManagement: string; zone: ZoneRecord[] }[];
  queue: {
    messages: number;
    scheduled: number;
    temporaryFailures: number;
    permanentFailures: number;
    oldest: number | null;
    failing: { domain: string; status: string; retries: number; reason: string | null }[];
  } | null;
  reports: { dmarc: number; tls: number; arf: number } | null;
  storage: { used: number; accounts: number; partial: boolean } | null;
}

export interface HealthReport {
  checkedAt: number;
  server: string;
  status: ConnStatus;
  lastSync: number | null;
  software: string | null;
  features: { id: string; available: boolean }[];
  websocketPush: boolean;
  tls: Finding;
  certificate: CertInfo | null;
  quota: Quota | null;
  storage: Finding | null;
  domain: string | null;
  admin: AdminOverview | null;
  queue: Finding | null;
  /** Warnings and problems, worst first (the account menu shows the first). */
  alerts: Finding[];
}

export type DnsResolver = "cloudflare" | "quad9" | "google";

export interface RecordCheck {
  name: string;
  rtype: DnsRecordType;
  expected: string;
  live: string[];
  status: "same" | "different" | "missing";
  level: HealthLevel;
  purpose: string;
  error: string | null;
}

export interface DnsReport {
  resolver: DnsResolver;
  checkedAt: number;
  own: { domain: string; spf: Finding; dkim: Finding; dmarc: Finding; mx: Finding; selectors: string[] } | null;
  domains: { name: string; records: RecordCheck[] }[];
}

/** Connection, certificate, storage and (admins) the management view. `refresh`:
 *  redo the network checks now (Rust otherwise reuses them for six hours). */
export const serverHealth = (account: string, refresh: boolean): Promise<HealthReport> =>
  invoke<HealthReport>("server_health", { account, refresh });

/** Only when the user asks: looks the domains up through the chosen public resolver. */
export const checkServerDns = (account: string, resolver: DnsResolver, selector: string | null): Promise<DnsReport> =>
  invoke<DnsReport>("check_server_dns", { account, resolver, selector });

/** A masked address (`you+tag@domain`), kept in the filters on the server. */
export interface MaskedAddress {
  tag: string;
  note: string;
  /** Unix seconds. */
  created: number;
  /** Switched off: its mail goes to Trash. */
  blocked: boolean;
  address: string;
}
export interface MaskedList {
  base: string;
  list: MaskedAddress[];
}
export const maskedAddresses = (account: string): Promise<MaskedList> => invoke<MaskedList>("masked_addresses", { account });
export const createMasked = (account: string, note: string): Promise<MaskedList> => invoke<MaskedList>("create_masked", { account, note });
export const updateMasked = (
  account: string,
  tag: string,
  change: { blocked?: boolean; note?: string; remove?: boolean },
): Promise<MaskedList> =>
  invoke<MaskedList>("update_masked", { account, tag, blocked: change.blocked ?? null, note: change.note ?? null, remove: !!change.remove });

/** Free times from my calendars to offer in a mail (unix seconds; cache, all own accounts). */
export const proposeTimes = (duration: number, count: number): Promise<number[]> => invoke<number[]>("propose_times", { duration, count });

/** A private note on a conversation (synced through the account's Files). */
export interface NoteRow {
  account: string;
  threadId: string;
  text: string;
  /** Unix ms. */
  updated: number;
  subject: string;
  emailId: string;
  /** The conversation's newest cached email, to open it. */
  newest: EmailSummary | null;
}
export const listNotes = (account: string | null): Promise<NoteRow[]> => invoke<NoteRow[]>("list_notes", { account });
export const saveNote = (account: string, threadId: string, text: string, subject: string, emailId: string): Promise<void> =>
  invoke<void>("save_note", { account, threadId, text, subject, emailId });

/** The palette's "search everything": events, tasks and files from the cache. */
export interface Everything {
  events: OccurrenceRow[];
  tasks: { account: string; id: string; title: string; due: string | null; done: boolean }[];
  files: { account: string; id: string; name: string; parentId: string | null; isFolder: boolean; folder: string }[];
}
export const searchEverything = (query: string, limit = 5): Promise<Everything> => invoke<Everything>("search_everything", { query, limit });

/** Contacts that are probably the same person. */
export interface DuplicateGroup {
  account: string;
  reason: "email" | "phone" | "name";
  contacts: Contact[];
}
export const contactDuplicates = (account: string | null): Promise<DuplicateGroup[]> => invoke<DuplicateGroup[]>("contact_duplicates", { account });
export const mergeContacts = (account: string, keep: string, others: string[]): Promise<Contact> =>
  invoke<Contact>("merge_contacts", { account, keep, others });

/** Collect invoices from the last `days` (the collector must be on). Returns how many were filed. */
export const collectInvoices = (account: string, days: number): Promise<number> => invoke<number>("collect_invoices", { account, days });

/** A mail with order, parcel or booking data (smart cards), from the Orders view's cache. */
export interface OrderRow {
  account: string;
  emailId: string;
  threadId: string;
  subject: string;
  from: Address | null;
  receivedAt: number;
  mailboxIds: string[];
  cards: SmartCard[];
}
export const listOrders = (): Promise<OrderRow[]> => invoke<OrderRow[]>("list_orders");

/** Team inbox: add an internal note to a conversation (a message in its folder). */
export const addTeamNote = (account: string, threadId: string, mailboxId: string, text: string): Promise<void> =>
  invoke<void>("add_team_note", { account, threadId, mailboxId, text });

// --- AI assistants (MCP; src-tauri/src/mcp) ---

export interface AiLogEntry {
  at: number;
  client: string;
  tool: string;
  detail: string;
  ok: boolean;
}

export interface AiStatus {
  running: boolean;
  clients: string[];
  connected: string[];
  log: AiLogEntry[];
  launch: { command: string; args: string[] };
  asking: [number, string][];
}

/** `tern-ai` events: an app asks to connect, a question was settled, a draft was saved, or anything changed. */
export type AiEvent =
  | { kind: "ask"; id: number; client: string }
  | { kind: "asked"; id: number }
  | { kind: "draft"; client: string; subject: string }
  | { kind: "status" };

export const aiStatus = (): Promise<AiStatus> => invoke<AiStatus>("ai_status");
export const aiAnswer = (id: number, allow: boolean): Promise<void> => invoke("ai_answer", { id, allow });
export const aiForget = (client: string): Promise<void> => invoke("ai_forget", { client });
