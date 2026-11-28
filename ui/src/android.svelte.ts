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
