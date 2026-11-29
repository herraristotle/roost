package dev.roost.domain

import dev.roost.data.InMemoryStore
import dev.roost.telephony.FakeTelephonyGateway
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The carrier would reject an oversized MMS with a generic error. These tests
 * pin the behaviour that turns that into a specific, local, explainable failure
 * — and that the radio is never touched.
 */
class SendWorkerSizingTest {

    private val self = "+15550000001"
    private val peer = "+15551230000"

    private fun limits(bytes: Int, mms: Boolean = true) = CarrierLimits(
        maxMessageSizeBytes = bytes,
        groupMmsEnabled = true,
        mmsEnabled = mms,
        source = CarrierLimits.Source.CARRIER,
    )

    private class Fixture(val store: InMemoryStore, val gateway: FakeTelephonyGateway, val service: MessageService)

    private fun fixture(limits: CarrierLimits = limits(1024 * 1024)): Fixture {
        val store = InMemoryStore()
        val gateway = FakeTelephonyGateway().apply { this.limits = limits }
        return Fixture(store, gateway, MessageService(store, InMemoryAttachmentStorage()) { 1_000L })
    }

    @Test
    fun `an oversized MMS fails locally without reaching the radio`() = runTest {
        val f = fixture(limits(300 * 1024))
        // 300 KiB of raw bytes expands past a 300 KiB limit once base64 encoded.
        val created = assertIs<SendResult.Created>(
            f.service.send(
                listOf(peer),
                body = null,
                attachments = listOf(Attachment("image/jpeg", "big.jpg", bytes = ByteArray(300 * 1024))),
                selfAddress = self,
            ),
        )

        val report = SendWorker(f.store, f.gateway, clock = { 2_000L }).drain()

        assertEquals(1, report.failed)
        assertEquals(0, report.sent)
        assertTrue(f.gateway.sentMms.isEmpty(), "the radio must never see an oversized MMS")

        val stored = f.store.messageById(created.message.id)!!
        assertEquals(MessageStatus.FAILED, stored.status)
        assertEquals("MMS_TOO_LARGE", stored.errorCode)
    }

    @Test
    fun `a small MMS still sends`() = runTest {
        val f = fixture(limits(1024 * 1024))
        f.service.send(
            listOf(peer),
            body = null,
            attachments = listOf(Attachment("image/jpeg", "small.jpg", bytes = ByteArray(100_000))),
            selfAddress = self,
        )

        val report = SendWorker(f.store, f.gateway, clock = { 2_000L }).drain()

        assertEquals(1, report.sent)
        assertEquals(1, f.gateway.sentMms.size)
    }

    @Test
    fun `mms disabled fails with a specific code`() = runTest {
        val f = fixture(limits(1024 * 1024, mms = false))
        val created = assertIs<SendResult.Created>(
            f.service.send(
                listOf(peer),
                body = null,
                attachments = listOf(Attachment("image/jpeg", "a.jpg", bytes = ByteArray(1_000))),
                selfAddress = self,
            ),
        )

        SendWorker(f.store, f.gateway, clock = { 2_000L }).drain()

        assertEquals("MMS_DISABLED", f.store.messageById(created.message.id)?.errorCode)
        assertTrue(f.gateway.sentMms.isEmpty())
    }

    @Test
    fun `sms is not subject to mms sizing`() = runTest {
        val f = fixture(limits(1, mms = false))
        f.service.send(listOf(peer), "a plain text message", selfAddress = self)

        val report = SendWorker(f.store, f.gateway, clock = { 2_000L }).drain()

        assertEquals(1, report.sent)
        assertEquals(1, f.gateway.sentSms.size)
    }

    @Test
    fun `omitted parts are not counted against the limit`() = runTest {
        // A received MMS may have parts that were never downloaded; they must not
        // inflate the estimate when the message is forwarded.
        val f = fixture(limits(300 * 1024))
        val created = assertIs<SendResult.Created>(
            f.service.send(
                listOf(peer),
                body = "fwd",
                attachments = listOf(Attachment("image/jpeg", "a.jpg", bytes = ByteArray(1_000))),
                selfAddress = self,
            ),
        )
        f.store.insertAttachment(
            StoredAttachment(
                id = Ulid.generate(),
                messageId = created.message.id,
                contentType = "video/mp4",
                name = "huge.mp4",
                size = 50L * 1024 * 1024,
                sha256 = "x",
                localPath = null,
                omitted = true,
            ),
        )

        val report = SendWorker(f.store, f.gateway, clock = { 2_000L }).drain()
        assertEquals(1, report.sent, "an omitted part must not block the send")
    }
}
