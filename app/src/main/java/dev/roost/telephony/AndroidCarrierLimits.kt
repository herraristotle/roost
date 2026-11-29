package dev.roost.telephony

import android.content.Context
import android.os.PersistableBundle
import android.telephony.CarrierConfigManager
import android.telephony.SubscriptionManager
import dev.roost.domain.CarrierLimits

/**
 * Reads MMS limits from the platform's carrier configuration.
 *
 * Two AOSP facts drive the design, both verified in android13-release:
 *
 * 1. `CarrierConfigManager.getConfigForSubId` is annotated
 *    `@RequiresPermission(READ_PHONE_STATE)`, and the server side
 *    (`CarrierConfigLoader.getConfigForSubIdWithFeature`) returns an **empty
 *    PersistableBundle** — not an exception — when the check fails. A caller
 *    that treats missing keys as zero would compute a zero-byte limit and
 *    reject every MMS. Hence [read] distinguishes absent from present.
 *
 * 2. The per-carrier assets use legacy key names (`maxMessageSize`) which are
 *    the *values* of the `KEY_MMS_*` constants. Using the constants is correct
 *    and avoids depending on the literal strings.
 *
 * The reader never throws and never invents a limit: on any failure it returns
 * [CarrierLimits.AOSP_DEFAULTS], clearly flagged as a fallback.
 */
class AndroidCarrierLimits(private val context: Context) {

    fun read(subscriptionId: Int = SubscriptionManager.getDefaultSubscriptionId()): CarrierLimits {
        val bundle = configFor(subscriptionId) ?: return CarrierLimits.AOSP_DEFAULTS

        // An empty bundle is what the platform returns when READ_PHONE_STATE is
        // missing. Treat it as unreadable rather than as "carrier says nothing".
        if (bundle.isEmpty) return CarrierLimits.AOSP_DEFAULTS

        val maxSize = bundle.positiveInt(CarrierConfigManager.KEY_MMS_MAX_MESSAGE_SIZE_INT)
            ?: return CarrierLimits.AOSP_DEFAULTS

        return CarrierLimits(
            maxMessageSizeBytes = maxSize,
            maxImageWidth = bundle.positiveInt(CarrierConfigManager.KEY_MMS_MAX_IMAGE_WIDTH_INT),
            maxImageHeight = bundle.positiveInt(CarrierConfigManager.KEY_MMS_MAX_IMAGE_HEIGHT_INT),
            // Absent group-MMS key means the AOSP default, which is true.
            groupMmsEnabled = bundle.booleanOr(
                CarrierConfigManager.KEY_MMS_GROUP_MMS_ENABLED_BOOL,
                default = true,
            ),
            mmsEnabled = bundle.booleanOr(
                CarrierConfigManager.KEY_MMS_MMS_ENABLED_BOOL,
                default = true,
            ),
            source = CarrierLimits.Source.CARRIER,
        )
    }

    private fun configFor(subscriptionId: Int): PersistableBundle? = try {
        val manager = context.getSystemService(CarrierConfigManager::class.java)
        manager?.getConfigForSubId(subscriptionId)
    } catch (e: SecurityException) {
        // READ_PHONE_STATE absent or revoked between the check and the call.
        null
    } catch (e: RuntimeException) {
        // Telephony service unavailable (e.g. during shutdown). Not fatal: the
        // caller falls back and flags it.
        null
    }
}

/**
 * Returns the value only if the key is present *and* positive. A present zero or
 * negative value is meaningless for a size limit and is treated as absent, so a
 * malformed config cannot produce a zero-byte limit.
 */
private fun PersistableBundle.positiveInt(key: String): Int? {
    if (!containsKey(key)) return null
    val value = getInt(key, -1)
    return value.takeIf { it > 0 }
}

private fun PersistableBundle.booleanOr(key: String, default: Boolean): Boolean =
    if (containsKey(key)) getBoolean(key, default) else default
