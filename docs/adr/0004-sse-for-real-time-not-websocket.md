# ADR-0004 — SSE for real-time, not WebSocket

**Status:** accepted · 2026-11-28

## Context

Clients need low-latency updates (new message, delivery state, typing is not required). Traffic is
overwhelmingly server→client. The network path is a tailnet, sometimes through a phone radio that
drops connections.

## Decision

Server-Sent Events at `GET /v1/events`, with an `event_outbox` table for replay and `Last-Event-ID`
resumption. Client commands remain ordinary REST calls.

## Consequences

**Good:** automatic reconnect semantics are built into `EventSource`; `Last-Event-ID` gives
gap-free resume from our outbox; works through proxies and Tailscale without upgrade handshakes; far
less server code than a WebSocket session manager; easy to test with `curl`.

**Bad:** unidirectional — every client action is a separate HTTP request (acceptable: sends are
infrequent); one connection per client (fine at this scale); HTTP/1.1 connection limits if a client
opens many tabs (mitigate: one shared `EventSource` per origin in the web client).

**Rejected:** WebSocket (bidirectional framing we do not need, plus manual reconnect/heartbeat);
long-polling (wasteful, worse latency); push notifications via FCM (requires Google services and
leaks metadata to Google — unacceptable for this threat model).

---
