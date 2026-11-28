package dev.roost.domain

import dev.roost.data.RoostStore

/**
 * Drains the outbound queue.
 *
 * Deliberately synchronous and single-threaded: the modem is a serial resource,
 * and a second concurrent send cannot help. Callers drive it (a worker in
 * production, directly in tests).
 */
class SendWorker(
    private val store: RoostStore,
    private val telephony: TelephonyGateway,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    data class Report(
        val attempted: Int,
        val sent: Int,
        val failed: Int,
        val skipped: Int,
    )

    fun drain(limit: Int = 20): Report {
        if (!telephony.isDefaultSmsApp()) {
            // Without the role we cannot send. Leave everything queued rather
            // than burning retry budget.
            return Report(0, 0, 0, 0)
        }
        val subscription = telephony.activeSubscription()
            ?: return Report(0, 0, 0, 0)

        val self = subscription.phoneNumber
        val pending = store.pendingOutbound(limit)
        var sent = 0
        var failed = 0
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

            // Claim before touching the radio: a crash mid-send leaves a SENDING
            // row to reconcile rather than a QUEUED row that gets sent twice.
            store.updateMessageStatus(message.id, MessageStatus.SENDING, null, clock())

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
                    store.updateMessageStatus(message.id, MessageStatus.SENT, null, clock())
                    sent++
                }

                is TelephonyResult.Failure -> {
                    val status = if (result.retryable) MessageStatus.QUEUED else MessageStatus.FAILED
                    store.updateMessageStatus(message.id, status, result.code, clock())
                    failed++
                }
            }
        }

        return Report(attempted = pending.size, sent = sent, failed = failed, skipped = skipped)
    }

    /** Everyone in the conversation except us. */
    private fun recipientsOf(conversation: Conversation, self: String?): List<String> {
        if (self == null) return conversation.addresses
        val selfDigits = PhoneNumber.digits(self)
        return conversation.addresses.filter { PhoneNumber.digits(it) != selfDigits }
    }

    /**
     * Only attachments with bytes on disk can be sent. Parts that were omitted
     * at receive time were never downloaded, so they cannot be forwarded.
     */
    private fun StoredAttachment.toSendAttachment(): Attachment? {
        val path = localPath ?: return null
        return Attachment(contentType = contentType, name = name, path = path)
    }
}
