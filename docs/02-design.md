# 02 — Design

**Phase 2 deliverable.** Architecture, data model, versioned API, threat model, controls, and stack.
Each major choice is backed by a short ADR in `docs/adr/`.

Inputs fixed by the user (2026-11-28):

- **Dedicated spare phone**, not the daily driver.
- **Samsung Galaxy S20**, eSIM, **single SIM**, **Android 13 (API 33)** — the S20's final OS release.
- **Tailscale** as the private transport.

---

## 1. Architecture

```
                      Tailscale tailnet (WireGuard-encrypted, device-identified)
                      ─────────────────────────────────────────────────────────

  ┌────────────────────┐        HTTPS (tailnet cert)        ┌───────────────────────────┐
  │  Web client        │ ─────────────────────────────────► │  Galaxy S20 — Roost       │
  │  React + Vite      │ ◄────── SSE (events) ───────────── │  Foreground service       │
  └────────────────────┘                                    │  ┌─────────────────────┐  │
                                                            │  │ Ktor server :8443   │  │
  ┌────────────────────┐        HTTPS (tailnet cert)        │  │  REST + SSE         │  │
  │  Android client    │ ─────────────────────────────────► │  └──────────┬──────────┘  │
  │  Compose (later)   │ ◄────── SSE (events) ───────────── │             │             │
  └────────────────────┘                                    │  ┌──────────▼──────────┐  │
                                                            │  │ Domain + SQLite     │  │
  ┌────────────────────┐   optional outbound webhooks        │  │ (source of truth)   │  │
  │  Third-party hook  │ ◄────────────────────────────────── │  └──────────┬──────────┘  │
  └────────────────────┘                                     │             │             │
                                                            │  ┌──────────▼──────────┐  │
                                                            │  │ Telephony layer     │  │
                                                            │  │ SmsManager / Mms    │  │
                                                            │  │ providers / role    │  │
                                                            │  └─────────────────────┘  │
                                                            └───────────────────────────┘
                                                                       │
                                                                  carrier (eSIM)
```

**The phone is the single source of truth.** Clients hold no authoritative state; they render a cache
and reconcile. There is no cloud component in v1. Webhooks are an optional outbound convenience, not a
data path.

### Behaviour when the phone is asleep or offline

| Situation | Behaviour |
|---|---|
| Phone awake, on Wi-Fi | Normal. SSE stream open; sends execute immediately. |
| Phone in Doze (screen off, unplugged, stationary) | TCP connections may be dropped. The server keeps the FGS alive; the client sees a closed SSE and enters **reconnect-with-backoff** (1 s → 30 s, jitter). On reconnect it calls `GET /v1/sync?since=<cursor>` before resuming the stream. |
| Phone off / no network | Client shows **"Phone unreachable"** and a persistent banner. Composed messages are held in a **client-side outbox** (IndexedDB) with an idempotency key, and flush on reconnect. Nothing is silently lost. |
| Phone reboots | Boot receiver restarts the FGS; SQLite is the durable state; the pending-send worker resumes the queue. |
| Role lost / SIM removed | Server enters **degraded mode**: history still served, sends refused with `409 role_lost` / `409 sim_unavailable`, banner in every client. |
| Attachment download while phone asleep | Client retries with `Range`; downloads are resumable. |

**Ordering guarantee:** the server assigns a monotonic `seq` per conversation inside a transaction.
Clients sort by `seq`, never by wall-clock time. This survives clock changes and retries.

### Real-time: SSE, not WebSocket

SSE because the traffic is server→client push with occasional client→server commands (which are
ordinary REST calls), it is trivially proxied and resumed (`Last-Event-ID`), it works through
Tailscale with no extra protocol, and it degrades to polling. WebSocket would add bidirectional
framing we do not need. See ADR-0004.

---

## 2. Data model

SQLite via Room. Times are epoch millis (UTC). IDs are ULIDs (sortable, generated on-device).

