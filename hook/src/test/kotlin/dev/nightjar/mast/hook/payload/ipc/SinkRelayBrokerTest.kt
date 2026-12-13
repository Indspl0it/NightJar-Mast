package dev.nightjar.mast.hook.payload.ipc

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The broker of the system server, run with fakes. Every step is the answer to one event. */
class SinkRelayBrokerTest {
    private class Grant(val uid: Int, val pkg: String, val sink: String, val appUid: Int)

    private class FakePorts : SinkRelayBroker.Ports<String> {
        var appUid: Int? = APP_UID
        val packages = mutableMapOf<Int, Array<String>>()
        val dead = mutableSetOf<String>()
        val hooked = mutableSetOf("com.android.phone", "com.android.euicc", "com.google.android.euicc")
        val grants = java.util.Collections.synchronizedList(mutableListOf<Grant>())
        var failGrantFor: Int? = null
        var standing: Collection<Int> = emptyList()
        var standingFails = false
        var onGrant: (Int) -> Unit = {}

        override fun appUid(): Int? = appUid

        override fun hookedUids(): Collection<Int> {
            if (standingFails) error("lookup failed")
            return standing
        }

        override fun packagesOf(uid: Int): Array<String>? = packages[uid]

        override fun isAlive(sink: String): Boolean = sink !in dead

        override fun isHookedPackage(pkg: String): Boolean = pkg in hooked

        override fun grant(uid: Int, pkg: String, sink: String, appUid: Int) {
            if (uid == failGrantFor) error("send failed")
            onGrant(uid)
            grants += Grant(uid, pkg, sink, appUid)
        }
    }

    private val ports = FakePorts().apply {
        packages[PHONE_UID] = arrayOf("com.android.phone")
        packages[HIDDEN_UID] = arrayOf("com.android.euicc", "com.google.android.euicc")
        packages[IMPOSTOR_UID] = arrayOf("com.bank.app")
        packages[MIXED_UID] = arrayOf("com.bank.app", "com.android.euicc")
    }
    private val broker = SinkRelayBroker(ports)

    @Test
    fun aRequestWhileTheSinkIsUpGetsTheGrantAtOnce() {
        broker.onSinkUp("sink-1")
        broker.onRequest(HIDDEN_UID)

        assertEquals(
            listOf("com.android.euicc", "com.google.android.euicc"),
            ports.grants.map { it.pkg },
        )
        assertTrue(ports.grants.all { it.sink == "sink-1" && it.appUid == APP_UID && it.uid == HIDDEN_UID })
    }

    @Test
    fun aRequestWhileTheSinkIsDownWaitsAndTheNextSinkGrantsIt() {
        broker.onRequest(HIDDEN_UID)
        broker.onRequest(PHONE_UID)
        assertTrue(ports.grants.isEmpty())
        assertEquals(2, broker.interestedCount)

        broker.onSinkUp("sink-1")

        assertEquals(setOf(HIDDEN_UID, PHONE_UID), ports.grants.map { it.uid }.toSet())
    }

    @Test
    fun anAppRestartGrantsTheNewSinkToEveryProcessThatAskedBefore() {
        broker.onRequest(HIDDEN_UID)
        broker.onSinkUp("sink-1")
        ports.grants.clear()

        // The app died and started again: the link of the system server goes down and up.
        broker.onSinkDown()
        ports.dead += "sink-1"
        broker.onSinkUp("sink-2")

        assertTrue(ports.grants.isNotEmpty())
        assertTrue(ports.grants.all { it.sink == "sink-2" })
    }

    @Test
    fun nothingIsGrantedWhileTheLinkIsDownOrTheSinkIsDead() {
        broker.onSinkUp("sink-1")
        broker.onSinkDown()
        broker.onRequest(HIDDEN_UID)
        assertTrue(ports.grants.isEmpty())

        broker.onSinkUp("sink-2")
        ports.grants.clear()
        ports.dead += "sink-2"
        broker.onRequest(PHONE_UID)
        assertTrue(ports.grants.isEmpty(), "a dead binder is never handed out")
    }

