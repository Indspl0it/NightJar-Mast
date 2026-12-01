package dev.nightjar.mast.dal.api.capability

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class CapabilityCatalogValidationTest {

    @Test
    fun everyCatalogIdMatchesTheIdPattern() {
        CapabilityCatalog.entries.forEach { entry ->
            assertThat(CapabilityId.PATTERN.matches(entry.id.value)).isTrue()
        }
    }

    @Test
    fun everyCatalogIdIsUnique() {
        val ids = CapabilityCatalog.entries.map { it.id.value }

        assertThat(ids).containsNoDuplicates()
        assertThat(CapabilityCatalog.ids).hasSize(ids.size)
    }

    @Test
    fun everyControlExceptTheNoRadioRowsIsARadioWrite() {
        val controls = CapabilityCatalog.entries.filter { it.id.value.startsWith("ctl.") }

        assertThat(controls).isNotEmpty()
        controls.forEach { entry ->
            assertThat(entry.radioWrite).isEqualTo(entry.id.value !in NO_RADIO_CONTROLS)
        }
        assertThat(controls.map { it.id.value }).containsAtLeastElementsIn(NO_RADIO_CONTROLS)
    }

    private companion object {
        val NO_RADIO_CONTROLS = setOf(
            "ctl.backup.partitions",
            "ctl.diag.mask",
            "ctl.firewall.egress",
            "ctl.package.disable",
            "ctl.settings.bugreport_upload",
        )
    }
}