```
conversation
  id                TEXT PK
  kind              TEXT      -- 'direct' | 'group'
  participant_key   TEXT      -- normalised sorted E.164 set, hashed; UNIQUE
  title             TEXT NULL -- user override for groups
  last_seq          INTEGER   -- per-conversation message counter
  last_message_at   INTEGER
  unread_count      INTEGER
  archived          INTEGER
  provider_thread_id INTEGER NULL  -- content://mms thread hint, never authoritative
  created_at, updated_at

participant
  id, conversation_id FK, address (E.164), is_self, display_name NULL, contact_id NULL

message
  id                TEXT PK            -- ULID
  conversation_id   FK
  seq               INTEGER            -- UNIQUE(conversation_id, seq)
  direction         TEXT               -- 'in' | 'out'
  kind              TEXT               -- 'sms' | 'mms'
  body              TEXT NULL
  subject           TEXT NULL
  status            TEXT               -- queued|sending|sent|delivered|failed|received|expired
  error_code        TEXT NULL
  error_detail      TEXT NULL
  idempotency_key   TEXT NULL          -- UNIQUE(conversation_id, idempotency_key)
  provider_id       TEXT NULL          -- content://sms|mms _id, or MMS message-id
  provider_uri      TEXT NULL
  sim_subscription_id INTEGER NULL
  parts_count       INTEGER NULL
  sent_at, delivered_at, received_at, created_at, updated_at

attachment
  id, message_id FK, part_id INTEGER NULL, content_type, name NULL,
  size INTEGER, sha256 TEXT, local_path TEXT NULL, state TEXT -- 'pending'|'stored'|'omitted'

outbound_queue                        -- durable, drives the send worker
  id, message_id FK, attempt INTEGER, next_attempt_at INTEGER,
  state TEXT -- 'ready'|'inflight'|'done'|'failed'|'expired'
  last_error TEXT NULL, lease_until INTEGER NULL

inbound_pending                       -- MMS download state machine
  id, provider_message_id, transaction_id, content_location, subscription_id,
  state TEXT -- 'notified'|'downloading'|'downloaded'|'failed'
  attempts INTEGER, next_attempt_at INTEGER, last_error TEXT NULL

event_outbox                          -- for SSE replay + optional webhooks
  id (ULID), type, payload_json, created_at, delivered INTEGER

device                                -- paired clients
  id, name, public_key (P-256), token_hash, scopes, created_at, last_seen_at, revoked_at

audit_log
  id, at, device_id NULL, action, subject, detail_json
```

**Key invariants**

- `UNIQUE(conversation_id, seq)` and `seq` assigned under a transaction → total order per thread.
- `UNIQUE(conversation_id, idempotency_key)` → a replayed send returns the original message, never a
  second SMS. This is what httpsms gets wrong.
- `UNIQUE(conversation_id, provider_id)` for inbound → provider re-reads and observer re-fires cannot
  duplicate a message.
- Every outbound send goes through `outbound_queue`; the message row's `status` is a projection of the
  queue state, updated in the same transaction.

### Idempotency and dedupe

- **Outbound:** client sends `Idempotency-Key` (UUIDv7). Server: insert-or-return-existing inside one
  transaction. Retries from the client and from the queue both converge.
- **Inbound SMS:** identity is `(provider _id)`; the observer's `_id` high-water mark plus the unique
  index make double-import impossible.
- **Inbound MMS:** identity is the WAP `message-id` from `m-notification.ind` **and** the provider
  `_id` once downloaded; the `inbound_pending` row bridges the two so a redelivered push does not
  start a second download.
- **Multipart SMS:** parts are assembled by `(sender, timestamp, ref)` before insert; the gateway's
  approach (group by sender only) can merge two interleaved conversations and must not be copied.

### Inbox backfill and ongoing sync

