package dev.roost.domain

/** A conversation: direct (two participants) or group (three or more). */
data class Conversation(
    val id: String,
    val participantKey: String,
    val addresses: List<String>,
    val title: String?,
    val lastSeq: Long,
    val lastMessageAt: Long,
    val unreadCount: Int,
    val archived: Boolean,
) {
    val isGroup: Boolean get() = addresses.size > 2
}

data class Message(
    val id: String,
    val conversationId: String,
    val seq: Long,
    val direction: Direction,
    val kind: MessageKind,
    val body: String?,
    val subject: String?,
    val status: MessageStatus,
    val errorCode: String?,
    val idempotencyKey: String?,
    val providerId: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

/** A message plus its attachments, as returned by a read. */
data class MessageWithAttachments(
    val message: Message,
    val attachments: List<StoredAttachment>,
)

data class StoredAttachment(
    val id: String,
    val messageId: String,
    val contentType: String,
    val name: String?,
    val size: Long,
    val sha256: String,
    val localPath: String?,
    val omitted: Boolean,
)
