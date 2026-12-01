package dev.nightjar.mast.dal.registry.probe.checks

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.provider.ModemCommand
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The over-the-air log mode check: plain radio frames give plaintext, only encrypted containers
 * with radio or network codes give encrypted, neither gives unknown (treated as encrypted and
 * checked again on each trigger event that brings modem log traffic, at most 6 checks in all, with
 * no timer). The masks are always restored.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OtaLogModeCheckTest {

    private val rig = ProbeRig()
    private val check = OtaLogModeCheck(rig.channel, rig.sources)
    private val apply = ModemCommand.ApplyMaskSet(OtaLogModeCheck.STANDARD_MASK_SET)

    @Test
    fun eachPlainRadioCodeGivesPlaintext() = runTest {
        for (code in listOf(0xB0C0, 0xB0EC, 0xB821)) {
            rig.sources.frames = flowOf(ProbeFixtures.UNRELATED, OtaLogFrame(code, wrapped = false))
            val result = check.run()
            assertThat(result.mode).isEqualTo(OtaLogMode.PLAINTEXT)
            assertThat(result.plaintextFrames).isEqualTo(1)
            assertThat(result.masksRestored).isTrue()
        }
    }

    @Test
    fun plaintextWinsOverEncryptedContainers() = runTest {
        rig.sources.frames = flowOf(ProbeFixtures.WRAPPED_LTE_NAS, ProbeFixtures.PLAIN_LTE_RRC)
        assertThat(check.run().mode).isEqualTo(OtaLogMode.PLAINTEXT)
    }

    @Test
    fun plaintextStopsListeningAtOnce() = runTest {
        rig.sources.frames = flow {
            delay(2.seconds)
            emit(ProbeFixtures.PLAIN_LTE_RRC)
            awaitCancellation()
        }
        val start = currentTime
        assertThat(check.run().mode).isEqualTo(OtaLogMode.PLAINTEXT)
        assertThat(currentTime - start).isEqualTo(2_000L)
    }

    @Test
    fun onlyEncryptedRadioContainersGiveEncrypted() = runTest {
        rig.sources.frames = flowOf(
            ProbeFixtures.WRAPPED_LTE_NAS,
            OtaLogFrame(0xB821, wrapped = true),
            ProbeFixtures.UNRELATED,
        )
        val result = check.run()
        assertThat(result.mode).isEqualTo(OtaLogMode.ENCRYPTED)
        assertThat(result.encryptedFrames).isEqualTo(2)
        assertThat(result.evidence).contains("mode encrypted")
    }

    @Test
    fun encryptedContainerWithAnotherCodeOrPlainOtherCodeIsUnknown() = runTest {
        rig.sources.frames = flowOf(
            OtaLogFrame(0x1234, wrapped = true),
            ProbeFixtures.UNRELATED,
            OtaLogFrame(0xB0E2, wrapped = false),
        )
        val result = check.run()
        assertThat(result.mode).isEqualTo(OtaLogMode.UNKNOWN)
        assertThat(result.mode.effective).isEqualTo(OtaLogMode.ENCRYPTED)
    }

    @Test
    fun silenceListensTheFullWindowThenGivesUnknown() = runTest {
        rig.sources.frames = flow { awaitCancellation() }
        val start = currentTime
        val result = check.run()
        assertThat(result.mode).isEqualTo(OtaLogMode.UNKNOWN)
        assertThat(currentTime - start).isEqualTo(10_000L)
        assertThat(result.masksRestored).isTrue()
    }

    @Test
    fun framesAfterTheWindowAreNotCounted() = runTest {
        rig.sources.frames = flow {
            delay(11.seconds)
            emit(ProbeFixtures.PLAIN_LTE_RRC)
        }
        assertThat(check.run().mode).isEqualTo(OtaLogMode.UNKNOWN)
    }

    @Test
    fun outOfRangeCodesAreIgnored() = runTest {
        rig.sources.frames = flowOf(OtaLogFrame(-1, wrapped = false), OtaLogFrame(0x1B0C0, wrapped = false))
        val result = check.run()
        assertThat(result.mode).isEqualTo(OtaLogMode.UNKNOWN)
        assertThat(result.evidence).contains("2 invalid")
    }

    @Test
    fun streamFailureGivesUnknownAndStillRestores() = runTest {
        rig.sources.throwOn += "otaLogFrames"
        val result = check.run()
        assertThat(result.mode).isEqualTo(OtaLogMode.UNKNOWN)
        assertThat(result.evidence).contains("log stream failed")
        assertThat(rig.channel.commands().last()).isEqualTo(ModemCommand.RestoreMasks)
    }

    @Test
    fun masksAreAppliedThenRestoredInOrder() = runTest {
        rig.sources.frames = flowOf(ProbeFixtures.WRAPPED_LTE_NAS)
        check.run()
        assertThat(rig.channel.commands()).containsExactly(apply, ModemCommand.RestoreMasks).inOrder()
        assertThat(rig.channel.activeMaskSet).isNull()
    }

    @Test
    fun refusedMaskSetGivesUnknownWithoutRestore() = runTest {
        rig.channel.respond(apply, CommandOutcome.Unsupported)
        val result = check.run()
        assertThat(result.mode).isEqualTo(OtaLogMode.UNKNOWN)
        assertThat(result.masksRestored).isNull()
        assertThat(rig.channel.commands()).containsExactly(apply)
        assertThat(rig.sources.calls).doesNotContain("otaLogFrames")
    }

    @Test
    fun timedOutMaskSetIsRestoredBecauseAPartMayBeApplied() = runTest {
        rig.channel.respond(apply, CommandOutcome.Success(ByteArray(0)), latency = 5.seconds)
        val result = check.run()
        assertThat(result.mode).isEqualTo(OtaLogMode.UNKNOWN)
        assertThat(result.masksRestored).isTrue()
        assertThat(rig.channel.commands()).containsExactly(apply, ModemCommand.RestoreMasks).inOrder()
    }

    @Test
    fun failedRestoreIsReported() = runTest {
        rig.channel.respond(ModemCommand.RestoreMasks, CommandOutcome.Failed("restore failed"))
        rig.sources.frames = flowOf(ProbeFixtures.PLAIN_LTE_RRC)
        val result = check.run()
        assertThat(result.mode).isEqualTo(OtaLogMode.PLAINTEXT)
        assertThat(result.masksRestored).isFalse()
        assertThat(result.evidence).contains("mask restore failed")
    }

    @Test
    fun cancellationDuringListeningStillRestoresTheMasks() = runTest {
        rig.sources.frames = flow { awaitCancellation() }
        val job = launch { check.run() }
        advanceTimeBy(3.seconds)
        runCurrent()
        job.cancel()
        job.join()
        assertThat(rig.channel.commands()).containsExactly(apply, ModemCommand.RestoreMasks).inOrder()
    }

    @Test
    fun cancellationWhileTheMaskSetIsInFlightStillRestoresTheMasks() = runTest {
        rig.channel.respond(apply, CommandOutcome.Success(ByteArray(0)), latency = 1_500.milliseconds)
        val job = launch { check.run() }
        advanceTimeBy(1.seconds)
        runCurrent()
        job.cancel()
        job.join()
        assertThat(rig.channel.commands()).containsExactly(apply, ModemCommand.RestoreMasks).inOrder()
        assertThat(rig.sources.calls).doesNotContain("otaLogFrames")
    }

    @Test
    fun twoChecksNeverOverlap() = runTest {
        rig.sources.frames = flow { awaitCancellation() }
        val first = async { check.run() }
        val second = async { check.run() }
        first.await()
        second.await()
        assertThat(rig.channel.commands())
            .containsExactly(apply, ModemCommand.RestoreMasks, apply, ModemCommand.RestoreMasks)
            .inOrder()
        assertThat(currentTime).isEqualTo(20_000L)
    }

    @Test
    fun recheckRunsOnceAtStartAndThenOncePerTriggerWhileUnknown() = runTest {
        rig.sources.frames = flow { awaitCancellation() }
        val triggers = MutableSharedFlow<Unit>()
        val attemptTimes = mutableListOf<Long>()
        val job = launch { check.recheckUntilKnown(triggers, onAttempt = { attemptTimes += currentTime }) }
        runCurrent()
        // The first check runs at once and listens 10 seconds. No timer runs another.
        // The window ends at 10 s. advanceTimeBy stops before a task at the end time.
        advanceTimeBy(10_000L)
        runCurrent()
        assertThat(attemptTimes).containsExactly(10_000L)
        advanceTimeBy(3_600_000L)
        assertThat(attemptTimes).hasSize(1)

        triggers.emit(Unit)
        advanceTimeBy(10_000L)
        runCurrent()
        assertThat(attemptTimes).hasSize(2)
        job.cancel()
    }

    @Test
    fun recheckStopsAfterTheMostAttempts() = runTest {
        rig.sources.frames = flow { }
        var attempts = 0
        val triggers = flow { repeat(20) { emit(Unit) } }
        val result = check.recheckUntilKnown(triggers, onAttempt = { attempts++ })
        assertThat(result.mode).isEqualTo(OtaLogMode.UNKNOWN)
        assertThat(attempts).isEqualTo(OtaLogModeCheck.MAX_RECHECKS)
    }

    @Test
    fun recheckStopsAtTheFirstKnownMode() = runTest {
        var attempts = 0
        rig.sources.frames = flow {
            attempts++
            if (attempts >= 2) emit(ProbeFixtures.WRAPPED_LTE_NAS)
        }
        val seen = mutableListOf<OtaLogMode>()
        val result = check.recheckUntilKnown(flowOf(Unit, Unit, Unit), onAttempt = { seen += it.mode })
        assertThat(result.mode).isEqualTo(OtaLogMode.ENCRYPTED)
        assertThat(seen).containsExactly(OtaLogMode.UNKNOWN, OtaLogMode.ENCRYPTED).inOrder()
    }

    @Test
    fun recheckRejectsBadAttemptLimits() = runTest {
        val none = runCatching { check.recheckUntilKnown(maxAttempts = 0) }
        assertThat(none.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        val tooMany = runCatching { check.recheckUntilKnown(maxAttempts = OtaLogModeCheck.MAX_RECHECKS + 1) }
        assertThat(tooMany.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun probeRecordsUnknownModeAsUnknownCheck() = runTest {
        rig.sources.frames = flow { awaitCancellation() }
        val report = rig.probe().run(ProbeFixtures.profile())
        assertThat(report.status(ProbeCheck.OTA_LOG_MODE)).isEqualTo(CheckStatus.UNKNOWN)
        assertThat(report.facts.otaLogMode.effective).isEqualTo(OtaLogMode.ENCRYPTED)
        assertThat(report.limits).contains(ProbeLimit.ENCRYPTED_RADIO_LOGS)
    }

    @Test
    fun probeRecordsEncryptedModeAsNotSupported() = runTest {
        rig.sources.frames = flowOf(ProbeFixtures.WRAPPED_LTE_NAS)
        val report = rig.probe().run(ProbeFixtures.profile())
        assertThat(report.status(ProbeCheck.OTA_LOG_MODE)).isEqualTo(CheckStatus.NOT_SUPPORTED)
        assertThat(report.facts.otaLogMode).isEqualTo(OtaLogMode.ENCRYPTED)
    }
}
