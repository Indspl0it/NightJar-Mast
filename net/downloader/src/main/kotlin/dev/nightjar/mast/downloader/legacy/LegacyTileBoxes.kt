package dev.nightjar.mast.downloader.legacy

import dev.nightjar.mast.downloader.regions.ManifestRegion
import dev.nightjar.mast.downloader.tiles.plan.GeoBox
import dev.nightjar.mast.store.api.DataPackDao
import dev.nightjar.mast.store.api.TileBoxRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.File

/** One MBTiles box that an earlier version of the app downloaded. It holds grid values only. */
public data class LegacyBox(
    val id: Long,
    val box: GeoBox,
    val minZoom: Int,
    val maxZoom: Int,
    val sizeBytes: Long,
    /** The MBTiles file of the box. It may not exist. */
    val file: File,
    /** True when the map may read the file: the box is complete or stopped with stored tiles. */
    val readable: Boolean,
)

/**
 * The MBTiles boxes that earlier versions downloaded. The app downloads no more of them. The map
 * still reads them until a complete region file covers the same area; the same event then deletes
 * them. This class only reads and deletes: it never writes a tile.
 */
public class LegacyTileBoxes(
    private val dao: DataPackDao,
    private val tilesDir: File,
) {

    /** Every stored box, ordered by id. Emits again on each change. */
    public fun boxes(): Flow<List<LegacyBox>> = dao.observeBoxes().map { rows -> rows.map(::toBox) }

    /** The files that the map reads, oldest first, so that newer boxes draw on top. */
    public fun readableFiles(boxes: List<LegacyBox>): List<File> =
        boxes.filter { it.readable && it.file.isFile }.sortedBy { it.id }.map { it.file }

    /** Removes box [id]: its file, its pack rows and its box row. Returns false when no such box exists or the file stays. */
    public suspend fun delete(id: Long): Boolean {
        dao.box(id) ?: return false
        val file = fileFor(id)
        if (file.exists() && !file.delete()) return false
        companions(file).forEach { it.delete() }
        dao.deletePacks(packKey(id))
        return dao.deleteBox(id)
    }

    /**
     * Removes every box that a complete region covers, and returns the ids of the removed boxes.
     * [complete] are the regions of the manifest whose file is complete on the phone. A box counts
     * as covered when its corners, edge middles and centre all lie inside the outline of one region.
     */
    public suspend fun deleteCoveredBy(complete: List<ManifestRegion>): List<Long> {
        if (complete.isEmpty()) return emptyList()
        val removed = ArrayList<Long>()
        for (row in dao.boxes()) {
            val box = GeoBox(south = row.south, west = row.west, north = row.north, east = row.east)
            if (complete.any { covers(it, box) } && delete(row.id)) removed += row.id
        }
        return removed
    }

    private suspend fun DataPackDao.boxes(): List<TileBoxRow> = observeBoxes().first()

    private fun fileFor(id: Long): File = File(tilesDir, "box-$id.mbtiles")

    private fun toBox(row: TileBoxRow): LegacyBox = LegacyBox(
        id = row.id,
        box = GeoBox(south = row.south, west = row.west, north = row.north, east = row.east),
        minZoom = row.zmin,
        maxZoom = row.zmax,
        sizeBytes = row.bytes,
        file = fileFor(row.id),
        readable = row.state == STATE_COMPLETE || row.state == STATE_PARTIAL || row.doneCount > 0,
    )

    public companion object {
        internal const val STATE_COMPLETE: String = "complete"
        internal const val STATE_PARTIAL: String = "partial"

        /** The pack key of a box in the pack table. */
        public fun packKey(boxId: Long): String = "tiles:box:$boxId"

        /** The files that go with a box file: the log, the shared memory file and the old journal. */
        internal fun companions(file: File): List<File> =
            listOf(File(file.path + "-wal"), File(file.path + "-shm"), File(file.path + "-journal"))

        /** True when [region] holds the whole [box]: nine sample points of the box lie inside the outline. */
        internal fun covers(region: ManifestRegion, box: GeoBox): Boolean {
            val midLat = (box.south + box.north) / 2
            val midLon = (box.west + box.east) / 2
            val lats = doubleArrayOf(box.south, midLat, box.north)
            val lons = doubleArrayOf(box.west, midLon, box.east)
            return lats.all { lat -> lons.all { lon -> region.contains(lat, lon) } }
        }
    }
}
