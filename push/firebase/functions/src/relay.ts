// Tern's push relay: the Bulwark relay protocol (github.com/bulwarkmail/relay) on Firebase.
//
// The app creates a JMAP PushSubscription on its mail server whose URL points here
// (`/api/push/jmap/<subscriptionId>?k=<push key>`), and registers its Firebase token
// under the same subscription id. The mail server then posts StateChange and
// PushVerification objects; the relay forwards a data-only Firebase message to the
// phone, which wakes up and syncs. No mail content passes through: only account ids
// and state strings. Subscription ids are stored hashed.
import { createHash, timingSafeEqual } from "node:crypto";

export interface Record {
  token: string;
  label: string;
  /** SHA-256 (hex) of the registration secret, if any (Bearer auth for verify/delete). */
  secretHash: string | null;
  /** The push key the mail server must present (`?k=`), if a secret was given. */
  pushKey: string | null;
  verificationCode: string | null;
  codeCollectedAt: number | null;
  createdAt: number;
  lastPushAt: number | null;
}

export interface Store {
  get(key: string): Promise<Record | null>;
  put(key: string, r: Record): Promise<void>;
  delete(key: string): Promise<void>;
}

export interface Message {
  token: string;
  data: { [k: string]: string };
  highPriority: boolean;
}

/** Sends one message; returns false when the token is gone (the record is then dropped). */
export type Sender = (m: Message) => Promise<boolean>;

export interface Request {
  method: string;
  /** Path without the query, e.g. `/api/push/register`. */
  path: string;
  query: { [k: string]: string | undefined };
  headers: { [k: string]: string | undefined };
  body: unknown;
  rawLength: number;
}

export interface Response {
  status: number;
  body: unknown;
}

export const MAX_BODY = 64 * 1024;
const SECRET = /^[A-Za-z0-9_-]{32,128}$/;
const ID = /^[A-Za-z0-9_-]{16,128}$/;
const TOKEN = /^[A-Za-z0-9_:\-.]{20,4096}$/;

export const sha256 = (s: string) => createHash("sha256").update(s, "utf8").digest();
export const keyOf = (subscriptionId: string) => sha256("tern-relay-id:" + subscriptionId).toString("hex");

/** base64url(SHA-256("bulwark-relay-push-key-v1:" + secret)), unpadded (43 chars). */
export function pushKey(secret: string): string {
  return sha256("bulwark-relay-push-key-v1:" + secret).toString("base64url");
}

/** First 16 bytes of SHA-256(subscriptionId), base64url: tells the app which subscription spoke. */
export const subTag = (subscriptionId: string) => sha256(subscriptionId).subarray(0, 16).toString("base64url");

function same(a: string, b: string): boolean {
  const x = Buffer.from(a), y = Buffer.from(b);
  return x.length === y.length && timingSafeEqual(x, y);
}

function bearer(h: { [k: string]: string | undefined }): string | null {
  const v = h["authorization"];
  return v && v.startsWith("Bearer ") ? v.slice(7).trim() : null;
}

const ok = (body: unknown = { ok: true }): Response => ({ status: 200, body });
const err = (status: number, error: string): Response => ({ status, body: { error } });

/** May this caller see / remove the record? Records made without a secret are open. */
function allowed(r: Record, h: { [k: string]: string | undefined }): boolean {
  if (!r.secretHash) return true;
  const b = bearer(h);
  return !!b && same(sha256(b).toString("hex"), r.secretHash);
}

export async function handle(req: Request, store: Store, send: Sender, now = Date.now()): Promise<Response> {
  if (req.rawLength > MAX_BODY) return err(413, "too large");
  // cloudfunctions.net URLs carry the function name first; Cloud Run URLs don't.
  const parts = req.path.replace(/\/+$/, "").split("/").filter(Boolean);
  if (parts[0] === "relay") parts.shift();
  // api push <what> [id]
  if (parts[0] !== "api") return err(404, "not found");
  if (parts[1] === "health" && req.method === "GET") return ok();
  if (parts[1] !== "push") return err(404, "not found");
  const what = parts[2];
  const id = parts[3];

  if (what === "register" && req.method === "POST" && !id) return register(req.body, store, now);
  if (what === "register" && req.method === "DELETE" && id) {
    if (!ID.test(id)) return err(400, "bad id");
    const r = await store.get(keyOf(id));
    if (!r) return ok();
    if (!allowed(r, req.headers)) return err(403, "forbidden");
    await store.delete(keyOf(id));
    return ok();
  }
  if (what === "verify" && req.method === "GET" && id) {
    if (!ID.test(id)) return err(400, "bad id");
    const r = await store.get(keyOf(id));
    if (!r) return ok({ verificationCode: null });
    if (!allowed(r, req.headers)) return err(403, "forbidden");
    if (r.verificationCode && !r.codeCollectedAt) await store.put(keyOf(id), { ...r, codeCollectedAt: now });
    return ok({ verificationCode: r.verificationCode });
  }
  if (what === "active" && req.method === "GET" && id) {
    if (!ID.test(id)) return err(400, "bad id");
    const r = await store.get(keyOf(id));
    const active = !!r && (r.lastPushAt !== null || r.codeCollectedAt !== null || now - r.createdAt < 10 * 60_000);
    return ok({ active });
  }
  if (what === "jmap" && req.method === "POST" && id) return jmap(id, req, store, send, now);
  return err(404, "not found");
}

