package dev.nightjar.mast.replay.corpus

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.fixtures.FixtureReader
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.replay.engine.EventLineDecoder
import dev.nightjar.mast.replay.engine.NdjsonEventSource
import dev.nightjar.mast.replay.engine.ReplayEngine
import dev.nightjar.mast.replay.engine.appParts
import dev.nightjar.mast.replay.report.ExpectedScoring
import dev.nightjar.mast.replay.report.ReplayReport
import dev.nightjar.mast.replay.report.ReportKeys
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import java.io.File

/**
 * Replays the reference capture corpus through the full pipeline with every shipped analyzer and
 * checks each capture against its expected outcome: no Threat and no Suspicious. Any
 * runtime or detector change that makes an incident of Suspicious or higher on this corpus fails
 * this test, and with it the CI replay job.
 *
 * The data checks below show why the outcome is quiet: the user actions are in the corpus as
 * framework events, so the context sees them as caused by the user.
 */
class CorpusReplayTest {
    private val engine = ReplayEngine(appParts())

    /** The expected file of each capture of the corpus, by fixture name. */
    private val expected: Map<String, String> = mapOf(
        // Capture A: airplane mode on for 12 s, then off. The 4G identity request after it is inside the attach window.
        "cap2-airplane-cycle" to QUIET,
        // Capture B: SIM 1 set to GSM only for 75 s. The user caused the network type change.
        "cap2g-sim1-gsm-only" to QUIET,
        // Capture C: GSM only for 60 s, then LTE only for 60 s. The 2G identity request comes after ciphering.
        "cap3-gsm-then-lte" to QUIET,
        // Capture D: full log mask, idle.
        "cap4-full-mask-idle" to QUIET,
        // Capture D: full log mask, voice call.
        "cap5-full-mask-voice-call" to QUIET,
    )

    private data class Fixture(val name: String, val file: File, val marks: List<String>)

    private val fixtures: List<Fixture> by lazy {
        val index = Json.parseToJsonElement(File(CORPUS, "index.json").readText()) as JsonObject
        (index["fixtures"] as JsonArray).map { element ->
            val obj = element as JsonObject
            Fixture(
                name = (obj["name"] as JsonPrimitive).content,
                file = File(CORPUS, (obj["file"] as JsonPrimitive).content),
                marks = (obj["marks"] as? JsonArray).orEmpty().map { ((it as JsonObject)["kind"] as JsonPrimitive).content },
            )
        }
    }

    private suspend fun replay(fixture: Fixture): ReplayReport {
        val source = NdjsonEventSource({ fixture.file.reader(Charsets.UTF_8) }, LINES)
        return ReplayReport.of(engine.run(source))
    }

    private fun events(fixture: Fixture): List<NormalizedEvent> =
        FixtureReader.parseEvents(fixture.file.readText(), fixture.file.name).events

    // --- Expected outcome ----------------------------------------------------------------------------

    @Test
    fun `every capture of the corpus has an expected file and every expected file has a capture`() {
        assertThat(fixtures.map { it.name }).containsExactlyElementsIn(expected.keys)
        fixtures.forEach { assertWithMessage(it.name).that(it.file.isFile).isTrue() }
    }

    @Test
    fun `every capture replays with no Threat and no Suspicious`() = runTest {
        for (fixture in fixtures) {
            val report = replay(fixture)
            val score = ExpectedScoring.score(report, ExpectedScoring.parse(expected.getValue(fixture.name)))
            val loud = report.incidents.filter { it.verdict != ReportKeys.INFO }

            assertWithMessage("${fixture.name}: every event replays").that(report.eventsReplayed).isGreaterThan(0L)
            assertWithMessage("${fixture.name}: incidents of Suspicious or higher").that(loud).isEmpty()
            assertWithMessage("${fixture.name}: limits").that(score.limitViolations).isEmpty()
            assertWithMessage("${fixture.name}: missing incidents").that(score.missing).isEmpty()
            assertWithMessage("${fixture.name}: false positives").that(score.falsePositives).isEqualTo(0)
        }
    }

    @Test
    fun `the forced GSM periods and identity requests give no incident above Info`() = runTest {
        val watched = setOf(IncidentType.FORCED_2G.key, IncidentType.SIM_ID_REQUESTED.key)
        for (fixture in fixtures.filter { it.name.startsWith("cap2") || it.name.startsWith("cap3") }) {
            val report = replay(fixture)
            val raised = report.incidents.filter { it.type in watched && it.verdict != ReportKeys.INFO }
            assertWithMessage(fixture.name).that(raised).isEmpty()
        }
    }

    @Test
    fun `the replay of a capture is the same each time`() = runTest {
        val fixture = fixtures.first { it.name == "cap3-gsm-then-lte" }

        assertThat(replay(fixture)).isEqualTo(replay(fixture))
    }

    // --- Why the outcome is quiet: the user actions are framework events --------------------------------

    @Test
    fun `each forced GSM period starts with a network type change by the user`() {
        for (fixture in fixtures.filter { GSM_ONLY in it.marks }) {
            val events = events(fixture)
            val firstGsm = events.indexOfFirst { it.registration_state?.net_type == NetType.NET_TYPE_GSM }
            val userChange = events.indexOfFirst {
                it.net_type_changed?.reason == NetTypeChanged.Reason.REASON_USER_POLICY &&
                    it.net_type_changed?.to_net_type == NetType.NET_TYPE_GSM
            }
            assertWithMessage("${fixture.name}: user change to GSM").that(userChange).isAtLeast(0)
            assertWithMessage("${fixture.name}: GSM registration").that(firstGsm).isGreaterThan(userChange)
        }
    }

    @Test
    fun `the airplane cycle is in the corpus as framework events`() {
        val fixture = fixtures.first { it.name == "cap2-airplane-cycle" }
        val power = events(fixture).mapNotNull { it.radio_power_changed }

        assertThat(fixture.marks).containsExactly("AIRPLANE_ON", "AIRPLANE_OFF").inOrder()
        assertThat(power.map { it.airplane_mode }).contains(true)
        assertThat(power.last().radio_on).isTrue()
    }

    @Test
    fun `a 2G identity request of the GSM-only capture comes after ciphering is on`() {
        val events = events(fixtures.first { it.name == "cap2g-sim1-gsm-only" })
        val gsmRequests = events.withIndex().filter { it.value.identity_requested?.net_type == NetType.NET_TYPE_GSM }

        assertThat(gsmRequests).isNotEmpty()
        val protectedOnes = gsmRequests.filter { request ->
            events.subList(0, request.index).any {
                it.security_mode_observed?.net_type == NetType.NET_TYPE_GSM && it.security_mode_observed?.ciphering_on == true
            }
        }
        assertThat(protectedOnes).isNotEmpty()
    }

    private companion object {
        val CORPUS = File("src/test/resources/corpus/feas")
        const val GSM_ONLY = "GSM_ONLY"

        /** The expected file of a quiet capture: no listed incident, no Threat and no Suspicious. */
        const val QUIET = """{"incidents": [], "maxLikelyAttack": 0, "maxWorthALookPerWeekPerSim": 0}"""

        val LINES = EventLineDecoder { line -> FixtureReader.parseEvents(line).events.singleOrNull() }
    }
}
