package dev.roost.domain

import dev.roost.data.InMemoryStore
import dev.roost.telephony.FakeTelephonyGateway
import kotlin.test.Test
import kotlinx.coroutines.test.runTest
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SendWorkerTest {

    private val self = "+15550000001"
    private val peer = "+15551230000"

    private fun fixture(): Triple<InMemoryStore, FakeTelephonyGateway, MessageService> {
        val store = InMemoryStore()
        val gateway = FakeTelephonyGateway(subscription = Subscription(1, self))
        val service = MessageService(store, InMemoryAttachmentStorage(), clock = { 1_000L })
        return Triple(store, gateway, service)
    }

    @Test
    fun `queued message is sent and marked SENT`() = runTest {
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
    fun `self is never a recipient`() = runTest {
        val (store, gateway, service) = fixture()
        service.send(listOf(peer), "hi", selfAddress = self)
        SendWorker(store, gateway, clock = { 2_000L }).drain()
        val recipients = gateway.sentSms.single().recipients
        assertTrue(recipients.none { PhoneNumber.digits(it) == PhoneNumber.digits(self) })
    }

    @Test
    fun `nothing is sent without the SMS role`() = runTest {
        val (store, gateway, service) = fixture()
        gateway.hasDefaultSmsRole = false
        service.send(listOf(peer), "hi", selfAddress = self)

        val report = SendWorker(store, gateway, clock = { 2_000L }).drain()

        assertEquals(0, report.attempted)
        assertTrue(gateway.sentSms.isEmpty())
    }

    @Test
    fun `nothing is sent without a subscription`() = runTest {
        val (store, gateway, service) = fixture()
        gateway.subscription = null
        service.send(listOf(peer), "hi", selfAddress = self)

        val report = SendWorker(store, gateway, clock = { 2_000L }).drain()

        assertEquals(0, report.attempted)
        assertTrue(gateway.sentSms.isEmpty())
    }

    @Test
    fun `permanent failure marks FAILED and is not retried`() = runTest {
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
    fun `retryable failure requeues with backoff and does not retry immediately`() = runTest {
        val (store, gateway, service) = fixture()
        val created = assertIs<SendResult.Created>(service.send(listOf(peer), "hi", selfAddress = self))
        gateway.resultByMessageId[created.message.id] =
            TelephonyResult.Failure("MMS_ERROR_RETRY", retryable = true)

        var now = 10_000L
        val worker = SendWorker(store, gateway, clock = { now })
        val first = worker.drain()

        assertEquals(1, first.retrying)
        val after = store.messageById(created.message.id)!!
        assertEquals(MessageStatus.QUEUED, after.status)
        assertEquals(1, after.attempts)
        assertTrue(after.nextAttemptAt > now, "backoff must be in the future")

        // Draining before the backoff elapses must not attempt again.
        val blocked = worker.drain()
        assertEquals(0, blocked.attempted)

        // After the backoff, with the failure cleared, it succeeds.
        gateway.resultByMessageId.clear()
        now = after.nextAttemptAt
        val second = worker.drain()
        assertEquals(1, second.sent)
        assertEquals(MessageStatus.SENT, store.messageById(created.message.id)?.status)
    }

    @Test
    fun `retryable failure eventually expires instead of looping forever`() = runTest {
        val (store, gateway, service) = fixture()
        val created = assertIs<SendResult.Created>(service.send(listOf(peer), "hi", selfAddress = self))
        gateway.resultByMessageId[created.message.id] =
            TelephonyResult.Failure("MMS_ERROR_RETRY", retryable = true)

        var now = 1_000L
        val worker = SendWorker(store, gateway, clock = { now }, maxAttempts = 3)
        repeat(5) {
            worker.drain()
            now = store.messageById(created.message.id)?.nextAttemptAt ?: now
            now += 1 // step past the backoff
        }

        val final = store.messageById(created.message.id)!!
        assertEquals(MessageStatus.EXPIRED, final.status)
        assertEquals("MMS_ERROR_RETRY", final.errorCode)
        assertEquals(2, final.attempts, "expires when the attempt budget is reached")
    }

    @Test
    fun `backoff grows exponentially and is capped`() = runTest {
        val worker = SendWorker(
            InMemoryStore(),
            FakeTelephonyGateway(),
            baseBackoffMs = 1_000L,
            maxBackoffMs = 8_000L,
        )
        assertEquals(1_000L, worker.backoffFor(1))
        assertEquals(2_000L, worker.backoffFor(2))
        assertEquals(4_000L, worker.backoffFor(3))
        assertEquals(8_000L, worker.backoffFor(4))
        assertEquals(8_000L, worker.backoffFor(50), "must not overflow or exceed the cap")
    }

    @Test
    fun `messages are sent in creation order`() = runTest {
        val (store, gateway, service) = fixture()
        var now = 1_000L
        val svc = MessageService(store, InMemoryAttachmentStorage(), clock = { now })
        svc.send(listOf(peer), "first", selfAddress = self)
        now = 2_000L
        svc.send(listOf(peer), "second", selfAddress = self)
        now = 3_000L
        svc.send(listOf(peer), "third", selfAddress = self)

        SendWorker(store, gateway, clock = { 9_000L }).drain()

        assertEquals(listOf("first", "second", "third"), gateway.sentSms.map { it.body })
    }

    @Test
    fun `mms carries attachments and recipients`() = runTest {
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
        assertEquals(1, mms.attachments.size, "the part must reach the radio")
        assertEquals("image/jpeg", mms.attachments.single().contentType)
    }

    @Test
    fun `message without a resolvable conversation is skipped not crashed`() = runTest {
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