async function register(body: unknown, store: Store, now: number): Promise<Response> {
  const b = (body ?? {}) as { [k: string]: unknown };
  const id = b.subscriptionId, token = b.fcmToken, label = b.accountLabel ?? "", secret = b.secret;
  if (typeof id !== "string" || !ID.test(id)) return err(400, "bad subscriptionId");
  if (typeof token !== "string" || !TOKEN.test(token)) return err(400, "bad fcmToken");
  if (typeof label !== "string" || label.length > 120) return err(400, "bad accountLabel");
  if (secret !== undefined && secret !== null && (typeof secret !== "string" || !SECRET.test(secret))) return err(400, "bad secret");
  if (typeof secret === "string" && id.length < 40) return err(409, "id too short for a secret");
  const key = keyOf(id);
  const old = await store.get(key);
  if (old && old.secretHash) {
    // Only the holder of the secret may replace a secret-bound record.
    if (typeof secret !== "string" || !same(sha256(secret).toString("hex"), old.secretHash)) return err(403, "forbidden");
  }
  await store.put(key, {
    token,
    label,
    secretHash: typeof secret === "string" ? sha256(secret).toString("hex") : null,
    pushKey: typeof secret === "string" ? pushKey(secret) : null,
    verificationCode: null,
    codeCollectedAt: null,
    createdAt: now,
    lastPushAt: old?.lastPushAt ?? null,
  });
  return ok(typeof secret === "string" ? { ok: true, owned: true } : { ok: true });
}

async function jmap(id: string, req: Request, store: Store, send: Sender, now: number): Promise<Response> {
  if (!ID.test(id)) return err(400, "bad id");
  const key = keyOf(id);
  const r = await store.get(key);
  if (!r) return err(404, "unknown subscription");
  if (r.pushKey && !same(req.query["k"] ?? "", r.pushKey)) return err(403, "forbidden");
  const b = (req.body ?? {}) as { [k: string]: unknown };
  const type = b["@type"];

  if (type === "PushVerification") {
    const code = b.verificationCode;
    if (typeof code !== "string" || code.length < 1 || code.length > 512 || !/^[\x20-\x7e]+$/.test(code)) return err(400, "bad code");
    if (r.verificationCode !== code) await store.put(key, { ...r, verificationCode: code, codeCollectedAt: null });
    return ok();
  }
  if (type === "StateChange") {
    const changed = b.changed;
    if (!changed || typeof changed !== "object") return err(400, "bad changed");
    const accounts = Object.keys(changed as object);
    // New mail (EmailDelivery) is urgent; other changes can wait for the phone's next window.
    const urgent = accounts.some((a) => {
      const types = (changed as { [k: string]: unknown })[a];
      return !!types && typeof types === "object" && "EmailDelivery" in (types as object);
    });
    let data: { [k: string]: string } = {
      kind: "jmap-state-change",
      accountLabel: r.label,
      accountId: accounts[0] ?? "",
      changed: JSON.stringify(changed),
      emailIds: "[]",
      sub: subTag(id),
    };
    // Stay well under Firebase's 4 KB data limit.
    if (JSON.stringify(data).length > 3000) data = { ...data, changed: "{}" };
    const delivered = await send({ token: r.token, data, highPriority: urgent });
    if (!delivered) {
      await store.delete(key);
      return err(410, "device gone");
    }
    await store.put(key, { ...r, lastPushAt: now });
    return ok();
  }
  return err(400, "unknown @type");
}
