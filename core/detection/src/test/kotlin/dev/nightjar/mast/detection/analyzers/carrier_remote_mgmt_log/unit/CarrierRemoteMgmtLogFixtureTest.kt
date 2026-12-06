package dev.nightjar.mast.detection.analyzers.carrier_remote_mgmt_log.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.fixtures.ExpectedFinding
import dev.nightjar.mast.core.api.fixtures.FixtureReader
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.detection.analyzers.carrier_remote_mgmt_log.CarrierRemoteMgmtLogAnalyzer
import dev.nightjar.mast.detection.analyzers.support.replaySimContext
import java.nio.file.Paths
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

/**
 * The positive and negative replay fixtures of the carrier remote management log.
 *
 * Synthetic data only: made-up package names, hosts and UIDs.
 */
class CarrierRemoteMgmtLogFixtureTest {

    @Test
    fun everyFixtureGivesItsExpectedFindings() {
        val dir = Paths.get(javaClass.classLoader!!.getResource("fixtures/carrier_remote_mgmt_log")!!.toURI())
        val names = dir.toFile().list()!!
            .filter { it.endsWith(".events.jsonl") }
            .map { it.removeSuffix(".events.jsonl") }
        assertThat(names).containsAtLeast("config_push", "normal_day", "config_push_repeated")
        assertThat(names).doesNotContain("cleartext_from_radio_uid")
        for (name in names) {
            val fixture = FixtureReader.readAnalyzer(dir, name)
            val actual = run(fixture.events.events).map {
                ExpectedFinding(it.analyzerId, it.analyzerVersion, it.reason, it.rawSeverity, it.evidenceSeqs)
            }
            assertWithMessage(name).that(actual).containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    private fun run(events: List<NormalizedEvent>): List<Finding> {
        val analyzer = CarrierRemoteMgmtLogAnalyzer()
        val context = replaySimContext()
        var state = analyzer.initialState()
        val findings = ArrayList<Finding>()
        for (event in events) {
            val step = analyzer.onEvent(event, context, state, event.ts_elapsed_ns)
            state = step.state
            findings += step.findings
        }
        return findings
    }
}
