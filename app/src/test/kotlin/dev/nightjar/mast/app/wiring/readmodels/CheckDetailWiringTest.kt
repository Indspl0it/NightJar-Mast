package dev.nightjar.mast.app.wiring.readmodels

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.mute.ActiveMutes
import dev.nightjar.mast.alerts.mute.MuteLog
import dev.nightjar.mast.alerts.mute.MuteRecord
import dev.nightjar.mast.alerts.mute.MuteRepository
import dev.nightjar.mast.alerts.mute.MuteSource
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckMute
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.CheckSummary
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.read.DetectorSource
import dev.nightjar.mast.core.api.read.DetectorState
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.StatusSummary
import dev.nightjar.mast.core.api.read.UnavailableReason
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.service.detection.FeatureAvailability
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.checks.CheckFamilies
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class CheckDetailWiringTest {
    private val base = 1_700_000_000_000L
    private val hour = 60L * 60L * 1_000L

    private val serving = CapabilityId("obs.cell.serving")
    private val hal3 = CapabilityId("obs.hal3.security_algorithms")
    private val rrc = CapabilityId("obs.rrc.security_mode")
    private val sib = CapabilityId("obs.sib.content")
    private val lsposed = CapabilityId("sys.lsposed.phone")
    private val oem = CapabilityId("oem.fakebs.blocked_event")

    private fun works() = Availability(AvailabilityStatus.AVAILABLE, "cap_ok", null, AvailabilityConfidence.PROBED)
    private fun missing() = Availability(AvailabilityStatus.UNAVAILABLE, "cap_missing", null, AvailabilityConfidence.PROBED)

    @Test
    fun theSourceIsTheFirstWorkingCapabilityByItsCatalogTiers() {
        val needs = CapabilityRequirement(any = setOf(rrc, hal3))
        // Encrypted modem logs: only the security events work.
        assertThat(StoreCheckDetailReader.sourceOf(needs, mapOf(rrc to missing(), hal3 to works()), Tier.T1, null))
            .isEqualTo(DetectorSource.SECURITY_EVENTS)
        // Plain modem logs work first.
        assertThat(StoreCheckDetailReader.sourceOf(needs, mapOf(rrc to works(), hal3 to works()), Tier.T2, null))
            .isEqualTo(DetectorSource.MODEM_LOGS)
        assertThat(StoreCheckDetailReader.sourceOf(CapabilityRequirement(all = setOf(serving)), mapOf(serving to works()), Tier.T1, null))
            .isEqualTo(DetectorSource.ANDROID_RADIO)
        assertThat(StoreCheckDetailReader.sourceOf(CapabilityRequirement(all = setOf(oem)), emptyMap(), Tier.T1, oem))
            .isEqualTo(DetectorSource.FRAMEWORK)
        assertThat(StoreCheckDetailReader.sourceOf(CapabilityRequirement(all = setOf(lsposed)), emptyMap(), Tier.T1, lsposed))
            .isEqualTo(DetectorSource.FRAMEWORK)
        // Only context data: the Android radio interface.
        assertThat(StoreCheckDetailReader.sourceOf(CapabilityRequirement(), emptyMap(), null, null))
            .isEqualTo(DetectorSource.ANDROID_RADIO)
    }

    @Test
    fun theUnavailableReasonFollowsTheBlockingCapability() {
        fun blocked(id: CapabilityId, status: AvailabilityStatus, level: InstallLevel?) =
            FeatureAvailability.Unavailable(id, status, "cap_reason", level)

        assertThat(StoreCheckDetailReader.unavailableReason(blocked(lsposed, AvailabilityStatus.NEEDS_INSTALL, InstallLevel.L3), Tier.T1))
            .isEqualTo(UnavailableReason.NEEDS_LSPOSED)
        assertThat(StoreCheckDetailReader.unavailableReason(blocked(oem, AvailabilityStatus.NEEDS_INSTALL, null), Tier.T1))
            .isEqualTo(UnavailableReason.NEEDS_LSPOSED)
        assertThat(
            StoreCheckDetailReader.unavailableReason(
                blocked(CapabilityId("sys.boot_module"), AvailabilityStatus.NEEDS_INSTALL, InstallLevel.L2),
                Tier.T1,
            ),
        ).isEqualTo(UnavailableReason.NEEDS_BOOT_MODULE)
        // Encrypted modem logs and a capability from plain modem log messages.
        assertThat(StoreCheckDetailReader.unavailableReason(blocked(sib, AvailabilityStatus.UNAVAILABLE, null), Tier.T1))
            .isEqualTo(UnavailableReason.NEEDS_PLAINTEXT_MODEM_LOGS)
        // No modem port at all: nothing to enable.
        assertThat(StoreCheckDetailReader.unavailableReason(blocked(sib, AvailabilityStatus.UNAVAILABLE, null), Tier.T5))
            .isEqualTo(UnavailableReason.NOT_ON_THIS_PHONE)
        assertThat(StoreCheckDetailReader.unavailableReason(null, null)).isEqualTo(UnavailableReason.NOT_ON_THIS_PHONE)
    }

    @Test
    fun theBundledDescriptorsGiveOneRowPerDetectorOnceTheRegistryMerged() {
        val all = File("../core/detection/src/main/assets/analyzers").listFiles().orEmpty()
            .filter { it.name.endsWith(".yaml") }
            .map { AnalyzerDescriptorYaml.decode(it.readText(Charsets.UTF_8)) }
        val own = StoreCheckDetailReader.newestOf(all, CheckFamilies.analyzersOf(CheckKind.ENCRYPTION))
        assertThat(own.map { it.id }).containsExactlyElementsIn(CheckFamilies.analyzersOf(CheckKind.ENCRYPTION)).inOrder()

        // Before the registry merged its inputs nothing shows, so unknown never reads "not on this phone".
        assertThat(StoreCheckDetailReader.rowsOf(own, emptyMap(), null) { FeatureAvailability.Unknown }).isNull()

        val running = StoreCheckDetailReader.rowsOf(own, emptyMap(), Tier.T2) { FeatureAvailability.Available() }
        assertThat(running?.map { it.detectorId }).containsExactlyElementsIn(own.map { it.id }).inOrder()
        assertThat(running?.filter { it.state == DetectorState.RUNNING }?.map { it.detectorId })
            .containsExactlyElementsIn(own.filter { it.defaultEnabled }.map { it.id })
        assertThat(running?.filter { it.state == DetectorState.OFF }?.map { it.detectorId })
            .containsExactlyElementsIn(own.filterNot { it.defaultEnabled }.map { it.id })

        val blocked = StoreCheckDetailReader.rowsOf(own, emptyMap(), Tier.T1) {
            FeatureAvailability.Unavailable(sib, AvailabilityStatus.UNAVAILABLE, "cap_reason", null)
        }
        assertThat(
            blocked?.filter { it.state == DetectorState.NOT_AVAILABLE }?.map { it.unavailableReason }?.toSet(),
        ).containsExactly(UnavailableReason.NEEDS_PLAINTEXT_MODEM_LOGS)
    }

    @Test
    fun theCheckStateIsFlaggedThenClearThenNotSeen() {
        fun summary(vararg checks: CheckSummary) =
            StatusSummary(
                verdict = checks.mapNotNull { it.verdict }.maxByOrNull { it.code },
                checks = checks.toList(),
                sims = emptyList(),
                monitoring = MonitoringState.LIVE,
                updatedMs = base,
            )

        val flagged = CheckSummary(CheckKind.ENCRYPTION, CheckState.FLAGGED, verdict = Verdict.WORTH_A_LOOK, sim = SimSlot(0))
        val clear = CheckSummary(CheckKind.ENCRYPTION, CheckState.CLEAR, sim = SimSlot(1))
        val notSeen = CheckSummary(CheckKind.ENCRYPTION, CheckState.NOT_SEEN)
        assertThat(StoreCheckDetailReader.stateOf(CheckKind.ENCRYPTION, summary(clear, flagged))).isEqualTo(CheckState.FLAGGED)
        assertThat(StoreCheckDetailReader.stateOf(CheckKind.ENCRYPTION, summary(clear))).isEqualTo(CheckState.CLEAR)
        assertThat(StoreCheckDetailReader.stateOf(CheckKind.ENCRYPTION, summary(notSeen))).isEqualTo(CheckState.NOT_SEEN)
        // A family with no result is not seen: neutral, never a fault.
        assertThat(StoreCheckDetailReader.stateOf(CheckKind.MODEM, summary(clear))).isEqualTo(CheckState.NOT_SEEN)
    }

    @Test
    fun everyFamilyMutesThroughAtLeastOneIncidentTypeAndRelatedIdsAreUnique() {
        for (kind in CheckKind.entries) {
            assertThat(CheckMutes.signalsOf(kind)).isNotEmpty()
            assertThat(CheckMutes.signalsOf(kind).all { MuteRepository.isValidSignalId(it) }).isTrue()
            assertThat(CheckRelatedFeatures.of(kind)).containsNoDuplicates()
        }
        assertThat(CheckMutes.signalsOf(CheckKind.SERVICE)).containsExactly("locked_out", "service_dropped")
        assertThat(CheckFamilies.BY_INCIDENT_TYPE.size)
            .isEqualTo(CheckKind.entries.sumOf { CheckMutes.signalsOf(it).size })
    }

    @Test
    fun aFamilyReadsMutedOnlyWhenEveryTypeIsMutedForAllSims() {
        fun row(id: Long, signal: String, until: Long?, sim: SimSlot? = null) =
            MuteRecord(id = id, signalId = signal, sim = sim, mutedMs = base, untilMs = until, source = MuteSource.SETTINGS)

        val now = base + 1
        // One of the two service types muted: not muted.
        assertThat(CheckMutes.muteOf(CheckKind.SERVICE, ActiveMutes(true, listOf(row(1, "locked_out", null))), now)).isNull()
        // A one-SIM mute does not mute the check.
        assertThat(CheckMutes.muteOf(CheckKind.ENCRYPTION, ActiveMutes(true, listOf(row(1, "encryption_off", null, SimSlot(0)))), now))
            .isNull()
        // Both types: the check ends with the first type that ends.
        val both = ActiveMutes(true, listOf(row(1, "locked_out", base + 2 * hour), row(2, "service_dropped", base + hour)))
        assertThat(CheckMutes.muteOf(CheckKind.SERVICE, both, now)).isEqualTo(CheckMute(base + hour))
        // No end on every type: until unmuted.
        val forever = ActiveMutes(true, listOf(row(1, "locked_out", null), row(2, "service_dropped", null)))
        assertThat(CheckMutes.muteOf(CheckKind.SERVICE, forever, now)).isEqualTo(CheckMute(null))
        // An ended mute and an unknown mute state read not muted.
        assertThat(CheckMutes.muteOf(CheckKind.ENCRYPTION, ActiveMutes(true, listOf(row(1, "encryption_off", base + hour))), base + hour))
            .isNull()
        assertThat(CheckMutes.muteOf(CheckKind.ENCRYPTION, ActiveMutes.UNKNOWN, now)).isNull()
    }

    @Test
    fun muteAndUnmuteWriteEveryTypeOfTheFamily() = runTest {
        val log = MemoryMuteLog()
        val repo = repo(log)
        val control = RepositoryCheckMuteControl(repository = { repo }, nowMs = { base + testScheduler.currentTime })

        assertThat(control.mute(CheckKind.SERVICE, base + hour)).isTrue()
        runCurrent()
        assertThat(log.rows.value.map { it.signalId }).containsExactly("locked_out", "service_dropped")
        assertThat(log.rows.value.all { it.sim == null && it.untilMs == base + hour }).isTrue()
        assertThat(CheckMutes.muteOf(CheckKind.SERVICE, repo.active.value, base)).isEqualTo(CheckMute(base + hour))

        assertThat(control.unmute(CheckKind.SERVICE)).isTrue()
        runCurrent()
        assertThat(log.rows.value.all { it.unmutedMs != null }).isTrue()
        assertThat(CheckMutes.muteOf(CheckKind.SERVICE, repo.active.value, base)).isNull()
    }

    @Test
    fun aFailedWriteIsReportedAndNotRetried() = runTest {
        val log = MemoryMuteLog().apply { failInsert = true }
        val repo = repo(log)
        val control = RepositoryCheckMuteControl(repository = { repo }, nowMs = { base })

        assertThat(control.mute(CheckKind.ENCRYPTION, null)).isFalse()
        assertThat(log.inserts).isEqualTo(1)
    }

    private fun TestScope.repo(log: MemoryMuteLog): MuteRepository {
        val repo = MuteRepository(log, backgroundScope) { base + testScheduler.currentTime }
        repo.start()
        runCurrent()
        return repo
    }

    private class MemoryMuteLog : MuteLog {
        val rows = MutableStateFlow<List<MuteRecord>>(emptyList())
        var failInsert = false
        var inserts = 0
        private var nextId = 1L

        override suspend fun insert(record: MuteRecord): Long {
            inserts++
            if (failInsert) throw IOException("insert fails")
            val id = nextId++
            rows.value = rows.value + record.copy(id = id)
            return id
        }

        override suspend fun unmute(id: Long, unmutedMs: Long): Boolean {
            val row = rows.value.firstOrNull { it.id == id } ?: return false
            rows.value = rows.value.map { if (it.id == id) row.copy(unmutedMs = unmutedMs) else it }
            return true
        }

        override fun observeAll(): Flow<List<MuteRecord>> = rows
    }
}