1. **First run:** read `content://sms` and `content://mms` from the beginning (bounded batches of 500),
   import into our tables, build conversations, and store the max `_id` per provider as the watermark.
   This is **non-destructive** — we never mark provider rows read (LibreSMS's fatal flaw).
2. **Ongoing:** `ContentObserver` on `content://sms` and `content://mms`, filtered `_id > watermark`,
   plus the live broadcast receivers for new arrivals (broadcast gives lower latency; the observer is
   the safety net for anything missed while the process was dead).
3. **Reconciliation:** a periodic job (15 min) re-runs the watermark query and a "recent rows changed"
   check to catch out-of-band edits by another app.
4. **Read state:** Roost is the default app, so read/unread is ours to own; we also write `read=1` to
   the provider when the user reads a thread, so the system provider stays coherent.

---

## 3. API

Versioned under `/v1`, OpenAPI 3.1 generated from code (Ktor + `kotlinx.serialization`), served at
`/v1/openapi.json` and rendered at `/docs` (bundled, no CDN — the phone may be offline).

| Area | Endpoints |
|---|---|
| Auth | `POST /v1/pair/claim` (one-time code), `POST /v1/auth/token` (device key → short-lived token), `POST /v1/auth/refresh`, `POST /v1/auth/revoke` |
| Device | `GET /v1/device` (status, role held, SIM, battery, app version), `GET /v1/device/health` |
| Conversations | `GET /v1/conversations?cursor=&limit=`, `GET /v1/conversations/{id}`, `PATCH /v1/conversations/{id}` (title, archive, read) |
| Messages | `GET /v1/conversations/{id}/messages?before=&after=&limit=`, `POST /v1/conversations/{id}/messages` (send), `GET /v1/messages/{id}`, `POST /v1/messages/{id}/retry`, `DELETE /v1/messages/{id}` (local only) |
| Attachments | `POST /v1/attachments` (upload, returns id), `GET /v1/attachments/{id}` (bytes, `Range`), `GET /v1/attachments/{id}/thumb` |
| Contacts | `GET /v1/contacts?query=&cursor=` (read-only projection of the device address book) |
| Events | `GET /v1/events` (SSE; `Last-Event-ID`), `GET /v1/sync?since=<seq-or-ulid>` |
| Admin | `GET /v1/audit?cursor=`, `GET /v1/settings`, `PATCH /v1/settings` |

**Conventions**

- Cursor pagination (opaque base64 of `(seq, id)`), never offset — offsets break under concurrent
  inserts.
- Errors: RFC 9457 `application/problem+json` with `type`, `title`, `status`, `detail`, `code`.
- Send response: `201` with the message, or `200` with the existing message when the idempotency key
  matches a previous request.
- Every mutating request carries `Idempotency-Key`; every response carries `X-Request-Id`.
- Attachment upload is `POST` + `Idempotency-Key`, capped (see controls), MIME-sniffed server-side.
- Send is **never** implicitly authorised by a valid token alone — see §5 (send guard).

---

## 4. Threat model

Single user, one phone, a handful of devices, reached only over a tailnet. The realistic adversaries,
ranked by likelihood × impact:

| # | Threat | Vector | Impact | Mitigation |
|---|---|---|---|---|
| T1 | **Stolen/unlocked client** (laptop or phone left open) | Attacker has a paired device with a live session | Read all messages; send SMS/MMS as the user (cost, reputational, 2FA interception) | Short-lived access tokens (15 min) + refresh bound to a device key in platform secure storage; per-device revoke from the phone; **send guard** requiring confirmation for new recipients and over-limit bursts; audit log; optional biometric unlock for the web session |
| T2 | **Tailscale peer compromise** | Another device on the tailnet is compromised, or a tailnet invite is misused | Full API reachability | Tailscale ACLs limiting the tailnet to `client → phone:8443` only; the API **also** authenticates independently (mTLS or bearer) — the tailnet is defence in depth, never the only control; per-device keys so revoking one peer does not require re-pairing all |
| T3 | **Malicious app on the phone** | Sideloaded or OEM bloatware with SMS/provider access | Read the inbox, send messages, steal the DB | Only one app can hold the SMS role, which displaces the attacker; DB encrypted at rest (SQLCipher) with a Keystore-wrapped key; no exported components except the role-mandated receivers; `allowBackup=false`; no world-readable files; `FLAG_SECURE` on the pairing screen |
| T4 | **Unauthorised sends / cost abuse** | Compromised token, or a bug that loops | Premium-rate SMS charges, spam from the user's number | Send guard: allow-list of known recipients (derived from history) sends freely; new recipients require an explicit per-message confirmation; hard rate limit (e.g. 30/min, 500/day) with `429`; per-message size cap; premium-rate prefixes blocked by default; every send audited |
| T5 | **Replay** | Captured request re-sent | Duplicate SMS | `Idempotency-Key` unique per conversation; tokens are short-lived and bound to a device key; TLS; no state-changing GETs |
| T6 | **Data at rest** | Phone stolen, or files exfiltrated | Full message history | SQLCipher with a random key stored in the Android Keystore (StrongBox if available); attachments encrypted with the same key material (per-file AES-GCM); no plaintext PDU or attachment left in `filesDir`; `allowBackup=false` |
| T7 | **Malicious attachment** | Inbound MMS with a crafted file, or an uploaded file | Path traversal, decompression bomb, MIME confusion, stored XSS via an HTML/SVG part | Server-side MIME sniffing (magic bytes, not the declared type); allow-list of renderable types; `Content-Disposition: attachment` + `X-Content-Type-Options: nosniff`; `Content-Security-Policy: default-src 'none'` on the attachment route; size and dimension caps; no SVG/HTML inline rendering; filenames never used as paths (storage key is `sha256`) |
| T8 | **Cleartext / downgrade** | Misconfiguration exposing HTTP | Full compromise | TLS only on `:8443`; `usesCleartextTraffic=false`; HSTS; the server refuses to start without a valid cert; tailnet TLS certs via `tailscale cert` |
| T9 | **Compromised phone OS / root** | Physical access, unlocked bootloader | Everything | Out of scope to defend fully; reduce blast radius (per-device keys revocable, no cloud copy of messages, encrypted DB) and document honestly |
| T10 | **SSRF via webhook** (if enabled) | A webhook URL pointing at an internal host | Probing the tailnet | Webhooks are **out of v1**; if added, resolve-then-pin IPs, block RFC1918/link-local/loopback, require HTTPS |
| T11 | **Backup / sync leakage** | Android auto-backup, cloud sync | DB copied off-device | `allowBackup=false`, `dataExtractionRules` denying cloud backup; no external storage use |
| T12 | **Denial of service** | A peer floods the API | Phone unusable, battery drain | Request size limits, per-token rate limit, connection cap, request timeouts; the FGS never blocks on a slow client |

Explicitly **accepted** risks: a user who grants the SMS role to a malicious app has already lost; a
rooted phone is outside our control; Tailscale's coordination server sees device metadata (not
traffic). These are documented, not hidden.

