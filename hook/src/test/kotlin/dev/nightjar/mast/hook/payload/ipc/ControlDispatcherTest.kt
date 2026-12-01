package dev.nightjar.mast.hook.payload.ipc

import dev.nightjar.mast.hook.core.HookSwitches
import org.junit.After
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ControlDispatcherTest {
    private class RecordingHandler(private val fail: Boolean = false) : ControlHandler {
        val killSwitches = mutableListOf<Pair<Boolean, List<String>>>()
        val snapshots = mutableListOf<ByteArray>()
        val releases = mutableListOf<Pair<Long, Boolean>>()

        override fun onKillSwitches(allOff: Boolean, offHookIds: List<String>) {
            if (fail) error("handler failure")
            killSwitches += allOff to offHookIds
        }

        override fun onPolicySnapshot(snapshot: ByteArray) {
            if (fail) error("handler failure")
            snapshots += snapshot
        }

        override fun onRelease(confirmId: Long, allow: Boolean) {
            if (fail) error("handler failure")
            releases += confirmId to allow
        }
    }

    private val handler = RecordingHandler()
    private val dispatcher = ControlDispatcher(isAllowedCaller = { it == APP_UID }, handler = handler)

    @After
    fun resetListeners() {
        ControlListeners.killSwitches = null
        ControlListeners.policySnapshot = null
        ControlListeners.release = null
    }

    // Only the NightJar app may control the hook process.

    @Test
    fun everyCallFromAnotherUidIsRejectedAndChangesNothing() {
        listOf(0, 1000, 1001, APP_UID + 1).forEach { uid ->
            assertEquals(ControlOutcome.REJECTED_CALLER, dispatcher.setKillSwitches(uid, true, arrayOf("oplus_keylog")))
            assertEquals(ControlOutcome.REJECTED_CALLER, dispatcher.setPolicySnapshot(uid, byteArrayOf(1)))
            assertEquals(ControlOutcome.REJECTED_CALLER, dispatcher.release(uid, 1, true))
        }
        assertTrue(handler.killSwitches.isEmpty())
        assertTrue(handler.snapshots.isEmpty())
        assertTrue(handler.releases.isEmpty())
        assertEquals(12L, dispatcher.rejectedCallerCount)
    }

    @Test
    fun aCallerCheckThatThrowsRejects() {
        val strict = ControlDispatcher(isAllowedCaller = { error("no package manager") }, handler = handler)
        assertEquals(ControlOutcome.REJECTED_CALLER, strict.setKillSwitches(APP_UID, true, null))
    }

    @Test
    fun theAppSetsKillSwitchesWithValidIdsOnly() {
        val ids = arrayOf(" oplus_keylog ", "hook_watch", "hook_watch", "Bad-Id", "", null)
        assertEquals(ControlOutcome.APPLIED, dispatcher.setKillSwitches(APP_UID, false, ids))
        assertEquals(listOf(false to listOf("oplus_keylog", "hook_watch")), handler.killSwitches)
    }

    @Test
    fun aNullKillSwitchListMeansAnEmptyList() {
        assertEquals(ControlOutcome.APPLIED, dispatcher.setKillSwitches(APP_UID, true, null))
        assertEquals(listOf(true to emptyList<String>()), handler.killSwitches)
    }

    @Test
    fun tooManyKillSwitchIdsAreRefused() {
        val ids = Array<String?>(HookIpc.MAX_HOOK_IDS + 1) { "hook_$it" }
        assertEquals(ControlOutcome.REJECTED_INPUT, dispatcher.setKillSwitches(APP_UID, false, ids))
        assertTrue(handler.killSwitches.isEmpty())
    }

    @Test
    fun aPolicySnapshotIsCopiedAndBounded() {
        val snapshot = byteArrayOf(1, 2, 3)
        assertEquals(ControlOutcome.APPLIED, dispatcher.setPolicySnapshot(APP_UID, snapshot))
        snapshot[0] = 9
        assertContentEquals(byteArrayOf(1, 2, 3), handler.snapshots.single())

        assertEquals(ControlOutcome.REJECTED_INPUT, dispatcher.setPolicySnapshot(APP_UID, null))
        val tooBig = ByteArray(HookIpc.MAX_SNAPSHOT_BYTES + 1)
        assertEquals(ControlOutcome.REJECTED_INPUT, dispatcher.setPolicySnapshot(APP_UID, tooBig))
        assertEquals(ControlOutcome.APPLIED, dispatcher.setPolicySnapshot(APP_UID, ByteArray(0)))
        assertEquals(2, handler.snapshots.size)
    }

    @Test
    fun aReleaseNeedsANonNegativeId() {
        assertEquals(ControlOutcome.APPLIED, dispatcher.release(APP_UID, 0, false))
        assertEquals(ControlOutcome.APPLIED, dispatcher.release(APP_UID, Long.MAX_VALUE, true))
        assertEquals(ControlOutcome.REJECTED_INPUT, dispatcher.release(APP_UID, -1, true))
        assertEquals(listOf(0L to false, Long.MAX_VALUE to true), handler.releases)
    }

    @Test
    fun aHandlerThatThrowsNeverThrowsToTheCaller() {
        val failing = ControlDispatcher(isAllowedCaller = { true }, handler = RecordingHandler(fail = true))
        assertEquals(ControlOutcome.FAILED, failing.setKillSwitches(APP_UID, true, emptyArray()))
        assertEquals(ControlOutcome.FAILED, failing.setPolicySnapshot(APP_UID, byteArrayOf()))
        assertEquals(ControlOutcome.FAILED, failing.release(APP_UID, 1, true))
    }

    // The process handler updates the shared hook state.

    @Test
    fun theProcessHandlerAppliesKillSwitches() {
        val switches = HookSwitches()
        val processHandler = ProcessControlHandler(switches)
        val process = ControlDispatcher(isAllowedCaller = { it == APP_UID }, handler = processHandler)

        process.setKillSwitches(APP_UID, false, arrayOf("oplus_keylog"))
        assertTrue(switches.isOff("oplus_keylog"))
        assertFalse(switches.isOff("hook_watch"))

        process.setKillSwitches(APP_UID, true, emptyArray())
        assertTrue(switches.isOff("hook_watch"))
    }

    @Test
    fun registeredListenersReceiveTheirCalls() {
        val switches = HookSwitches()
        val received = mutableListOf<String>()
        ControlListeners.killSwitches = { allOff, ids -> received += "kill $allOff $ids" }
        ControlListeners.policySnapshot = { received += "policy ${it.size}" }
        ControlListeners.release = { id, allow -> received += "release $id $allow" }
        val process = ControlDispatcher(
            isAllowedCaller = { true },
            handler = ProcessControlHandler(switches),
        )

        process.setKillSwitches(APP_UID, true, arrayOf("oplus_keylog"))
        process.setPolicySnapshot(APP_UID, byteArrayOf(1, 2))
        process.release(APP_UID, 5, false)

        assertEquals(listOf("kill true [oplus_keylog]", "policy 2", "release 5 false"), received)
        assertFalse(switches.isOff("oplus_keylog"), "a kill-switch receiver replaces the direct update")
    }

    private companion object {
        const val APP_UID = 10_234
    }
}
