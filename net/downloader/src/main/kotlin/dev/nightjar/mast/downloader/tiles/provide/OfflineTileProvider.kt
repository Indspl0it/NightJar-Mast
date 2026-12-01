package dev.nightjar.mast.downloader.tiles.provide

import dev.nightjar.mast.downloader.tiles.fetch.MbTilesFile
import dev.nightjar.mast.downloader.tiles.fetch.TileFetchJob
import dev.nightjar.mast.downloader.tiles.plan.BoxKind
import dev.nightjar.mast.downloader.tiles.plan.GeoBox
import dev.nightjar.mast.downloader.tiles.plan.GridSnapper
import dev.nightjar.mast.store.api.DataPackDao
import dev.nightjar.mast.store.api.TileBoxRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.io.File

/** One stored map box, as Settings and the map see it. It holds grid values only. */
public data class StoredBox(
    val id: Long,
    val kind: BoxKind,
    val box: GeoBox,
    val zooms: IntRange,
    val state: String,
    val doneTiles: Int,
    val totalTiles: Int,
    val sizeBytes: Long,
    val lastUsedMs: Long?,
    /** The MBTiles file of the box. It may not exist yet. */
    val file: File,
    /** True when the box was not used for [OfflineTileProvider.STALE_AFTER_MS]. Settings offers to remove it. */
    val staleForRemoval: Boolean,
) {
    /** True when every tile is stored and the map may read the box. */
    val complete: Boolean get() = state == TileFetchJob.STATE_COMPLETE

    /**
     * True when the map may read the file: the box is complete, it stopped at the size limit, or it
     * has stored tiles and is still downloading, waiting or failed. The map draws the stored tiles of
     * such a box and leaves the other tiles empty.
     */
    val readable: Boolean get() = complete || state == TileFetchJob.STATE_PARTIAL || doneTiles > 0
}

/**
 * The only way the map gets tiles: local MBTiles files of complete boxes. It never returns a
 * network URL. The map must also run with MapLibre networking turned off.
 */
public class OfflineTileProvider(
    private val dao: DataPackDao,
    private val tilesDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /** Every stored box, ordered by id. */
    public fun boxes(): Flow<List<StoredBox>> = dao.observeBoxes().map { rows -> rows.map(::toStored) }

    /** The files of the complete boxes, oldest first, so that newer boxes draw on top. */
    public fun completeFiles(boxes: List<StoredBox>): List<File> =
        boxes.filter { it.complete && it.file.isFile }.sortedBy { it.id }.map { it.file }

    /**
     * The files that the map reads: the complete boxes and the boxes with stored tiles that still
     * download. Oldest first, so that newer boxes draw on top. A file that is written now is safe to
     * read: the writer uses write-ahead logging.
     */
    public fun readableFiles(boxes: List<StoredBox>): List<File> =
        boxes.filter { it.readable && it.file.isFile }.sortedBy { it.id }.map { it.file }

    /** True when a complete box holds the point at [zoom]. */
    public fun covers(boxes: List<StoredBox>, lat: Double, lon: Double, zoom: Int): Boolean =
        boxes.any { it.complete && zoom in it.zooms && it.box.contains(lat, lon) }

    /**
     * The snapped wide box that holds the point. The map offers it as "download this area" when
     * the point is not covered. The box reveals only the 1 degree grid cells.
     */
    public fun enclosingBox(lat: Double, lon: Double): GeoBox = GridSnapper.snapWide(GeoBox(lat, lon, lat, lon))

    /** Records that the map showed box [id] now. Returns false when no such box exists. */
    public suspend fun markUsed(id: Long): Boolean {
        val row = dao.box(id) ?: return false
        return dao.updateBox(row.copy(lastUsedMs = clock()))
    }

    /** Removes box [id]: its file, its pack rows and its box row. Returns false when no such box exists. */
    public suspend fun delete(id: Long): Boolean {
        dao.box(id) ?: return false
        val file = fileFor(id)
        if (file.exists() && !file.delete()) return false
        MbTilesFile.companions(file).forEach { it.delete() }
        dao.deletePacks(TileFetchJob.packKey(id))
        return dao.deleteBox(id)
    }

    private fun fileFor(id: Long): File = File(tilesDir, "box-$id.mbtiles")

    private fun toStored(row: TileBoxRow): StoredBox {
        val lastUse = row.lastUsedMs ?: row.createdMs
        return StoredBox(
            id = row.id,
            kind = TileFetchJob.boxKind(row.kind),
            box = GeoBox(south = row.south, west = row.west, north = row.north, east = row.east),
            zooms = row.zmin..row.zmax,
            state = row.state,
            doneTiles = row.doneCount,
            totalTiles = row.tileCount,
            sizeBytes = row.bytes,
            lastUsedMs = row.lastUsedMs,
            file = fileFor(row.id),
            staleForRemoval = clock() - lastUse >= STALE_AFTER_MS,
        )
    }

    public companion object {
        /** Boxes unused this long are offered for removal: 180 days. */
        public const val STALE_AFTER_MS: Long = 180L * 24 * 60 * 60 * 1000
    }
}
