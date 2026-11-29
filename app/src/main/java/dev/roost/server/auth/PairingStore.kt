package dev.roost.server.auth

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Pairing codes and registered devices.
 *
 * The security properties that matter (docs/02-design.md, Pairing):
 *
 * - A code is **single use**. Consuming it removes it, so a replayed claim fails.
 * - A code **expires**. Five minutes, enforced against an injected clock.
 * - A code is **high entropy**. 128 bits from SecureRandom, so guessing is not a
 *   threat model even though the code is short-lived.
 * - Claiming is not enough to gain access: the user must approve on the phone.
 *   This class models that as two states — PENDING then APPROVED — because a
 *   shoulder-surfed QR must not grant access by itself.
 * - Only the **hash** of a device's public key is stored where possible; the
 *   public key itself is not a secret, but binding the credential to the key
 *   fingerprint means a swapped key cannot impersonate the device.
 *
 * In-memory and injected-clock so the whole flow is unit-testable. The production
 * implementation persists the same model in Room.
 */
class PairingStore(
    private val clock: () -> Long = System::currentTimeMillis,
    private val codeTtlMs: Long = 5 * 60 * 1000,
    private val random: SecureRandom = SecureRandom(),
) {

    data class PairingCode(
        val code: String,
        val expiresAt: Long,
        /** Set once a client claims it; until then the code is unclaimed. */
        val claimedBy: String? = null,
    )

    data class Device(
        val id: String,
        val name: String,
        /** Base64 SHA-256 of the client's P-256 public key. */
        val keyFingerprint: String,
        /** The public key itself, needed to verify signatures. Not secret. */
        val publicKey: String,
        val approvedAt: Long,
        val revokedAt: Long? = null,
    ) {
        val isActive: Boolean get() = revokedAt == null
    }

    sealed interface ClaimResult {
        /** The code is valid; the device is registered but not yet approved. */
        data class Pending(val deviceId: String) : ClaimResult

        data class Rejected(val code: String, val detail: String) : ClaimResult
    }

    sealed interface ApprovalResult {
        data class Approved(val device: Device) : ApprovalResult
        data class Rejected(val code: String, val detail: String) : ApprovalResult
    }

    private val codes = mutableMapOf<String, PairingCode>()
    private val devices = mutableMapOf<String, Device>()

    /** Generates a fresh one-time code. Shown as a QR, valid for [codeTtlMs]. */
    fun issueCode(now: Long = clock()): PairingCode {
        sweep(now)
        val bytes = ByteArray(16).also { random.nextBytes(it) }
        val code = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val entry = PairingCode(code = code, expiresAt = now + codeTtlMs)
        codes[code] = entry
        return entry
    }

    /**
     * A client presents a code and its identity. The device is registered as
     * pending; no token may be issued until [approve] is called.
     */
    fun claim(
        code: String,
        deviceName: String,
        publicKey: String,
        now: Long = clock(),
    ): ClaimResult {
        val entry = codes[code]
            ?: return ClaimResult.Rejected("invalid_code", "pairing code is not valid")
        if (entry.expiresAt <= now) {
            codes.remove(code)
            return ClaimResult.Rejected("expired_code", "pairing code has expired")
        }
        if (entry.claimedBy != null) {
            // Single use: a second claim on the same code is refused rather than
            // silently overwriting the first device.
            return ClaimResult.Rejected("code_already_used", "pairing code has already been used")
        }
        if (deviceName.isBlank()) {
            return ClaimResult.Rejected("invalid_device_name", "device name is required")
        }

        val id = "dev_" + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(ByteArray(12).also { random.nextBytes(it) })
        val device = Device(
            id = id,
            name = deviceName.trim().take(64),
            keyFingerprint = fingerprint(publicKey),
            publicKey = publicKey,
            approvedAt = 0, // not approved yet
        )
        devices[id] = device
        codes[code] = entry.copy(claimedBy = id)
        return ClaimResult.Pending(id)
    }

    /**
     * The user approves a pending device on the phone. Until this happens the
     * device cannot authenticate, so the QR alone is insufficient.
     */
    fun approve(deviceId: String, now: Long = clock()): ApprovalResult {
        val device = devices[deviceId]
            ?: return ApprovalResult.Rejected("unknown_device", "no such pending device")
        if (device.approvedAt != 0L) {
            return ApprovalResult.Rejected("already_approved", "device is already approved")
        }
        // A pending device's code is spent once approved: no re-use of that QR.
        codes.entries.removeAll { it.value.claimedBy == deviceId }
        val approved = device.copy(approvedAt = now)
        devices[deviceId] = approved
        return ApprovalResult.Approved(approved)
    }

    fun reject(deviceId: String): Boolean {
        val removed = devices.remove(deviceId) != null
        codes.entries.removeAll { it.value.claimedBy == deviceId }
        return removed
    }

    /** Revokes a paired device. Tokens bound to it must stop working. */
    fun revoke(deviceId: String, now: Long = clock()): Boolean {
        val device = devices[deviceId] ?: return false
        devices[deviceId] = device.copy(revokedAt = now)
        return true
    }

    fun device(deviceId: String): Device? = devices[deviceId]

    fun activeDevices(): List<Device> = devices.values.filter { it.isActive && it.approvedAt != 0L }

    /** True only for an approved, unrevoked device whose key matches. */
    fun isAuthentic(deviceId: String, publicKey: String): Boolean {
        val device = devices[deviceId] ?: return false
        return device.isActive &&
            device.approvedAt != 0L &&
            device.keyFingerprint == fingerprint(publicKey)
    }

    fun sweep(now: Long = clock()) {
        codes.entries.removeAll { it.value.expiresAt <= now }
    }

    /** Visible for tests: how many codes are outstanding. */
    fun pendingCodeCount(): Int = codes.size

    companion object {
        /** SHA-256 of the key, base64. Stable identity for a public key. */
        fun fingerprint(publicKey: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(publicKey.toByteArray(Charsets.UTF_8))
            return Base64.getEncoder().encodeToString(digest)
        }
    }
}
