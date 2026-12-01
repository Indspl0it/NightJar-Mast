package dev.nightjar.mast.ui.design.component.sheet

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** The pure rules of the sheet layouts. */
class SheetModelsTest {

    @Test
    fun itemsAreTrimmedWithoutBlanksAndRepeatsIgnoringCase() {
        assertThat(cleanItems(listOf(" 2G and 3G ", "", "   ", "2g AND 3g", "Unknown cells")))
            .containsExactly("2G and 3G", "Unknown cells").inOrder()
        assertThat(cleanItems(emptyList())).isEmpty()
    }

    @Test
    fun lockdownNeedsADurationWhenDurationsAreOnOffer() {
        assertThat(lockdownHold(3, -1)).isEqualTo(LockdownHold.NoDuration)
        assertThat(lockdownHold(3, 3)).isEqualTo(LockdownHold.NoDuration)
        assertThat(lockdownHold(3, 0)).isNull()
        assertThat(lockdownHold(3, 2)).isNull()
    }

    @Test
    fun lockdownWithNoDurationsOnOfferNeedsNoSelection() {
        assertThat(lockdownHold(0, -1)).isNull()
    }

    @Test
    fun everyExportFormatHasItsOwnIconNameAndExtension() {
        assertThat(ExportFormat.entries).hasSize(3)
        assertThat(ExportFormat.entries.map { it.icon }.toSet()).hasSize(3)
        assertThat(ExportFormat.entries.map { it.nameRes }.toSet()).hasSize(3)
        assertThat(ExportFormat.entries.map { it.extensionRes }.toSet()).hasSize(3)
    }
}
