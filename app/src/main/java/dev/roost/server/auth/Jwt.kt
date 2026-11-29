package dev.roost.server.auth

import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * A minimal, auditable HS256 JWT.
 *
 * Deliberately hand-rolled rather than pulling a JWT library: this token format
 * is small, the failure modes are well understood, and a dependency we cannot
 * easily audit is a worse trade than 100 lines we can. The signature comparison
 * is constant-time, which is the mistake most hand-rolled verifiers make.
 *
 * This is *not* a general-purpose JWT implementation. It supports exactly the
 * claims Roost needs, rejects `alg` confusion by ignoring the header's `alg`
 * entirely, and never accepts `none`.
 */
object Jwt {

    class InvalidToken(message: String) : Exception(message)

    data class Claims(
        val subject: String,
        val deviceId: String,
        val audience: String,
        val issuedAt: Long,
        val expiresAt: Long,
        val scopes: Set<String>,
        val tokenId: String,
    ) {
        fun isExpired(now: Long): Boolean = now >= expiresAt
    }

    private const val HEADER = """{"alg":"HS256","typ":"JWT"}"""

    private val encoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder: Base64.Decoder = Base64.getUrlDecoder()

    fun issue(claims: Claims, secret: ByteArray): String {
        val header = encoder.encodeToString(HEADER.toByteArray(Charsets.UTF_8))
        val payload = encoder.encodeToString(encodePayload(claims).toByteArray(Charsets.UTF_8))
        val signingInput = "$header.$payload"
        val signature = encoder.encodeToString(sign(signingInput, secret))
        return "$signingInput.$signature"
    }

    /**
     * Verifies signature, audience and expiry.
     *
     * @param expectedAudience the token must be minted for this audience; a token
     *   for another service must not be replayable here.
     */
    fun verify(token: String, secret: ByteArray, expectedAudience: String, now: Long): Claims {
        val parts = token.split('.')
        if (parts.size != 3) throw InvalidToken("malformed token")
        val (header, payload, signature) = parts

        // Reject anything whose header is not exactly what we issue. This is what
        // prevents alg confusion: we never read an algorithm from the token.
        val decodedHeader = runCatching { String(decoder.decode(header), Charsets.UTF_8) }
            .getOrElse { throw InvalidToken("undecodable header") }
        if (decodedHeader != HEADER) throw InvalidToken("unexpected header")

        val expected = sign("$header.$payload", secret)
        val actual = runCatching { decoder.decode(signature) }
            .getOrElse { throw InvalidToken("undecodable signature") }
        if (!MessageDigest.isEqual(expected, actual)) throw InvalidToken("bad signature")

        val claims = runCatching {
            decodePayload(String(decoder.decode(payload), Charsets.UTF_8))
        }.getOrElse { throw InvalidToken("undecodable payload") }

        if (claims.audience != expectedAudience) throw InvalidToken("wrong audience")
        if (claims.isExpired(now)) throw InvalidToken("expired")
        return claims
    }

    private fun sign(input: String, secret: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(input.toByteArray(Charsets.UTF_8))
    }

    // --- payload -------------------------------------------------------------
    // Hand-encoded so the exact byte sequence is stable and reviewable. A JSON
    // library would work, but this keeps the wire format explicit.

    private fun encodePayload(c: Claims): String = buildString {
        append('{')
        field("sub", c.subject)
        append(',')
        field("did", c.deviceId)
        append(',')
        field("aud", c.audience)
        append(",\"iat\":").append(c.issuedAt)
        append(",\"exp\":").append(c.expiresAt)
        append(",\"jti\":")
        field("jti", c.tokenId)
        append(",\"scp\":[")
        c.scopes.sorted().forEachIndexed { i, scope ->
            if (i > 0) append(',')
            field(null, scope)
        }
        append("]}")
    }

    private fun StringBuilder.field(name: String?, value: String) {
        if (name != null) {
            append('"').append(name).append("\":")
        }
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch < ' ') append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }

    private fun decodePayload(json: String): Claims {
        val sub = stringField(json, "sub")
        val did = stringField(json, "did")
        val aud = stringField(json, "aud")
        val iat = longField(json, "iat")
        val exp = longField(json, "exp")
        val jti = stringField(json, "jti")
        val scopes = stringArrayField(json, "scp").toSet()
        return Claims(sub, did, aud, iat, exp, scopes, jti)
    }

    private fun stringField(json: String, name: String): String {
        val key = "\"$name\":\""
        val start = json.indexOf(key)
        if (start < 0) throw InvalidToken("missing $name")
        val from = start + key.length
        val sb = StringBuilder()
        var i = from
        while (i < json.length) {
            when (val ch = json[i]) {
                '"' -> return sb.toString()
                '\\' -> {
                    i++
                    if (i >= json.length) throw InvalidToken("truncated escape")
                    when (val esc = json[i]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 >= json.length) throw InvalidToken("truncated unicode escape")
                            val code = json.substring(i + 1, i + 5).toIntOrNull(16)
                                ?: throw InvalidToken("bad unicode escape")
                            sb.append(code.toChar())
                            i += 4
                        }
                        else -> throw InvalidToken("bad escape \\$esc")
                    }
                }
                else -> sb.append(ch)
            }
            i++
        }
        throw InvalidToken("unterminated $name")
    }

    private fun longField(json: String, name: String): Long {
        val key = "\"$name\":"
        val start = json.indexOf(key)
        if (start < 0) throw InvalidToken("missing $name")
        var i = start + key.length
        val begin = i
        while (i < json.length && (json[i] == '-' || json[i].isDigit())) i++
        return json.substring(begin, i).toLongOrNull() ?: throw InvalidToken("bad $name")
    }

    private fun stringArrayField(json: String, name: String): List<String> {
        val key = "\"$name\":["
        val start = json.indexOf(key)
        if (start < 0) return emptyList()
        val end = json.indexOf(']', start)
        if (end < 0) throw InvalidToken("unterminated $name")
        val body = json.substring(start + key.length, end)
        if (body.isBlank()) return emptyList()
        // Scopes are restricted to a safe alphabet at issue time, so a simple
        // split on the quoted commas is sound here.
        return body.split(',').map {
            val v = it.trim()
            if (!v.startsWith("\"") || !v.endsWith("\"")) throw InvalidToken("bad $name entry")
            v.substring(1, v.length - 1)
        }
    }
}
