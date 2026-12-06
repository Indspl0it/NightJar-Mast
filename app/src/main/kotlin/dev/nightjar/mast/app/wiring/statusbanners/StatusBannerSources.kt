package dev.nightjar.mast.app.wiring.statusbanners

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.baseline.AreaLearningTracker
import dev.nightjar.mast.app.wiring.baseline.SimSlotHashes
import dev.nightjar.mast.baseline.area.AreaProgress
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.status.state.learning.LearningSource
import dev.nightjar.mast.ui.status.state.learning.SimLearning
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import javax.inject.Singleton

/**
 * The learning banner source, from the area learning.
 *
 * - The SIMs are the slots with a known SIM (the hashed serial number of the SIM rows). Before the
 *   SIM rows are read, the list is empty and the banner stays hidden.
 * - A SIM learns while the area where the phone is now was seen on fewer calendar days than the
 *   learning period (3 days). A learned area hides the banner. A new area that is not learned
 *   shows it again, for that area only. Areas that were learned stay learned.
 * - A SIM with no known area (no fresh position and no known tracking area) has no row, so an
 *   unknown place never shows as learning and never as learned.
 * - The list changes when the SIM rows change and when the area state changes. Both are events of
 *   the phone. No timer runs.
 *
 * @param slots The ICCID hash of the SIM in each slot index, or null before the SIM rows are read.
 * @param progress The learning state of the current area of each SIM, by ICCID hash.
 */
class BaselineLearningSource(
    private val slots: Flow<Map<Int, String>?>,
    private val progress: Flow<Map<String, AreaProgress>>,
) : LearningSource {

    override fun learning(): Flow<List<SimLearning>> =
        combine(slots, progress) { map, areas -> learningOf(map, areas) }.distinctUntilChanged()

    internal fun learningOf(map: Map<Int, String>?, areas: Map<String, AreaProgress>): List<SimLearning> {
        if (map == null) return emptyList()
        return map.entries.sortedBy { it.key }.mapNotNull { (slot, hash) ->
            if (slot < 0) return@mapNotNull null
            val area = areas[hash] ?: return@mapNotNull null
            // The banner counts the days that are complete before today, so it shows "day 2 of 3"
            // after the second day. A learned area reads as all days complete.
            val day = if (area.learned) area.daysNeeded else (area.daysSeen - 1).coerceIn(0, area.daysNeeded - 1)
            SimLearning(sim = SimSlot(slot), day = day, of = area.daysNeeded)
        }
    }
}

/** Binds the learning banner source of the Status screen. */
@Module
@InstallIn(SingletonComponent::class)
object StatusBannerSourcesModule {
    @Provides
    @Singleton
    fun learningSource(hashes: SimSlotHashes, tracker: AreaLearningTracker): LearningSource =
        BaselineLearningSource(
            slots = hashes.slots,
            progress = tracker.progress,
        )
}
