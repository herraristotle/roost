# ADR-0008 — React + TypeScript + Vite for the web client

**Status:** accepted · 2026-11-28

## Context

The web client is a single-user messaging UI, served over the tailnet, talking to one API. It needs
fast iteration, good SSE support, and no server-side rendering (there is no public traffic).

## Decision

React 19 + TypeScript + Vite, TanStack Query for cache/retry, Tailwind for styling, `EventSource` for
SSE, IndexedDB for the offline outbox.

## Consequences

**Good:** smallest viable toolchain; static build deployable anywhere (or served by the phone itself);
TanStack Query's retry/backoff matches the "phone unreachable" model; strong typing from the OpenAPI
schema.

**Bad:** no SSR (irrelevant); a static bundle must be served from somewhere — in v1 the phone serves it
from the Ktor server so there is exactly one origin and no CORS.

**Rejected:** Next.js (SSR/routing we do not need, heavier); Svelte (smaller ecosystem for the chart
and virtualised-list libraries we will want); plain HTML/JS (the compose flow and optimistic updates
warrant a framework).

---
