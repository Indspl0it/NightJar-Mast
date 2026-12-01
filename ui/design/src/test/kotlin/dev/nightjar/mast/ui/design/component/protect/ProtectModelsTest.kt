package dev.nightjar.mast.ui.design.component.protect

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** The pure rules of the protect components: the level lines and shield switches. */
class ProtectModelsTest {

    @Test
    fun anUnknownLevelHasItsOwnLine() {
        assertThat(levelLineRes(null)).isNotEqualTo(levelLineRes(ProtectLevel.Watch))
        assertThat(ProtectLevel.entries.map(::levelLineRes).toSet()).hasSize(ProtectLevel.entries.size)
    }

    @Test
    fun anInactiveShieldIsOffAndDisabledWithItsReason() {
        val result = shieldSwitch(ShieldState.Inactive("  Needs LSPosed "))
        assertThat(result).isEqualTo(ShieldSwitch(checked = false, enabled = false, note = ShieldNote.Inactive("Needs LSPosed")))
    }

    @Test
    fun anUnknownShieldIsOffAndDisabled() {
        val result = shieldSwitch(ShieldState.Unknown)
        assertThat(result).isEqualTo(ShieldSwitch(checked = false, enabled = false, note = ShieldNote.Unknown))
    }

    @Test
    fun anAvailableShieldIsAlwaysEnabledWhateverItsValue() {
        assertThat(shieldSwitch(ShieldState.Available(on = true)))
            .isEqualTo(ShieldSwitch(checked = true, enabled = true, note = ShieldNote.None))
        assertThat(shieldSwitch(ShieldState.Available(on = false)))
            .isEqualTo(ShieldSwitch(checked = false, enabled = true, note = ShieldNote.None))
    }

    @Test
    fun shieldLinesShowTheShieldLineWhenThereIsNoNote() {
        assertThat(shieldLines("Drop networks", ShieldNote.None, null)).containsExactly("Drop networks")
    }

    @Test
    fun inactiveAndUnknownShieldsShowOnlyTheNote() {
        assertThat(shieldLines("Drop networks", ShieldNote.Inactive("Needs LSPosed"), "Needs LSPosed"))
            .containsExactly("Needs LSPosed")
        assertThat(shieldLines("Drop networks", ShieldNote.Unknown, "Cannot read")).containsExactly("Cannot read")
    }

    @Test
    fun blankShieldLinesAreDropped() {
        assertThat(shieldLines("  ", ShieldNote.None, null)).isEmpty()
        assertThat(shieldLines("", ShieldNote.Inactive(" "), " ")).isEmpty()
    }

    @Test
    fun aSwitchWithANoteReadsTheReasonAfterTheName() {
        assertThat(shieldSwitchLabel("Block 2G", null)).isEqualTo("Block 2G")
        assertThat(shieldSwitchLabel("Block 2G", " ")).isEqualTo("Block 2G")
        assertThat(shieldSwitchLabel("Block 2G", "Needs LSPosed")).isEqualTo("Block 2G. Needs LSPosed.")
    }

    @Test
    fun eachPinKindHasItsOwnShapeAndDescription() {
        assertThat(TowerPinKind.Known.shape()).isEqualTo(CellPinShape.Known)
        assertThat(TowerPinKind.New.shape()).isEqualTo(CellPinShape.New)
        assertThat(TowerPinKind.Alert.shape()).isEqualTo(CellPinShape.Incident)
        assertThat(TowerPinKind.entries.map { it.descriptionRes() }.toSet()).hasSize(TowerPinKind.entries.size)
    }

    @Test
    fun everyCellShapeHasItsOwnDescription() {
        assertThat(CellPinShape.entries.map { it.descriptionRes }.toSet()).hasSize(CellPinShape.entries.size)
    }

    @Test
    fun onlyTheNewPinShowsTheNewBadge() {
        assertThat(TowerPinKind.entries.filter { it.hasNewBadge }).containsExactly(TowerPinKind.New)
    }
}
