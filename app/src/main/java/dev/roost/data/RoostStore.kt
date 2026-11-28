package dev.roost.data

import dev.roost.domain.Conversation
import dev.roost.domain.Direction
import dev.roost.domain.Message
import dev.roost.domain.MessageKind
import dev.roost.domain.MessageStatus
import dev.roost.domain.StoredAttachment

/**
 * Persistence boundary.
 *
 * Implemented by Room in production and by an in-memory store in tests. Every
 * method that mutates more than one row is a single transaction in the
 * implementation; callers must not assume ordering across calls.
 */
interface RoostStore {

    // --- conversations -------------------------------------------------------

    fun conversationByKey(participantKey: String): Conversation?

    fun conversationById(id: String): Conversation?

    /**
     * Finds the conversation for a participant set, creating it if absent.
     * Must be atomic: concurrent callers for the same key get the same row.
     */
    fun findOrCreateConversation(
        participantKey: String,
        addresses: List<String>,
        now: Long,
    ): Conversation

    fun updateConversation(conversation: Conversation)

    fun conversations(limit: Int, cursor: String?): List<Conversation>

    // --- messages ------------------------------------------------------------

    /** Allocates the next seq for a conversation and returns it. Atomic. */
    fun nextSeq(conversationId: String): Long

    /**
     * Inserts a message. Returns the existing row when an idempotency key or
     * provider id collides, so callers can safely retry.
     */
    fun insertMessage(message: Message): Message

    fun messageById(id: String): Message?

    fun messageByIdempotencyKey(conversationId: String, key: String): Message?

    fun messageByProviderId(conversationId: String, providerId: String): Message?

    fun updateMessageStatus(
        id: String,
        status: MessageStatus,
        errorCode: String?,
        now: Long,
    ): Message?

    fun messages(
        conversationId: String,
        limit: Int,
        beforeSeq: Long?,
        afterSeq: Long?,
    ): List<Message>

    /**
     * Messages eligible to send now, oldest first. A message is eligible when it
     * is QUEUED and its backoff has elapsed.
     */
    fun pendingOutbound(limit: Int, now: Long = System.currentTimeMillis()): List<Message>

    /** Records a failed attempt: bumps the count and sets the next eligible time. */
    fun recordAttempt(id: String, nextAttemptAt: Long, now: Long): Message?

    // --- attachments ---------------------------------------------------------

    fun insertAttachment(attachment: StoredAttachment)

    fun attachmentsFor(messageId: String): List<StoredAttachment>

    // --- helpers -------------------------------------------------------------

    fun countMessages(conversationId: String): Int

    fun conversationOf(messageId: String): Conversation?
}

/** Convenience for building a new outbound message with sane defaults. */
fun newOutboundMessage(
    id: String,
    conversationId: String,
    seq: Long,
    kind: MessageKind,
    body: String?,
    subject: String?,
    idempotencyKey: String?,
    now: Long,
): Message = Message(
    id = id,
    conversationId = conversationId,
    seq = seq,
    direction = Direction.OUT,
    kind = kind,
    body = body,
    subject = subject,
    status = MessageStatus.QUEUED,
    errorCode = null,
    idempotencyKey = idempotencyKey,
    providerId = null,
    createdAt = now,
    updatedAt = now,
)
