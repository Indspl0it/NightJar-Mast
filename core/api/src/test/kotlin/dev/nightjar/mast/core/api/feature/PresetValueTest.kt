package dev.nightjar.mast.core.api.feature

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

class PresetValueTest {

    @Test
    fun `every fixed word parses to its value`() {
        val expected = mapOf(
            "off" to PresetValue.Off,
            "on" to PresetValue.On,
            "on_where_available" to PresetValue.OnWhereAvailable,
            "shield_off" to PresetValue.ShieldOff,
            "shield_on" to PresetValue.ShieldOn,
            "suggest" to PresetValue.Suggest,
            "auto_on_likely_attack" to PresetValue.AutoOnLikelyAttack,
            "auto_on_worth_a_look" to PresetValue.AutoOnWorthALook,
            "detect" to PresetValue.Detect,
            "detect_prompt" to PresetValue.DetectPrompt,
            "block" to PresetValue.Block,
        )

        for ((text, value) in expected) {
            assertThat(PresetValue.parse(text)).isEqualTo(value)
            assertThat(value.text).isEqualTo(text)
        }
        assertThat(PresetValue.fixedValues).containsExactlyElementsIn(expected.values)
    }

    @Test
    fun `an interval parses to its duration`() {
        assertThat(PresetValue.parse("interval:15m")).isEqualTo(PresetValue.Interval(15.minutes))
        assertThat(PresetValue.parse("interval:1h 30m")).isEqualTo(PresetValue.Interval(90.minutes))
        assertThat(PresetValue.Interval(6.hours).text).isEqualTo("interval:6h")
        assertThat(PresetValue.parse("interval:1d 2h 3m 4s")).isInstanceOf(PresetValue.Interval::class.java)
        assertThat(PresetValue.parse("interval:500ms")).isInstanceOf(PresetValue.Interval::class.java)
        assertThat(PresetValue.parse("interval:0.5s")).isEqualTo(PresetValue.Interval(500.milliseconds))
    }

    @Test
    fun `a mode parses to its key`() {
        assertThat(PresetValue.parse("mode:strict")).isEqualTo(PresetValue.Mode("strict"))
        assertThat(PresetValue.Mode("travel_light").text).isEqualTo("mode:travel_light")
    }

    @Test
    fun `text that is not a preset value fails`() {
        val bad = listOf(
            "",
            "ON",
            "maybe",
            "interval:",
            "interval:0s",
            "interval:0m",
            "interval:0.0s",
            "interval:00s",
            "interval:0h 0m",
            "interval:0s 0ms",
            "interval:-5m",
            "interval:PT15M",
            "interval:soon",
            "interval:30m 1h",
            "interval:5m30s",
            "interval:1h 1h",
            "interval:1.5h 30m",
            "interval:15m ",
            "interval:1h  30m",
            "mode:",
            "mode:Strict",
            "mode:with-dash",
        )

        for (text in bad) {
            assertThat(PresetValue.parseOrNull(text)).isNull()
            assertFailsWith<IllegalArgumentException>("\"$text\" must fail") { PresetValue.parse(text) }
        }
    }

    @Test
    fun `an interval must be more than zero`() {
        assertFailsWith<IllegalArgumentException> { PresetValue.Interval(Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { PresetValue.Interval(Duration.INFINITE) }
    }

    @Test
    fun `every value reads back from its own text`() {
        val values = PresetValue.fixedValues +
            listOf(PresetValue.Interval(15.minutes), PresetValue.Interval(90.minutes), PresetValue.Mode("strict"))

        for (value in values) {
            assertThat(PresetValue.parse(value.text)).isEqualTo(value)
        }
    }
}
