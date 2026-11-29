package dev.roost.server

import dev.roost.data.RoostStore
import dev.roost.domain.Attachment
import dev.roost.domain.Message
import dev.roost.domain.MessageService
import dev.roost.domain.SendResult
import dev.roost.domain.Ulid
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/**
 * Server-side event fan-out.
 *
 * SSE clients resume with `Last-Event-ID`, so events are retained with a
 * monotonic id and replayed. This is deliberately a bounded ring: a client that
 * has been offline longer than the ring can hold must fall back to
 * `GET /v1/sync`, which reads durable state, rather than pretending the stream
 * can reconstruct months of history from memory.
 */
class EventBus(
    private val clock: () -> Long = System::currentTimeMillis,
    private val capacity: Int = 1_000,
) {
    @Serializable
    data class Event(
        /** Monotonic, assigned here. Doubles as the SSE `id:`. */
        val id: Long,
        val type: String,
        val conversationId: String? = null,
        val messageId: String? = null,
        val at: Long,
    )

    private val mutex = Mutex()
    private val ring = ArrayDeque<Event>()
    private var nextId = 1L
    private val subscribers = mutableListOf<(Event) -> Unit>()

    suspend fun publish(type: String, conversationId: String? = null, messageId: String? = null): Event =
        mutex.withLock {
            val event = Event(
                id = nextId++,
                type = type,
                conversationId = conversationId,
                messageId = messageId,
                at = clock(),
            )
            ring.addLast(event)
            while (ring.size > capacity) ring.removeFirst()
            subscribers.forEach { it(event) }
            event
        }

    /**
     * Events after [lastEventId], oldest first.
     *
     * @return null when [lastEventId] is older than the oldest retained event —
     *   the caller must resynchronise from durable state instead of assuming
     *   nothing was missed.
     */
    suspend fun replayAfter(lastEventId: Long): List<Event>? {
        return mutex.withLock {
            when {
                ring.isEmpty() -> emptyList()
                // The oldest retained id is N; a cursor of N-1 means nothing was
                // lost. Anything lower means events were evicted.
                lastEventId < ring.first().id - 1 -> null
                else -> ring.filter { it.id > lastEventId }
            }
        }
    }

    /** Current high-water mark, for a client that has no cursor yet. */
    suspend fun latestId(): Long = mutex.withLock { nextId - 1 }

    suspend fun subscribe(listener: (Event) -> Unit) {
        mutex.withLock { subscribers += listener }
    }

    suspend fun unsubscribe(listener: (Event) -> Unit) {
        mutex.withLock { subscribers.remove(listener) }
    }
}

/**
 * The HTTP surface's behaviour, independent of Ktor.
 *
 * Keeping this separate from routing means the logic — scopes, the send guard,
 * event publishing — is tested with plain calls instead of HTTP plumbing, and
 * the routing layer stays a thin adapter.
 */
