package dev.nightjar.mast.app.wiring.research

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.research.testrule.corpus.CaptureFormat
import dev.nightjar.mast.research.testrule.corpus.CorpusLabel
import dev.nightjar.mast.research.testrule.corpus.CorpusScore
import dev.nightjar.mast.research.testrule.corpus.ImportedTrace
import dev.nightjar.mast.research.testrule.corpus.TraceOrigin
import dev.nightjar.mast.research.write.ResearchWriteAuditEntry
import dev.nightjar.mast.store.api.CorpusDao
import dev.nightjar.mast.store.api.CorpusResultRow
import dev.nightjar.mast.store.api.CorpusTraceRow
import dev.nightjar.mast.store.api.ResearchAuditDao
import dev.nightjar.mast.store.api.ResearchAuditRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ResearchStoreAdaptersTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class MemoryCorpusDao : CorpusDao {
        val traces = MutableStateFlow<List<CorpusTraceRow>>(emptyList())
        val results = mutableListOf<CorpusResultRow>()

        override suspend fun insertTrace(row: CorpusTraceRow): Long {
            if (traces.value.any { it.sha256 == row.sha256 }) return -1
            val id = traces.value.size + 1L
            traces.value = traces.value + row.copy(id = id)
            return id
        }

        override suspend fun traceBySha256(sha256: String) = traces.value.firstOrNull { it.sha256 == sha256 }
        override fun observeTraces(): Flow<List<CorpusTraceRow>> = traces
        override suspend fun deleteTrace(id: Long) = false
        override suspend fun upsertResults(rows: List<CorpusResultRow>) {
            results += rows
        }

        override suspend fun results(runId: Long) = results.filter { it.runId == runId }
    }

    private val sha = "a".repeat(64)
    private val labelsJson = """{"origin":"srsran","labels":[{"from_ms":0,"to_ms":10,"attack":true,"signal_ids":["imsi_catcher"]}]}"""

    private fun trace() = ImportedTrace(
        captureName = "capture.pcap",
        format = CaptureFormat.PCAP,
        capture = byteArrayOf(1, 2, 3),
        sha256 = sha,
        origin = TraceOrigin.SRSRAN,
        labels = listOf(CorpusLabel(0, 10, true, listOf("imsi_catcher"))),
        labelsJson = labelsJson,
    )

    @Test
    fun aTraceIsStoredWithItsCaptureFileAndReadsBack() = runTest {
        val dao = MemoryCorpusDao()
        val dir = File(folder.root, "corpus")
        val store = FileCorpusStore(dao, { dir }, StandardTestDispatcher(testScheduler))

        val id = store.addTrace(trace(), importedMs = 42L)

        val stored = store.traces().first().single()
        assertThat(stored.id).isEqualTo(id)
        assertThat(stored.origin).isEqualTo(TraceOrigin.SRSRAN)
        assertThat(stored.format).isEqualTo(CaptureFormat.PCAP)
        assertThat(stored.labels).containsExactly(CorpusLabel(0, 10, true, listOf("imsi_catcher")))
        assertThat(store.capture(id)).isEqualTo(byteArrayOf(1, 2, 3))
        assertThat(store.findBySha(sha)?.id).isEqualTo(id)
        assertThat(File(dir, "$sha.pcap").isFile).isTrue()
    }

    @Test
    fun aRowWithABadFileNameNeverReadsOutsideTheFolder() = runTest {
        val dao = MemoryCorpusDao()
        dao.insertTrace(CorpusTraceRow(name = "x", origin = "other", fileName = "../secret.pcap", sha256 = sha, labels = "[]", importedMs = 1L))
        val store = FileCorpusStore(dao, { folder.root }, StandardTestDispatcher(testScheduler))

        assertThat(store.capture(1L)).isNull()
    }

    @Test
    fun aRunIsTheLatestRunWithItsScores() = runTest {
        val dao = MemoryCorpusDao()
        val store = FileCorpusStore(dao, { File(folder.root, "corpus") }, StandardTestDispatcher(testScheduler))
        assertThat(store.latestRun().first()).isNull()

        val first = store.writeRun(runAtMs = 1_000L, traceIds = listOf(1L, 2L), scores = listOf(CorpusScore("a", 1, tp = 2, fp = 1, fn = 0)))
        val second = store.writeRun(runAtMs = 500L, traceIds = listOf(3L), scores = listOf(CorpusScore("a", 1, tp = 1, fp = 0, fn = 1)))

        assertThat(second).isGreaterThan(first)
        val latest = store.latestRun().first()
        assertThat(latest?.runId).isEqualTo(second)
        assertThat(latest?.runAtMs).isEqualTo(500L)
        assertThat(latest?.traceIds).containsExactly(3L)
        assertThat(latest?.scores).containsExactly(CorpusScore("a", 1, tp = 1, fp = 0, fn = 1))
        assertThat(dao.results.first().precision).isWithin(1e-9).of(2.0 / 3.0)
    }

    private class MemoryAuditDao : ResearchAuditDao {
        val rows = mutableListOf<ResearchAuditRow>()
        override suspend fun insert(row: ResearchAuditRow): Long {
            rows += row
            return rows.size.toLong()
        }

        override suspend fun between(fromMs: Long, toMs: Long) = rows.filter { it.tsMs in fromMs until toMs }
        override fun observeRecent(limit: Int) = flowOf(rows.takeLast(limit).reversed())
    }

    @Test
    fun everyResearchToolWritesOneAuditRow() = runTest {
        val dao = MemoryAuditDao()
        val audit = StoreResearchAudit(dao) { 7L }

        audit.record("plugins", "install", "my_rule", "ok")
        audit.record("nv_explorer", "/nv/item_files/test")
        audit.record(ResearchWriteAuditEntry(9L, "research_write", "nv_write", "/nv/item_files/test", "123", "applied"))

        assertThat(dao.rows.map { Triple(it.tool, it.action, it.isWrite) }).containsExactly(
            Triple("plugins", "install", false),
            Triple("nv_explorer", StoreResearchAudit.READ, false),
            Triple("research_write", "nv_write", true),
        ).inOrder()
        assertThat(dao.rows.last().journalTxn).isEqualTo("123")
        assertThat(dao.rows.last().tsMs).isEqualTo(9L)
    }
}
