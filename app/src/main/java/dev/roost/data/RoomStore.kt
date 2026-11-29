package dev.roost.data

import dev.roost.data.db.StoreTx
import androidx.room.withTransaction
import dev.roost.data.db.AttachmentDao
import dev.roost.data.db.AttachmentEntity
import dev.roost.data.db.ConversationDao
import dev.roost.data.db.ConversationEntity
import dev.roost.data.db.MessageDao
import dev.roost.data.db.MessageEntity
import dev.roost.data.db.RoostDatabase
import dev.roost.domain.Conversation
import dev.roost.domain.Direction
import dev.roost.domain.Message
import dev.roost.domain.MessageKind
import dev.roost.domain.MessageStatus
import dev.roost.domain.StoredAttachment

/**
 * Room-backed implementation of [RoostStore].
 *
 * Behaviour must match [InMemoryStore]; the shared contract tests run against
 * both so the two cannot drift.
 */
class RoomStore(database: RoostDatabase) : RoostStore {

    private val conversations: ConversationDao = database.conversationDao()
    private val messages: MessageDao = database.messageDao()
    private val attachments: AttachmentDao = database.attachmentDao()
    private val db: RoostDatabase = database

    override suspend fun conversationByKey(participantKey: String): Conversation? =
        conversations.byParticipantKey(participantKey)?.toDomain()

    override suspend fun conversationById(id: String): Conversation? =
        conversations.byId(id)?.toDomain()

    override suspend fun findOrCreateConversation(
        participantKey: String,
        addresses: List<String>,
        now: Long,
    ): Conversation {
        val candidate = ConversationEntity(
            id = dev.roost.domain.Ulid.generate(now),
            participantKey = participantKey,
            addresses = addresses.joinToString("\u001F"),
            title = null,
            lastSeq = 0,
            lastMessageAt = now,
            unreadCount = 0,
            archived = false,
        )
        return db.withTransaction {
            StoreTx.findOrCreateConversation(conversations, candidate)
        }.toDomain()
    }

    override suspend fun updateConversation(conversation: Conversation) {
        conversations.update(
            id = conversation.id,
            title = conversation.title,
            lastSeq = conversation.lastSeq,
            lastMessageAt = conversation.lastMessageAt,
            unreadCount = conversation.unreadCount,
            archived = conversation.archived,
        )
    }

    override suspend fun conversations(limit: Int, cursor: String?): List<Conversation> {
        val cursorAt = cursor?.let { conversations.byId(it)?.lastMessageAt } ?: Long.MAX_VALUE
        return conversations.page(limit, cursor, cursorAt).map { it.toDomain() }
    }

    override suspend fun knownAddresses(): Set<String> =
        conversations.page(limit = 5_000, cursor = null, cursorAt = Long.MAX_VALUE)
            .flatMap { it.toDomain().addresses }
            .map { dev.roost.domain.PhoneNumber.digits(it) }
            .filter { it.isNotEmpty() }
            .toSet()

    override suspend fun nextSeq(conversationId: String): Long =
        (messages.maxSeq(conversationId) ?: 0L) + 1

    override suspend fun insertMessage(message: Message): Message {
        // Idempotency: a replayed request returns the original row rather than
        // throwing on the unique index.
        message.idempotencyKey?.let { key ->
            messages.byIdempotencyKey(message.conversationId, key)?.let { return it.toDomain() }
        }
        message.providerId?.let { provider ->
            messages.byProviderId(message.conversationId, provider)?.let { return it.toDomain() }
        }
        // seq is allocated inside the transaction so concurrent inserts cannot
        // collide on (conversation_id, seq).
        val inserted = db.withTransaction {
            StoreTx.allocateSeqAndInsert(
                conversationDao = conversations,
                messageDao = messages,
                entity = message.toEntity(seq = 0),
                unreadDelta = if (message.direction == Direction.IN) 1 else 0,
            )
        }
        return inserted.toDomain()
    }

    override suspend fun messageById(id: String): Message? = messages.byId(id)?.toDomain()

