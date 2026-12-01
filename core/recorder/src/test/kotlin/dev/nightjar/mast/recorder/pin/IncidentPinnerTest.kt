package dev.nightjar.mast.recorder.pin

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.store.FakeIncidentStore
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.fakes.DesignSeed
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class IncidentPinnerTest {

    /** A pin store that keeps the pins in memory and can fail on demand. */
    private class MemoryPins : IncidentPinStore {
        val windows = LinkedHashMap<Long, Triple<Long, Long, Long>>()
        val evidence = LinkedHashMap<Long, MutableSet<Long>>()
        var nextId = 1L
        var fail = false

        override suspend fun pinWindow(incidentId: Long, fromMs: Long, toMs: Long): Long {
            check(!fail) { "synthetic" }
            windows.entries.firstOrNull { it.value == Triple(incidentId, fromMs, toMs) }?.let { return it.key }
            val id = nextId++
            windows[id] = Triple(incidentId, fromMs, toMs)
            return id
        }

        override suspend fun pinEvidence(incidentId: Long, eventSeqs: Collection<Long>) {
            check(!fail) { "synthetic" }
            evidence.getOrPut(incidentId) { linkedSetOf() } += eventSeqs
        }

        override suspend fun unpin(pinId: Long): Boolean = windows.remove(pinId) != null

        fun windowsOf(incidentId: Long) = windows.values.filter { it.first == incidentId }.map { it.second..it.third }
    }

    private val pins = MemoryPins()
    private val store = FakeIncidentStore()
    private val pinner = IncidentPinner(store, pins)

    private fun incident(id: Long, verdict: Verdict, startMs: Long = START, endMs: Long = START + MINUTE): Incident =
        DesignSeed.attackIncident().copy(id = IncidentId(id), verdict = verdict, startEpochMs = startMs, endEpochMs = endMs)

    @Test
    fun aWorthALookIncidentGetsAWindowWithTenMinutesOnEachSide() = runTest {
        pinner.onOpen(listOf(incident(1, Verdict.WORTH_A_LOOK)))

        val margin = IncidentPinner.WINDOW_MARGIN_MS
        assertThat(pins.windowsOf(1)).containsExactly((START - margin)..(START + MINUTE + margin))
        assertThat(pins.evidence.getValue(1)).containsAtLeast(101L, 102L, 103L)
    }

    @Test
    fun eachUpdateMovesTheWindowEndForwardWithoutAGap() = runTest {
        pinner.onOpen(listOf(incident(1, Verdict.LIKELY_ATTACK)))
        pinner.onOpen(listOf(incident(1, Verdict.LIKELY_ATTACK, endMs = START + 5 * MINUTE)))

        val margin = IncidentPinner.WINDOW_MARGIN_MS
        // One pin remains: the new one was written before the old one was removed.
        assertThat(pins.windowsOf(1)).containsExactly((START - margin)..(START + 5 * MINUTE + margin))
        assertThat(pinner.windowOf(1)).isEqualTo((START - margin)..(START + 5 * MINUTE + margin))
    }

    @Test
    fun theWindowNeverShrinks() = runTest {
        pinner.onOpen(listOf(incident(1, Verdict.LIKELY_ATTACK, endMs = START + 5 * MINUTE)))
        pinner.onOpen(listOf(incident(1, Verdict.LIKELY_ATTACK, endMs = START + MINUTE)))

        val margin = IncidentPinner.WINDOW_MARGIN_MS
        assertThat(pins.windowsOf(1)).containsExactly((START - margin)..(START + 5 * MINUTE + margin))
    }

    @Test
    fun anInfoIncidentPinsOnlyItsEvidence() = runTest {
        pinner.onOpen(listOf(incident(2, Verdict.INFO)))

        assertThat(pins.windowsOf(2)).isEmpty()
        assertThat(pins.evidence.getValue(2)).isNotEmpty()
    }

    @Test
    fun anIncidentThatRisesFromInfoGetsItsWindow() = runTest {
        pinner.onOpen(listOf(incident(2, Verdict.INFO)))
        pinner.onOpen(listOf(incident(2, Verdict.WORTH_A_LOOK)))

        assertThat(pins.windowsOf(2)).hasSize(1)
    }

    @Test
    fun aDeletedIncidentLosesItsWindowPin() = runTest {
        pinner.onOpen(listOf(incident(3, Verdict.LIKELY_ATTACK)))

        pinner.onIncidentDeleted(3)

        assertThat(pins.windowsOf(3)).isEmpty()
        assertThat(pinner.windowOf(3)).isNull()
    }

    @Test
    fun aClosedIncidentKeepsItsPins() = runTest {
        pinner.onOpen(listOf(incident(4, Verdict.LIKELY_ATTACK)))

        pinner.onOpen(emptyList())

        assertThat(pins.windowsOf(4)).hasSize(1)
        assertThat(pinner.windowOf(4)).isNull()
    }

    @Test
    fun aFailedStoreCallIsCountedAndTriedAgain() = runTest {
        pins.fail = true
        pinner.onOpen(listOf(incident(5, Verdict.LIKELY_ATTACK)))
        assertThat(pinner.failures).isEqualTo(2)
        assertThat(pins.windowsOf(5)).isEmpty()

        pins.fail = false
        pinner.onOpen(listOf(incident(5, Verdict.LIKELY_ATTACK)))
        assertThat(pins.windowsOf(5)).hasSize(1)
        assertThat(pins.evidence.getValue(5)).isNotEmpty()
    }

    @Test
    fun theRecorderRunPinsTheOpenIncidentsOfTheStore() = runTest {
        val job = launch { pinner.run() }
        store.upsert(incident(0, Verdict.LIKELY_ATTACK).copy(open = true))
        runCurrent()

        assertThat(pins.windows).hasSize(1)
        job.cancel()
    }

    @Test
    fun withoutAStorePortTheRunEndsAtOnce() = runTest {
        IncidentPinner(store, null).run()
    }

    private companion object {
        const val MINUTE = 60_000L
        const val START = 1_700_000_000_000L
    }
}
