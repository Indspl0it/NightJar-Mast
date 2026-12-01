package dev.nightjar.mast.ui.incident.export

/**
 * One earlier export from the export log, with the state of its file now.
 *
 * @property id the export log ID.
 * @property atMs when the export was made.
 * @property bytes the size of the file.
 * @property extension the file name extension without the dot (`pdf`, `pcap`, `txt`, `zip`), or
 *   null when the file is gone.
 * @property location the content URI to share the file, or null when the file was removed (the
 *   export folder keeps files for 24 hours).
 */
data class RecentExport(
    val id: Long,
    val atMs: Long,
    val bytes: Long,
    val extension: String?,
    val location: String?,
) {
    /** True when the file is still on the phone and can be shared. */
    val available: Boolean get() = location != null
}

/**
 * The newest exports of the export log with the real state of each file. The app binds it; until
 * then the optional binding is empty and the sheet shows no list.
 */
fun interface RecentExports {
    /** The newest [limit] exports, newest first. It reads the disk, so call it off the main thread. */
    suspend fun recent(limit: Int): List<RecentExport>
}