    @Test
    fun unknownSendersAreNeverRemembered() {
        broker.onSinkUp("sink-1")
        broker.onRequest(-1)
        broker.onRequest(999)

        assertEquals(0, broker.interestedCount)
        assertTrue(ports.grants.isEmpty())
    }

    @Test
    fun aHookedOemServiceInTheSystemUidGetsTheSinkButTheSystemServerDoesNot() {
        ports.packages[1000] = arrayOf("android", "com.oplus.subsys")
        ports.hooked += setOf("android", "com.oplus.subsys")
        broker.onSinkUp("sink-1")

        broker.onRequest(1000)

        assertEquals(listOf("com.oplus.subsys"), ports.grants.map { it.pkg })
        assertEquals(1, broker.interestedCount)
    }

    @Test
    fun aGrantWithoutKnownPackagesOrWithoutTheAppUidIsSkipped() {
        broker.onSinkUp("sink-1")
        broker.onRequest(UNKNOWN_UID)
        assertTrue(ports.grants.isEmpty())

        ports.appUid = null
        broker.onRequest(PHONE_UID)
        assertTrue(ports.grants.isEmpty())
    }

    @Test
    fun aFailedGrantDoesNotStopTheGrantsToTheOthers() {
        broker.onRequest(HIDDEN_UID)
        broker.onRequest(PHONE_UID)
        ports.failGrantFor = HIDDEN_UID

        broker.onSinkUp("sink-1")

        assertEquals(listOf(PHONE_UID), ports.grants.map { it.uid })
    }

    @Test
    fun aSenderThatIsNotAHookedProcessIsNeverRememberedAndNeverGetsTheSink() {
        broker.onSinkUp("sink-1")
        broker.onRequest(IMPOSTOR_UID)
        broker.onRequest(UNKNOWN_UID)

        assertEquals(0, broker.interestedCount)
        assertTrue(ports.grants.isEmpty())

        // A later sink does not reach it either.
        broker.onSinkDown()
        broker.onSinkUp("sink-2")
        assertTrue(ports.grants.isEmpty())
    }

    @Test
    fun aSharedUidGetsTheGrantOnlyForItsHookedPackages() {
        broker.onSinkUp("sink-1")
        broker.onRequest(MIXED_UID)

        assertEquals(listOf("com.android.euicc"), ports.grants.map { it.pkg })
    }

    @Test
    fun aPackageLookupThatThrowsCountsAsNotHooked() {
        ports.packages.remove(HIDDEN_UID)
        val throwing = object : SinkRelayBroker.Ports<String> by ports {
            override fun packagesOf(uid: Int): Array<String>? = error("lookup failed")
        }
        val guarded = SinkRelayBroker(throwing)
        guarded.onSinkUp("sink-1")
        guarded.onRequest(HIDDEN_UID)

        assertEquals(0, guarded.interestedCount)
    }

    @Test
    fun onlyTheAppItselfCanAnnounce() {
        assertTrue(broker.isAnnounceFromApp(APP_UID))
        assertFalse(broker.isAnnounceFromApp(HIDDEN_UID))
        assertFalse(broker.isAnnounceFromApp(-1))
        ports.appUid = null
        assertFalse(broker.isAnnounceFromApp(APP_UID))
    }

    @Test
    fun theRememberedProcessesAreBounded() {
        repeat(SinkRelayBroker.MAX_INTERESTED + 50) {
            ports.packages[20_000 + it] = arrayOf("com.android.phone")
            broker.onRequest(20_000 + it)
        }
        assertEquals(SinkRelayBroker.MAX_INTERESTED, broker.interestedCount)
    }

    @Test
    fun theSameProcessAsksManyTimesAndIsRememberedOnce() {
        repeat(5) { broker.onRequest(HIDDEN_UID) }
        assertEquals(1, broker.interestedCount)
    }

