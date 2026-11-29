package dev.roost.server.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PairingStoreTest {

    private var now = 1_000_000L
    private fun store() = PairingStore({ now })

    private val key = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE-example-key"

    @Test
    fun `a code is issued with the expected lifetime`() {
        val s = store()
        val code = s.issueCode()
        assertEquals(now + 5 * 60 * 1000, code.expiresAt)
        assertTrue(code.code.isNotBlank())
    }

    @Test
    fun `codes have 128 bits of entropy`() {
        val s = store()
        // 16 bytes base64url without padding is 22 characters.
        assertEquals(22, s.issueCode().code.length)
        val distinct = (1..200).map { s.issueCode().code }.toSet()
        assertEquals(200, distinct.size)
    }

    @Test
    fun `claiming registers a pending device, not an approved one`() {
        val s = store()
        val code = s.issueCode()
        val claim = assertIs<PairingStore.ClaimResult.Pending>(s.claim(code.code, "Laptop", key))
        val device = s.device(claim.deviceId)!!
        assertEquals(0L, device.approvedAt, "a claimed device must not be approved yet")
        assertTrue(s.activeDevices().isEmpty(), "an unapproved device is not active")
    }

    @Test
    fun `an unapproved device cannot authenticate`() {
        val s = store()
        val code = s.issueCode()
        val claim = assertIs<PairingStore.ClaimResult.Pending>(s.claim(code.code, "Laptop", key))
        assertTrue(!s.isAuthentic(claim.deviceId, key), "approval is required")
    }

    @Test
    fun `approval activates the device`() {
        val s = store()
        val code = s.issueCode()
        val claim = assertIs<PairingStore.ClaimResult.Pending>(s.claim(code.code, "Laptop", key))
        val approved = assertIs<PairingStore.ApprovalResult.Approved>(s.approve(claim.deviceId))
        assertEquals(now, approved.device.approvedAt)
        assertTrue(s.isAuthentic(claim.deviceId, key))
        assertEquals(1, s.activeDevices().size)
    }

    @Test
    fun `a code is single use`() {
        val s = store()
        val code = s.issueCode()
        assertIs<PairingStore.ClaimResult.Pending>(s.claim(code.code, "Laptop", key))
        val second = assertIs<PairingStore.ClaimResult.Rejected>(s.claim(code.code, "Other", key))
        assertEquals("code_already_used", second.code)
    }

    @Test
    fun `an expired code is refused and removed`() {
        val s = store()
        val code = s.issueCode()
        now += 5 * 60 * 1000
        val result = assertIs<PairingStore.ClaimResult.Rejected>(s.claim(code.code, "Laptop", key))
        assertEquals("expired_code", result.code)
        assertEquals(0, s.pendingCodeCount(), "an expired code must not linger")
    }

    @Test
    fun `an unknown code is refused`() {
        val s = store()
        val result = assertIs<PairingStore.ClaimResult.Rejected>(s.claim("nope", "Laptop", key))
        assertEquals("invalid_code", result.code)
    }

    @Test
    fun `approving consumes the code so the QR cannot be reused`() {
        val s = store()
        val code = s.issueCode()
        val claim = assertIs<PairingStore.ClaimResult.Pending>(s.claim(code.code, "Laptop", key))
        s.approve(claim.deviceId)
        assertEquals(0, s.pendingCodeCount())
    }

    @Test
    fun `a device with a different key is not authentic`() {
        val s = store()
        val code = s.issueCode()
        val claim = assertIs<PairingStore.ClaimResult.Pending>(s.claim(code.code, "Laptop", key))
        s.approve(claim.deviceId)
        assertTrue(!s.isAuthentic(claim.deviceId, "different-key"), "key substitution must fail")
    }

    @Test
    fun `revocation stops authentication`() {
        val s = store()
        val code = s.issueCode()
        val claim = assertIs<PairingStore.ClaimResult.Pending>(s.claim(code.code, "Laptop", key))
        s.approve(claim.deviceId)
        assertTrue(s.revoke(claim.deviceId))
        assertTrue(!s.isAuthentic(claim.deviceId, key))
        assertTrue(s.activeDevices().isEmpty())
    }

    @Test
    fun `rejecting a pending device removes it`() {
        val s = store()
        val code = s.issueCode()
        val claim = assertIs<PairingStore.ClaimResult.Pending>(s.claim(code.code, "Laptop", key))
        assertTrue(s.reject(claim.deviceId))
        assertTrue(s.device(claim.deviceId) == null)
    }

    @Test
    fun `an empty device name is refused`() {
        val s = store()
        val code = s.issueCode()
        assertIs<PairingStore.ClaimResult.Rejected>(s.claim(code.code, "   ", key))
    }

    @Test
    fun `two codes produce two different devices`() {
        val s = store()
        val c1 = s.issueCode()
        val c2 = s.issueCode()
        assertNotEquals(c1.code, c2.code)
        val d1 = assertIs<PairingStore.ClaimResult.Pending>(s.claim(c1.code, "A", key))
        val d2 = assertIs<PairingStore.ClaimResult.Pending>(s.claim(c2.code, "B", key))
        assertNotEquals(d1.deviceId, d2.deviceId)
    }

    @Test
    fun `the fingerprint is stable for the same key`() {
        val a = PairingStore.fingerprint(key)
        val b = PairingStore.fingerprint(key)
        assertEquals(a, b)
        assertNotEquals(a, PairingStore.fingerprint(key + "x"))
    }

    @Test
    fun `double approval is refused`() {
        val s = store()
        val code = s.issueCode()
        val claim = assertIs<PairingStore.ClaimResult.Pending>(s.claim(code.code, "Laptop", key))
        s.approve(claim.deviceId)
        assertIs<PairingStore.ApprovalResult.Rejected>(s.approve(claim.deviceId))
    }
}
