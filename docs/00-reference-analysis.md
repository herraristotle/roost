# 00 — Reference analysis

**Phase 0 deliverable.** No code was written for this document. Every claim below was checked
against the source trees in `/home/sysadmin/sms/`, not against the projects' READMEs. Where a
README claims something the code does not do, that is called out explicitly — three of the four
projects overstate their MMS support.

Working name for our project: **Roost** (`/home/sysadmin/sms/roost/`). The name is provisional;
nothing in the design depends on it.

Reference revisions at time of analysis:

| Repo | HEAD | Last commit |
|---|---|---|
| `android-sms-gateway` | `0abc78b` | 2026-11-26 |
| `httpsms` | — | 2026-11-24 |
| `LibreSMS` | `044e046` | 2026-07-22 |
| `SmsHttpServer` | `1225385` | 2025-08-04 |

---

## 1. Matrix

Legend: ✅ implemented · 🟡 partial / with caveats · ❌ absent

| Dimension | **android-sms-gateway** | **LibreSMS** | **httpsms** | **SmsHttpServer** |
|---|---|---|---|---|
| Language / framework | Kotlin, Android Views + ViewBinding, Koin DI | C# / .NET MAUI (`net10.0-android`), XAML | Go 1.26 (Fiber v3) API + Nuxt 4/Vue web + Kotlin/Compose app | Kotlin, single Activity, NanoHTTPD |
| Build baseline | AGP 8.1.2, Kotlin 1.7.22, Gradle 8.0, compile/target **SDK 33**, min 21 | MAUI 10, min 21, compile/target inherited (API 36) | AGP 9.2.1, Kotlin 2.4.0, compile/target **SDK 37**, min 28 | AGP 8.9.1, Kotlin 1.8.0, compile/target 33, min 21 |
| Server model | ✅ **On-device** Ktor 2.2.4/Netty in `modules/localserver/WebService.kt`, `foregroundServiceType="connectedDevice"`, plus an optional cloud relay mode | ✅ **On-device** `System.Net.HttpListener` on `http://+:8686` (all interfaces) | ❌ No on-device server — cloud queue; phone is a stateless executor woken by FCM | ✅ **On-device** NanoHTTPD, port 8080 hardcoded, lifetime == Activity |
| Auth | ✅ Basic **and** JWT with revocation (`JwtService`), scoped tokens (`AuthScopes`: `messages:send`, `inbox:read`, `settings:write`, `tokens:manage`, …) | ❌ None. Wildcard CORS. `WebhookSecret` exists in config but is **never read** | ✅ User API key + Firebase ID token + `pk_` phone keys with number allow-list | ❌ None |
| Encryption | ✅ `modules/encryption` (RSA + hardened/legacy passphrase providers) for message content; device keys in `modules/device/keys`. **Local mode does not use it** | ❌ None at rest or in transit (cleartext HTTP) | 🟡 AES-256-**CFB, no MAC**, IV from `java.util.Random`, key = SHA-256(passphrase) in SharedPreferences; **attachments and metadata unencrypted** (`Encrypter.kt`) | ❌ None |
| Background strategy | ✅ `dataSync` FGS + boot receiver + wake/wifi locks + WorkManager | ✅ `dataSync` FGS, `START_STICKY`, boot receiver, **unbounded** `PARTIAL_WAKE_LOCK` | ✅ `remoteMessaging` FGS, `START_STICKY`, boot receiver, 15-min heartbeat | ❌ None — dies with the Activity |
| SMS send | ✅ `divideMessage` + `sendTextMessage`/`sendMultipartTextMessage`, **per-part sent + delivered PendingIntents** | 🟡 `SmsManager.Default` only; **both PendingIntents null**, so no delivery reports and no failure detection | ✅ multipart with per-part intents, last part carries the message id | 🟡 no multipart, null intents |
| SMS receive | ✅ `SMS_RECEIVED` observer + `content://sms` observer with high-water mark | 🟡 `SMS_DELIVER` receiver, writes to `content://sms/inbox`; multipart grouped by sender only; **no dedupe** | 🟡 `SMS_RECEIVED` observer, not the default app, no provider writes | ❌ |
| MMS send | ✅ **AOSP `PduComposer` → PDU file → FileProvider → `SmsManager.sendMultimediaMessage`**, per-subscription | 🟡 **Hand-built WAP PDU POSTed to the MMSC directly**; single recipient; network binding is a no-op on modern Android | ✅ klinker `SendReq`/`PduComposer` → `sendMultimediaMessage` (same shape as the gateway) | ❌ |
| MMS receive | 🟡 Parses the WAP push, then **waits for the *default SMS app* to download** and reads `content://mms` (`m_type=132`). **Never calls `downloadMultimediaMessage`** | ❌ Receiver never reads the PDU and never downloads; picks the newest `content://mms` row blindly | ❌ Only handles `RetrieveConf`; `NotificationInd` is logged and dropped; no MMSC fetch | ❌ |
| Multipart + delivery reports | ✅ PDU multipart/related, `MMS_ERROR_*` mapped, SMS delivered intents | 🟡 SMIL + multipart PDU, but `X-Mms-Delivery-Report: No` and no `m-send.conf` parsing | ✅ multipart SMS intents; MMS sent intent only | ❌ |
| Multi-SIM | ✅ `SubscriptionsHelper` (enumerate, `getSubscriptionId(simNumber)`, `createForSubscriptionId`, `sub_id` on receive) — **not needed for us: single eSIM** | ❌ Default SIM only | ✅ 2 slots | ❌ |
| Inbox sync / backfill | ✅ Content observers over `content://sms` and `content://mms` with `_id` watermarks; no destructive reads | 🟡 `read=0` query that **marks rows read before the client acks** — destructive, SMS only | ❌ No local store; provider untouched | ❌ |
| Webhooks / events | ✅ 16 events incl. `mms:received`/`mms:downloaded`/batch, **HMAC-SHA256 `X-Signature`**, durable queue + worker | 🟡 GET with payload in the query string (base64 attachments inline), no retry, no signing | ✅ CloudEvents JSON + HS256 JWT bearer (`aud`=URL, 10-min exp); 2 attempts, no delivery log | ❌ |
| Realtime to clients | ❌ No SSE/WebSocket in the local server (webhooks only) | ❌ | ✅ Pusher → web only | ❌ |
| Tests | ✅ 28 files: state machine, MMS parser, webhook queue, encryption providers, MMS storage (instrumented) | ❌ None | ✅ 239 Go tests + WireMock FCM + a real HTTPS "adapter emulator" | ❌ None |
| License | **Apache-2.0** (AOSP PDU files also Apache-2.0) | **No LICENSE file**; README *claims* MIT | **AGPL-3.0** | **No LICENSE file** |
| Maintenance | Very active, 249 Kotlin files, frequent releases | 33 commits over 2 months, solo hobby project, v1.2.2 | Very active (2 969 commits), single maintainer | 2 commits, abandoned tutorial |

