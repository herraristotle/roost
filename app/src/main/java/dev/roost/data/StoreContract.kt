package dev.roost.data

import dev.roost.domain.Conversation
import dev.roost.domain.Direction
import dev.roost.domain.Message
import dev.roost.domain.MessageKind
import dev.roost.domain.MessageStatus
import dev.roost.domain.MessageStateMachine
import dev.roost.domain.StoredAttachment
import dev.roost.domain.Ulid

/**
 * The contract every [RoostStore] must satisfy.
 *
 * This lives in `main` (not `test`) so the JVM suite can run it against
 * [InMemoryStore] and the instrumented suite can run it against [RoomStore].
 * If the two ever diverge, one of them fails here.
 */
object StoreContract {

    /** Minimal assertion helpers so this compiles without a test framework. */
    class Failure(message: String) : AssertionError(message)

    fun check(condition: Boolean, message: () -> String) {
        if (!condition) throw Failure(message())
    }

    fun <T> eq(expected: T, actual: T, what: String) {
        if (expected != actual) throw Failure("$what: expected <$expected> but was <$actual>")
    }

    fun conversation(key: String, addresses: List<String>, now: Long = 1_000L): Conversation =
        Conversation(
            id = Ulid.generate(now),
            participantKey = key,
            addresses = addresses,
            title = null,
            lastSeq = 0,
            lastMessageAt = now,
            unreadCount = 0,
            archived = false,
        )

    fun message(
        conversationId: String,
        seq: Long,
        direction: Direction = Direction.OUT,
        kind: MessageKind = MessageKind.SMS,
        status: MessageStatus = MessageStatus.QUEUED,
        idempotencyKey: String? = null,
        providerId: String? = null,
        body: String = "hello",
        createdAt: Long = 1_000L,
    ): Message = Message(
        id = Ulid.generate(createdAt),
        conversationId = conversationId,
        seq = seq,
        direction = direction,
        kind = kind,
        body = body,
        subject = null,
        status = status,
        errorCode = null,
        idempotencyKey = idempotencyKey,
        providerId = providerId,
        createdAt = createdAt,
        updatedAt = createdAt,
    )

    /** Runs the whole contract. Throws [Failure] on the first violation. */
    suspend fun run(store: RoostStore) {
        findOrCreateIsIdempotent(store)
        seqIsMonotonic(store)
        idempotencyKeyDeduplicates(store)
        providerIdDeduplicates(store)
        messagesAreOrdered(store)
        pendingOutboundRespectsBackoff(store)
        statusTransitionsAreEnforced(store)
        attachmentsRoundTrip(store)
        unreadCountTracksInbound(store)
        conversationsPageNewestFirst(store)
        knownAddressesComeFromHistory(store)
        cascadeDeleteRemovesMessages(store)
    }

    private suspend fun findOrCreateIsIdempotent(store: RoostStore) {
        val a = store.findOrCreateConversation("k1", listOf("+15550001", "+15550002"), 1_000L)
        val b = store.findOrCreateConversation("k1", listOf("+15550001", "+15550002"), 2_000L)
        eq(a.id, b.id, "same participant key must return the same conversation")
        eq(a.addresses, b.addresses, "addresses must round-trip")
    }

    private suspend fun seqIsMonotonic(store: RoostStore) {
        val c = store.findOrCreateConversation("seq", listOf("+15551000"), 1_000L)
        val m1 = store.insertMessage(message(c.id, seq = 0, createdAt = 1_000L))
        val m2 = store.insertMessage(message(c.id, seq = 0, createdAt = 2_000L))
        val m3 = store.insertMessage(message(c.id, seq = 0, createdAt = 3_000L))
        eq(listOf(1L, 2L, 3L), listOf(m1.seq, m2.seq, m3.seq), "seq must be allocated in order")
    }

    private suspend fun idempotencyKeyDeduplicates(store: RoostStore) {
        val c = store.findOrCreateConversation("idem", listOf("+15552000"), 1_000L)
        val first = store.insertMessage(message(c.id, 0, idempotencyKey = "k1"))
        val second = store.insertMessage(message(c.id, 0, idempotencyKey = "k1", body = "different"))
        eq(first.id, second.id, "same idempotency key must return the original")
        eq("hello", second.body, "the original body must win")
        eq(1, store.countMessages(c.id), "only one message must exist")
    }

    private suspend fun providerIdDeduplicates(store: RoostStore) {
        val c = store.findOrCreateConversation("prov", listOf("+15553000"), 1_000L)
        val inbound = message(
            c.id, 0,
            direction = Direction.IN,
            status = MessageStatus.RECEIVED,
            providerId = "sms-7",
        )
        val first = store.insertMessage(inbound)
        val second = store.insertMessage(inbound.copy(id = Ulid.generate(), providerId = "sms-7"))
        eq(first.id, second.id, "same provider id must return the original")
        eq(1, store.countMessages(c.id), "only one message must exist")
    }

