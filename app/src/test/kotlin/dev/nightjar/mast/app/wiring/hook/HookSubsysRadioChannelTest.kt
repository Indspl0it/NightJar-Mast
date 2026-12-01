package dev.nightjar.mast.app.wiring.hook

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.hook.host.HookCommandResult
import dev.nightjar.mast.hook.host.HookProcessInfo
import dev.nightjar.mast.hook.plugins.oplus.subsys.SubsysCallResult
import dev.nightjar.mast.hook.plugins.oplus.subsys.SubsysCommandHandler
import dev.nightjar.mast.hook.plugins.oplus.subsys.SubsysDecode
import dev.nightjar.mast.hook.plugins.oplus.subsys.SubsysMethod
import dev.nightjar.mast.hook.plugins.oplus.subsys.SubsysRadioCaller
import dev.nightjar.mast.hook.plugins.oplus.subsys.SubsysRadioWire
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioArgs
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioCodec
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioMethod
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioReply
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.nio.ByteBuffer

@OptIn(ExperimentalCoroutinesApi::class)
class HookSubsysRadioChannelTest {
    private class Sent(val sessionId: Long, val kind: Int, val payload: ByteArray, val timeoutMs: Long, val revert: Boolean)

    /** A hub with a subsystem process. [answer] gives the hook answer; by default the real handler runs. */
    private class FakePort(var answer: ((Sent) -> HookCommandResult)? = null) : SubsysCommandPort {
        val mutableProcesses = MutableStateFlow(listOf(process("com.android.phone", 1001), process(SUBSYS, 1000)))
        val sent = ArrayList<Sent>()
        val serviceCalls = ArrayList<String>()

        override val processes: StateFlow<List<HookProcessInfo>> get() = mutableProcesses

        override suspend fun runCommand(sessionId: Long, kind: Int, payload: ByteArray, timeoutMs: Long, revert: Boolean): HookCommandResult {
            val call = Sent(sessionId, kind, payload, timeoutMs, revert)
            sent += call
            answer?.let { return it(call) }
            // The hook side for real: the handler with a service that answers 0.
            val reply = SubsysCommandHandler.run(payload, SubsysRadioCaller { command ->
                serviceCalls += command.method.methodName
                SubsysCallResult.Answered(0)
            }, revert)
            return HookCommandResult(reply.status, reply.result)
        }
    }

    private val port = FakePort()
    private var subsys: String? = SUBSYS
    private val channel = HookSubsysRadioChannel(port, subsysProcess = { subsys })

    @Test
    fun aForwardCommandARevertAndAReadAllGoOutAtOnce() = runTest(UnconfinedTestDispatcher()) {
        assertThat(channel.call(request(bar))).isEqualTo(SubsysRadioReply.Answered(0))
        assertThat(channel.call(request(SubsysRadioArgs.ResetBarCell(1, 1850, 300)))).isEqualTo(SubsysRadioReply.Answered(0))
        assertThat(channel.call(request(SubsysRadioArgs.SceneState(102), txn = -1L))).isEqualTo(SubsysRadioReply.Answered(0))

        assertThat(port.sent.map { it.revert }).containsExactly(false, true, true).inOrder()
    }

    private fun request(args: SubsysRadioArgs, service: String = "slot1", txn: Long = 42L) =
        SubsysRadioRequest(args.method.methodName, service, args, TxnId(txn))

    private val bar = SubsysRadioArgs.BarCell(netCode = 1, pci = 300, arfcn = 1850)

