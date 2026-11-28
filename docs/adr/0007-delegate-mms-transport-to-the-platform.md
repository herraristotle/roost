# ADR-0007 — Delegate MMS transport to the platform; implement the receive path ourselves

**Status:** accepted · 2026-11-28

## Context

`docs/01-mms-reuse-study.md` established: (a) the gateway's send path is correct and Apache-2.0;
(b) no reference implements inbound MMS download; (c) hand-rolled MMSC transports (LibreSMS) are
broken on modern Android because `SetProcessDefaultNetwork` no longer binds sockets.

## Decision

**Send:** AOSP `PduComposer` (copied, Apache-2.0 headers preserved) → `FileProvider` →
`SmsManager.sendMultimediaMessage`, with pre-send downscaling and a hard size cap.

**Receive:** implement the full path: `WAP_PUSH_DELIVER` → parse `m-notification.ind` →
`SmsManager.downloadMultimediaMessage` → read the retrieve-conf from `content://mms` → store parts →
resolve the group thread from all `addr` rows.

Hold the SMS role by declaring all five role-qualifying components.

## Consequences

**Good:** APN selection, MMS-network bring-up, proxy handling, retries and per-SIM routing stay with
the platform — the part that is hardest to get right and most carrier-specific; multi-recipient `to[]`
gives group MMS on send; the receive path becomes complete for the first time.

**Bad:** we depend on the platform's MMS implementation (which varies by OEM — One UI included); the
download authorisation for a default app must be verified on hardware; downscaling is our job.

**Risk accepted:** if the platform refuses `downloadMultimediaMessage` to a third-party default app on
One UI, we fall back to the gateway's model (read what the platform downloaded) and MMS receive
requires Google Messages to remain installed but not default — a documented degradation, not a
silent one.

---
