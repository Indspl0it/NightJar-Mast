package dev.nightjar.mast.oem.oplus.ui

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.ui.UiContributionSlot
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.oem.oplus.ext.OplusExtension
import dev.nightjar.mast.oem.oplus.ril.OplusRilCapabilities
import org.junit.Test

class OplusHealthContributionTest {
    private val extension = OplusExtension(profiles = null, hooks = null, hookEvents = null, elapsedNanos = { 0L })

    @Test
    fun `contribution sits in the Health slot below the SIM cards after the LSPosed card`() {
        val contribution = OplusHealthContribution(extension)
        assertThat(contribution.slot).isEqualTo(UiContributionSlot.HEALTH_BELOW_SIM)
        assertThat(contribution.slot.id).isEqualTo(OplusHealthSummary.SLOT_ID)
        assertThat(contribution.meta.id).isEqualTo(OplusHealthSummary.CONTRIBUTION_ID)
        assertThat(contribution.meta.requires).isEmpty()
        assertThat(contribution.order).isGreaterThan(100)
    }

    @Test
    fun `an empty capability set reads off for both parts, never on`() {
        assertThat(OplusHealthSummary.fromAvailable(emptySet()))
            .isEqualTo(OplusHealthSummary(ExtraState.OFF, ExtraState.OFF))
    }

    @Test
    fun `one key-log capability is enough for the key-log part`() {
        val summary = OplusHealthSummary.fromAvailable(setOf(OplusExtension.FREQUENT_PAGING))
        assertThat(summary).isEqualTo(OplusHealthSummary(ExtraState.ON, ExtraState.OFF))
    }

    @Test
    fun `one RIL capability is enough for the RIL part`() {
        val summary = OplusHealthSummary.fromAvailable(setOf(OplusRilCapabilities.LOCK_CELL))
        assertThat(summary).isEqualTo(OplusHealthSummary(ExtraState.OFF, ExtraState.ON))
    }

    @Test
    fun `capabilities of other vendors do not count`() {
        val summary = OplusHealthSummary.fromAvailable(setOf(CapabilityId("obs.cell.identity")))
        assertThat(summary).isEqualTo(OplusHealthSummary(ExtraState.OFF, ExtraState.OFF))
    }

    @Test
    fun `the extension is not active before a profile matches, so the card draws nothing`() {
        assertThat(extension.active.value).isNull()
    }
}
