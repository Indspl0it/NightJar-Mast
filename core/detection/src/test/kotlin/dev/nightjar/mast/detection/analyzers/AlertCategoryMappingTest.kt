package dev.nightjar.mast.detection.analyzers

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.IncidentCategory
import dev.nightjar.mast.core.api.model.detection.IncidentCategory.ENCRYPTION
import dev.nightjar.mast.core.api.model.detection.IncidentCategory.IDENTITY
import dev.nightjar.mast.core.api.model.detection.IncidentCategory.LOCATION
import dev.nightjar.mast.core.api.model.detection.IncidentCategory.NETWORK
import dev.nightjar.mast.core.api.model.detection.IncidentCategory.PHONE
import dev.nightjar.mast.core.api.model.detection.IncidentCategory.SIM_AND_CALLS
import dev.nightjar.mast.core.api.model.detection.IncidentCategory.TOWERS
import dev.nightjar.mast.core.api.model.detection.IncidentType
import org.junit.Test
import java.io.File

/**
 * Every signal of every bundled analyzer maps to a real incident type, and that type is in the
 * category that the analyzer belongs to. A new analyzer needs an entry in [EXPECTED], so its
 * findings cannot reach the screens without a category.
 */
class AlertCategoryMappingTest {

    private val directory = File("src/main/assets/analyzers")

    private fun descriptors(): Map<String, AnalyzerDescriptor> =
        directory.listFiles().orEmpty()
            .filter { it.name.endsWith(".yaml") }
            .map { AnalyzerDescriptorYaml.decode(it.readText()) }
            .associateBy { it.id }

    /** The incident types that a descriptor can give: each signal entry, and the shorthand. */
    private fun typesOf(descriptor: AnalyzerDescriptor): Set<IncidentType> =
        (descriptor.signals.map { it.incidentType } + listOfNotNull(descriptor.incidentType)).toSet()

    @Test
    fun `every analyzer file has an expected category entry and every entry has a file`() {
        val ids = descriptors().keys
        assertThat(ids).isNotEmpty()
        assertWithMessage("analyzers without an expected category").that(ids - EXPECTED.keys).isEmpty()
        assertWithMessage("expected categories without an analyzer").that(EXPECTED.keys - ids).isEmpty()
    }

    @Test
    fun `every analyzer names at least one incident type`() {
        for ((id, descriptor) in descriptors()) {
            assertWithMessage("$id has no incident type").that(typesOf(descriptor)).isNotEmpty()
        }
    }

    @Test
    fun `the types of every analyzer are in the categories that the analyzer belongs to`() {
        for ((id, descriptor) in descriptors()) {
            val categories = typesOf(descriptor).map { it.category }.toSet()
            assertWithMessage("categories of $id").that(categories).isEqualTo(EXPECTED.getValue(id))
        }
    }

    @Test
    fun `every shorthand type and every signal type is a stored type with a category`() {
        for ((id, descriptor) in descriptors()) {
            for (type in typesOf(descriptor)) {
                assertWithMessage("$id: ${type.key}").that(IncidentType.fromKey(type.key)).isEqualTo(type)
                assertWithMessage("$id: ${type.key}").that(IncidentCategory.entries).contains(type.category)
            }
        }
    }

    @Test
    fun `every category has at least one analyzer`() {
        val used = EXPECTED.values.flatten().toSet()
        assertThat(used).containsExactlyElementsIn(IncidentCategory.entries)
    }

    private companion object {
        /** The categories of the types that each analyzer gives. */
        val EXPECTED: Map<String, Set<IncidentCategory>> = mapOf(
            "auth_failure_burst" to setOf(IDENTITY, NETWORK),
            "call_forwarding_watchdog" to setOf(SIM_AND_CALLS),
            "carrier_remote_mgmt_log" to setOf(SIM_AND_CALLS),
            "cloned_cell" to setOf(TOWERS),
            "crash_correlator" to setOf(PHONE),
            "good_radio_deregistration" to setOf(NETWORK),
            "identity_request" to setOf(IDENTITY),
            "imei_before_security" to setOf(IDENTITY),
            "imsi_exposure_ratio" to setOf(IDENTITY),
            "imsi_forcing_reject" to setOf(NETWORK),
            "invalid_identity" to setOf(TOWERS),
            "jamming" to setOf(NETWORK),
            "location_measurement_request" to setOf(LOCATION),
            "location_mismatch" to setOf(LOCATION, TOWERS),
            "lonesome_cell" to setOf(TOWERS),
            "lower_layer_loop" to setOf(NETWORK, TOWERS),
            "modem_client_audit" to setOf(PHONE),
            "modem_fake_bts_blocked" to setOf(NETWORK),
            "network_downgrade" to setOf(NETWORK, IDENTITY),
            "network_name_anomaly" to setOf(TOWERS),
            "nfw_location_log" to setOf(LOCATION),
            "ni_supl_init" to setOf(LOCATION),
            "null_cipher" to setOf(ENCRYPTION),
            "presecurity_redirect" to setOf(NETWORK),
            "rrlp_outside_emergency" to setOf(LOCATION),
            "short_lived_cell" to setOf(TOWERS),
            "sib_flip_flop" to setOf(TOWERS),
            "sib_legacy_priority" to setOf(NETWORK),
            "sim_euicc_trust" to setOf(SIM_AND_CALLS),
            "sim_invalid_lockout" to setOf(NETWORK),
            "sim_swap" to setOf(SIM_AND_CALLS),
            "smc_without_aka" to setOf(ENCRYPTION),
            "suci_weakness" to setOf(IDENTITY),
            "time_jump" to setOf(TOWERS),
            "unciphered_call" to setOf(ENCRYPTION),
            "vowifi_untrusted_wifi" to setOf(PHONE),
            "weaker_2g_cipher" to setOf(ENCRYPTION),
        )
    }
}
