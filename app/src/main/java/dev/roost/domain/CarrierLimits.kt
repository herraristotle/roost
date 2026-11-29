package dev.roost.domain

/**
 * What the carrier will accept for an MMS, as resolved from the platform's
 * carrier configuration.
 *
 * These values come from the device, not from us. AOSP ships different defaults
 * per carrier (T-Mobile US and AT&T both allow 1 MiB; the AOSP fallback is
 * 300 KiB), and Samsung's own CarrierConfig app can override them again, so
 * hardcoding any number is wrong.
 *
 * [source] records *how* the limits were obtained, because "I could not read the
 * carrier config" and "the carrier says 300 KiB" are different situations and
 * must not be conflated — see [Source].
 */
data class CarrierLimits(
    /** Maximum total MMS size in bytes. */
    val maxMessageSizeBytes: Int,
    /** Maximum image dimension, if the carrier constrains it. */
    val maxImageWidth: Int? = null,
    val maxImageHeight: Int? = null,
    /** Whether the platform advertises group MMS. Necessary, not sufficient. */
    val groupMmsEnabled: Boolean,
    /** Whether MMS is enabled at all for this subscription. */
    val mmsEnabled: Boolean,
    val source: Source,
) {

    enum class Source {
        /**
         * Read from the carrier's own configuration for the active
         * subscription. Trust this.
         */
        CARRIER,

        /**
         * The carrier config could not be read (no READ_PHONE_STATE, no SIM, an
         * unsupported key) and these are AOSP's documented defaults. Usable, but
         * the UI should say so, because they may be wrong for the carrier.
         */
        FALLBACK,
    }

    val isFromCarrier: Boolean get() = source == Source.CARRIER

    /** True when [sizeBytes] fits within the carrier's limit. */
    fun fits(sizeBytes: Long): Boolean = sizeBytes <= maxMessageSizeBytes

    companion object {
        /**
         * AOSP defaults, from `CarrierConfigManager`'s static initialiser in
         * android13-release:
         *
         *   sDefaults.putInt(KEY_MMS_MAX_MESSAGE_SIZE_INT, 300 * 1024);
         *   sDefaults.putBoolean(KEY_MMS_GROUP_MMS_ENABLED_BOOL, true);
         *
         * Used only when the carrier config cannot be read, and always flagged
         * as [Source.FALLBACK] so callers can tell.
         */
        val AOSP_DEFAULTS = CarrierLimits(
            maxMessageSizeBytes = 300 * 1024,
            maxImageWidth = null,
            maxImageHeight = null,
            groupMmsEnabled = true,
            mmsEnabled = true,
            source = Source.FALLBACK,
        )

        /**
         * Values observed in AOSP's bundled per-carrier configs for
         * android13-release. Both AT&T (carrierid 1187) and T-Mobile US
         * (carrierid 1) set `maxMessageSize = 1048576`, `maxImageWidth = 2592`,
         * `maxImageHeight = 1944`.
         *
         * These are *documentation of what the device will report*, not a value
         * to send with. Kept here so a reviewer can compare what a device
         * reports against what AOSP says it should.
         */
        val AT_AND_TMOBILE_US_OBSERVED = CarrierLimits(
            maxMessageSizeBytes = 1024 * 1024,
            maxImageWidth = 2592,
            maxImageHeight = 1944,
            groupMmsEnabled = true,
            mmsEnabled = true,
            source = Source.CARRIER,
        )
    }
}
