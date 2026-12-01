package dev.nightjar.mast.hook.payload.ipc

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The relay through the system server, for a hooked process that cannot see the app. */
class SinkRelayTest {
    /** A process that sees nothing: every package fact is unknown. */
    private class BlindIdentity : PackageIdentity {
        override fun appUid(): Int? = null

        override fun appCertDigests(): Set<String>? = null

        override fun moduleCertDigests(): Set<String>? = null
    }

    @Test
    fun onlyTheSystemUidIsBelievedWhenItGrants() {
        assertTrue(SinkRelayRules.isFromSystem(1000))
        assertFalse(SinkRelayRules.isFromSystem(-1))
        assertFalse(SinkRelayRules.isFromSystem(10170))
        assertFalse(SinkRelayRules.isFromSystem(0))
    }

    @Test
    fun unknownSendersGetNoAnswerAndSystemUidPackagesMayAsk() {
        assertFalse(SinkRelayRules.mayAsk(-1))
        assertFalse(SinkRelayRules.mayAsk(999))
        // Shared by the system server and OEM services that package visibility hides the app from.
        assertTrue(SinkRelayRules.mayAsk(1000))
        assertTrue(SinkRelayRules.mayAsk(1001))
        // The system server package never gets a grant.
        assertEquals(listOf("com.oplus.subsys"), SinkRelayRules.recipients(arrayOf("android", "com.oplus.subsys")))
        assertTrue(SinkRelayRules.mayAsk(10170))
    }

    @Test
    fun everyProcessAsksTheRelayExceptTheSystemServerAndALockedUser() {
        assertTrue(SinkRelayRules.asksRelay(false, AppReach.HIDDEN_BY_VISIBILITY))
        assertTrue(SinkRelayRules.asksRelay(false, AppReach.NOT_INSTALLED))
        assertFalse(SinkRelayRules.asksRelay(true, AppReach.HIDDEN_BY_VISIBILITY))
        assertFalse(SinkRelayRules.asksRelay(false, AppReach.USER_LOCKED))
    }

    @Test
    fun theGrantGoesToTheDistinctNamedPackagesOfTheUidWithACap() {
        assertEquals(emptyList(), SinkRelayRules.recipients(null))
        assertEquals(listOf("a", "b"), SinkRelayRules.recipients(arrayOf("a", "", "b", "a", " ")))
        val many = Array(20) { "pkg$it" }
        assertEquals(SinkRelayRules.MAX_RECIPIENTS, SinkRelayRules.recipients(many).size)
    }

    @Test
    fun theRelayNamesAreOwnedByMast() {
        for (name in listOf(SinkRelayRules.REQUEST_ACTION, SinkRelayRules.GRANT_ACTION, SinkRelayRules.ANNOUNCE_ACTION)) {
            assertTrue(name.startsWith("dev.nightjar.mast."), name)
        }
    }

    @Test
    fun aProcessThatSeesNoPackageTrustsTheAppOnlyAfterTheSystemServerVouched() {
        val policy = CallerPolicy(BlindIdentity())
        assertFalse(policy.isTrustedApp())
        assertFalse(policy.isAllowedCaller(10170))

        policy.vouch(10170)

        assertTrue(policy.isTrustedApp())
        assertTrue(policy.isAllowedCaller(10170))
        // A caller with another UID is still refused.
        assertFalse(policy.isAllowedCaller(10171))
        assertFalse(policy.isAllowedCaller(0))
    }

    @Test
    fun theVouchEndsWithTheRelayedLink() {
        val policy = CallerPolicy(BlindIdentity())
        policy.vouch(10170)
        policy.clearVouch()

        assertFalse(policy.isTrustedApp())
        assertFalse(policy.isAllowedCaller(10170))
    }
}