    override suspend fun messageByIdempotencyKey(conversationId: String, key: String): Message? =
        messages.byIdempotencyKey(conversationId, key)?.toDomain()

    override suspend fun messageByProviderId(conversationId: String, providerId: String): Message? =
        messages.byProviderId(conversationId, providerId)?.toDomain()

    override suspend fun updateMessageStatus(
        id: String,
        status: MessageStatus,
        errorCode: String?,
        now: Long,
    ): Message? {
        val current = messages.byId(id) ?: return null
        // Enforce the same state machine the in-memory store does.
        val next = dev.roost.domain.MessageStateMachine.applyTolerant(
            MessageStatus.valueOf(current.status),
            status,
        )
        messages.setStatus(id, next.name, errorCode, now)
        return messages.byId(id)?.toDomain()
    }

    override suspend fun messages(
        conversationId: String,
        limit: Int,
        beforeSeq: Long?,
        afterSeq: Long?,
    ): List<Message> = messages.page(conversationId, limit, beforeSeq, afterSeq).map { it.toDomain() }

    override suspend fun pendingOutbound(limit: Int, now: Long): List<Message> =
        messages.pendingOutbound(limit, now).map { it.toDomain() }

    override suspend fun recordAttempt(id: String, nextAttemptAt: Long, now: Long): Message? {
        messages.bumpAttempt(id, nextAttemptAt, now)
        return messages.byId(id)?.toDomain()
    }

    override suspend fun insertAttachment(attachment: StoredAttachment) {
        attachments.insert(attachment.toEntity())
    }

    override suspend fun attachmentById(attachmentId: String): StoredAttachment? =
        attachments.byId(attachmentId)?.toDomain()

    override suspend fun attachmentsFor(messageId: String): List<StoredAttachment> =
        attachments.forMessage(messageId).map { it.toDomain() }

    override suspend fun countMessages(conversationId: String): Int = messages.count(conversationId)

    override suspend fun conversationOf(messageId: String): Conversation? =
        messages.byId(messageId)?.let { conversations.byId(it.conversationId)?.toDomain() }
}

// --- mapping ----------------------------------------------------------------

private const val ADDRESS_SEPARATOR = "\u001F"

private fun ConversationEntity.toDomain() = Conversation(
    id = id,
    participantKey = participantKey,
    addresses = if (addresses.isEmpty()) emptyList() else addresses.split(ADDRESS_SEPARATOR),
    title = title,
    lastSeq = lastSeq,
    lastMessageAt = lastMessageAt,
    unreadCount = unreadCount,
    archived = archived,
)

private fun MessageEntity.toDomain() = Message(
    id = id,
    conversationId = conversationId,
    seq = seq,
    direction = Direction.valueOf(direction),
    kind = MessageKind.valueOf(kind),
    body = body,
    subject = subject,
    status = MessageStatus.valueOf(status),
    errorCode = errorCode,
    idempotencyKey = idempotencyKey,
    providerId = providerId,
    createdAt = createdAt,
    updatedAt = updatedAt,
    attempts = attempts,
    nextAttemptAt = nextAttemptAt,
)

private fun Message.toEntity(seq: Long) = MessageEntity(
    id = id,
    conversationId = conversationId,
    seq = seq,
    direction = direction.name,
    kind = kind.name,
    body = body,
    subject = subject,
    status = status.name,
    errorCode = errorCode,
    idempotencyKey = idempotencyKey,
    providerId = providerId,
    createdAt = createdAt,
    updatedAt = updatedAt,
    attempts = attempts,
    nextAttemptAt = nextAttemptAt,
)

private fun StoredAttachment.toEntity() = AttachmentEntity(
    id = id,
    messageId = messageId,
    contentType = contentType,
    name = name,
    size = size,
    sha256 = sha256,
    localPath = localPath,
    omitted = omitted,
)

private fun AttachmentEntity.toDomain() = StoredAttachment(
    id = id,
    messageId = messageId,
    contentType = contentType,
    name = name,
    size = size,
    sha256 = sha256,
    localPath = localPath,
    omitted = omitted,
)
