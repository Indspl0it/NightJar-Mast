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
            "INFO_ONLY",
        ).inOrder()
    }

    @Test
    fun userVerdictHasExactlyTheThreeAnswers() {
        assertThat(UserVerdict.entries.map { it.name })
            .containsExactly("NONE", "USEFUL", "FALSE_ALARM").inOrder()
    }
}
