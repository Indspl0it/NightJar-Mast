package dev.nightjar.mast.downloader.leak

import dev.nightjar.mast.downloader.model.AllowList
import dev.nightjar.mast.downloader.model.JobKind
import dev.nightjar.mast.downloader.tiles.plan.TileMath

/**
 * Finds the map tile of a request and checks it against the boxes of the active tile jobs. A tile
 * request is one whose host serves the tile-box templates of the allow-list and whose path matches
 * one of them.
 */
internal class TileBoxCheck(allowList: AllowList) {

    /** The result for one request. */
    sealed interface Result {
        /** The request is not a map tile request. */
        data object NotTile : Result

        /** The tile lies inside an active box. [allowedTokens] are its zoom, x and y tokens. */
        data class Inside(val allowedTokens: Set<String>) : Result

        /** The tile is outside every active box, or its zoom, x or y cannot be read. */
        data object Outside : Result
    }

    private class Template(val host: String, val regex: Regex, val slots: List<String>)

    private val templates: List<Template> = allowList.hosts.flatMap { host ->
        host.templatesFor(JobKind.TileBox).map { compile(host.host, it.text) }
    }

    /** The result for a request to [host] with the encoded [path]. */
    fun check(host: String, path: String, jobs: ActiveJobs): Result {
        for (template in templates) {
            if (!template.host.equals(host, ignoreCase = true)) continue
            val match = template.regex.matchEntire(path) ?: continue
            val values = template.slots.zip(match.groupValues.drop(1)).toMap()
            val z = values[ZOOM]?.toIntOrNull()
            val x = values[X]?.toIntOrNull()
            val y = values[Y]?.toIntOrNull()
            if (z == null || x == null || y == null) return Result.Outside
            return if (inside(z, x, y, jobs)) {
                Result.Inside(setOf(z, x, y).mapTo(HashSet()) { Tokens.normalize(it.toString()) })
            } else {
                Result.Outside
            }
        }
        return Result.NotTile
    }

    private fun inside(z: Int, x: Int, y: Int, jobs: ActiveJobs): Boolean {
        if (z !in 0..TileMath.MAX_ZOOM) return false
        val side = 1L shl z
        if (x < 0 || y < 0 || x >= side || y >= side) return false
        return jobs.tileBoxes.asSequence().take(ActiveJobs.MAX_JOBS).any { job ->
            job.zoom == z && x in job.xRange && y in job.yRange
        }
    }

    private companion object {
        const val ZOOM = "zoom"
        const val X = "x"
        const val Y = "y"

        val slot = Regex("\\{([a-z][a-z0-9]*):([a-z]+)\\}")

        /** A regex for the template [text]: digit slots capture digits, other slots capture one path part. */
        // A template without a zoom, x or y slot still marks a tile request. Its tile cannot be read,
        // so such a request is outside every box.
        fun compile(host: String, text: String): Template {
            val pattern = StringBuilder()
            val slots = ArrayList<String>()
            var last = 0
            for (match in slot.findAll(text)) {
                pattern.append(Regex.escape(text.substring(last, match.range.first)))
                pattern.append(if (match.groupValues[2] == "digits") "([0-9]+)" else "([^/]+)")
                slots += match.groupValues[1]
                last = match.range.last + 1
            }
            pattern.append(Regex.escape(text.substring(last)))
            return Template(host, Regex(pattern.toString()), slots)
        }
    }
}