    @Test
    fun aHookedPackageBehindManyPackagesOfASharedUidStillGetsTheSink() {
        // The system UID and the phone UID share many packages. The hooked one can come late.
        val others = (1..40).map { "com.vendor.service$it" }
        ports.packages[1000] = (listOf("android") + others + "com.oplus.subsys").toTypedArray()
        ports.hooked += setOf("android", "com.oplus.subsys")
        broker.onSinkUp("sink-1")

        broker.onRequest(1000)

        assertEquals(listOf("com.oplus.subsys"), ports.grants.map { it.pkg })
        assertEquals(1, broker.interestedCount)
    }

    @Test
    fun aHookedProcessThatNeverAskedGetsTheSinkAtEachAppStart() {
        // The request of the phone process was lost (it asked before the receivers existed).
        ports.standing = listOf(PHONE_UID)

        broker.onSinkUp("sink-1")
        assertEquals(listOf("com.android.phone"), ports.grants.map { it.pkg })
        assertTrue(ports.grants.all { it.uid == PHONE_UID && it.sink == "sink-1" })

        // The app was updated: the link of the system server goes down and up again.
        ports.grants.clear()
        broker.onSinkDown()
        ports.dead += "sink-1"
        broker.onSinkUp("sink-2")

        assertEquals(listOf("com.android.phone"), ports.grants.map { it.pkg })
        assertTrue(ports.grants.all { it.sink == "sink-2" })
    }

    @Test
    fun aProcessThatAskedAndIsAlsoAHookedPackageGetsOneGrantPerPackage() {
        ports.standing = listOf(PHONE_UID, HIDDEN_UID)
        broker.onRequest(PHONE_UID)

        broker.onSinkUp("sink-1")

        assertEquals(
            listOf("com.android.phone", "com.android.euicc", "com.google.android.euicc"),
            ports.grants.map { it.pkg },
        )
    }

    @Test
    fun aHookedPackageLookupThatThrowsStillGrantsTheProcessesThatAsked() {
        ports.standingFails = true
        broker.onRequest(PHONE_UID)

        broker.onSinkUp("sink-1")

        assertEquals(listOf(PHONE_UID), ports.grants.map { it.uid })
    }

    @Test
    fun aStandingUidWithoutAHookedSystemPackageGetsNothing() {
        ports.standing = listOf(IMPOSTOR_UID, UNKNOWN_UID, -1)

        broker.onSinkUp("sink-1")

        assertTrue(ports.grants.isEmpty())
    }

    @Test
    fun aGrantInProgressNeverBlocksARequestFromAnotherThread() {
        ports.standing = listOf(PHONE_UID)
        val granting = java.util.concurrent.CountDownLatch(1)
        val requestDone = java.util.concurrent.CountDownLatch(1)
        ports.onGrant = { uid ->
            if (uid == PHONE_UID) {
                granting.countDown()
                // The grant waits until the other thread finished its request. A grant under the
                // broker lock would keep the request out, and this wait would end without it.
                requestDone.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        val up = Thread { broker.onSinkUp("sink-1") }
        up.start()
        assertTrue(granting.await(5, java.util.concurrent.TimeUnit.SECONDS))

        val asker = Thread {
            broker.onRequest(HIDDEN_UID)
            requestDone.countDown()
        }
        asker.start()
        asker.join(5_000)
        up.join(5_000)

        assertEquals(0L, requestDone.count, "the request finished while a grant was in progress")
        // Only the process that asked is remembered. The hooked package needs no request.
        assertEquals(1, broker.interestedCount)
        assertEquals(setOf(PHONE_UID, HIDDEN_UID), ports.grants.map { it.uid }.toSet())
    }

    private companion object {
        const val APP_UID = 10_170
        const val HIDDEN_UID = 10_300
        const val PHONE_UID = 1_001
        const val UNKNOWN_UID = 10_999
        const val IMPOSTOR_UID = 10_400
        const val MIXED_UID = 10_500
    }
}
