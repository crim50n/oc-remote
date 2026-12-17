# OC Remote Android push relay

A standalone, stateless Cloudflare Worker for Android devices. It relays OpenCode
v2 notifications to Firebase Cloud Messaging (FCM); it does not need access to
your OpenCode server. There are no runtime dependencies, databases, APNs routes,
legacy v1 routes, or plaintext notification routes.

## Deploy your own

1. Use a Firebase Android app that matches the package name of your OC Remote
   build. Configure that build for this Firebase project and your relay's
   **HTTPS origin** (no path). A relay cannot send to a token belonging to
   another Firebase project, and the Firebase service-account private key must
   never be placed in the Android build or on the OpenCode server.
2. Enable the Firebase Cloud Messaging API. Use a dedicated Google service
   account with `cloudmessaging.messages.create` in the target project (included
   in `roles/firebasecloudmessaging.admin`, Firebase Cloud Messaging API Admin).
   Do not grant a general Owner, Editor or Firebase Admin role just to send
   messages.
3. Use a current [Wrangler](https://developers.cloudflare.com/workers/wrangler/)
   release. In `push-relay/wrangler.jsonc`, review the Worker name and the three
   `namespace_id` values: choose IDs unique in your Cloudflare account to avoid
   sharing counters. By default the Worker uses `workers.dev`. To use a Custom
   Domain, configure the domain for the Worker and use that HTTPS origin in the
   app. Keep the hostname stable: existing callbacks contain it. Do not
   redirect `/v2/register` or `/v2/notify/…`.
4. Put the following bindings in Cloudflare Worker **secrets**. For a first
   deployment, supply them together with the code using a private JSON or
   dotenv file outside the repository. Never commit the file or the original
   Google key JSON. `SEAL_KEY` can be generated with `openssl rand -base64 32`;
   store it in your secret manager. Use independent seal keys for test and
   production.

   | Binding | Value |
   | --- | --- |
   | `SEAL_KEY` | Standard padded base64 of 32 random bytes; seals and opens callback URLs. |
   | `FCM_PROJECT_ID` | Firebase project ID of the installed app, not the package name or sender ID. |
   | `FCM_CLIENT_EMAIL` | `client_email` from your dedicated Google service account. |
   | `FCM_PRIVATE_KEY` | `private_key` from that account's key JSON: PKCS#8 PEM with literal or escaped newlines. |
   | `SEAL_KEY_PREVIOUS` | Optional previous seal key, for opening existing URLs during rotation. |

   For an authorized operator, from `push-relay/`:

   ```sh
   npx wrangler@latest deploy --secrets-file /private/path/relay-secrets.json
   ```

   If deployment is managed elsewhere, set these names in the Worker secret
   store. The config requires the four mandatory secret bindings on deploy.
   The Worker signs RS256 service-account assertions, exchanges them at Google's
   OAuth endpoint for the `firebase.messaging` scope, and caches the access
   token in isolate memory for up to 50 minutes (or less if Google supplies a
   shorter lifetime). It sends only to the FCM HTTP v1 project endpoint, does
   not follow redirects, and does not retry inline.
5. Let the compatible OpenCode server make outbound HTTPS requests to the relay.
   Discover native support using `GET /api/experimental/push` on the **OpenCode
   server**. No relay account or inbound connection to the server is needed to
   deliver notifications. The app still needs server connectivity to open the
   session or act on a notification. Keep the app's SSE fallback for
   unsupported servers, missing Firebase configuration, or devices without
   working Google Play services.

`GET /` and `HEAD /` check that the Worker responds. Neither the health route
nor successful registration verifies FCM permissions or real device delivery.
Validate those separately on a test build/device before depending on push.

### Key rotation

Set `SEAL_KEY_PREVIOUS` to the current secret and replace `SEAL_KEY` with a
fresh 32-byte key. Apply both together with Worker secrets. New URLs use the
new key; URLs made with the prior key continue working. Keep the previous key
for 30 days **after the last version that issued URLs with that key is retired**,
then remove it. Only one previous key is supported. Removing a key early (for
example if compromised) invalidates all its outstanding callbacks and requires
devices to register again.

## Wire contract

**Android → Worker:** `POST /v2/register` with JSON
`{"token":"<FCM token>","environment":"fcm","ref":"<device ID>"}`. FCM tokens are
case-sensitive, 100–512 characters from `A-Z a-z 0-9 _ : -`. A relay ref is
1–64 characters from `A-Z a-z 0-9 -`; use a lowercase UUID so it can also
serve as OpenCode's `deviceID`. The body limit is 1 KiB. Success (`200`)
returns `{"callbackURL":"https://…/v2/notify/<sealed>","expiresAt":"<ISO-8601 UTC>"}`.
The capability lasts 30 days: unpadded base64url of `0x03 || 12-byte IV ||
AES-256-GCM ciphertext || 16-byte tag`; AAD is `opencode-notify-route-v2`.
Only the relay holds its sealing key. The encrypted capability contains the
token, environment, ref and expiry, not a notification decryption key.

**Android → OpenCode:** The app sends `callbackURL`, `expiresAt` converted to
Unix **milliseconds**, and its public key in the authenticated
`PUT /api/experimental/push/device/:deviceID`, with Android platform and device
settings. It sends no FCM token. The relay uses the `ref` sealed at registration
for FCM routing; use the same ref as the `deviceID` used by the device and server
for key agreement.

**OpenCode → Worker:** `POST /v2/notify/<sealed>` with JSON `{ "box": "…" }`
for alerts or `{ "box": "…", "silent": true }` for clears. The Worker also
accepts `silent: false` and the upstream compatibility form `{}` (generic, with
no routing or session data). Other fields, including plaintext, are rejected.
The body limit is 8 KiB. A box is canonical standard base64, padded where
required, of a 12-byte IV, ciphertext and 16-byte tag, totaling 29–2,700 bytes.
The box is end-to-end encrypted by OpenCode for the phone. The relay only
checks the box's encoding and size.

**Worker → FCM:** a data-only message (no `notification` field) with
`android.ttl: "3600s"` and `android.priority: "HIGH"` (`"NORMAL"` for silent
clears). The encrypted payload is the JSON string `{"v":2,"ref":"…","box":"…"}`
at `message.data.opencode`. The generic message has no `data`. A silent clear
may be delayed by Android; delivery and order are not guaranteed.

This follows the upstream registration-token and AndroidConfig contract. It
does not yet accept Firebase Installation IDs (FIDs). Track Google's
[FCM registration guidance](https://firebase.google.com/docs/cloud-messaging/android/get-started#access-firebase-installation-id)
before switching the Android SDK or its registration mode.

Notify responses:

| HTTP | Body | Meaning |
| --- | --- | --- |
| `202` | `{"status":"sent"}` | FCM accepted the send, not a delivery receipt. |
| `404` | `{"error":"not_found"}` | Unknown, tampered, or unsupported callback. |
| `410` | `{"status":"expired"}` or `{"status":"gone"}` | Authenticated expiry or confirmed dead FCM token. |
| `400`, `413` | `{"error":"invalid_request"}` or `{"error":"too_large"}` | Invalid or oversized request. |
| `429` | `{"error":"rate_limited"}` | Relay rate limit reached. |
| `500`, `502` | `{"error":"unavailable"}` or `{"status":"failed"}` | Relay or FCM failure. |

OpenCode removes registrations only on `404`/`410` and handles the retries
itself. A missing Firebase project, permission errors, quota errors and
malformed FCM responses are not dead tokens. Google must explicitly report
`UNREGISTERED` on a `404` or an FCM-specific `INVALID_ARGUMENT` on a `400`
without a `BadRequest` detail to produce `410 gone`.

## Abuse limits and privacy

- Cloudflare rate limit bindings cap registration at 10 per minute per device,
  notifications at 20 per minute per device (including silent and generic),
  and total FCM sends at 300 per minute. Per-device keys use a SHA-256 digest
  of the operation and exact token. These are approximate **per Cloudflare
  location** limits, not global quotas. For a public deployment, also consider
  edge request-rate controls for invalid traffic and monitor Google quotas;
  the shared send limit can temporarily affect legitimate senders.
- The Worker writes no request logs and has no persistent storage. Keep
  Cloudflare observability and any proxy or account logging disabled or
  configured to exclude callback URLs, bodies and credentials. Cloudflare sees
  the FCM token when it handles requests; Google sees the token, ref, ciphertext
  and delivery metadata. Neither obtains the session content from the encrypted box.
- The callback URL is a **bearer send capability**. Never share it, put it in
  analytics, or make it public. Someone who obtains it could send a generic
  alert or replay a captured encrypted box until it expires. It does not let
  them decrypt notifications or access a session. Removing a device from
  OpenCode makes that server stop sending; this stateless relay does not
  individually revoke already issued URLs. An FCM token revoked in Firebase or
  a removed seal key also stops sends.

## Offline checks

Run `node --test` from `push-relay/` with Node.js 22 or later. No dependencies,
credentials, listening port, or network are needed. Fixtures cover the v2
capability and encrypted-box layouts with Node crypto independent of the Worker,
FCM message shape, signed OAuth, key rotation, validation, limits and failure
status handling. They do not test Cloudflare binding enforcement or FCM delivery.

Protocol references:
[OpenCode Mobile relay at `afd5244`](https://github.com/anomalyco/opencode-mobile/tree/afd5244f3a0b08ab4f45f9671597527185578221/relay)
(MIT, adapted in this Worker; see [LICENSE](LICENSE)) and
[OpenCode core push at `1bd6c99`](https://github.com/anomalyco/opencode/tree/1bd6c99484c787138ee5055d111d6cd1f4b83e9e/packages/core/src/push)
([message contract](https://github.com/anomalyco/opencode/blob/1bd6c99484c787138ee5055d111d6cd1f4b83e9e/specs/v2/push.md)).
