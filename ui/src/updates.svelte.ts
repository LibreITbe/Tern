// Updates (checked, downloaded and installed in Rust: updates.rs) and Tern as
// the system's mail app (mailto.rs). The UI only asks and shows.
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import type { Address } from "./api";

export interface UpdateStatus {
  current: string;
  /** install: Tern installs it; announce: the user downloads it; flatpak: Flatpak updates Tern. */
  mode: "install" | "announce" | "flatpak" | "apk";
  phase: "idle" | "checking" | "downloading" | "ready" | "installing" | "failed";
  available: { version: string; notes: string | null; date: string | null } | null;
  downloaded: number;
  total: number | null;
  /** Unix milliseconds. */
  checkedAt: number | null;
  error: string | null;
  releasesPage: string;
}

export const updates = $state<{ status: UpdateStatus | null; dismissed: string | null }>({ status: null, dismissed: null });

let watching = false;
/** Follow the update status (main window). */
export function watchUpdates() {
  if (watching) return;
  watching = true;
  void listen<UpdateStatus>("tern-update", (e) => (updates.status = e.payload));
  void invoke<UpdateStatus | null>("update_status").then((s) => {
    if (s && !updates.status) updates.status = s;
  });
}

export async function checkForUpdate() {
  const s = await invoke<UpdateStatus | null>("check_for_update");
  if (s) updates.status = s;
}

export const restartToUpdate = (): Promise<void> => invoke<void>("restart_to_update");
export const openReleasesPage = (): Promise<void> => invoke<void>("open_releases_page");

// --- mailto: links ---------------------------------------------------------------

/** A new message from a mailto: link; the body is escaped HTML paragraphs. */
export interface MailtoDraft {
  to: Address[];
  cc: Address[];
  bcc: Address[];
  subject: string;
  bodyHtml: string;
  /** Files shared along (Android): `attachShared` once the draft exists. */
  files: number;
}

/** The link waiting to be opened (once). */
export const takeMailto = (): Promise<MailtoDraft | null> => invoke<MailtoDraft | null>("take_mailto");

/** Android: "Share" from another app or a mail link, as a new message. */
export const takeAndroidShare = (share: unknown): Promise<MailtoDraft> =>
  invoke<MailtoDraft>("take_android_share", { share });
export const attachShared = (account: string, draftId: string) =>
  invoke<import("./api").DraftAttachment[]>("attach_shared", { account, draftId });

export interface DefaultAppStatus {
  platform: "linux" | "windows" | "other";
  isDefault: boolean | null;
  blocked: null | "notInstalled" | "flatpak" | "unsupported";
}

export const defaultMailApp = (): Promise<DefaultAppStatus> => invoke<DefaultAppStatus>("default_mail_app");
export const makeDefaultMailApp = (): Promise<DefaultAppStatus> => invoke<DefaultAppStatus>("make_default_mail_app");
