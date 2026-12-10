package dev.nightjar.mast.replay.engine

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PagingObserved
import org.junit.Test
import java.io.File

class ReplayEngineTest {
    private val engine = ReplayEngine(appParts())

    // --- Virtual clock: timers run on event time --------------------------------------------------

    @Test
    fun `a reject inside the two minute window follows the identity request`() = runTest {
        val result = engine.run(
            eventsOf(identityRequest(1, 10 * SECOND_NS), reject(2, 10 * SECOND_NS + MINUTE_NS)),
            only(FORCING_REJECT),
        )

        assertThat(result.signalKeys()).containsExactly(AFTER_REQUEST)
        assertThat(result.findings.single().tsElapsedNs).isEqualTo(10 * SECOND_NS + MINUTE_NS)
        assertThat(result.stats.eventsReplayed).isEqualTo(2)
    }

    @Test
    fun `the replayed events are counted by body type`() = runTest {
        val result = engine.run(
            eventsOf(identityRequest(1, 10 * SECOND_NS), reject(2, 10 * SECOND_NS + MINUTE_NS)),
            only(FORCING_REJECT),
        )

        assertThat(result.stats.eventsByType.values.sum()).isEqualTo(result.stats.eventsReplayed)
        assertThat(result.stats.eventsByType[dev.nightjar.mast.core.api.event.EventType.IDENTITY_REQUESTED]).isEqualTo(1L)
        assertThat(result.stats.eventsByType[dev.nightjar.mast.core.api.event.EventType.REJECT_RECEIVED]).isEqualTo(1L)
    }

    @Test
    fun `the two minute timer ends on event time, with no wait`() = runTest {
        val started = System.nanoTime()
        val result = engine.run(
            eventsOf(identityRequest(1, 10 * SECOND_NS), reject(2, 10 * SECOND_NS + 3 * MINUTE_NS)),
            only(FORCING_REJECT),
        )
        val tookMs = (System.nanoTime() - started) / 1_000_000L

        assertThat(result.signalKeys()).isEmpty()
        assertThat(result.stats.detectionTicks).isGreaterThan(0L)
        // Three virtual minutes and the one hour tail pass far faster than real time.
        assertThat(tookMs).isLessThan(30_000L)
    }

    @Test
    fun `the clock runs on after the last event for the tail`() = runTest {
        val result = engine.run(
            eventsOf(identityRequest(1, 10 * SECOND_NS)),
            only(FORCING_REJECT).copy(tailNs = 5 * MINUTE_NS),
        )

        assertThat(result.stats.firstNs).isEqualTo(10 * SECOND_NS)
        assertThat(result.stats.lastNs).isEqualTo(10 * SECOND_NS + 5 * MINUTE_NS)
        assertThat(result.stats.correlatorTicks).isAtLeast(10L)
    }

    // --- Segments --------------------------------------------------------------------------------

    @Test
    fun `a new boot forgets the analyzer state`() = runTest {
        val result = engine.run(
            sourceOf(
                ReplayInput.Event(identityRequest(1, 100 * SECOND_NS), boot = 0),
                // The event clock starts again at the boot.
                ReplayInput.Event(reject(2, 5 * SECOND_NS), boot = 1),
            ),
            only(FORCING_REJECT),
        )

        assertThat(result.stats.segments).isEqualTo(1L)
        assertThat(result.signalKeys()).isEmpty()
        // The second segment continues after the first: time never goes back.
        assertThat(result.stats.lastNs).isAtLeast(100 * SECOND_NS)
    }

    @Test
    fun `time that goes back with no boot also starts a segment`() = runTest {
        val result = engine.run(
            eventsOf(identityRequest(1, 100 * SECOND_NS), reject(2, 50 * SECOND_NS)),
            only(FORCING_REJECT),
        )

        assertThat(result.stats.segments).isEqualTo(1L)
        assertThat(result.signalKeys()).isEmpty()
    }

    @Test
    fun `an event a little out of order runs at the current time`() = runTest {
        val result = engine.run(
            eventsOf(identityRequest(1, 100 * SECOND_NS), reject(2, 100 * SECOND_NS - 500_000_000L)),
            only(FORCING_REJECT),
        )

        assertThat(result.stats.segments).isEqualTo(0L)
        assertThat(result.stats.eventsLate).isEqualTo(1L)
        assertThat(result.signalKeys()).containsExactly(AFTER_REQUEST)
    }

