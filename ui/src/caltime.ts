import { dateFormat } from "./i18n.svelte";
// Local date helpers for the calendar views (the computer's time zone).

export const DAY = 86_400;

export function startOfDay(d: Date): Date {
  return new Date(d.getFullYear(), d.getMonth(), d.getDate());
}

export function addDays(d: Date, n: number): Date {
  return new Date(d.getFullYear(), d.getMonth(), d.getDate() + n);
}

/** Monday-first week start. */
export function startOfWeek(d: Date): Date {
  const day = (d.getDay() + 6) % 7;
  return addDays(startOfDay(d), -day);
}

export function startOfMonth(d: Date): Date {
  return new Date(d.getFullYear(), d.getMonth(), 1);
}

export const unix = (d: Date): number => Math.floor(d.getTime() / 1000);
export const fromUnix = (s: number): Date => new Date(s * 1000);

/** "YYYY-MM-DD" of a local date. */
export function ymd(d: Date): string {
  const p = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`;
}

export function parseYmd(s: string): Date {
  const [y, m, d] = s.split("-").map(Number);
  return new Date(y, m - 1, d);
}

/** "HH:MM" (24h) of a local time. */
export function hm(d: Date): string {
  const p = (n: number) => String(n).padStart(2, "0");
  return `${p(d.getHours())}:${p(d.getMinutes())}`;
}

export const sameDay = (a: Date, b: Date): boolean => ymd(a) === ymd(b);

const timeFmt = () => dateFormat({ hour: "numeric", minute: "2-digit" });
export const timeLabel = (d: Date): string => timeFmt().format(d);

export const monthTitle = (d: Date): string =>
  dateFormat({ month: "long", year: "numeric" }).format(d);

export const dayTitle = (d: Date): string =>
  dateFormat({ weekday: "long", day: "numeric", month: "long", year: "numeric" }).format(d);

export const weekdayShort = (d: Date): string => dateFormat({ weekday: "short" }).format(d);

export const localTimeZone = (): string => Intl.DateTimeFormat().resolvedOptions().timeZone ?? "UTC";

/** Wall time "YYYY-MM-DDTHH:MM" of a moment in a time zone. */
export function wallInZone(secs: number, tz: string): string {
  const parts = new Intl.DateTimeFormat("en-CA", {
    timeZone: tz,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hourCycle: "h23",
  }).formatToParts(new Date(secs * 1000));
  const get = (type: string) => parts.find((p) => p.type === type)?.value ?? "00";
  return `${get("year")}-${get("month")}-${get("day")}T${get("hour")}:${get("minute")}`;
}

/** The moment (unix seconds) of a wall time "YYYY-MM-DDTHH:MM" in a time zone. */
export function zonedToUnix(wall: string, tz: string): number {
  const naive = (s: string) => Date.UTC(+s.slice(0, 4), +s.slice(5, 7) - 1, +s.slice(8, 10), +s.slice(11, 13) || 0, +s.slice(14, 16) || 0) / 1000;
  const target = naive(wall);
  let guess = target;
  // Two rounds settle the zone's offset (also next to daylight-saving changes).
  for (let i = 0; i < 2; i++) guess += target - naive(wallInZone(guess, tz));
  return guess;
}
