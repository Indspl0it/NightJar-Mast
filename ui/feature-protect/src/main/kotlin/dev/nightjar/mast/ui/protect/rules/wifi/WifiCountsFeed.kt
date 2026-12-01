package dev.nightjar.mast.ui.protect.rules.wifi

import kotlinx.coroutines.flow.Flow

/**
 * How many Wi-Fi networks NightJar keeps. The store holds only keyed hashes, so the screen shows counts,
 * never names.
 *
 * @property familiar networks used on 3 or more separate days.
 * @property seenNew networks used on fewer days, not familiar yet.
 */
data class WifiCounts(val familiar: Int, val seenNew: Int) {
    init {
        require(familiar >= 0 && seenNew >= 0) { "A count cannot be negative." }
    }
}

/** The Wi-Fi counts source. The app binds it to the familiar Wi-Fi table. Without a binding the screen shows no counts. */
fun interface WifiCountsFeed {
    /** The counts now, and again at each change. */
    fun counts(): Flow<WifiCounts>
}
