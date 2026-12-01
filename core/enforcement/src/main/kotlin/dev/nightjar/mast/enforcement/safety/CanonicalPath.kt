package dev.nightjar.mast.enforcement.safety

/**
 * The shape check of a modem file path. It names no path and no item: it only tells whether a
 * path is canonical, so data files and the bridge calls never carry a path with a dot part, an
 * empty part or a NUL character.
 */
object CanonicalPath {
    /** The parts of a canonical absolute path, or null when the path is not canonical. */
    fun parts(path: String): List<String>? {
        if (path.contains('\u0000') || !path.startsWith("/")) return null
        val parts = path.substring(1).split('/')
        return if (parts.all { it.isNotEmpty() && it != "." && it != ".." }) parts else null
    }

    /** True when [path] is a canonical absolute path. */
    fun isCanonical(path: String): Boolean = parts(path) != null
}
