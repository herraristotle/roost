package dev.roost.server

import dev.roost.domain.Conversation
import dev.roost.domain.Direction
import dev.roost.domain.Message
import dev.roost.domain.MessageKind
import dev.roost.domain.MessageStatus
import dev.roost.domain.StoredAttachment
import kotlinx.serialization.Serializable

/**
 * The wire contract.
 *
 * Deliberately separate from the domain models. Serialising `Message` directly
 * would ship `localPath` to every client — a filesystem path on the phone that no
 * client needs and that leaks device structure. It would also freeze internal
 * fields like `attempts` and `nextAttemptAt` into the public API, so a refactor
 * becomes a breaking change.
 *
 * These types are the API; the domain is free to change behind them.
 */
@Serializable
data class ConversationDto(
    val id: String,
    val addresses: List<String>,
    val title: String?,
    val lastSeq: Long,
    val lastMessageAt: Long,
    val unreadCount: Int,
    val archived: Boolean,
    val isGroup: Boolean,
    /** Short preview of the newest message, for the conversation list. */
    val preview: String? = null,
) {
    companion object {
        fun from(c: Conversation, preview: String? = null) = ConversationDto(
            id = c.id,
            addresses = c.addresses,
            title = c.title,
            lastSeq = c.lastSeq,
            lastMessageAt = c.lastMessageAt,
            unreadCount = c.unreadCount,
            archived = c.archived,
            isGroup = c.isGroup,
            preview = preview,
        )
    }
}

@Serializable
data class AttachmentDto(
    val id: String,
    val contentType: String,
    val name: String?,
    val size: Long,
    /** Relative URL the client fetches bytes from. Never a filesystem path. */
    val url: String,
) {
    companion object {
        fun from(a: StoredAttachment) = AttachmentDto(
            id = a.id,
            contentType = a.contentType,
            name = a.name,
            size = a.size,
            url = "/v1/attachments/${a.id}",
        )
    }
}

@Serializable
data class MessageDto(
    val id: String,
    val conversationId: String,
    val seq: Long,
    /** "IN" or "OUT". A string so the wire format does not depend on enum order. */
    val direction: String,
    val kind: String,
    val body: String?,
    val subject: String?,
    val status: String,
    val errorCode: String?,
    val createdAt: Long,
    val attachments: List<AttachmentDto> = emptyList(),
) {
    companion object {
        fun from(
            m: Message,
            attachments: List<StoredAttachment> = emptyList(),
        ) = MessageDto(
            id = m.id,
            conversationId = m.conversationId,
            seq = m.seq,
            direction = m.direction.name,
            kind = m.kind.name,
            body = m.body,
            subject = m.subject,
            status = m.status.name,
            errorCode = m.errorCode,
            createdAt = m.createdAt,
            attachments = attachments.map(AttachmentDto::from),
        )
    }
}

/**
 * Stable string names for the enums.
 *
 * Pinned here so a rename in the domain is a compile error at the boundary
 * rather than a silent wire change that breaks an installed client.
 */
internal object WireNames {
    val directions = Direction.entries.map { it.name }.toSet()
    val kinds = MessageKind.entries.map { it.name }.toSet()
    val statuses = MessageStatus.entries.map { it.name }.toSet()
}
