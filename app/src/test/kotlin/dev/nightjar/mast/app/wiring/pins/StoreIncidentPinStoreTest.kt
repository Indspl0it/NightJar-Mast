package dev.nightjar.mast.app.wiring.pins

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.FindingDao
import dev.nightjar.mast.store.api.FindingEvidenceRow
import dev.nightjar.mast.store.api.FindingRow
import dev.nightjar.mast.store.api.PinRepository
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.lang.reflect.Proxy

/** An instance of [type] whose every method fails. The fakes below override what the store uses. */
@Suppress("UNCHECKED_CAST")
private fun <T> unused(type: Class<T>): T =
    Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
        throw UnsupportedOperationException("Not used by the pin store: ${method.name}")
    } as T

class StoreIncidentPinStoreTest {

    private class Pins : PinRepository by unused(PinRepository::class.java) {
        val windows = mutableListOf<Triple<Long, Long, Long>>()
        val windowSims = mutableListOf<Long?>()
        val pinnedEvents = mutableListOf<Pair<Long, List<Long>>>()
        val removed = mutableListOf<Long>()
        var nextId = 10L

        override suspend fun pinIncidentWindow(incidentId: Long, fromMs: Long, toMs: Long, simId: Long?): Long {
            windows += Triple(incidentId, fromMs, toMs)
            windowSims += simId
            return nextId++
        }

        override suspend fun pinEvents(incidentId: Long, eventIds: Collection<Long>) {
            pinnedEvents += incidentId to eventIds.toList()
        }

        override suspend fun unpin(pinId: Long): Boolean {
            removed += pinId
            return pinId == 10L
        }
    }

    private inner class Findings(
        private val byIncident: Map<Long, List<Long>>,
        private val evidence: Map<Long, List<Long>>,
    ) : FindingDao by unused(FindingDao::class.java) {
        override suspend fun findingsForIncident(incidentId: Long): List<FindingRow> =
            byIncident[incidentId].orEmpty().map { finding(it, incidentId) }

        override suspend fun evidence(findingId: Long): List<FindingEvidenceRow> =
            evidence[findingId].orEmpty().mapIndexed { index, eventId -> FindingEvidenceRow(findingId, eventId, index) }
    }

    private class Events(rows: List<EventRow>) : EventDao by unused(EventDao::class.java) {
        private val byId = rows.associateBy { it.id }

        override suspend fun eventsByIds(ids: Collection<Long>): List<EventRow> = ids.mapNotNull { byId[it] }
    }

    private fun finding(id: Long, incidentId: Long) = FindingRow(
        id = id,
        incidentId = incidentId,
        analyzerId = "lonesome_cell",
        analyzerVersion = 1,
        analyzerOrigin = "bundled",
        signalId = "lonesome_cell",
        severity = "high",
        strength = "strong",
        reasonKey = "lonesome_cell",
        tsMs = NOW,
        gatesEvaluated = "{}",
    )

    private fun event(id: Long, seq: Long) = EventRow(
        id = id,
        bootId = "boot-1",
        source = 1,
        seq = seq,
        tsElapsedNs = 1L,
        tsMs = NOW,
        confidence = 2,
        backend = "qualcomm",
        type = 10,
        schemaVersion = 0,
        payload = Blob.of(byteArrayOf(1)),
    )

    @Test
    fun `a window pin covers all SIMs and returns the pin id`() = runTest {
        val pins = Pins()
        val store = StoreIncidentPinStore(pins, Findings(emptyMap(), emptyMap()), Events(emptyList()))

        assertThat(store.pinWindow(7L, 100L, 200L)).isEqualTo(10L)
        assertThat(pins.windows.single()).isEqualTo(Triple(7L, 100L, 200L))
        assertThat(pins.windowSims.single()).isNull()
    }

    @Test
    fun `a window that ends before it starts is refused`() = runTest {
        val store = StoreIncidentPinStore(Pins(), Findings(emptyMap(), emptyMap()), Events(emptyList()))
        val error = runCatching { store.pinWindow(7L, 200L, 100L) }.exceptionOrNull()
        assertThat(error).isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `evidence pins the stored events of the incident findings with the asked sequence numbers`() = runTest {
        val pins = Pins()
        val findings = Findings(byIncident = mapOf(7L to listOf(1L, 2L)), evidence = mapOf(1L to listOf(100L, 101L), 2L to listOf(102L)))
        // Event 101 has sequence number 5, like event 100 of another source: both are linked, both are kept.
        val events = Events(listOf(event(100L, 5L), event(101L, 5L), event(102L, 6L)))
        val store = StoreIncidentPinStore(pins, findings, events)

        store.pinEvidence(7L, listOf(5L, 6L, 5L))

        assertThat(pins.pinnedEvents.single().first).isEqualTo(7L)
        assertThat(pins.pinnedEvents.single().second).containsExactly(100L, 101L, 102L)
    }

    @Test
    fun `evidence that is not stored yet pins what is there and asks to try again`() = runTest {
        val pins = Pins()
        val findings = Findings(byIncident = mapOf(7L to listOf(1L)), evidence = mapOf(1L to listOf(100L)))
        val store = StoreIncidentPinStore(pins, findings, Events(listOf(event(100L, 5L))))

        val error = runCatching { store.pinEvidence(7L, listOf(5L, 9L)) }.exceptionOrNull()

        assertThat(error).isInstanceOf(StoreIncidentPinStore.EvidenceNotStoredException::class.java)
        assertThat((error as StoreIncidentPinStore.EvidenceNotStoredException).missing).isEqualTo(1)
        assertThat(pins.pinnedEvents.single().second).containsExactly(100L)
    }

    @Test
    fun `no asked sequence numbers does nothing, and an incident without findings asks again`() = runTest {
        val pins = Pins()
        val store = StoreIncidentPinStore(pins, Findings(emptyMap(), emptyMap()), Events(emptyList()))

        store.pinEvidence(7L, emptyList())
        assertThat(pins.pinnedEvents).isEmpty()

        val error = runCatching { store.pinEvidence(7L, listOf(1L)) }.exceptionOrNull()
        assertThat(error).isInstanceOf(StoreIncidentPinStore.EvidenceNotStoredException::class.java)
        assertThat(pins.pinnedEvents).isEmpty()
    }

    @Test
    fun `unpin passes the result of the repository on`() = runTest {
        val pins = Pins()
        val store = StoreIncidentPinStore(pins, Findings(emptyMap(), emptyMap()), Events(emptyList()))

        assertThat(store.unpin(10L)).isTrue()
        assertThat(store.unpin(11L)).isFalse()
        assertThat(pins.removed).containsExactly(10L, 11L).inOrder()
    }

    private companion object {
        const val NOW: Long = 1_700_000_000_000L
    }
}
