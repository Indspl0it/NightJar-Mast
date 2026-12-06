package dev.nightjar.mast.correlation.incident

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.correlation.rules.CorrelationRuleLoader
import dev.nightjar.mast.correlation.rules.RuleFile
import dev.nightjar.mast.correlation.rules.RuleSet
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** A correlation rule takes part in the incident verdict. */
class IncidentRulesTest {
    private val store = MemoryIncidentStore()
    private val clock = TestWallClock()

    private val rules: RuleSet by lazy {
        val text = """
            id: example_double_weight
            match:
              phenomenon: cell.example_check
            raise_class: strong
            incident_type: untrusted_tower
            strong_weight: 2
        """.trimIndent()
        val loaded = CorrelationRuleLoader.load(listOf(RuleFile("example-double-weight.yaml", text)))
        check(loaded.errors.isEmpty()) { "The test rule must load: ${loaded.errors}" }
        loaded.rules
    }

    // The phenomenon that the test rule matches.
    private fun exampleFinding(minute: Int) =
        finding("cell.example_check", SignalClass.STRONG, minute, type = IncidentType.SERVICE_DROPPED)

    @Test
    fun aMatchingSignalCountsAsTwoStrongSignals() = runTest {
        val manager = IncidentManager(store, testSelector, testClassify, clock, rules = rules)
        manager.onGroup(group(1, listOf(exampleFinding(2))))
        val incident = store.all.single()
        assertThat(incident.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(incident.type).isEqualTo(IncidentType.UNTRUSTED_TOWER)
    }

    @Test
    fun withoutTheRulesTheSameSignalIsOneStrongSignal() = runTest {
        val manager = IncidentManager(store, testSelector, testClassify, clock)
        manager.onGroup(group(1, listOf(exampleFinding(2))))
        assertThat(store.all.single().verdict).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun aRuleNeverTouchesAnotherSignal() = runTest {
        val manager = IncidentManager(store, testSelector, testClassify, clock, rules = rules)
        manager.onGroup(group(1, listOf(nullCipher(2))))
        assertThat(store.all.single().verdict).isEqualTo(Verdict.WORTH_A_LOOK)
    }
}
