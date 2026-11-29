package dev.roost.server.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class JwtTest {

    private val secret = ByteArray(32) { it.toByte() }
    private val otherSecret = ByteArray(32) { (it + 1).toByte() }
    private val now = 1_700_000_000_000L

    private fun claims(
        expiresAt: Long = now + 15 * 60 * 1000,
        audience: String = "roost",
        scopes: Set<String> = setOf("send", "read"),
    ) = Jwt.Claims(
        subject = "device-1",
        deviceId = "device-1",
        audience = audience,
        issuedAt = now,
        expiresAt = expiresAt,
        scopes = scopes,
        tokenId = "jti-1",
    )

    @Test
    fun `round trips`() {
        val token = Jwt.issue(claims(), secret)
        val verified = Jwt.verify(token, secret, "roost", now)
        assertEquals("device-1", verified.subject)
        assertEquals(setOf("send", "read"), verified.scopes)
        assertEquals(now + 15 * 60 * 1000, verified.expiresAt)
    }

    @Test
    fun `a token with three parts is produced`() {
        assertEquals(3, Jwt.issue(claims(), secret).split('.').size)
    }

    @Test
    fun `a wrong secret is rejected`() {
        val token = Jwt.issue(claims(), secret)
        assertFailsWith<Jwt.InvalidToken> { Jwt.verify(token, otherSecret, "roost", now) }
    }

    @Test
    fun `tampered payload is rejected`() {
        val token = Jwt.issue(claims(), secret)
        val parts = token.split('.')
        val payload = parts[1].toCharArray().also { it[2] = if (it[2] == 'A') 'B' else 'A' }
        val forged = "${parts[0]}.${String(payload)}.${parts[2]}"
        assertFailsWith<Jwt.InvalidToken> { Jwt.verify(forged, secret, "roost", now) }
    }

    @Test
    fun `alg none is rejected`() {
        // The classic attack: strip the signature and set alg=none.
        val header = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("""{"alg":"none","typ":"JWT"}""".toByteArray())
        val payload = Jwt.issue(claims(), secret).split('.')[1]
        assertFailsWith<Jwt.InvalidToken> { Jwt.verify("$header.$payload.", secret, "roost", now) }
    }

    @Test
    fun `an expired token is rejected`() {
        val token = Jwt.issue(claims(expiresAt = now - 1), secret)
        assertFailsWith<Jwt.InvalidToken> { Jwt.verify(token, secret, "roost", now) }
    }

    @Test
    fun `expiry is exclusive at the boundary`() {
        val token = Jwt.issue(claims(expiresAt = now), secret)
        assertFailsWith<Jwt.InvalidToken> { Jwt.verify(token, secret, "roost", now) }
        assertTrue(Jwt.verify(token, secret, "roost", now - 1).expiresAt == now)
    }

    @Test
    fun `a token for another audience is rejected`() {
        val token = Jwt.issue(claims(audience = "somewhere-else"), secret)
        assertFailsWith<Jwt.InvalidToken> { Jwt.verify(token, secret, "roost", now) }
    }

    @Test
    fun `malformed tokens are rejected without throwing something unexpected`() {
        listOf("", "a", "a.b", "a.b.c.d", "....").forEach { bad ->
            assertFailsWith<Jwt.InvalidToken>("must reject <$bad>") {
                Jwt.verify(bad, secret, "roost", now)
            }
        }
    }

    @Test
    fun `scope order does not affect the token`() {
        val a = Jwt.issue(claims(scopes = setOf("read", "send")), secret)
        val b = Jwt.issue(claims(scopes = setOf("send", "read")), secret)
        assertEquals(a, b, "scopes are sorted so the encoding is deterministic")
    }

    @Test
    fun `empty scopes round trip`() {
        val token = Jwt.issue(claims(scopes = emptySet()), secret)
        assertEquals(emptySet(), Jwt.verify(token, secret, "roost", now).scopes)
    }

    @Test
    fun `two different tokens for different devices differ`() {
        val a = Jwt.issue(claims(), secret)
        val b = Jwt.issue(claims().copy(subject = "device-2", deviceId = "device-2"), secret)
        assertNotEquals(a, b)
    }
}
