package dev.nightjar.mast.app.wiring.settingsdata

import dev.nightjar.mast.recorder.budget.RecorderBudget
import dev.nightjar.mast.store.api.PinReason
import dev.nightjar.mast.store.api.PinRepository
import dev.nightjar.mast.store.api.PinRow
import dev.nightjar.mast.ui.settings.data.PinnedData
import dev.nightjar.mast.ui.settings.data.PinnedDataSource
import dev.nightjar.mast.ui.settings.data.PinnedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

/**
 * The pinned data of the Settings "Pinned data" sheet: the pin rows of the store and the pinned
 * size of the recorder budget. A release deletes the pin row only. Retention then frees the raw data
 * on its next run. The incident record stays.
 */
class RecorderPinnedDataSource(
    private val pins: PinRepository,
    private val budget: RecorderBudget,
) : PinnedDataSource {

    override val data: Flow<PinnedData> = combine(pins.observePins(), budget.state) { rows, state ->
        PinnedData(
            items = rows.sortedByDescending(PinRow::fromMs).map { row ->
                PinnedItem(
                    id = row.id,
                    fromMs = row.fromMs,
                    toMs = maxOf(row.fromMs, row.toMs),
                    incident = row.reason != PinReason.USER,
                )
            },
            bytes = state.pinnedBytes,
            overLimit = state.pinnedOverLimit,
        )
    }

    override suspend fun release(id: Long): Boolean = try {
        pins.unpin(id)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    override suspend fun releaseAll(): Boolean {
        val rows = try {
            pins.observePins().first()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }
        // Every pin is tried, so one failure does not keep the others pinned.
        var all = true
        for (row in rows) if (!release(row.id)) all = false
        return all
    }
}
