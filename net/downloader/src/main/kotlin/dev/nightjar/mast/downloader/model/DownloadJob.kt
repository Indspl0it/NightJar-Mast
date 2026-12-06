package dev.nightjar.mast.downloader.model

/** A coarse grid cell for the request log. It is far too coarse to locate the user. */
public data class GridBox(val row: Int, val column: Int) {
    public companion object {
        /** Zoom level of the grid: 16 columns by 16 rows for the world. */
        public const val GRID_ZOOM: Int = 4

        /** The grid box that holds tile ([x], [y]) at [zoom]. */
        public fun ofTile(zoom: Int, x: Int, y: Int): GridBox {
            val shift = zoom - GRID_ZOOM
            return if (shift >= 0) GridBox(y shr shift, x shr shift) else GridBox(y shl -shift, x shl -shift)
        }
    }
}

/**
 * One request a job wants to make: a host and a path, both taken from the allow-list.
 * It carries no query, no body and no headers. Only [JobUrls] creates it.
 */
public class DownloadTarget internal constructor(
    public val host: String,
    public val path: String,
    public val kind: JobKind,
    public val regionBox: GridBox?,
)

/** The typed jobs. There is no other job type, and no job takes a URL or a host. */
public sealed interface DownloadJob {
    public val kind: JobKind
}

/** Map tiles for a rectangle of tiles at one zoom level. */
public class TileBoxJob private constructor(
    public val zoom: Int,
    public val xRange: IntRange,
    public val yRange: IntRange,
) : DownloadJob {
    override val kind: JobKind get() = JobKind.TileBox

    /** Number of tiles in the box. */
    public val tileCount: Long get() = (xRange.last - xRange.first + 1L) * (yRange.last - yRange.first + 1L)

    public companion object {
        public const val MAX_ZOOM: Int = 16
        public const val MAX_TILES: Long = 4096

        /** Returns null when the box is empty, outside the tile grid, or larger than [MAX_TILES]. */
        public fun of(zoom: Int, xRange: IntRange, yRange: IntRange): TileBoxJob? {
            if (zoom !in 0..MAX_ZOOM) return null
            if (xRange.isEmpty() || yRange.isEmpty()) return null
            val side = 1 shl zoom
            if (xRange.first < 0 || yRange.first < 0 || xRange.last >= side || yRange.last >= side) return null
            val job = TileBoxJob(zoom, xRange, yRange)
            return if (job.tileCount <= MAX_TILES) job else null
        }
    }
}
