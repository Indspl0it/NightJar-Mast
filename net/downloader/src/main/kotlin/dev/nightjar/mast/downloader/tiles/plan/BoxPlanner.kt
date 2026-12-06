package dev.nightjar.mast.downloader.tiles.plan

import kotlin.random.Random

/** The full plan for one box: the snapped box, the zoom range and every tile, in shuffled fetch order. */
public class BoxPlan internal constructor(
    public val kind: BoxKind,
    public val box: GeoBox,
    public val zooms: IntRange,
    public val tiles: List<TileCoord>,
) {
    /** Number of tiles to fetch. */
    public val tileCount: Int get() = tiles.size

    /** Stable text key of the box and zoom range. It holds grid values only. */
    public val key: String
        get() = "${kind.dbValue}:${box.south}:${box.west}:${box.north}:${box.east}:z${zooms.first}-${zooms.last}"
}

/**
 * Plans whole-box tile downloads. A box is a wide box, the circle around a new place, or a block of
 * tiles that holds the area on screen. Tiles are never fetched one by one for a viewport.
 */
public object BoxPlanner {
    /** Zoom range of a wide box. */
    public val WIDE_ZOOMS: IntRange = 0..12

    /** Most tiles in one map tile download: the offline download limit of the tile host's terms. */
    public const val MAX_TILES_PER_DOWNLOAD: Long = 3_000

    /**
     * Most bytes in one map tile download: the 50 MB offline download limit of the tile host's
     * terms, counted as 50,000,000 bytes so it is within the limit in either unit.
     */
    public const val MAX_BYTES_PER_DOWNLOAD: Long = 50_000_000

    /** The tile size of a dense area, for the size check before a download. */
    public const val HIGH_BYTES_PER_TILE: Long = 11_000

    /**
     * [zooms] without the highest levels that would make [box] pass [maxTiles] tiles. Null when
     * even the lowest zoom alone passes it. The automatic downloads use it.
     */
    public fun zoomsWithin(box: GeoBox, zooms: IntRange, maxTiles: Long = MAX_TILES_PER_DOWNLOAD): IntRange? {
        var last = zooms.last
        while (last >= zooms.first && TileMath.countFor(box, zooms.first..last) > maxTiles) last--
        return if (last < zooms.first) null else zooms.first..last
    }

    /** One download of a split area: a box and its zoom range. */
    public data class Part(val box: GeoBox, val zooms: IntRange)

    /**
     * Splits [box] at [zooms] into separate downloads, each within [maxTiles] tiles and, at
     * [HIGH_BYTES_PER_TILE], within [maxBytes]. It first splits by zoom bands, so each part keeps
     * the whole box (it reveals no smaller area). Only a single zoom level that alone passes a
     * limit is split by area, in halves along the longer side. Parts are in zoom order.
     */
    public fun splitForDownload(
        box: GeoBox,
        zooms: IntRange,
        maxTiles: Long = MAX_TILES_PER_DOWNLOAD,
        maxBytes: Long = MAX_BYTES_PER_DOWNLOAD,
    ): List<Part> {
        require(!zooms.isEmpty()) { "Zoom range is empty." }
        val tileLimit = minOf(maxTiles, maxBytes / HIGH_BYTES_PER_TILE).coerceAtLeast(1)
        return split(box, zooms, tileLimit, depth = 0)
    }

    private fun split(box: GeoBox, zooms: IntRange, tileLimit: Long, depth: Int): List<Part> {
        val out = ArrayList<Part>()
        var start = zooms.first
        var count = 0L
        for (z in zooms) {
            val level = TileMath.countFor(box, z..z)
            if (level > tileLimit && depth < MAX_SPLIT_DEPTH) {
                // This level alone passes the limit: close the band, then split the rest by area.
                if (z > start) out += Part(box, start until z)
                for (half in halves(box)) out += split(half, z..zooms.last, tileLimit, depth + 1)
                return out
            }
            if (count + level > tileLimit && z > start) {
                out += Part(box, start until z)
                start = z
                count = 0
            }
            count += level
        }
        out += Part(box, start..zooms.last)
        return out
    }

