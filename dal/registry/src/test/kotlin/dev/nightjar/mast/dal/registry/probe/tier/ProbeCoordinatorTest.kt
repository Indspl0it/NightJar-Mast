package dev.nightjar.mast.dal.registry.probe.tier

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.fakes.FakeFault
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.probe.checks.CheckStatus
import dev.nightjar.mast.dal.registry.probe.checks.OtaLogMode
import dev.nightjar.mast.dal.registry.probe.checks.ProbeCheck
import dev.nightjar.mast.dal.registry.probe.checks.ProbeFixtures
import dev.nightjar.mast.dal.registry.probe.checks.ProbeRig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.ModemBuildInfo
import org.junit.Test

/**
 * The probe runs on each trigger, publishes to the registry, stores the record with its diff, and
 * checks an unknown log mode again in the background.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProbeCoordinatorTest {

    private val rig = ProbeRig()
    private val registry = CapabilityRegistry()
    private val store = FakeProbeRecordStore()
    private val fingerprint = "TestMaker/tm1/tm1:16/BUILD.001/1:user/release-keys"
    private val selection = TierFixtures.selection()

    private fun coordinator(apiLevel: Int = 1): ProbeCoordinator =
        ProbeCoordinator(rig.probe(), registry, store, rig.modemInfo, apiLevel)

    private fun encrypted() {
        rig.sources.frames = flowOf(ProbeFixtures.WRAPPED_LTE_NAS)
    }

    @Test
    fun firstRunProbesPublishesAndStores() = runTest {
        encrypted()
        val result = coordinator().probeIfNeeded(fingerprint, selection)
        assertThat(result).isInstanceOf(ProbeRunResult.Ran::class.java)
        val ran = result as ProbeRunResult.Ran
        assertThat(ran.saved).isTrue()
        assertThat(ran.record.reasons).containsExactly(ReprobeReason.FIRST_RUN)
        assertThat(ran.record.diff).isEqualTo(ProbeDiff.NO_PREVIOUS)
        // Root, DIAG, encrypted logs, matched reference profile and its extension: the reference tier.
        assertThat(ran.record.tier.tier).isEqualTo(Tier.T1)
        assertThat(registry[CapabilityId("sys.root")]?.status).isEqualTo(AvailabilityStatus.AVAILABLE)
        assertThat(ProbeRecordJson.decode(store.text ?: "")).isEqualTo(ran.record)
    }

    @Test
    fun noTriggerSkipsTheProbeAndPublishesTheStoredRecord() = runTest {
        encrypted()
        coordinator().probeIfNeeded(fingerprint, selection)
        val commandsAfterFirst = rig.channel.commands().size

        val freshRegistry = CapabilityRegistry()
        val restarted = ProbeCoordinator(rig.probe(), freshRegistry, store, rig.modemInfo, 1)
        val result = restarted.probeIfNeeded(fingerprint, selection)
        assertThat(result).isInstanceOf(ProbeRunResult.Skipped::class.java)
        assertThat((result as ProbeRunResult.Skipped).record).isNotNull()
        assertThat(rig.channel.commands().size).isEqualTo(commandsAfterFirst)
        assertThat(freshRegistry[CapabilityId("sys.root")]?.status).isEqualTo(AvailabilityStatus.AVAILABLE)
        assertThat(restarted.record.value).isEqualTo(result.record)
    }

    @Test
    fun eachTriggerProbesAgainAndRecordsTheDiff() = runTest {
        encrypted()
        val c = coordinator()
        c.probeIfNeeded(fingerprint, selection)

        val os = c.probeIfNeeded("TestMaker/tm1/tm1:16/BUILD.002/1:user/release-keys", selection) as ProbeRunResult.Ran
        assertThat(os.record.reasons).containsExactly(ReprobeReason.FINGERPRINT_CHANGED)
        assertThat(os.record.diff.hasPrevious).isTrue()

        rig.modemInfo.build = ModemBuildInfo(ext_build_id = "TEST.MODEM.2.0", baseband_version = "TEST-2.0")
        val modem = c.probeIfNeeded("TestMaker/tm1/tm1:16/BUILD.002/1:user/release-keys", selection)
            as ProbeRunResult.Ran
        assertThat(modem.record.reasons).containsExactly(ReprobeReason.EXT_BUILD_ID_CHANGED)
        assertThat(modem.record.diff.entries).contains(
            DiffEntry(DiffKind.FACT, "extBuildId", ProbeFixtures.BUILD_ID, "TEST.MODEM.2.0"),
        )

        val user = c.probeIfNeeded("TestMaker/tm1/tm1:16/BUILD.002/1:user/release-keys", selection, userRequest = true)
            as ProbeRunResult.Ran
        assertThat(user.record.reasons).containsExactly(ReprobeReason.USER_REQUEST)
        assertThat(user.record.diff.unchanged).isTrue()
    }

    @Test
    fun appApiLevelChangeProbesAgain() = runTest {
        encrypted()
        coordinator(apiLevel = 1).probeIfNeeded(fingerprint, selection)
        val result = coordinator(apiLevel = 2).probeIfNeeded(fingerprint, selection) as ProbeRunResult.Ran
        assertThat(result.record.reasons).containsExactly(ReprobeReason.API_LEVEL_CHANGED)
    }

    @Test
    fun tierChangeIsInTheDiff() = runTest {
        encrypted()
        val c = coordinator()
        c.probeIfNeeded(fingerprint, selection)
        rig.sources.root = false
        val result = c.probeIfNeeded(fingerprint, selection, userRequest = true) as ProbeRunResult.Ran
        assertThat(result.record.tier.tier).isEqualTo(Tier.T4)
        assertThat(result.record.diff.entries.first()).isEqualTo(DiffEntry(DiffKind.TIER, "tier", "T1", "T4"))
    }

    @Test
    fun unreadableOrDamagedStoreCountsAsFirstRun() = runTest {
        encrypted()
        store.text = "damaged"
        val damaged = coordinator().probeIfNeeded(fingerprint, selection) as ProbeRunResult.Ran
        assertThat(damaged.record.reasons).containsExactly(ReprobeReason.FIRST_RUN)

        store.failReads = true
        val unreadable = coordinator().probeIfNeeded(fingerprint, selection) as ProbeRunResult.Ran
        assertThat(unreadable.record.reasons).containsExactly(ReprobeReason.FIRST_RUN)
    }

    @Test
    fun failedWriteIsReportedAndTheRegistryStillHasTheResults() = runTest {
        encrypted()
        store.failWrites = true
        val result = coordinator().probeIfNeeded(fingerprint, selection) as ProbeRunResult.Ran
        assertThat(result.saved).isFalse()
        assertThat(registry[CapabilityId("sys.root")]?.status).isEqualTo(AvailabilityStatus.AVAILABLE)
    }

    @Test
    fun unreadableModemBuildIsNotAChangeWhenItWasNeverRead() = runTest {
        encrypted()
        rig.modemInfo.faults.failAlways("buildInfo", FakeFault.Failed())
        val c = coordinator()
        c.probeIfNeeded(fingerprint, selection)
        assertThat(c.probeIfNeeded(fingerprint, selection)).isInstanceOf(ProbeRunResult.Skipped::class.java)
    }

    @Test
    fun unknownLogModeIsCheckedAgainAndUpdatesTierAndRecord() = runTest {
        var listens = 0
        rig.sources.frames = flow {
            listens++
            // The probe and the first background check see nothing; the second background check
            // sees an encrypted container.
            if (listens >= 3) emit(ProbeFixtures.WRAPPED_LTE_NAS) else awaitCancellation()
        }
        val c = coordinator()
        val first = c.probeIfNeeded(fingerprint, selection) as ProbeRunResult.Ran
        assertThat(first.record.report.facts.otaLogMode).isEqualTo(OtaLogMode.UNKNOWN)
        // Unknown counts as encrypted, so the reference tier still applies.
        assertThat(first.record.tier.tier).isEqualTo(Tier.T1)

        // One event that brings modem log traffic follows the first check. There is no timer.
        val result = c.recheckOtaLogModeIfUnknown(selection, flowOf(Unit))
        assertThat(result).isInstanceOf(OtaRecheckResult.Updated::class.java)
        val updated = (result as OtaRecheckResult.Updated).record
        assertThat(updated.report.facts.otaLogMode).isEqualTo(OtaLogMode.ENCRYPTED)
        assertThat(updated.report.status(ProbeCheck.OTA_LOG_MODE)).isEqualTo(CheckStatus.NOT_SUPPORTED)
        assertThat(updated.reasons).containsExactly(ReprobeReason.OTA_LOG_MODE_RECHECK)
        assertThat(updated.diff.entries).contains(DiffEntry(DiffKind.FACT, "otaLogMode", "unknown", "encrypted"))
        assertThat(c.record.value).isEqualTo(updated)
        assertThat(ProbeRecordJson.decode(store.text ?: "")).isEqualTo(updated)
    }

    @Test
    fun recheckIsNotNeededForAKnownModeOrNoRecord() = runTest {
        val c = coordinator()
        assertThat(c.recheckOtaLogModeIfUnknown(selection)).isEqualTo(OtaRecheckResult.NotNeeded)
        encrypted()
        c.probeIfNeeded(fingerprint, selection)
        assertThat(c.recheckOtaLogModeIfUnknown(selection)).isEqualTo(OtaRecheckResult.NotNeeded)
    }

    @Test
    fun recheckGivesUpAfterTheMostChecksAndKeepsTheRecord() = runTest {
        rig.sources.frames = flow { awaitCancellation() }
        val c = coordinator()
        val first = (c.probeIfNeeded(fingerprint, selection) as ProbeRunResult.Ran).record
        val start = testScheduler.currentTime
        val triggers = flow { repeat(20) { emit(Unit) } }
        val result = c.recheckOtaLogModeIfUnknown(selection, triggers)
        assertThat(result).isInstanceOf(OtaRecheckResult.StillUnknown::class.java)
        // Six checks, one at once and five on triggers, each listening 10 seconds. No timer.
        assertThat(testScheduler.currentTime - start).isEqualTo(6 * 10_000L)
        assertThat(c.record.value).isEqualTo(first)
    }

    @Test
    fun onlyOneBackgroundCheckRunsAtATime() = runTest {
        rig.sources.frames = flow { awaitCancellation() }
        val c = coordinator()
        c.probeIfNeeded(fingerprint, selection)
        val running = async { c.recheckOtaLogModeIfUnknown(selection) }
        runCurrent()
        assertThat(c.recheckOtaLogModeIfUnknown(selection)).isEqualTo(OtaRecheckResult.AlreadyRunning)
        running.await()
    }

    @Test
    fun aNewProbeDuringTheBackgroundCheckSupersedesItsResult() = runTest {
        var listens = 0
        rig.sources.frames = flow {
            listens++
            // Probe 1, background check 1 and the user probe 3 hear nothing. Check 4 hears a frame.
            if (listens >= 4) emit(ProbeFixtures.WRAPPED_LTE_NAS) else awaitCancellation()
        }
        val c = coordinator()
        val triggers = MutableSharedFlow<Unit>()
        c.probeIfNeeded(fingerprint, selection)
        val running = async { c.recheckOtaLogModeIfUnknown(selection, triggers) }
        runCurrent()
        advanceTimeBy(10_000L)
        // A user probe runs while the background check waits for its next trigger, and replaces the record.
        // The modem build changed, so the new report differs from the one that the check started for.
        rig.modemInfo.build = ModemBuildInfo(ext_build_id = "TEST.MODEM.2.0", baseband_version = "TEST-2.0")
        val fresh = c.probeIfNeeded(fingerprint, selection, userRequest = true) as ProbeRunResult.Ran
        triggers.emit(Unit)
        val result = running.await()
        assertThat(result).isInstanceOf(OtaRecheckResult.Superseded::class.java)
        assertThat(c.record.value).isEqualTo(fresh.record)
    }
}
