// Masked addresses per account (`you+tag@…`). The list lives in the filters on
// the server; a copy is kept in localStorage so the reader can name a tag offline.
import { maskedAddresses, type MaskedList } from "./api";

const KEY = "tern.masked";
export const masked = $state<{ lists: Record<string, MaskedList> }>({
  lists: JSON.parse(localStorage.getItem(KEY) ?? "{}"),
});

export function remember(account: string, list: MaskedList) {
  masked.lists[account] = list;
  localStorage.setItem(KEY, JSON.stringify(masked.lists));
}

/** Fetch the account's list from the server (online only). */
export async function refreshMasked(account: string): Promise<MaskedList> {
  const list = await maskedAddresses(account);
  remember(account, list);
  return list;
}

export const maskedEntry = (account: string, tag: string) => masked.lists[account]?.list.find((m) => m.tag === tag.toLowerCase());
