package dev.nightjar.mast.policy.triggers.core

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.policy.model.AutoTrigger
import dev.nightjar.mast.policy.model.FeatureValue
import org.junit.Test
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

class OverlayValuesTest {

    @Test
    fun `preset values map to merge values or to nothing`() {
        val cases = mapOf(
            PresetValue.Off to FeatureValue.Off,
            PresetValue.ShieldOff to FeatureValue.Off,
            PresetValue.On to FeatureValue.On,
            PresetValue.OnWhereAvailable to FeatureValue.On,
            PresetValue.ShieldOn to FeatureValue.On,
            PresetValue.Block to FeatureValue.On,
            PresetValue.Suggest to FeatureValue.Suggest,
            PresetValue.AutoOnLikelyAttack to FeatureValue.Auto(AutoTrigger.LIKELY_ATTACK),
            PresetValue.AutoOnWorthALook to FeatureValue.Auto(AutoTrigger.WORTH_A_LOOK),
            PresetValue.Detect to FeatureValue.Mode("detect"),
            PresetValue.DetectPrompt to FeatureValue.Mode("detect_prompt"),
            PresetValue.Interval(6.hours) to FeatureValue.IntervalHours(6),
            PresetValue.Interval(15.minutes) to null,
            PresetValue.Interval(90.minutes) to null,
            PresetValue.Interval((FeatureValue.MAX_INTERVAL_HOURS + 1).hours) to null,
            PresetValue.Mode("strict") to FeatureValue.Mode("strict"),
            PresetValue.Mode("m" + "x".repeat(70)) to null,
        )
        for ((preset, expected) in cases) {
            assertThat(OverlayValues.featureValue(preset)).isEqualTo(expected)
        }
    }

    @Test
    fun `switch values order from off to on`() {
        val ordered = listOf(
            FeatureValue.Off,
            FeatureValue.Suggest,
            FeatureValue.Auto(AutoTrigger.LIKELY_ATTACK),
            FeatureValue.Auto(AutoTrigger.WORTH_A_LOOK),
            FeatureValue.On,
        )
        for (i in ordered.indices) {
            for (j in ordered.indices) {
                val result = OverlayValues.compareStrictness(ordered[i], ordered[j])
                assertThat(result).isEqualTo(i.compareTo(j))
            }
        }
    }

    @Test
    fun `a shorter interval is stricter and different kinds do not compare`() {
        val six = FeatureValue.IntervalHours(6)
        val one = FeatureValue.IntervalHours(1)
        assertThat(OverlayValues.compareStrictness(one, six)).isGreaterThan(0)
        assertThat(OverlayValues.compareStrictness(six, one)).isLessThan(0)
        assertThat(OverlayValues.compareStrictness(FeatureValue.Mode("a"), FeatureValue.Mode("a"))).isEqualTo(0)
        assertThat(OverlayValues.compareStrictness(FeatureValue.Mode("a"), FeatureValue.Mode("b"))).isNull()
        assertThat(OverlayValues.compareStrictness(FeatureValue.Mode("a"), FeatureValue.On)).isNull()
        assertThat(OverlayValues.compareStrictness(six, FeatureValue.Off)).isNull()
    }
}
