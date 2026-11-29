# 03 — Build plan (Phase 3)

Incremental, each step runnable and tested. **No real SMS/MMS is ever sent without your explicit
confirmation.** The default path is the loopback telephony fake.

Fixed inputs: Galaxy S20, Android 13 (API 33), single eSIM, Tailscale, dedicated phone.

---

## Repository layout

```
/home/sysadmin/sms/roost/
  settings.gradle.kts
  build.gradle.kts
  gradle/libs.versions.toml
  app/                       # Roost phone app + on-device server
    src/main/java/dev/roost/
      server/                # Ktor: routes, auth, SSE, TLS
      domain/                # conversation, message, queue, state machine
      data/                  # Room entities, DAOs, migrations
      telephony/             # TelephonyGateway interface + Android impl + fake
      mms/                   # PDU (copied AOSP), composer, download, reader
      receivers/             # SMS_DELIVER, WAP_PUSH_DELIVER, boot, role changes
      service/               # foreground service, notifications
      ui/                    # Compose: pairing, status, settings
    src/test/                # JVM: domain, state machine, PDU parser
    src/androidTest/         # Room+SQLCipher, attachment storage
  shared/                    # API client + DTOs, used by app and mobile client
  mobile/                    # Android client (step 6)
  web/                       # React + Vite client (step 5)
  docs/                      # this documentation
  scripts/
    run.sh                   # one-command local run
    emulator.sh              # boot the API 33 AVD
```

---

## Step 0 — Toolchain and skeleton (runnable)

**Goal:** `./gradlew :app:assembleDebug` succeeds; app installs on the API 33 emulator and shows a
status screen.

1. Install JDK 17 (JDK 25 is present and incompatible with AGP 8.7) and Android command-line tools
   under `~/android-sdk`; write `local.properties`.
2. Gradle wrapper 8.x, AGP 8.7.x, Kotlin 2.2.x, version catalog, `minSdk 29`, `targetSdk 33`,
   `compileSdk 34` (compile against 34 is fine while targeting 33; verify the S20 build).
3. Manifest with the **complete role declaration from day one**: `SMS_DELIVER`, `WAP_PUSH_DELIVER`,
   `SENDTO`, `RESPOND_VIA_MESSAGE`, `BROADCAST_SMS`, `BROADCAST_WAP_PUSH`,
   `SEND_SMS`, `RECEIVE_SMS`, `READ_SMS`, `RECEIVE_MMS`, `RECEIVE_WAP_PUSH`, `READ_PHONE_STATE`,
   `READ_PHONE_NUMBERS`, `INTERNET`, `ACCESS_NETWORK_STATE`, `FOREGROUND_SERVICE`,
   `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED`, `WAKE_LOCK`,
   `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`. **No** `CALL_PHONE`, `READ_CALL_LOG`, `ANSWER_PHONE_CALLS`.
4. Compose status screen: role held?, battery optimisation ignored?, SIM present?, server running?,
   Tailscale reachable?
5. `scripts/run.sh` builds, installs and launches.

**Verify:** app launches; status screen reports "not default SMS app" and offers the role request.

---

## Step 1 — Domain, storage, loopback telephony (runnable, tested)

**Goal:** the whole stack works end to end **without a SIM**.

1. `TelephonyGateway` interface: `sendSms`, `sendMms`, `listSubscriptions`, `downloadMms`,
   `isDefaultSmsApp`, `requestRole`. Two implementations: `AndroidTelephonyGateway` and
   `FakeTelephonyGateway` (in-memory provider, simulated delivery receipts, simulated MMS download,
   injectable error codes).
2. Room schema exactly as `docs/02-design.md` §2, with SQLCipher and a Keystore-wrapped key.
3. Domain services: conversation resolution by participant-set hash, `seq` assignment, idempotency,
   outbound queue with atomic claim, expiry/retry, `event_outbox`.
4. **Tests (JVM):** ordering under concurrent sends; idempotency replay returns the same message;
   queue lease prevents double-send; expiry then retry; multipart assembly; participant-set
   normalisation (E.164, `+1`, leading zeros).
5. **Instrumented:** Room + SQLCipher open/close, migration smoke test.

**Verify:** `./gradlew test connectedAndroidTest`; a fake conversation can be created, sent and
delivered with no hardware.

**Status: complete.** What shipped, and where it differs from the sketch above:

