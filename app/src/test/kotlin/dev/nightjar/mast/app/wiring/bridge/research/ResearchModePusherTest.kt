package dev.nightjar.mast.app.wiring.bridge.research

import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReplyReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.ResearchModePayload
import nightjar.contract.v1.RestoreReport
import nightjar.contract.v1.WriteRequest
import nightjar.contract.v1.WriteResult
import okio.ByteString
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ResearchModePusherTest {

    /** A bridge command channel that keeps every push and answers with [status]. */
    private class FakeRequests : BridgeRequests {
        val pushes = mutableListOf<ResearchModePayload>()
        val readOnly = mutableListOf<Boolean>()
        var reply: () -> BridgeReply<CommandResult> = { ok() }

        override suspend fun sendCommand(
            kind: Command.Kind,
            payload: ByteString,
            timeoutMs: Long,
            readOnly: Boolean,
        ): BridgeReply<CommandResult> {
            assertEquals(Command.Kind.KIND_RESEARCH_MODE, kind)
            pushes += ResearchModePayload.ADAPTER.decode(payload)
            this.readOnly += readOnly
            return reply()
        }

        override suspend fun sendWrite(request: WriteRequest, timeoutMs: Long): BridgeReply<WriteResult> =
            BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)

        override suspend fun sendRestoreAll(timeoutMs: Long): BridgeReply<RestoreReport> =
            BridgeReply.NotSent(BridgeReplyReasons.NOT_CONNECTED)

        companion object {
            fun ok(): BridgeReply<CommandResult> =
                BridgeReply.Answered(CommandResult(id = 1L, status = CommandResult.Status.STATUS_OK))
        }
    }

    private val requests = FakeRequests()
    private val health = MutableStateFlow(BridgeHealth.INITIAL)
    private val enabled = MutableStateFlow(false)
    private val resume = ResumeSignal()
    private var nowNs = 5_000_000_000L

    private fun up(session: Long) = BridgeHealth(BridgeState.UP, sessionId = session)

    private fun TestScope.start() {
        val pusher = ResearchModePusher(health, enabled, requests, resume) { nowNs }
        backgroundScope.launch { pusher.run() }
        runCurrent()
    }

    @Test
    fun nothingIsSentWhileTheBridgeIsDown() = runTest {
        enabled.value = true
        start()
        health.value = BridgeHealth(BridgeState.DOWN)
        advanceTimeBy(60_000L)
        assertTrue(requests.pushes.isEmpty())
    }

    @Test
    fun theSettingIsPushedOnConnectWithTheBootClockStamp() = runTest {
        enabled.value = true
        start()
        health.value = up(1L)
        runCurrent()

        val push = requests.pushes.single()
        assertTrue(push.on)
        assertEquals(nowNs, push.sent_elapsed_ns)
        assertEquals(ResearchModePusher.VALID_MS, push.valid_ms)
        assertFalse(requests.readOnly.single())
    }

    @Test
    fun onIsPushedOnceAndHoldsUntilTheSessionEnds() = runTest {
        enabled.value = true
        start()
        health.value = up(1L)
        runCurrent()
        advanceTimeBy(24L * 60 * 60 * 1_000)

        assertEquals(1, requests.pushes.size)
        // The largest uint32: the bridge reads it as "until the connection ends".
        assertEquals(-1, requests.pushes.single().valid_ms)
    }

    @Test
    fun aChangeIsPushedAtOnceAndOffIsNotRepeated() = runTest {
        enabled.value = true
        start()
        health.value = up(1L)
        runCurrent()
        enabled.value = false
        runCurrent()

        assertEquals(listOf(true, false), requests.pushes.map { it.on })
        advanceTimeBy(60L * 60 * 1_000)
        assertEquals(2, requests.pushes.size)
    }

    @Test
    fun aNewSessionGetsANewPush() = runTest {
        enabled.value = false
        start()
        health.value = up(1L)
        runCurrent()
        health.value = BridgeHealth(BridgeState.DOWN)
        runCurrent()
        health.value = up(2L)
        runCurrent()

        assertEquals(2, requests.pushes.size)
    }

    @Test
    fun aPushThatIsNotAcceptedIsTriedAgainOnANewHealthFrameOrAResumeEvent() = runTest {
        requests.reply = { BridgeReply.NotSent(BridgeReplyReasons.QUEUE_FULL) }
        enabled.value = false
        start()
        // The first frame already shows a state, so a later frame with only a new uptime shows no change.
        health.value = up(1L).copy(status = nightjar.contract.v1.Health(uptime_ms = 1))
        runCurrent()
        assertEquals(1, requests.pushes.size)

        requests.reply = {
            BridgeReply.Answered(CommandResult(id = 1L, status = CommandResult.Status.STATUS_REFUSED))
        }
        // No timer: waiting does not push again.
        advanceTimeBy(60L * 60 * 1_000)
        assertEquals(1, requests.pushes.size)

        // A health frame that shows a state change pushes again.
        // A frame with a new uptime only is not a state change.
        health.value = up(1L).copy(status = nightjar.contract.v1.Health(uptime_ms = 5))
        runCurrent()
        assertEquals(1, requests.pushes.size)
        health.value = up(1L).copy(status = nightjar.contract.v1.Health(uptime_ms = 6, masks_applied = "baseline"))
        runCurrent()
        assertEquals(2, requests.pushes.size)

        // A resume event pushes again, and an accepted push ends the tries.
        requests.reply = { FakeRequests.ok() }
        resume.fire()
        runCurrent()
        assertEquals(3, requests.pushes.size)
        resume.fire()
        health.value = up(1L).copy(status = nightjar.contract.v1.Health(uptime_ms = 9, masks_applied = "other"))
        advanceTimeBy(60L * 60 * 1_000)
        assertEquals(3, requests.pushes.size)
    }

    @Test
    fun aPushThatIsNeverAcceptedNeverRepeatsOnItsOwn() = runTest {
        requests.reply = { BridgeReply.NotSent(BridgeReplyReasons.QUEUE_FULL) }
        enabled.value = false
        start()
        health.value = up(1L)
        runCurrent()
        advanceTimeBy(24L * 60 * 60 * 1_000)
        assertEquals(1, requests.pushes.size)
    }

    @Test
    fun anUnreadableSettingIsPushedAsOff() = runTest {
        val broken = flow<Boolean> { throw IllegalStateException("cannot read") }
        val pusher = ResearchModePusher(health, broken, requests, resume) { nowNs }
        backgroundScope.launch { pusher.run() }
        health.value = up(1L)
        runCurrent()

        assertFalse(requests.pushes.single().on)
    }
}
