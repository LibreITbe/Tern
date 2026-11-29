// Masked addresses per account: the older `you+tag@…` ones (kept in the filters
// on the server) and Stalwart's own (x:MaskedEmail, made by the server). Copies
// are kept in localStorage so the reader can name an address offline.
import { maskedAddresses, serverMasked, type MaskedEmail, type MaskedList } from "./api";

const KEY = "tern.masked";
const SERVER_KEY = "tern.maskedServer";
export const masked = $state<{ lists: Record<string, MaskedList>; server: Record<string, MaskedEmail[]> }>({
  lists: JSON.parse(localStorage.getItem(KEY) ?? "{}"),
  server: JSON.parse(localStorage.getItem(SERVER_KEY) ?? "{}"),
});

export function remember(account: string, list: MaskedList) {
  masked.lists[account] = list;
  localStorage.setItem(KEY, JSON.stringify(masked.lists));
}

export function rememberServer(account: string, list: MaskedEmail[]) {
  masked.server[account] = list;
  localStorage.setItem(SERVER_KEY, JSON.stringify(masked.server));
}

/** Fetch the account's list from the server (online only). */
export async function refreshMasked(account: string): Promise<MaskedList> {
  const list = await maskedAddresses(account);
  remember(account, list);
  return list;
}

export async function refreshServerMasked(account: string): Promise<MaskedEmail[]> {
  const list = await serverMasked(account);
  rememberServer(account, list);
  return list;
}

export const maskedEntry = (account: string, tag: string) => masked.lists[account]?.list.find((m) => m.tag === tag.toLowerCase());

/** The account's Stalwart masked address among these recipients, if any. */
export function serverMaskedFor(account: string, addresses: string[]): MaskedEmail | undefined {
  const list = masked.server[account];
  if (!list?.length) return undefined;
  const wanted = new Set(addresses.map((a) => a.toLowerCase()));
  return list.find((m) => wanted.has(m.email));
}
