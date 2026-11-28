# ADR-0006 — `dataSync` foreground service, with a `specialUse` migration path

**Status:** accepted · 2026-11-28 · **revised for the API 33 target**

## Context

The phone must run a server continuously. Foreground-service typing has changed twice, and the
distinction that matters is **targetSdk**, not the device's OS version:

- **targetSdk 34 (Android 14):** a `foregroundServiceType` becomes mandatory; omitting it throws
  `MissingForegroundServiceTypeException` at `startForeground()`, and each type needs its own
  `FOREGROUND_SERVICE_*` permission.
- **targetSdk 35 (Android 15):** `dataSync` is capped at 6 h per 24 h (`Service.onTimeout()`), and
  `BOOT_COMPLETED` receivers may not start `dataSync`/`camera`/`mediaPlayback`/`phoneCall`/
  `mediaProjection`/`microphone` services. `specialUse` and `remoteMessaging` are not restricted.

Both restrictions are gated on the **target SDK of the app**, not on the OS of the device. Our target
device is a **Galaxy S20 on Android 13 (API 33)** — the S20's final release — so an app with
`targetSdk 33` is subject to neither.

## Decision

Keep **`targetSdk 33`** and declare:

```xml
<service android:name=".server.GatewayService"
         android:foregroundServiceType="dataSync" ... />
```
with `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_DATA_SYNC`.

`dataSync` is chosen because it is the accurate type for this workload *and* because on targetSdk 33 it
carries no timeout and no boot-launch restriction. There is no 6-hour cap to design around and no
`onTimeout()` to implement.

**Migration path (only when we choose to raise targetSdk):** add
`android:foregroundServiceType="specialUse"` + `FOREGROUND_SERVICE_SPECIAL_USE` +
`<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="on-device message gateway"/>`,
implement `Service.onTimeout(int,int)` defensively, and verify that a boot receiver can still start it.
This is recorded so the migration is a known, bounded change rather than a surprise.

## Consequences

**Good:** no timeout, no boot restriction, no `onTimeout()` bookkeeping; the type is semantically
correct; the code works unchanged on Android 14–16 devices **as long as we stay at targetSdk 33**.

**Bad:** staying at targetSdk 33 is a deliberate deferral — we forgo Android 14/15 behaviour changes
and will eventually need the migration above. Google Play would refuse a new app at targetSdk 33, but
we sideload, so that constraint does not apply. Samsung's battery manager remains the real threat and
is handled separately (onboarding + `isIgnoringBatteryOptimizations()` check).

**Rejected:** `specialUse` today (introduced in API 34 — an API 33 platform does not know it, and it
buys nothing while targetSdk is 33); `remoteMessaging` (implies cross-device continuity we do not
provide); `targetSdk 35` now (imports two restrictions and an `onTimeout` path for no benefit on this
device).
