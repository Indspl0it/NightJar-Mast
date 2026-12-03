package dev.nightjar.mast.app.wiring.settingsdata

import dev.nightjar.mast.downloader.legacy.LegacyBox
import dev.nightjar.mast.downloader.regions.RegionManifest
import dev.nightjar.mast.downloader.regions.RegionPlanResult
import dev.nightjar.mast.downloader.regions.RegionStatus
import dev.nightjar.mast.store.api.MapRegionRow
import dev.nightjar.mast.ui.settings.data.AvailableRegion
import dev.nightjar.mast.ui.settings.data.MapRegion
import dev.nightjar.mast.ui.settings.data.MapRegionSource
import dev.nightjar.mast.ui.settings.data.MapRegionState
import java.util.Locale
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * What the "Map data" sheet needs from the downloader. A seam for tests: the app binds the region
 * controller and the old boxes of the downloader to it.
 */
interface RegionDataPort {
    /** Every region row, then every change. */
    fun rows(): Flow<List<MapRegionRow>>

    /** The state of the download, then every change. */
    val status: Flow<RegionStatus>

    /** The verified list of regions, or null while the phone has none. Then every change. */
    val manifest: Flow<RegionManifest?>

    /** The boxes of earlier versions, then every change. */
    fun oldBoxes(): Flow<List<LegacyBox>>

    suspend fun addRegion(id: String): RegionPlanResult

    /** Downloads region [id] again after its file failed the hash check. */
    suspend fun downloadAgain(id: String): RegionPlanResult

    suspend fun removeRegion(id: String)

    /** Removes old box [id]. Returns false when it does not exist or its file stays. */
    suspend fun removeOldBox(id: Long): Boolean
}

/**
 * The map regions of the "Map data" sheet: the region files of the phone (complete, downloading and
 * waiting) and the old boxes that no region file covers yet, and the actions Add and Remove.
 *
 * A row of an older build that waits for its newer build is listed once, by region: the complete
 * build shows, the pending build adds the progress. A region with a failed file and no pending build
 * shows as failed, with the action to download it again.
 */
class StoreMapRegionSource(private val port: RegionDataPort) : MapRegionSource {

    override val regions: Flow<List<MapRegion>> =
        combine(port.rows(), port.status, port.oldBoxes()) { rows, status, boxes -> regionsOf(rows, status, boxes) }

    override val available: Flow<List<AvailableRegion>> = combine(port.manifest, port.rows()) { manifest, rows ->
        availableOf(manifest, rows)
    }

    override suspend fun add(id: String) {
        port.addRegion(id)
    }

    override suspend fun downloadAgain(id: String) {
        port.downloadAgain(id)
    }

    override suspend fun remove(id: String) {
        if (id.startsWith(BOX_PREFIX)) {
            id.removePrefix(BOX_PREFIX).toLongOrNull()?.let { port.removeOldBox(it) }
        } else {
            port.removeRegion(id)
        }
    }

    internal companion object {
        const val BOX_PREFIX = "box-"
        private const val PERCENT_MAX = 100L

        /** The rows of the sheet. Pure, for tests. */
        fun regionsOf(rows: List<MapRegionRow>, status: RegionStatus, boxes: List<LegacyBox>): List<MapRegion> {
            val perRegion = rows.groupBy { it.id }.map { (id, builds) ->
                val complete = builds.filter { it.state == MapRegionRow.STATE_COMPLETE }.maxByOrNull { it.build }
                val pending = builds.filter { it.state == MapRegionRow.STATE_PENDING }.maxByOrNull { it.build }
                val failed = builds.filter { it.state == MapRegionRow.STATE_CORRUPT }.maxByOrNull { it.build }
                val shown = complete ?: pending ?: failed ?: builds.first()
                val downloading = (status as? RegionStatus.Downloading)?.takeIf { it.regionId == id }
                val percent = downloading?.let { percentOf(it.doneBytes, it.totalBytes) }
                    ?: pending?.takeIf { complete == null }?.let { percentOf(it.doneBytes, it.bytes) }
                MapRegion(
                    name = shown.name,
                    bytes = maxOf(0L, shown.bytes),
                    updatedMs = complete?.lastUsedMs ?: complete?.createdMs,
                    id = id,
                    state = when {
                        downloading != null -> MapRegionState.DOWNLOADING
                        complete != null -> MapRegionState.READY
                        pending == null && failed != null -> MapRegionState.FAILED_CHECK
                        else -> MapRegionState.WAITING
                    },
                    percent = percent,
                )
            }
            val old = boxes.filter { it.readable }.map { box ->
                MapRegion(
                    name = corners(box),
                    bytes = maxOf(0L, box.sizeBytes),
                    id = BOX_PREFIX + box.id,
                    state = MapRegionState.OLD_BOX,
                )
            }
            return perRegion + old
        }

        /** The regions of [manifest] that have no row on the phone. */
        fun availableOf(manifest: RegionManifest?, rows: List<MapRegionRow>): List<AvailableRegion> {
            manifest ?: return emptyList()
            val have = rows.map { it.id }.toSet()
            return manifest.regions.filter { it.id !in have }.map { AvailableRegion(it.id, it.name, it.bytes) }
        }

        private fun percentOf(done: Long, total: Long): Int =
            if (total <= 0) 0 else (done.coerceAtLeast(0L) * PERCENT_MAX / total).toInt().coerceIn(0, PERCENT_MAX.toInt())

        private fun corners(box: LegacyBox): String = String.format(
            Locale.ROOT,
            "%.1f,%.1f to %.1f,%.1f",
            box.box.south,
            box.box.west,
            box.box.north,
            box.box.east,
        )
    }
}
