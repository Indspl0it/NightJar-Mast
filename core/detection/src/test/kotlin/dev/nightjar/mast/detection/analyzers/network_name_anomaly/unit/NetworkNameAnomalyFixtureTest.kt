package dev.nightjar.mast.detection.analyzers.network_name_anomaly.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.fixtures.ExpectedFinding
import dev.nightjar.mast.core.api.fixtures.FixtureReader
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.detection.analyzers.network_name_anomaly.NetworkNameAnomalyAnalyzer
import dev.nightjar.mast.detection.analyzers.support.replaySimContext
import java.nio.file.Paths
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

/**
 * The positive and negative replay fixtures of the network name anomaly detector.
 *
 * Synthetic data only: test network 001-01, made-up cell IDs and operator names. The country
 * cases use the country codes 404 and 262 with made-up network codes and cells, and no location.
 */
class NetworkNameAnomalyFixtureTest {

    @Test
    fun everyFixtureGivesItsExpectedFindings() {
        val dir = Paths.get(javaClass.classLoader!!.getResource("fixtures/network_name_anomaly")!!.toURI())
        val names = dir.toFile().list()!!
            .filter { it.endsWith(".events.jsonl") }
            .map { it.removeSuffix(".events.jsonl") }
        assertThat(names).containsAtLeast(
            "malformed_name",
            "time_zone_wrong_country",
            "same_names_again",
            "time_zone_in_country",
            "travel_new_country",
        )
        for (name in names) {
            val fixture = FixtureReader.readAnalyzer(dir, name)
            val actual = run(fixture.events.events).map {
                ExpectedFinding(it.analyzerId, it.analyzerVersion, it.reason, it.rawSeverity, it.evidenceSeqs)
            }
            assertWithMessage(name).that(actual).containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    private fun run(events: List<NormalizedEvent>): List<Finding> {
        val analyzer = NetworkNameAnomalyAnalyzer()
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
