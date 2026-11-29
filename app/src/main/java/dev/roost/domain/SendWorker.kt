package dev.roost.domain

import dev.roost.data.RoostStore

/**
 * Drains the outbound queue.
 *
 * Deliberately synchronous and single-threaded: the modem is a serial resource,
 * and a second concurrent send cannot help. Callers drive it (a worker in
 * production, directly in tests).
 *
 * Retry policy: a retryable failure re-queues the message with exponential
 * backoff, up to [maxAttempts]. Beyond that the message becomes EXPIRED — it is
 * never left looping, and it is never silently dropped.
 */
class SendWorker(
    private val store: RoostStore,
    private val telephony: TelephonyGateway,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxAttempts: Int = 5,
    private val baseBackoffMs: Long = 30_000L,
    private val maxBackoffMs: Long = 60 * 60 * 1000L,
) {

    data class Report(
        val attempted: Int,
        val sent: Int,
        val failed: Int,
        val retrying: Int,
        val expired: Int,
        val skipped: Int,
    )

    suspend fun drain(limit: Int = 20): Report {
        if (!telephony.isDefaultSmsApp()) {
            // Without the role we cannot send. Leave everything queued rather
            // than burning retry budget.
            return Report(0, 0, 0, 0, 0, 0)
        }
        val subscription = telephony.activeSubscription()
            ?: return Report(0, 0, 0, 0, 0, 0)

        val now = clock()
        val self = subscription.phoneNumber
        val pending = store.pendingOutbound(limit, now)
        var sent = 0
        var failed = 0
        var retrying = 0
        var expired = 0
        var skipped = 0

        for (message in pending) {
            val conversation = store.conversationById(message.conversationId)
            if (conversation == null) {
                skipped++
                continue
            }
            val recipients = recipientsOf(conversation, self)
            if (recipients.isEmpty()) {
                skipped++
                continue
            }

            // Refuse an oversized MMS locally, before claiming the message.
            // The carrier's rejection surfaces as a generic MMS error, so
            // catching it here is what makes the failure explainable.
            if (message.kind == MessageKind.MMS) {
                val limits = telephony.carrierLimits(subscription.subscriptionId)
                val parts = store.attachmentsFor(message.id)
                    .filterNot { it.omitted }
                    .map { MmsSizer.Part(it.contentType, it.size) }
                val verdict = MmsSizer.check(limits, parts, message.body?.length ?: 0)
                if (verdict is MmsSizer.Verdict.TooLarge) {
                    // Permanent: retrying the same bytes cannot succeed.
                    store.updateMessageStatus(
                        message.id,
                        MessageStatus.FAILED,
                        "MMS_TOO_LARGE",
                        now,
                    )
                    failed++
                    continue
                }
                if (verdict is MmsSizer.Verdict.MmsDisabled) {
                    store.updateMessageStatus(message.id, MessageStatus.FAILED, "MMS_DISABLED", now)
                    failed++
                    continue
                }
            }

            // Claim before touching the radio: a crash mid-send leaves a SENDING
            // row to reconcile rather than a QUEUED row that gets sent twice.
            store.updateMessageStatus(message.id, MessageStatus.SENDING, null, now)

            val result = when (message.kind) {
                MessageKind.SMS -> telephony.sendSms(
                    SmsRequest(
                        messageId = message.id,
                        recipients = recipients,
                        body = message.body.orEmpty(),
                        subscriptionId = subscription.subscriptionId,
                    ),
                )

                MessageKind.MMS -> telephony.sendMms(
                    MmsRequest(
                        messageId = message.id,
                        recipients = recipients,
                        subject = message.subject,
                        body = message.body,
                        attachments = store.attachmentsFor(message.id).mapNotNull { it.toSendAttachment() },
                        subscriptionId = subscription.subscriptionId,
                    ),
                )
            }

            when (result) {
                is TelephonyResult.Success -> {
                    store.updateMessageStatus(message.id, MessageStatus.SENT, null, now)
                    sent++
                }

                is TelephonyResult.Failure -> {
                    val attemptsAfter = message.attempts + 1
                    when {
                        !result.retryable -> {
                            store.updateMessageStatus(message.id, MessageStatus.FAILED, result.code, now)
                            failed++
                        }

                        attemptsAfter >= maxAttempts -> {
                            // Out of budget: stop, but record why so the UI can
                            // offer an explicit retry.
                            store.updateMessageStatus(message.id, MessageStatus.EXPIRED, result.code, now)
                            expired++
                        }

                        else -> {
                            store.recordAttempt(
                                id = message.id,
                                nextAttemptAt = now + backoffFor(attemptsAfter),
                                now = now,
                            )
                            store.updateMessageStatus(message.id, MessageStatus.QUEUED, result.code, now)
                            retrying++
                        }
                    }
                }
            }
        }

        return Report(
            attempted = pending.size,
            sent = sent,
            failed = failed,
            retrying = retrying,
            expired = expired,
            skipped = skipped,
        )
    }

    /** Exponential backoff, capped. attempts is 1-based. */
    internal fun backoffFor(attempts: Int): Long {
        val shift = (attempts - 1).coerceIn(0, 20)
        val raw = baseBackoffMs shl shift
        return if (raw <= 0 || raw > maxBackoffMs) maxBackoffMs else raw
    }

    /** Everyone in the conversation except us. */
    private fun recipientsOf(conversation: Conversation, self: String?): List<String> {
        if (self == null) return conversation.addresses
        val selfDigits = PhoneNumber.digits(self)
        return conversation.addresses.filter { PhoneNumber.digits(it) != selfDigits }
    }

    /**
     * Only attachments with bytes on disk can be sent. Parts omitted at receive
     * time were never downloaded, so they cannot be forwarded.
     */
    private fun StoredAttachment.toSendAttachment(): Attachment? {
        val path = localPath ?: return null
        return Attachment(contentType = contentType, name = name, path = path)
    }
}
