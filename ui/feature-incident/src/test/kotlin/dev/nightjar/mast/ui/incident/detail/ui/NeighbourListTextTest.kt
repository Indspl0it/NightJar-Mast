package dev.nightjar.mast.ui.incident.detail.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.incident.R
import nightjar.contract.v1.NetType
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The sub line of an empty neighbour list: the cell ID and the SIBs of the network type. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
class NeighbourListTextTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `each network type names its own SIBs`() {
        assertThat(neighbourSibRes(NetType.NET_TYPE_LTE)).isEqualTo(R.string.incident_sib_lte)
        assertThat(neighbourSibRes(NetType.NET_TYPE_NR_SA)).isEqualTo(R.string.incident_sib_nr)
        assertThat(neighbourSibRes(NetType.NET_TYPE_UMTS)).isEqualTo(R.string.incident_sib_umts)
        assertThat(neighbourSibRes(NetType.NET_TYPE_GSM)).isEqualTo(R.string.incident_sib_gsm)
        assertThat(neighbourSibRes(NetType.NET_TYPE_UNSPECIFIED)).isNull()
    }

    @Test
    fun `the line shows the cell ID and the empty SIBs`() {
        assertThat(neighbourDetail(context, "no_neighbours", 3574743040L, NetType.NET_TYPE_LTE))
            .isEqualTo("CID 3574743040 · SIB4/5 empty")
        assertThat(neighbourDetail(context, "no_neighbours", 7L, NetType.NET_TYPE_GSM)).isEqualTo("CID 7 · SI2 empty")
    }

    @Test
    fun `an unknown network type shows the cell ID only and other reasons show nothing`() {
        assertThat(neighbourDetail(context, "sib_no_neighbours", 7L, null)).isEqualTo("CID 7")
        assertThat(neighbourDetail(context, "dropped_to_2g", 7L, NetType.NET_TYPE_LTE)).isNull()
        assertThat(neighbourDetail(context, "no_neighbours", null, NetType.NET_TYPE_LTE)).isNull()
    }
}
