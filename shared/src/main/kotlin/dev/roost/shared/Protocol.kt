package dev.roost.shared

import kotlinx.serialization.Serializable

/** Version of the wire protocol. Bumped on breaking changes. */
const val API_VERSION: Int = 1

@Serializable
data class DeviceStatus(
    val isDefaultSmsApp: Boolean,
    val hasActiveSubscription: Boolean,
    val batteryOptimizationIgnored: Boolean,
    val serverRunning: Boolean,
    val appVersion: String,
)

@Serializable
data class Problem(
    val type: String,
    val title: String,
    val status: Int,
    val detail: String? = null,
    val code: String? = null,
)
