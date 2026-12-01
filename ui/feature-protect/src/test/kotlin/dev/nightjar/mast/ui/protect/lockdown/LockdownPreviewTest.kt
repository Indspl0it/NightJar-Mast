package dev.nightjar.mast.ui.protect.lockdown

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.AllowState
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AllowedRow
import dev.nightjar.mast.core.api.read.RadioGeneration
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.component.protect.RadioAllowance
import org.junit.Test

class LockdownPreviewTest {
    private val guard = mapOf(
        RadioGeneration.G5 to AllowState.ALLOWED,
        RadioGeneration.G4 to AllowState.ALLOWED,
        RadioGeneration.G3 to AllowState.ALLOWED,
        RadioGeneration.G2 to AllowState.BLOCKED,
    )

    private fun allowed(vararg slots: Int) =
        AllowedNow(rows = slots.map { AllowedRow(sim = SimSlot(it), generations = guard) })

    private fun rows(allowed: AllowedNow, simIndex: Int?) =
        lockdownPreviewRows(allowed, simIndex, simLabel = { "SIM $it" }, requiredText = "Required")

    @Test
    fun `lockdown allows only 4G and 5G and marks the cells that change from Prevent`() {
        val row = rows(allowed(0), null).single()
        assertThat(row.allowance[ChartNetworkType.FiveG]).isEqualTo(RadioAllowance.Allowed)
        assertThat(row.allowance[ChartNetworkType.FourG]).isEqualTo(RadioAllowance.Allowed)
        assertThat(row.allowance[ChartNetworkType.ThreeG]).isEqualTo(RadioAllowance.Blocked)
        assertThat(row.allowance[ChartNetworkType.TwoG]).isEqualTo(RadioAllowance.Blocked)
        assertThat(row.changedTypes).containsExactly(ChartNetworkType.ThreeG)
        assertThat(row.locked).isTrue()
        assertThat(row.encryptionText).isEqualTo("Required")
    }

    @Test
    fun `a generation that is not known now counts as changed`() {
        val unknown = AllowedNow(rows = listOf(AllowedRow(sim = SimSlot(0), generations = emptyMap())))
        val row = rows(unknown, null).single()
        assertThat(row.changedTypes).containsExactly(
            ChartNetworkType.FiveG,
            ChartNetworkType.FourG,
            ChartNetworkType.ThreeG,
            ChartNetworkType.TwoG,
        )
    }

    @Test
    fun `one SIM limits the preview to that SIM and a SIM that is not listed gives no row`() {
        val both = allowed(0, 1)
        assertThat(rows(both, 1).map { it.label }).containsExactly("SIM 2")
        assertThat(rows(both, null).map { it.label }).containsExactly("SIM 1", "SIM 2").inOrder()
        assertThat(rows(both, 5)).isEmpty()
    }
}
