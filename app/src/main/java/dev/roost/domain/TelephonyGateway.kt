package dev.roost.domain

/** Result of a telephony operation. Never throws for expected failures. */
sealed interface TelephonyResult {
    data object Success : TelephonyResult

    /**
     * @param code a stable identifier we map to a user-facing message, e.g.
     *   "MMS_ERROR_INVALID_APN", "RESULT_ERROR_NO_SERVICE".
     * @param detail optional carrier text, never shown raw to the user.
     * @param retryable whether the queue should retry with backoff.
     */
    data class Failure(
        val code: String,
        val detail: String? = null,
        val retryable: Boolean = false,
    ) : TelephonyResult
}

/**
 * Everything the domain needs from the radio.
 *
 * The real implementation talks to SmsManager and the MMS stack. The fake
 * implementation simulates both, so the entire application can run and be tested
 * without a SIM. Nothing above this interface knows which one it has.
 */
interface TelephonyGateway {
    /** True when the app currently holds the SMS role. */
    fun isDefaultSmsApp(): Boolean

    /** The single active subscription, or null when no SIM is present. */
    fun activeSubscription(): Subscription?

    /** Sends a text message, splitting into parts as needed. */
    fun sendSms(request: SmsRequest): TelephonyResult

    /** Sends a multimedia message. */
    fun sendMms(request: MmsRequest): TelephonyResult

    /**
     * The active subscription's MMS limits. Read per send rather than cached at
     * startup: the SIM can be swapped and the carrier config can be updated
     * while the app runs.
     */
    fun carrierLimits(subscriptionId: Int): CarrierLimits
}

data class Subscription(val subscriptionId: Int, val phoneNumber: String?)

data class SmsRequest(
    val messageId: String,
    val recipients: List<String>,
    val body: String,
    val subscriptionId: Int,
    val withDeliveryReport: Boolean = true,
)

data class MmsRequest(
    val messageId: String,
    val recipients: List<String>,
    val subject: String?,
    val body: String?,
    val attachments: List<Attachment>,
    val subscriptionId: Int,
)
