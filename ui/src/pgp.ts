// OpenPGP commands (see src-tauri/src/pgp.rs). Secret keys never reach the
// UI except as a file the user saves; passphrases are passed through once.
import { invoke } from "@tauri-apps/api/core";

export interface KeyInfo {
  fingerprint: string;
  userIds: string[];
  emails: string[];
  algorithm: string;
  created: number;
  expires: number | null;
  revoked: boolean;
  canEncrypt: boolean;
  canSign: boolean;
}

export interface OwnKey {
  fingerprint: string;
  email: string;
  protected: boolean;
  unlocked: boolean;
  /** The private half is gone from the keyring. */
  missing: boolean;
  info: KeyInfo | null;
}

export interface PgpPrefs {
  autocrypt: boolean;
  signByDefault: boolean;
}

export interface PgpOverview {
  ownKeys: OwnKey[];
  prefs: PgpPrefs;
}

export interface ContactKey {
  email: string;
  fingerprint: string;
  verified: boolean;
  source: "import" | "autocrypt" | "wkd";
  updatedAt: number;
  previousFingerprint: string | null;
  pendingFingerprint: string | null;
  info: KeyInfo | null;
}

export type PgpProblem =
  | { kind: "noKey" }
  | { kind: "locked"; fingerprint: string; userId: string }
  | { kind: "failed"; message: string };

export interface PgpSignature {
  state: "good" | "bad" | "unknownKey";
  fingerprint: string | null;
  signer: string | null;
  verified: boolean;
  matchesSender: boolean;
  /** S/MIME: who issued the signer's certificate. */
  issuer?: string | null;
  /** S/MIME: a known authority vouches for the certificate, it expired, or neither. */
  trust?: "trusted" | "expired" | "unknown" | null;
}

export interface PgpView {
  encrypted: boolean;
  decrypted: boolean;
  problem: PgpProblem | null;
  signature: PgpSignature | null;
  atRest?: boolean;
  /** S/MIME (certificates) rather than OpenPGP. */
  smime?: boolean;
}

export interface RecipientStatus {
  ownKey: string | null;
  locked: boolean;
  missing: string[];
  changed: string[];
  signByDefault: boolean;
}

export interface AtRest {
  enabled: boolean;
  fingerprint: string | null;
}

export type KeyKind = "curve25519" | "rsa4096";

export const pgpOverview = (account: string) => invoke<PgpOverview>("pgp_overview", { account });
export const pgpGenerate = (account: string, name: string, email: string, kind: KeyKind, passphrase: string | null) =>
  invoke<OwnKey>("pgp_generate", { account, name, email, kind, passphrase });
export const pgpImportSecret = (account: string, email: string | null, armored: string, passphrase: string | null) =>
  invoke<OwnKey>("pgp_import_secret", { account, email, armored, passphrase });
export const pgpDeleteOwn = (account: string, fingerprint: string) => invoke<void>("pgp_delete_own", { account, fingerprint });
export const pgpUnlock = (account: string, fingerprint: string, passphrase: string, remember: boolean) =>
  invoke<void>("pgp_unlock", { account, fingerprint, passphrase, remember });
export const pgpLockAll = () => invoke<void>("pgp_lock_all");
export const pgpExportPublic = (account: string, fingerprint: string) => invoke<string>("pgp_export_public", { account, fingerprint });
export const pgpSavePublic = (account: string, fingerprint: string) => invoke<string | null>("pgp_save_public", { account, fingerprint });
export const pgpSaveSecret = (account: string, fingerprint: string) => invoke<string | null>("pgp_save_secret", { account, fingerprint });
export const pgpContactKeys = () => invoke<ContactKey[]>("pgp_contact_keys");
export const pgpImportPublic = (armored: string) => invoke<string[]>("pgp_import_public", { armored });
export const pgpSetVerified = (email: string, fingerprint: string, verified: boolean) =>
  invoke<void>("pgp_set_verified", { email, fingerprint, verified });
export const pgpDeleteKey = (email: string) => invoke<void>("pgp_delete_key", { email });
export const pgpKeyChange = (email: string, accept: boolean) => invoke<void>("pgp_key_change", { email, accept });
export const pgpSetPrefs = (prefs: PgpPrefs) => invoke<void>("pgp_set_prefs", { prefs });
export const pgpLookupWkd = (email: string) => invoke<ContactKey>("pgp_lookup_wkd", { email });
export const pgpRecipientStatus = (account: string, from: string, recipients: string[]) =>
  invoke<RecipientStatus>("pgp_recipient_status", { account, from, recipients });
export const pgpAtRest = (account: string) => invoke<AtRest | null>("pgp_at_rest", { account });
export const pgpEnableAtRest = (account: string, fingerprint: string) => invoke<void>("pgp_enable_at_rest", { account, fingerprint });
export const pgpDisableAtRest = (account: string) => invoke<void>("pgp_disable_at_rest", { account });

/** "ABCD 1234 …" in groups of four, for comparing by eye. */
export function groupedFingerprint(fp: string): string {
  return (fp.match(/.{1,4}/g) ?? []).join(" ");
}

/** A decrypted message's part (memory only): no Save to Files, no previews from the server. */
export const isDecryptedPart = (blobId: string) => blobId.startsWith("pgp:");
