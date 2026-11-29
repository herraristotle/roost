package dev.roost.simulation

import dev.roost.data.InMemoryStore
import dev.roost.domain.Attachment
import dev.roost.domain.CarrierLimits
import dev.roost.domain.InMemoryAttachmentStorage
import dev.roost.domain.MessageService
import dev.roost.domain.MessageStatus
import dev.roost.domain.ReceiveService
import dev.roost.domain.SendResult
import dev.roost.domain.SendWorker
import dev.roost.server.EventBus
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The whole product against a simulated carrier: no SIM, no network, no cost.
 *
 * This is the test that answers "does it actually work?" before any hardware is
 * involved. It drives the same MessageService, SendWorker and ReceiveService the
 * app uses; only the TelephonyGateway implementation differs.
 */
class SimulatedEndToEndTest {

    private val self = "+15550000001"
    private val peer = "+15551230000"

    private class World(
        val store: InMemoryStore,
        val carrier: SimulatedCarrier,
        val events: EventBus,
        val messages: MessageService,
        val receive: ReceiveService,
    ) {
        fun worker(now: () -> Long = System::currentTimeMillis) = SendWorker(store, carrier, clock = now)
    }

    private fun world(limits: CarrierLimits = CarrierLimits.AT_AND_TMOBILE_US_OBSERVED): World {
        val store = InMemoryStore()
        val carrier = SimulatedCarrier(limits = limits)
        val events = EventBus()
        val messages = MessageService(store, InMemoryAttachmentStorage())
        return World(store, carrier, events, messages, ReceiveService(store, messages, events))
    }

    @Test
    fun `an outbound sms goes from api to radio`() = runTest {
        val w = world()
        w.messages.send(listOf(peer), "hello from roost", selfAddress = self)
        w.worker().drain()

        val sent = w.carrier.sentMessages().single()
        assertEquals("hello from roost", sent.body)
        assertEquals(listOf(peer), sent.recipients)
        assertEquals(SimulatedCarrier.SentRecord.Kind.SMS, sent.kind)
    }

    @Test
    fun `an inbound sms creates a conversation and an event`() = runTest {
        val w = world()
        val before = w.events.latestId()

        val result = w.receive.receive(
            sender = peer,
            body = "hi there",
            providerId = "sim-1",
            selfAddress = self,
        )!!

        assertTrue(result.isNew)
        assertEquals("hi there", result.message.body)
        assertEquals(MessageStatus.RECEIVED, result.message.status)
        assertTrue(w.events.latestId() > before, "receiving must publish an event")
        assertTrue(peer.filter { it.isDigit() } in w.store.knownAddresses())
    }

    @Test
    fun `a redelivered inbound message is not duplicated`() = runTest {
        val w = world()
        val first = w.receive.receive(peer, "hi", "sim-dup", self)!!
        val second = w.receive.receive(peer, "hi", "sim-dup", self)!!

        assertTrue(first.isNew)
        assertTrue(!second.isNew)
        assertEquals(1, w.store.countMessages(first.conversationId))
    }

    @Test
    fun `inbound and outbound to the same peer share one conversation`() = runTest {
        val w = world()
        val out = w.messages.send(listOf(peer), "first", selfAddress = self)
        val inbound = w.receive.receive(peer, "reply", "sim-2", self)!!

        assertEquals((out as SendResult.Created).message.conversationId, inbound.conversationId)
    }

    @Test
    fun `a full exchange is ordered correctly`() = runTest {
        val w = world()
        w.messages.send(listOf(peer), "1", selfAddress = self)
        w.worker().drain()
        w.receive.receive(peer, "2", "sim-a", self)
        w.messages.send(listOf(peer), "3", selfAddress = self)
        w.worker().drain()

        val conversationId = w.store.conversations(10, null).first().id
        val messages = w.store.messages(conversationId, 50, null, null)
        assertEquals(listOf("1", "2", "3"), messages.map { it.body })
        assertEquals(listOf(1L, 2L, 3L), messages.map { it.seq })
    }

    @Test
    fun `an mms with an attachment reaches the radio`() = runTest {
        val w = world()
        w.messages.send(
            listOf(peer),
            body = "look",
            attachments = listOf(Attachment("image/jpeg", "photo.jpg", bytes = ByteArray(50_000))),
            selfAddress = self,
        )
        w.worker().drain()

        val sent = w.carrier.sentMessages().single()
        assertEquals(SimulatedCarrier.SentRecord.Kind.MMS, sent.kind)
        assertEquals(50_000, sent.attachmentBytes)
    }

