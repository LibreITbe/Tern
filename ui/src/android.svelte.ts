// Tern for Android: what the UI asks of Android through MainActivity.kt's bridge
// (window.TernAndroid). Absent on desktop: every function then does nothing.

import { invoke } from "@tauri-apps/api/core";

type Bridge = {
  setStayConnected(on: boolean): void;
  notificationsAllowed(): boolean;
  askNotifications(): void;
  openNotificationSettings(): void;
  openConnectionNotificationSettings(): void;
  batteryExempt(): boolean;
  askBatteryExemption(): void;
  takeShare(): string | null;
  takeNotificationTap(): number;
  takeModule(): string | null;
  haptic(kind: string): void;
  systemAccent(): string;
  canLock(): boolean;
  unlock(title: string, subtitle: string): void;
  setSecure(on: boolean): void;
  openFile(path: string, mime: string): boolean;
};

const bridge: Bridge | null =
  typeof window !== "undefined" ? ((window as unknown as { TernAndroid?: Bridge }).TernAndroid ?? null) : null;

/** What Android currently allows; refreshed when Tern comes back on screen (the
 * user may have changed it in Android's settings or answered a system dialog). */
export const androidState = $state({ notifications: true, batteryExempt: true });

function refresh() {
  if (!bridge) return;
  androidState.notifications = bridge.notificationsAllowed();
  androidState.batteryExempt = bridge.batteryExempt();
}
if (bridge) {
  refresh();
  document.addEventListener("visibilitychange", () => {
    const visible = document.visibilityState === "visible";
    // New mail is announced only while Tern isn't on screen (notify.rs).
    void invoke("app_on_screen", { on: visible }).catch(() => {});
    if (visible) refresh();
  });
}

export const hasBridge = !!bridge;

/** "Stay connected": the foreground service on or off. */
export function setStayConnected(on: boolean) {
  bridge?.setStayConnected(on);
}

/** Once per device: Android 13+ asks whether Tern may show notifications. Later
 * requests go to the app's notification settings (Android asks only so often). */
export function askNotificationsOnce() {
  if (!bridge || androidState.notifications || localStorage.getItem("tern.askedNotifications")) return;
  localStorage.setItem("tern.askedNotifications", "1");
  bridge.askNotifications();
}

export function allowNotifications() {
  if (!bridge) return;
  if (localStorage.getItem("tern.askedNotifications")) bridge.openNotificationSettings();
  else askNotificationsOnce();
}

/** Android's settings for the "Tern is connected" notification (hide it there). */
export function hideConnectionNotification() {
  bridge?.openConnectionNotificationSettings();
}

export function askBatteryExemption() {
  bridge?.askBatteryExemption();
}

/** What another app shared with Tern, or a mail link it opened (once; parsed by
 * Rust, `takeAndroidShare`). MainActivity fires `tern-share` when a new one comes
 * in while Tern runs. */
/** The id of a tapped Tern notification, once (MainActivity reads it from the
 * intent; the plugin doesn't say which one was tapped). */
export function takeNotificationTap(): number | null {
  const id = bridge?.takeNotificationTap() ?? -1;
  return id >= 0 ? id : null;
}

/** A module chosen from the launcher icon's shortcuts (today, calendar…), once. */
export function takeModule(): string | null {
  return bridge?.takeModule() ?? null;
}

/** A short vibration as feedback (Android only; follows the system's touch
 * feedback setting): "tick" when a swipe reaches its action, "long" for a long
 * press, "confirm" when something happened. */
export function haptic(kind: "tick" | "long" | "confirm") {
  bridge?.haptic(kind);
}

/** "Open with…": an attachment in another app (Android only). Rust writes it to
 * Tern's cache first; no app for the type fires `tern-open-failed` on window. */
export async function openWithApp(account: string, blobId: string, name: string | null, mimeType: string): Promise<boolean> {
  if (!bridge) return false;
  const path = await invoke<string>("open_attachment", { account, blobId, name, mediaType: mimeType });
  return bridge.openFile(path, mimeType);
}

/** The phone's wallpaper accent colour (Material You, Android 12+), or null. */
export function androidAccent(): string | null {
  const c = bridge?.systemAccent() ?? "";
  return /^#[0-9a-f]{6}$/i.test(c) ? c : null;
}

export function takeShare(): unknown | null {
  const raw = bridge?.takeShare();
  if (!raw) return null;
  try {
    return JSON.parse(raw);
  } catch {
    return null;
  }
}

/** The phone has a screen lock or biometrics the app lock can use. */
export const canLock = (): boolean => !!bridge?.canLock();

/** Android's unlock prompt; resolves with whether the user got through. */
export function askUnlock(title: string, subtitle: string): Promise<boolean> {
  if (!bridge) return Promise.resolve(true);
  return new Promise((resolve) => {
    const done = (e: Event) => {
      window.removeEventListener("tern-unlock", done);
      resolve((e as CustomEvent<boolean>).detail === true);
    };
    window.addEventListener("tern-unlock", done);
    bridge.unlock(title, subtitle);
  });
}

/** Keep Tern's content out of recent apps and screenshots. */
export const setSecure = (on: boolean) => bridge?.setSecure(on);
