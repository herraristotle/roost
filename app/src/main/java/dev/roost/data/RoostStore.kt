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

    suspend fun conversationByKey(participantKey: String): Conversation?

    suspend fun conversationById(id: String): Conversation?

    /**
     * Finds the conversation for a participant set, creating it if absent.
     * Must be atomic: concurrent callers for the same key get the same row.
     */
    suspend fun findOrCreateConversation(
        participantKey: String,
        addresses: List<String>,
        now: Long,
    ): Conversation

    suspend fun updateConversation(conversation: Conversation)

    suspend fun conversations(limit: Int, cursor: String?): List<Conversation>

    /**
     * Every address that has ever appeared in a conversation with us, digits
     * only. This is the send guard's Tier 0 set: a recipient we have exchanged
     * messages with is "known", so messaging them again needs no confirmation.
     */
    suspend fun knownAddresses(): Set<String>

    // --- messages ------------------------------------------------------------

    /** Allocates the next seq for a conversation and returns it. Atomic. */
    suspend fun nextSeq(conversationId: String): Long

    /**
     * Inserts a message. Returns the existing row when an idempotency key or
     * provider id collides, so callers can safely retry.
     */
    suspend fun insertMessage(message: Message): Message

    suspend fun messageById(id: String): Message?

    suspend fun messageByIdempotencyKey(conversationId: String, key: String): Message?

    suspend fun messageByProviderId(conversationId: String, providerId: String): Message?

    suspend fun updateMessageStatus(
        id: String,
        status: MessageStatus,
        errorCode: String?,
        now: Long,
    ): Message?

    suspend fun messages(
        conversationId: String,
        limit: Int,
        beforeSeq: Long?,
        afterSeq: Long?,
    ): List<Message>

    /**
     * Messages eligible to send now, oldest first. A message is eligible when it
     * is QUEUED and its backoff has elapsed.
     */
    suspend fun pendingOutbound(limit: Int, now: Long = System.currentTimeMillis()): List<Message>

    /** Records a failed attempt: bumps the count and sets the next eligible time. */
    suspend fun recordAttempt(id: String, nextAttemptAt: Long, now: Long): Message?

    // --- attachments ---------------------------------------------------------

    suspend fun insertAttachment(attachment: StoredAttachment)

    suspend fun attachmentsFor(messageId: String): List<StoredAttachment>

    /** A single attachment by id, or null. Used by the download endpoint. */
    suspend fun attachmentById(attachmentId: String): StoredAttachment?

    // --- helpers -------------------------------------------------------------

    suspend fun countMessages(conversationId: String): Int

    suspend fun conversationOf(messageId: String): Conversation?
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
