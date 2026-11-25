// Typed wrappers around Tauri commands. All server and storage access goes
// through Rust; the UI only calls these.
import { invoke } from "@tauri-apps/api/core";

export interface AppInfo {
  name: string;
  version: string;
}

export interface Account {
  key: string;
  server: string;
  username: string;
  displayName: string;
  jmapAccountId: string;
  sessionUrl: string;
  apiUrl: string;
  eventSourceUrl: string;
  uploadUrl: string;
  downloadUrl: string;
  capabilities: string[];
}

export type ErrorKind =
  | "invalidInput"
  | "unauthorized"
  | "twoFactorRequired"
  | "network"
  | "notJmap"
  | "noMailAccount"
  | "server"
  | "keyring"
  | "storage"
  | "needsLogin"
  | "alreadySignedIn"
  | "internal";

export interface CommandError {
  kind: ErrorKind;
  message: string;
}

/** Normalise anything thrown by `invoke` into a CommandError. */
export function toCommandError(e: unknown): CommandError {
  if (typeof e === "object" && e !== null && "kind" in e && "message" in e) {
    return e as CommandError;
  }
  return { kind: "internal", message: String(e) };
}

export const appInfo = (): Promise<AppInfo> => invoke<AppInfo>("app_info");

export const getAccount = (): Promise<Account | null> => invoke<Account | null>("get_account");

export const loginBasic = (server: string, username: string, password: string): Promise<Account> =>
  invoke<Account>("login_basic", { server, username, password });

export const connectAccount = (): Promise<Account> => invoke<Account>("connect_account");

export const logout = (): Promise<void> => invoke<void>("logout");