    private fun halves(box: GeoBox): List<GeoBox> {
        val height = box.north - box.south
        val width = box.east - box.west
        return if (height >= width) {
            val mid = box.south + height / 2
            listOf(box.copy(north = mid), box.copy(south = mid))
        } else {
            val mid = box.west + width / 2
            listOf(box.copy(east = mid), box.copy(west = mid))
        }
    }

    private const val MAX_SPLIT_DEPTH = 16

    /** Plans a wide box: snapped to the 1 degree grid, at least 2 x 2 cells, zoom 0 to 12. */
    public fun planWide(requested: GeoBox, random: Random = Random.Default): BoxPlan =
        planSnapped(BoxKind.TilesBox, GridSnapper.snapWide(requested), WIDE_ZOOMS, random)

    /** Plans a first wide box from a coarse position. The position is used on the phone only. */
    public fun planWideAround(lat: Double, lon: Double, random: Random = Random.Default): BoxPlan =
        planSnapped(BoxKind.TilesBox, GridSnapper.proposeAround(lat, lon, random = random), WIDE_ZOOMS, random)

    /**
     * Plans a stored box as the fetch job reads it back: an automatic box that is a circle box (see
     * [CircleArea]) holds only the tiles that touch its circle; every other box holds all the tiles
     * of its rectangle.
     */
    public fun planArea(kind: BoxKind, box: GeoBox, zooms: IntRange, random: Random = Random.Default): BoxPlan {
        require(!zooms.isEmpty() && zooms.first >= 0 && zooms.last <= TileMath.MAX_ZOOM) { "Zoom range is not valid." }
        val tiles = if (kind == BoxKind.AutoBox && CircleArea.isCircleBox(box)) {
            TileMath.enumerateCircle(box, zooms)
        } else {
            TileMath.enumerate(box, zooms)
        }
        return BoxPlan(kind, box, zooms, tiles.shuffled(random))
    }

    /**
     * Splits the circle box [box] at [zooms] into separate downloads, each within [maxTiles] tiles
     * and, at [HIGH_BYTES_PER_TILE], within [maxBytes]. Parts are bands of zoom levels that keep the
     * whole circle. A single zoom level that alone passes a limit (a circle far from the equator)
     * is split by area into rectangles from that level up. A box that is not a circle box is split
     * as [splitForDownload] does.
     */
    public fun splitCircle(
        box: GeoBox,
        zooms: IntRange,
        maxTiles: Long = MAX_TILES_PER_DOWNLOAD,
        maxBytes: Long = MAX_BYTES_PER_DOWNLOAD,
    ): List<Part> {
        require(!zooms.isEmpty()) { "Zoom range is empty." }
        if (!CircleArea.isCircleBox(box)) return splitForDownload(box, zooms, maxTiles, maxBytes)
        val tileLimit = minOf(maxTiles, maxBytes / HIGH_BYTES_PER_TILE).coerceAtLeast(1)
        val out = ArrayList<Part>()
        var start = zooms.first
        var count = 0L
        for (z in zooms) {
            val level = TileMath.countCircle(box, z..z)
            if (level > tileLimit) {
                if (z > start) out += Part(box, start until z)
                out += split(box, z..zooms.last, tileLimit, depth = 0)
                return out
            }
            if (count + level > tileLimit && z > start) {
                out += Part(box, start until z)
                start = z
                count = 0
            }
            count += level
        }
        out += Part(box, start..zooms.last)
        return out
    }

    /** Plans an already snapped [box]. Other planners use this with their own grid and zoom range. */
    public fun planSnapped(kind: BoxKind, box: GeoBox, zooms: IntRange, random: Random = Random.Default): BoxPlan {
        require(!zooms.isEmpty() && zooms.first >= 0 && zooms.last <= TileMath.MAX_ZOOM) { "Zoom range is not valid." }
        return BoxPlan(kind, box, zooms, TileMath.enumerate(box, zooms).shuffled(random))
    }
}
