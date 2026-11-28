# ADR-0003 — SQLite (Room + SQLCipher) as the source of truth

**Status:** accepted · 2026-11-28

## Context

The phone is authoritative. It needs transactional ordering, idempotency, a durable outbox, and
encryption at rest. The system SMS/MMS providers exist but cannot hold our extra state (idempotency
keys, queue leases, audit) and are shared with other apps.

## Decision

Room over SQLCipher, with the database key wrapped by an Android Keystore key. The system providers
are treated as an **external source to sync from and mirror to**, never as our store.

## Consequences

**Good:** real transactions give per-conversation `seq` and idempotency; `UPDATE … RETURNING` gives
the atomic-claim pattern borrowed from httpsms; SQLCipher + Keystore satisfies T6; migrations are
versioned and testable; the provider stays coherent for the rest of the OS because we write to it as
the default app.

**Bad:** two sources to keep consistent (our DB and the provider) — requires a reconciliation job and
careful watermarks; SQLCipher adds ~4 MB and a small CPU cost; Room's KSP setup adds build time.

**Rejected:** the provider as the store (no room for our fields, and another app taking the role would
strand us); a JSON file (no transactions, no indexes, corruption risk); Realm/ObjectBox (licensing and
maintenance risk).

---
