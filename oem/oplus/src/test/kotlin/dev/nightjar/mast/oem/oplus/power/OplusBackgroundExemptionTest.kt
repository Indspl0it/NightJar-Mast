package dev.nightjar.mast.oem.oplus.power

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.test.assertFailsWith

class OplusBackgroundExemptionTest {

    private val exemption = OplusBackgroundExemption(optimizeValue = 1, backgroundValue = 2)

    @Test
    fun `reads both values from the profile item`() {
        val read = OplusBackgroundExemption.fromProfile(
            mapOf("oguard_optimize_value" to 1L, "oguard_background_value" to 2L),
        )

        assertThat(read?.optimizeValue).isEqualTo(1)
        assertThat(read?.backgroundValue).isEqualTo(2)
    }

    @Test
    fun `a missing item or a missing or out of range value gives nothing`() {
        assertThat(OplusBackgroundExemption.fromProfile(null)).isNull()
        assertThat(OplusBackgroundExemption.fromProfile(mapOf("oguard_optimize_value" to 1L))).isNull()
        assertThat(OplusBackgroundExemption.fromProfile(mapOf("oguard_background_value" to 2L))).isNull()
        assertThat(
            OplusBackgroundExemption.fromProfile(
                mapOf("oguard_optimize_value" to 4_294_967_295L, "oguard_background_value" to 2L),
            ),
        ).isNull()
    }

    @Test
    fun `the script names only the own package and reads before it writes`() {
        val script = exemption.script(PACKAGE)

        val packages = Regex("pkg_name='([^']*)'").findAll(script).map { it.groupValues[1] }.toSet()
        assertThat(packages).containsExactly(PACKAGE)
        assertThat(script.indexOf("content query")).isLessThan(script.indexOf("content update"))
        assertThat(script).contains("--bind optimize_value:i:1 --bind background_value:i:2")
        assertThat(script).contains("*\"optimize_value=1, background_value=2\"*) echo oplus_freezer=kept")
        // No row is ever added.
        assertThat(script).doesNotContain("content insert")
    }

    @Test
    fun `a row with the wanted values is re-asserted with the stock values first`() {
        val script = exemption.script(PACKAGE, stock = 0 to 0)

        val keptCase = script.substringAfter("*\"optimize_value=1, background_value=2\"*)").substringBefore(";;\n")
        val stockWrite = keptCase.indexOf("--bind optimize_value:i:0 --bind background_value:i:0")
        val wantedWrite = keptCase.indexOf("--bind optimize_value:i:1 --bind background_value:i:2")
        assertThat(stockWrite).isAtLeast(0)
        assertThat(wantedWrite).isGreaterThan(stockWrite)
        assertThat(keptCase.indexOf("oplus_freezer=reasserted")).isGreaterThan(wantedWrite)
        assertThat(keptCase).contains("oplus_freezer=failed")
        // A re-assert never prints a prior: the value that an uninstall puts back stays the first one.
        assertThat(keptCase).doesNotContain("oplus_freezer_prior=")
        assertThat(keptCase).doesNotContain("oplus_freezer=kept")
        assertThat(script).doesNotContain("content insert")
    }

    @Test
    fun `without a stock pair or with a stock pair equal to the wanted values the row is only kept`() {
        assertThat(exemption.script(PACKAGE, stock = null)).contains("echo oplus_freezer=kept")
        assertThat(exemption.script(PACKAGE, stock = 1 to 2)).contains("echo oplus_freezer=kept")
        assertThat(exemption.script(PACKAGE, stock = 1 to 2)).doesNotContain("reasserted")
    }

    @Test
    fun `the stock pair comes from the profile when both keys are present`() {
        val read = OplusBackgroundExemption.fromProfile(
            mapOf(
                "oguard_optimize_value" to 1L,
                "oguard_background_value" to 2L,
                "oguard_stock_optimize_value" to 0L,
                "oguard_stock_background_value" to 0L,
            ),
        )
        assertThat(read?.profileStock()).isEqualTo(0 to 0)
        assertThat(read?.script(PACKAGE)).contains("oplus_freezer=reasserted")

        val half = OplusBackgroundExemption.fromProfile(
            mapOf("oguard_optimize_value" to 1L, "oguard_background_value" to 2L, "oguard_stock_optimize_value" to 0L),
        )
        assertThat(half?.profileStock()).isNull()
        assertThat(half?.script(PACKAGE)).contains("oplus_freezer=kept")
    }

    @Test
    fun `an invalid package name is refused`() {
        assertFailsWith<IllegalArgumentException> { exemption.script("x.y'; reboot") }
        assertFailsWith<IllegalArgumentException> { exemption.script("nodots") }
    }

    @Test
    fun `negative values are refused`() {
        assertFailsWith<IllegalArgumentException> { OplusBackgroundExemption(-1, 2) }
        assertFailsWith<IllegalArgumentException> { OplusBackgroundExemption(1, -2) }
        assertFailsWith<IllegalArgumentException> { OplusBackgroundExemption(1, 2, -1, 0) }
        assertFailsWith<IllegalArgumentException> { OplusBackgroundExemption(1, 2, 0, null) }
    }

    @Test
    fun `reads the outcome line`() {
        assertThat(OplusBackgroundExemption.outcomeOf("0\noplus_freezer=kept\n"))
            .isEqualTo(OplusBackgroundExemption.Outcome.KEPT)
        assertThat(OplusBackgroundExemption.outcomeOf("oplus_freezer=set"))
            .isEqualTo(OplusBackgroundExemption.Outcome.SET)
        assertThat(OplusBackgroundExemption.outcomeOf("oplus_freezer=reasserted"))
            .isEqualTo(OplusBackgroundExemption.Outcome.REASSERTED)
        assertThat(OplusBackgroundExemption.outcomeOf("oplus_freezer=failed"))
            .isEqualTo(OplusBackgroundExemption.Outcome.FAILED)
        assertThat(OplusBackgroundExemption.outcomeOf("oplus_freezer=no_row"))
            .isEqualTo(OplusBackgroundExemption.Outcome.NO_ROW)
        assertThat(OplusBackgroundExemption.outcomeOf("other"))
            .isEqualTo(OplusBackgroundExemption.Outcome.UNKNOWN)
    }

    private companion object {
        const val PACKAGE = "dev.nightjar.mast"
    }

    @Test
    fun `the script prints the values from before it writes`() {
        val script = exemption.script(PACKAGE)

        assertThat(script).contains("oplus_freezer_prior=")
        assertThat(script.indexOf("oplus_freezer_prior=")).isLessThan(script.indexOf("content update"))
    }

    @Test
    fun `the prior values are read from the result line`() {
        assertThat(OplusBackgroundExemption.priorOf(mapOf("oplus_freezer_prior" to "3_0"))).isEqualTo(3 to 0)
        assertThat(OplusBackgroundExemption.priorOf(emptyMap())).isNull()
        assertThat(OplusBackgroundExemption.priorOf(mapOf("oplus_freezer_prior" to "3"))).isNull()
        assertThat(OplusBackgroundExemption.priorOf(mapOf("oplus_freezer_prior" to "a_1"))).isNull()
        assertThat(OplusBackgroundExemption.priorOf(mapOf("oplus_freezer_prior" to "-1_1"))).isNull()
        assertThat(OplusBackgroundExemption.priorOf(mapOf("oplus_freezer_prior" to "1_2_3"))).isNull()
    }
}