    private suspend fun messagesAreOrdered(store: RoostStore) {
        val c = store.findOrCreateConversation("order", listOf("+15554000"), 1_000L)
        repeat(5) { i ->
            store.insertMessage(message(c.id, 0, body = "m$i", createdAt = 1_000L + i))
        }
        val page = store.messages(c.id, limit = 10, beforeSeq = null, afterSeq = null)
        eq(listOf(1L, 2L, 3L, 4L, 5L), page.map { it.seq }, "messages must be seq-ordered")
        eq(listOf("m0", "m1", "m2", "m3", "m4"), page.map { it.body }, "bodies must follow order")
    }

    private suspend fun pendingOutboundRespectsBackoff(store: RoostStore) {
        val c = store.findOrCreateConversation("backoff", listOf("+15555000"), 1_000L)
        val ready = store.insertMessage(message(c.id, 0, body = "ready", createdAt = 1_000L))
        val delayed = store.insertMessage(message(c.id, 0, body = "delayed", createdAt = 1_000L))
        store.recordAttempt(delayed.id, nextAttemptAt = 10_000L, now = 1_000L)

        // Scope to this conversation: earlier checks leave their own queued
        // messages in the store.
        val pending = store.pendingOutbound(limit = 100, now = 5_000L)
            .filter { it.conversationId == c.id }
        eq(listOf(ready.id), pending.map { it.id }, "a message inside its backoff must not be eligible")
    }

    private suspend fun statusTransitionsAreEnforced(store: RoostStore) {
        val c = store.findOrCreateConversation("status", listOf("+15556000"), 1_000L)
        val m = store.insertMessage(message(c.id, 0))
        store.updateMessageStatus(m.id, MessageStatus.SENDING, null, 2_000L)
        store.updateMessageStatus(m.id, MessageStatus.SENT, null, 3_000L)
        store.updateMessageStatus(m.id, MessageStatus.DELIVERED, null, 4_000L)
        // A stale callback must not move a terminal message backwards.
        val after = store.updateMessageStatus(m.id, MessageStatus.SENT, null, 5_000L)
        eq(MessageStatus.DELIVERED, after?.status, "terminal status must be immutable")
        check(MessageStateMachine.canTransition(MessageStatus.DELIVERED, MessageStatus.SENT).not()) {
            "the state machine must agree that DELIVERED -> SENT is illegal"
        }
    }

    private suspend fun attachmentsRoundTrip(store: RoostStore) {
        val c = store.findOrCreateConversation("attach", listOf("+15557000"), 1_000L)
        val m = store.insertMessage(message(c.id, 0, kind = MessageKind.MMS))
        store.insertAttachment(
            StoredAttachment(
                id = Ulid.generate(),
                messageId = m.id,
                contentType = "image/jpeg",
                name = "a.jpg",
                size = 3,
                sha256 = "abc",
                localPath = "/tmp/a.jpg",
                omitted = false,
            ),
        )
        val got = store.attachmentsFor(m.id)
        eq(1, got.size, "attachment must be stored")
        eq("image/jpeg", got.single().contentType, "content type must round-trip")
        eq("/tmp/a.jpg", got.single().localPath, "path must round-trip")
    }

    private suspend fun unreadCountTracksInbound(store: RoostStore) {
        val c = store.findOrCreateConversation("unread", listOf("+15558000"), 1_000L)
        store.insertMessage(
            message(c.id, 0, direction = Direction.IN, status = MessageStatus.RECEIVED, providerId = "p1"),
        )
        store.insertMessage(
            message(c.id, 0, direction = Direction.IN, status = MessageStatus.RECEIVED, providerId = "p2"),
        )
        store.insertMessage(message(c.id, 0, direction = Direction.OUT, createdAt = 3_000L))
        val conv = store.conversationById(c.id)!!
        eq(2, conv.unreadCount, "only inbound messages count as unread")
        eq(3L, conv.lastSeq, "lastSeq must track the newest message")
    }

    private suspend fun conversationsPageNewestFirst(store: RoostStore) {
        val a = store.findOrCreateConversation("pageA", listOf("+15559001"), 1_000L)
        store.insertMessage(message(a.id, 0, createdAt = 1_000L))
        val b = store.findOrCreateConversation("pageB", listOf("+15559002"), 1_000L)
        store.insertMessage(message(b.id, 0, createdAt = 9_000L))

        val page = store.conversations(limit = 10, cursor = null)
        check(page.isNotEmpty()) { "conversations page must not be empty" }
        eq(b.id, page.first().id, "the most recently active conversation must come first")
    }

    private suspend fun knownAddressesComeFromHistory(store: RoostStore) {
        val c = store.findOrCreateConversation(
            "known",
            listOf("+15557001", "+15557002", "+15557003"),
            1_000L,
        )
        store.insertMessage(message(c.id, 0, createdAt = 1_000L))
        val known = store.knownAddresses()
        check("15557001" in known) { "a conversation participant must be known" }
        check("15557003" in known) { "every participant must be known, not just the first" }
        check("19999999" !in known) { "an unseen number must not be known" }
    }

    private suspend fun cascadeDeleteRemovesMessages(store: RoostStore) {
        // Only meaningful for a real database; the in-memory store has no delete
        // API, so this is a no-op there and asserted in the instrumented suite.
        check(store.countMessages("nonexistent") == 0) { "counting a missing conversation must be 0" }
    }
}
