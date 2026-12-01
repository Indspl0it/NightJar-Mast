package dev.nightjar.mast.enforcement.mechanisms.selection

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ChannelBandsTest {
    @Test
    fun `an LTE channel belongs to the band of its range`() {
        // One channel in the middle of each band that Indian networks use, from the 3GPP table.
        assertThat(ChannelBands.lteBandOf(100)).isEqualTo(1)
        assertThat(ChannelBands.lteBandOf(1300)).isEqualTo(3)
        assertThat(ChannelBands.lteBandOf(2850)).isEqualTo(7)
        assertThat(ChannelBands.lteBandOf(3500)).isEqualTo(8)
        assertThat(ChannelBands.lteBandOf(6300)).isEqualTo(20)
        assertThat(ChannelBands.lteBandOf(38400)).isEqualTo(39)
        assertThat(ChannelBands.lteBandOf(39000)).isEqualTo(40)
        assertThat(ChannelBands.lteBandOf(40000)).isEqualTo(41)
    }

    @Test
    fun `the first and last channel of a band are in it, and the next one is not`() {
        assertThat(ChannelBands.lteBandOf(0)).isEqualTo(1)
        assertThat(ChannelBands.lteBandOf(599)).isEqualTo(1)
        assertThat(ChannelBands.lteBandOf(600)).isEqualTo(2)
        assertThat(ChannelBands.lteBandOf(1949)).isEqualTo(3)
        assertThat(ChannelBands.lteBandOf(1950)).isEqualTo(4)
    }

    @Test
    fun `a channel in a gap or beyond the table has no band`() {
        assertThat(ChannelBands.lteBandOf(4950)).isNull()
        assertThat(ChannelBands.lteBandOf(20_000)).isNull()
        assertThat(ChannelBands.lteBandOf(-1)).isNull()
        assertThat(ChannelBands.lteBandOf(Int.MAX_VALUE)).isNull()
    }

    @Test
    fun `the LTE ranges do not overlap, so a channel has one band`() {
        val seen = HashMap<Int, Int>()
        for (earfcn in 0..70_650) {
            val band = ChannelBands.lteBandOf(earfcn) ?: continue
            assertThat(ChannelBands.bandsOf("lte", earfcn)).containsExactly(band)
            seen[band] = (seen[band] ?: 0) + 1
        }
        assertThat(seen.keys).isEqualTo(ChannelBands.LTE_BANDS)
    }

    @Test
    fun `an NR channel number gives its frequency on each raster`() {
        assertThat(ChannelBands.nrFrequencyKhz(0)).isEqualTo(0L)
        assertThat(ChannelBands.nrFrequencyKhz(422_000)).isEqualTo(2_110_000L)
        assertThat(ChannelBands.nrFrequencyKhz(600_000)).isEqualTo(3_000_000L)
        assertThat(ChannelBands.nrFrequencyKhz(632_628)).isEqualTo(3_489_420L)
        assertThat(ChannelBands.nrFrequencyKhz(2_016_667)).isEqualTo(24_250_080L)
        assertThat(ChannelBands.nrFrequencyKhz(3_279_165)).isEqualTo(99_999_960L)
        assertThat(ChannelBands.nrFrequencyKhz(3_279_166)).isNull()
        assertThat(ChannelBands.nrFrequencyKhz(-1)).isNull()
    }

    @Test
    fun `an NR channel gets every band that holds its frequency`() {
        // 3.49 GHz and 3.6 GHz: n78 sits inside n77.
        assertThat(ChannelBands.nrBandsOf(632_628)).containsExactly(77, 78)
        // 3.6 GHz is also inside n48 (3550-3700 MHz).
        assertThat(ChannelBands.nrBandsOf(640_000)).containsExactly(48, 77, 78)
        // 2.11 GHz: n1, and the n65 and n66 bands that start at the same frequency.
        assertThat(ChannelBands.nrBandsOf(422_000)).containsExactly(1, 65, 66)
        // 885 MHz: n5 and n26.
        assertThat(ChannelBands.nrBandsOf(177_000)).containsExactly(5, 26)
        // 4.7 GHz: only n79.
        assertThat(ChannelBands.nrBandsOf(713_333)).containsExactly(79)
        // 3.7 GHz: n77, n78 and n48.
        assertThat(ChannelBands.nrBandsOf(646_666)).containsExactly(48, 77, 78)
    }

    @Test
    fun `an NR channel in no band gives an empty set`() {
        assertThat(ChannelBands.nrBandsOf(100)).isEmpty()
        assertThat(ChannelBands.nrBandsOf(-5)).isEmpty()
    }

    @Test
    fun `an unknown network type has no bands`() {
        assertThat(ChannelBands.bandsOf("gsm", 100)).isEmpty()
        assertThat(ChannelBands.allBands("umts")).isEmpty()
        assertThat(ChannelBands.allBands("lte")).isEqualTo(ChannelBands.LTE_BANDS)
        assertThat(ChannelBands.allBands("nr")).isEqualTo(ChannelBands.NR_BANDS)
    }
}
