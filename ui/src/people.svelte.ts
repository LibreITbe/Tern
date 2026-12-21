// Which addresses are contacts, and their photos (data: URLs from Rust),
// cached for the session and refreshed when contacts change. With the opt-in
// Gravatar setting, people without a contact photo may get a Gravatar picture
// (Rust decides who is eligible: only people written to and contacts).
import { brandLogos, contactPhoto, findPeople, gravatars, type Person } from "./api";
import { prefs } from "./prefs.svelte";

export const people = $state<{
  byEmail: Record<string, Person | null>;
  photos: Record<string, string | null>;
  /** Gravatar pictures by address (only filled while the setting is on). */
  gravatars: Record<string, string>;
  /** Verified brand logos by From domain (only filled while the setting is on). */
  brands: Record<string, string | null>;
}>({
  byEmail: {},
  photos: {},
  gravatars: {},
  brands: {},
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
    void loadGravatars(batch);
  }, 30);
}

/** Ask Rust for Gravatar pictures of these addresses (contacts with a photo excluded). */
async function loadGravatars(addresses: string[]) {
  if (!prefs.value.gravatar) return;
  const wanted = addresses.filter((e) => !people.byEmail[e]?.hasPhoto);
  if (!wanted.length) return;
  const found = await gravatars(wanted).catch(() => ({}) as Record<string, string>);
  // Turned off while asking: show nothing.
  if (!prefs.value.gravatar) return;
  for (const e of wanted) {
    if (found[e]) people.gravatars[e] = found[e];
    else delete people.gravatars[e];
  }
}

/** New Gravatar pictures were fetched, or the setting was switched on: ask again for everyone shown so far. */
export function refreshGravatars() {
  if (!prefs.value.gravatar) {
    people.gravatars = {};
    return;
  }
  void loadGravatars(Object.keys(people.byEmail));
}

/** After a sync: who may get a Gravatar grows as Sent mail and contacts arrive
 * (only people written to or contacts are asked), so ask again for everyone shown,
 * at most every 20 s. Otherwise a new device showed them only after a restart. */
let gravatarTimer: ReturnType<typeof setTimeout> | undefined;
export function refreshGravatarsSoon() {
  if (!prefs.value.gravatar || gravatarTimer) return;
  gravatarTimer = setTimeout(() => {
    gravatarTimer = undefined;
    refreshGravatars();
  }, 20_000);
}

const photoKey = (account: string, id: string) => `${account}/${id}`;

export async function loadPhoto(account: string, id: string) {
  const k = photoKey(account, id);
  if (k in people.photos) return;
  people.photos[k] = null;
  people.photos[k] = await contactPhoto(account, id).catch(() => null);
}

/** The photo for an address: its contact's (once loaded), else a Gravatar picture when that's on. */
export function photoForEmail(email: string | undefined | null): string | null {
  const e = email?.trim().toLowerCase();
  if (!e) return null;
  const p = people.byEmail[e];
  // Contact photos always win (also while still loading).
  if (p?.hasPhoto) return people.photos[photoKey(p.account, p.contactId)] ?? null;
  return prefs.value.gravatar ? (people.gravatars[e] ?? null) : null;
}

export function photoFor(account: string, id: string): string | null {
  return people.photos[photoKey(account, id)] ?? null;
}

let brandPending = new Set<string>();
let brandTimer: ReturnType<typeof setTimeout> | undefined;

/** Ask (batched) for the brand logos of these From domains. */
function lookUpBrands(domains: string[], again = false) {
  for (const d of domains) if (again || !(d in people.brands)) brandPending.add(d);
  if (!brandPending.size) return;
  clearTimeout(brandTimer);
  brandTimer = setTimeout(async () => {
    const batch = [...brandPending];
    brandPending = new Set();
    for (const d of batch) people.brands[d] ??= null;
    const found = await brandLogos(batch).catch(() => ({}) as Record<string, string>);
    if (!prefs.value.brandLogos) return;
    for (const d of batch) people.brands[d] = found[d] ?? null;
  }, 30);
}

/** The verified logo for mail whose DMARC check passed for `domain` (null when
 *  none, still unknown, or the setting is off). */
export function brandFor(domain: string | null | undefined): string | null {
  const d = domain?.trim().toLowerCase();
  if (!d || !prefs.value.brandLogos) return null;
  if (!(d in people.brands)) {
    // Asked while a template renders: don't write state there.
    queueMicrotask(() => lookUpBrands([d]));
    return null;
  }
  return people.brands[d];
}

/** New logos were found, or the setting changed: ask again for every domain shown. */
export function refreshBrands() {
  if (!prefs.value.brandLogos) {
    people.brands = {};
    return;
  }
  lookUpBrands(Object.keys(people.brands), true);
}

/** Contacts changed: forget what we know (it's asked again when shown). */
export function forgetPeople() {
  people.byEmail = {};
  people.photos = {};
  people.gravatars = {};
}