---

## 2. Licences and what reuse they permit

| Project | Licence | Copy code? | Port / reimplement? | Notes |
|---|---|---|---|---|
| `android-sms-gateway` | Apache-2.0 | **Yes**, with `NOTICE` + attribution | Yes | Compatible with a permissive or copyleft project of our own. Its `modules/mms/pdu/aosp/*` are AOSP files (Apache-2.0) — keep the AOSP headers intact. |
| `httpsms` | **AGPL-3.0** | **No** | Ideas only | AGPL §13 would force us to publish the source of anything we expose over a network. Even "just the webhook design" copied file-for-file would contaminate. Read it, then write our own. |
| `LibreSMS` | **None** (README says MIT, no licence file exists) | **No** | Ideas only | Default copyright applies: all rights reserved. The MIT claim in `README.md` is not a grant we can rely on. |
| `SmsHttpServer` | **None** | **No** | No | Nothing worth taking anyway. |

**Our licence: Apache-2.0.** It is the only choice that is simultaneously compatible with the one
codebase we may legally copy (the gateway / AOSP PDU code) and with our own preference for a
permissive licence. `THIRD_PARTY_NOTICES` will carry: AOSP MMS PDU (`Apache-2.0`), the gateway
(`Apache-2.0`), and a plain acknowledgement (not a licence obligation) for the AGPL and unlicensed
projects we learned from.

---

