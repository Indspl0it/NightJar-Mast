package dev.nightjar.mast.ui.map.cell

import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.map.tower.TowerIdentifiers
import dev.nightjar.mast.ui.map.tower.TowerUiState
import dev.nightjar.mast.ui.map.tower.TrustSave
import nightjar.contract.v1.NetType
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rGB")
class CellIdentifierRowsTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun state(net: NetType, band: String? = null) = TowerUiState.Ready(
        cellKey = "lte:001-01:1:7",
        trusted = false,
        isNew = false,
        placeName = null,
        checks = emptyList(),
        linkedIncident = null,
        uses = emptyList(),
        claimedMetres = null,
        measuredMetres = null,
        identifiers = TowerIdentifiers(net, "404-90", 3071L, 50117L, 62, 21, null, null),
        trustSave = TrustSave.IDLE,
        nowMs = 0L,
        band = band,
    )

    private fun labels(net: NetType, band: String? = null) = identifierRows(context, state(net, band)).map { it.first }

    @Test
    fun gsmUsesLacAndBsic() {
        assertThat(labels(NetType.NET_TYPE_GSM)).containsAtLeast("Cell ID", "PLMN", "LAC", "ARFCN", "BSIC").inOrder()
        assertThat(labels(NetType.NET_TYPE_GSM)).doesNotContain("TAC")
    }

    @Test
    fun lteUsesTacAndPci() {
        assertThat(labels(NetType.NET_TYPE_LTE)).containsAtLeast("Cell ID", "PLMN", "TAC", "ARFCN", "PCI").inOrder()
    }

    @Test
    fun bandRowOnlyWhenKnown() {
        assertThat(labels(NetType.NET_TYPE_LTE)).doesNotContain("Band")
        assertThat(labels(NetType.NET_TYPE_LTE, band = "B3")).contains("Band")
    }

    @Test
    fun valuesAreRead() {
        val rows = identifierRows(context, state(NetType.NET_TYPE_GSM)).toMap()
        assertThat(rows["PLMN"]).isEqualTo("404-90")
        assertThat(rows["LAC"]).isEqualTo("3071")
        assertThat(rows["Cell ID"]).startsWith("50117")
    }
}
