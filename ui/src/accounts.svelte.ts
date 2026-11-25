// Shared state for all accounts: list (with colours), connection status,
// cached folders and pending-action counts. Kept fresh from `tern-event`s by
// MailView; read by the sidebar, settings and composer.
import {
  connectionStatuses,
  listAccounts,
  listMailboxes,
  getQuota,
  pendingActions,
  type AccountInfo,
  type Quota,
  type CommandError,
  type ConnStatus,
  type Mailbox,
} from "./api";

export const accounts = $state<{
  list: AccountInfo[];
  statuses: Record<string, ConnStatus>;
  mailboxes: Record<string, Mailbox[]>;
  pending: Record<string, number>;
  quotas: Record<string, Quota | null>;
  /** Accounts whose sign-in stopped working (cleared by signing in again). */
  authFailed: Record<string, CommandError>;
}>({ list: [], statuses: {}, mailboxes: {}, pending: {}, quotas: {}, authFailed: {} });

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
