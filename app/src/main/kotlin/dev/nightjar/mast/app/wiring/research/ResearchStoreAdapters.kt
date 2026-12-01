package dev.nightjar.mast.app.wiring.research

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.detection.dsl.GuardSchema
import dev.nightjar.mast.detection.runtime.compile.AnalyzerCompiler
import dev.nightjar.mast.detection.runtime.compile.CompileResult
import dev.nightjar.mast.research.nv.ResearchAuditLog
import dev.nightjar.mast.research.plugins.PluginCompiler
import dev.nightjar.mast.research.plugins.PluginProblem
import dev.nightjar.mast.research.plugins.ResearchAudit
import dev.nightjar.mast.research.testrule.corpus.CaptureFormat
import dev.nightjar.mast.research.testrule.corpus.CorpusRun
import dev.nightjar.mast.research.testrule.corpus.CorpusScore
import dev.nightjar.mast.research.testrule.corpus.CorpusStore
import dev.nightjar.mast.research.testrule.corpus.CorpusTrace
import dev.nightjar.mast.research.testrule.corpus.ImportedTrace
import dev.nightjar.mast.research.testrule.corpus.LabelsResult
import dev.nightjar.mast.research.testrule.corpus.TraceOrigin
import dev.nightjar.mast.research.testrule.corpus.parseLabels
import dev.nightjar.mast.research.write.ResearchWriteAudit
import dev.nightjar.mast.research.write.ResearchWriteAuditEntry
import dev.nightjar.mast.store.api.CorpusDao
import dev.nightjar.mast.store.api.CorpusResultRow
import dev.nightjar.mast.store.api.CorpusTraceRow
import dev.nightjar.mast.store.api.ResearchAuditDao
import dev.nightjar.mast.store.api.ResearchAuditRow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The research audit table for every research tool: the plug-in screen, the NV explorer and the
 * research write step. Each call writes one `research_audit` row.
 */
class StoreResearchAudit(
    private val dao: ResearchAuditDao,
    private val wallMs: () -> Long,
) : ResearchAudit, ResearchAuditLog, ResearchWriteAudit {
    override suspend fun record(tool: String, action: String, target: String?, result: String) {
        dao.insert(ResearchAuditRow(tsMs = wallMs(), tool = tool, action = action, target = target, isWrite = false, result = result))
    }

    override suspend fun record(tool: String, target: String, isWrite: Boolean) {
        dao.insert(ResearchAuditRow(tsMs = wallMs(), tool = tool, action = READ, target = target, isWrite = isWrite))
    }

    override suspend fun record(entry: ResearchWriteAuditEntry) {
        dao.insert(
            ResearchAuditRow(
                tsMs = entry.tsMs,
                tool = entry.tool,
                action = entry.action,
                target = entry.target,
                isWrite = entry.isWrite,
                journalTxn = entry.journalTxn,
                result = entry.result,
            ),
        )
    }

    companion object {
        /** The action of a read in the NV explorer. */
        const val READ: String = "read"
    }
}

/**
 * [PluginCompiler] over the analyzer compiler of the detection runtime, with the same guard
 * schema as the live runtime. A plug-in cannot bring Kotlin code, so a descriptor with a Kotlin
 * implementation does not compile.
 *
 * @param schema Builds the guard schema. Called once, on [io].
 */
class RuntimePluginCompiler(
    schema: () -> GuardSchema,
    private val io: CoroutineDispatcher,
) : PluginCompiler {
    private val compiler: AnalyzerCompiler by lazy { AnalyzerCompiler(schema()) }

    override suspend fun compile(descriptor: AnalyzerDescriptor, yaml: String): List<PluginProblem> = withContext(io) {
        when (val result = compiler.compile(descriptor, PLUGIN_SOURCE, emptyMap())) {
            is CompileResult.Ok -> emptyList()
            is CompileResult.Failed -> result.problems.map { PluginProblem(line = null, path = it.path, message = it.message) }
        }
    }

    companion object {
        /** The source name of a plug-in in compile problems. */
        const val PLUGIN_SOURCE: String = "plugin"
    }
}

/**
 * [CorpusStore] over the corpus tables and a folder of capture files.
 *
 * - Traces: one `corpus_traces` row each. The capture bytes are in [dir], in a file named after
 *   the capture SHA-256, written to a temporary file first and then renamed.
 * - Runs: the scores go to `corpus_results` under a new run ID. The ID, time and trace IDs of the
 *   latest run are in the small text file [LATEST_RUN_FILE] in [dir], because the table has no
 *   run list.
 *
 * File names from the table are checked before use, so a bad row can never point outside [dir].
 */
