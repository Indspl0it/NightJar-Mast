package dev.nightjar.mast.research.testrule.corpus

import android.content.Context
import android.net.Uri
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.Flow
import java.io.InputStream
import javax.inject.Inject

/**
 * One stored corpus trace, without its capture bytes.
 *
 * @property name The capture file name from the zip.
 */
data class CorpusTrace(
    val id: Long,
    val name: String,
    val origin: TraceOrigin,
    val format: CaptureFormat,
    val sha256: String,
    val labels: List<CorpusLabel>,
    val importedMs: Long,
)

/** One stored corpus run with its scores. */
data class CorpusRun(val runId: Long, val runAtMs: Long, val traceIds: List<Long>, val scores: List<CorpusScore>)

/**
 * The corpus tables (`corpus_traces`, `corpus_results`). The frozen API has no corpus store yet,
 * so this package declares this local interface. The store module binds it later; until then the
 * screen says "not available yet".
 */
interface CorpusStore {
    /** Every stored trace, newest first. Emits again after each change. */
    fun traces(): Flow<List<CorpusTrace>>

    /** The latest run, or null before the first run. */
    fun latestRun(): Flow<CorpusRun?>

    /** The trace with the capture hash [sha256], or null. */
    suspend fun findBySha(sha256: String): CorpusTrace?

    /** Stores [trace] and returns its new ID. */
    suspend fun addTrace(trace: ImportedTrace, importedMs: Long): Long

    /** The capture bytes of trace [id], or null when it is gone. */
    suspend fun capture(id: Long): ByteArray?

    /** Writes one run and returns its ID. */
    suspend fun writeRun(runAtMs: Long, traceIds: List<Long>, scores: List<CorpusScore>): Long
}

/**
 * Replays a stored capture through analyzer versions, off the live pipeline (the replay runner of
 * the replay module). Findings never reach Status or notifications.
 */
interface CorpusReplayRunner {
    /** The analyzer versions that a run can use. */
    suspend fun analyzers(): List<AnalyzerVersion>

    /**
     * Replays [capture] through [analyzers]. Finding times use the trace clock of the labels.
     *
     * @throws Exception when the capture cannot be decoded. The caller shows a failed trace.
     */
    suspend fun replay(
        traceId: Long,
        format: CaptureFormat,
        capture: ByteArray,
        analyzers: List<AnalyzerVersion>,
    ): List<CorpusFinding>
}

/** Opens a document that the user picked through the Storage Access Framework. */
fun interface DocumentOpener {
    /** The stream of [uri], or null when it cannot be opened. The caller closes it. */
    fun open(uri: Uri): InputStream?
}

/** [DocumentOpener] through the content resolver. A refused permission gives null. */
class ContentDocumentOpener @Inject constructor(
    @ApplicationContext private val context: Context,
) : DocumentOpener {
    override fun open(uri: Uri): InputStream? = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class CorpusSourcesModule {
    @BindsOptionalOf
    abstract fun store(): CorpusStore

    @BindsOptionalOf
    abstract fun runner(): CorpusReplayRunner

    companion object {
        @Provides
        fun opener(opener: ContentDocumentOpener): DocumentOpener = opener
    }
}
