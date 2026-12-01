package dev.nightjar.mast.app.wiring.settingsdata

import dev.nightjar.mast.recorder.budget.RecorderStorage
import dev.nightjar.mast.ui.settings.data.HistoryStorageBreakdown
import dev.nightjar.mast.ui.settings.data.HistoryStorageDetail
import dev.nightjar.mast.ui.settings.data.StorageKind
import dev.nightjar.mast.ui.settings.data.StoragePart
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * The size of the stored history by part, from the store tables and the encrypted modem log slices.
 *
 * A part whose tables cannot be read is left out, never shown as 0. When no part can be read, the
 * detail is null and the History sheet shows the total size only.
 *
 * @param slicesFolder gives the folder of the recorder slices. It is called on [io].
 */
class StoreHistoryBreakdown(
    private val storage: RecorderStorage,
    private val slicesFolder: () -> File,
    private val io: CoroutineContext,
) : HistoryStorageBreakdown {

    override suspend fun detail(): HistoryStorageDetail? {
        val parts = ArrayList<StoragePart>()
        var since: Long? = null
        for (kind in StorageKind.entries) {
            val tables = TABLES.getValue(kind)
            val usage = try {
                storage.usage(tables)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            var bytes = usage?.bytes
            if (kind == StorageKind.CAPTURES) {
                val slices = withContext(io) { sliceBytes(slicesFolder()) }
                bytes = when {
                    bytes == null && slices == null -> null
                    else -> saturatingSum(bytes ?: 0L, slices ?: 0L)
                }
            }
            if (bytes != null) parts += StoragePart(kind, bytes)
            usage?.oldestMs?.let { oldest -> since = since?.let { minOf(it, oldest) } ?: oldest }
        }
        return if (parts.isEmpty()) null else HistoryStorageDetail(parts, since)
    }

    private fun sliceBytes(folder: File): Long? = try {
        folder.listFiles()?.filter { it.isFile }?.fold(0L) { total, file -> saturatingSum(total, file.length()) }
    } catch (_: SecurityException) {
        null
    }

    private fun saturatingSum(a: Long, b: Long): Long = if (b > Long.MAX_VALUE - a) Long.MAX_VALUE else a + b

    companion object {
        /** The store tables of each part. */
        val TABLES: Map<StorageKind, List<String>> = mapOf(
            StorageKind.SIGNAL_SAMPLES to listOf(
                "cell_samples", "neighbour_reports", "sib_neighbour_lists", "modem_rates", "net_type_spans",
                "location_fixes", "cell_sample_rollups", "modem_rate_rollups",
            ),
            StorageKind.CELLS to listOf("cells", "cell_sightings", "towers"),
            StorageKind.EVENTS_AND_INCIDENTS to listOf(
                "events", "incidents", "incident_cells", "incident_sims", "incident_actions", "incident_gates",
                "findings", "finding_evidence", "pins", "pinned_events",
            ),
            StorageKind.CAPTURES to listOf("raw_frames", "raw_slices"),
        )
    }
}
