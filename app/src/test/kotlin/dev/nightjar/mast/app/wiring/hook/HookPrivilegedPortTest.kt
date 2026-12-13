package dev.nightjar.mast.app.wiring.hook

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.enforcement.actions.block_2g.Enable2gReasonPort
import dev.nightjar.mast.enforcement.actions.root_toggle.RootTogglePort
import dev.nightjar.mast.enforcement.actions.root_toggle.ToggleWrite
import dev.nightjar.mast.enforcement.mechanisms.hookpath.HookFirstEnable2gPort
import dev.nightjar.mast.enforcement.mechanisms.hookpath.HookFirstTogglePort
import dev.nightjar.mast.enforcement.mechanisms.hookpath.HookMaskRead
import dev.nightjar.mast.enforcement.mechanisms.hookpath.HookOutcome
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskWriting
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import dev.nightjar.mast.hook.host.HookCommandResult
import dev.nightjar.mast.hook.host.HookProcessInfo
import dev.nightjar.mast.hook.plugins.aosp.iradio.control.PrivilegedCalls
import dev.nightjar.mast.hook.plugins.aosp.iradio.control.PrivilegedCommands
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class HookPrivilegedPortTest {
    private class Sent(val sessionId: Long, val kind: Int, val payload: List<Byte>, val revert: Boolean)

    private class FakePort(var status: Int = HookCommandResult.OK, var result: ByteArray = ByteArray(0)) : SubsysCommandPort {
        val mutableProcesses = MutableStateFlow(listOf(process(HookHubLink.PHONE_PROCESS, 1001, 7L)))
        val sent = ArrayList<Sent>()

        /** The mask reads, kept apart from the writes in [sent]. */
        val reads = ArrayList<Sent>()

        /** The answer to a mask read; the default is an old hook with no read command. */
        var readAnswer: HookCommandResult = HookCommandResult(HookCommandResult.UNSUPPORTED, ByteArray(0))
        override val processes: StateFlow<List<HookProcessInfo>> get() = mutableProcesses

        override suspend fun runCommand(sessionId: Long, kind: Int, payload: ByteArray, timeoutMs: Long, revert: Boolean): HookCommandResult {
            if (kind == PrivilegedCommands.KIND_READ_ALLOWED_2G) {
                reads += Sent(sessionId, kind, payload.toList(), revert)
                return readAnswer
            }
            sent += Sent(sessionId, kind, payload.toList(), revert)
            return HookCommandResult(status, result)
        }
    }

    private class FakeRoot(var mask: Long = NetworkTypeBits.ALL_KNOWN) : RootTogglePort, Enable2gReasonPort {
        val toggleWrites = ArrayList<Triple<RootToggle, Int?, Boolean>>()
        val maskWrites = ArrayList<Long>()

        override suspend fun read(toggle: RootToggle, slot: Int?): Boolean? = null

        override suspend fun write(toggle: RootToggle, slot: Int?, enabled: Boolean): ToggleWrite {
            toggleWrites += Triple(toggle, slot, enabled)
            return ToggleWrite.Done
        }

        override suspend fun read(slot: Int): MaskReading = MaskReading.Mask(mask)

        override suspend fun write(slot: Int, mask: Long): MaskWriting {
            maskWrites += mask
            return MaskWriting.Done
        }
    }

    private val port = FakePort()
    private val hook = HookPrivilegedPort(port)
    private val root = FakeRoot()

    @Test
    fun requireEncryptionSendsTheOppositeOfNullCipherAllowedToThePhoneSession() = runTest {
        val outcome = hook.write(RootToggle.NULL_CIPHER_AND_INTEGRITY, null, enabled = false)
        assertThat(outcome).isEqualTo(HookOutcome.Applied)
        val sent = port.sent.single()
        assertThat(sent.sessionId).isEqualTo(7L)
        assertThat(sent.kind).isEqualTo(PrivilegedCommands.KIND_REQUIRE_CIPHER)
        assertThat(sent.payload).containsExactly(1.toByte())
        assertThat(sent.revert).isFalse()
    }

    @Test
    fun allowingNullCipherAgainIsARevert() = runTest {
        hook.write(RootToggle.NULL_CIPHER_AND_INTEGRITY, null, enabled = true)
        assertThat(port.sent.single().payload).containsExactly(0.toByte())
        assertThat(port.sent.single().revert).isTrue()
    }

    @Test
    fun switchingATransparencyReportOffIsARevertAndOnIsNot() = runTest {
        hook.write(RootToggle.CELLULAR_IDENTIFIER_DISCLOSURE, null, enabled = true)
        hook.write(RootToggle.SECURITY_ALGORITHMS_UPDATED, null, enabled = false)
        assertThat(port.sent.map { it.kind }).containsExactly(
            PrivilegedCommands.KIND_IDENTIFIER_TRANSPARENCY,
            PrivilegedCommands.KIND_SECURITY_ALGORITHMS_UPDATED,
        ).inOrder()
        assertThat(port.sent.map { it.revert }).containsExactly(false, true).inOrder()
    }

    @Test
    fun noHookCommandIsSentForN1ModeOrTheOtherToggles() = runTest {
        assertThat(hook.write(RootToggle.N1_MODE, 0, true)).isInstanceOf(HookOutcome.NotHandled::class.java)
        assertThat(port.sent).isEmpty()
    }

    @Test
    fun noPhoneProcessMeansTheHookDidNothing() = runTest {
        port.mutableProcesses.value = emptyList()
        assertThat(hook.setAllowed(0, allowed = false, revert = false)).isEqualTo(HookOutcome.NotHandled(HookPrivilegedPort.REASON_NO_HOOK))
        assertThat(port.sent).isEmpty()
    }

    @Test
    fun theAnswerStatusDecidesWhetherTheNextPathRuns() {
        fun outcome(status: Int, result: ByteArray = ByteArray(0)) = HookPrivilegedPort.outcomeOf(HookCommandResult(status, result))
        assertThat(outcome(HookCommandResult.OK)).isEqualTo(HookOutcome.Applied)
        assertThat(outcome(HookCommandResult.UNSUPPORTED, text("modem_unsupported"))).isEqualTo(HookOutcome.NotHandled("modem_unsupported"))
        assertThat(outcome(HookCommandResult.UNSUPPORTED, text("bad reason!"))).isEqualTo(HookOutcome.NotHandled("unsupported"))
        assertThat(outcome(HookCommandResult.BUSY)).isInstanceOf(HookOutcome.NotHandled::class.java)
        assertThat(outcome(HookCommandResult.NOT_SENT)).isInstanceOf(HookOutcome.NotHandled::class.java)
        assertThat(outcome(HookCommandResult.INVALID)).isInstanceOf(HookOutcome.Refused::class.java)
        assertThat(outcome(HookCommandResult.FAILED, text("read_back_mismatch"))).isEqualTo(HookOutcome.Uncertain("read_back_mismatch"))
        assertThat(outcome(HookCommandResult.FAILED, text(PrivilegedCalls.NOT_TAKEN)))
            .isEqualTo(HookOutcome.Refused(Enable2gReasonPort.NOT_TAKEN))
        assertThat(outcome(HookCommandResult.TIMEOUT)).isEqualTo(HookOutcome.Uncertain("timeout"))
        assertThat(outcome(HookCommandResult.CONNECTION_LOST)).isEqualTo(HookOutcome.Uncertain("connection_lost"))
    }

    @Test
    fun aTogglePortUsesTheRootBinderOnlyWhenTheHookDidNothing() = runTest {
        val first = HookFirstTogglePort(hook, root)
        assertThat(first.write(RootToggle.NULL_CIPHER_AND_INTEGRITY, null, false)).isEqualTo(ToggleWrite.Done)
        assertThat(root.toggleWrites).isEmpty()

        port.status = HookCommandResult.UNSUPPORTED
        first.write(RootToggle.NULL_CIPHER_AND_INTEGRITY, null, false)
        assertThat(root.toggleWrites).hasSize(1)

        port.status = HookCommandResult.INVALID
        assertThat(first.write(RootToggle.NULL_CIPHER_AND_INTEGRITY, null, false)).isInstanceOf(ToggleWrite.NotWritten::class.java)
        assertThat(root.toggleWrites).hasSize(1)

        port.status = HookCommandResult.TIMEOUT
        assertThat(first.write(RootToggle.NULL_CIPHER_AND_INTEGRITY, null, false)).isInstanceOf(ToggleWrite.Uncertain::class.java)
        assertThat(root.toggleWrites).hasSize(1)
    }

    @Test
    fun theN1ModeToggleGoesToTheRootBinderBecauseTheHookHasNoCall() = runTest {
        HookFirstTogglePort(hook, root).write(RootToggle.N1_MODE, 1, true)
        assertThat(root.toggleWrites).containsExactly(Triple(RootToggle.N1_MODE, 1, true))
    }

    @Test
    fun disallowing2gSendsTheHookCallAndAllowingAgainIsARevert() = runTest {
        val first = HookFirstEnable2gPort(hook, root)
        root.mask = STOCK
        val blocked = STOCK and NetworkTypeBits.TWO_G.inv()
        assertThat(first.write(1, blocked)).isEqualTo(MaskWriting.Done)
        assertThat(port.sent.last().kind).isEqualTo(PrivilegedCommands.KIND_SET_ALLOWED_2G)
        assertThat(port.sent.last().payload).containsExactly(1.toByte(), 0.toByte()).inOrder()
        assertThat(port.sent.last().revert).isFalse()

        root.mask = blocked
        assertThat(first.write(1, STOCK)).isEqualTo(MaskWriting.Done)
        assertThat(port.sent.last().payload).containsExactly(1.toByte(), 1.toByte()).inOrder()
        assertThat(port.sent.last().revert).isTrue()
        assertThat(root.maskWrites).isEmpty()
    }

    @Test
    fun aMaskThatIsNotJustThe2gBitsGoesToTheRootBinder() = runTest {
        val first = HookFirstEnable2gPort(hook, root)
        root.mask = NetworkTypeBits.ALL_KNOWN
        first.write(0, NetworkTypeBits.TWO_G)
        assertThat(port.sent).isEmpty()
        assertThat(root.maskWrites).containsExactly(NetworkTypeBits.TWO_G)
    }

    @Test
    fun the2gFallsBackToTheRootBinderWhenTheHookIsUnsupported() = runTest {
        port.status = HookCommandResult.UNSUPPORTED
        val first = HookFirstEnable2gPort(hook, root)
        root.mask = STOCK
        val blocked = STOCK and NetworkTypeBits.TWO_G.inv()
        first.write(0, blocked)
        assertThat(port.sent).hasSize(1)
        assertThat(root.maskWrites).containsExactly(blocked)
    }

    @Test
    fun aMaskThatAlsoChangesTheIdenBitGoesToTheRootBinderBecauseTheHookLeavesThatBit() = runTest {
        val first = HookFirstEnable2gPort(hook, root)
        root.mask = NetworkTypeBits.ALL_KNOWN
        val blocked = NetworkTypeBits.ALL_KNOWN and NetworkTypeBits.TWO_G.inv()

        first.write(0, blocked)

        assertThat(port.sent).isEmpty()
        assertThat(root.maskWrites).containsExactly(blocked)
    }

    @Test
    fun a2gWriteThatThePhoneDidNotTakeIsNotWrittenAndTheRootBinderDoesNotSendItAgain() = runTest {
        port.status = HookCommandResult.FAILED
        port.result = text(PrivilegedCalls.NOT_TAKEN)
        val first = HookFirstEnable2gPort(hook, root)
        root.mask = STOCK

        assertThat(first.write(0, STOCK and NetworkTypeBits.TWO_G.inv()))
            .isEqualTo(MaskWriting.NotWritten(Enable2gReasonPort.NOT_TAKEN))
        assertThat(port.sent).hasSize(1)
        assertThat(root.maskWrites).isEmpty()
    }

    @Test
    fun theReadUsesThePhoneObjectMaskFromTheHookAndNotTheRootBinder() = runTest {
        val blocked = STOCK and NetworkTypeBits.TWO_G.inv()
        // The root binder gives the default mask; the phone object of slot 1 (subscription 4) holds the block.
        root.mask = STOCK
        port.readAnswer = HookCommandResult(HookCommandResult.OK, text("4") + text(blocked.toString()) + text("1"))
        val first = HookFirstEnable2gPort(hook, root)

        assertThat(first.read(1)).isEqualTo(MaskReading.Mask(blocked))
        assertThat(port.reads.single().payload).containsExactly(1.toByte())
    }

    @Test
    fun aPhoneObjectThatHasNotLoadedTheSimSettingsGivesNotReadyAndNoWrite() = runTest {
        root.mask = STOCK
        port.readAnswer = HookCommandResult(HookCommandResult.OK, text("4") + text(STOCK.toString()) + text("0"))
        val first = HookFirstEnable2gPort(hook, root)

        val read = first.read(1)
        assertThat(read).isEqualTo(MaskReading.Unavailable(HookFirstEnable2gPort.NOT_LOADED))
        assertThat(Enable2gReasonPort.isNotReady(read)).isTrue()
    }

    @Test
    fun aReadAnswerThatDoesNotParseOrFailsUsesTheRootBinder() = runTest {
        root.mask = STOCK
        val first = HookFirstEnable2gPort(hook, root)
        port.readAnswer = HookCommandResult(HookCommandResult.OK, text("four") + text("1"))
        assertThat(first.read(0)).isEqualTo(MaskReading.Mask(STOCK))
        port.readAnswer = HookCommandResult(HookCommandResult.FAILED, text("no_subscription") + text(""))
        assertThat(first.read(0)).isEqualTo(MaskReading.Mask(STOCK))
        assertThat(HookPrivilegedPort.maskReadOf(port.readAnswer)).isEqualTo(HookMaskRead.Failed("no_subscription"))
        assertThat(HookPrivilegedPort.maskReadOf(HookCommandResult(HookCommandResult.OK, byteArrayOf(0, 9, 1))))
            .isEqualTo(HookMaskRead.NotHandled("bad_answer"))
    }

    private fun text(value: String): ByteArray {
        val bytes = value.toByteArray(Charsets.UTF_8)
        return byteArrayOf((bytes.size shr 8).toByte(), bytes.size.toByte()) + bytes
    }

    private companion object {
        /** Android's default reason mask: every known type except iDEN. */
        val STOCK: Long = NetworkTypeBits.ALL_KNOWN and NetworkTypeBits.IDEN.inv()

        fun process(name: String, uid: Int, session: Long) = HookProcessInfo(
            sessionId = session,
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
