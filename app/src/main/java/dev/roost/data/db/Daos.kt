package dev.roost.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

@Dao
interface ConversationDao {

    @Query("SELECT * FROM conversation WHERE participant_key = :key LIMIT 1")
    fun byParticipantKey(key: String): ConversationEntity?

    @Query("SELECT * FROM conversation WHERE id = :id")
    fun byId(id: String): ConversationEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insert(entity: ConversationEntity)

    @Query(
        """
        UPDATE conversation
        SET title = :title,
            last_seq = :lastSeq,
            last_message_at = :lastMessageAt,
            unread_count = :unreadCount,
            archived = :archived
        WHERE id = :id
        """,
    )
    fun update(
        id: String,
        title: String?,
        lastSeq: Long,
        lastMessageAt: Long,
        unreadCount: Int,
        archived: Boolean,
    )

    /**
     * Bumps the conversation's ordering fields only when the new message is
     * actually newer, so out-of-order inserts cannot move a thread backwards.
     */
    @Query(
        """
        UPDATE conversation
        SET last_seq = MAX(last_seq, :seq),
            last_message_at = MAX(last_message_at, :at),
            unread_count = unread_count + :unreadDelta
        WHERE id = :id
        """,
    )
    fun bump(id: String, seq: Long, at: Long, unreadDelta: Int)

    @Query(
        """
        SELECT * FROM conversation
        WHERE (:cursor IS NULL OR last_message_at < :cursorAt
               OR (last_message_at = :cursorAt AND id < :cursor))
        ORDER BY last_message_at DESC, id DESC
        LIMIT :limit
        """,
    )
    fun page(limit: Int, cursor: String?, cursorAt: Long): List<ConversationEntity>

    @Query("SELECT COUNT(*) FROM conversation")
    fun count(): Int
}

@Dao
interface MessageDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insert(entity: MessageEntity)

    @Query("SELECT * FROM message WHERE id = :id")
    fun byId(id: String): MessageEntity?

    @Query(
        "SELECT * FROM message WHERE conversation_id = :conversationId AND idempotency_key = :key LIMIT 1",
    )
    fun byIdempotencyKey(conversationId: String, key: String): MessageEntity?

    @Query("SELECT * FROM message WHERE conversation_id = :conversationId AND provider_id = :providerId LIMIT 1")
    fun byProviderId(conversationId: String, providerId: String): MessageEntity?

    @Query(
        "SELECT MAX(seq) FROM message WHERE conversation_id = :conversationId",
    )
    fun maxSeq(conversationId: String): Long?

    @Query(
        """
        UPDATE message
        SET status = :status, error_code = :errorCode, updated_at = :now
        WHERE id = :id
        """,
    )
    fun setStatus(id: String, status: String, errorCode: String?, now: Long)

    @Query(
        """
        UPDATE message
        SET attempts = attempts + 1, next_attempt_at = :nextAttemptAt, updated_at = :now
        WHERE id = :id
        """,
    )
    fun bumpAttempt(id: String, nextAttemptAt: Long, now: Long)

    @Query(
        """
        SELECT * FROM message
        WHERE conversation_id = :conversationId
          AND (:beforeSeq IS NULL OR seq < :beforeSeq)
          AND (:afterSeq IS NULL OR seq > :afterSeq)
        ORDER BY seq ASC
        LIMIT :limit
        """,
    )
    fun page(conversationId: String, limit: Int, beforeSeq: Long?, afterSeq: Long?): List<MessageEntity>

    @Query(
        """
        SELECT * FROM message
        WHERE status = 'QUEUED' AND next_attempt_at <= :now
        ORDER BY created_at ASC, seq ASC
        LIMIT :limit
        """,
    )
    fun pendingOutbound(limit: Int, now: Long): List<MessageEntity>

    @Query("SELECT COUNT(*) FROM message WHERE conversation_id = :conversationId")
    fun count(conversationId: String): Int
}

@Dao
interface AttachmentDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(entity: AttachmentEntity)

    @Query("SELECT * FROM attachment WHERE message_id = :messageId")
    fun forMessage(messageId: String): List<AttachmentEntity>

    @Query("SELECT * FROM attachment WHERE id = :id LIMIT 1")
    fun byId(id: String): AttachmentEntity?
}

/**
 * Transactional operations. Room only allows annotated methods on a @Dao, so the
 * accessors live in [StoreTx], which is constructed from the concrete DAOs.
 */
object StoreTx {

    /**
     * Allocates the next seq for a conversation and inserts the message with it.
     * The caller must run this inside [RoostDatabase.withTransaction].
     */
    fun allocateSeqAndInsert(
        conversationDao: ConversationDao,
        messageDao: MessageDao,
        entity: MessageEntity,
        unreadDelta: Int,
    ): MessageEntity {
        val next = (messageDao.maxSeq(entity.conversationId) ?: 0L) + 1
        val withSeq = entity.copy(seq = next)
        messageDao.insert(withSeq)
        conversationDao.bump(withSeq.conversationId, next, withSeq.createdAt, unreadDelta)
        return withSeq
    }

    /**
     * Returns the existing conversation for a participant key or creates it.
     * Relies on the unique index; a racing writer's row wins and is read back.
     */
    fun findOrCreateConversation(
        conversationDao: ConversationDao,
        candidate: ConversationEntity,
    ): ConversationEntity {
        conversationDao.byParticipantKey(candidate.participantKey)?.let { return it }
        conversationDao.insert(candidate)
        return conversationDao.byParticipantKey(candidate.participantKey) ?: candidate
    }
}
