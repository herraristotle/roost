package dev.roost.server

import dev.roost.server.auth.PairingStore
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import java.net.InetSocketAddress

/**
 * Runs the API on the phone.
 *
 * Binds to the Tailscale interface only — never to `0.0.0.0`. The design's
 * threat model (T2) treats the tailnet as defence in depth, not as the sole
 * control, but there is no reason to also be reachable on the LAN or on a
 * cellular interface where any carrier-side host could probe it.
 *
 * @param host the Tailscale address (100.x.y.z or a MagicDNS name resolved by
 *   the caller). Binding elsewhere is a configuration error, not a supported
 *   mode.
 */
class RoostServer(
    private val api: RoostApi,
    private val events: EventBus,
    private val pairing: PairingStore,
    private val uploads: UploadStore,
    private val jwtSecret: ByteArray,
    private val audience: String,
    private val port: Int = 8443,
) {

    private var engine: EmbeddedServer<*, *>? = null

    fun start(host: String) {
        require(host != "0.0.0.0" && host != "::") {
            "refusing to bind to $host: the API must listen on the Tailscale interface only"
        }
        // 0 asks the OS for a free port, which tests use to avoid collisions.
        require(port in 0..65535) { "invalid port $port" }
        require(jwtSecret.size >= 32) { "JWT secret must be at least 256 bits" }

        engine = embeddedServer(CIO, port = port, host = host) {
            roostModule(api, events, pairing, uploads, jwtSecret, audience)
        }.also { it.start(wait = false) }
    }

    /** The address actually bound, for logging without leaking anything else. */
    fun boundAddress(): InetSocketAddress? = null // CIO does not expose it; see start log

    fun stop() {
        engine?.stop(gracePeriodMillis = 500, timeoutMillis = 2_000)
        engine = null
    }

    val isRunning: Boolean get() = engine != null
}
