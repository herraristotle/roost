package dev.roost.telephony

import dev.roost.domain.CarrierLimits
import dev.roost.domain.MmsRequest
import dev.roost.domain.SmsRequest
import dev.roost.domain.Subscription
import dev.roost.domain.TelephonyGateway
import dev.roost.domain.TelephonyResult

/**
 * Simulated radio. Lets the whole application run and be tested with no SIM and
 * no cost.
 *
 * Behaviour is controlled by fields so a test can express intent directly:
 * whether we hold the SMS role, whether a SIM is present, what the next send
 * returns, and whether delivery receipts are emitted.
 */
class FakeTelephonyGateway(
    var hasDefaultSmsRole: Boolean = true,
    var subscription: Subscription? = Subscription(1, "+15550000001"),
) : TelephonyGateway {

    /** Everything the domain asked to send, in order. */
    val sentSms = mutableListOf<SmsRequest>()
    val sentMms = mutableListOf<MmsRequest>()

    /** Result returned by the next send. Set to a Failure to simulate errors. */
    var nextResult: TelephonyResult = TelephonyResult.Success

    /** Optional per-message-id result, taking precedence over [nextResult]. */
    val resultByMessageId = mutableMapOf<String, TelephonyResult>()

    /**
     * Limits reported to the domain. Defaults to the AOSP fallback so tests that
     * do not care about sizing behave as if no carrier config were available.
     */
    var limits: CarrierLimits = CarrierLimits.AOSP_DEFAULTS

    override fun carrierLimits(subscriptionId: Int): CarrierLimits = limits

    override fun isDefaultSmsApp(): Boolean = hasDefaultSmsRole

    override fun activeSubscription(): Subscription? = subscription

    override fun sendSms(request: SmsRequest): TelephonyResult {
        val result = resultByMessageId[request.messageId] ?: nextResult
        if (result is TelephonyResult.Success) sentSms += request
        return result
    }

    override fun sendMms(request: MmsRequest): TelephonyResult {
        val result = resultByMessageId[request.messageId] ?: nextResult
        if (result is TelephonyResult.Success) sentMms += request
        return result
    }

    fun reset() {
        sentSms.clear()
        sentMms.clear()
        nextResult = TelephonyResult.Success
        resultByMessageId.clear()
    }
}
