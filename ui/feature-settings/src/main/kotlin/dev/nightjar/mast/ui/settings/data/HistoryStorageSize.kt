package dev.nightjar.mast.ui.settings.data

/**
 * The disk space that the stored history uses. The app binds it over the store database; until
 * then the optional binding is empty and the history sheet says that the size is not known.
 */
fun interface HistoryStorageSize {
    /**
     * The bytes that the stored history uses on disk, or null when the size cannot be read. It
     * reads files, so the implementation moves off the main thread.
     */
    suspend fun bytes(): Long?
}

/** What the stored history holds. The order is the order of the colour key in the History sheet. */
enum class StorageKind {
    SIGNAL_SAMPLES,
    CELLS,
    EVENTS_AND_INCIDENTS,
    CAPTURES,
}

/**
 * One part of the stored history.
 *
 * @property bytes The disk space of the part. Never negative.
 * @property count The number of items (cells, for example), or null when the part has no count.
 */
data class StoragePart(val kind: StorageKind, val bytes: Long, val count: Long? = null) {
    init {
        require(bytes >= 0) { "A part cannot have a negative size: $bytes" }
    }
}

/**
 * The parts of the stored history and the time of the oldest stored item.
 *
 * @property sinceMs The time of the oldest stored item in milliseconds since the Unix epoch, or null
 *   when the history is empty or the time is not known.
 */
data class HistoryStorageDetail(val parts: List<StoragePart>, val sinceMs: Long?)

/**
 * The break-down of the history size by part. The app binds it. Without a binding, the History
 * sheet shows the total size only.
 */
fun interface HistoryStorageBreakdown {
    /** The detail, or null when it cannot be read. It reads the database, so it moves off the main thread. */
    suspend fun detail(): HistoryStorageDetail?
}