    @Test
    fun aBarRunsTheNamedMethodInTheSubsystemProcessWithTheJournalTransaction() = runTest {
        val reply = channel.call(request(bar, service = "slot2"))

        assertThat(reply).isEqualTo(SubsysRadioReply.Answered(0))
        val sent = port.sent.single()
        assertThat(sent.sessionId).isEqualTo(SUBSYS_SESSION)
        assertThat(sent.kind).isEqualTo(SubsysCommandHandler.KIND_SUBSYS_RADIO)
        assertThat(sent.revert).isFalse()
        assertThat(sent.timeoutMs).isEqualTo(HookSubsysRadioChannel.DEFAULT_TIMEOUT_MS)
        val command = (SubsysRadioWire.decode(sent.payload) as SubsysDecode.Valid).command
        assertThat(command.method).isEqualTo(SubsysMethod.SET_BAR_CELL_OPT)
        assertThat(command.slot).isEqualTo(1)
        assertThat(command.txn).isEqualTo(42L)
        assertThat(command.args).containsExactly(1L, 300L, 1850L, SubsysRadioCodec.PROXY_BAR_TIME_SLOT_MS).inOrder()
        assertThat(port.serviceCalls).containsExactly("setBarCellOpt")
    }

    @Test
    fun revertsGoOnTheRevertPath() = runTest {
        assertThat(channel.call(request(SubsysRadioArgs.ResetBarCell(1, 1850, 300)))).isEqualTo(SubsysRadioReply.Answered(0))
        assertThat(channel.call(request(SubsysRadioArgs.UnlockCell(2)))).isEqualTo(SubsysRadioReply.Answered(0))

        assertThat(port.sent.map { it.revert }).containsExactly(true, true)
        assertThat(port.serviceCalls).containsExactly("resetBarCell", "unlockCellAndBand").inOrder()
    }

    @Test
    fun aSceneEnterGoesForwardAndAnExitOrAReadGoesOnTheRevertPath() = runTest {
        assertThat(channel.call(request(SubsysRadioArgs.SceneMode(102, 1)))).isEqualTo(SubsysRadioReply.Answered(0))
        assertThat(channel.call(request(SubsysRadioArgs.SceneMode(102, 0)))).isEqualTo(SubsysRadioReply.Answered(0))
        assertThat(channel.call(request(SubsysRadioArgs.SceneState(102), txn = -1L))).isEqualTo(SubsysRadioReply.Answered(0))

        assertThat(port.sent.map { it.revert }).containsExactly(false, true, true).inOrder()
        assertThat(port.serviceCalls).containsExactly("sendSceneMode", "sendSceneMode", "getSceneMode").inOrder()
    }

    @Test
    fun aReadValueComesBackAsTheSecondInteger() = runTest {
        port.answer = { HookCommandResult(HookCommandResult.OK, ByteBuffer.allocate(8).putInt(0).putInt(1).array()) }

        assertThat(channel.call(request(SubsysRadioArgs.SceneState(102), txn = -1L))).isEqualTo(SubsysRadioReply.Answered(0, 1))
    }

    @Test
    fun withoutTheSubsystemProcessNothingIsSent() = runTest {
        port.mutableProcesses.value = listOf(process("com.android.phone", 1001), process("system_server", 1000))

        assertThat(channel.call(request(bar))).isEqualTo(SubsysRadioReply.NotSent(SubsysRadioCodec.REASON_NO_HOOK))
        assertThat(port.sent).isEmpty()
    }

    @Test
    fun aProfileThatNamesNoProcessSendsNothing() = runTest {
        subsys = null

        assertThat(channel.call(request(bar))).isEqualTo(SubsysRadioReply.NotSent(SubsysRadioCodec.REASON_NO_HOOK))
        assertThat(port.sent).isEmpty()
    }

    @Test
    fun theProcessNameComesFromTheProfileNotFromTheCode() = runTest {
        subsys = "com.example.other"

        // The hub has no hooked process with that name, so there is no session to send to.
        assertThat(channel.call(request(bar))).isEqualTo(SubsysRadioReply.NotSent(SubsysRadioCodec.REASON_NO_HOOK))

        port.mutableProcesses.value = listOf(process("com.example.other", 1000))

        assertThat(channel.call(request(bar))).isEqualTo(SubsysRadioReply.Answered(0))
        assertThat(port.sent.single().sessionId).isEqualTo(1L)
    }

