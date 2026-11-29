package dev.roost.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class MmsSizerTest {

    private fun limits(bytes: Int, mms: Boolean = true) = CarrierLimits(
        maxMessageSizeBytes = bytes,
        groupMmsEnabled = true,
        mmsEnabled = mms,
        source = CarrierLimits.Source.CARRIER,
    )

    @Test
    fun `base64 expansion is 4 thirds, rounded up`() {
        assertEquals(0, MmsSizer.encodedSize(0))
        assertEquals(4, MmsSizer.encodedSize(1))
        assertEquals(4, MmsSizer.encodedSize(3))
        assertEquals(8, MmsSizer.encodedSize(4))
        assertEquals(8, MmsSizer.encodedSize(6))
    }

    @Test
    fun `a 1 MiB limit does not admit a 1 MiB image`() {
        // This is the bug the estimate exists to prevent: the raw file fits, the
        // encoded message does not.
        val oneMiB = 1024L * 1024L
        val verdict = MmsSizer.check(limits(1024 * 1024), listOf(MmsSizer.Part("image/jpeg", oneMiB)))
        assertIs<MmsSizer.Verdict.TooLarge>(verdict)
        assertTrue(verdict.estimatedBytes > verdict.limitBytes)
    }

    @Test
    fun `a comfortably small image fits`() {
        val verdict = MmsSizer.check(limits(1024 * 1024), listOf(MmsSizer.Part("image/jpeg", 400_000)))
        assertIs<MmsSizer.Verdict.Fits>(verdict)
    }

    @Test
    fun `mms disabled is reported before any size arithmetic`() {
        val verdict = MmsSizer.check(limits(1024 * 1024, mms = false), listOf(MmsSizer.Part("image/jpeg", 1)))
        assertEquals(MmsSizer.Verdict.MmsDisabled, verdict)
    }

    @Test
    fun `multiple attachments are summed`() {
        val parts = listOf(
            MmsSizer.Part("image/jpeg", 300_000),
            MmsSizer.Part("image/png", 300_000),
            MmsSizer.Part("audio/mp4", 300_000),
        )
        val verdict = MmsSizer.check(limits(300 * 1024), parts)
        assertIs<MmsSizer.Verdict.TooLarge>(verdict)
    }

    @Test
    fun `max raw attachment size inverts the expansion`() {
        val limits = limits(1024 * 1024)
        val maxRaw = MmsSizer.maxRawAttachmentBytes(limits)
        // An attachment exactly at the limit must fit...
        val atLimit = MmsSizer.check(limits, listOf(MmsSizer.Part("image/jpeg", maxRaw)))
        assertIs<MmsSizer.Verdict.Fits>(atLimit)
        // ...and one byte more must not.
        val over = MmsSizer.check(limits, listOf(MmsSizer.Part("image/jpeg", maxRaw + 1)))
        assertIs<MmsSizer.Verdict.TooLarge>(over)
    }

    @Test
    fun `other parts reduce the budget for the main attachment`() {
        val limits = limits(1024 * 1024)
        val alone = MmsSizer.maxRawAttachmentBytes(limits)
        val withText = MmsSizer.maxRawAttachmentBytes(
            limits,
            otherParts = listOf(MmsSizer.Part("text/plain", 2_000)),
        )
        assertTrue(withText < alone, "a second part must reduce the available budget")
    }

    @Test
    fun `text alone fits a normal limit`() {
        val verdict = MmsSizer.check(limits(300 * 1024), emptyList(), textBodyLength = 1_000)
        assertIs<MmsSizer.Verdict.Fits>(verdict)
    }

    @Test
    fun `aosp fallback is flagged, not presented as carrier truth`() {
        assertTrue(!CarrierLimits.AOSP_DEFAULTS.isFromCarrier)
        assertEquals(300 * 1024, CarrierLimits.AOSP_DEFAULTS.maxMessageSizeBytes)
        assertTrue(CarrierLimits.AT_AND_TMOBILE_US_OBSERVED.isFromCarrier)
    }

    @Test
    fun `fits is inclusive at the boundary`() {
        val l = limits(1000)
        assertTrue(l.fits(1000))
        assertTrue(!l.fits(1001))
    }
}
