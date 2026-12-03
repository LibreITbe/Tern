# Tern push relay (Firebase)

Delivers "new mail" pushes from any Stalwart (or other JMAP) server to Tern on Android, with no
extra app on the phone. It speaks the [Bulwark relay](https://github.com/bulwarkmail/relay)
protocol, so the app can use this relay or a self-hosted Bulwark relay alike.

How it works: the app registers its Firebase token here under a random subscription id and
creates a JMAP `PushSubscription` on its mail server pointing to
`…/api/push/jmap/<id>?k=<push key>`. The mail server posts `StateChange` objects; the relay
sends a data-only Firebase message (account id + state strings, **no mail content**) and the app
syncs. Firestore holds only `hashed id → device token, label, key hashes`.

## Deploy (once)

Needs the Firebase **Blaze** plan (pay as you go; the free tier — 2 million calls a month and
Firestore's daily free reads/writes — covers a lot of phones). Set a budget alert in Google
Cloud Billing; Google has no hard spending cap.

```sh
npm install -g firebase-tools
firebase login
cd push/firebase
firebase use --add            # pick the Firebase project that has the Tern Beta Android app
firebase firestore:databases:create "(default)" --location=europe-west1   # first time only
cd functions && npm ci && npm test && cd ..
firebase deploy --only functions,firestore
```

The relay's URL is then `https://europe-west1-<project-id>.cloudfunctions.net/relay`
(`firebase functions:list` shows it). Put it in Tern Beta (Settings › Notifications › Push
relay) or give it to the developer as the app's default.

No service-account key is needed: the function runs as the project's own service account.

## Endpoints (Bulwark relay protocol)

| | |
|---|---|
| `POST /api/push/register` | `{subscriptionId, fcmToken, accountLabel, secret}` → `{ok, owned}` |
| `DELETE /api/push/register/:id` | `Authorization: Bearer <secret>` |
| `GET /api/push/verify/:id` | `Authorization: Bearer <secret>` → `{verificationCode}` |
| `GET /api/push/active/:id` | `{active}` |
| `POST /api/push/jmap/:id?k=<push key>` | from the mail server: `PushVerification` / `StateChange` |
| `GET /api/health` | `{ok: true}` |

Push key = base64url(SHA-256(`"bulwark-relay-push-key-v1:" + secret`)), unpadded.

## Test

`cd functions && npm test` (Node's test runner, an in-memory store; no Firebase needed).
