// Video calls: new Jitsi rooms, service names, when to offer "Join".
import type { MeetingLink } from "./api";
import { t } from "./i18n.svelte";

/** A new Jitsi Meet room on the user's server: hard to guess (16 random
 *  letters ≈ 73 bits), letters only (Jitsi folds case and dislikes most
 *  punctuation in room names). */
export function newMeetingUrl(server: string): string {
  const base = (server || "https://meet.jit.si").replace(/\/+$/, "");
  const letters = "abcdefghijkmnpqrstuvwxyz"; // 24: no l/o, easy to read out loud
  // 240 = 10 × 24: dropping bytes ≥ 240 keeps every letter equally likely.
  let room = "";
  while (room.length < 16) {
    for (const b of crypto.getRandomValues(new Uint8Array(16))) {
      if (b < 240 && room.length < 16) room += letters[b % 24];
    }
  }
  return `${base}/Tern${room[0].toUpperCase()}${room.slice(1)}`;
}

/** The service's name for buttons ("Join Zoom"). Brand names stay as they are. */
export function serviceName(m: MeetingLink): string {
  switch (m.provider) {
    case "jitsi":
      return "Jitsi";
    case "zoom":
      return "Zoom";
    case "teams":
      return "Teams";
    case "meet":
      return "Google Meet";
    case "webex":
      return "Webex";
    case "whereby":
      return "Whereby";
    default:
      return t("video call");
  }
}

/** "Join" is offered from 10 minutes before the start until the end. */
export const JOIN_EARLY_SECS = 600;
export const joinable = (row: { startUtc: number; endUtc: number; meeting: MeetingLink | null }, now = Date.now() / 1000) =>
  !!row.meeting && now >= row.startUtc - JOIN_EARLY_SECS && now < row.endUtc;

/** Opens the call in the system browser (the app's new-window handler). */
export function joinMeeting(m: MeetingLink | string) {
  const url = typeof m === "string" ? m : m.url;
  if (/^https:\/\//i.test(url)) window.open(url, "_blank");
}
