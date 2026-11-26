// Shared state for all accounts: list (with colours), connection status,
// cached folders and pending-action counts. Kept fresh from `tern-event`s by
// MailView; read by the sidebar, settings and composer.
import {
  accountLogo,
  connectionStatuses,
  listAccounts,
  listMailboxes,
  getFilters,
  getQuota,
  pendingActions,
  translateMessage,
  type AccountInfo,
  type Quota,
  type Vacation,
  type Filters,
  type CommandError,
  type ConnStatus,
  type Mailbox,
} from "./api";
import { t } from "./i18n.svelte";

export const accounts = $state<{
  list: AccountInfo[];
  statuses: Record<string, ConnStatus>;
  mailboxes: Record<string, Mailbox[]>;
  pending: Record<string, number>;
  quotas: Record<string, Quota | null>;
  /** Out-of-office reply active today (checked once per account when online). */
  away: Record<string, boolean>;
  /** Accounts whose sign-in stopped working (cleared by signing in again). */
  authFailed: Record<string, CommandError>;
  /** The mail server's logo (`data:` URL, SVG or raster: only ever in an `<img>`). */
  logos: Record<string, string | null>;
  /** The Screener folder's id where the screener is on (from the server's filters;
   * remembered on this device so the sidebar shows it offline too). */
  screener: Record<string, string>;
}>({
  list: [],
  statuses: {},
  mailboxes: {},
  pending: {},
  quotas: {},
  away: {},
  authFailed: {},
  logos: {},
  screener: JSON.parse(localStorage.getItem("tern.screener") ?? "{}"),
});

/** Record whether the screener is on (after loading or saving the filters). */
export function noteScreener(key: string, filters: Filters) {
  const s = filters.screener;
  if (s?.enabled && s.mailboxId) accounts.screener[key] = s.mailboxId;
  else delete accounts.screener[key];
  localStorage.setItem("tern.screener", JSON.stringify(accounts.screener));
}

export function accountOf(key: string | null | undefined): AccountInfo | undefined {
  return accounts.list.find((a) => a.key === key);
}

/** Short label for an account: its name, or the address. */
export function accountLabel(a: AccountInfo | undefined): string {
  if (!a) return "";
  return a.displayName && a.displayName !== a.username ? a.displayName : a.username;
}

export async function refreshAccounts() {
  accounts.list = await listAccounts();
  const keys = new Set(accounts.list.map((a) => a.key));
  for (const k of Object.keys(accounts.mailboxes)) if (!keys.has(k)) delete accounts.mailboxes[k];
  for (const k of Object.keys(accounts.authFailed)) if (!keys.has(k)) delete accounts.authFailed[k];
  for (const k of Object.keys(accounts.logos)) if (!keys.has(k)) delete accounts.logos[k];
  for (const k of Object.keys(accounts.screener)) if (!keys.has(k)) delete accounts.screener[k];
  for (const a of accounts.list) void refreshLogo(a.key);
}

/** The cached logo at once, then (Rust: at most daily, online only) the server's. */
export async function refreshLogo(key: string) {
  try {
    accounts.logos[key] = await accountLogo(key, false);
    accounts.logos[key] = await accountLogo(key, true);
  } catch {
    // Keep what we had.
  }
}

export async function refreshMailboxes(key: string) {
  try {
    accounts.mailboxes[key] = await listMailboxes(key);
  } catch {
    // Keep what we had; the next sync event tries again.
  }
}

/** Rust caches the quota and asks the server at most every few minutes. */
export async function refreshQuota(key: string) {
  accounts.quotas[key] = await getQuota(key).catch(() => accounts.quotas[key] ?? null);
}

/** Is this out-of-office reply sending today (dates are UTC days)? */
export function isAway(v: Vacation): boolean {
  const today = new Date().toISOString().slice(0, 10);
  return v.enabled && (!v.fromDate || v.fromDate <= today) && (!v.toDate || v.toDate >= today);
}

/** Ask the server (needs a connection; failures leave it unknown). */
export async function refreshAway(key: string) {
  try {
    const { filters } = await getFilters(key);
    accounts.away[key] = isAway(filters.vacation);
    noteScreener(key, filters);
  } catch {
    // Offline or unsupported: unknown.
  }
}

export async function refreshStatuses() {
  accounts.statuses = await connectionStatuses().catch(() => accounts.statuses);
}

export async function refreshPending() {
  accounts.pending = await pendingActions().catch(() => accounts.pending);
}

export function mailboxOf(key: string, id: string | null | undefined): Mailbox | undefined {
  return accounts.mailboxes[key]?.find((m) => m.id === id);
}

export function inboxOf(key: string): Mailbox | undefined {
  const boxes = accounts.mailboxes[key] ?? [];
  return boxes.find((m) => m.role === "inbox") ?? boxes[0];
}

/** All accounts' connection at a glance (the badge on the app mark in the rail). */
export function overallState(): "online" | "connecting" | "offline" | "attention" {
  const states = accounts.list.map((a) => accounts.statuses[a.key]?.state ?? "connecting");
  if (Object.keys(accounts.authFailed).length) return "attention";
  if (states.every((s) => s === "online")) return "online";
  if (states.some((s) => s === "connecting")) return "connecting";
  return "offline";
}

/** One account's connection, in words. */
export function statusTitle(key: string): string {
  if (accounts.authFailed[key]) return translateMessage(accounts.authFailed[key].message);
  const s = accounts.statuses[key];
  if (!s || s.state === "connecting") return t("Connecting…");
  if (s.state === "offline") return t("Offline: {reason}", { reason: translateMessage(s.message) });
  if (s.state === "stopped") return t("Not connected");
  return t("Connected");
}

/** Every account's connection, one line each (the rail badge's tooltip). */
export function overallTitle(): string {
  if (accounts.list.length === 1) return statusTitle(accounts.list[0].key);
  return accounts.list.map((a) => `${accountLabel(a)}: ${statusTitle(a.key)}`).join("\n");
}