    @Test
    fun `a gap in the recording forgets the analyzer state`() = runTest {
        val result = engine.run(
            sourceOf(
                ReplayInput.Event(identityRequest(1, 10 * SECOND_NS)),
                ReplayInput.Gap(sim = null, cause = "app_killed"),
                ReplayInput.Event(reject(2, 20 * SECOND_NS)),
            ),
            only(FORCING_REJECT),
        )

        assertThat(result.stats.gaps).isEqualTo(1L)
        assertThat(result.signalKeys()).isEmpty()
    }

    // --- Selection -------------------------------------------------------------------------------

    @Test
    fun `the SIM filter leaves out other SIMs and counts them`() = runTest {
        val result = engine.run(
            // A reject gives a finding only after an identity request, so each SIM has both.
            eventsOf(
                identityRequest(1, 9 * SECOND_NS, sim = 0),
                reject(2, 10 * SECOND_NS, sim = 0),
                identityRequest(3, 10 * SECOND_NS, sim = 1),
                reject(4, 11 * SECOND_NS, sim = 1),
            ),
            only(FORCING_REJECT).copy(sims = setOf(1)),
        )

        assertThat(result.stats.eventsFiltered).isEqualTo(2L)
        assertThat(result.findings.map { it.sim.index }).containsExactly(1)
    }

    @Test
    fun `a bad SIM index or a negative time is counted and not run`() = runTest {
        val result = engine.run(
            eventsOf(
                identityRequest(1, 9 * SECOND_NS),
                reject(2, 10 * SECOND_NS, sim = -2),
                reject(3, -1L),
                reject(4, 12 * SECOND_NS),
            ),
            only(FORCING_REJECT),
        )

        assertThat(result.stats.eventsMalformed).isEqualTo(2L)
        assertThat(result.stats.eventsReplayed).isEqualTo(2L)
        assertThat(result.findings).hasSize(1)
    }

    @Test
    fun `the event limit stops the read and says so`() = runTest {
        val result = engine.run(
            eventsOf(reject(1, 10 * SECOND_NS), reject(2, 11 * SECOND_NS), reject(3, 12 * SECOND_NS)),
            only(FORCING_REJECT).copy(maxEvents = 2),
        )

        assertThat(result.stats.eventsRead).isEqualTo(2L)
        assertThat(result.stats.truncated).isTrue()
        assertThat(result.problems.joinToString()).contains("were not read")
    }

    @Test
    fun `an undecodable record is counted and named in the problems`() = runTest {
        val result = engine.run(
            sourceOf(
                ReplayInput.Event(identityRequest(1, 9 * SECOND_NS)),
                ReplayInput.Undecodable("frame 4: broken"),
                ReplayInput.Event(reject(2, 10 * SECOND_NS)),
            ),
            only(FORCING_REJECT),
        )

        assertThat(result.stats.eventsUndecodable).isEqualTo(1L)
        assertThat(result.problems.joinToString()).contains("frame 4: broken")
        assertThat(result.findings).hasSize(1)
    }

    @Test
    fun `an analyzer pinned to an archived version runs that version`() = runTest {
        val text = File(assetRoots[0], "analyzers/imsi-forcing-reject.yaml").readText()
        // A new version needs its own changelog entry, or the descriptor does not decode.
        val archivedVersion = FORCING_REJECT_VERSION + 1
        val v2 = text.replaceFirst(Regex("(?m)^version: [0-9]+$"), "version: $archivedVersion")
            .replaceFirst(
                Regex("(?m)^changelog:$"),
                "changelog:\n  - { version: $archivedVersion, date: \"2026-11-24\", change: \"Test copy.\" }",
            )
        check(v2.contains("version: $archivedVersion, date")) { "The descriptor has no changelog to extend." }
        val pinned = ReplayEngine(appParts { id, version -> v2.takeIf { id == FORCING_REJECT && version == archivedVersion } })

        val result = pinned.run(
            eventsOf(identityRequest(1, 9 * SECOND_NS), reject(2, 10 * SECOND_NS)),
            ReplaySelection(analyzers = listOf(AnalyzerPin.parse("$FORCING_REJECT@$archivedVersion"))),
        )

        assertThat(result.analyzers.map { it.id to it.version }).containsExactly(FORCING_REJECT to archivedVersion)
        assertThat(result.findings.single().analyzerVersion).isEqualTo(archivedVersion)
        assertThat(result.analyzers.single().findings).isEqualTo(1L)
    }

