package dev.nightjar.mast.detection.analyzers.crash_correlator.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.fixtures.ExpectedFinding
import dev.nightjar.mast.core.api.fixtures.FixtureReader
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.detection.analyzers.common.ModemSubsystems
import dev.nightjar.mast.detection.analyzers.crash_correlator.CrashCorrelatorAnalyzer
import dev.nightjar.mast.detection.analyzers.support.replaySimContext
import java.nio.file.Paths
import java.util.Optional
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

/** The positive and negative replay fixtures of the crash correlator. */
class CrashCorrelatorFixtureTest {

    @Test
    fun everyFixtureGivesItsExpectedFindings() {
        val dir = Paths.get(javaClass.classLoader!!.getResource("fixtures/crash_correlator")!!.toURI())
        val names = dir.toFile().list()!!
            .filter { it.endsWith(".events.jsonl") }
            .map { it.removeSuffix(".events.jsonl") }
        assertThat(names).containsAtLeast("restart", "no_crash")
        for (name in names) {
            val fixture = FixtureReader.readAnalyzer(dir, name)
            val actual = run(fixture.events.events).map {
                ExpectedFinding(it.analyzerId, it.analyzerVersion, it.reason, it.rawSeverity, it.evidenceSeqs)
            }
            assertWithMessage(name).that(actual).containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    /** Runs [events] with a tick before each event at its time, as the lane does. */
    private fun run(events: List<NormalizedEvent>): List<Finding> {
        val analyzer = CrashCorrelatorAnalyzer(PROFILE_NAMES)
        val context = replaySimContext()
        var state = analyzer.initialState()
        val findings = ArrayList<Finding>()
        for (event in events) {
            val tick = analyzer.onTick(context, state, event.ts_elapsed_ns)
            state = tick.state
            findings += tick.findings
            val step = analyzer.onEvent(event, context, state, event.ts_elapsed_ns)
            state = step.state
            findings += step.findings
        }
        return findings
    }

    private companion object {
        /** The modem subsystem names of the generic Qualcomm device profile. */
        val PROFILE_NAMES: Optional<ModemSubsystems> = Optional.of(ModemSubsystems { setOf("mss", "modem", "mpss") })
    }
}
