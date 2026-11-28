package dev.roost.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PhoneNumberTest {

    @Test
    fun `digits strips formatting`() {
        assertEquals("15551234567", PhoneNumber.digits("+1 (555) 123-4567"))
        assertEquals("15551234567", PhoneNumber.digits("1-555-123-4567"))
    }

    @Test
    fun `normalize keeps the plus when present`() {
        assertEquals("+15551234567", PhoneNumber.normalize("+1 (555) 123-4567"))
        assertEquals("15551234567", PhoneNumber.normalize("1 555 123 4567"))
    }

    @Test
    fun `participant key is order independent`() {
        val a = PhoneNumber.participantKey(listOf("+15550001", "+15550002"))
        val b = PhoneNumber.participantKey(listOf("+15550002", "+15550001"))
        assertEquals(a, b)
    }

    @Test
    fun `participant key ignores formatting differences`() {
        assertEquals(
            PhoneNumber.participantKey(listOf("+1 (555) 000-0001")),
            PhoneNumber.participantKey(listOf("15550000001")),
        )
    }

    @Test
    fun `duplicate participants collapse`() {
        val key = PhoneNumber.participantKey(listOf("+15550001", "15550001", "+1 555 0001"))
        assertEquals("15550001", key)
    }

    @Test
    fun `group of three differs from direct`() {
        val direct = PhoneNumber.participantKey(listOf("+15550001", "+15550002"))
        val group = PhoneNumber.participantKey(listOf("+15550001", "+15550002", "+15550003"))
        assertNotEquals(direct, group)
    }

    @Test
    fun `blank entries are dropped rather than creating empty keys`() {
        val key = PhoneNumber.participantKey(listOf("+15550001", "", "  "))
        assertEquals("15550001", key)
    }

    @Test
    fun `direct key is symmetric`() {
        assertEquals(
            PhoneNumber.directKey("+15550001", "+15550002"),
            PhoneNumber.directKey("+15550002", "+15550001"),
        )
    }

    @Test
    fun `a number with no digits is rejected`() {
        assertTrue(runCatching { PhoneNumber.normalize("abc") }.isFailure)
    }
}
