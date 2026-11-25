// Typed wrappers around Tauri commands. All server and storage access goes
// through Rust; the UI only calls these.
import { invoke } from "@tauri-apps/api/core";

export interface AppInfo {
  name: string;
  version: string;
}

export const appInfo = (): Promise<AppInfo> => invoke<AppInfo>("app_info");
