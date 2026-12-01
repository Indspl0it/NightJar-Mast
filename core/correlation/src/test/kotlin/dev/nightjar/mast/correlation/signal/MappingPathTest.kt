package dev.nightjar.mast.correlation.signal

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import org.junit.Test
import kotlin.test.assertFailsWith

/** Every signal records how its class was found: default, override or rule ID. */
class MappingPathTest {

    @Test
    fun `a merged signal lists the step of each member in time order`() {
        val signal = signalsOf(redirect(atNs = 0), netTypeDrop(atNs = MINUTE_NS)).single()
        assertThat(signal.mappingPath.map { it.line }).containsExactly(
            "default strong severity:high",
            "default medium severity:low",
        ).inOrder()
    }

    @Test
    fun `an override signal records the analyzer, version and reason`() {
        val signal = signalsOf(finding("cloned_cell", "clone_two_sites", RawSeverity.LOW, CLONED, version = 2)).single()
        assertThat(signal.mappingPath.map { it.line })
            .containsExactly("override strong analyzer:cloned_cell@2/reason:clone_two_sites")
        assertThat(signal.decidingStep.source).isEqualTo(MappingSource.OVERRIDE)
    }

    @Test
    fun `an excluded signal records why its class is not known`() {
        val signal = signalsOf(finding("no_such_analyzer", "x", RawSeverity.HIGH, FAKE_BS)).single()
        assertThat(signal.mappingPath.map { it.line }).containsExactly("unknown corroboration analyzer:no_such_analyzer@1")
    }

    // Rule steps.

    @Test
    fun `a rule raises the class and records its rule ID as the deciding step`() {
        val signal = signalsOf(pagingRate()).single()
        val raised = signal.raisedByRule("paging-burst-near-fake-cell", SignalClass.STRONG)
        assertThat(raised.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(raised.decidingStep).isEqualTo(
            MappingStep(MappingSource.RULE, SignalClass.STRONG, "paging-burst-near-fake-cell"),
        )
        assertThat(raised.mappingPath.map { it.line }).containsExactly(
            "override medium analyzer:paging_rate@1/shorthand",
            "rule strong paging-burst-near-fake-cell",
        ).inOrder()
    }

    @Test
    fun `a rule never lowers a class`() {
        val signal = signalsOf(fakeBs()).single()
        assertThat(signal.raisedByRule("some-rule", SignalClass.WEAK)).isSameInstanceAs(signal)
        assertThat(signal.raisedByRule("some-rule", SignalClass.STRONG)).isSameInstanceAs(signal)
    }

    @Test
    fun `a rule never raises an excluded signal`() {
        val signal = signalsOf(redirect(), timeKnown = false).single()
        val unchanged = signal.raisedByRule("some-rule", SignalClass.STRONG)
        assertThat(unchanged).isSameInstanceAs(signal)
        assertThat(unchanged.countsForVerdict).isFalse()
    }

    @Test
    fun `a rule step needs a rule ID`() {
        val signal = signalsOf(pagingRate()).single()
        assertFailsWith<IllegalArgumentException> { signal.raisedByRule(" ", SignalClass.STRONG) }
    }

    @Test
    fun `a signal refuses a deciding step of another class`() {
        val signal = signalsOf(fakeBs()).single()
        assertFailsWith<IllegalArgumentException> {
            signal.copy(decidingStep = MappingStep(MappingSource.DEFAULT, SignalClass.WEAK, "severity:info"))
        }
    }

    // Replay.

    @Test
    fun `a replay of the same findings gives the same signal lines`() {
        val script = listOf(
            redirect(atNs = 0, seq = 1),
            netTypeDrop(atNs = 4 * MINUTE_NS, seq = 2),
            fakeBs(atNs = 5 * MINUTE_NS, seq = 3),
            finding("lonesome_cell", "no_neighbours", RawSeverity.HIGH, "cell.lonesome", atNs = 6 * MINUTE_NS),
            pagingRate(atNs = 8 * MINUTE_NS),
        )
        fun lines(): List<String> = signalsOf(*script.toTypedArray()).map { signal ->
            val exclusion = signal.exclusion?.name ?: "counts"
            "${signal.sim.index} ${signal.phenomenon} ${signal.signalClass.key} $exclusion " +
                signal.mappingPath.joinToString(" | ") { it.line }
        }
        assertThat(lines()).isEqualTo(lines())
        assertThat(lines()).containsExactly(
            "0 downgrade.to_geran strong counts default strong severity:high | default medium severity:low",
            "0 cell.fake_base_station strong counts default strong severity:high",
            "0 cell.lonesome weak counts override weak analyzer:lonesome_cell@1/reason:no_neighbours",
            "0 paging.rate_high medium counts override medium analyzer:paging_rate@1/shorthand",
        ).inOrder()
    }
}
