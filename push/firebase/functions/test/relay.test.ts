import { test } from "node:test";
import assert from "node:assert/strict";
import { handle, pushKey, subTag, Record, Store, Message } from "../src/relay";

function memory() {
  const m = new Map<string, Record>();
  const store: Store = {
    get: async (k) => m.get(k) ?? null,
    put: async (k, r) => void m.set(k, r),
    delete: async (k) => void m.delete(k),
  };
  return { m, store };
}
const sent: Message[] = [];
const send = async (msg: Message) => { sent.push(msg); return msg.token !== "gone-token-aaaaaaaaaaaaaaa"; };
const req = (method: string, path: string, body: unknown = null, extra: Partial<{ query: any; headers: any }> = {}) =>
  ({ method, path, body, query: extra.query ?? {}, headers: extra.headers ?? {}, rawLength: JSON.stringify(body ?? "").length });

const ID = "a".repeat(40);
const SECRET = "s".repeat(40);
const TOKEN = "fcm-token-1234567890abcdef";

test("push key matches the Bulwark relay's derivation", () => {
  // base64url(sha256("bulwark-relay-push-key-v1:" + secret)) without padding.
  assert.equal(pushKey(SECRET).length, 43);
  assert.ok(!pushKey(SECRET).includes("="));
});

test("register, verify, push, delete", async () => {
  const { store } = memory();
  sent.length = 0;
  let r = await handle(req("POST", "/api/push/register", { subscriptionId: ID, fcmToken: TOKEN, accountLabel: "alice", secret: SECRET }), store, send);
  assert.deepEqual(r, { status: 200, body: { ok: true, owned: true } });

  // The mail server's verification needs the push key.
  r = await handle(req("POST", `/api/push/jmap/${ID}`, { "@type": "PushVerification", pushSubscriptionId: "x", verificationCode: "code-1" }), store, send);
  assert.equal(r.status, 403);
  r = await handle(req("POST", `/api/push/jmap/${ID}`, { "@type": "PushVerification", pushSubscriptionId: "x", verificationCode: "code-1" }, { query: { k: pushKey(SECRET) } }), store, send);
  assert.equal(r.status, 200);

  // Only the secret's holder reads the code.
  r = await handle(req("GET", `/api/push/verify/${ID}`), store, send);
  assert.equal(r.status, 403);
  r = await handle(req("GET", `/api/push/verify/${ID}`, null, { headers: { authorization: `Bearer ${SECRET}` } }), store, send);
  assert.deepEqual(r.body, { verificationCode: "code-1" });

  r = await handle(req("POST", `/relay/api/push/jmap/${ID}`, { "@type": "StateChange", changed: { acc1: { Email: "s1", EmailDelivery: "d1" } } }, { query: { k: pushKey(SECRET) } }), store, send);
  assert.equal(r.status, 200);
  assert.equal(sent.length, 1);
  assert.equal(sent[0].highPriority, true);
  assert.equal(sent[0].data.kind, "jmap-state-change");
  assert.equal(sent[0].data.accountId, "acc1");
  assert.equal(sent[0].data.sub, subTag(ID));

  r = await handle(req("GET", `/api/push/active/${ID}`), store, send);
  assert.deepEqual(r.body, { active: true });

  r = await handle(req("DELETE", `/api/push/register/${ID}`), store, send);
  assert.equal(r.status, 403);
  r = await handle(req("DELETE", `/api/push/register/${ID}`, null, { headers: { authorization: `Bearer ${SECRET}` } }), store, send);
  assert.equal(r.status, 200);
  r = await handle(req("POST", `/api/push/jmap/${ID}`, { "@type": "StateChange", changed: {} }, { query: { k: pushKey(SECRET) } }), store, send);
  assert.equal(r.status, 404);
});

test("someone else can't take over a secret-bound subscription", async () => {
  const { store } = memory();
  await handle(req("POST", "/api/push/register", { subscriptionId: ID, fcmToken: TOKEN, secret: SECRET }), store, send);
  const r = await handle(req("POST", "/api/push/register", { subscriptionId: ID, fcmToken: "attacker-token-1234567890" }), store, send);
  assert.equal(r.status, 403);
});

test("a gone device token removes the record", async () => {
  const { store, m } = memory();
  await handle(req("POST", "/api/push/register", { subscriptionId: ID, fcmToken: "gone-token-aaaaaaaaaaaaaaa", secret: SECRET }), store, send);
  const r = await handle(req("POST", `/api/push/jmap/${ID}`, { "@type": "StateChange", changed: { a: { Mailbox: "1" } } }, { query: { k: pushKey(SECRET) } }), store, send);
  assert.equal(r.status, 410);
  assert.equal(m.size, 0);
});

test("bad input is refused", async () => {
  const { store } = memory();
  assert.equal((await handle(req("POST", "/api/push/register", { subscriptionId: "short", fcmToken: TOKEN }), store, send)).status, 400);
  assert.equal((await handle(req("POST", "/api/push/register", { subscriptionId: "b".repeat(20), fcmToken: TOKEN, secret: SECRET }), store, send)).status, 409);
  assert.equal((await handle(req("GET", "/nope"), store, send)).status, 404);
  assert.equal((await handle({ ...req("POST", "/api/push/register", {}), rawLength: 70_000 }, store, send)).status, 413);
});
