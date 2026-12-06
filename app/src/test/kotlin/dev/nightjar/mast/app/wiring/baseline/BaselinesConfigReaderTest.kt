package dev.nightjar.mast.app.wiring.baseline

import dev.nightjar.mast.baseline.stats.BaselineConfig
import dev.nightjar.mast.portability.RepoFiles
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Test

class BaselinesConfigReaderTest {
    private val defaults = BaselineConfig()

    @Test
    fun `the shipped config gives 3 learning days and a drift weight of 0 1`() {
        val text = RepoFiles.find("core/detection/src/main/assets/${BaselinesConfigReader.ASSET}").readText()
        val read = BaselinesConfigReader.parse(text)
        assertEquals(emptyList(), read.problems)
        assertEquals(3, read.config.learningDays)
        assertEquals(BaselineConfig.DEFAULT_LEARNING_DAYS, read.config.learningDays)
        assertEquals(0.1, read.config.ewmaAlphaPerDay)
    }

    @Test
    fun `other values in the file are used`() {
        val text = """
            id: baselines
            learning_days: 14  # two weeks
            drift: { method: ewma, alpha_per_day: 0.05, reset_on: [operator_change, sim_change] }
            metrics:
              - { id: rejects_per_hour, source: RejectReceived, unit: hour }
        """.trimIndent()
        val read = BaselinesConfigReader.parse(text)
        assertEquals(emptyList(), read.problems)
        assertEquals(14, read.config.learningDays)
        assertEquals(0.05, read.config.ewmaAlphaPerDay)
    }

    @Test
    fun `missing, broken or out of range values keep the defaults and are reported`() {
        for (text in listOf(
            "",
            "learning_days: seven\ndrift: { method: ewma }",
            "learning_days: 0\ndrift: { method: ewma, alpha_per_day: 1.5 }",
            "learning_days: 9999\ndrift: { alpha_per_day: 0 }",
            "  learning_days: 14\n  drift: { alpha_per_day: 0.05 }",
        )) {
            val read = BaselinesConfigReader.parse(text)
            assertEquals(2, read.problems.size, text)
            assertEquals(defaults.learningDays, read.config.learningDays, text)
            assertEquals(defaults.ewmaAlphaPerDay, read.config.ewmaAlphaPerDay, text)
        }
    }

    @Test
    fun `one bad value keeps only that default`() {
        val read = BaselinesConfigReader.parse("learning_days: 3\ndrift: { alpha_per_day: 2 }")
        assertEquals(3, read.config.learningDays)
        assertEquals(defaults.ewmaAlphaPerDay, read.config.ewmaAlphaPerDay)
        assertEquals(1, read.problems.size)
        assertTrue(read.problems.single().startsWith("drift.alpha_per_day"))
    }
}