- The store API is `suspend` throughout. Room's `withTransaction` is a suspend function, and a
  blocking store would have forced `runBlocking` on a Ktor request thread.
- `seq` is allocated *inside* the insert transaction, not by the caller. The shared contract test
  caught `InMemoryStore` trusting a caller-supplied `seq`, which is exactly the drift the contract
  exists to prevent.
- Retry is a legal `SENDING -> QUEUED` transition with an attempt counter and exponential backoff,
  and the message becomes `EXPIRED` when the budget runs out. Without the cap, a retryable failure
  would loop forever.
- `StoreContract` lives in `main` and runs against both stores: JVM for `InMemoryStore`,
  instrumented for `RoomStore`.
- `SqlCipherTest` asserts the file has no plaintext SQLite header, no readable message content, and
  cannot be opened with the wrong key.
- Deferred to Step 3: `event_outbox`, `inbound_pending`, `device`, `audit_log` tables, and the
  Keystore-wrapped key provider (the DB key is injected so it stays testable).

---

## Step 2 — On-device server, auth, SSE (runnable)

**Goal:** `curl` against the phone (or the emulator) with a paired token.

1. Ktor (CIO) on `:8443`, TLS; self-signed for the emulator, `tailscale cert` on device.
2. Pairing: one-time code, QR payload, `POST /v1/pair/claim`, on-phone approval, P-256 device keys.
3. Tokens: 15-min access JWT + rotating refresh bound to the device key; scopes; revoke.
4. Endpoints from `docs/02-design.md` §3, backed by the domain services; OpenAPI at `/v1/openapi.json`.
5. SSE `/v1/events` with `Last-Event-ID` replay from `event_outbox`.
6. Send guard: tiering, confirmation, rate limits, `429` + `Retry-After`, audit log.
7. **Tests:** auth (expired/revoked/wrong-scope), idempotent send, pagination, SSE replay, rate limit,
   send guard rejects an unconfirmed new recipient.

**Verify:** `scripts/run.sh` then a scripted `curl` session in `scripts/smoke.sh`.

**Status: core complete, transport and persistence pending.** What exists and is tested:

- `Jwt` (HS256, hand-rolled, constant-time compare, header compared byte-for-byte so `alg`
  confusion and `alg=none` are structurally impossible).
- `PairingStore`: 128-bit single-use codes, 5-minute expiry, and a PENDING → APPROVED step so a
  shoulder-surfed QR grants nothing on its own.
- `SendGuard`: per-token sliding limits (30/min, 500/day), attachment caps, short-code and
  premium-rate refusal, new-recipient confirmation scoped to the token.
- `EventBus` + `/v1/events`: bounded ring with `Last-Event-ID`; a cursor older than the window gets
  `409 resync_required` rather than a silent gap.
- `RoostApi` holds every decision, so it is tested without HTTP; `Routes.kt` is a thin adapter.
- `RoostServer` refuses to bind to a wildcard address — the API listens on the Tailscale interface.

Decisions taken that differ from the sketch:

- **Refresh tokens are not implemented yet.** The sketch called for rotating refresh bound to the
  device key. Until it exists, access tokens are the only credential, and revocation is enforced
  per-request against the pairing store rather than waiting for expiry.
