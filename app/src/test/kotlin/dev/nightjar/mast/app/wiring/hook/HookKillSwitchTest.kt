package dev.nightjar.mast.app.wiring.hook

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.SystemCommand
import nightjar.contract.v1.SystemCommandResult
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import org.junit.Test

class HookKillSwitchTest {
    /** The properties in memory: the one store of the switches. */
    private class MemoryProperties(var state: HookKillSwitchState? = HookKillSwitchState(), var failWrite: Boolean = false) :
        HookKillSwitchProperties {
        val writes = mutableListOf<Map<String, String>>()
        var readFor: Collection<String> = emptyList()

        override suspend fun read(knownHookIds: Collection<String>): HookKillSwitchState? {
            readFor = knownHookIds
            return state
        }

        override suspend fun write(changes: Map<String, String>, txn: TxnId): Boolean {
            if (failWrite) return false
            writes += changes
            return true
        }
    }

    private val txn = TxnId(5)
    private val applied = mutableListOf<Pair<Boolean, Set<String>>>()
    private val properties = MemoryProperties()
    private val controller = HookKillSwitchController(properties, { setOf("aosp_emergency_observe", "ims_gate") }, { txn }) { allOff, ids ->
        applied += allOff to ids.toSet()
    }

    @Test
    fun aSwitchGoesToTheRunningHooksAndIsOnePropertyPerHook() = runTest {
        val result = controller.set(HookKillSwitchState(false, setOf("aosp_emergency_observe", "esim_confirm")))

        assertThat(result).isEqualTo(HookKillSwitchResult.APPLIED_AND_KEPT)
        assertThat(applied).containsExactly(false to setOf("aosp_emergency_observe", "esim_confirm"))
        assertThat(properties.writes.single()).containsExactly(
            "persist.nightjar.mast.hook.off.aosp_emergency_observe", "1",
            "persist.nightjar.mast.hook.off.esim_confirm", "1",
        )
    }

    @Test
    fun aHookThatComesBackOnClearsItsPropertyAndOnlyChangesAreSent() = runTest {
        controller.set(HookKillSwitchState(true, setOf("aosp_emergency_observe", "esim_confirm")))
        properties.writes.clear()

        controller.set(HookKillSwitchState(false, setOf("esim_confirm")))
        assertThat(properties.writes.single()).containsExactly(
            HookKillSwitchKeys.DISABLED, "",
            "persist.nightjar.mast.hook.off.aosp_emergency_observe", "",
        )
        properties.writes.clear()

        controller.set(HookKillSwitchState(false, setOf("esim_confirm")))
        assertThat(properties.writes).isEmpty()
    }

    @Test
    fun anyNumberOfHooksFits() = runTest {
        val many = (1..40).map { "plugin_number_$it" }.toSet()

        assertThat(controller.set(HookKillSwitchState(offHookIds = many))).isEqualTo(HookKillSwitchResult.APPLIED_AND_KEPT)
        assertThat(properties.writes.single()).hasSize(40)
    }

    @Test
    fun aFailedWriteStillSwitchesTheRunningHooksAndTheNextChangeSendsTheDifferenceAgain() = runTest {
        properties.failWrite = true
        assertThat(controller.set(HookKillSwitchState(allOff = true))).isEqualTo(HookKillSwitchResult.APPLIED_NOT_KEPT)
        assertThat(applied).containsExactly(true to emptySet<String>())

        properties.failWrite = false
        controller.set(HookKillSwitchState(allOff = true))
        assertThat(properties.writes.single()).containsExactly(HookKillSwitchKeys.DISABLED, "1")
    }

    @Test
    fun anIdWithoutAKeyIsAppliedButNotKept() = runTest {
        val tooLong = "a".repeat(HookKillSwitchKeys.MAX_ID_CHARS + 1)

        val result = controller.set(HookKillSwitchState(offHookIds = setOf("aosp_emergency_observe", tooLong, "Bad Id")))

        assertThat(result).isEqualTo(HookKillSwitchResult.APPLIED_NOT_KEPT)
        assertThat(applied.single().second).containsExactly("aosp_emergency_observe", tooLong, "Bad Id")
        assertThat(properties.writes.single().keys).containsExactly("persist.nightjar.mast.hook.off.aosp_emergency_observe")
        assertThat(HookKillSwitchKeys.offKey("a".repeat(HookKillSwitchKeys.MAX_ID_CHARS))).isNotNull()
        assertThat(HookKillSwitchKeys.offKey("../x")).isNull()
    }