## 3. Best idea from each, and the weakness to avoid

### android-sms-gateway — **borrow the MMS send path wholesale**

`modules/mms/MmsSender.kt` is the single most valuable artefact in all four repos. It does exactly
what AOSP and Google Messages do:

1. build a `SendReq` with the AOSP `PduComposer` (multi-recipient `to[]`, optional subject, optional
   explicit `from`, `text/plain` part + attachment parts with `contentLocation`/`contentId`/`name`);
2. write the PDU to `filesDir/mms-out/<sha256(id)>.pdu`;
3. hand it to the platform as a `FileProvider` URI, granting read to `com.android.phone` and
   `com.android.mms.service`;
4. call `SmsManager.createForSubscriptionId(subId).sendMultimediaMessage(ctx, uri, null, null, sentIntent)`;
5. map `MMS_ERROR_INVALID_APN`, `MMS_ERROR_NO_DATA_NETWORK`, `MMS_ERROR_IO_ERROR`, … into readable
   failures.

The crucial insight is **delegation**: the platform owns APN selection, MMS-network bring-up, the
proxy, retries and per-SIM routing. LibreSMS does all of that by hand and gets it wrong (see below).

Also worth taking: `AuthScopes` (a flat, auditable permission vocabulary), the durable webhook queue
(`WebhookQueueEntity` + `WebhookQueueProcessorWorker`) with HMAC signing (`PayloadSingingPlugin`,
`X-Signature`, `HmacSHA256`), and the `IncomingMessagesService.buildId` + Room `REPLACE` dedupe.

**Weakness to avoid:** its MMS *receive* path is parasitic. `MmsContentObserver` only looks for rows
with `m_type = 132` (retrieve-conf) that **somebody else already downloaded**, and there is no
`downloadMultimediaMessage` call anywhere in the tree. Worse, the app **cannot** become the default
SMS app: its manifest has no `SMS_DELIVER` receiver, no `WAP_PUSH_DELIVER` receiver, no `SENDTO`
activity and no `always-finish`, so the role grant would be rejected. `docs/MMS.md` describes a
download step the code does not implement. Do not trust the docs; trust the manifest.

### LibreSMS — **borrow the shape of the PDU builder, nothing else**

`SmsSenderService.MmsBuildPdu` is a compact, readable WAP-209 encoder: `m-send.req`, transaction id,
`insert-address-token`, `To` as `digits/TYPE=PLMN`, `Message-Class`, `Expiry`, `Content-Type`, then a
`multipart/related` body with a SMIL part, `P_DEP_START`, `P_CT_MR_TYPE`, per-part `P_DEP_NAME` /
`P_CONTENT_ID` / `P_CONTENT_LOCATION`, and correct `0x1F + uintvar` value-length encoding. It is a
good mental model for debugging a PDU, and it confirms the field order the MMSCs accept.

Also good: a single process-wide semaphore serialising all modem access (SMS and MMS contend for the
same radio — this is correct and most projects miss it), and the `dataSync` FGS + boot-receiver
lifecycle.

**Weaknesses to avoid (all verified in code):**

- **The MMS network binding is a no-op.** `MmsNetworkHandler` calls `SetProcessDefaultNetwork`,
  deprecated since API 23 and inert on current releases; the actual `HttpClient` socket is never
  bound with `Network.bindSocket()` or `bindProcessToNetwork()`. On Wi-Fi the POST leaves via Wi-Fi
  and never reaches the MMSC.
- **Hardcoded AT&T fallback** (`mmsc.mobile.att.net`, `proxy.mobile.att.net`) when the APN query
  fails, while `network_security_config.xml` whitelists *only* those two hosts for cleartext — so the
  "works on any carrier" comment is false in both directions.
- **No auth, wildcard CORS, cleartext** on an endpoint that can send SMS and drain the inbox.
- **SMS "success" is a lie:** both PendingIntents are `null`, so a modem rejection is reported as
  success; `SmsSentReceiver` exists but is never registered.
- **Destructive inbox read:** `/getmessages` marks every row `read = 1` before the client
  acknowledges; a client crash loses messages.
- **MMS receive is a placeholder:** the receiver never reads the WAP push PDU, never retrieves from
  the MMSC, and forwards whichever `content://mms` row happens to be newest.

