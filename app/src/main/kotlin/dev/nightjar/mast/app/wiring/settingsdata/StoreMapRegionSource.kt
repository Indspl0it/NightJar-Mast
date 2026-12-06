package dev.nightjar.mast.app.wiring.settingsdata

import dev.nightjar.mast.store.api.TileBoxRow
import dev.nightjar.mast.ui.settings.data.MapRegion
import dev.nightjar.mast.ui.settings.data.MapRegionSource
import java.util.Locale
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The map regions of the "Map data" sheet: the downloaded tile boxes of the store. A box that is only
 * planned or failed holds no data and is left out. A city box is named by its city key; a wide box by
 * its corners.
 */
class StoreMapRegionSource(boxes: Flow<List<TileBoxRow>>) : MapRegionSource {
    override val regions: Flow<List<MapRegion>> = boxes.map { rows ->
        rows.filter { it.state == STATE_COMPLETE || it.state == STATE_FETCHING }
            .map { row ->
                MapRegion(
                    name = row.cityKey?.takeIf { it.isNotBlank() } ?: corners(row),
                    bytes = maxOf(0L, row.bytes),
                    updatedMs = row.lastUsedMs ?: row.createdMs,
                )
            }
    }

    private fun corners(row: TileBoxRow): String = String.format(
        Locale.ROOT, "%.1f,%.1f to %.1f,%.1f", row.south, row.west, row.north, row.east,
    )

    private companion object {
        const val STATE_COMPLETE = "complete"
        const val STATE_FETCHING = "fetching"
    }
}