- **TLS is not terminated in-process yet.** `RoostServer` serves plain HTTP; TLS via
  `tailscale cert` (or the emulator's self-signed cert) is a wrapper, not a code change.
- **Uploads are wired.** `UploadStore` holds them with a 24-hour TTL sweep; the send route resolves
  ids before the guard runs, and an unresolvable id is a `400` rather than a quietly smaller
  message. The 5 MB and 10-attachment caps are therefore actually enforced.
- **Audit log is not written yet.** The guard decides correctly but nothing records the decision.
- **`/v1/sync`, contacts, settings and OpenAPI are not implemented.**

**Tier 0 is wired.** `knownAddresses` reads participants from conversation history in both stores,
and the send route passes it to the guard, so a recipient you have exchanged messages with needs no
confirmation. Both stores satisfy it through the shared contract.

**Still open:** no TLS in-process, no refresh tokens, no audit log, no `/v1/sync`, no contacts or
settings, and no OpenAPI document.

---

## Step 3 — SMS end to end, real device (your confirmation required)

**Goal:** real SMS send + receive on the S20.

1. Wire `AndroidTelephonyGateway` to `SmsManager` with `createForSubscriptionId` (single sub resolved
   at startup), `divideMessage`, per-part sent/delivered `PendingIntent`s, full `RESULT_ERROR_*`
   mapping.
2. `SMS_DELIVER` receiver → multipart assembly by `(sender, timestamp, ref)` → store → SSE.
3. `content://sms` observer with `_id` watermark for backfill and missed messages; non-destructive.
4. Provider write as the default app (inbox/sent), so the OS stays coherent.
5. **Gate:** I will ask you before the first real SMS. You send it to your own second number or a
   number you nominate.

**Verify:** send one SMS, receive one SMS, confirm delivery state, confirm the provider row exists.

---

## Step 4 — MMS send + receive, group threads (your confirmation required)

**Goal:** real MMS both directions, including a group.

1. Copy `modules/mms/pdu/aosp/*` from the gateway (Apache-2.0 headers intact) into `mms/pdu/`;
   record in `THIRD_PARTY_NOTICES`.
2. Send: `SendReq` → `PduComposer` → FileProvider → `sendMultimediaMessage`; pre-send downscaling and
   hard cap; `MMS_ERROR_*` mapping; bounded retry.
3. Receive: `WAP_PUSH_DELIVER` → `MMSParser` → `inbound_pending` → `downloadMultimediaMessage` →
   retrieve-conf → parts → group thread from **all** `addr` rows (137/151/130).
4. **Hardware verification of the open question** (`docs/01` §3.3): confirm the download succeeds as
   default app; then release the role and record what the call returns.
5. Capture the carrier's APN/MMSC values from the device and record them in the docs.
6. **Gate:** explicit confirmation before each real MMS.

**Verify:** send a photo to yourself via a second number; receive a photo; send and receive a
3-participant group message.

---

## Step 5 — Web client

1. React + Vite + TanStack Query + Tailwind; served by the phone's Ktor server (single origin, no CORS).
2. Conversation list, thread view, composer, attachment picker, optimistic send, delivery ticks,
   offline outbox in IndexedDB, "phone unreachable" banner.
3. Original visual identity — TextNow/TextFree **patterns** only (bottom nav, compose flow, attachment
   sheet), no branding or pixel copying.
4. Accessibility: keyboard navigation, focus management, contrast; works at phone width.

**Verify:** full conversation on the web client against the real phone.

---

## Step 6 — Mobile client

1. `mobile/` Compose app sharing `shared/` (API client, DTOs, SSE).
2. Same flows as web; notifications via FCM is **not** used (no Google dependency) — rely on a
   foreground service + local notifications while the app is alive, and document the limitation.

**Verify:** install on a second device, pair by QR, send and receive.

---

## Step 7 — Hardening pass

1. Security review against every row of the threat model (T1–T12); record findings and fixes.
2. `./gradlew lint`, dependency audit, no secrets in logs (redacting logger), `allowBackup=false`.
3. Attachment handling: MIME sniffing, `nosniff`, CSP, size/dimension caps, no SVG/HTML inline.
4. Fuzz the PDU parser and the multipart-SMS assembler with malformed input.
5. Battery/Doze soak test on the S20: 24 h idle, confirm the server survives and MMS arrives.

**Done =** SMS and MMS work end to end in mock mode, verified on the real device with your
confirmation, docs complete, no open high-severity findings.

---

## Attribution and licensing tasks

- `README.md` → **Acknowledgements**: `android-sms-gateway` (Apache-2.0 — MMS PDU composition, send
  path, receiver design, webhook queue), `LibreSMS` (PDU builder shape, modem serialisation — ideas
  only, unlicensed), `httpsms` (AGPL — atomic claim, pacing, expiry/retry, webhook signing, test
  harness — ideas only), `SmsHttpServer` (minimal-server lessons only), and **AOSP** for the MMS PDU
  classes.
- `THIRD_PARTY_NOTICES` + `NOTICE`: AOSP (Apache-2.0), the gateway (Apache-2.0), and a statement that
  no code was taken from LibreSMS, httpsms or SmsHttpServer.
- Our licence: **Apache-2.0**.

---

## What I need from you at the gates

| Gate | What I need |
|---|---|
| Step 0 | Confirm you want me to install the SDK/JDK in WSL (writes to `~/android-sdk`), or that you prefer the build to run on Windows. |
| Step 3 | Confirmation before the first real SMS, and a recipient number. |
| Step 4 | Confirmation before each real MMS; the carrier name. |
| Step 6 | A second Android device for the mobile client, if you want it tested on hardware. |
