package dev.roost.server

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RoostServerTest {

    private fun server(
        secret: ByteArray = ByteArray(32) { 1 },
        port: Int = 8443,
    ): RoostServer {
        val store = dev.roost.data.InMemoryStore()
        val guard = SendGuard()
        val api = RoostApi(
            store,
            dev.roost.domain.MessageService(store, dev.roost.domain.InMemoryAttachmentStorage()),
            guard,
            EventBus(),
        )
        val uploads = UploadStore(
            java.nio.file.Files.createTempDirectory("roost-test-uploads").toFile(),
        )
        return RoostServer(
            api,
            EventBus(),
            dev.roost.server.auth.PairingStore(),
            uploads,
            secret,
            "roost",
            port,
        )
    }

    @Test
    fun `binding to a wildcard address is refused`() {
        // This is the difference between "reachable on my tailnet" and "reachable
        // from the coffee shop wifi".
        listOf("0.0.0.0", "::").forEach { host ->
            assertFailsWith<IllegalArgumentException>("must refuse $host") {
                server().start(host)
            }
        }
    }

    @Test
    fun `a short jwt secret is refused`() {
        assertFailsWith<IllegalArgumentException> {
            server(secret = ByteArray(16)).start("100.64.0.1")
        }
    }

    @Test
    fun `a negative port is refused`() {
        assertFailsWith<IllegalArgumentException> {
            server(port = -1).start("100.64.0.1")
        }
    }

    @Test
    fun `port 0 is accepted so the OS can pick a free one`() {
        // Used by tests to avoid collisions; the engine resolves it.
        val s = server(port = 0)
        s.start("127.0.0.1")
        assertTrue(s.isRunning)
        s.stop()
    }

    @Test
    fun `not running before start and not running after stop`() {
        // Port 0 lets the OS pick a free port: a fixed port would collide with
        // whatever else the CI runner is doing.
        val s = server(port = 0)
        assertTrue(!s.isRunning)
        s.start("127.0.0.1")
        assertTrue(s.isRunning)
        s.stop()
        assertTrue(!s.isRunning)
    }
}
