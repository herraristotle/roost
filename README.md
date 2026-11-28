# Roost

A personal, single-user messaging system that runs on **your own Android phone and SIM**. The phone
is the source of truth: it holds the SMS role, stores every message, and serves the API. Clients
reach it only over a private Tailscale tailnet.

Working name — rename freely.

[![CI](https://github.com/herraristotle/roost/actions/workflows/ci.yml/badge.svg)](https://github.com/herraristotle/roost/actions/workflows/ci.yml)

> **Status:** Phase 0–2 complete (analysis, MMS reuse study, design). Phase 3 not started.
> See `docs/`.

## Why it exists

The usual "send SMS from my computer" tools either relay through someone else's cloud or are
one-way senders. Roost keeps everything on the phone: no third-party server, no account, no message
content leaving the tailnet.

## Target hardware

| | |
|---|---|
| Phone | Samsung Galaxy S20, **Android 13 (API 33)** — the S20's final release |
| SIM | single **eSIM** (no dual-SIM support planned) |
| Role | Roost is the **default SMS app** on a dedicated spare phone |
| Transport | **Tailscale** tailnet + TLS |

**Consequence you must accept:** while Roost holds the SMS role, that phone has **no RCS**. Google
Messages is still the only Android app that can do RCS, and there is no public RCS API. Contacts who
use RCS will fall back to SMS/MMS. This is why the phone should be a spare, not your daily driver.

## Documentation

| Document | Contents |
|---|---|
| [`docs/00-reference-analysis.md`](docs/00-reference-analysis.md) | Verified comparison of the four reference projects: matrix, licences, what to borrow, what to avoid |
| [`docs/01-mms-reuse-study.md`](docs/01-mms-reuse-study.md) | Deep MMS send/receive comparison, platform verification, gaps, recommended strategy |
| [`docs/02-design.md`](docs/02-design.md) | Architecture, data model, API, threat model, controls, stack |
| [`docs/adr/`](docs/adr/README.md) | One ADR per major decision (0001–0010) |
| [`docs/03-build-plan.md`](docs/03-build-plan.md) | Incremental build steps with verification gates |

## Scope

**v1:** SMS and MMS send/receive, group MMS, attachments, conversation history, contacts,
real-time updates (SSE), notifications, web client, Android client.

**Out of v1:** voice calls (no call permissions are requested), RCS, cloud relay, multi-user,
multi-SIM, third-party webhooks, Play Store distribution.

## Acknowledgements

Standing on the shoulders of these projects. See `THIRD_PARTY_NOTICES` for the licence obligations.

- **[android-sms-gateway](https://github.com/capcom6/android-sms-gateway)** (Apache-2.0) — the MMS
  send path (AOSP `PduComposer` → `sendMultimediaMessage`), the WAP-push parser, the `content://mms`
  reader and attachment storage, the scoped-token design, and the durable HMAC-signed webhook queue.
  Its MMS *receive* path is incomplete and its manifest cannot hold the SMS role; we implement the
  missing parts ourselves.
- **[LibreSMS](https://github.com/fictus/LibreSMS)** (no licence file — ideas only) — the shape of a
  WAP-209 PDU builder and the lesson that modem access must be serialised. Its hand-rolled MMSC
  transport does not work on modern Android; we deliberately did not follow it.
- **[httpsms](https://github.com/NdoleStudio/httpsms)** (AGPL-3.0 — ideas only) — the atomic-claim
  send queue, durable scheduled pacing, the expiry/retry loop, JWT-signed delivery, and the
  WireMock-plus-device-emulator test harness. Its "E2E" encryption is not E2E; we did not copy it.
- **[SmsHttpServer](https://github.com/susant123/SmsHttpServer)** (no licence — lessons only) — a
  reminder of how not to run a server on a phone (Activity-scoped, unauthenticated, no multipart).
- **[AOSP](https://source.android.com/)** (Apache-2.0) — the MMS PDU classes (`PduComposer`,
  `PduParser`, `SendReq`, `NotificationInd`, `RetrieveConf`, …) and the platform behaviour that made
  this design necessary.

## Licence

Apache-2.0 (see `LICENSE`). Third-party components and their licences are listed in
`THIRD_PARTY_NOTICES`.
