package dev.nightjar.mast.detection.analyzers.unciphered_call

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.detection.analyzers.network_downgrade.fixtureDir
import dev.nightjar.mast.detection.analyzers.network_downgrade.fixtures
import dev.nightjar.mast.detection.analyzers.network_downgrade.laneFor
import org.junit.Test

/** Replay tests of the unciphered call detector on its fixtures. Synthetic data only. */
class UncipheredCallReplayTest {
    private val analyzer = UncipheredCallAnalyzer()

    @Test
    fun `every fixture gives the expected findings`() {
        val all = fixtures(fixtureDir(UncipheredCallAnalyzer.ID))
        assertThat(all.map { it.name }).containsAtLeast("outgoing_call_without_ciphering", "outgoing_call_with_ciphering")
        for (fixture in all) {
            val found = laneFor(analyzer, fixture).feedAll(fixture.events.events)
            assertWithMessage(fixture.name)
                .that(found.map { Triple(it.reason, it.rawSeverity, it.evidenceSeqs) })
                .isEqualTo(fixture.expected.map { Triple(it.reason, it.severity, it.evidenceSeqs) })
        }
    }
}