class RoostApi(
    private val store: RoostStore,
    private val messages: MessageService,
    private val guard: SendGuard,
    private val events: EventBus,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /** Thrown to produce an RFC 9457 problem+json response. */
    class ApiException(
        val status: Int,
        val code: String,
        override val message: String,
        val retryAfterSeconds: Long? = null,
    ) : Exception(message)

    @Serializable
    data class SendRequest(
        val recipients: List<String>,
        val body: String? = null,
        val subject: String? = null,
        val attachmentIds: List<String> = emptyList(),
        val idempotencyKey: String? = null,
        /** Required for a recipient not previously seen (Tier 1). */
        val confirm: Boolean = false,
    )

    @Serializable
    data class SendResponse(
        val messageId: String,
        val conversationId: String,
        val seq: Long,
        val status: String,
        val duplicate: Boolean,
    )

    /**
     * Sends a message.
     *
     * Order matters: the guard is evaluated before anything is written, so a
     * refused request cannot leave a queued message behind.
     */
    suspend fun send(
        tokenId: String,
        selfAddress: String?,
        request: SendRequest,
        knownRecipients: Set<String>,
        /**
         * Attachments resolved from [SendRequest.attachmentIds]. The caller
         * resolves them before the guard runs, because the guard's size and
         * count caps are meaningless otherwise.
         */
        attachments: List<dev.roost.domain.Attachment> = emptyList(),
    ): SendResponse {
        if (request.recipients.isEmpty()) {
            throw ApiException(400, "invalid_recipients", "at least one recipient is required")
        }
        if (request.attachmentIds.size != attachments.size) {
            throw ApiException(
                400,
                "unknown_attachment",
                "one or more attachment ids could not be resolved",
            )
        }

        val decision = guard.evaluate(
            tokenId = tokenId,
            recipients = request.recipients,
            attachmentSizes = attachments.map { it.sizeBytes() },
            knownRecipients = knownRecipients,
        )
        when (decision) {
            is SendGuard.Decision.Refused ->
                throw ApiException(403, decision.code, decision.detail)

            is SendGuard.Decision.RateLimited ->
                throw ApiException(
                    429,
                    "rate_limited",
                    "too many messages; retry after ${decision.retryAfterSeconds}s",
                    retryAfterSeconds = decision.retryAfterSeconds,
                )

            is SendGuard.Decision.NeedsConfirmation -> {
                if (!request.confirm) {
                    throw ApiException(
                        409,
                        "confirmation_required",
                        "recipient ${decision.recipient} has not been messaged before; " +
                            "confirm on the device",
                    )
                }
                // The caller has confirmed on the device; record it so the next
                // message to this recipient does not ask again.
                guard.confirm(tokenId, decision.recipient, clock())
            }

            SendGuard.Decision.Allow -> Unit
        }

        val result = messages.send(
            recipients = request.recipients,
            body = request.body,
            subject = request.subject,
            attachments = attachments,
            idempotencyKey = request.idempotencyKey,
            selfAddress = selfAddress,
        )

        return when (result) {
            is SendResult.Rejected -> throw ApiException(400, result.code, result.detail)

            is SendResult.Existing -> {
                // A replay must not consume rate budget or emit a second event.
                SendResponse(
                    messageId = result.message.id,
                    conversationId = result.message.conversationId,
                    seq = result.message.seq,
                    status = result.message.status.name,
                    duplicate = true,
                )
            }

            is SendResult.Created -> {
                guard.record(tokenId, clock())
                events.publish(
                    type = "message.created",
                    conversationId = result.message.conversationId,
                    messageId = result.message.id,
                )
                SendResponse(
                    messageId = result.message.id,
                    conversationId = result.message.conversationId,
                    seq = result.message.seq,
                    status = result.message.status.name,
                    duplicate = false,
                )
            }
        }
    }

    /**
     * Tier 0 of the send guard: addresses we have exchanged messages with.
     * Read from durable state on every send rather than cached, so a
     * conversation created a moment ago counts immediately.
     */
    suspend fun knownRecipients(): Set<String> = store.knownAddresses()

    /**
     * Conversation list with a preview of the newest message.
     *
     * The preview is computed here rather than stored: a denormalised preview
     * column is one more thing that can drift from the messages it describes.
     */
    suspend fun conversations(limit: Int, cursor: String?): List<ConversationDto> {
        val page = store.conversations(limit.coerceIn(1, 200), cursor)
        return page.map { conversation ->
            val newest = store.messages(conversation.id, limit = 1, beforeSeq = null, afterSeq = null)
                .lastOrNull()
            ConversationDto.from(conversation, preview = previewOf(newest))
        }
    }

    private fun previewOf(message: Message?): String? {
        if (message == null) return null
        val body = message.body?.takeIf { it.isNotBlank() }
        return when {
            body != null -> body.take(140)
            message.kind == dev.roost.domain.MessageKind.MMS -> "Photo"
            else -> null
        }
    }

    suspend fun messagesIn(
        conversationId: String,
        limit: Int,
        before: Long?,
        after: Long?,
    ): List<MessageDto> {
        if (store.conversationById(conversationId) == null) {
            throw ApiException(404, "not_found", "no such conversation")
        }
        return store.messages(conversationId, limit.coerceIn(1, 200), before, after).map { message ->
            MessageDto.from(message, store.attachmentsFor(message.id))
        }
    }

    suspend fun retry(tokenId: String, messageId: String) {
        val message = store.messageById(messageId)
            ?: throw ApiException(404, "not_found", "no such message")
        if (message.direction != dev.roost.domain.Direction.OUT) {
            throw ApiException(400, "not_outbound", "only outbound messages can be retried")
        }
        // Only terminal failures may be retried: retrying a SENT message would
        // send it twice, which is exactly the class of bug the queue exists to
        // prevent.
        when (message.status) {
            dev.roost.domain.MessageStatus.FAILED,
            dev.roost.domain.MessageStatus.EXPIRED,
            -> {
                store.updateMessageStatus(messageId, dev.roost.domain.MessageStatus.QUEUED, null, clock())
                guard.record(tokenId, clock())
                events.publish("message.retried", message.conversationId, messageId)
            }

            else -> throw ApiException(
                409,
                "not_retryable",
                "only failed or expired messages can be retried (was ${message.status})",
            )
        }
    }

    /**
     * The bytes for an attachment, for a client to render.
     *
     * The id is an unguessable ULID, and only attachments belonging to messages
     * the store knows about are reachable. The response never reveals a
     * filesystem path.
     */
    suspend fun attachmentBytes(attachmentId: String): Pair<String, ByteArray>? {
        val attachment = store.attachmentById(attachmentId) ?: return null
        val path = attachment.localPath ?: return null
        val file = java.io.File(path)
        if (!file.isFile) return null
        return attachment.contentType to file.readBytes()
    }

    /**
     * Applies a partial update.
     *
     * `read` is a distinct flag rather than a raw unreadCount because a client
     * should not be able to set an arbitrary count: "mark read" is the only
     * operation that means anything, and clearing to zero is unambiguous even if
     * a message arrived while the request was in flight.
     */
    suspend fun patchConversation(conversationId: String, patch: dev.roost.server.ConversationPatch) {
        val conversation = store.conversationById(conversationId)
            ?: throw ApiException(404, "not_found", "no such conversation")

        val title = patch.title?.take(120) ?: conversation.title
        val archived = patch.archived ?: conversation.archived
        val unread = if (patch.read == true) 0 else conversation.unreadCount

        if (title != conversation.title || archived != conversation.archived || unread != conversation.unreadCount) {
            store.updateConversation(
                conversation.copy(title = title, archived = archived, unreadCount = unread),
            )
            events.publish("conversation.updated", conversationId = conversationId)
        }
    }

    suspend fun markRead(conversationId: String) {
        val conversation = store.conversationById(conversationId)
            ?: throw ApiException(404, "not_found", "no such conversation")
        store.updateConversation(conversation.copy(unreadCount = 0))
    }

    /** Replays events after a cursor, or reports that a full resync is needed. */
    suspend fun eventsAfter(lastEventId: Long?): List<EventBus.Event>? {
        if (lastEventId == null) return emptyList()
        return events.replayAfter(lastEventId)
    }
}

/** Attachment ids are opaque; this is the shape the upload endpoint returns. */
@Serializable
data class AttachmentRef(val id: String, val contentType: String, val size: Long)

/** Decoded size of an attachment, whether it is in memory or on disk. */
private fun dev.roost.domain.Attachment.sizeBytes(): Long =
    bytes?.size?.toLong() ?: path?.let { java.io.File(it).length() } ?: 0L

/** Builds a domain attachment from stored bytes. */
fun attachmentFrom(id: String, contentType: String, name: String?, bytes: ByteArray): Attachment =
    Attachment(contentType = contentType, name = name ?: "upload-$id", bytes = bytes)

/** A fresh opaque id for an upload. */
fun newAttachmentId(): String = "att_" + Ulid.generate()
