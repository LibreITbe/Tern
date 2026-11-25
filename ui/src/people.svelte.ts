// Which addresses are contacts, and their photos (data: URLs from Rust),
// cached for the session and refreshed when contacts change.
import { contactPhoto, findPeople, type Person } from "./api";

export const people = $state<{ byEmail: Record<string, Person | null>; photos: Record<string, string | null> }>({
  byEmail: {},
  photos: {},
});

let pending = new Set<string>();
let timer: ReturnType<typeof setTimeout> | undefined;

/** Ask (batched) about these addresses; results land in `people`. */
export function lookUp(addresses: string[]) {
  for (const a of addresses) {
    const e = a.trim().toLowerCase();
    if (e && !(e in people.byEmail)) pending.add(e);
  }
  if (!pending.size) return;
  clearTimeout(timer);
  timer = setTimeout(async () => {
    const batch = [...pending];
    pending = new Set();
    const found = await findPeople(batch).catch(() => [] as Person[]);
    for (const e of batch) people.byEmail[e] = found.find((p) => p.email === e) ?? null;
    for (const p of found) if (p.hasPhoto) void loadPhoto(p.account, p.contactId);
  }, 30);
}

const photoKey = (account: string, id: string) => `${account}/${id}`;

export async function loadPhoto(account: string, id: string) {
  const k = photoKey(account, id);
  if (k in people.photos) return;
  people.photos[k] = null;
  people.photos[k] = await contactPhoto(account, id).catch(() => null);
}

/** The photo for an address, if it belongs to a contact with one (and it's loaded). */
export function photoForEmail(email: string | undefined | null): string | null {
  const p = email ? people.byEmail[email.toLowerCase()] : null;
  return p ? (people.photos[photoKey(p.account, p.contactId)] ?? null) : null;
}

export function photoFor(account: string, id: string): string | null {
  return people.photos[photoKey(account, id)] ?? null;
}

/** Contacts changed: forget what we know (it's asked again when shown). */
export function forgetPeople() {
  people.byEmail = {};
  people.photos = {};
}
