import { dateFormat, t } from "./i18n.svelte";
import type { Address } from "./api";

const timeFmt = () => dateFormat({ hour: "2-digit", minute: "2-digit" });
const dayFmt = () => dateFormat({ day: "numeric", month: "short" });
const dateFmt = () => dateFormat({ day: "numeric", month: "short", year: "numeric" });
const fullFmt = () => dateFormat({ dateStyle: "full", timeStyle: "short" });

/** Compact date for lists: time today, day+month this year, else full date. */
export function shortDate(unixSeconds: number, now = new Date()): string {
  const d = new Date(unixSeconds * 1000);
  if (d.toDateString() === now.toDateString()) return timeFmt().format(d);
  if (d.getFullYear() === now.getFullYear()) return dayFmt().format(d);
  return dateFmt().format(d);
}

export function longDate(unixSeconds: number): string {
  return fullFmt().format(new Date(unixSeconds * 1000));
}

export function displayName(a: Address): string {
  return a.name ?? a.email;
}

export function addressList(list: Address[]): string {
  return list.map((a) => (a.name && a.name !== a.email ? `${a.name} <${a.email}>` : a.email)).join(", ");
}

export function fileSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  const units = ["KB", "MB", "GB"];
  let v = bytes / 1024;
  let i = 0;
  while (v >= 1024 && i < units.length - 1) {
    v /= 1024;
    i++;
  }
  return `${v < 10 ? v.toFixed(1) : Math.round(v)} ${units[i]}`;
}

/** "1.2 GB of 5 GB" style usage text (just "1.2 GB" without a limit). */
export function usage(used: number, limit: number | null): string {
  return limit ? t("{used} of {limit}", { used: fileSize(used), limit: fileSize(limit) }) : fileSize(used);
}

/** Escape text for inclusion in HTML. */
export function escapeHtml(s: string): string {
  return s
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;")
    .replaceAll("'", "&#39;");
}
