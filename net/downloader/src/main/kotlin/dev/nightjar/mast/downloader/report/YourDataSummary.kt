package dev.nightjar.mast.downloader.report

import dev.nightjar.mast.downloader.legacy.LegacyTileBoxes
import dev.nightjar.mast.store.api.DataPackDao
import dev.nightjar.mast.store.api.DataPackRow
import dev.nightjar.mast.store.api.TileBoxRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlin.coroutines.cancellation.CancellationException

/**
 * The last successful update of one kind of data.
 *
 * @property kind the data kind, for example "tiles_box" or "auto_box".
 * @property version the version of the newest installed pack of the kind.
 * @property installedMs when that pack was installed, in epoch milliseconds.
 */
data class DataKindUpdate(val kind: String, val version: Int, val installedMs: Long)

/** One installed data pack and its size on the device. */
data class InstalledPack(val packKey: String, val kind: String, val version: Int, val sizeBytes: Long)

/** What the log proves about uploads. */
enum class UploadProof {
    /** The log has no request body bytes and no sent request other than GET. */
    NOTHING_UPLOADED,

    /** The log has request body bytes or a sent request other than GET. */
    UPLOAD_FOUND,

    /** The log is not read yet or cannot be read. Never shown as "Nothing is uploaded". */
    NOT_KNOWN,
}

/**
 * What the "Your data" screen shows about downloads.
 *
 * @property lastUpdates the last successful update of each data kind, newest first. Empty when
 *   no pack is installed or [packsKnown] is false.
 * @property packs the installed packs, by kind and key, at most [YourDataSummaryReader.MAX_PACKS].
 * @property packsOmitted the number of installed packs left out of [packs] by the cap.
 * @property installedBytes the size of all installed packs, the omitted ones included.
 * @property packsKnown false while the packs are not read yet or cannot be read.
 * @property upload what the log proves about uploads.
 */
data class YourDataSummary(
    val lastUpdates: List<DataKindUpdate>,
    val packs: List<InstalledPack>,
    val packsOmitted: Int,
    val installedBytes: Long,
    val packsKnown: Boolean,
    val upload: UploadProof,
) {
    /** True only when the log proves that nothing was uploaded. */
    val showsNothingUploaded: Boolean
        get() = upload == UploadProof.NOTHING_UPLOADED
}

/**
 * Builds the [YourDataSummary] from the installed packs and the download
 * log. Everything comes from the device, so it works with no network.
 *
 * Each part starts as not known, so the first summary comes at once and fills in as each part is
 * read. A part that fails stays not known: it never reads as empty or safe.
 */
class YourDataSummaryReader(
    private val packs: DataPackDao,
    private val log: DownloadLogRepository,
) {
    /** The summary, then a new value after each change. */
    fun summary(): Flow<YourDataSummary> = combine(
        activePacks().onStart { emit(null) },
        log.scans().onStart { emit(null) },
    ) { rows, scan -> build(rows, scan) }
        .distinctUntilChanged()

    /** The active pack of each tile box, after each change of the boxes. Null when not readable. */
    private fun activePacks(): Flow<List<DataPackRow>?> = packs.observeBoxes()
        .map<List<TileBoxRow>, List<DataPackRow>?> { boxes ->
            try {
                boxes.mapNotNull { packs.activePack(LegacyTileBoxes.packKey(it.id)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                null
            }
        }
        .catch { emit(null) }

    companion object {
        /** The most packs that the summary lists. */
        const val MAX_PACKS: Int = 200

        /** The summary of the active pack [rows] (null: not known) and the log [scan]. */
        internal fun build(rows: List<DataPackRow>?, scan: LogScan?): YourDataSummary {
            val sorted = rows.orEmpty()
                .distinctBy { it.packKey }
                .sortedWith(compareBy<DataPackRow>({ it.kind }, { it.packKey }))
            val lastUpdates = sorted.groupBy { it.kind }
                .map { (kind, packsOfKind) ->
                    val newest = packsOfKind.maxWith(compareBy<DataPackRow>({ it.installedMs }, { it.version }))
                    DataKindUpdate(kind, newest.version, newest.installedMs)
                }
                .sortedByDescending { it.installedMs }
            var installed = 0L
            sorted.forEach { installed = saturatingAdd(installed, it.sizeBytes.coerceAtLeast(0)) }
            return YourDataSummary(
                lastUpdates = lastUpdates,
                packs = sorted.take(MAX_PACKS).map { InstalledPack(it.packKey, it.kind, it.version, it.sizeBytes) },
                packsOmitted = (sorted.size - MAX_PACKS).coerceAtLeast(0),
                installedBytes = installed,
                packsKnown = rows != null,
                upload = when {
                    scan == null -> UploadProof.NOT_KNOWN
                    scan.nothingUploaded -> UploadProof.NOTHING_UPLOADED
                    else -> UploadProof.UPLOAD_FOUND
                },
            )
        }
    }
}
