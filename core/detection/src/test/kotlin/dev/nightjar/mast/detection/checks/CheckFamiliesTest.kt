package dev.nightjar.mast.detection.checks

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.Confidence
import org.junit.Test
import java.io.File

/** The mapping of detectors to the 9 check families. */
class CheckFamiliesTest {

    // Gradle runs unit tests in the module folder.
    private val analyzerDir = File("src/main/assets/analyzers")

    private val analyzerIds: Set<String> by lazy {
        analyzerDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".yaml") }
            .map { file ->
                val text = file.readText(Charsets.UTF_8)
                checkNotNull(ID_LINE.find(text)) { "No id line in ${file.name}" }.groupValues[1]
            }
            .toSet()
    }

    private fun finding(
        analyzer: String,
        type: IncidentType,
        signalClass: SignalClass = SignalClass.MEDIUM,
        tsMs: Long = 1_000L,
    ) = Finding(
        analyzerId = analyzer,
        analyzerVersion = 1,
        sim = SimSlot(0),
        rawSeverity = RawSeverity.LOW,
        signalClass = signalClass,
        incidentType = type,
        reason = "reason",
        signalKey = "signal",
        phenomenon = "phenomenon",
        tags = emptyList(),
        clusterKey = Finding.NO_CLUSTER,
        evidenceSeqs = listOf(1L),
        gatesEvaluated = emptyList(),
        rateBased = false,
        confidence = Confidence.CONFIDENCE_MEDIUM,
        cellKey = null,
        tsElapsedNs = 0L,
        tsEpochMs = tsMs,
    )

    private fun incident(type: IncidentType, signals: List<Finding>) = Incident(
        id = IncidentId(1),
        type = type,
        verdict = Verdict.WORTH_A_LOOK,
        verdictBeforeGates = Verdict.WORTH_A_LOOK,
        sims = setOf(SimSlot(0)),
        cells = emptyList(),
        startNs = 0L,
        endNs = 0L,
        startEpochMs = 1_000L,
        endEpochMs = 1_000L,
        open = true,
        foldCount = 1,
        signals = signals,
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    @Test
    fun everyDetectorMapsToOneFamily() {
        assertThat(analyzerIds).isNotEmpty()
        for (id in analyzerIds) {
            assertWithMessage("The detector $id has no check family.")
                .that(CheckFamilies.familyOf(id)).isNotNull()
        }
    }

    @Test
    fun theTableNamesOnlyDetectorsThatExist() {
        val stale = CheckFamilies.BY_ANALYZER.keys - analyzerIds
        assertWithMessage("Detectors in the family table with no descriptor: $stale").that(stale).isEmpty()
    }

    @Test
    fun eachDetectorIsInExactlyOneFamilyList() {
        val all = CheckKind.entries.flatMap { CheckFamilies.analyzersOf(it) }
        assertThat(all).containsNoDuplicates()
        assertThat(all.toSet()).isEqualTo(CheckFamilies.BY_ANALYZER.keys)
    }

    @Test
    fun everyFamilyHasADetector() {
        for (kind in CheckKind.entries) {
            assertWithMessage("The family $kind has no detector.")
                .that(CheckFamilies.analyzersOf(kind)).isNotEmpty()
        }
    }

    @Test
    fun everyIncidentTypeThatAnyFamilyOwnsHasAFallback() {
        val notes = setOf(IncidentType.INFO_ONLY, IncidentType.DEVICE_INTEGRITY)
        for (type in IncidentType.entries - notes) {
            assertWithMessage("The incident type $type has no family.")
                .that(CheckFamilies.BY_INCIDENT_TYPE[type]).isNotNull()
        }
        for (type in notes) assertThat(CheckFamilies.BY_INCIDENT_TYPE[type]).isNull()
    }

    @Test
    fun anIncidentTakesTheFamilyOfItsStrongestFinding() {
        val weak = finding("identity_request", IncidentType.SIM_ID_REQUESTED, SignalClass.WEAK, 5_000L)
        val strong = finding("network_downgrade", IncidentType.FORCED_2G, SignalClass.STRONG, 1_000L)

        val family = CheckFamilies.familyOf(incident(IncidentType.SIM_ID_REQUESTED, listOf(weak, strong)))

        assertThat(family).isEqualTo(CheckKind.NETWORK_TYPE)
    }

    @Test
    fun theNewestFindingBreaksATieOfStrength() {
        val older = finding("null_cipher", IncidentType.ENCRYPTION_OFF, SignalClass.MEDIUM, 1_000L)
        val newer = finding("weaker_2g_cipher", IncidentType.ENCRYPTION_OFF, SignalClass.MEDIUM, 2_000L)

        assertThat(CheckFamilies.familyOf(incident(IncidentType.ENCRYPTION_OFF, listOf(newer, older))))
            .isEqualTo(CheckKind.ENCRYPTION)
    }

    @Test
    fun anIncidentWithoutFindingsUsesItsType() {
        assertThat(CheckFamilies.familyOf(incident(IncidentType.MODEM_CRASHED, emptyList())))
            .isEqualTo(CheckKind.MODEM)
        assertThat(CheckFamilies.familyOf(incident(IncidentType.LOCATION_REQUESTED, emptyList())))
            .isEqualTo(CheckKind.LOCATION_REQUESTS)
    }

    @Test
    fun aFindingOfAnUnlistedDetectorFallsBackToItsIncidentType() {
        val unknown = finding("a_future_detector", IncidentType.SERVICE_DROPPED)

        assertThat(CheckFamilies.familyOf(unknown)).isEqualTo(CheckKind.SERVICE)
        assertThat(CheckFamilies.familyOf(incident(IncidentType.SERVICE_DROPPED, listOf(unknown))))
            .isEqualTo(CheckKind.SERVICE)
    }

    @Test
    fun theReasonTypeDecidesForADetectorWithReasonsOfTwoFamilies() {
        val reject = finding("auth_failure_burst", IncidentType.LOCKED_OUT, SignalClass.STRONG)
        val burst = finding("auth_failure_burst", IncidentType.SIM_ID_REQUESTED, SignalClass.STRONG)
        val note = finding("auth_failure_burst", IncidentType.INFO_ONLY, SignalClass.WEAK)

        assertThat(CheckFamilies.familyOf(reject)).isEqualTo(CheckKind.SERVICE)
        assertThat(CheckFamilies.familyOf(burst)).isEqualTo(CheckKind.IDENTITY_REQUESTS)
        // A note reason falls back to the family of its detector.
        assertThat(CheckFamilies.familyOf(note)).isEqualTo(CheckKind.IDENTITY_REQUESTS)
    }

    @Test
    fun aNoteHasNoFamilyAndFlagsNoCheck() {
        val note = finding("identity_request", IncidentType.INFO_ONLY, SignalClass.WEAK)

        assertThat(CheckFamilies.familyOf(incident(IncidentType.INFO_ONLY, listOf(note)))).isNull()
        assertThat(CheckFamilies.familyOf(incident(IncidentType.DEVICE_INTEGRITY, emptyList()))).isNull()
    }

    private companion object {
        val ID_LINE = Regex("(?m)^id:\\s*(\\S+)")
    }
}
