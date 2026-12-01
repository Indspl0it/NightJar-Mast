package dev.nightjar.mast.research.testrule.corpus

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A zip with the given entries, in order. */
internal fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
        entries.forEach { (name, bytes) ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
        }
    }
    return out.toByteArray()
}

/**
 * The labelled fixture: two attack intervals for the downgrade signal, one attack interval for
 * the silent-SMS signal and one benign interval. Times are trace milliseconds.
 */
internal const val FIXTURE_LABELS = """
{
  "origin": "srsran",
  "labels": [
    {"from_ms": 10000, "to_ms": 20000, "attack": true, "signal_ids": ["network_downgrade"]},
    {"from_ms": 60000, "to_ms": 65000, "attack": true, "signal_ids": ["network_downgrade"]},
    {"from_ms": 90000, "to_ms": 91000, "attack": true, "signal_ids": ["silent_sms"]},
    {"from_ms": 120000, "to_ms": 180000, "attack": false, "signal_ids": []}
  ]
}
"""

internal val FIXTURE_CAPTURE: ByteArray = ByteArray(64) { it.toByte() }

internal fun fixtureZip(): ByteArray =
    zipOf("trace/capture.qmdl" to FIXTURE_CAPTURE, "trace/labels.json" to FIXTURE_LABELS.toByteArray())

/** An in-memory corpus store. */
internal class FakeCorpusStore : CorpusStore {
    private val all = MutableStateFlow<List<CorpusTrace>>(emptyList())
    private val run = MutableStateFlow<CorpusRun?>(null)
    private val captures = HashMap<Long, ByteArray>()
    var failWrites = false

    override fun traces(): Flow<List<CorpusTrace>> = all

    override fun latestRun(): Flow<CorpusRun?> = run

    override suspend fun findBySha(sha256: String): CorpusTrace? = all.value.firstOrNull { it.sha256 == sha256 }

    override suspend fun addTrace(trace: ImportedTrace, importedMs: Long): Long {
        if (failWrites) error("disk full")
        val id = all.value.size + 1L
        captures[id] = trace.capture
        all.value = listOf(
            CorpusTrace(id, trace.captureName, trace.origin, trace.format, trace.sha256, trace.labels, importedMs),
        ) + all.value
        return id
    }

    override suspend fun capture(id: Long): ByteArray? = captures[id]

    override suspend fun writeRun(runAtMs: Long, traceIds: List<Long>, scores: List<CorpusScore>): Long {
        if (failWrites) error("disk full")
        val id = (run.value?.runId ?: 0) + 1
        run.value = CorpusRun(id, runAtMs, traceIds, scores)
        return id
    }
}

/** A runner that returns fixed findings per trace. A trace in [broken] fails to decode. */
internal class FakeRunner(
    private val versions: List<AnalyzerVersion>,
    private val findings: (Long) -> List<CorpusFinding>,
    private val broken: Set<Long> = emptySet(),
) : CorpusReplayRunner {
    override suspend fun analyzers(): List<AnalyzerVersion> = versions

    override suspend fun replay(
        traceId: Long,
        format: CaptureFormat,
        capture: ByteArray,
        analyzers: List<AnalyzerVersion>,
    ): List<CorpusFinding> {
        if (traceId in broken) error("not a capture")
        val keys = analyzers.map { it.key }.toSet()
        return findings(traceId).filter { "${it.analyzerId}@${it.analyzerVersion}" in keys }
    }
}

internal val DOWNGRADE_V2 = AnalyzerVersion("network_downgrade", 2, setOf("network_downgrade"))
internal val SILENT_V1 = AnalyzerVersion("silent_sms", 1, setOf("silent_sms"))

/**
 * Findings for the fixture with known counts. Downgrade v2: one finding at 25 s (inside the first
 * interval plus slack), a second one on the same interval, one at 70.001 s (just outside the
 * second interval plus slack) and one inside the benign interval: 1 TP, 2 FP, 1 FN. Silent SMS
 * v1: one finding at 90.5 s: 1 TP, 0 FP, 0 FN.
 */
internal fun fixtureFindings(traceId: Long): List<CorpusFinding> = listOf(
    CorpusFinding(traceId, "network_downgrade", 2, "network_downgrade", 25_000),
    CorpusFinding(traceId, "network_downgrade", 2, "network_downgrade", 12_000),
    CorpusFinding(traceId, "network_downgrade", 2, "network_downgrade", 70_001),
    CorpusFinding(traceId, "network_downgrade", 2, "network_downgrade", 150_000),
    CorpusFinding(traceId, "silent_sms", 1, "silent_sms", 90_500),
)
