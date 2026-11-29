package dev.roost.simulation

import dev.roost.domain.CarrierLimits
import dev.roost.domain.MmsRequest
import dev.roost.domain.SmsRequest
import dev.roost.domain.Subscription
import dev.roost.domain.TelephonyGateway
import dev.roost.domain.TelephonyResult
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * A complete simulated carrier.
 *
 * This is not a test double: it is the device the app runs against when no SIM
 * is present, so the entire product — send, receive, receipts, group MMS,
 * failures — can be exercised end to end without touching a radio. That matters
 * because the alternative is testing against real phone numbers, which costs
 * money and cannot be done without explicit consent.
 *
 * Behaviours are configurable so failure paths are reachable on purpose:
 * [outage], [latencyMs], [failNextMms], and per-recipient delivery behaviour.
 */
class SimulatedCarrier(
    var subscription: Subscription? = Subscription(1, "+15550000001"),
    var hasDefaultSmsRole: Boolean = true,
    var limits: CarrierLimits = CarrierLimits.AOSP_DEFAULTS,
) : TelephonyGateway {

    /** A message the simulated network delivered to us. */
    data class Inbound(
        val sender: String,
        val body: String?,
        val subject: String? = null,
        val providerId: String,
        val receivedAt: Long,
        val isGroup: Boolean = false,
    )

    /** A receipt the simulated network emitted for a message we sent. */
    data class Receipt(val messageId: String, val delivered: Boolean, val errorCode: String? = null)

    /** A record of everything sent, for assertions and for the UI's debug view. */
    data class SentRecord(
        val messageId: String,
        val recipients: List<String>,
        val body: String?,
        val kind: Kind,
        val attachmentBytes: Int,
        val at: Long,
    ) {
        enum class Kind { SMS, MMS }
    }

    // The gateway interface is synchronous, so this cannot use a coroutine
    // mutex. A synchronized list is correct here and keeps the record call
    // non-suspending.
    private val sent = java.util.Collections.synchronizedList(mutableListOf<SentRecord>())

    private val inboundFlow = MutableSharedFlow<Inbound>(extraBufferCapacity = 64)
    private val receiptFlow = MutableSharedFlow<Receipt>(extraBufferCapacity = 64)

    /** Inbound messages as they "arrive". Collected by the receive pipeline. */
    val inbound: SharedFlow<Inbound> = inboundFlow

    /** Delivery/sent receipts. Collected by the status pipeline. */
    val receipts: SharedFlow<Receipt> = receiptFlow

    /** When true every send fails with a retryable network error. */
    var outage: Boolean = false

    /** Simulated radio latency, applied on a background dispatcher by callers. */
    var latencyMs: Long = 0

    /** Fail the next MMS only, to exercise the retry path. */
    var failNextMms: Boolean = false

    /** Every accepted send, in order. */
    suspend fun sentMessages(): List<SentRecord> = synchronized(sent) { sent.toList() }

    suspend fun clearSent() = synchronized(sent) { sent.clear() }

    // --- TelephonyGateway ----------------------------------------------------

    override fun isDefaultSmsApp(): Boolean = hasDefaultSmsRole

    override fun activeSubscription(): Subscription? = subscription

    override fun carrierLimits(subscriptionId: Int): CarrierLimits = limits

    override fun sendSms(request: SmsRequest): TelephonyResult {
        if (outage) {
            return TelephonyResult.Failure("SIMULATED_NO_SERVICE", "network unavailable", retryable = true)
        }
        if (subscription == null) {
            return TelephonyResult.Failure("SIMULATED_NO_SIM", "no subscription", retryable = false)
        }
        record(
            SentRecord(
                messageId = request.messageId,
                recipients = request.recipients,
                body = request.body,
                kind = SentRecord.Kind.SMS,
                attachmentBytes = 0,
                at = System.currentTimeMillis(),
            ),
        )
        // The simulated network always accepts; delivery arrives via [deliver].
        return TelephonyResult.Success
    }

    override fun sendMms(request: MmsRequest): TelephonyResult {
        if (outage) {
            return TelephonyResult.Failure("SIMULATED_NO_SERVICE", "network unavailable", retryable = true)
        }
        if (subscription == null) {
            return TelephonyResult.Failure("SIMULATED_NO_SIM", "no subscription", retryable = false)
        }
        if (failNextMms) {
            failNextMms = false
            return TelephonyResult.Failure("SIMULATED_MMS_RETRY", "transient MMSC error", retryable = true)
        }
        record(
            SentRecord(
                messageId = request.messageId,
                recipients = request.recipients,
                body = request.body,
                kind = SentRecord.Kind.MMS,
                attachmentBytes = request.attachments.sumOf { it.sizeOrZero() },
                at = System.currentTimeMillis(),
            ),
        )
        return TelephonyResult.Success
    }

    // --- simulation controls -------------------------------------------------

    /** Simulates a message arriving from the network. */
    suspend fun deliverInbound(
        sender: String,
        body: String?,
        providerId: String = "sim-${System.nanoTime()}",
        subject: String? = null,
        isGroup: Boolean = false,
    ) {
        inboundFlow.emit(
            Inbound(
                sender = sender,
                body = body,
                subject = subject,
                providerId = providerId,
                receivedAt = System.currentTimeMillis(),
                isGroup = isGroup,
            ),
        )
    }

    /** Simulates a delivery receipt for a message we sent. */
    suspend fun deliverReceipt(messageId: String, delivered: Boolean, errorCode: String? = null) {
        receiptFlow.emit(Receipt(messageId, delivered, errorCode))
    }

    private fun record(r: SentRecord) {
        sent += r
    }

    private fun dev.roost.domain.Attachment.sizeOrZero(): Int =
        bytes?.size ?: path?.let { java.io.File(it).length().toInt() } ?: 0
}
