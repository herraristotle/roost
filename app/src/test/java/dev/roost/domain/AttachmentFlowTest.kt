package dev.roost.domain

import dev.roost.data.InMemoryStore
import dev.roost.telephony.FakeTelephonyGateway
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Attachments must survive the whole path: accepted by the API, written to
 * storage, recorded against the message, and handed to the radio.
 *
 * These exist because MessageService originally accepted an attachment list,
 * classified the message as MMS, and then dropped it — every MMS would have been
 * sent with no parts at all.
 */
class AttachmentFlowTest {

    private val self = "+15550000001"
    private val peer = "+15551230000"

    private class Fixture(
        val store: InMemoryStore,
        val gateway: FakeTelephonyGateway,
        val storage: InMemoryAttachmentStorage,
        val service: MessageService,
    )

    private fun fixture(): Fixture {
        val store = InMemoryStore()
        val storage = InMemoryAttachmentStorage()
        val gateway = FakeTelephonyGateway()
        return Fixture(store, gateway, storage, MessageService(store, storage) { 1_000L })
    }

    @Test
    fun `attachments are persisted against the message`() = runTest {
        val f = fixture()
        val created = assertIs<SendResult.Created>(
            f.service.send(
                listOf(peer),
                body = null,
                attachments = listOf(Attachment("image/jpeg", "a.jpg", bytes = byteArrayOf(1, 2, 3))),
                selfAddress = self,
            ),
        )

        val stored = f.store.attachmentsFor(created.message.id)
        assertEquals(1, stored.size, "the attachment must be recorded against the message")
        assertEquals("image/jpeg", stored.single().contentType)
        assertEquals(3L, stored.single().size)
        assertNotNull(stored.single().localPath)
        assertEquals(MessageKind.MMS, created.message.kind)
    }

    @Test
    fun `the radio receives the attachment`() = runTest {
        val f = fixture()
        f.service.send(
            listOf(peer),
            body = null,
            attachments = listOf(Attachment("image/jpeg", "a.jpg", bytes = byteArrayOf(1, 2, 3))),
            selfAddress = self,
        )

        SendWorker(f.store, f.gateway, clock = { 2_000L }).drain()

        assertEquals(1, f.gateway.sentMms.size)
        val request = f.gateway.sentMms.single()
        assertEquals(1, request.attachments.size, "the send request must carry the part")
        assertEquals("image/jpeg", request.attachments.single().contentType)
    }

    @Test
    fun `multiple attachments all persist`() = runTest {
        val f = fixture()
        val created = assertIs<SendResult.Created>(
            f.service.send(
                listOf(peer),
                body = "two things",
                attachments = listOf(
                    Attachment("image/jpeg", "a.jpg", bytes = byteArrayOf(1)),
                    Attachment("image/png", "b.png", bytes = byteArrayOf(2)),
                ),
                selfAddress = self,
            ),
        )
        assertEquals(2, f.store.attachmentsFor(created.message.id).size)
    }

    @Test
    fun `a replayed idempotent request does not leak stored parts`() = runTest {
        val f = fixture()
        val attachment = Attachment("image/jpeg", "a.jpg", bytes = byteArrayOf(1, 2, 3))

        assertIs<SendResult.Created>(
            f.service.send(listOf(peer), null, attachments = listOf(attachment), idempotencyKey = "k1", selfAddress = self),
        )
        val afterFirst = f.storage.count()

        assertIs<SendResult.Existing>(
            f.service.send(listOf(peer), null, attachments = listOf(attachment), idempotencyKey = "k1", selfAddress = self),
        )
        assertEquals(afterFirst, f.storage.count(), "a replay must not leave orphaned parts")
    }

    @Test
    fun `an sms carries no attachments`() = runTest {
        val f = fixture()
        val created = assertIs<SendResult.Created>(f.service.send(listOf(peer), "hi", selfAddress = self))
        assertTrue(f.store.attachmentsFor(created.message.id).isEmpty())
        assertEquals(MessageKind.SMS, created.message.kind)
    }
}
