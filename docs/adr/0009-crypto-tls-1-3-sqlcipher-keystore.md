# ADR-0009 — Crypto: TLS 1.3 + SQLCipher + Keystore; no application-layer E2EE in v1

**Status:** accepted · 2026-11-28

## Context

The spec asks for "E2EE between phone and clients". In this architecture both ends are the user's own
devices and the only transport is a WireGuard tailnet with TLS on top. httpsms's "E2E" is a cautionary
tale: AES-CFB without a MAC, `java.util.Random` IVs, a passphrase hashed with SHA-256, key in
SharedPreferences, attachments in the clear.

## Decision

- Transport: TLS 1.3 (tailnet cert) **inside** WireGuard. Two independent layers.
- At rest on the phone: SQLCipher AES-256, key wrapped by a Keystore AES-GCM key.
- Attachments: AES-GCM per file, key derived from the DB key via HKDF with the file id as info.
- Device authentication: P-256 keys generated in the platform keystore; server stores public keys
  only.
- **No additional application-layer message encryption in v1.**

## Consequences

**Good:** no home-grown crypto; the threat model's real adversaries (stolen client, tailnet peer,
malicious app, phone theft) are all addressed by transport + at-rest + device auth; attachments are
covered, unlike httpsms; nothing to get subtly wrong.

**Bad:** the phone's OS (or a rooted phone) can read plaintext — accepted in T9; a future
"zero-knowledge backup" feature would need real E2EE and is explicitly out of scope.

**Rejected:** a passphrase-based E2EE layer (the httpsms model — broken); per-message public-key
encryption to each client (key management complexity with no threat-model gain, since the phone must
decrypt to send SMS anyway).

---
