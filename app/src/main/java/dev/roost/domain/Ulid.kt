package dev.roost.domain

import java.security.SecureRandom

/**
 * ULIDs: 48-bit millisecond timestamp + 80 bits of randomness, Crockford base32.
 * Lexicographically sortable by creation time, which is what we rely on for
 * cursor pagination and event ordering.
 */
object Ulid {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private const val TIME_CHARS = 10
    private const val RANDOM_CHARS = 16

    private val secureRandom = SecureRandom()

    fun generate(now: Long = System.currentTimeMillis()): String {
        val out = CharArray(TIME_CHARS + RANDOM_CHARS)
        var t = now
        for (i in TIME_CHARS - 1 downTo 0) {
            out[i] = ALPHABET[(t and 0x1F).toInt()]
            t = t ushr 5
        }
        val bytes = ByteArray(10)
        secureRandom.nextBytes(bytes)
        // 80 random bits -> 16 chars of 5 bits each.
        var acc = 0L
        var bits = 0
        var pos = TIME_CHARS
        for (b in bytes) {
            acc = (acc shl 8) or (b.toLong() and 0xFF)
            bits += 8
            while (bits >= 5 && pos < out.size) {
                bits -= 5
                out[pos++] = ALPHABET[((acc ushr bits) and 0x1F).toInt()]
            }
        }
        return String(out)
    }

    /** Milliseconds encoded in a ULID. Throws on malformed input. */
    fun timestamp(ulid: String): Long {
        require(ulid.length == TIME_CHARS + RANDOM_CHARS) { "not a ULID: $ulid" }
        var t = 0L
        for (i in 0 until TIME_CHARS) {
            val v = ALPHABET.indexOf(ulid[i])
            require(v >= 0) { "not a ULID: $ulid" }
            t = (t shl 5) or v.toLong()
        }
        return t
    }
}
