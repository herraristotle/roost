package dev.roost.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UlidTest {

    @Test
    fun `generates 26 characters from the Crockford alphabet`() {
        val id = Ulid.generate()
        assertEquals(26, id.length)
        assertTrue(id.all { it in "0123456789ABCDEFGHJKMNPQRSTVWXYZ" }, id)
    }

    @Test
    fun `encodes and decodes the timestamp`() {
        val now = 1_700_000_000_000L
        assertEquals(now, Ulid.timestamp(Ulid.generate(now)))
    }

    @Test
    fun `ids sort lexicographically by time`() {
        val early = Ulid.generate(1_000L)
        val late = Ulid.generate(2_000L)
        assertTrue(early < late, "$early should sort before $late")
    }

    @Test
    fun `ids are unique within the same millisecond`() {
        val ids = (1..500).map { Ulid.generate(1_000L) }.toSet()
        assertEquals(500, ids.size)
    }

    @Test
    fun `malformed input is rejected`() {
        assertTrue(runCatching { Ulid.timestamp("nope") }.isFailure)
        assertTrue(runCatching { Ulid.timestamp("U".repeat(26)) }.isFailure)
    }
}
