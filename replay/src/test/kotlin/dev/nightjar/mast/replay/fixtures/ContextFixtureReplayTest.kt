package dev.nightjar.mast.replay.fixtures

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.fixtures.FixtureReader
import dev.nightjar.mast.replay.engine.AnalyzerPin
import dev.nightjar.mast.replay.engine.EventLineDecoder
import dev.nightjar.mast.replay.engine.NdjsonEventSource
import dev.nightjar.mast.replay.engine.ReplayEngine
import dev.nightjar.mast.replay.engine.ReplayParts
import dev.nightjar.mast.replay.engine.ReplaySelection
import dev.nightjar.mast.replay.engine.assetRoots
import dev.nightjar.mast.replay.report.ExpectedScoring
import dev.nightjar.mast.replay.report.ReplayReport
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import java.io.File

/**
 * Runs the context fixture sets through the full replay with their synthetic test analyzers:
 *
 * - `fixtures/travel`: a landing in a new country. The arrival gate lowers the landing signals to
 *   Info, and a null cipher with a second Strong signal still gives Suspicious.
 * - `fixtures/two_g_presence`: one downgrade at a place where 2G is learned through SIB7 gives Info
 *   with the 2G gate fired; the same events where 2G is not learned give Suspicious.
 * - `fixtures/one_event_two_detectors`: one redirect that a Strong and a Medium detector both report
 *   counts as one Strong signal, so the incident is Suspicious and never Threat.
 * - `fixtures/two_events_two_detectors`: the control. Two different moves, one per detector, stay a
 *   Strong and a Medium signal, so the incident is still Threat.
 *
 * Each set has an `index.json` with its analyzers and fixtures and an `assets/analyzers` folder with
 * the test descriptors. An incident of verdict Info that the expected file does not name does not fail.
 */
class ContextFixtureReplayTest {

    private class FixtureSet(val dir: File, val analyzers: List<AnalyzerPin>, val fixtures: List<Fixture>)

    private class Fixture(val name: String, val events: File, val expected: File)

    private fun load(dir: File): FixtureSet {
        val index = Json.parseToJsonElement(File(dir, "index.json").readText()) as JsonObject
        val analyzers = (index["analyzers"] as JsonArray).map { AnalyzerPin.parse((it as JsonPrimitive).content) }
        val fixtures = (index["fixtures"] as JsonArray).map { element ->
            val obj = element as JsonObject
            Fixture(
                name = (obj["name"] as JsonPrimitive).content,
                events = File(dir, (obj["file"] as JsonPrimitive).content),
                expected = File(dir, (obj["expected"] as JsonPrimitive).content),
            )
        }
        return FixtureSet(dir, analyzers, fixtures)
    }

    private suspend fun replay(set: FixtureSet, fixture: Fixture): ReplayReport {
        val parts = ReplayParts.fromDirectories(assetRoots + File(set.dir, "assets"))
        val selection = ReplaySelection(analyzers = set.analyzers)
        val source = NdjsonEventSource({ fixture.events.reader(Charsets.UTF_8) }, LINES)
        return ReplayReport.of(ReplayEngine(parts).run(source, selection))
    }

    private suspend fun checkSet(dir: File) {
        val set = load(dir)
        assertWithMessage("${dir.name}: fixtures").that(set.fixtures).isNotEmpty()
        for (fixture in set.fixtures) {
            val report = replay(set, fixture)
            val expected = ExpectedScoring.parse(fixture.expected.readText())
            val score = ExpectedScoring.score(report, expected)
            val name = "${dir.name}/${fixture.name}"
            assertWithMessage("$name: every event replays").that(report.eventsReplayed).isGreaterThan(0L)
            assertWithMessage("$name: every test analyzer runs").that(report.analyzers.map { it.id })
                .containsExactlyElementsIn(set.analyzers.map { it.id })
            assertWithMessage("$name: missing incidents, report ${report.incidents}, problems ${report.problems}")
                .that(score.missing).isEmpty()
            assertWithMessage("$name: incidents above Info that the file does not name").that(score.falsePositives).isEqualTo(0)
            assertWithMessage("$name: limits").that(score.limitViolations).isEmpty()
        }
    }

    @Test
    fun `the landing fixtures give what their expected files say`() = runTest {
        checkSet(TRAVEL)
    }

    @Test
    fun `the learned and not-learned 2G fixtures give what their expected files say`() = runTest {
        checkSet(TWO_G)
    }

    @Test
    fun `one event that two detectors report counts once and never reaches threat`() = runTest {
        checkSet(ONE_EVENT)
        val set = load(ONE_EVENT)
        val report = replay(set, set.fixtures.single())
        // Both detectors fired, so the single verdict comes from the merge, not from a silent detector.
        assertThat(report.analyzers.filter { it.findings > 0L }.map { it.id })
            .containsExactlyElementsIn(set.analyzers.map { it.id })
    }

    @Test
    fun `two events that two detectors report still reach threat`() = runTest {
        checkSet(TWO_EVENTS)
        val set = load(TWO_EVENTS)
        val report = replay(set, set.fixtures.single())
        assertThat(report.analyzers.filter { it.findings > 0L }.map { it.id })
            .containsExactlyElementsIn(set.analyzers.map { it.id })
    }

    @Test
    fun `the two 2G inputs differ only in the SIB7 line`() {
        val set = load(TWO_G)
        val (learned, notLearned) = set.fixtures.map { it.events.readLines() }
        assertThat(learned.size).isEqualTo(notLearned.size)
        val different = learned.indices.filter { learned[it] != notLearned[it] }
        assertThat(different).hasSize(1)
        assertThat(learned[different.single()]).contains("\"sib\":\"SIB7\"")
    }

    @Test
    fun `the replay of a fixture is the same each time`() = runTest {
        val set = load(TWO_G)
        val fixture = set.fixtures.first()
        assertThat(replay(set, fixture)).isEqualTo(replay(set, fixture))
    }

    private companion object {
        val TRAVEL = File("src/test/resources/fixtures/travel")
        val TWO_G = File("src/test/resources/fixtures/two_g_presence")
        val ONE_EVENT = File("src/test/resources/fixtures/one_event_two_detectors")
        val TWO_EVENTS = File("src/test/resources/fixtures/two_events_two_detectors")
        val LINES = EventLineDecoder { line -> FixtureReader.parseEvents(line).events.singleOrNull() }
    }
}
