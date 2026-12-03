package dev.nightjar.mast.detection.checks

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.read.CheckKind

/**
 * Which of the 9 check families of the status screen each detector belongs to.
 *
 * The table is data: it names each detector (by analyzer ID) once. A new detector joins a family by a
 * line in [BY_ANALYZER]. A unit test checks that every analyzer descriptor of this module has a family
 * and that the table names no analyzer that does not exist.
 *
 * The table also gives the capability needs of each family (the needs of its detectors), so the
 * status screen shows a family as "not seen" on a phone that cannot run any of its detectors.
 *
 * The family of a finding is the family of the incident type of its reason, else the family of its
 * analyzer ([familyOf]). The family of an incident is the family of
 * its strongest finding ([familyOf]). A stored incident can have no findings loaded. Then the
 * incident type decides ([BY_INCIDENT_TYPE]).
 *
 * An incident of the type "information only" or "integrity" has no family. It is a note. The status
 * screen shows it in the timeline and never flags a check for it.
 */
object CheckFamilies {

    /** The detectors of each family, by analyzer ID. */
    private val ANALYZERS_OF: Map<CheckKind, List<String>> = mapOf(
        CheckKind.ENCRYPTION to listOf(
            "null_cipher",
            "unciphered_call",
            "smc_without_aka",
            "weaker_2g_cipher",
            "session_cipher_log",
        ),
        CheckKind.NETWORK_TYPE to listOf(
            "network_downgrade",
            "modem_fake_bts_blocked",
            "presecurity_redirect",
            "sib_legacy_priority",
        ),
        CheckKind.IDENTITY_REQUESTS to listOf(
            // Its main finding is a burst of failed SIM checks that links the SIM to earlier sessions.
            "auth_failure_burst",
            "identity_request",
            "imei_before_security",
            "imsi_exposure_ratio",
            "imsi_forcing_reject",
            "suci_weakness",
            "vowifi_untrusted_wifi",
        ),
        CheckKind.LOCATION_REQUESTS to listOf(
            "location_measurement_request",
            "nfw_location_log",
            "ni_supl_init",
            "rrlp_outside_emergency",
            "silent_call",
        ),
        CheckKind.CELL_IDENTITY to listOf(
            "cloned_cell",
            "invalid_identity",
            "location_mismatch",
            "lonesome_cell",
            "lower_layer_loop",
            "network_name_anomaly",
            "short_lived_cell",
            "sib_flip_flop",
            "nitz_jump",
            "time_jump",
        ),
        CheckKind.SERVICE to listOf(
            "jamming",
            "good_radio_deregistration",
            "sim_invalid_lockout",
        ),
        CheckKind.SIM to listOf(
            "sim_swap",
            "sim_euicc_trust",
            "carrier_remote_mgmt_log",
        ),
        CheckKind.CALL_FORWARDING to listOf(
            "call_forwarding_watchdog",
        ),
        CheckKind.MODEM to listOf(
            "crash_correlator",
            "modem_client_audit",
            "pipeline_health",
            "egress_observation",
        ),
    )

    /** The family of each analyzer ID. Built once from [ANALYZERS_OF]. */
    val BY_ANALYZER: Map<String, CheckKind> = buildMap {
        for ((kind, ids) in ANALYZERS_OF) {
            for (id in ids) {
                check(put(id, kind) == null) { "The analyzer $id is in two check families." }
            }
        }
    }

    /**
     * The family of an incident type, for an incident that has no findings. A type that no family
     * owns (a note, an integrity change) is not in the table.
     */
    val BY_INCIDENT_TYPE: Map<IncidentType, CheckKind> = mapOf(
        IncidentType.ENCRYPTION_OFF to CheckKind.ENCRYPTION,
        IncidentType.FORCED_2G to CheckKind.NETWORK_TYPE,
        IncidentType.SIM_ID_REQUESTED to CheckKind.IDENTITY_REQUESTS,
        IncidentType.LOCATION_REQUESTED to CheckKind.LOCATION_REQUESTS,
        IncidentType.UNTRUSTED_TOWER to CheckKind.CELL_IDENTITY,
        IncidentType.SERVICE_DROPPED to CheckKind.SERVICE,
        IncidentType.LOCKED_OUT to CheckKind.SERVICE,
        IncidentType.SIM_COMMAND to CheckKind.SIM,
        IncidentType.FORWARDING_CHANGED to CheckKind.CALL_FORWARDING,
        IncidentType.MODEM_CRASHED to CheckKind.MODEM,
    )

    /** The analyzer IDs of [kind], in table order. */
    fun analyzersOf(kind: CheckKind): List<String> = ANALYZERS_OF[kind].orEmpty()

    /** The family of the analyzer [analyzerId], or null when the table does not list it. */
    fun familyOf(analyzerId: String): CheckKind? = BY_ANALYZER[analyzerId]

    /**
     * The family of [finding]. The incident type of its reason decides first, because one detector
     * can have reasons of two families (an authentication reject is a loss of service, an
     * authentication failure burst is about the SIM identity). A reason whose type no family owns (a
     * note) falls back to its analyzer's family. Null when neither names a family.
     */
    fun familyOf(finding: Finding): CheckKind? =
        BY_INCIDENT_TYPE[finding.incidentType] ?: BY_ANALYZER[finding.analyzerId]

    /**
     * The family of [incident], or null for a note that no family owns.
     *
     * The incident has the family of its strongest finding (the newest one on a tie). With no finding
     * of a listed analyzer, the incident type decides. An incident of type "information only" or
     * "integrity" is a note and has no family.
     */
    fun familyOf(incident: Incident): CheckKind? {
        if (incident.type == IncidentType.INFO_ONLY || incident.type == IncidentType.DEVICE_INTEGRITY) return null
        val deciding = incident.signals
            .filter { familyOf(it) != null }
            .maxWithOrNull(
                compareBy<Finding> { strength(it.signalClass) }.thenBy { it.tsEpochMs },
            )
        return deciding?.let { familyOf(it) } ?: BY_INCIDENT_TYPE[incident.type]
    }

    private fun strength(signalClass: SignalClass): Int = when (signalClass) {
        SignalClass.STRONG -> 3
        SignalClass.MEDIUM -> 2
        SignalClass.WEAK -> 1
        SignalClass.CORROBORATION -> 0
    }
}
