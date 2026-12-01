package dev.nightjar.mast.hook.payload.ipc

import dev.nightjar.mast.hook.core.HookSwitches
import nightjar.contract.v1.PolicySnapshot
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PolicySnapshotsTest {
    /** A plug-in side applier: it keeps the mode of one hook id of the last snapshot. */
    private class ModeApplier(private val hookId: String) {
        @Volatile
        var mode: PolicySnapshot.Mode = PolicySnapshot.Mode.MODE_OBSERVE

        fun apply(snapshot: PolicySnapshot) {
            mode = snapshot.hooks.firstOrNull { it.hook_id == hookId }?.mode ?: PolicySnapshot.Mode.MODE_OBSERVE
        }
    }

    private val gate = ModeApplier("ims_gate")
    private val esim = ModeApplier("esim_confirm")
    private val receiver = PolicySnapshotReceiver()
    private val process = ControlDispatcher(
        isAllowedCaller = { it == APP_UID },
        handler = ProcessControlHandler(HookSwitches(), ControlListeners, snapshots = receiver),
    )

    @After
    fun reset() {
        gate.mode = PolicySnapshot.Mode.MODE_OBSERVE
        esim.mode = PolicySnapshot.Mode.MODE_OBSERVE
        ControlListeners.policySnapshot = null
    }

    private fun snapshot(version: Long, first: PolicySnapshot.Mode, second: PolicySnapshot.Mode = PolicySnapshot.Mode.MODE_OBSERVE) =
        PolicySnapshot.ADAPTER.encode(
            PolicySnapshot(
                version = version,
                hooks = listOf(
                    PolicySnapshot.HookPolicy(hook_id = "ims_gate", mode = first),
                    PolicySnapshot.HookPolicy(hook_id = "esim_confirm", mode = second),
                ),
            ),
        )

    @Test
    fun aSnapshotFromTheAppChangesThePluginSettings() {
        receiver.register(gate::apply)
        receiver.register(esim::apply)

        assertEquals(ControlOutcome.APPLIED, process.setPolicySnapshot(APP_UID, snapshot(1, PolicySnapshot.Mode.MODE_BLOCK, PolicySnapshot.Mode.MODE_CONFIRM)))

        assertEquals(PolicySnapshot.Mode.MODE_BLOCK, gate.mode)
        assertEquals(PolicySnapshot.Mode.MODE_CONFIRM, esim.mode)
        assertEquals(1L, receiver.version)
    }

    @Test
    fun anOlderOrEqualVersionAndBadBytesAreIgnoredAndCounted() {
        receiver.register(gate::apply)
        assertTrue(receiver.receive(snapshot(5, PolicySnapshot.Mode.MODE_BLOCK)))

        assertFalse(receiver.receive(snapshot(5, PolicySnapshot.Mode.MODE_OBSERVE)))
        assertFalse(receiver.receive(snapshot(4, PolicySnapshot.Mode.MODE_OBSERVE)))
        assertFalse(receiver.receive(snapshot(0, PolicySnapshot.Mode.MODE_OBSERVE)))
        assertFalse(receiver.receive(byteArrayOf(0x0A, 0x7F)))

        assertEquals(PolicySnapshot.Mode.MODE_BLOCK, gate.mode)
        assertEquals(4L, receiver.ignoredCount)
    }

    @Test
    fun aPluginThatInstallsLaterGetsTheCurrentSnapshot() {
        receiver.receive(snapshot(2, PolicySnapshot.Mode.MODE_CONFIRM))
        receiver.register(gate::apply)
        assertEquals(PolicySnapshot.Mode.MODE_CONFIRM, gate.mode)
    }

    @Test
    fun aFaultyApplierDoesNotStopTheOthersAndARepeatedRegisterIsIgnored() {
        var calls = 0
        receiver.register { error("broken") }
        receiver.register(gate::apply)
        receiver.register(gate::apply)
        receiver.register { calls++ }

        assertTrue(receiver.receive(snapshot(1, PolicySnapshot.Mode.MODE_BLOCK)))

        assertEquals(PolicySnapshot.Mode.MODE_BLOCK, gate.mode)
        assertEquals(1, calls)
    }

    @Test
    fun aReceiverSetByAHookPartReplacesTheAppliers() {
        val seen = mutableListOf<Int>()
        ControlListeners.policySnapshot = { seen += it.size }
        receiver.register(gate::apply)
        process.setPolicySnapshot(APP_UID, snapshot(1, PolicySnapshot.Mode.MODE_BLOCK))
        assertEquals(1, seen.size)
        assertEquals(PolicySnapshot.Mode.MODE_OBSERVE, gate.mode)
    }

    private companion object {
        const val APP_UID = 10_234
    }
}
