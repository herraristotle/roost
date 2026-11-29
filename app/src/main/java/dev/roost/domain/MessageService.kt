package dev.roost.domain

import dev.roost.data.RoostStore
import dev.roost.data.newOutboundMessage

/** Outcome of a send request. */
sealed interface SendResult {
    /** Newly created and queued. */
    data class Created(val message: Message) : SendResult

    /** An earlier request with the same idempotency key; no second SMS is sent. */
    data class Existing(val message: Message) : SendResult

    /** Rejected before touching the queue. */
    data class Rejected(val code: String, val detail: String) : SendResult
}

/**
 * Message creation. Deliberately does not send anything: it validates, resolves
 * the conversation, allocates an order, and queues. [SendWorker] drains the queue.
 *
 * This separation is what makes idempotency and ordering testable without a radio.
 */
class MessageService(
    private val store: RoostStore,
    private val attachmentStorage: AttachmentStorage,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    suspend fun send(
        recipients: List<String>,
        body: String?,
        subject: String? = null,
        attachments: List<Attachment> = emptyList(),
        idempotencyKey: String? = null,
        selfAddress: String? = null,
    ): SendResult {
        val addresses = recipients.map { it.trim() }.filter { it.isNotEmpty() }
        if (addresses.isEmpty()) {
            return SendResult.Rejected("invalid_recipients", "at least one recipient is required")
        }
        if (body.isNullOrBlank() && attachments.isEmpty()) {
            return SendResult.Rejected("empty_message", "a message needs text or an attachment")
        }
        val kind = if (attachments.isEmpty()) MessageKind.SMS else MessageKind.MMS

        // A direct conversation key includes our own address so that "me" is part
        // of the participant set; without it, two threads with different peers
        // that share a group member would collide.
        val key = PhoneNumber.participantKey(addresses + listOfNotNull(selfAddress))
        val now = clock()

        val conversation = store.findOrCreateConversation(
            participantKey = key,
            addresses = (addresses + listOfNotNull(selfAddress)).distinct(),
            now = now,
        )

        if (idempotencyKey != null) {
            store.messageByIdempotencyKey(conversation.id, idempotencyKey)?.let {
                return SendResult.Existing(it)
            }
        }

        val seq = store.nextSeq(conversation.id)
        val message = newOutboundMessage(
            id = Ulid.generate(now),
            conversationId = conversation.id,
            seq = seq,
            kind = kind,
            body = body,
            subject = subject,
            idempotencyKey = idempotencyKey,
            now = now,
        )
        // Parts are written to disk before the message row, so a message is
        // never queued with attachments still missing. A failure here throws and
        // nothing is queued, which is the correct outcome.
        val stored = attachments.map { part -> attachmentStorage.store(message.id, part) }

        val inserted = store.insertMessage(message)
        if (inserted.id != message.id) {
            // A concurrent request with the same idempotency key won the insert.
            // The parts written above belong to a message that will never send;
            // leaving them would leak storage on every replayed request.
            stored.forEach { orphan -> runCatching { attachmentStorage.delete(orphan) } }
            return SendResult.Existing(inserted)
        }
        stored.forEach { store.insertAttachment(it) }
        return SendResult.Created(inserted)
    }

    /**
     * Records an inbound message. Identity is the provider id, so a re-delivered
     * broadcast or a repeated content-observer sweep cannot duplicate a message.
     */
    suspend fun receive(
        sender: String,
        body: String?,
        subject: String? = null,
        providerId: String,
        selfAddress: String? = null,
        receivedAt: Long = clock(),
    ): ReceiveOutcome {
        val key = PhoneNumber.participantKey(listOf(sender) + listOfNotNull(selfAddress))
        val conversation = store.findOrCreateConversation(
            participantKey = key,
            addresses = listOf(sender) + listOfNotNull(selfAddress),
            now = receivedAt,
        )
        store.messageByProviderId(conversation.id, providerId)?.let {
            // A re-delivered broadcast: report it as a duplicate rather than
            // letting the caller guess from timestamps.
            return ReceiveOutcome(it, isNew = false)
        }

        val seq = store.nextSeq(conversation.id)
        val message = Message(
            id = Ulid.generate(receivedAt),
            conversationId = conversation.id,
            seq = seq,
            direction = Direction.IN,
            kind = if (subject != null) MessageKind.MMS else MessageKind.SMS,
            body = body,
            subject = subject,
            status = MessageStatus.RECEIVED,
            errorCode = null,
            idempotencyKey = null,
            providerId = providerId,
            createdAt = receivedAt,
            updatedAt = receivedAt,
        )
        return ReceiveOutcome(store.insertMessage(message), isNew = true)
    }

    /** Result of recording an inbound message. */
    data class ReceiveOutcome(val message: Message, val isNew: Boolean)

    suspend fun conversationMessages(
        conversationId: String,
        limit: Int = 50,
        beforeSeq: Long? = null,
        afterSeq: Long? = null,
    ): List<Message> = store.messages(conversationId, limit, beforeSeq, afterSeq)
}