    @Test
    fun aRestartRestoresTheHubFromTheProperties() = runTest {
        properties.state = HookKillSwitchState(false, setOf("ims_gate"))

        controller.restore()

        assertThat(applied).containsExactly(false to setOf("ims_gate"))
        assertThat(properties.readFor).containsExactly("aosp_emergency_observe", "ims_gate")
        // What the properties hold is now known: no write for the same switch.
        controller.set(HookKillSwitchState(false, setOf("ims_gate")))
        assertThat(properties.writes).isEmpty()
    }

    @Test
    fun anUnreadablePropertySendsNothing() = runTest {
        properties.state = null

        controller.restore()

        assertThat(applied).isEmpty()
    }

    private class FakeRequests(private val reply: (SystemCommand) -> BridgeReply<SystemCommandResult>) : BridgeRequests {
        val sent = mutableListOf<SystemCommand>()

        override suspend fun sendCommand(
            kind: Command.Kind,
            payload: ByteString,
            timeoutMs: Long,
            readOnly: Boolean,
        ): BridgeReply<CommandResult> = BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)

        override suspend fun sendWrite(request: WriteRequest, timeoutMs: Long): BridgeReply<WriteResult> =
            BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)

        override suspend fun sendRestoreAll(timeoutMs: Long): BridgeReply<RestoreReport> =
            BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)

        override suspend fun sendSystemCommand(command: SystemCommand, timeoutMs: Long): BridgeReply<SystemCommandResult> {
            sent += command
            return reply(command)
        }
    }

    @Test
    fun theBridgeStoreSendsOneSetPropertyCommandPerKeyAndStopsAtTheFirstFailure() = runTest {
        val ok = BridgeReply.Answered(SystemCommandResult(status = ExtStatus.EXT_STATUS_OK))
        val refused = BridgeReply.Answered(SystemCommandResult(status = ExtStatus.EXT_STATUS_REFUSED))
        var calls = 0
        val requests = FakeRequests { if (++calls == 2) refused else ok }
        val store = BridgeHookKillSwitchProperties({ requests }, ioDispatcher = Dispatchers.Unconfined)

        val written = store.write(
            linkedMapOf(HookKillSwitchKeys.DISABLED to "1", "persist.nightjar.mast.hook.off.a" to "1", "persist.nightjar.mast.hook.off.b" to "1"),
            TxnId(9),
        )

        assertThat(written).isFalse()
        assertThat(requests.sent).hasSize(2)
        assertThat(requests.sent[0].txn_id).isEqualTo(9L)
        assertThat(requests.sent[0].set_nightjar_prop).isEqualTo(
            SystemCommand.SetNightjarProp(key = HookKillSwitchKeys.DISABLED, value_ = "1"),
        )
    }

    @Test
    fun aBridgeThatDidNotSendFailsTheWrite() = runTest {
        val requests = FakeRequests { BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED) }

        assertThat(BridgeHookKillSwitchProperties({ requests }, ioDispatcher = Dispatchers.Unconfined).write(mapOf(HookKillSwitchKeys.DISABLED to "1"), TxnId(1))).isFalse()
    }

    @Test
    fun theBridgeStoreReadsTheGlobalAndTheKnownPerHookProperties() = runTest {
        val values = mapOf(
            HookKillSwitchKeys.DISABLED to "",
            "persist.nightjar.mast.hook.off.aosp_emergency_observe" to "1",
            "persist.nightjar.mast.hook.off.ims_gate" to "",
        )
        val store = BridgeHookKillSwitchProperties({ error("no bridge for a read") }, { values[it] }, ioDispatcher = Dispatchers.Unconfined)

        assertThat(store.read(listOf("aosp_emergency_observe", "ims_gate", "Bad")))
            .isEqualTo(HookKillSwitchState(allOff = false, offHookIds = setOf("aosp_emergency_observe")))
        assertThat(BridgeHookKillSwitchProperties({ error("x") }, { null }, ioDispatcher = Dispatchers.Unconfined).read(listOf("aosp_emergency_observe"))).isNull()
    }
}