---

## 5. Controls

### Pairing (QR)

1. Phone generates a **one-time pairing code** (128-bit, shown as a QR containing
   `roost://pair?v=1&host=<magicdns>&fp=<cert-fingerprint>&code=<code>`), valid 5 minutes, single use.
2. Client scans, verifies the certificate fingerprint against the QR, opens
   `POST /v1/pair/claim {code, device_name, device_public_key}`.
3. Phone shows the device name and asks the user to **approve on the phone** (the QR alone is not
   enough — a shoulder-surfed QR must not grant access).
4. On approval, the phone stores the client's P-256 public key and issues a **device credential**:
   the client keeps its private key in the platform keystore (WebCrypto non-extractable key on web via
   IndexedDB-wrapped key, Keystore on Android); every token request is signed with it.
5. Access tokens: 15-minute JWT, audience = phone, scopes = the granted subset. Refresh: 30 days,
   rotated on use, bound to the device key, revocable.

### Transport

- TLS with a `tailscale cert` certificate for the MagicDNS name; the QR pins the fingerprint so a
  first-connection MITM on the tailnet is detectable.
- Tailscale ACL: only the paired clients' tags may reach the phone on 8443; the phone initiates
  nothing inbound.

### Secrets

- SQLCipher key: random 256-bit, generated on first run, wrapped by an Android Keystore AES-GCM key
  (StrongBox where available), never exported.
- Device private keys never leave the client keystore; the server stores only public keys and token
  hashes.
- No secrets in logs; a redacting logger is mandatory (httpsms logs request bodies — do not repeat).

### Send guard (the anti-abuse control that matters)

- **Tier 0 — known recipient** (appears in history): send allowed, rate-limited.
- **Tier 1 — new recipient:** the client must pass `confirm=true` **and** the phone posts a
  notification the user must tap within 2 minutes. This defeats a stolen token.
- **Tier 2 — blocked:** premium-rate / short codes, and any recipient on a local block list → `403`.
- Hard caps: 30 messages/min, 500/day, 5 MB per MMS, 10 attachments. Exceeding returns `429` with
  `Retry-After` and is audited.
- Every send is written to `audit_log` with device id, recipient, kind, and outcome.

### Permissions (minimum viable, no calls)

`SEND_SMS`, `RECEIVE_SMS`, `READ_SMS`, `RECEIVE_MMS`, `RECEIVE_WAP_PUSH`, `READ_PHONE_STATE`,
`READ_PHONE_NUMBERS`, `READ_CONTACTS` (contacts feature), `INTERNET`, `ACCESS_NETWORK_STATE`,
`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE` (or the pre-34 equivalent), `POST_NOTIFICATIONS`,
`RECEIVE_BOOT_COMPLETED`, `WAKE_LOCK`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `USE_BIOMETRIC`.