    @Test
    fun `a pinned version that nobody has runs nothing and says so`() = runTest {
        val result = engine.run(
            eventsOf(reject(1, 10 * SECOND_NS)),
            ReplaySelection(analyzers = listOf(AnalyzerPin(FORCING_REJECT, 9))),
        )

        assertThat(result.analyzers).isEmpty()
        assertThat(result.findings).isEmpty()
        assertThat(result.problems.joinToString()).contains("$FORCING_REJECT@9")
    }

    @Test
    fun `an analyzer pin parses id and version and refuses other text`() {
        assertThat(AnalyzerPin.parse("imsi_forcing_reject@3")).isEqualTo(AnalyzerPin("imsi_forcing_reject", 3))
        assertThat(AnalyzerPin.parse("imsi_forcing_reject")).isEqualTo(AnalyzerPin("imsi_forcing_reject"))
        for (bad in listOf("", "Bad", "a@", "a@0", "a@x", "a@1@2", "a@12345678")) {
            val refused = runCatching { AnalyzerPin.parse(bad) }.exceptionOrNull()
            assertThat(refused).isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    // --- Isolation and determinism ---------------------------------------------------------------

    @Test
    fun `replays share no state`() = runTest {
        val first = async { engine.run(eventsOf(identityRequest(1, 10 * SECOND_NS)), only(FORCING_REJECT)) }
        val second = async { engine.run(eventsOf(reject(1, 20 * SECOND_NS)), only(FORCING_REJECT)) }

        assertThat(first.await().findings).isEmpty()
        // The identity request of the other replay does not reach this one.
        assertThat(second.await().signalKeys()).isEmpty()
    }

    @Test
    fun `the same input gives the same result`() = runTest {
        val events = mixedHour(eventEveryNs = 2 * SECOND_NS)
        val a = engine.run(eventsOf(*events))
        val b = engine.run(eventsOf(*events))

        assertThat(a.findings).isEqualTo(b.findings)
        assertThat(a.incidents.map { it.incident }).isEqualTo(b.incidents.map { it.incident })
        assertThat(a.stats).isEqualTo(b.stats)
        assertThat(a.stats.correlatorFailures).isEqualTo(0L)
    }

    // --- Speed -----------------------------------------------------------------------------------

    @Test
    fun `one hour of events with every analyzer replays in under a minute`() = runTest {
        val events = mixedHour(eventEveryNs = 100_000_000L)
        val started = System.nanoTime()

        val result = engine.run(eventsOf(*events))

        val tookMs = (System.nanoTime() - started) / 1_000_000L
        assertThat(result.stats.eventsReplayed).isEqualTo(events.size.toLong())
        assertThat(result.analyzers).isNotEmpty()
        assertThat(tookMs).isLessThan(60_000L)
    }

    // --- Recorded corpus -------------------------------------------------------------------------

    @Test
    fun `every corpus capture replays with every analyzer`() = runTest {
        val files = File("src/test/resources/corpus/feas").listFiles { f -> f.name.endsWith(".events.jsonl") }.orEmpty()
        assertThat(files).isNotEmpty()
        for (file in files.sortedBy { it.name }) {
            val source = NdjsonEventSource({ file.reader() }, fixtureLines)
            val result = engine.run(source)
            assertThat(result.stats.eventsUndecodable).isEqualTo(0L)
            assertThat(result.stats.eventsReplayed).isGreaterThan(0L)
            assertThat(result.stats.correlatorFailures).isEqualTo(0L)
        }
    }

    /**
     * One hour of SIM 0 events: paging, with an identity request and a forcing reject every 5
     * minutes, so the timers, the windows and the correlator all have work.
     */
    private fun mixedHour(eventEveryNs: Long): Array<NormalizedEvent> {
        val out = ArrayList<NormalizedEvent>()
        var seq = 1L
        var t = SECOND_NS
        val end = SECOND_NS + 60 * MINUTE_NS
        while (t < end) {
            val inCycle = (t - SECOND_NS) % (5 * MINUTE_NS)
            out += when {
                inCycle < eventEveryNs -> identityRequest(seq, t)
                inCycle in (30 * SECOND_NS) until (30 * SECOND_NS + eventEveryNs) -> reject(seq, t)
                else -> envelope(seq, t).copy(paging_observed = PagingObserved())
            }
            seq++
            t += eventEveryNs
        }
        return out.toTypedArray()
    }
}
