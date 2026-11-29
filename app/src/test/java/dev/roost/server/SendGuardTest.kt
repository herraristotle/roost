package dev.roost.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SendGuardTest {

    private var now = 1_000_000L
    private fun guard(limits: SendGuard.Limits = SendGuard.Limits()) = SendGuard({ now }, limits)

    private val peer = "+15551230000"

    @Test
    fun `a known recipient is allowed`() {
        val g = guard()
        val d = g.evaluate("t1", listOf(peer), emptyList(), knownRecipients = setOf("15551230000"))
        assertEquals(SendGuard.Decision.Allow, d)
    }

    @Test
    fun `a new recipient needs confirmation`() {
        val g = guard()
        val d = g.evaluate("t1", listOf(peer), emptyList(), knownRecipients = emptySet())
        assertIs<SendGuard.Decision.NeedsConfirmation>(d)
        assertEquals(peer, d.recipient)
    }

    @Test
    fun `a confirmation unlocks that recipient for that token only`() {
        val g = guard()
        g.confirm("t1", peer)
        assertEquals(
            SendGuard.Decision.Allow,
            g.evaluate("t1", listOf(peer), emptyList(), emptySet()),
        )
        // A different token does not inherit the confirmation.
        assertIs<SendGuard.Decision.NeedsConfirmation>(
            g.evaluate("t2", listOf(peer), emptyList(), emptySet()),
        )
    }

    @Test
    fun `confirmation expires`() {
        val g = guard()
        g.confirm("t1", peer)
        now += 2 * 60 * 1000 + 1
        assertIs<SendGuard.Decision.NeedsConfirmation>(
            g.evaluate("t1", listOf(peer), emptyList(), emptySet()),
        )
    }

    @Test
    fun `confirmation matches despite formatting differences`() {
        val g = guard()
        g.confirm("t1", "+1 (555) 123-0000")
        assertEquals(
            SendGuard.Decision.Allow,
            g.evaluate("t1", listOf("15551230000"), emptyList(), emptySet()),
        )
    }

    @Test
    fun `per minute limit is enforced with retry-after`() {
        val g = guard(SendGuard.Limits(perMinute = 3))
        repeat(3) { g.record("t1") }

        val d = g.evaluate("t1", listOf(peer), emptyList(), setOf("15551230000"))
        val limited = assertIs<SendGuard.Decision.RateLimited>(d)
        assertEquals(SendGuard.Window.MINUTE, limited.window)
        assertTrue(limited.retryAfterSeconds >= 1)
    }

    @Test
    fun `the minute window slides`() {
        val g = guard(SendGuard.Limits(perMinute = 2))
        g.record("t1")
        g.record("t1")
        assertIs<SendGuard.Decision.RateLimited>(g.evaluate("t1", listOf(peer), emptyList(), setOf("15551230000")))

        now += 60_001
        assertEquals(
            SendGuard.Decision.Allow,
            g.evaluate("t1", listOf(peer), emptyList(), setOf("15551230000")),
        )
    }

    @Test
    fun `daily limit is enforced`() {
        val g = guard(SendGuard.Limits(perMinute = 1000, perDay = 2))
        g.record("t1")
        g.record("t1")
        val d = assertIs<SendGuard.Decision.RateLimited>(
            g.evaluate("t1", listOf(peer), emptyList(), setOf("15551230000")),
        )
        assertEquals(SendGuard.Window.DAY, d.window)
    }

    @Test
    fun `one token cannot exhaust another token's budget`() {
        val g = guard(SendGuard.Limits(perMinute = 1))
        g.record("t1")
        assertIs<SendGuard.Decision.RateLimited>(g.evaluate("t1", listOf(peer), emptyList(), setOf("15551230000")))
        assertEquals(
            SendGuard.Decision.Allow,
            g.evaluate("t2", listOf(peer), emptyList(), setOf("15551230000")),
        )
    }

    @Test
    fun `short codes are refused`() {
        val g = guard()
        listOf("12345", "4567", "123456").forEach { code ->
            val d = assertIs<SendGuard.Decision.Refused>(
                g.evaluate("t1", listOf(code), emptyList(), knownRecipients = setOf(code.filter { it.isDigit() })),
            )
            assertEquals("blocked_recipient", d.code)
        }
    }

    @Test
    fun `us premium rate numbers are refused`() {
        val g = guard()
        assertIs<SendGuard.Decision.Refused>(
            g.evaluate("t1", listOf("+1 900 555 0000"), emptyList(), setOf("19005550000")),
        )
        assertIs<SendGuard.Decision.Refused>(
            g.evaluate("t1", listOf("9005550000"), emptyList(), setOf("9005550000")),
        )
    }

    @Test
    fun `ordinary ten digit numbers are not refused`() {
        val g = guard()
        assertEquals(
            SendGuard.Decision.Allow,
            g.evaluate("t1", listOf("+15551230000"), emptyList(), setOf("15551230000")),
        )
    }

    @Test
    fun `attachment count and size caps are enforced`() {
        val g = guard(SendGuard.Limits(maxAttachments = 2, maxAttachmentBytes = 100))
        assertIs<SendGuard.Decision.Refused>(
            g.evaluate("t1", listOf(peer), listOf(1, 2, 3), setOf("15551230000")),
        )
        val tooBig = assertIs<SendGuard.Decision.Refused>(
            g.evaluate("t1", listOf(peer), listOf(101), setOf("15551230000")),
        )
        assertEquals("attachment_too_large", tooBig.code)
    }

    @Test
    fun `refusals do not consume rate budget`() {
        val g = guard(SendGuard.Limits(perMinute = 1))
        // A blocked recipient is refused before any counter is touched.
        g.evaluate("t1", listOf("12345"), emptyList(), emptySet())
        assertEquals(SendGuard.Counts(0, 0), g.currentCounts("t1"))
    }

    @Test
    fun `sweep clears expired state`() {
        val g = guard()
        g.record("t1")
        g.confirm("t1", peer)
        now += 25 * 60 * 60 * 1000
        g.sweep()
        assertEquals(SendGuard.Counts(0, 0), g.currentCounts("t1"))
        assertIs<SendGuard.Decision.NeedsConfirmation>(
            g.evaluate("t1", listOf(peer), emptyList(), emptySet()),
        )
    }
}
