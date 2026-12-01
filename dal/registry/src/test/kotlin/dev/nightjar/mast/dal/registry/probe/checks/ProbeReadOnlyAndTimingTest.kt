package dev.nightjar.mast.dal.registry.probe.checks

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.fakes.FakeFault
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.provider.ModemCommand
import dev.nightjar.mast.dal.api.provider.ModemCommandChannel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The probe sends only read-only modem commands, never a modem setting write, and ends within
 * 20 seconds even when every source hangs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProbeReadOnlyAndTimingTest {

    private val rig = ProbeRig()

    /** The read-only command set: version, build identifier, file metadata and list, mask set and restore. */
    private fun isReadOnly(command: ModemCommand): Boolean = when (command) {
        ModemCommand.Verno, ModemCommand.ExtBuildId, ModemCommand.RestoreMasks -> true
        is ModemCommand.EfsStat, is ModemCommand.EfsList, is ModemCommand.ApplyMaskSet -> true
        else -> false
    }

    @Test
    fun commandLogHoldsOnlyReadOnlyCommands() = runTest {
        rig.sources.frames = flowOf(ProbeFixtures.WRAPPED_LTE_NAS)
        val report = rig.probe().run(ProbeFixtures.profile())
        val sent = rig.channel.commands()
        assertThat(sent).isNotEmpty()
        assertThat(sent.filterNot(::isReadOnly)).isEmpty()
        assertThat(sent).containsExactly(
            ModemCommand.Verno,
            ModemCommand.ApplyMaskSet(MaskSet("standard")),
            ModemCommand.RestoreMasks,
        ).inOrder()
        assertThat(report.commandsSent).containsExactly("verno", "apply_mask_set", "restore_masks").inOrder()
        assertThat(ReadOnlyProbeCommands.ALLOWED_NAMES).containsAtLeastElementsIn(report.commandsSent)
        assertThat(report.commandsRefused).isEqualTo(0)
    }

    @Test
    fun noModemSettingIsWrittenOrDeleted() = runTest {
        rig.sources.frames = flowOf(ProbeFixtures.PLAIN_LTE_RRC)
        rig.probe().run(ProbeFixtures.profile())
        assertThat(rig.nvStore.callLog.methods()).containsNoneOf("write", "delete")
        assertThat(rig.nvStore.callLog.txns()).isEmpty()
    }

    @Test
    fun probeChannelRefusesEveryCommandOutsideTheReadOnlySet() = runTest {
        val channel = ProbeChannel(rig.channel)
        val notReadOnly = listOf(
            ModemCommand.EfsRead("/nv/item_files/test/feature_a"),
            ModemCommand.ServiceRead(1, 2, ByteArray(0)),
            ModemCommand.StartCapture(5.seconds),
            ModemCommand.StopCapture,
            ModemCommand.PartitionBackup(listOf("modemst1"), "/data/test"),
            ModemCommand.RemoteprocState,
            ModemCommand.SocketAudit,
            ModemCommand.Probe,
        )
        for (command in notReadOnly) {
            val outcome = channel.execute(command, 1.seconds)
            assertThat(outcome).isInstanceOf(CommandOutcome.Refused::class.java)
        }
        assertThat(rig.channel.commands()).isEmpty()
        assertThat(channel.refusedCount()).isEqualTo(notReadOnly.size)
        assertThat(channel.sentNames()).isEmpty()
    }

    @Test
    fun probeChannelBoundsTheCommandLog() = runTest {
        val channel = ProbeChannel(rig.channel)
        repeat(ProbeReport.MAX_COMMANDS + 5) { channel.execute(ModemCommand.Verno, 1.seconds) }
        assertThat(channel.sentNames().size).isEqualTo(ProbeReport.MAX_COMMANDS)
        assertThat(channel.droppedCount()).isEqualTo(5)
    }

    @Test
    fun probeChannelTurnsAnExceptionIntoFailed() = runTest {
        val throwing = object : ModemCommandChannel by rig.channel {
            override suspend fun execute(command: ModemCommand, timeout: Duration): CommandOutcome =
                throw IllegalStateException("channel broke")
        }
        val outcome = ProbeChannel(throwing).execute(ModemCommand.Verno, 1.seconds)
        assertThat(outcome).isEqualTo(CommandOutcome.Failed("IllegalStateException"))
    }

    @Test
    fun probeChannelBoundsAChannelThatIgnoresItsTimeout() = runTest {
        val ignoring = object : ModemCommandChannel by rig.channel {
            override suspend fun execute(command: ModemCommand, timeout: Duration): CommandOutcome = awaitCancellation()
        }
        val start = currentTime
        val outcome = ProbeChannel(ignoring).execute(ModemCommand.Verno, 2.seconds)
        assertThat(outcome).isEqualTo(CommandOutcome.Timeout)
        assertThat(currentTime - start).isEqualTo(2_000L)
    }

    @Test
    fun probeEndsWithinTwentySecondsWhenEverythingHangs() = runTest {
        rig.sources.hangAll()
        for (method in listOf("buildInfo", "qdbStatus")) rig.modemInfo.faults.failAlways(method, FakeFault.Hang)
        rig.nvStore.faults.failAlways("stat", FakeFault.Hang)
        rig.channel.faults.failAlways("execute", FakeFault.Hang)
        val start = currentTime
        val report = rig.probe(timeSource = testScheduler.timeSource).run(ProbeFixtures.profile())
        val elapsed = currentTime - start
        assertThat(elapsed).isAtMost(20_000L)
        assertThat(report.durationMs).isAtMost(20_000L)
        // Nothing that hung reads as supported.
        for (result in report.checks) {
            if (result.check != ProbeCheck.SIM_COUNT) assertThat(result.status).isEqualTo(CheckStatus.UNKNOWN)
        }
        assertThat(report.limits).contains(ProbeLimit.UNVERIFIED_CHECKS)
    }

    @Test
    fun slowestDiagChainStillEndsWithinTwentySeconds() = runTest {
        // Each command answers just before its timeout and the log stays silent for the whole window.
        val slow = 1_900.milliseconds
        val empty = CommandOutcome.Success(ByteArray(0))
        rig.channel.respond(ModemCommand.Verno, CommandOutcome.Success("V".toByteArray()), latency = slow)
        rig.channel.respond(ModemCommand.ApplyMaskSet(OtaLogModeCheck.STANDARD_MASK_SET), empty, latency = slow)
        rig.channel.respond(ModemCommand.RestoreMasks, empty, latency = slow)
        rig.sources.frames = flow { awaitCancellation() }
        val start = currentTime
        val report = rig.probe().run(ProbeFixtures.profile())
        assertThat(currentTime - start).isAtMost(20_000L)
        assertThat(report.status(ProbeCheck.DIAG)).isEqualTo(CheckStatus.SUPPORTED)
        assertThat(report.status(ProbeCheck.OTA_LOG_MODE)).isEqualTo(CheckStatus.UNKNOWN)
        assertThat(report.result(ProbeCheck.OTA_LOG_MODE).evidence).contains("masks restored")
    }

    @Test
    fun cancellingTheProbeDuringTheMaskSetRestoresTheMasks() = runTest {
        val apply = ModemCommand.ApplyMaskSet(OtaLogModeCheck.STANDARD_MASK_SET)
        rig.channel.respond(apply, CommandOutcome.Success(ByteArray(0)), latency = 1_500.milliseconds)
        val job = launch { rig.probe().run(ProbeFixtures.profile()) }
        // The version request answers at once, so at 1 s the mask set is in flight.
        advanceTimeBy(1.seconds)
        runCurrent()
        assertThat(rig.channel.commands()).containsExactly(ModemCommand.Verno, apply).inOrder()
        job.cancel()
        job.join()
        assertThat(rig.channel.commands())
            .containsExactly(ModemCommand.Verno, apply, ModemCommand.RestoreMasks)
            .inOrder()
    }

    @Test
    fun runsDoNotOverlap() = runTest {
        rig.sources.frames = flow { awaitCancellation() }
        val probe = rig.probe()
        val first = async { probe.run(ProbeFixtures.profile()) }
        val second = async { probe.run(ProbeFixtures.profile()) }
        first.await()
        second.await()
        val sent = rig.channel.commands()
        val apply = ModemCommand.ApplyMaskSet(OtaLogModeCheck.STANDARD_MASK_SET)
        assertThat(sent).containsExactly(
            ModemCommand.Verno,
            apply,
            ModemCommand.RestoreMasks,
            ModemCommand.Verno,
            apply,
            ModemCommand.RestoreMasks,
        ).inOrder()
    }

    @Test
    fun timingRejectsADiagChainLongerThanTheTotal() {
        val result = runCatching { ProbeTiming(otaListenWindow = 19.seconds) }
        assertThat(result.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        assertThat(ProbeTiming().diagChain).isAtMost(20.seconds)
    }
}
