package dev.roost.server

/**
 * Rate limits and the send guard.
 *
 * The threat this addresses (docs/02-design.md T3/T12): a stolen token should not
 * turn the owner's phone into an SMS pump. Two independent controls:
 *
 * 1. **Rate limits** — cheap, always on, protect the carrier bill and the radio.
 * 2. **New-recipient confirmation** — a token alone cannot message a number that
 *    has never been in the conversation history. The phone must post a
 *    notification the user taps. This is what makes a stolen token
 *    inconvenient rather than expensive.
 *
 * Deliberately a pure class with an injected clock: the whole policy is testable
 * without waiting, and there is no hidden global state between tests.
 */
class SendGuard(
    private val clock: () -> Long = System::currentTimeMillis,
    private val limits: Limits = Limits(),
) {

    data class Limits(
        val perMinute: Int = 30,
        val perDay: Int = 500,
        val maxAttachmentBytes: Long = 5L * 1024 * 1024,
        val maxAttachments: Int = 10,
        /** How long a new-recipient confirmation stays valid. */
        val confirmationTtlMs: Long = 2 * 60 * 1000,
    )

    sealed interface Decision {
        data object Allow : Decision

        /** Rate limited; [retryAfterSeconds] is a minimum, not a promise. */
        data class RateLimited(val retryAfterSeconds: Long, val window: Window) : Decision

        /** A recipient never seen before; the caller must obtain confirmation. */
        data class NeedsConfirmation(val recipient: String) : Decision

        /** Refused outright: premium rate, blocked, or over the size caps. */
        data class Refused(val code: String, val detail: String) : Decision
    }

    enum class Window { MINUTE, DAY }

    /** Sliding-window counters, keyed by token id so one device cannot starve another. */
    private val sendsByToken = mutableMapOf<String, MutableList<Long>>()

    /** Pending confirmations: token+recipient → expiry. */
    private val confirmations = mutableMapOf<String, Long>()

    /**
     * Evaluates a send request. Pure with respect to the clock; mutates counters
     * only on [Decision.Allow] via [record].
     */
    fun evaluate(
        tokenId: String,
        recipients: List<String>,
        attachmentSizes: List<Long>,
        knownRecipients: Set<String>,
    ): Decision {
        if (recipients.isEmpty()) {
            return Decision.Refused("invalid_recipients", "at least one recipient is required")
        }
        if (attachmentSizes.size > limits.maxAttachments) {
            return Decision.Refused(
                "too_many_attachments",
                "at most ${limits.maxAttachments} attachments are allowed",
            )
        }
        val oversized = attachmentSizes.firstOrNull { it > limits.maxAttachmentBytes }
        if (oversized != null) {
            return Decision.Refused(
                "attachment_too_large",
                "attachments must be at most ${limits.maxAttachmentBytes} bytes",
            )
        }
        val blocked = recipients.firstOrNull { isBlockedNumber(it) }
        if (blocked != null) {
            // Premium-rate and short codes are refused: they are the expensive
            // and abusable destinations, and a personal messaging app has no
            // legitimate need for them.
            return Decision.Refused("blocked_recipient", "recipient is not permitted: $blocked")
        }

        rateLimit(tokenId)?.let { return it }

        // Only after the cheap checks: a confirmation prompt for a request that
        // would be refused anyway is user-hostile.
        val unknown = recipients.firstOrNull { normalise(it) !in knownRecipients }
        if (unknown != null && !hasValidConfirmation(tokenId, unknown)) {
            return Decision.NeedsConfirmation(unknown)
        }

        return Decision.Allow
    }

    /** Records an allowed send against the token's counters. */
    fun record(tokenId: String, now: Long = clock()) {
        val list = sendsByToken.getOrPut(tokenId) { mutableListOf() }
        list += now
        prune(list, now)
    }

    /** Marks a new recipient as confirmed for this token, for the TTL. */
    fun confirm(tokenId: String, recipient: String, now: Long = clock()) {
        confirmations[key(tokenId, recipient)] = now + limits.confirmationTtlMs
    }

    /** Drops expired confirmations and stale counters. Called opportunistically. */
    fun sweep(now: Long = clock()) {
        confirmations.entries.removeAll { it.value <= now }
        sendsByToken.values.forEach { prune(it, now) }
        sendsByToken.entries.removeAll { it.value.isEmpty() }
    }

    fun currentCounts(tokenId: String, now: Long = clock()): Counts {
        val list = sendsByToken[tokenId] ?: return Counts(0, 0)
        prune(list, now)
        return Counts(
            lastMinute = list.count { it > now - MINUTE_MS },
            lastDay = list.count { it > now - DAY_MS },
        )
    }

    data class Counts(val lastMinute: Int, val lastDay: Int)

    // --- internals -----------------------------------------------------------

    private fun rateLimit(tokenId: String): Decision? {
        val now = clock()
        val list = sendsByToken[tokenId] ?: return null
        prune(list, now)
        val minute = list.count { it > now - MINUTE_MS }
        if (minute >= limits.perMinute) {
            val oldestInWindow = list.filter { it > now - MINUTE_MS }.minOrNull() ?: now
            val retry = ((oldestInWindow + MINUTE_MS - now) / 1000).coerceAtLeast(1)
            return Decision.RateLimited(retry, Window.MINUTE)
        }
        val day = list.count { it > now - DAY_MS }
        if (day >= limits.perDay) {
            val oldestInWindow = list.filter { it > now - DAY_MS }.minOrNull() ?: now
            val retry = ((oldestInWindow + DAY_MS - now) / 1000).coerceAtLeast(1)
            return Decision.RateLimited(retry, Window.DAY)
        }
        return null
    }

    private fun hasValidConfirmation(tokenId: String, recipient: String): Boolean {
        val expiry = confirmations[key(tokenId, recipient)] ?: return false
        return expiry > clock()
    }

    private fun prune(list: MutableList<Long>, now: Long) {
        list.removeAll { it <= now - DAY_MS }
    }

    private fun key(tokenId: String, recipient: String) = "$tokenId|${normalise(recipient)}"

    companion object {
        private const val MINUTE_MS = 60_000L
        private const val DAY_MS = 24 * 60 * 60 * 1000L

        /** Digits only, so +1 (555) 010-0000 and 15550100000 are one number. */
        fun normalise(number: String): String = number.filter { it.isDigit() }

        /**
         * Short codes (5-6 digits) and premium-rate prefixes.
         *
         * This is a coarse filter, not a carrier-grade blocklist: it catches the
         * obvious expensive destinations. A user-managed block list covers the
         * rest.
         */
        fun isBlockedNumber(number: String): Boolean {
            val digits = normalise(number)
            if (digits.isEmpty()) return true
            // Short codes: no country has legitimate 3-6 digit personal numbers.
            if (digits.length in 3..6) return true
            // US premium-rate prefix (900).
            if (digits.length == 11 && digits.startsWith("1") && digits.startsWith("1900")) return true
            if (digits.length == 10 && digits.startsWith("900")) return true
            return false
        }
    }
}
