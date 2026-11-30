// S/MIME commands (see src-tauri/src/smime.rs). The private key goes from the
// .p12 file straight to Rust (and the OS keyring); the password is passed once.
import { invoke } from "@tauri-apps/api/core";

export interface SmimeCert {
  fingerprint: string;
  emails: string[];
  subject: string;
  issuer: string;
  /** Unix seconds. */
  notAfter: number;
  /** A known authority vouches for it ("trusted"), it ran out ("expired"), or neither. */
  trust: "trusted" | "expired" | "unknown";
  /** Someone else's: collected from their signed mail, or imported. */
  source: "mail" | "import" | null;
}

export interface SmimeOverview {
  own: SmimeCert[];
  contacts: SmimeCert[];
}

export interface SmimeStatus {
  /** The sender's certificate (signing possible). */
  own: string | null;
  /** Recipients without a certificate (encrypting needs every one). */
  missing: string[];
}

export const smimeOverview = (account: string) => invoke<SmimeOverview>("smime_overview", { account });

export const smimeImportIdentity = (account: string, data: Uint8Array, password: string) =>
  invoke<SmimeCert>("smime_import_identity", { account, data: Array.from(data), password });

export const smimeDeleteOwn = (account: string, fingerprint: string) => invoke<void>("smime_delete_own", { account, fingerprint });

export const smimeImportCert = (data: Uint8Array) => invoke<SmimeCert[]>("smime_import_cert", { data: Array.from(data) });

export const smimeDeleteCert = (email: string) => invoke<void>("smime_delete_cert", { email });

export const smimeStatus = (account: string, from: string, recipients: string[]) =>
  invoke<SmimeStatus>("smime_status", { account, from, recipients });
