# ADR-0002 — Tailscale as the private transport

**Status:** accepted · 2026-11-28

## Context

Clients must reach the phone over a private network. The phone is on a mobile network or home Wi-Fi
behind CGNAT, its IP changes, and there is no port forwarding. The user already chose Tailscale.

## Decision

Use Tailscale. The phone runs the Tailscale Android app; clients join the same tailnet; the API is
reached at the phone's MagicDNS name on `:8443` with a certificate obtained via `tailscale cert`.
Tailscale ACLs restrict the tailnet so only tagged client devices may reach the phone on that port.

## Consequences

**Good:** no port forwarding, no dynamic DNS, works behind CGNAT; device identity and key rotation
handled by WireGuard; MagicDNS gives a stable name for the QR code; `tailscale cert` gives a
browser-trusted TLS certificate, so no self-signed-cert UX; ACLs give per-device authorisation for
free.

**Bad:** a third-party coordination server sees device metadata (not traffic); the tailnet becomes a
dependency — if Tailscale is down, clients cannot reach the phone; two apps must stay alive on the
phone (Tailscale + Roost), and Samsung's battery manager can kill either.

**Mitigations:** the API authenticates independently of the tailnet (per-device keys, short-lived
tokens), so a tailnet compromise is not sufficient for access; the client shows a clear
"Tailscale disconnected" state; onboarding instructs the user to exclude both apps from battery
optimisation.

**Rejected:** plain WireGuard (needs a reachable endpoint and manual key distribution — the user's
phone has no stable address); a reverse tunnel to a VPS (adds a server to operate and a data path
through it); LAN-only (the point is remote access).

---