    @Test
    fun `a network outage retries and then succeeds`() = runTest {
        val w = world()
        w.messages.send(listOf(peer), "will retry", selfAddress = self)

        w.carrier.outage = true
        var now = 1_000L
        val worker = w.worker { now }
        assertEquals(1, worker.drain().retrying)
        assertTrue(w.carrier.sentMessages().isEmpty())

        w.carrier.outage = false
        now += 60_000
        assertEquals(1, worker.drain().sent)
        assertEquals(1, w.carrier.sentMessages().size)
    }

    @Test
    fun `an mms failure is retried then delivered`() = runTest {
        val w = world()
        w.messages.send(
            listOf(peer),
            body = null,
            attachments = listOf(Attachment("image/png", "a.png", bytes = ByteArray(1_000))),
            selfAddress = self,
        )
        w.carrier.failNextMms = true

        var now = 1_000L
        val worker = w.worker { now }
        assertEquals(1, worker.drain().retrying)

        now += 60_000
        assertEquals(1, worker.drain().sent)
        assertEquals(SimulatedCarrier.SentRecord.Kind.MMS, w.carrier.sentMessages().single().kind)
    }

    @Test
    fun `no sim means nothing is attempted and nothing is lost`() = runTest {
        val w = world()
        w.carrier.subscription = null
        val created = w.messages.send(listOf(peer), "queued", selfAddress = self) as SendResult.Created

        val report = w.worker().drain()

        assertEquals(0, report.attempted, "with no SIM the worker must not attempt")
        assertEquals(MessageStatus.QUEUED, w.store.messageById(created.message.id)?.status)
    }

    @Test
    fun `losing the sms role stops sending but keeps the queue`() = runTest {
        val w = world()
        w.carrier.hasDefaultSmsRole = false
        val created = w.messages.send(listOf(peer), "blocked", selfAddress = self) as SendResult.Created

        val report = w.worker().drain()

        assertEquals(0, report.attempted)
        assertTrue(w.carrier.sentMessages().isEmpty())
        assertEquals(MessageStatus.QUEUED, w.store.messageById(created.message.id)?.status)
    }

    @Test
    fun `a group mms addresses every recipient except us`() = runTest {
        val w = world()
        val a = "+15551110000"
        val b = "+15552220000"

        w.messages.send(
            listOf(a, b),
            body = "group",
            attachments = listOf(Attachment("image/jpeg", "g.jpg", bytes = ByteArray(1_000))),
            selfAddress = self,
        )
        w.worker().drain()

        val sent = w.carrier.sentMessages().single()
        assertEquals(setOf(a, b), sent.recipients.toSet())
        assertTrue(self !in sent.recipients, "we must not send to ourselves")
    }

    @Test
    fun `an oversized mms is refused before the carrier sees it`() = runTest {
        val w = world(limits = CarrierLimits.AOSP_DEFAULTS) // 300 KiB
        w.messages.send(
            listOf(peer),
            body = null,
            attachments = listOf(Attachment("image/jpeg", "big.jpg", bytes = ByteArray(300 * 1024))),
            selfAddress = self,
        )

        val report = w.worker().drain()

        assertEquals(1, report.failed)
        assertTrue(w.carrier.sentMessages().isEmpty(), "the carrier must never see it")
    }

    @Test
    fun `inbound increments unread and outbound does not`() = runTest {
        val w = world()
        w.receive.receive(peer, "one", "sim-x", self)
        w.receive.receive(peer, "two", "sim-y", self)
        w.messages.send(listOf(peer), "three", selfAddress = self)
        w.worker().drain()

        assertEquals(2, w.store.conversations(10, null).first().unreadCount)
    }

    @Test
    fun `every send is recorded in order`() = runTest {
        val w = world()
        w.messages.send(listOf(peer), "a", selfAddress = self)
        w.messages.send(listOf(peer), "b", selfAddress = self)
        w.worker().drain()

        assertEquals(listOf("a", "b"), w.carrier.sentMessages().map { it.body })
        w.carrier.clearSent()
        assertTrue(w.carrier.sentMessages().isEmpty())
    }
}
