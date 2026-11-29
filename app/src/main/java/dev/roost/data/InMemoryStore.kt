package dev.roost.data

import dev.roost.domain.Conversation
import dev.roost.domain.Direction
import dev.roost.domain.Message
import dev.roost.domain.MessageStatus
import dev.roost.domain.StoredAttachment
import dev.roost.domain.Ulid
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * In-memory implementation of [RoostStore], used by unit tests and by the
 * loopback mode of the app.
 *
 * It mirrors the invariants the SQLite implementation must hold: per-conversation
 * seq allocation is atomic, idempotency keys and provider ids are unique per
 * conversation, and inserting a duplicate returns the existing row.
 */
class InMemoryStore(private val clock: () -> Long = System::currentTimeMillis) : RoostStore {

    private val conversations = ConcurrentHashMap<String, Conversation>()
    private val messages = ConcurrentHashMap<String, Message>()
    private val seqCounters = ConcurrentHashMap<String, AtomicLong>()
    private val attachments = ConcurrentHashMap<String, MutableList<StoredAttachment>>()

    override suspend fun conversationByKey(participantKey: String): Conversation? =
        conversations.values.firstOrNull { it.participantKey == participantKey }

    override suspend fun conversationById(id: String): Conversation? = conversations[id]

    private fun findConversationByKeyLocked(participantKey: String): Conversation? =
        conversations.values.firstOrNull { it.participantKey == participantKey }

    private fun findByIdempotencyKeyLocked(conversationId: String, key: String): Message? =
        messages.values.firstOrNull { it.conversationId == conversationId && it.idempotencyKey == key }

    private fun findByProviderIdLocked(conversationId: String, providerId: String): Message? =
        messages.values.firstOrNull { it.conversationId == conversationId && it.providerId == providerId }

    override suspend fun findOrCreateConversation(
        participantKey: String,
        addresses: List<String>,
        now: Long,
    ): Conversation {
        // Atomic with respect to concurrent callers for the same key.
        synchronized(conversations) {
            findConversationByKeyLocked(participantKey)?.let { return it }
            val id = Ulid.generate(now)
            val created = Conversation(
                id = id,
                participantKey = participantKey,
                addresses = addresses,
                title = null,
                lastSeq = 0,
                lastMessageAt = now,
                unreadCount = 0,
                archived = false,
            )
            conversations[id] = created
            seqCounters[id] = AtomicLong(0)
            return created
        }
    }

    override suspend fun updateConversation(conversation: Conversation) {
        conversations[conversation.id] = conversation
    }

    override suspend fun conversations(limit: Int, cursor: String?): List<Conversation> =
        conversations.values
            .sortedWith(compareByDescending<Conversation> { it.lastMessageAt }.thenByDescending { it.id })
            .let { list -> if (cursor == null) list else list.filter { it.id < cursor } }
            .take(limit)

    override suspend fun knownAddresses(): Set<String> = synchronized(conversations) {
        conversations.values
            .flatMap { it.addresses }
            .map { dev.roost.domain.PhoneNumber.digits(it) }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    override suspend fun nextSeq(conversationId: String): Long =
        seqCounters.getOrPut(conversationId) { AtomicLong(0) }.incrementAndGet()

    override suspend fun insertMessage(message: Message): Message {
        synchronized(messages) {
            // Idempotency: same key in the same conversation returns the original.
            message.idempotencyKey?.let { key ->
                findByIdempotencyKeyLocked(message.conversationId, key)?.let { return it }
            }
            message.providerId?.let { provider ->
                findByProviderIdLocked(message.conversationId, provider)?.let { return it }
            }
            // Allocate seq here, exactly as RoomStore does inside its
            // transaction, so callers cannot supply their own ordering.
            val seq = (messages.values
                .filter { it.conversationId == message.conversationId }
                .maxOfOrNull { it.seq } ?: 0L) + 1
            val stored = message.copy(seq = seq)
            messages[stored.id] = stored
            conversations[stored.conversationId]?.let { conv ->
                conversations[conv.id] = conv.copy(
                    lastSeq = maxOf(conv.lastSeq, seq),
                    lastMessageAt = maxOf(conv.lastMessageAt, stored.createdAt),
                    unreadCount = if (stored.direction == Direction.IN) conv.unreadCount + 1 else conv.unreadCount,
                )
            }
            return stored
        }
    }

    override suspend fun messageById(id: String): Message? = messages[id]

    override suspend fun messageByIdempotencyKey(conversationId: String, key: String): Message? =
        messages.values.firstOrNull { it.conversationId == conversationId && it.idempotencyKey == key }

    override suspend fun messageByProviderId(conversationId: String, providerId: String): Message? =
        messages.values.firstOrNull { it.conversationId == conversationId && it.providerId == providerId }

    override suspend fun updateMessageStatus(
        id: String,
        status: MessageStatus,
        errorCode: String?,
        now: Long,
    ): Message? = synchronized(messages) {
        val current = messages[id] ?: return null
        val next = dev.roost.domain.MessageStateMachine.applyTolerant(current.status, status)
        val updated = current.copy(status = next, errorCode = errorCode, updatedAt = now)
        messages[id] = updated
        updated
    }

    override suspend fun messages(
        conversationId: String,
        limit: Int,
        beforeSeq: Long?,
        afterSeq: Long?,
    ): List<Message> = messages.values
        .filter { it.conversationId == conversationId }
        .filter { beforeSeq == null || it.seq < beforeSeq }
        .filter { afterSeq == null || it.seq > afterSeq }
        .sortedBy { it.seq }
        .take(limit)

    override suspend fun pendingOutbound(limit: Int, now: Long): List<Message> = messages.values
        .filter { it.status == MessageStatus.QUEUED && it.nextAttemptAt <= now }
        .sortedWith(compareBy<Message> { it.createdAt }.thenBy { it.seq })
        .take(limit)

    override suspend fun recordAttempt(id: String, nextAttemptAt: Long, now: Long): Message? =
        synchronized(messages) {
            val current = messages[id] ?: return null
            val updated = current.copy(
                attempts = current.attempts + 1,
                nextAttemptAt = nextAttemptAt,
                updatedAt = now,
            )
            messages[id] = updated
            updated
        }

    override suspend fun insertAttachment(attachment: StoredAttachment) {
        attachments.getOrPut(attachment.messageId) { mutableListOf() }.add(attachment)
    }

    override suspend fun attachmentById(attachmentId: String): StoredAttachment? =
        synchronized(attachments) { attachments.values.flatten().firstOrNull { it.id == attachmentId } }

    override suspend fun attachmentsFor(messageId: String): List<StoredAttachment> =
        attachments[messageId]?.toList() ?: emptyList()

    override suspend fun countMessages(conversationId: String): Int =
        messages.values.count { it.conversationId == conversationId }

    override suspend fun conversationOf(messageId: String): Conversation? =
        messages[messageId]?.let { conversations[it.conversationId] }
}
