# ADR-0001 — Kotlin + Compose for the phone app and on-device server

**Status:** accepted · 2026-11-28

## Context

The phone app must: hold the SMS role, send/receive SMS and MMS through platform APIs, run a
long-lived HTTP server in a foreground service, and persist messages durably. It must also be
maintainable by one person and testable on an emulator.

The primary reference (`android-sms-gateway`) is Kotlin and Apache-2.0, so its MMS PDU handling,
multi-SIM helper and receiver code can be copied or ported legally and idiomatically.

## Decision

Kotlin 2.2.x with Jetpack Compose (Material 3) for the on-device UI, Ktor 3.x (CIO engine) for the
HTTP server, Room for storage, kotlinx.serialization for JSON, WorkManager for durable background
work, and Koin for DI.

## Consequences

**Good:** direct access to every platform telephony API; the largest body of copyable, licensed
reference code; one language across phone app, mobile client and shared models; Compose makes the
in-phone UI (pairing, status, battery/role warnings) cheap to build; Ktor's SSE support covers
ADR-0004 without extra dependencies.

**Bad:** Kotlin/Compose on API 33 is fine but the toolchain moves fast; Gradle builds are slower than
a script-based server; the app must be sideloaded (Play policy would reject SMS permissions for a
non-default-handler use case).

**Rejected:** Flutter/Dart (weak platform-telephony story, no legal code reuse from the reference);
.NET MAUI (LibreSMS's stack — unlicensed, and its MMS transport is broken); a separate Node/Go server
on the phone (Termux is fragile, cannot hold the SMS role).

---
