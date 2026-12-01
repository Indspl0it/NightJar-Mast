package dev.nightjar.mast.hook.host

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SinkCallerPolicyTest {
    private val identity = FakePeerIdentity.standard()
    private val policy = SinkCallerPolicy(identity)

    @Test
    fun phoneProcessIsAccepted() {
        assertEquals("com.android.phone", policy.acceptedPeer(PHONE_UID))
    }

    @Test
    fun rilTunnelProcessIsAccepted() {
        assertEquals("com.qualcomm.qcrilmsgtunnel", policy.acceptedPeer(QTI_PHONE_UID))
    }

    @Test
    fun systemServerIsAcceptedThroughThePlatformPackage() {
        assertEquals("android", policy.acceptedPeer(SYSTEM_UID))
    }

    @Test
    fun platformSignedLpaPackageIsAccepted() {
        assertTrue(policy.isAllowed(LPA_UID))
    }

    @Test
    fun googleSignedSystemLpaPackageIsAccepted() {
        identity.packages[20011] = listOf("com.google.android.euicc")
        identity.digests["com.google.android.euicc"] = setOf(OTHER_DIGEST)
        identity.system["com.google.android.euicc"] = true

        assertEquals("com.google.android.euicc", policy.acceptedPeer(20011))
    }

    @Test
    fun aNonSystemOrUnknownLpaPackageWithoutThePlatformCertificateIsRejected() {
        identity.packages[20010] = listOf("com.google.android.euicc")
        identity.digests["com.google.android.euicc"] = setOf(OTHER_DIGEST)
        assertFalse(policy.isAllowed(20010), "unknown system flag")
        identity.system["com.google.android.euicc"] = false
        assertFalse(policy.isAllowed(20010), "not a system package")
    }

    @Test
    fun aCellBroadcastPackageIsNotAPeer() {
        identity.packages[20012] = listOf("com.android.cellbroadcastservice")
        identity.digests["com.android.cellbroadcastservice"] = setOf(PLATFORM_DIGEST)
        assertFalse(policy.isAllowed(20012))
    }

    @Test
    fun theSystemFlagNeverReplacesThePlatformCertificateForThePhoneOrTheTunnel() {
        identity.digests["com.android.phone"] = setOf(OTHER_DIGEST)
        identity.digests["com.android.stk"] = setOf(OTHER_DIGEST)
        identity.digests["com.qualcomm.qcrilmsgtunnel"] = setOf(OTHER_DIGEST)
        identity.digests["com.qti.phone"] = setOf(OTHER_DIGEST)
        for (pkg in listOf("com.android.phone", "com.android.stk", "com.qualcomm.qcrilmsgtunnel", "com.qti.phone")) {
            identity.system[pkg] = true
        }
        assertNull(policy.acceptedPeer(PHONE_UID))
        assertNull(policy.acceptedPeer(QTI_PHONE_UID))
    }

    @Test
    fun otherAppIsRejected() {
        assertFalse(policy.isAllowed(OTHER_APP_UID))
    }

    @Test
    fun platformSignedPackageOutsideThePeerListIsRejected() {
        identity.packages[20001] = listOf("com.android.settings")
        assertFalse(policy.isAllowed(20001))
    }

    @Test
    fun peerPackageWithAnotherCertificateIsRejected() {
        identity.digests["com.android.euicc"] = setOf(OTHER_DIGEST)
        assertFalse(policy.isAllowed(LPA_UID))
    }

    @Test
    fun peerPackageWithExtraCertificateIsRejected() {
        identity.digests["com.android.phone"] = setOf(PLATFORM_DIGEST, OTHER_DIGEST)
        assertFalse(policy.isAllowed(PHONE_UID))
    }

    @Test
    fun unknownPlatformCertificateRejectsEveryone() {
        identity.digests["android"] = null
        assertNull(policy.acceptedPeer(PHONE_UID))
        identity.digests["android"] = emptySet()
        assertNull(policy.acceptedPeer(PHONE_UID))
    }

    @Test
    fun unknownPackagesOrCertificatesAreRejected() {
        identity.packages[PHONE_UID] = null
        assertFalse(policy.isAllowed(PHONE_UID))
        identity.packages[PHONE_UID] = listOf("com.android.phone")
        identity.digests["com.android.phone"] = null
        assertFalse(policy.isAllowed(PHONE_UID))
        identity.digests["com.android.phone"] = emptySet()
        assertFalse(policy.isAllowed(PHONE_UID))
    }

    @Test
    fun packageManagerFaultIsRejected() {
        identity.throwOnRead = true
        assertFalse(policy.isAllowed(PHONE_UID))
    }

    @Test
    fun negativeUidIsRejected() {
        assertFalse(policy.isAllowed(-1))
    }

    @Test
    fun platformCertificateIsKeptAfterTheFirstRead() {
        assertTrue(policy.isAllowed(PHONE_UID))
        identity.digests["android"] = null
        assertTrue(policy.isAllowed(PHONE_UID))
    }
}
