// World clocks (Settings::world_clocks): IANA zones shown in the calendar and the
// event editor. Everything goes through Intl; no zone data of our own.
import { dateFormat, t } from "./i18n.svelte";

/** "America/New_York" → "New York". */
export const zoneCity = (zone: string): string => (zone.split("/").pop() ?? zone).replaceAll("_", " ");

export function validZone(zone: string): boolean {
  try {
    new Intl.DateTimeFormat("en", { timeZone: zone });
    return true;
  } catch {
    return false;
  }
}

/** Every zone this system knows (for the picker); empty when Intl can't list them. */
export function allZones(): string[] {
  const intl = Intl as unknown as { supportedValuesOf?: (key: string) => string[] };
  try {
    return intl.supportedValuesOf?.("timeZone") ?? [];
  } catch {
    return [];
  }
}

export const timeIn = (zone: string, at: Date): string => dateFormat({ hour: "2-digit", minute: "2-digit", timeZone: zone }).format(at);

/** Minutes the zone is ahead of this computer at `at`. */
export function aheadMinutes(zone: string, at: Date): number {
  const wall = (tz?: string) => {
    const p = Object.fromEntries(
      new Intl.DateTimeFormat("en-US", { timeZone: tz, hourCycle: "h23", year: "numeric", month: "numeric", day: "numeric", hour: "numeric", minute: "numeric" })
        .formatToParts(at)
        .map((x) => [x.type, x.value]),
    );
    return Date.UTC(+p.year, +p.month - 1, +p.day, +p.hour, +p.minute);
  };
  return Math.round((wall(zone) - wall(undefined)) / 60_000);
}

/** "+6 h", "−3:30 h", "same time". */
export function aheadLabel(minutes: number): string {
  if (minutes === 0) return t("same time");
  const sign = minutes > 0 ? "+" : "−";
  const abs = Math.abs(minutes);
  return `${sign}${Math.floor(abs / 60)}${abs % 60 ? ":" + String(abs % 60).padStart(2, "0") : ""} h`;
}

/** The weekday there when it isn't today's here ("Fri"), else "". */
export function otherDay(zone: string, at: Date): string {
  const there = dateFormat({ weekday: "short", timeZone: zone }).format(at);
  const here = dateFormat({ weekday: "short" }).format(at);
  return there === here ? "" : there;
}