    @Test
    fun theProcessIsTheFirstNameOfTheProcessItemOfTheSubsysHook() {
        fun params(vararg values: Pair<String, Map<String, String>>) = mapOf(*values)

        assertThat(HookSubsysRadioChannel.processIn(params(HookSubsysRadioChannel.HOOK_ID to mapOf("process" to "a.b|c.d"))))
            .isEqualTo("a.b")
        assertThat(HookSubsysRadioChannel.processIn(params(HookSubsysRadioChannel.HOOK_ID to mapOf("process" to " ")))).isNull()
        assertThat(HookSubsysRadioChannel.processIn(params(HookSubsysRadioChannel.HOOK_ID to mapOf("radio_factory" to "a#b")))).isNull()
        assertThat(HookSubsysRadioChannel.processIn(params("other_hook" to mapOf("process" to "a.b")))).isNull()
        assertThat(HookSubsysRadioChannel.processOf(null)).isNull()
    }

    @Test
    fun theServiceResultCodeComesBack() = runTest {
        port.answer = { HookCommandResult(HookCommandResult.OK, ByteBuffer.allocate(4).putInt(-7).array()) }

        assertThat(channel.call(request(bar))).isEqualTo(SubsysRadioReply.Answered(-7))
    }

    @Test
    fun answersWhereNothingRanAreNotSent() {
        val notSent = mapOf(
            HookCommandResult(HookCommandResult.UNSUPPORTED, "no_radio".toByteArray()) to "no_radio",
            HookCommandResult(HookCommandResult.UNSUPPORTED) to "unsupported",
            HookCommandResult(HookCommandResult.INVALID, "not_allowed".toByteArray()) to "not_allowed",
            HookCommandResult(HookCommandResult.INVALID, "Free text: 0010100001".toByteArray()) to "invalid",
            HookCommandResult(HookCommandResult.BUSY) to "busy",
            HookCommandResult(HookCommandResult.NOT_REGISTERED) to "not_registered",
            HookCommandResult(HookCommandResult.NOT_SENT) to "not_sent",
            HookCommandResult(HookCommandResult.TOO_MANY_PENDING) to "too_many_pending",
        )
        for ((result, reason) in notSent) {
            assertThat(HookSubsysRadioChannel.replyOf(result)).isEqualTo(SubsysRadioReply.NotSent(reason))
        }
    }

    @Test
    fun answersWhereTheCallMayHaveRunAreFailed() {
        val failed = listOf(
            HookCommandResult(HookCommandResult.FAILED, "timeout".toByteArray()),
            HookCommandResult(HookCommandResult.TIMEOUT),
            HookCommandResult(HookCommandResult.CONNECTION_LOST),
            HookCommandResult(HookCommandResult.OK),
            HookCommandResult(HookCommandResult.OK, ByteArray(5)),
            HookCommandResult(99),
        )
        for (result in failed) {
            assertThat(HookSubsysRadioChannel.replyOf(result)).isInstanceOf(SubsysRadioReply.Failed::class.java)
        }
    }

    @Test
    fun theHookAndAppListsAreTheSame() {
        assertThat(SubsysMethod.entries.map { it.methodName })
            .containsExactlyElementsIn(SubsysRadioMethod.entries.map { it.methodName })
        for (method in SubsysRadioMethod.entries) {
            assertThat(SubsysMethod.byName(method.methodName)!!.isRevert).isEqualTo(method.isRevert)
        }
    }

    private companion object {
        const val SUBSYS = "com.oplus.subsys"
        const val SUBSYS_SESSION = 77L

        fun process(name: String, uid: Int) = HookProcessInfo(
            sessionId = if (name == SUBSYS) SUBSYS_SESSION else 1L,
            uid = uid,
            processName = name,
            peerPackage = "android",
            hookIds = emptyList(),
            eventsAccepted = 0,
            droppedByHook = 0,
            sequenceGaps = 0,
            eventsRefused = 0,
        )
    }
}
