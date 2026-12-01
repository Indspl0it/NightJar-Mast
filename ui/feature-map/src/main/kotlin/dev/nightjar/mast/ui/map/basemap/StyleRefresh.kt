package dev.nightjar.mast.ui.map.basemap

/** One vector source whose tile file got new tiles: the source [id] and its `mbtiles://` [url]. */
internal data class SourceUpdate(val id: String, val url: String)

/** What the map must do to show a new style text. */
internal sealed interface StyleChange {
    /** The style is the same. Nothing to do. */
    data object None : StyleChange

    /** The style changed, or none was applied. The map loads the whole style. */
    data object Full : StyleChange

    /**
     * Only the tile revision of some sources changed: boxes that still download stored new tiles.
     * The map reloads these sources and keeps the rest of the style as it is.
     */
    data class Sources(val updates: List<SourceUpdate>) : StyleChange
}

/**
 * Tells a real style change from a tile revision change. The style text of the offline base map
 * carries one revision for each source whose box still downloads, in its `metadata`. The map
 * reloads the whole style only when something else changed. Pure, for tests.
 */
internal object StyleRefresh {

    /** The key in the style `metadata` with the revision of each source. */
    const val REVISIONS_KEY: String = "nightjar:tile-revisions"

    private val revisionsBlock = Regex("\"" + Regex.escape(REVISIONS_KEY) + "\":\\{([^}]*)\\}")
    private val entry = Regex("\"([^\"]+)\":(\\d+)")

    /** The change from the [applied] style to the [next] style. A null [applied] means none is applied. */
    fun diff(applied: String?, next: String): StyleChange {
        if (applied == null) return StyleChange.Full
        if (applied == next) return StyleChange.None
        if (withoutRevisions(applied) != withoutRevisions(next)) return StyleChange.Full
        val before = revisionsOf(applied)
        val after = revisionsOf(next)
        val changed = after.filter { (id, revision) -> before[id] != revision }.keys
        // A revision that appears or goes away comes with a change of the box list, which the
        // check above already found. This is a defence: treat it as a full change.
        if (before.keys != after.keys) return StyleChange.Full
        val updates = changed.mapNotNull { id -> urlOf(next, id)?.let { SourceUpdate(id, it) } }
        return if (updates.size == changed.size) StyleChange.Sources(updates) else StyleChange.Full
    }

    /** The revision of each source in [style], by source id. */
    fun revisionsOf(style: String): Map<String, Long> {
        val block = revisionsBlock.find(style)?.groupValues?.get(1) ?: return emptyMap()
        return entry.findAll(block).associate { it.groupValues[1] to (it.groupValues[2].toLongOrNull() ?: 0L) }
    }

    /** The style text with the revisions removed. Two texts with the same result differ only in tiles. */
    fun withoutRevisions(style: String): String = revisionsBlock.replace(style, "\"$REVISIONS_KEY\":{}")

    /**
     * The `mbtiles://` URL of source [id], or null. The text is the compact JSON of the style
     * builder: `"id":{"type":"vector","url":"mbtiles://..."}`.
     */
    fun urlOf(style: String, id: String): String? {
        val source = Regex("\"" + Regex.escape(id) + "\":\\{[^}]*?\"url\":\"([^\"]*)\"").find(style) ?: return null
        return source.groupValues[1]
    }

    /**
     * The URL to give the source for the reload. The two forms name the same file: the second adds one
     * slash after the scheme, which the file path ignores. Setting a different text makes the map
     * load the source again and read the tiles that were stored since.
     */
    fun nudged(url: String, odd: Boolean): String {
        val plain = url.replaceFirst("mbtiles:////", "mbtiles:///")
        return if (odd) plain.replaceFirst("mbtiles:///", "mbtiles:////") else plain
    }
}
