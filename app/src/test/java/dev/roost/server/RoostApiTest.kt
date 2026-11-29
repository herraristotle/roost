package dev.roost.server

import dev.roost.data.InMemoryStore
import dev.roost.domain.InMemoryAttachmentStorage
import dev.roost.domain.MessageService
import dev.roost.domain.MessageStatus
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RoostApiTest {

    private val self = "+15550000001"
    private val peer = "+15551230000"

    private class Fixture(
        val store: InMemoryStore,
        val api: RoostApi,
        val guard: SendGuard,
        val events: EventBus,
    )

    private fun fixture(limits: SendGuard.Limits = SendGuard.Limits()): Fixture {
        val store = InMemoryStore()
        val guard = SendGuard({ 1_000L }, limits)
        val events = EventBus({ 1_000L })
        val messages = MessageService(store, InMemoryAttachmentStorage()) { 1_000L }
        return Fixture(store, RoostApi(store, messages, guard, events) { 1_000L }, guard, events)
    }

    private fun req(
        recipients: List<String> = listOf(peer),
        body: String? = "hello",
        confirm: Boolean = false,
        idempotencyKey: String? = null,
    ) = RoostApi.SendRequest(
        recipients = recipients,
        body = body,
        confirm = confirm,
        idempotencyKey = idempotencyKey,
    )

    @Test
    fun `a new recipient requires confirmation`() = runTest {
        val f = fixture()
        val e = assertFailsWith<RoostApi.ApiException> {
            f.api.send("t1", self, req(), knownRecipients = emptySet())
        }
        assertEquals(409, e.status)
        assertEquals("confirmation_required", e.code)
        assertEquals(0, f.store.countMessages(f.store.conversations(10, null).firstOrNull()?.id ?: "none"))
    }

    @Test
    fun `a confirmed new recipient sends and is remembered`() = runTest {
        val f = fixture()
        val first = f.api.send("t1", self, req(confirm = true), knownRecipients = emptySet())
        assertTrue(!first.duplicate)

        // The confirmation is recorded, so the next send needs no confirm flag.
        val second = f.api.send("t1", self, req(), knownRecipients = emptySet())
        assertEquals(first.conversationId, second.conversationId)
    }

    @Test
    fun `a known recipient sends without confirmation`() = runTest {
        val f = fixture()
        val response = f.api.send("t1", self, req(), knownRecipients = setOf("15551230000"))
        assertTrue(!response.duplicate)
        assertEquals("QUEUED", response.status)
    }

    @Test
    fun `an idempotent replay is reported as a duplicate and emits no event`() = runTest {
        val f = fixture()
        val known = setOf("15551230000")
        val first = f.api.send("t1", self, req(idempotencyKey = "k1"), known)
        val before = f.events.latestId()

        val second = f.api.send("t1", self, req(idempotencyKey = "k1"), known)

        assertEquals(first.messageId, second.messageId)
        assertTrue(second.duplicate)
        assertEquals(before, f.events.latestId(), "a replay must not publish an event")
    }

    @Test
    fun `a successful send publishes an event`() = runTest {
        val f = fixture()
        f.api.send("t1", self, req(), setOf("15551230000"))
        assertEquals(1, f.events.latestId())
    }

    @Test
    fun `a rate limited send is refused with retry-after`() = runTest {
        val f = fixture(SendGuard.Limits(perMinute = 1))
        val known = setOf("15551230000")
        f.api.send("t1", self, req(), known)

        val e = assertFailsWith<RoostApi.ApiException> {
            f.api.send("t1", self, req(), known)
        }
        assertEquals(429, e.status)
        assertTrue((e.retryAfterSeconds ?: 0) >= 1)
    }

    @Test
    fun `a blocked recipient is refused`() = runTest {
        val f = fixture()
        val e = assertFailsWith<RoostApi.ApiException> {
            f.api.send("t1", self, req(recipients = listOf("12345")), knownRecipients = emptySet())
        }
        assertEquals(403, e.status)
        assertEquals("blocked_recipient", e.code)
    }

    @Test
    fun `retry only accepts failed or expired messages`() = runTest {
        val f = fixture()
        val sent = f.api.send("t1", self, req(), setOf("15551230000"))

        // QUEUED is not retryable.
        val e = assertFailsWith<RoostApi.ApiException> { f.api.retry("t1", sent.messageId) }
        assertEquals(409, e.status)
        assertEquals("not_retryable", e.code)

        // Once failed, it is.
        f.store.updateMessageStatus(sent.messageId, MessageStatus.FAILED, "X", 2_000L)
        f.api.retry("t1", sent.messageId)
        assertEquals(MessageStatus.QUEUED, f.store.messageById(sent.messageId)?.status)
    }

    @Test
    fun `retrying a sent message is refused to prevent a double send`() = runTest {
        val f = fixture()
        val sent = f.api.send("t1", self, req(), setOf("15551230000"))
        f.store.updateMessageStatus(sent.messageId, MessageStatus.SENDING, null, 2_000L)
        f.store.updateMessageStatus(sent.messageId, MessageStatus.SENT, null, 3_000L)

        val e = assertFailsWith<RoostApi.ApiException> { f.api.retry("t1", sent.messageId) }
        assertEquals("not_retryable", e.code)
    }

    @Test
    fun `messages for an unknown conversation are 404`() = runTest {
        val f = fixture()
        val e = assertFailsWith<RoostApi.ApiException> {
            f.api.messagesIn("does-not-exist", 50, null, null)
        }
        assertEquals(404, e.status)
    }

    @Test
    fun `marking read clears the unread count`() = runTest {
        val f = fixture()
        val sent = f.api.send("t1", self, req(), setOf("15551230000"))
        val conv = f.store.conversationById(sent.conversationId)!!
        f.store.updateConversation(conv.copy(unreadCount = 3))

        f.api.markRead(sent.conversationId)

        assertEquals(0, f.store.conversationById(sent.conversationId)?.unreadCount)
    }
}

/**
 * The Tier 0 behaviour: once you have exchanged a message with someone, sending
 * to them again must not require a fresh confirmation every time.
 */
class KnownRecipientTierTest {

    private val self = "+15550000001"
    private val peer = "+15551230000"

    @Test
    fun `a recipient becomes known after one exchange`() = kotlinx.coroutines.test.runTest {
        val store = dev.roost.data.InMemoryStore()
        val guard = SendGuard({ 1_000L })
        val api = RoostApi(
            store,
            dev.roost.domain.MessageService(store, dev.roost.domain.InMemoryAttachmentStorage()) { 1_000L },
            guard,
            EventBus({ 1_000L }),
        ) { 1_000L }

        // First contact: needs confirmation.
        assertFailsWith<RoostApi.ApiException> {
            api.send("t1", self, RoostApi.SendRequest(listOf(peer), "hi"), api.knownRecipients())
        }

        // Confirmed send.
        api.send("t1", self, RoostApi.SendRequest(listOf(peer), "hi", confirm = true), api.knownRecipients())

        // The peer is now in history, so a new token needs no confirmation.
        assertTrue(peer.filter { it.isDigit() } in api.knownRecipients())
        val second = api.send("t2", self, RoostApi.SendRequest(listOf(peer), "again"), api.knownRecipients())
        assertTrue(!second.duplicate)
    }
}
