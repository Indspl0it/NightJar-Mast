package dev.nightjar.mast.app.wiring.health

import dev.nightjar.mast.app.wiring.correlation.descriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.SignalMapping
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.store.api.FindingDao
import dev.nightjar.mast.store.api.FindingEvidenceRow
import dev.nightjar.mast.store.api.FindingRow
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Test

class StoredFakeBaseStationSourceTest {
    private val now = 10L * 24 * 60 * 60 * 1000
    private val signal = "blocked_base_station"

    private fun row(ts: Long) = FindingRow(
        analyzerId = "blocked_base_station_check",
        analyzerVersion = 1,
        analyzerOrigin = "bundled",
        signalId = signal,
        severity = "HIGH",
        strength = "strong",
        reasonKey = signal,
        tsMs = ts,
        gatesEvaluated = "[]",
    )

    private class Dao(private val rows: List<FindingRow>, private val fail: Boolean = false) : FindingDao {
        val asked = mutableListOf<Triple<String, Long, Long>>()

        override suspend fun insertFinding(row: FindingRow): Long = unused()

        override suspend fun finding(id: Long): FindingRow? = unused()

        override suspend fun assignIncident(findingIds: Collection<Long>, incidentId: Long) = unused()

        override suspend fun findingsForIncident(incidentId: Long): List<FindingRow> = unused()

        override suspend fun findingsForReplay(replayRunId: Long): List<FindingRow> = unused()

        override suspend fun insertEvidence(rows: List<FindingEvidenceRow>) = unused()

        override suspend fun evidence(findingId: Long): List<FindingEvidenceRow> = unused()

        private fun unused(): Nothing = error("The source reads only by signal.")

        override suspend fun findingsBySignal(signalId: String, fromMs: Long, toMs: Long): List<FindingRow> {
            asked += Triple(signalId, fromMs, toMs)
            if (fail) error("db")
            return rows.filter { it.signalId == signalId }
        }
    }

    private fun source(dao: Dao, signals: Set<String> = setOf(signal)) =
        StoredFakeBaseStationSource(dao, { signals }, Dispatchers.Unconfined) { now }

    @Test
    fun `it counts the findings of the week and gives the latest time`() = runTest {
        val dao = Dao(listOf(row(now - 3_000), row(now - 1_000), row(now - 2_000)))
        val use = source(dao).lastWeek()
        assertEquals(3, use?.count)
        assertEquals(now - 1_000, use?.latestMs)
        assertEquals(listOf(Triple(signal, now - StoredFakeBaseStationSource.WEEK_MS, now)), dao.asked)
    }

    @Test
    fun `no finding is a count of zero with no time`() = runTest {
        val use = source(Dao(emptyList())).lastWeek()
        assertEquals(0, use?.count)
        assertNull(use?.latestMs)
    }

    @Test
    fun `a failed read is not known, never zero`() = runTest {
        assertNull(source(Dao(emptyList(), fail = true)).lastWeek())
    }

    @Test
    fun `no detector for the event is not known and reads nothing`() = runTest {
        val dao = Dao(listOf(row(now - 1_000)))
        assertNull(source(dao, signals = emptySet()).lastWeek())
        assertEquals(emptyList(), dao.asked)
    }

    @Test
    fun `the signals come from the descriptors that consume the blocked base station event`() {
        val mapping = SignalMapping(key = signal, raw = RawSeverity.HIGH, incidentType = IncidentType.FORCED_2G)
        val consumer = descriptor("blocked_base_station_check", listOf(mapping)).copy(consumes = listOf("FakeBsBlocked"))
        val other = descriptor(
            "other_check",
            listOf(SignalMapping(key = "other", raw = RawSeverity.LOW, incidentType = IncidentType.FORCED_2G)),
        )
        assertEquals(setOf(signal), StoredFakeBaseStationSource.signalsOf(listOf(consumer, other)))
        assertEquals(emptySet(), StoredFakeBaseStationSource.signalsOf(listOf(other)))
    }
}
