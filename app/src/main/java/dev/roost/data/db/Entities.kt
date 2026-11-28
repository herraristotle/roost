package dev.roost.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "conversation",
    indices = [
        Index(value = ["participant_key"], unique = true),
        Index(value = ["last_message_at"]),
    ],
)
data class ConversationEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "participant_key") val participantKey: String,
    /** Addresses are stored comma-joined; a normalised set, never user-edited. */
    @ColumnInfo(name = "addresses") val addresses: String,
    @ColumnInfo(name = "title") val title: String?,
    @ColumnInfo(name = "last_seq") val lastSeq: Long,
    @ColumnInfo(name = "last_message_at") val lastMessageAt: Long,
    @ColumnInfo(name = "unread_count") val unreadCount: Int,
    @ColumnInfo(name = "archived") val archived: Boolean,
)

@Entity(
    tableName = "message",
    indices = [
        Index(value = ["conversation_id", "seq"], unique = true),
        Index(value = ["conversation_id", "idempotency_key"], unique = true),
        Index(value = ["conversation_id", "provider_id"], unique = true),
        Index(value = ["status", "next_attempt_at"]),
        Index(value = ["created_at"]),
    ],
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class MessageEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "seq") val seq: Long,
    @ColumnInfo(name = "direction") val direction: String,
    @ColumnInfo(name = "kind") val kind: String,
    @ColumnInfo(name = "body") val body: String?,
    @ColumnInfo(name = "subject") val subject: String?,
    @ColumnInfo(name = "status") val status: String,
    @ColumnInfo(name = "error_code") val errorCode: String?,
    @ColumnInfo(name = "idempotency_key") val idempotencyKey: String?,
    @ColumnInfo(name = "provider_id") val providerId: String?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "attempts", defaultValue = "0") val attempts: Int = 0,
    @ColumnInfo(name = "next_attempt_at", defaultValue = "0") val nextAttemptAt: Long = 0,
)

@Entity(
    tableName = "attachment",
    indices = [Index(value = ["message_id"])],
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["message_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class AttachmentEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "message_id") val messageId: String,
    @ColumnInfo(name = "content_type") val contentType: String,
    @ColumnInfo(name = "name") val name: String?,
    @ColumnInfo(name = "size") val size: Long,
    @ColumnInfo(name = "sha256") val sha256: String,
    @ColumnInfo(name = "local_path") val localPath: String?,
    @ColumnInfo(name = "omitted") val omitted: Boolean,
)
