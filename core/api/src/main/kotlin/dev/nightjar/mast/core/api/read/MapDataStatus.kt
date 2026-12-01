package dev.nightjar.mast.core.api.read

import kotlinx.coroutines.flow.Flow

/**
 * Reads the state of the offline map data, so that the Map tab can draw each state.
 *
 * Emits the current value first, then a new value each time the state changes.
 *
 * @since apiLevel 1
 */
public interface MapDataStatusFeed {

    /**
     * Emits the state of the map data for the area of the phone.
     *
     * @since apiLevel 1
     */
    public fun status(): Flow<MapDataStatus>
}

/**
 * The state of the map data.
 *
 * @since apiLevel 1
 */
public sealed interface MapDataStatus {

    /**
     * The map data for the area is on the phone.
     *
     * @since apiLevel 1
     */
    public data object Ready : MapDataStatus

    /**
     * The map data is not on the phone.
     *
     * @property online True when the phone has a connection and the download can start. False when
     *   the download waits for a connection.
     * @since apiLevel 1
     */
    public data class NotDownloaded(public val online: Boolean) : MapDataStatus

    /**
     * The map data downloads now.
     *
     * @property region The name of the region.
     * @property percent The progress, from 0 to 100.
     * @since apiLevel 1
     */
    public data class Downloading(public val region: String, public val percent: Int) : MapDataStatus {
        init {
            require(region.isNotBlank()) { "A region needs a name." }
            require(percent in 0..PERCENT_MAX) { "A progress is from 0 to $PERCENT_MAX: $percent" }
        }

        private companion object {
            const val PERCENT_MAX: Int = 100
        }
    }

    /**
     * The phone has too little storage for the map data.
     *
     * @property bytes The storage that the download needs, in bytes. It is more than 0.
     * @since apiLevel 1
     */
    public data class NeedsStorage(public val bytes: Long) : MapDataStatus {
        init {
            require(bytes > 0) { "A storage need is more than 0 bytes: $bytes" }
        }
    }

    /**
     * No map data exists for this area, or the map cannot show on this phone.
     *
     * @since apiLevel 1
     */
    public data object Unavailable : MapDataStatus
}
