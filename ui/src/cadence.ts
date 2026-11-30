// Keep-in-touch rhythms (a space's `cadenceDays`, a person's `keepInTouch`).
import { t, tn } from "./i18n.svelte";

export const CADENCES = [0, 7, 14, 21, 30, 60, 90, 180] as const;

/** "Off", "Every week", "Every 3 weeks", "Every 2 months"… */
export function cadenceLabel(days: number): string {
  if (!days) return t("Off");
  if (days % 30 === 0) return tn("Every month", "Every {n} months", days / 30);
  if (days % 7 === 0) return tn("Every week", "Every {n} weeks", days / 7);
  return tn("Every day", "Every {n} days", days);
}
