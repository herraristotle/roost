package dev.roost.domain

/**
 * Decides what to do with an outgoing MMS given the carrier's size limit.
 *
 * The arithmetic that matters: an MMS attachment is base64-encoded inside the
 * PDU, so its on-the-wire size is roughly `bytes * 4/3`, plus headers and the
 * SMIL part. Comparing the raw file size against the carrier's
 * `maxMessageSize` would let a message through that the MMSC then rejects —
 * and MMS rejection surfaces as a generic failure, which is a miserable
 * debugging experience.
 *
 * [base64Overhead] is therefore applied before comparing, and [headroomBytes]
 * covers headers/SMIL. The estimate is deliberately conservative: rejecting a
 * borderline message locally with a clear error beats a carrier rejection.
 */
object MmsSizer {

    /** Base64 expands by 4/3. */
    private const val BASE64_NUMERATOR = 4L
    private const val BASE64_DENOMINATOR = 3L

    /** Rough allowance for PDU headers, SMIL and part headers. */
    const val DEFAULT_HEADROOM_BYTES = 8 * 1024L

    data class Part(val contentType: String, val sizeBytes: Long)

    sealed interface Verdict {
        /** Everything fits. */
        data class Fits(val estimatedBytes: Long, val limitBytes: Int) : Verdict

        /**
         * Too large even after compression would be applied. [excessBytes] is how
         * much must be removed.
         */
        data class TooLarge(
            val estimatedBytes: Long,
            val limitBytes: Int,
            val excessBytes: Long,
        ) : Verdict

        /** The carrier says MMS is disabled; sending will fail at the radio. */
        data object MmsDisabled : Verdict
    }

    /**
     * Estimates the encoded size of a message.
     *
     * @param parts attachments, with their *decoded* byte sizes.
     * @param textBodyLength length of the text part in characters.
     */
    fun estimate(parts: List<Part>, textBodyLength: Int = 0): Long {
        val attachmentBytes = parts.sumOf { encodedSize(it.sizeBytes) }
        // Text is also encoded, but its length is small relative to attachments.
        val textBytes = encodedSize(textBodyLength.toLong())
        return attachmentBytes + textBytes + DEFAULT_HEADROOM_BYTES
    }

    /** Size of [rawBytes] after base64 encoding. */
    fun encodedSize(rawBytes: Long): Long {
        if (rawBytes <= 0) return 0
        // Ceiling division: partial final group still emits a full quartet.
        return ((rawBytes + 2) / 3) * BASE64_NUMERATOR
    }

    fun check(limits: CarrierLimits, parts: List<Part>, textBodyLength: Int = 0): Verdict {
        if (!limits.mmsEnabled) return Verdict.MmsDisabled

        val estimated = estimate(parts, textBodyLength)
        val limit = limits.maxMessageSizeBytes
        return if (estimated <= limit) {
            Verdict.Fits(estimated, limit)
        } else {
            Verdict.TooLarge(estimated, limit, estimated - limit)
        }
    }

    /**
     * The largest raw attachment size that will fit, given the other parts.
     * Used to drive image re-compression: compress until the result is at or
     * below this.
     */
    fun maxRawAttachmentBytes(limits: CarrierLimits, otherParts: List<Part> = emptyList()): Long {
        val limit = limits.maxMessageSizeBytes.toLong()
        val fixed = otherParts.sumOf { encodedSize(it.sizeBytes) } + DEFAULT_HEADROOM_BYTES
        val available = limit - fixed
        if (available <= 0) return 0
        // Invert the base64 expansion: raw = encoded * 3/4, floor to be safe.
        return (available * BASE64_DENOMINATOR) / BASE64_NUMERATOR
    }
}
