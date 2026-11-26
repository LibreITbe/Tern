// VIPs and batched delivery (synced preferences).
import type { Row } from "./api";
import { prefs, updatePrefs } from "./prefs.svelte";

export const isVip = (email: string | undefined) => !!email && prefs.value.vips.includes(email.trim().toLowerCase());
export const rowIsVip = (r: Row) => r.from.some((a) => isVip(a.email));

export function toggleVip(email: string) {
  const e = email.trim().toLowerCase();
  const vips = prefs.value.vips.includes(e) ? prefs.value.vips.filter((v) => v !== e) : [...prefs.value.vips, e];
  return updatePrefs({ vips });
}

const minutes = (t: string) => {
  const [h, m] = t.split(":").map(Number);
  return h * 60 + m;
};

/** The latest delivery time at or before `now` (ms), or null when batching is off. */
export function lastDelivery(times: string[], now = new Date()): Date | null {
  if (!times.length) return null;
  const sorted = [...times].sort((a, b) => minutes(a) - minutes(b));
  const at = (day: Date, t: string) => new Date(day.getFullYear(), day.getMonth(), day.getDate(), Math.floor(minutes(t) / 60), minutes(t) % 60);
  for (const t of [...sorted].reverse()) if (at(now, t) <= now) return at(now, t);
  const yesterday = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 1);
  return at(yesterday, sorted[sorted.length - 1]);
}

/** The next delivery time after `now`. */
export function nextDelivery(times: string[], now = new Date()): Date | null {
  if (!times.length) return null;
  const sorted = [...times].sort((a, b) => minutes(a) - minutes(b));
  for (const t of sorted) {
    const d = new Date(now.getFullYear(), now.getMonth(), now.getDate(), Math.floor(minutes(t) / 60), minutes(t) % 60);
    if (d > now) return d;
  }
  const t = sorted[0];
  return new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1, Math.floor(minutes(t) / 60), minutes(t) % 60);
}
