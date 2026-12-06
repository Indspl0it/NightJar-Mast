package dev.nightjar.mast.core.api.model.detection

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class DetectionEnumsTest {

    @Test
    fun rawSeverityHasExactlyTheThreeLevels() {
        assertThat(RawSeverity.entries.map { it.name })
            .containsExactly("HIGH", "LOW", "INFO").inOrder()
    }

    @Test
    fun signalClassHasExactlyTheFourClasses() {
        assertThat(SignalClass.entries.map { it.name })
            .containsExactly("STRONG", "MEDIUM", "WEAK", "CORROBORATION").inOrder()
    }

    @Test
    fun verdictGoesFromMostToLeastSerious() {
        assertThat(Verdict.entries.map { it.name })
            .containsExactly("LIKELY_ATTACK", "WORTH_A_LOOK", "INFO").inOrder()
    }

    @Test
    fun incidentTypeHasExactlyTheListedTypes() {
        assertThat(IncidentType.entries.map { it.name }).containsExactly(
            "FORCED_2G",
            "NETWORK_DOWNGRADED",
            "ENCRYPTION_OFF",
            "SIM_ID_REQUESTED",
            "UNTRUSTED_TOWER",
            "LOCKED_OUT",
            "LOCATION_REQUESTED",
            "SIM_COMMAND",
            "FORWARDING_CHANGED",
            "MODEM_CRASHED",
            "SERVICE_DROPPED",
            "DEVICE_INTEGRITY",
        ).inOrder()
    }

    @Test
    fun incidentCategoryHasExactlyTheSevenCategoriesInChipOrder() {
        assertThat(IncidentCategory.entries.map { it.name }).containsExactly(
            "ENCRYPTION",
            "IDENTITY",
            "TOWERS",
            "NETWORK",
            "LOCATION",
            "SIM_AND_CALLS",
            "PHONE",
        ).inOrder()
    }

    @Test
    fun everyIncidentTypeHasTheCategoryOfTheAlertModel() {
        assertThat(IncidentType.entries.associateWith { it.category }).containsExactly(
            IncidentType.FORCED_2G, IncidentCategory.NETWORK,
            IncidentType.NETWORK_DOWNGRADED, IncidentCategory.NETWORK,
            IncidentType.ENCRYPTION_OFF, IncidentCategory.ENCRYPTION,
            IncidentType.SIM_ID_REQUESTED, IncidentCategory.IDENTITY,
            IncidentType.UNTRUSTED_TOWER, IncidentCategory.TOWERS,
            IncidentType.LOCKED_OUT, IncidentCategory.NETWORK,
            IncidentType.LOCATION_REQUESTED, IncidentCategory.LOCATION,
            IncidentType.SIM_COMMAND, IncidentCategory.SIM_AND_CALLS,
            IncidentType.FORWARDING_CHANGED, IncidentCategory.SIM_AND_CALLS,
            IncidentType.MODEM_CRASHED, IncidentCategory.PHONE,
            IncidentType.SERVICE_DROPPED, IncidentCategory.NETWORK,
            IncidentType.DEVICE_INTEGRITY, IncidentCategory.PHONE,
        )
    }

    @Test
    fun everyCategoryHasAtLeastOneType() {
        IncidentCategory.entries.forEach { category ->
            assertThat(category.types).isNotEmpty()
            assertThat(category.types.all { it.category == category }).isTrue()
        }
        assertThat(IncidentCategory.entries.flatMap { it.types }).containsExactlyElementsIn(IncidentType.entries)
    }

    @Test
    fun verdictGivesTheLayer() {
        assertThat(Verdict.INFO.layer).isEqualTo(AlertLayer.INFO)
        assertThat(Verdict.WORTH_A_LOOK.layer).isEqualTo(AlertLayer.ALERT)
        assertThat(Verdict.LIKELY_ATTACK.layer).isEqualTo(AlertLayer.ALERT)
    }

    @Test
    fun userVerdictHasExactlyTheThreeAnswers() {
        assertThat(UserVerdict.entries.map { it.name })
            .containsExactly("NONE", "USEFUL", "FALSE_ALARM").inOrder()
    }
}
