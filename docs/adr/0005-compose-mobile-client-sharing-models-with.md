# ADR-0005 — Compose mobile client sharing models with the phone app

**Status:** accepted · 2026-11-28

## Context

The spec requires a mobile client. Options: native Android, Kotlin Multiplatform, React Native,
Flutter. The phone app is already Kotlin/Compose.

## Decision

A second Kotlin/Compose Android app in the same Gradle build, sharing a `:shared` module that contains
the API client (Ktor client), DTOs, and the SSE handling. UI is separate per app.

## Consequences

**Good:** one language and one set of DTOs; the SSE/REST client is written and tested once; the
mobile client can be built and tested against the same loopback fake as the phone app; no new
toolchain.

**Bad:** no iOS client (accepted — out of scope); two APKs to build and sideload; sharing code between
an app that *serves* and an app that *consumes* the API requires discipline to keep the shared module
free of platform-specific server code.

**Rejected:** React Native (new toolchain, duplicate DTOs); Flutter (same); KMP with a shared UI
(premature for two Android apps).

---
