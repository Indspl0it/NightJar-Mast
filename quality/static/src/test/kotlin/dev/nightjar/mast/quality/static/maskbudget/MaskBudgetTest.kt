package dev.nightjar.mast.quality.static.maskbudget

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

/** Seeded mask sets for the budget rule. Each seeded over-budget mask must fail. */
class MaskBudgetTest {

    private val budget = listOf(SsidSpan(5, 5), SsidSpan(72, 73), SsidSpan(9511, 9521))

    private fun profile(standard: String) =
        """{"profile": "seeded-test", "mask_sets": {"minimal": {}, "standard": $standard, "research": {}}}"""

    @Test
    fun seededAllLevelsMaskFails() {
        val masks = MaskSetReader.read(profile("""{"ssid_ranges": [{"first": 0, "last": 65535}]}"""), "seeded")
        val over = MaskBudget.overBudget(masks.standard, budget)
        assertThat(over).containsExactly(
            SsidSpan(0, 4), SsidSpan(6, 71), SsidSpan(74, 9510), SsidSpan(9522, 65535),
        ).inOrder()
        assertThat(MaskBudget.describe(over)).startsWith("65522 SSID(s)")
    }

    @Test
    fun missingLevelMaskMeansAllLevels() {
        val masks = MaskSetReader.read(profile("""{"ssids": [{"ssid": 6}]}"""), "seeded")
        assertThat(MaskBudget.overBudget(masks.standard, budget)).containsExactly(SsidSpan(6, 6))
    }

    @Test
    fun partialLevelsDoNotCount() {
        val standard = """{"ssid_ranges": [{"first": 0, "last": 65535, "level_mask": 30}],
            "ssids": [{"ssid": 6, "level_mask": 15}]}"""
        val masks = MaskSetReader.read(profile(standard), "seeded")
        assertThat(MaskBudget.overBudget(masks.standard, budget)).isEmpty()
    }

    @Test
    fun extraHighBitsStillCountAsAllLevels() {
        val masks = MaskSetReader.read(profile("""{"ssids": [{"ssid": 6, "level_mask": 63}]}"""), "seeded")
        assertThat(MaskBudget.overBudget(masks.standard, budget)).containsExactly(SsidSpan(6, 6))
    }

    @Test
    fun withinBudgetPasses() {
        val standard = """{"ssid_ranges": [{"first": 9511, "last": 9521, "level_mask": 31}],
            "ssids": [{"ssid": 5}, {"ssid": 72, "level_mask": 31}, {"ssid": 73}]}"""
        val masks = MaskSetReader.read(profile(standard), "seeded")
        assertThat(MaskBudget.overBudget(masks.standard, budget)).isEmpty()
    }

    @Test
    fun overlappingAndTouchingEntriesMerge() {
        val ranges = listOf(
            SsidRange(10, 20, 31), SsidRange(15, 25, 31), SsidRange(26, 26, 31), SsidRange(40, 40, 31),
        )
        assertThat(MaskBudget.allLevelSpans(ranges)).containsExactly(SsidSpan(10, 26), SsidSpan(40, 40)).inOrder()
    }

    @Test
    fun subtractHandlesEdges() {
        val spans = listOf(SsidSpan(0, 10))
        assertThat(MaskBudget.subtract(spans, listOf(SsidSpan(0, 10)))).isEmpty()
        assertThat(MaskBudget.subtract(spans, listOf(SsidSpan(0, 0), SsidSpan(10, 10))))
            .containsExactly(SsidSpan(1, 9))
        assertThat(MaskBudget.subtract(spans, listOf(SsidSpan(20, 30)))).containsExactly(SsidSpan(0, 10))
        assertThat(MaskBudget.subtract(emptyList(), listOf(SsidSpan(0, 1)))).isEmpty()
    }

    @Test
    fun emptyStandardSetIsWithinBudget() {
        val masks = MaskSetReader.read(profile("""{"base": "vendor"}"""), "seeded")
        assertThat(MaskBudget.overBudget(masks.standard, emptyList())).isEmpty()
    }

    @Test
    fun brokenProfilesAreRefusedNotPassed() {
        val broken = listOf(
            "not json at all: [",
            "[1, 2]",
            """{"mask_sets": {"standard": {}}}""",
            profile("""{"ssid_ranges": [{"first": 10, "last": 5}]}"""),
            profile("""{"ssid_ranges": [{"first": 0, "last": 70000}]}"""),
            profile("""{"ssids": [{"ssid": -1}]}"""),
            profile("""{"ssids": [{"ssid": "five"}]}"""),
            profile("""{"ssids": [{"level_mask": 31}]}"""),
            profile("""{"ssids": [{"ssid": 6, "level_mask": 4294967296}]}"""),
            profile("""{"ssids": {"ssid": 6}}"""),
            """{"profile": "x", "mask_sets": {"minimal": {}}}""",
        )
        for (text in broken) {
            assertThrows(text, MaskSetException::class.java) { MaskSetReader.read(text, "seeded") }
        }
    }
}
