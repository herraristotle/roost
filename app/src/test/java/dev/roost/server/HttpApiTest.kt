package dev.roost.server

import dev.roost.data.InMemoryStore
import dev.roost.domain.InMemoryAttachmentStorage
import dev.roost.domain.MessageService
import dev.roost.server.auth.PairingStore
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The API over real HTTP, with real routing, auth middleware and JSON.
 *
 * The unit tests prove the decisions; this proves the wiring: that a token
 * minted by the auth endpoint is accepted by the send endpoint, that a revoked
 * device is refused, and that problem+json is what actually comes back.
 */
class HttpApiTest {

    private val secret = ByteArray(32) { 3 }
    private val key = "test-public-key"

    private class Harness(
        val pairing: PairingStore,
        val uploads: UploadStore,
        val api: RoostApi,
        val store: InMemoryStore,
        val events: EventBus,
    )

    private fun harness(): Harness {
        val store = InMemoryStore()
        val pairing = PairingStore()
        val uploads = UploadStore(Files.createTempDirectory("roost-http").toFile())
        val events = EventBus()
        val api = RoostApi(
            store,
            MessageService(store, InMemoryAttachmentStorage()),
            SendGuard(),
            events,
        )
        return Harness(pairing, uploads, api, store, events)
    }

    private fun io.ktor.server.testing.ApplicationTestBuilder.install(h: Harness) {
        application {
            roostModule(h.api, h.events, h.pairing, h.uploads, secret, "roost")
        }
    }

    /** Pairs a device and returns (deviceId, token). */
    private suspend fun io.ktor.client.HttpClient.pairAndToken(
        h: Harness,
        name: String = "Test client",
    ): Pair<String, String> {
        val code = h.pairing.issueCode().code
        val claim = post("/v1/pair/claim") {
            contentType(ContentType.Application.Json)
            setBody("""{"code":"$code","deviceName":"$name","publicKey":"$key"}""")
        }
        assertEquals(HttpStatusCode.Accepted, claim.status)
        val deviceId = Json.parseToJsonElement(claim.bodyAsText())
            .jsonObject["deviceId"]!!.jsonPrimitive.content

        h.pairing.approve(deviceId)

        val tokenResponse = post("/v1/auth/token") {
            contentType(ContentType.Application.Json)
            setBody("""{"deviceId":"$deviceId","publicKey":"$key"}""")
        }
        assertEquals(HttpStatusCode.OK, tokenResponse.status)
        val token = Json.parseToJsonElement(tokenResponse.bodyAsText())
            .jsonObject["token"]!!.jsonPrimitive.content
        return deviceId to token
    }

    @Test
    fun `health needs no auth`() = testApplication {
        install(harness())
        assertEquals(HttpStatusCode.OK, client.get("/v1/device/health").status)
    }

    @Test
    fun `an unauthenticated request is refused`() = testApplication {
        install(harness())
        val response = client.get("/v1/conversations")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("unauthenticated", body["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun `pairing, token and a send all work over http`() = testApplication {
        val h = harness()
        install(h)
        val (_, token) = client.pairAndToken(h)

        val response = client.post("/v1/conversations/x/messages") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"recipients":["+15551230000"],"body":"hello","confirm":true}""")
        }

        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("QUEUED", body["status"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a revoked device is refused even with an unexpired token`() = testApplication {
        val h = harness()
        install(h)
        val (deviceId, token) = client.pairAndToken(h)

        h.pairing.revoke(deviceId)

        val response = client.get("/v1/conversations") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("device_revoked", body["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a token from another server is refused`() = testApplication {
        val h = harness()
        install(h)
        val otherSecret = ByteArray(32) { 99 }
        val forged = dev.roost.server.auth.Jwt.issue(
            dev.roost.server.auth.Jwt.Claims(
                subject = "dev_x",
                deviceId = "dev_x",
                audience = "roost",
                issuedAt = 0,
                expiresAt = Long.MAX_VALUE,
                scopes = setOf("read", "send", "admin"),
                tokenId = "j",
            ),
            otherSecret,
        )
        val response = client.get("/v1/conversations") {
            header(HttpHeaders.Authorization, "Bearer $forged")
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `an unknown pairing code is refused`() = testApplication {
        install(harness())
        val response = client.post("/v1/pair/claim") {
            contentType(ContentType.Application.Json)
            setBody("""{"code":"bogus","deviceName":"x","publicKey":"$key"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, response.status)
    }

    @Test
    fun `a token cannot be minted for an unapproved device`() = testApplication {
        val h = harness()
        install(h)
        val code = h.pairing.issueCode().code
        val claim = client.post("/v1/pair/claim") {
            contentType(ContentType.Application.Json)
            setBody("""{"code":"$code","deviceName":"x","publicKey":"$key"}""")
        }
        val deviceId = Json.parseToJsonElement(claim.bodyAsText())
            .jsonObject["deviceId"]!!.jsonPrimitive.content

        // No approval step.
        val response = client.post("/v1/auth/token") {
            contentType(ContentType.Application.Json)
            setBody("""{"deviceId":"$deviceId","publicKey":"$key"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `an oversized upload is refused by the guard`() = testApplication {
        val h = harness()
        install(h)
        val (_, token) = client.pairAndToken(h)

        // 6 MB exceeds the 5 MB cap.
        val ref = h.uploads.put("image/jpeg", "big.jpg", ByteArray(6 * 1024 * 1024))
        val response = client.post("/v1/conversations/x/messages") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(
                """{"recipients":["+15551230000"],"body":null,"confirm":true,"attachmentIds":["${ref.id}"]}""",
            )
        }

        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertEquals(
            "attachment_too_large",
            Json.parseToJsonElement(response.bodyAsText()).jsonObject["code"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `an unknown attachment id is a bad request`() = testApplication {
        val h = harness()
        install(h)
        val (_, token) = client.pairAndToken(h)

        val response = client.post("/v1/conversations/x/messages") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"recipients":["+15551230000"],"body":null,"confirm":true,"attachmentIds":["att_nope"]}""")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `sse requires authentication`() = testApplication {
        install(harness())
        val response = client.get("/v1/events")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `sse rejects a token without the read scope`() = testApplication {
        val h = harness()
        install(h)
        val (deviceId, _) = client.pairAndToken(h)
        val narrow = dev.roost.server.auth.Jwt.issue(
            dev.roost.server.auth.Jwt.Claims(
                subject = deviceId,
                deviceId = deviceId,
                audience = "roost",
                issuedAt = 0,
                expiresAt = Long.MAX_VALUE,
                scopes = setOf("send"),
                tokenId = "j",
            ),
            secret,
        )
        val response = client.get("/v1/events") {
            header(HttpHeaders.Authorization, "Bearer $narrow")
        }
        assertEquals(HttpStatusCode.Forbidden, response.status)
    }
}
