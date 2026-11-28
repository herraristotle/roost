# ADR-0010 — Build and verification toolchain

**Status:** accepted · 2026-11-28

## Context

Development happens in WSL2 (Ubuntu, JDK 25 present, no Android SDK on the Linux side, no `adb` on
PATH, no emulator running). The Windows host has the Android SDK at
`C:\Users\sysadmin\AppData\Local\Android\Sdk` with platforms 36/37, build-tools 36, emulator, and
`adb.exe` — but **no system image for API 33**, and no AVDs.

## Decision

- **Toolchain:** JDK 17 (Gradle 8.x supports it; JDK 25 is too new for AGP 8.7), Android SDK
  command-line tools installed under `~/android-sdk` in WSL, `local.properties` pointing at it. Gradle
  wrapper committed.
- **Emulator:** use the **Windows-side** emulator (`C:\…\Sdk\emulator\emulator.exe`) with an
  **API 33 (Android 13) Google APIs x86_64** image to match the S20, driven from WSL via
  `adb.exe`. Install the image with `sdkmanager "system-images;android-33;google_apis;x86_64"`.
  `adb.exe` is reachable from WSL at
  `/mnt/c/Users/sysadmin/AppData/Local/Android/Sdk/platform-tools/adb.exe`.
- **Device testing:** real S20 over USB (Windows `adb.exe`), with `adb reverse` unnecessary because
  Tailscale provides the path; use `adb forward tcp:8443 tcp:8443` for direct testing.
- **One-command run:** `./gradlew :app:installDebug` + `adb shell am start` via a `scripts/run.sh`,
  and `npm --prefix web ci && npm --prefix web run dev` for the web client.
- **Tests:** JVM unit tests for the domain/state machine/PDU parser; instrumented tests for Room +
  SQLCipher; a **loopback telephony fake** (a `TelephonyGateway` interface with a mock implementation
  that simulates the provider, delivery receipts, MMS download and error codes) so the entire stack
  runs without a SIM; contract tests against the OpenAPI schema.

## Consequences

**Good:** emulator matches the target OS; the loopback fake makes "SMS and MMS work end to end in
mock mode" achievable without spending money on SMS; the Windows emulator avoids nested-virtualisation
problems in WSL2.

**Bad:** crossing the WSL/Windows boundary for `adb` adds friction (path translation, file
permissions); the API 33 image must be downloaded (~1.5 GB); JDK 17 must be installed (JDK 25 is
present but incompatible with AGP 8.7 — either install 17 or use AGP 8.13+ which supports newer JDKs;
decide at build time).

**Rejected:** building entirely on Windows (slower shell tooling, worse for scripting); a cloud device
farm (cost, and real SMS/MMS still needs the physical SIM).
