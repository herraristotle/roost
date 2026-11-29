package dev.roost.domain

import dev.roost.data.InMemoryStore
import kotlin.test.Test
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class MessageServiceTest {

    private val self = "+15550000001"
    private val peer = "+15551230000"

    private fun service(store: InMemoryStore = InMemoryStore(), clock: () -> Long = { 1_000L }) =
        MessageService(store, InMemoryAttachmentStorage(), clock) to store

    @Test
    fun `send creates a queued message with seq 1`() = runTest {
        val (svc, _) = service()
        val result = svc.send(listOf(peer), "hello", selfAddress = self)
        val created = assertIs<SendResult.Created>(result)
        assertEquals(MessageStatus.QUEUED, created.message.status)
        assertEquals(1L, created.message.seq)
        assertEquals(Direction.OUT, created.message.direction)
        assertEquals(MessageKind.SMS, created.message.kind)
    }

    @Test
    fun `sending to the same peer reuses the conversation`() = runTest {
        val (svc, store) = service()
        val a = assertIs<SendResult.Created>(svc.send(listOf(peer), "one", selfAddress = self))
        val b = assertIs<SendResult.Created>(svc.send(listOf(peer), "two", selfAddress = self))
        assertEquals(a.message.conversationId, b.message.conversationId)
        assertEquals(1L, a.message.seq)
        assertEquals(2L, b.message.seq)
        assertEquals(2, store.countMessages(a.message.conversationId))
    }

    @Test
    fun `recipient order does not create a second conversation`() = runTest {
        val (svc, _) = service()
        val other = "+15559990000"
        val a = assertIs<SendResult.Created>(svc.send(listOf(peer, other), "hi", selfAddress = self))
        val b = assertIs<SendResult.Created>(svc.send(listOf(other, peer), "again", selfAddress = self))
        assertEquals(a.message.conversationId, b.message.conversationId)
    }

    @Test
    fun `idempotency key returns the original and sends nothing new`() = runTest {
        val (svc, store) = service()
        val first = assertIs<SendResult.Created>(
            svc.send(listOf(peer), "hello", idempotencyKey = "k1", selfAddress = self),
        )
        val second = assertIs<SendResult.Existing>(
            svc.send(listOf(peer), "hello", idempotencyKey = "k1", selfAddress = self),
        )
        assertEquals(first.message.id, second.message.id)
        assertEquals(1, store.countMessages(first.message.conversationId))
    }

    @Test
    fun `different idempotency keys create different messages`() = runTest {
        val (svc, _) = service()
        val a = assertIs<SendResult.Created>(svc.send(listOf(peer), "x", idempotencyKey = "k1", selfAddress = self))
        val b = assertIs<SendResult.Created>(svc.send(listOf(peer), "y", idempotencyKey = "k2", selfAddress = self))
        assertNotEquals(a.message.id, b.message.id)
    }

    @Test
    fun `attachments make it an MMS`() = runTest {
        val (svc, _) = service()
        val result = assertIs<SendResult.Created>(
            svc.send(
                listOf(peer),
                body = "look",
                attachments = listOf(Attachment("image/jpeg", "a.jpg", bytes = byteArrayOf(1, 2, 3))),
                selfAddress = self,
            ),
        )
        assertEquals(MessageKind.MMS, result.message.kind)
    }

    @Test
    fun `empty message is rejected`() = runTest {
        val (svc, _) = service()
        val result = assertIs<SendResult.Rejected>(svc.send(listOf(peer), "   ", selfAddress = self))
        assertEquals("empty_message", result.code)
    }

    @Test
    fun `no recipients is rejected`() = runTest {
        val (svc, _) = service()
        val result = assertIs<SendResult.Rejected>(svc.send(emptyList(), "hi", selfAddress = self))
        assertEquals("invalid_recipients", result.code)
    }

    @Test
    fun `receive is deduped by provider id`() = runTest {
        val (svc, store) = service()
        val first = svc.receive("+15551230000", "hi", providerId = "sms-42", selfAddress = self)
        val second = svc.receive("+15551230000", "hi", providerId = "sms-42", selfAddress = self)
        assertEquals(first.message.id, second.message.id)
        assertTrue(first.isNew)
        assertTrue(!second.isNew, "a re-delivered message must be reported as a duplicate")
        assertEquals(1, store.countMessages(first.message.conversationId))
    }

    @Test
    fun `inbound and outbound to the same peer share a conversation`() = runTest {
        val (svc, _) = service()
        val out = assertIs<SendResult.Created>(svc.send(listOf(peer), "hi", selfAddress = self))
        val inbound = svc.receive(peer, "hey", providerId = "sms-1", selfAddress = self)
        assertEquals(out.message.conversationId, inbound.message.conversationId)
    }

    @Test
    fun `inbound from a different peer is a different conversation`() = runTest {
        val (svc, _) = service()
        val a = svc.receive("+15551110000", "hi", providerId = "sms-1", selfAddress = self)
        val b = svc.receive("+15552220000", "hi", providerId = "sms-2", selfAddress = self)
        assertNotEquals(a.message.conversationId, b.message.conversationId)
    }

    @Test
    fun `seq is monotonic across mixed directions`() = runTest {
        val (svc, _) = service()
        val a = assertIs<SendResult.Created>(svc.send(listOf(peer), "1", selfAddress = self))
        val b = svc.receive(peer, "2", providerId = "sms-1", selfAddress = self).message
        val c = assertIs<SendResult.Created>(svc.send(listOf(peer), "3", selfAddress = self))
        assertEquals(listOf(1L, 2L, 3L), listOf(a.message.seq, b.seq, c.message.seq))
        assertTrue(b.seq > a.message.seq && c.message.seq > b.seq)
    }
}
