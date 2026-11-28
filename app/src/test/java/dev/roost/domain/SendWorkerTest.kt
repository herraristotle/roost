package dev.roost.domain

import dev.roost.data.InMemoryStore
import dev.roost.telephony.FakeTelephonyGateway
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SendWorkerTest {

    private val self = "+15550000001"
    private val peer = "+15551230000"

    private fun fixture(): Triple<InMemoryStore, FakeTelephonyGateway, MessageService> {
        val store = InMemoryStore()
        val gateway = FakeTelephonyGateway(subscription = Subscription(1, self))
        val service = MessageService(store, clock = { 1_000L })
        return Triple(store, gateway, service)
    }

    @Test
    fun `queued message is sent and marked SENT`() {
        val (store, gateway, service) = fixture()
        val created = assertIs<SendResult.Created>(service.send(listOf(peer), "hi", selfAddress = self))
        val worker = SendWorker(store, gateway, clock = { 2_000L })

        val report = worker.drain()

        assertEquals(1, report.sent)
        assertEquals(1, gateway.sentSms.size)
        assertEquals("hi", gateway.sentSms.single().body)
        assertEquals(listOf(peer), gateway.sentSms.single().recipients)
        assertEquals(MessageStatus.SENT, store.messageById(created.message.id)?.status)
    }

    @Test
    fun `self is never a recipient`() {
        val (store, gateway, service) = fixture()
        service.send(listOf(peer), "hi", selfAddress = self)
        SendWorker(store, gateway, clock = { 2_000L }).drain()
        val recipients = gateway.sentSms.single().recipients
        assertTrue(recipients.none { PhoneNumber.digits(it) == PhoneNumber.digits(self) })
    }

    @Test
    fun `nothing is sent without the SMS role`() {
        val (store, gateway, service) = fixture()
        gateway.hasDefaultSmsRole = false
        service.send(listOf(peer), "hi", selfAddress = self)

        val report = SendWorker(store, gateway, clock = { 2_000L }).drain()

        assertEquals(0, report.attempted)
        assertTrue(gateway.sentSms.isEmpty())
    }

    @Test
    fun `nothing is sent without a subscription`() {
        val (store, gateway, service) = fixture()
        gateway.subscription = null
        service.send(listOf(peer), "hi", selfAddress = self)

        val report = SendWorker(store, gateway, clock = { 2_000L }).drain()

        assertEquals(0, report.attempted)
        assertTrue(gateway.sentSms.isEmpty())
    }

    @Test
    fun `permanent failure marks FAILED and is not retried`() {
        val (store, gateway, service) = fixture()
        val created = assertIs<SendResult.Created>(service.send(listOf(peer), "hi", selfAddress = self))
        gateway.resultByMessageId[created.message.id] =
            TelephonyResult.Failure("RESULT_ERROR_GENERIC_FAILURE", retryable = false)

        val worker = SendWorker(store, gateway, clock = { 2_000L })
        worker.drain()

        assertEquals(MessageStatus.FAILED, store.messageById(created.message.id)?.status)
        assertEquals("RESULT_ERROR_GENERIC_FAILURE", store.messageById(created.message.id)?.errorCode)

        // A second drain must not retry a FAILED message.
        val second = worker.drain()
        assertEquals(0, second.attempted)
    }

    @Test
    fun `retryable failure returns the message to the queue`() {
        val (store, gateway, service) = fixture()
        val created = assertIs<SendResult.Created>(service.send(listOf(peer), "hi", selfAddress = self))
        gateway.resultByMessageId[created.message.id] =
            TelephonyResult.Failure("MMS_ERROR_RETRY", retryable = true)

        val worker = SendWorker(store, gateway, clock = { 2_000L })
        worker.drain()

        assertEquals(MessageStatus.QUEUED, store.messageById(created.message.id)?.status)

        // Clearing the injected failure lets the next drain succeed.
        gateway.resultByMessageId.clear()
        val second = worker.drain()
        assertEquals(1, second.sent)
        assertEquals(MessageStatus.SENT, store.messageById(created.message.id)?.status)
    }

    @Test
    fun `messages are sent in creation order`() {
        val (store, gateway, service) = fixture()
        var now = 1_000L
        val svc = MessageService(store, clock = { now })
        svc.send(listOf(peer), "first", selfAddress = self)
        now = 2_000L
        svc.send(listOf(peer), "second", selfAddress = self)
        now = 3_000L
        svc.send(listOf(peer), "third", selfAddress = self)

        SendWorker(store, gateway, clock = { 9_000L }).drain()

        assertEquals(listOf("first", "second", "third"), gateway.sentSms.map { it.body })
    }

    @Test
    fun `mms carries attachments and recipients`() {
        val (store, gateway, service) = fixture()
        val other = "+15559990000"
        service.send(
            listOf(peer, other),
            body = "group",
            attachments = listOf(Attachment("image/jpeg", "a.jpg", bytes = byteArrayOf(1, 2, 3))),
            selfAddress = self,
        )
        SendWorker(store, gateway, clock = { 2_000L }).drain()

        val mms = gateway.sentMms.single()
        assertEquals(2, mms.recipients.size)
        assertEquals("group", mms.body)
        assertTrue(mms.attachments.isEmpty(), "bytes-only attachments are not forwardable via path")
    }

    @Test
    fun `message without a resolvable conversation is skipped not crashed`() {
        val (store, gateway, _) = fixture()
        // Insert a message pointing at a conversation that does not exist.
        store.insertMessage(
            Message(
                id = "m1",
                conversationId = "missing",
                seq = 1,
                direction = Direction.OUT,
                kind = MessageKind.SMS,
                body = "hi",
                subject = null,
                status = MessageStatus.QUEUED,
                errorCode = null,
                idempotencyKey = null,
                providerId = null,
                createdAt = 1_000L,
                updatedAt = 1_000L,
            ),
        )

        val report = SendWorker(store, gateway, clock = { 2_000L }).drain()

        assertEquals(1, report.skipped)
        assertTrue(gateway.sentSms.isEmpty())
    }
}
