package dev.nightjar.mast.dal.api.fakes

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.ChannelState
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.provider.ModemCommand
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class FakeModemCommandChannelTest {
    private val verno = CommandOutcome.Success("TEST-1.0".encodeToByteArray())

    @Test
    fun scriptedResponseIsReturnedPerCommand() = runTest {
        val channel = FakeModemCommandChannel()
        channel.respond(ModemCommand.Verno, verno)
        channel.respond(ModemCommand.ServiceRead(3, 0x20, byteArrayOf(1)), CommandOutcome.Success(byteArrayOf(9)))

        assertThat(channel.execute(ModemCommand.Verno)).isEqualTo(verno)
        assertThat(channel.execute(ModemCommand.ServiceRead(3, 0x20, byteArrayOf(1))))
            .isEqualTo(CommandOutcome.Success(byteArrayOf(9)))
        assertThat(channel.execute(ModemCommand.ExtBuildId)).isEqualTo(CommandOutcome.Unsupported)
        assertThat(channel.commands())
            .containsExactly(
                ModemCommand.Verno,
                ModemCommand.ServiceRead(3, 0x20, byteArrayOf(1)),
                ModemCommand.ExtBuildId,
            )
            .inOrder()
    }

    @Test
    fun scriptedFailureOutcomesAreReturned() = runTest {
        val channel = FakeModemCommandChannel(defaultOutcome = CommandOutcome.Failed("no table entry"))
        channel.respond(ModemCommand.Probe, CommandOutcome.Timeout)
        channel.respond(ModemCommand.RemoteprocState, CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, "busy"))
        assertThat(channel.execute(ModemCommand.Probe)).isEqualTo(CommandOutcome.Timeout)
        assertThat(channel.execute(ModemCommand.RemoteprocState))
            .isEqualTo(CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, "busy"))
        assertThat(channel.execute(ModemCommand.SocketAudit)).isEqualTo(CommandOutcome.Failed("no table entry"))
        channel.clearResponses()
        assertThat(channel.execute(ModemCommand.Probe)).isEqualTo(CommandOutcome.Failed("no table entry"))
    }

    @Test
    fun latencyUnderTheTimeoutWaitsAndAnswers() = runTest {
        val channel = FakeModemCommandChannel()
        channel.respond(ModemCommand.Verno, verno, latency = 200.milliseconds)
        assertThat(channel.execute(ModemCommand.Verno, 1.seconds)).isEqualTo(verno)
        assertThat(currentTime).isEqualTo(200L)
    }

    @Test
    fun latencyAtOrOverTheTimeoutTimesOutAfterTheTimeout() = runTest {
        val channel = FakeModemCommandChannel()
        channel.respond(ModemCommand.Verno, verno, latency = 2.seconds)
        assertThat(channel.execute(ModemCommand.Verno, 1.seconds)).isEqualTo(CommandOutcome.Timeout)
        assertThat(currentTime).isEqualTo(1_000L)
        channel.respond(ModemCommand.Verno, verno, latency = 1.seconds)
        assertThat(channel.execute(ModemCommand.Verno, 1.seconds)).isEqualTo(CommandOutcome.Timeout)
    }

    @Test
    fun injectedFaultsGiveTimeoutRefusedAndUnavailable() = runTest {
        val channel = FakeModemCommandChannel()
        channel.respond(ModemCommand.Verno, verno)
        channel.faults.failNext("execute", FakeFault.Timeout)
        channel.faults.failNext("execute", FakeFault.Refused(RefuseReason.NOT_ALLOW_LISTED))
        channel.faults.failNext("execute", FakeFault.Unavailable)

        assertThat(channel.execute(ModemCommand.Verno)).isEqualTo(CommandOutcome.Timeout)
        assertThat((channel.execute(ModemCommand.Verno) as CommandOutcome.Refused).reason)
            .isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        assertThat((channel.execute(ModemCommand.Verno) as CommandOutcome.Refused).reason)
            .isEqualTo(RefuseReason.NOT_AVAILABLE)
        assertThat(channel.execute(ModemCommand.Verno)).isEqualTo(verno)
    }

    @Test
    fun hangWaitsForTheFullTimeout() = runTest {
        val channel = FakeModemCommandChannel()
        channel.faults.failNext("execute", FakeFault.Hang)
        assertThat(channel.execute(ModemCommand.Verno, 3.seconds)).isEqualTo(CommandOutcome.Timeout)
        assertThat(currentTime).isEqualTo(3_000L)
    }

    @Test
    fun disconnectedOrConnectingChannelRefusesAndDegradedAnswers() = runTest {
        val channel = FakeModemCommandChannel(initialState = ChannelState.DISCONNECTED)
        channel.respond(ModemCommand.Verno, verno)
        assertThat((channel.execute(ModemCommand.Verno) as CommandOutcome.Refused).reason)
            .isEqualTo(RefuseReason.NOT_AVAILABLE)
        channel.setState(ChannelState.CONNECTING)
        assertThat(channel.execute(ModemCommand.Verno)).isInstanceOf(CommandOutcome.Refused::class.java)
        channel.setState(ChannelState.DEGRADED)
        assertThat(channel.execute(ModemCommand.Verno)).isEqualTo(verno)
    }

    @Test
    fun stateFlowReportsChanges() = runTest {
        val channel = FakeModemCommandChannel()
        channel.state.test {
            assertThat(awaitItem()).isEqualTo(ChannelState.READY)
            channel.setState(ChannelState.DISCONNECTED)
            assertThat(awaitItem()).isEqualTo(ChannelState.DISCONNECTED)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun timeoutEdgeCases() = runTest {
        val channel = FakeModemCommandChannel()
        channel.respond(ModemCommand.Verno, verno)
        assertThat(channel.execute(ModemCommand.Verno, Duration.ZERO)).isEqualTo(CommandOutcome.Timeout)
        assertThat(channel.execute(ModemCommand.Verno, (-1).seconds)).isEqualTo(CommandOutcome.Timeout)
        assertFailsWith<IllegalArgumentException> { channel.execute(ModemCommand.Verno, Duration.INFINITE) }
        assertFailsWith<IllegalArgumentException> { channel.respond(ModemCommand.Verno, verno, (-1).seconds) }
    }

    @Test
    fun efsAllowListRefusesOtherAndNonCanonicalPaths() = runTest {
        val channel = FakeModemCommandChannel(efsAllowList = setOf("/nv/item_files/test"))
        channel.respond(ModemCommand.EfsRead("/nv/item_files/test/a"), CommandOutcome.Success(byteArrayOf(1)))
        assertThat(channel.execute(ModemCommand.EfsRead("/nv/item_files/test/a")))
            .isEqualTo(CommandOutcome.Success(byteArrayOf(1)))
        for (command in listOf(
            ModemCommand.EfsRead("/nv/item_files/other"),
            ModemCommand.EfsStat("/nv/item_files/test/../other"),
            ModemCommand.EfsList("/nv/item_files/testing"),
        )) {
            assertThat(
                (channel.execute(command) as CommandOutcome.Refused).reason,
            ).isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
        }
        assertFailsWith<IllegalArgumentException> { FakeModemCommandChannel(efsAllowList = setOf("relative")) }
    }

    @Test
    fun serviceReadAllowListRefusesOtherMessages() = runTest {
        val channel = FakeModemCommandChannel(serviceReadAllowList = setOf(3 to 0x20))
        channel.respond(ModemCommand.ServiceRead(3, 0x20, ByteArray(0)), CommandOutcome.Success(ByteArray(0)))
        assertThat(channel.execute(ModemCommand.ServiceRead(3, 0x20, ByteArray(0))))
            .isEqualTo(CommandOutcome.Success(ByteArray(0)))
        assertThat((channel.execute(ModemCommand.ServiceRead(3, 0x21, ByteArray(0))) as CommandOutcome.Refused).reason)
            .isEqualTo(RefuseReason.NOT_ALLOW_LISTED)
    }

    @Test
    fun maskSetIsTrackedFromSuccessfulCommandsOnly() = runTest {
        val channel = FakeModemCommandChannel()
        channel.respond(ModemCommand.ApplyMaskSet(MaskSet.EXTENDED), CommandOutcome.Failed("mask error"))
        channel.execute(ModemCommand.ApplyMaskSet(MaskSet.EXTENDED))
        assertThat(channel.activeMaskSet).isNull()

        channel.respond(ModemCommand.ApplyMaskSet(MaskSet.BASELINE), CommandOutcome.Success(ByteArray(0)))
        channel.respond(ModemCommand.RestoreMasks, CommandOutcome.Success(ByteArray(0)))
        channel.execute(ModemCommand.ApplyMaskSet(MaskSet.BASELINE))
        assertThat(channel.activeMaskSet).isEqualTo(MaskSet.BASELINE)
        channel.execute(ModemCommand.RestoreMasks)
        assertThat(channel.activeMaskSet).isNull()
    }

    @Test
    fun captureRunsUntilStopOrTheEndOfItsWindow() = runTest {
        var now = 0L
        val channel = FakeModemCommandChannel(clockMs = { now })
        val ok = CommandOutcome.Success(ByteArray(0))
        channel.respond(ModemCommand.StartCapture(60.seconds), ok)
        channel.respond(ModemCommand.StopCapture, ok)

        channel.execute(ModemCommand.StartCapture(60.seconds))
        assertThat(channel.captureRunning).isTrue()
        now = 60_000L
        assertThat(channel.captureRunning).isFalse()

        channel.execute(ModemCommand.StartCapture(60.seconds))
        channel.execute(ModemCommand.StopCapture)
        assertThat(channel.captureRunning).isFalse()
    }

    @Test
    fun successPayloadsAreCopies() = runTest {
        val payload = byteArrayOf(1)
        val channel = FakeModemCommandChannel()
        channel.respond(ModemCommand.Verno, CommandOutcome.Success(payload))
        payload[0] = 2
        val first = channel.execute(ModemCommand.Verno) as CommandOutcome.Success
        first.payload[0] = 3
        assertThat(channel.execute(ModemCommand.Verno)).isEqualTo(CommandOutcome.Success(byteArrayOf(1)))
    }

    @Test
    fun everyCallIsRecordedWithItsTimeout() = runTest {
        val channel = FakeModemCommandChannel(initialState = ChannelState.DISCONNECTED)
        channel.execute(ModemCommand.Probe, 2.seconds)
        assertThat(channel.callLog.calls.single().args).containsExactly(ModemCommand.Probe, 2.seconds).inOrder()
    }

    @Test
    fun modemRestartClearsTheMaskSetAndTheCaptureAndEndsReady() = runTest {
        val channel = FakeModemCommandChannel()
        val ok = CommandOutcome.Success(ByteArray(0))
        channel.respond(ModemCommand.ApplyMaskSet(MaskSet.BASELINE), ok)
        channel.respond(ModemCommand.StartCapture(60.seconds), ok)
        channel.execute(ModemCommand.ApplyMaskSet(MaskSet.BASELINE))
        channel.execute(ModemCommand.StartCapture(60.seconds))

        channel.modemRestart()

        assertThat(channel.state.value).isEqualTo(ChannelState.READY)
        assertThat(channel.activeMaskSet).isNull()
        assertThat(channel.captureRunning).isFalse()
        channel.execute(ModemCommand.ApplyMaskSet(MaskSet.BASELINE))
        assertThat(channel.activeMaskSet).isEqualTo(MaskSet.BASELINE)
    }

    @Test
    fun disconnectAndConnectingClearTheMaskSetButDegradedKeepsIt() = runTest {
        val channel = FakeModemCommandChannel()
        channel.respond(ModemCommand.ApplyMaskSet(MaskSet.BASELINE), CommandOutcome.Success(ByteArray(0)))
        channel.execute(ModemCommand.ApplyMaskSet(MaskSet.BASELINE))
        channel.setState(ChannelState.DEGRADED)
        assertThat(channel.activeMaskSet).isEqualTo(MaskSet.BASELINE)
        channel.setState(ChannelState.CONNECTING)
        assertThat(channel.activeMaskSet).isNull()

        channel.setState(ChannelState.READY)
        channel.execute(ModemCommand.ApplyMaskSet(MaskSet.BASELINE))
        channel.setState(ChannelState.DISCONNECTED)
        assertThat(channel.activeMaskSet).isNull()
    }

    @Test
    fun modemRestartPassesThroughDisconnectedAndConnecting() = runTest {
        val channel = FakeModemCommandChannel()
        val seen = mutableListOf<ChannelState>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { channel.state.collect { seen += it } }
        channel.modemRestart()
        job.cancel()
        assertThat(seen)
            .containsExactly(ChannelState.READY, ChannelState.DISCONNECTED, ChannelState.CONNECTING, ChannelState.READY)
            .inOrder()
    }
}