**Deliberately absent:** `CALL_PHONE`, `READ_CALL_LOG`, `ANSWER_PHONE_CALLS`, `MANAGE_OWN_CALLS`,
`WRITE_EXTERNAL_STORAGE`, `SYSTEM_ALERT_WINDOW`, `QUERY_ALL_PACKAGES`.

### Role and lifecycle

- Request `ROLE_SMS` via `RoleManager` (API 29+) with an `ACTION_CHANGE_DEFAULT` fallback, **before**
  requesting SMS permissions, and only from a foreground activity. This ordering is a platform
  requirement, not a preference.
- **Verified:** the MMS push (`WAP_PUSH_DELIVER`) is delivered only to the default SMS app
  (`WapPushOverSms.java:410-419`). Role loss therefore means MMS receive stops immediately, not just
  SMS. That is why role loss is a hard degraded state with a persistent notification.
- Handle `ACTION_DEFAULT_SMS_PACKAGE_CHANGED`; on loss, degrade to read-only and notify.
- FGS type: `dataSync` on targetSdk 33 (ADR-0006). Boot receiver starts it.

---

## 6. Stack

| Layer | Choice | ADR |
|---|---|---|
| Phone app + server | Kotlin 2.2.x, Jetpack Compose (Material 3), Ktor 3.x server (CIO engine), Room + SQLCipher, kotlinx.serialization, WorkManager, Koin | ADR-0001, 0003 |
| Telephony | `SmsManager` (platform), AOSP MMS PDU classes (Apache-2.0, ported) | ADR-0007 |
| Web client | React 19 + TypeScript + Vite, TanStack Query, Tailwind, SSE via `fetch`/`EventSource` | ADR-0008 |
| Mobile client | Kotlin + Compose (shares the API client and models with the phone app) | ADR-0005 |
| Transport | Tailscale + TLS (`tailscale cert`) | ADR-0002 |
| Events | SSE with `Last-Event-ID` replay from `event_outbox` | ADR-0004 |
| Crypto | TLS 1.3; SQLCipher (AES-256); Keystore-wrapped keys; P-256 device keys; Ed25519 not needed | ADR-0009 |
| Build/CI | Gradle 8.x, AGP 8.7+, JDK 17; `./gradlew :app:assembleDebug`; web `npm ci && npm run build` | ADR-0010 |

**Android 13 is the design floor, not a compromise.** Because the S20 stops at API 33:

- **No** Android 14 `MissingForegroundServiceTypeException` / per-type FGS permission requirements.
- **No** Android 15 six-hour `dataSync` cap, and **no** `BOOT_COMPLETED` FGS-launch restriction —
  both are gated on *targetSdk*, and we stay at 33 (ADR-0006).
- **No** Android 14+ implicit-intent restrictions.
- `POST_NOTIFICATIONS` **is** a runtime permission (API 33) — must be requested.
- `READ_PHONE_NUMBERS` is available; use `SubscriptionManager.getPhoneNumber(subId)` and fall back
  gracefully.
- **Single SIM (eSIM).** No multi-SIM UI, no SIM picker, no `simNumber` in the API. Resolve
  `subscriptionId` once at startup from `SubscriptionManager.getActiveSubscriptionInfoList()` and use
  it for every `createForSubscriptionId` call; treat "no active subscription" as the
  `sim_unavailable` degraded state. The schema keeps `sim_subscription_id` so a future dual-SIM device
  does not need a migration, but nothing in v1 exposes a choice.
- **Samsung One UI is the real risk, not AOSP.** "Put unused apps to sleep", "Deep sleeping apps",
  and adaptive battery will kill the FGS. The onboarding must walk the user through: Battery →
  Background usage limits → remove Roost from Sleeping/Deep sleeping, turn off "Put unused apps to
  sleep", and set the app to "Unrestricted". Detect via `ActivityManager.isBackgroundRestricted()` and
  `PowerManager.isIgnoringBatteryOptimizations()` and show a persistent warning if not satisfied.
- Both Android 15 restrictions are gated on **targetSdk**, not on the device OS. Staying at
  targetSdk 33 means `dataSync` is uncapped and boot-startable on this device. ADR-0006 records the
  migration to `specialUse` for whenever we raise targetSdk.

---

## 7. Non-goals for v1

Voice calls (explicitly out of scope; the schema leaves room for a `call` message kind), RCS,
cloud relay, multi-user, multi-SIM, webhooks to third parties, message search across attachments,
scheduled sends, and Play Store distribution.
