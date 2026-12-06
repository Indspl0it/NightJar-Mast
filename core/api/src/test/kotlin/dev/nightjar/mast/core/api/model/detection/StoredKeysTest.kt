package dev.nightjar.mast.core.api.model.detection

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Stored codes and keys must match the database schema and must not depend on entry order. */
class StoredKeysTest {

    @Test
    fun verdictCodesMatchTheSchema() {
        val expected = mapOf(Verdict.INFO to 0, Verdict.WORTH_A_LOOK to 1, Verdict.LIKELY_ATTACK to 2)

        assertThat(Verdict.entries.associateWith { it.code }).isEqualTo(expected)
        expected.forEach { (verdict, code) -> assertThat(Verdict.fromCode(code)).isEqualTo(verdict) }
        assertThat(Verdict.fromCode(-1)).isNull()
        assertThat(Verdict.fromCode(3)).isNull()
    }

    @Test
    fun verdictCodeIsNotTheEntryOrder() {
        assertThat(Verdict.LIKELY_ATTACK.code).isNotEqualTo(Verdict.LIKELY_ATTACK.ordinal)
        assertThat(Verdict.INFO.code).isNotEqualTo(Verdict.INFO.ordinal)
    }

    @Test
    fun incidentTypeKeysMatchTheSchema() {
        val expected = mapOf(
            IncidentType.FORCED_2G to "forced_2g",
            IncidentType.NETWORK_DOWNGRADED to "network_downgraded",
            IncidentType.ENCRYPTION_OFF to "encryption_off",
            IncidentType.SIM_ID_REQUESTED to "sim_id_asked",
            IncidentType.UNTRUSTED_TOWER to "untrusted_tower",
            IncidentType.LOCKED_OUT to "locked_out",
            IncidentType.LOCATION_REQUESTED to "location_asked",
            IncidentType.SIM_COMMAND to "sim_command",
            IncidentType.FORWARDING_CHANGED to "forwarding_changed",
            IncidentType.MODEM_CRASHED to "modem_crashed",
            IncidentType.SERVICE_DROPPED to "service_dropped",
            IncidentType.DEVICE_INTEGRITY to "device_integrity",
        )

        assertThat(IncidentType.entries.associateWith { it.key }).isEqualTo(expected)
        expected.forEach { (type, key) -> assertThat(IncidentType.fromKey(key)).isEqualTo(type) }
        assertThat(IncidentType.fromKey("sim_id_requested")).isNull()
        assertThat(IncidentType.fromKey("INFO_ONLY")).isNull()
        assertThat(IncidentType.fromKey("")).isNull()
    }

    @Test
    fun incidentCategoryKeysRoundTripAndAreNotTheEntryOrder() {
        val expected = mapOf(
            IncidentCategory.ENCRYPTION to "encryption",
            IncidentCategory.IDENTITY to "identity",
            IncidentCategory.TOWERS to "towers",
            IncidentCategory.NETWORK to "network",
            IncidentCategory.LOCATION to "location",
            IncidentCategory.SIM_AND_CALLS to "sim_and_calls",
            IncidentCategory.PHONE to "phone",
        )

        assertThat(IncidentCategory.entries.associateWith { it.key }).isEqualTo(expected)
        expected.forEach { (category, key) -> assertThat(IncidentCategory.fromKey(key)).isEqualTo(category) }
        assertThat(IncidentCategory.fromKey("SIM_AND_CALLS")).isNull()
        assertThat(IncidentCategory.fromKey("")).isNull()
    }

    @Test
    fun userVerdictKeysMatchTheSchema() {
        assertThat(UserVerdict.NONE.key).isNull()
        assertThat(UserVerdict.USEFUL.key).isEqualTo("useful")
        assertThat(UserVerdict.FALSE_ALARM.key).isEqualTo("false_alarm")

        assertThat(UserVerdict.fromKey(null)).isEqualTo(UserVerdict.NONE)
        assertThat(UserVerdict.fromKey("useful")).isEqualTo(UserVerdict.USEFUL)
        assertThat(UserVerdict.fromKey("false_alarm")).isEqualTo(UserVerdict.FALSE_ALARM)
        assertThat(UserVerdict.fromKey("none")).isNull()
        assertThat(UserVerdict.fromKey("FALSE_ALARM")).isNull()
    }

    @Test
    fun rawSeverityKeysRoundTrip() {
        val expected = mapOf(RawSeverity.HIGH to "high", RawSeverity.LOW to "low", RawSeverity.INFO to "info")

        assertThat(RawSeverity.entries.associateWith { it.key }).isEqualTo(expected)
        expected.forEach { (severity, key) -> assertThat(RawSeverity.fromKey(key)).isEqualTo(severity) }
        assertThat(RawSeverity.fromKey("medium")).isNull()
        assertThat(RawSeverity.fromKey("HIGH")).isNull()
    }

    @Test
    fun signalClassKeysMatchTheSchemaStrengths() {
        val expected = mapOf(
            SignalClass.STRONG to "strong",
            SignalClass.MEDIUM to "medium",
            SignalClass.WEAK to "weak",
            SignalClass.CORROBORATION to "corroboration",
        )

        assertThat(SignalClass.entries.associateWith { it.key }).isEqualTo(expected)
        expected.forEach { (signalClass, key) -> assertThat(SignalClass.fromKey(key)).isEqualTo(signalClass) }
        assertThat(SignalClass.fromKey("STRONG")).isNull()
        assertThat(SignalClass.fromKey("high")).isNull()
    }

    @Test
    fun twoGPresenceIdsRoundTrip() {
        TwoGPresence.entries.forEach { assertThat(TwoGPresence.fromId(it.id)).isEqualTo(it) }
        assertThat(TwoGPresence.fromId("two_g_normal_here")).isEqualTo(TwoGPresence.TWO_G_NORMAL_HERE)
        assertThat(TwoGPresence.fromId("not_learned")).isEqualTo(TwoGPresence.NOT_LEARNED)
        assertThat(TwoGPresence.fromId("unknown")).isNull()
    }

    @Test
    fun gateIdsRoundTrip() {
        GateId.entries.forEach { assertThat(GateId.fromId(it.id)).isEqualTo(it) }
        assertThat(GateId.fromId("user_note")).isNull()
    }

    @Test
    fun anIncidentTypeKeyThatNoLongerExistsGivesNullAndNeverThrows() {
        assertThat(IncidentType.fromKey("call_untrusted_tower")).isNull()
        assertThat(IncidentType.fromKey("unusual_paging")).isNull()
        assertThat(IncidentType.fromKey(IncidentType.RETIRED_INFO_KEY)).isNull()
        assertThat(IncidentType.RETIRED_INFO_KEY).isEqualTo("info")
        assertThat(IncidentType.fromKey("")).isNull()
        assertThat(IncidentType.fromKey("UNTRUSTED_TOWER")).isNull()
    }
}
