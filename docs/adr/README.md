# Architecture Decision Records

One file per decision. Format: Context → Decision → Consequences (including what was rejected and
why). ADRs are immutable once accepted; supersede rather than rewrite.

| # | Decision | Status |
|---|---|---|
| [0001](0001-kotlin-compose-for-the-phone-app.md) | Kotlin + Compose for the phone app and on-device server | accepted |
| [0002](0002-tailscale-as-the-private-transport.md) | Tailscale as the private transport | accepted |
| [0003](0003-sqlite-room-sqlcipher-as-the-source.md) | SQLite (Room + SQLCipher) as the source of truth | accepted |
| [0004](0004-sse-for-real-time-not-websocket.md) | SSE for real-time, not WebSocket | accepted |
| [0005](0005-compose-mobile-client-sharing-models-with.md) | Compose mobile client sharing models with the phone app | accepted |
| [0006](0006-datasync-foreground-service-with-a-specialuse.md) | `dataSync` foreground service, with a `specialUse` migration path | accepted |
| [0007](0007-delegate-mms-transport-to-the-platform.md) | Delegate MMS transport to the platform; implement receive ourselves | accepted |
| [0008](0008-react-typescript-vite-for-the-web.md) | React + TypeScript + Vite for the web client | accepted |
| [0009](0009-crypto-tls-1-3-sqlcipher-keystore.md) | Crypto: TLS 1.3 + SQLCipher + Keystore; no app-layer E2EE in v1 | accepted |
| [0010](0010-build-and-verification-toolchain.md) | Build and verification toolchain | accepted |
