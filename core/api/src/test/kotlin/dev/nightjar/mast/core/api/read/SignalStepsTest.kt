package dev.nightjar.mast.core.api.read

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.NetType
import org.junit.Test

class SignalStepsTest {
    private fun sample(atMs: Long, rsrp: Double) =
        CellSample(tsMs = atMs, sim = SimSlot(0), netType = NetType.NET_TYPE_LTE, rsrp = rsrp, screenOn = true)

    @Test
    fun aSampleHoldsUntilTheNextOne() {
        val steps = SignalSteps(samples = listOf(sample(1_000, -90.0), sample(5_000, -100.0)))
        assertThat(steps.heldAt(999)).isNull()
        assertThat(steps.heldAt(1_000)?.rsrp).isEqualTo(-90.0)
        assertThat(steps.heldAt(4_999)?.rsrp).isEqualTo(-90.0)
        assertThat(steps.heldAt(5_000)?.rsrp).isEqualTo(-100.0)
        assertThat(steps.heldAt(9_000_000)?.rsrp).isEqualTo(-100.0)
    }

    @Test
    fun theSampleBeforeTheSpanHoldsAtItsStart() {
        val steps = SignalSteps(samples = listOf(sample(5_000, -100.0)), before = sample(100, -80.0))
        assertThat(steps.heldAt(4_000)?.rsrp).isEqualTo(-80.0)
        assertThat(steps.heldAt(6_000)?.rsrp).isEqualTo(-100.0)
        assertThat(steps.isEmpty).isFalse()
    }

    @Test
    fun noSampleHoldsAcrossAGap() {
        val gap = TimeSpan(2_000, 3_000)
        val steps = SignalSteps(samples = listOf(sample(1_000, -90.0), sample(5_000, -100.0)), gaps = listOf(gap))
        assertThat(steps.heldAt(1_999)?.rsrp).isEqualTo(-90.0)
        assertThat(steps.heldAt(2_000)).isNull()
        assertThat(steps.heldAt(2_500)).isNull()
        // The gap ended, but nothing was reported after it yet.
        assertThat(steps.heldAt(4_000)).isNull()
        assertThat(steps.heldAt(5_000)?.rsrp).isEqualTo(-100.0)
    }

    @Test
    fun theSampleThatEndsAGapHolds() {
        val steps = SignalSteps(samples = listOf(sample(3_000, -95.0)), gaps = listOf(TimeSpan(2_000, 3_000)))
        assertThat(steps.heldAt(3_000)?.rsrp).isEqualTo(-95.0)
        assertThat(steps.heldAt(8_000)?.rsrp).isEqualTo(-95.0)
    }

    @Test
    fun noSamplesHoldNothing() {
        assertThat(SignalSteps().isEmpty).isTrue()
        assertThat(SignalSteps().heldAt(1_000)).isNull()
    }
}
