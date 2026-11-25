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

const timeFmt = new Intl.DateTimeFormat(undefined, { hour: "numeric", minute: "2-digit" });
export const timeLabel = (d: Date): string => timeFmt.format(d);

export const monthTitle = (d: Date): string =>
  new Intl.DateTimeFormat(undefined, { month: "long", year: "numeric" }).format(d);

export const dayTitle = (d: Date): string =>
  new Intl.DateTimeFormat(undefined, { weekday: "long", day: "numeric", month: "long", year: "numeric" }).format(d);

export const weekdayShort = (d: Date): string => new Intl.DateTimeFormat(undefined, { weekday: "short" }).format(d);

export const localTimeZone = (): string => Intl.DateTimeFormat().resolvedOptions().timeZone ?? "UTC";
