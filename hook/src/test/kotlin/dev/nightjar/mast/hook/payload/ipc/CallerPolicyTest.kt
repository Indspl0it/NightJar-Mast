package dev.nightjar.mast.hook.payload.ipc

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CallerPolicyTest {
    private class FakeIdentity(
        var uid: Int? = APP_UID,
        var app: Set<String>? = setOf(CERT),
        var module: Set<String>? = setOf(CERT),
        var throws: Boolean = false,
    ) : PackageIdentity {
        var moduleReads = 0

        override fun appUid(): Int? = if (throws) error("broken") else uid

        override fun appCertDigests(): Set<String>? = if (throws) error("broken") else app

        override fun moduleCertDigests(): Set<String>? {
            moduleReads++
            return if (throws) error("broken") else module
        }
    }

    @Test
    fun theAppUidWithTheModuleCertificateIsAllowed() {
        val policy = CallerPolicy(FakeIdentity())
        assertTrue(policy.isTrustedApp())
        assertTrue(policy.isAllowedCaller(APP_UID))
    }

    @Test
    fun anyOtherUidIsRejected() {
        val policy = CallerPolicy(FakeIdentity())
        listOf(0, 1000, 1001, APP_UID + 1, -1).forEach { assertFalse(policy.isAllowedCaller(it), "uid $it") }
    }

    @Test
    fun aDifferentCertificateIsRejected() {
        val policy = CallerPolicy(FakeIdentity(app = setOf(OTHER)))
        assertFalse(policy.isTrustedApp())
        assertFalse(policy.isAllowedCaller(APP_UID))
    }

    @Test
    fun allSignersMustMatch() {
        assertFalse(CallerPolicy(FakeIdentity(app = setOf(CERT, OTHER))).isAllowedCaller(APP_UID))
        assertFalse(CallerPolicy(FakeIdentity(module = setOf(CERT, OTHER))).isAllowedCaller(APP_UID))
        assertTrue(CallerPolicy(FakeIdentity(app = setOf(CERT, OTHER), module = setOf(OTHER, CERT))).isTrustedApp())
    }

    @Test
    fun unknownFactsAreNeverTrusted() {
        listOf(
            FakeIdentity(uid = null),
            FakeIdentity(app = null),
            FakeIdentity(app = emptySet()),
            FakeIdentity(module = null),
            FakeIdentity(module = emptySet()),
            FakeIdentity(throws = true),
        ).forEach { identity -> assertFalse(CallerPolicy(identity).isAllowedCaller(APP_UID)) }
    }

    @Test
    fun theModuleCertificateIsReadOnceItIsKnown() {
        val identity = FakeIdentity(module = null)
        val policy = CallerPolicy(identity)
        assertFalse(policy.isTrustedApp())
        identity.module = setOf(CERT)
        assertTrue(policy.isTrustedApp())
        assertTrue(policy.isTrustedApp())
        assertEquals(2, identity.moduleReads, "an unknown value is read again, a known value is kept")
    }

    @Test
    fun aReinstalledAppIsCheckedAgain() {
        val identity = FakeIdentity()
        val policy = CallerPolicy(identity)
        assertTrue(policy.isAllowedCaller(APP_UID))
        identity.app = setOf(OTHER)
        assertFalse(policy.isAllowedCaller(APP_UID))
        identity.app = setOf(CERT)
        identity.uid = APP_UID + 5
        assertFalse(policy.isAllowedCaller(APP_UID))
        assertTrue(policy.isAllowedCaller(APP_UID + 5))
    }

    private companion object {
        const val APP_UID = 10_234
        const val CERT = "aa11"
        const val OTHER = "bb22"
    }
}
