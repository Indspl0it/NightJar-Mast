package dev.nightjar.mast.app.wiring.settingsstores

import dev.nightjar.mast.alerts.settings.AlertSettingsStore
import dev.nightjar.mast.research.home.ResearchModeStore
import dev.nightjar.mast.ui.settings.home.MorningSummaryStore
import dev.nightjar.mast.ui.settings.home.ResearchModeReader
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * The "Morning summary" time of the Settings screens over the digest time that the alert pipeline
 * reads ([AlertSettingsStore]). The digest alarm follows the stored time, so the time on the
 * screen is the time of the alarm.
 */
class PipelineMorningSummaryStore(private val store: AlertSettingsStore) : MorningSummaryStore {
    override val minuteOfDay: Flow<Int> = store.settings.map { it.digestMinuteOfDay }.distinctUntilChanged()

    override suspend fun set(minuteOfDay: Int) {
        store.setDigestMinuteOfDay(minuteOfDay)
    }
}

/** The research mode state word of the Settings screen over [ResearchModeStore]. It only reads. */
class StoreResearchModeReader(store: ResearchModeStore) : ResearchModeReader {
    override val enabled: Flow<Boolean> = store.enabled.distinctUntilChanged()
}