class FileCorpusStore(
    private val dao: CorpusDao,
    private val dir: () -> File,
    private val io: CoroutineDispatcher,
) : CorpusStore {
    private val runChanges = MutableStateFlow(0L)
    private val runLock = Mutex()

    override fun traces(): Flow<List<CorpusTrace>> =
        dao.observeTraces().map { rows -> rows.mapNotNull(::toTrace).sortedByDescending { it.importedMs } }

    override fun latestRun(): Flow<CorpusRun?> = runChanges.map { readLatestRun() }

    override suspend fun findBySha(sha256: String): CorpusTrace? = dao.traceBySha256(sha256)?.let(::toTrace)

    override suspend fun addTrace(trace: ImportedTrace, importedMs: Long): Long {
        require(SHA256.matches(trace.sha256)) { "A corpus trace needs a lower-case SHA-256" }
        val fileName = "${trace.sha256}.${trace.format.extension}"
        withContext(io) {
            val folder = dir().apply { mkdirs() }
            val target = File(folder, fileName)
            val temp = File(folder, "$fileName$TEMP_SUFFIX")
            temp.writeBytes(trace.capture)
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: IOException) {
                temp.delete()
                throw IOException("The capture file could not be stored", e)
            }
        }
        return dao.insertTrace(
            CorpusTraceRow(
                name = trace.captureName,
                origin = trace.origin.key,
                fileName = fileName,
                sha256 = trace.sha256,
                labels = trace.labelsJson,
                importedMs = importedMs,
            ),
        )
    }

    override suspend fun capture(id: Long): ByteArray? {
        val row = dao.observeTraces().first().firstOrNull { it.id == id } ?: return null
        if (!FILE_NAME.matches(row.fileName)) return null
        return withContext(io) {
            val file = File(dir(), row.fileName)
            try {
                if (file.isFile) file.readBytes() else null
            } catch (_: IOException) {
                null
            }
        }
    }

    override suspend fun writeRun(runAtMs: Long, traceIds: List<Long>, scores: List<CorpusScore>): Long = runLock.withLock {
        val previous = readLatestRun()?.runId ?: 0L
        val runId = maxOf(runAtMs, previous + 1)
        dao.upsertResults(
            scores.map {
                CorpusResultRow(
                    runId = runId,
                    analyzerId = it.analyzerId,
                    analyzerVersion = it.analyzerVersion,
                    tp = it.tp,
                    fp = it.fp,
                    fn = it.fn,
                    precision = it.precision,
                    recall = it.recall,
                )
            },
        )
        withContext(io) {
            val folder = dir().apply { mkdirs() }
            val temp = File(folder, "$LATEST_RUN_FILE$TEMP_SUFFIX")
            temp.writeText(listOf(runId.toString(), runAtMs.toString(), traceIds.joinToString(",")).joinToString("\n"))
            // An atomic move that replaces the old file. File.renameTo does not replace an existing
            // file on every file system.
            try {
                Files.move(
                    temp.toPath(),
                    File(folder, LATEST_RUN_FILE).toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e: IOException) {
                temp.delete()
                throw IOException("The corpus run could not be stored", e)
            }
        }
        runChanges.value = runId
        runId
    }

    private suspend fun readLatestRun(): CorpusRun? {
        val lines = withContext(io) {
            val file = File(dir(), LATEST_RUN_FILE)
            try {
                if (file.isFile && file.length() <= MAX_RUN_FILE_BYTES) file.readLines() else null
            } catch (_: IOException) {
                null
            }
        } ?: return null
        val runId = lines.getOrNull(0)?.toLongOrNull() ?: return null
        val runAtMs = lines.getOrNull(1)?.toLongOrNull() ?: return null
        val traceIds = lines.getOrNull(2).orEmpty().split(',').mapNotNull { it.toLongOrNull() }
        val scores = dao.results(runId).map {
            CorpusScore(analyzerId = it.analyzerId, analyzerVersion = it.analyzerVersion, tp = it.tp, fp = it.fp, fn = it.fn)
        }
        return CorpusRun(runId = runId, runAtMs = runAtMs, traceIds = traceIds, scores = scores)
    }

    private fun toTrace(row: CorpusTraceRow): CorpusTrace? {
        val format = CaptureFormat.entries.firstOrNull { row.fileName.endsWith(".${it.extension}") } ?: return null
        val labels = (parseLabels(row.labels) as? LabelsResult.Ok)?.labels.orEmpty()
        return CorpusTrace(
            id = row.id,
            name = row.name,
            origin = TraceOrigin.of(row.origin) ?: TraceOrigin.OTHER,
            format = format,
            sha256 = row.sha256,
            labels = labels,
            importedMs = row.importedMs,
        )
    }

    companion object {
        /** The folder name of the corpus files under the app files folder. */
        const val DIR_NAME: String = "research_corpus"
        const val LATEST_RUN_FILE: String = "latest_run.txt"

        private const val TEMP_SUFFIX = ".tmp"
        private const val MAX_RUN_FILE_BYTES = 1L shl 20
        private val SHA256 = Regex("[0-9a-f]{64}")
        private val FILE_NAME = Regex("[0-9a-f]{64}\\.[a-z0-9]{1,8}")
    }
}
