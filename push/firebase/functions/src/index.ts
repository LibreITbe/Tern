// Firebase entry point: one HTTPS function `relay` serving /api/push/* (see relay.ts).
import { onRequest } from "firebase-functions/v2/https";
import { initializeApp } from "firebase-admin/app";
import { getFirestore } from "firebase-admin/firestore";
import { getMessaging } from "firebase-admin/messaging";
import { handle, Record, Store, Sender } from "./relay";

initializeApp();
const db = getFirestore();
const subs = db.collection("subscriptions");

const store: Store = {
  async get(key) {
    const d = await subs.doc(key).get();
    return d.exists ? (d.data() as Record) : null;
  },
  async put(key, r) {
    await subs.doc(key).set(r);
  },
  async delete(key) {
    await subs.doc(key).delete();
  },
};

const send: Sender = async (m) => {
  try {
    await getMessaging().send({
      token: m.token,
      data: m.data,
      android: { priority: m.highPriority ? "high" : "normal", ttl: 6 * 60 * 60 * 1000 },
    });
    return true;
  } catch (e) {
    const code = (e as { code?: string }).code ?? "";
    if (code === "messaging/registration-token-not-registered" || code === "messaging/invalid-registration-token") return false;
    throw e;
  }
};

export const relay = onRequest(
  // Close to most Tern users; small and cheap. Scale to zero when idle.
  { region: "europe-west1", memory: "256MiB", maxInstances: 10, concurrency: 40, invoker: "public" },
  async (req, res) => {
    try {
      const raw = (req as unknown as { rawBody?: Buffer }).rawBody;
      const r = await handle(
        {
          method: req.method,
          path: req.path,
          query: Object.fromEntries(Object.entries(req.query).map(([k, v]) => [k, typeof v === "string" ? v : undefined])),
          headers: { authorization: req.get("authorization") ?? undefined },
          body: req.body,
          rawLength: raw?.length ?? 0,
        },
        store,
        send,
      );
      res.status(r.status).json(r.body);
    } catch (e) {
      console.error("relay error", (e as Error).message);
      res.status(500).json({ error: "internal" });
    }
  },
);
