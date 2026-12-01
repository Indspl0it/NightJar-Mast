package dev.nightjar.mast.app.wiring.settingsstores

import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.recorder.budget.KeepHistoryPrefs
import dev.nightjar.mast.ui.settings.data.HistoryRetentionStore
import dev.nightjar.mast.ui.settings.data.RetentionChoice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * The recorder windows of one "Keep history" choice, and the choice of stored windows.
 *
 * The recorder keeps raw rows for 3, 7, 14 or 30 days and minute rollups for 30, 90, 180 or 365
 * days. The Settings sheet has one choice: how long the history stays. The history that the
 * screens show older than a few days comes from the rollups, so the choice sets the rollup window,
 * and the raw window is the choice or 30 days, whichever is shorter. Rollups cannot stay less than
 * 30 days, so "a week" keeps 7 days of raw rows and 30 days of rollups. Pure, for tests.
 */
internal object HistoryRetentionMapping {

    /** The raw and rollup windows, in days, of [choice]. */
    fun windowsOf(choice: RetentionChoice): Pair<Int, Int> = when (choice) {
        RetentionChoice.WEEK -> 7 to 30
        RetentionChoice.MONTH -> 30 to 30
        RetentionChoice.QUARTER -> 30 to 90
        RetentionChoice.YEAR -> 30 to 365
    }

    /**
     * The choice of the stored windows. A stored value that is not a recorder choice reads as the
     * recorder default first, as the recorder does. The recorder defaults (7 days raw, 90 days
     * rollups) read as [RetentionChoice.QUARTER], because the history then stays 90 days.
     */
    fun choiceOf(rawDays: Int, rollupDays: Int): RetentionChoice {
        val raw = KeepHistoryPrefs.rawDays(rawDays)
        return when (KeepHistoryPrefs.rollupDays(rollupDays)) {
            in 365..Int.MAX_VALUE -> RetentionChoice.YEAR
            in 90 until 365 -> RetentionChoice.QUARTER
            else -> if (raw < 30) RetentionChoice.WEEK else RetentionChoice.MONTH
        }
    }
}

/**
 * The "Keep history" choice in the app settings store, in the two keys that the recorder retention
 * job reads ([KeepHistoryPrefs.RAW_DAYS] and [KeepHistoryPrefs.ROLLUP_DAYS]). A change applies to
 * the next retention run.
 */
class KeepHistoryRetentionStore(private val preferences: PreferenceStore) : HistoryRetentionStore {

    override val retention: Flow<RetentionChoice> =
        combine(preferences.get(KeepHistoryPrefs.RAW_DAYS), preferences.get(KeepHistoryPrefs.ROLLUP_DAYS)) { raw, rollup ->
            HistoryRetentionMapping.choiceOf(raw, rollup)
        }.distinctUntilChanged()

    override suspend fun setRetention(choice: RetentionChoice) {
        val (raw, rollup) = HistoryRetentionMapping.windowsOf(choice)
        preferences.set(KeepHistoryPrefs.RAW_DAYS, raw)
        preferences.set(KeepHistoryPrefs.ROLLUP_DAYS, rollup)
    }
}
