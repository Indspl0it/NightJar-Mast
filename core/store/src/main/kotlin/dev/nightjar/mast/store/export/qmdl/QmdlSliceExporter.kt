package dev.nightjar.mast.store.export.qmdl

import dev.nightjar.mast.store.api.EncryptedFiles
import dev.nightjar.mast.store.api.RawDao
import dev.nightjar.mast.store.api.RawSliceRow
import dev.nightjar.mast.store.api.RawSliceState
import dev.nightjar.mast.store.export.bundle.RawFileSource
import java.io.File
import java.io.IOException
import java.io.InputStream

/** How the raw capture of an export is filtered. */
enum class QmdlFilterMode {
    /** The identifier-bearing frames are removed and the CRCs are recomputed. */
    IDENTIFIERS_REMOVED,

    /** The slice goes out as it was recorded. Only an export without redaction uses it. */
    AS_RECORDED,
}

/**
 * Gives the QMDL slices of an export as raw files under `raw/`, decrypted, and filtered by default.
 *
 * - The slices of the chosen incidents, or else every slice that overlaps the window. Only
 *   complete QMDL slices count; a slice that is still being written or that failed is left out.
 * - Each slice is `raw/slice-<id>.qmdl`. The bundle writer lists each raw file with its SHA-256 in
 *   the hash chain.
 * - The plaintext never touches the disk: the slice file is decrypted while it is read.
 * - [QmdlFilterMode.IDENTIFIERS_REMOVED] removes the frames of [policy] and recomputes the CRCs.
 *   The export sheet must still warn that a raw capture can hold identifiers the filter does not know.
 *
 * @param folder the slice folder (filesDir/slices).
 * @param maxSlices the most slices in one export. More are left out and counted.
 */
class QmdlSliceExporter(
    private val raw: RawDao,
    private val files: EncryptedFiles,
    private val folder: File,
    private val policy: QmdlFramePolicy = QmdlFramePolicy(),
    private val maxSlices: Int = DEFAULT_MAX_SLICES,
) {
    init {
        require(maxSlices >= 1) { "At least one slice: $maxSlices" }
    }

    /**
     * The chosen slices.
     *
     * @property files the raw files, by slice start.
     * @property leftOut complete slices left out after [maxSlices].
     * @property notComplete slices left out because they are still being written or failed.
     */
    data class Selection(val files: List<RawFileSource>, val leftOut: Int, val notComplete: Int)

    /**
     * The QMDL slices of the window [fromMs] to [toMs], or of [incidentIds] when that is not
     * empty, as raw files filtered with [mode].
     */
    suspend fun select(fromMs: Long, toMs: Long, incidentIds: Set<Long>, mode: QmdlFilterMode): Selection {
        require(fromMs <= toMs) { "The window ends before it starts." }
        val rows = if (incidentIds.isEmpty()) {
            raw.slicesBetween(fromMs, toMs)
        } else {
            incidentIds.sorted().flatMap { raw.slicesForIncident(it) }
        }
        val qmdl = rows.filter { it.kind == KIND_QMDL }.distinctBy { it.id }
        val complete = qmdl.filter { it.state == RawSliceState.COMPLETE && it.sizeBytes > 0 }
            .sortedWith(compareBy({ it.fromMs }, { it.id }))
        val chosen = complete.take(maxSlices)
        return Selection(
            files = chosen.map { row ->
                RawFileSource(pathOf(row), row.fromMs, identifiersRemoved = mode == QmdlFilterMode.IDENTIFIERS_REMOVED) {
                    open(row, mode)
                }
            },
            leftOut = complete.size - chosen.size,
            notComplete = qmdl.size - complete.size,
        )
    }

    /**
     * Opens the decrypted slice [row], filtered with [mode]. [stats] receives the filter counters.
     *
     * @throws IOException when the file name is not a plain name or the file cannot be read.
     */
    fun open(row: RawSliceRow, mode: QmdlFilterMode, stats: QmdlFilterStats = QmdlFilterStats()): InputStream {
        if (!SAFE_NAME.matches(row.fileName) || row.fileName == "." || row.fileName == "..") {
            throw IOException("A slice file name is not valid.")
        }
        val file = File(folder, row.fileName)
        if (!file.isFile) throw IOException("The slice file of slice ${row.id} is missing.")
        val plain = try {
            files.source(file)
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            throw IOException("The slice file of slice ${row.id} cannot be decrypted.", e)
        }
        return when (mode) {
            QmdlFilterMode.IDENTIFIERS_REMOVED -> QmdlFilterInputStream(plain, policy, stats)
            QmdlFilterMode.AS_RECORDED -> plain
        }
    }

    companion object {
        const val KIND_QMDL: String = "qmdl"
        const val DEFAULT_MAX_SLICES: Int = 64
        private val SAFE_NAME = Regex("^[A-Za-z0-9._-]{1,128}$")

        /** The bundle path of the slice [row]. */
        fun pathOf(row: RawSliceRow): String = "raw/slice-${row.id}.qmdl"
    }
}
