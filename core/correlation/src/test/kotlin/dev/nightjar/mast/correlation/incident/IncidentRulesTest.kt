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
import java.io.File

/** The shipped correlation rules take part in the incident verdict. */
class IncidentRulesTest {
    private val store = MemoryIncidentStore()
    private val clock = TestWallClock()

    private val shippedRules: RuleSet by lazy {
        val files = requireNotNull(File("src/main/assets/correlation-rules").listFiles()) { "The rule folder is missing." }
            .filter { it.name.endsWith(".yaml") }
            .map { RuleFile(it.name, it.readText()) }
        val loaded = CorrelationRuleLoader.load(files)
        check(loaded.errors.isEmpty()) { "The shipped rules must load: ${loaded.errors}" }
        loaded.rules
    }

    // The phenomenon of a failed cell authenticity check, as the rule matches it.
    private fun authenticityFail(minute: Int) =
        finding("cell.authenticity_fail", SignalClass.STRONG, minute, type = IncidentType.SERVICE_DROPPED)

    @Test
    fun aFailedCellAuthenticityCheckCountsAsTwoStrongSignals() = runTest {
        val manager = IncidentManager(store, testSelector, testClassify, clock, rules = shippedRules)
        manager.onGroup(group(1, listOf(authenticityFail(2))))
        val incident = store.all.single()
        assertThat(incident.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(incident.type).isEqualTo(IncidentType.UNTRUSTED_TOWER)
    }

    @Test
    fun withoutTheRulesTheSameSignalIsOneStrongSignal() = runTest {
        val manager = IncidentManager(store, testSelector, testClassify, clock)
        manager.onGroup(group(1, listOf(authenticityFail(2))))
        assertThat(store.all.single().verdict).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun aRuleNeverTouchesAnotherSignal() = runTest {
        val manager = IncidentManager(store, testSelector, testClassify, clock, rules = shippedRules)
        manager.onGroup(group(1, listOf(nullCipher(2))))
        assertThat(store.all.single().verdict).isEqualTo(Verdict.WORTH_A_LOOK)
    }
}