### httpsms — **borrow the state machine, the pacing and the test harness; never the crypto**

The genuinely good, portable ideas:

- **Atomic claim**: `UPDATE messages SET status='sending' WHERE status IN (…) RETURNING *` inside a
  serialisable transaction. On-device the equivalent is one SQLite `UPDATE … RETURNING`, which
  removes an entire class of double-send bugs.
- **Queue-shaped rate limiting**: instead of `sleep()`, persist `scheduled_at = max(now, last +
  60/messages_per_minute)` in the same transaction. Durable, restart-safe, and it produces natural
  back-pressure. (Their integer division makes any rate ≥ 61 collapse to zero spacing — fix that.)
- **Expiry + bounded retry**: schedule an expiry check at send time; on expiry, re-queue if
  `send_attempt_count < max_send_attempts`. Gives an explicit `expired` state instead of silent loss.
- **JWT-signed webhooks** bound to the destination (`aud` = receiver URL, 10-minute `exp`, `nbf`
  skew) — stronger than a bare HMAC because it cannot be replayed against another endpoint.
- **WireMock + phone-emulator integration harness**: fake the push provider, run a real HTTPS
  stand-in for the phone with a control API to inject inbound events. This is exactly the emulator
  test path we need, minus FCM.

**Weaknesses to avoid:** the E2E encryption is not E2E (unauthenticated AES-CFB, `java.util.Random`
IVs, no KDF, key in SharedPreferences with backups enabled, attachments and metadata in the clear);
`request_id` is stored but never unique-checked, so idempotency does not actually hold; inbound
messages always get a fresh UUID, so duplicates are possible; there is no HTTP rate limiter and no
`429`; attachments are served from an unauthenticated public URL; webhooks get two attempts, no
backoff, no delivery log; and incoming MMS is dropped unless the PDU happens to be a `RetrieveConf`.

### SmsHttpServer — **borrow nothing**

It is 45 lines: NanoHTTPD, `sendTextMessage`, and an `ACTION_CALL` fired after every SMS. No auth, no
TLS, no multipart, no receive, no MMS, no licence, two commits. Its only value is negative: it shows
how tempting — and how wrong — it is to start an HTTP server from `Activity.onCreate` with no service
and no `stop()`.

---

## 4. Synthesis: what we take, and the architecture it implies

| Concern | Decision | Source |
|---|---|---|
| MMS send | AOSP `PduComposer` → `FileProvider` → `SmsManager.sendMultimediaMessage`, per subscription | gateway |
| MMS receive | **We implement it**: `WAP_PUSH_DELIVER` → parse `m-notification.ind` → `downloadMultimediaMessage` → read retrieve-conf parts | none (gap in all four) |
| Default SMS app role | **Required** — see `01-mms-reuse-study.md` | platform constraint |
| SMS send | `divideMessage` + per-part sent/delivered `PendingIntent`s, `createForSubscriptionId` | gateway |
| Inbox sync | Content observers with `_id`/`date` high-water marks over both providers, non-destructive | gateway (fixed) |
| Send queue | Durable table + atomic claim + scheduled pacing + expiry/retry | httpsms (reimplemented) |
| Realtime to clients | SSE over the VPN (none of the references has it; see ADR-0004) | ours |
| Auth | Per-device keys, short-lived tokens, scoped permissions | gateway's scopes, our crypto |
| Webhooks | HMAC-SHA256 over the raw body **plus** an event id and a durable outbox with backoff | gateway + httpsms |
| Tests | Unit tests for the state machine/PDU parser; instrumented tests for storage; a loopback telephony fake | gateway + httpsms harness |

**What nobody solves, and we must:** self-contained MMS download, group-thread reconstruction, large
attachment downscaling, carrier back-off handling, and a real-time push channel to clients.

---

## 5. Open items deferred to later phases

- Whether the phone stays dedicated to Roost (it must, for the SMS role) — a decision for the user.
- VPN choice (WireGuard vs Tailscale) — ADR-0002.
- Mobile client technology — ADR-0005.
- Whether webhooks are in v1 at all (the spec lists "notifications" but not webhooks for third
  parties; our own clients use SSE).
