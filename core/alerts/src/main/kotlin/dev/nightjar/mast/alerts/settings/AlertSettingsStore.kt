package dev.nightjar.mast.alerts.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import dev.nightjar.mast.alerts.settings.proto.AlertSettingsProto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.io.File

/** Reads and writes the alert settings. */
interface AlertSettingsStore {
    /** Emits the current settings, then every change. */
    val settings: Flow<AlertSettings>

    suspend fun setFrequency(frequency: AlertFrequency)

    /**
     * [minuteOfDay] is the local time of the morning summary, in minutes after midnight.
     *
     * @throws IllegalArgumentException when [minuteOfDay] is not in 0 to 1439. The stored value stays unchanged.
     */
    suspend fun setDigestMinuteOfDay(minuteOfDay: Int)
}

/** [AlertSettingsStore] backed by a Proto DataStore file. */
class DataStoreAlertSettingsStore internal constructor(
    private val dataStore: DataStore<AlertSettingsProto>,
) : AlertSettingsStore {

    override val settings: Flow<AlertSettings> = dataStore.data.map(AlertSettingsMapper::toDomain)

    override suspend fun setFrequency(frequency: AlertFrequency) {
        update { it.copy(frequency = frequency) }
    }

    override suspend fun setDigestMinuteOfDay(minuteOfDay: Int) {
        require(minuteOfDay in 0 until AlertSettings.MINUTES_PER_DAY) {
            "Digest time must be 0 to 1439 minutes after midnight."
        }
        update { it.copy(digestMinuteOfDay = minuteOfDay) }
    }

    private suspend fun update(change: (AlertSettings) -> AlertSettings) {
        dataStore.updateData { stored ->
            AlertSettingsMapper.toProto(change(AlertSettingsMapper.toDomain(stored)))
        }
    }

    companion object {
        private const val FILE_NAME = "alert_settings.pb"

        /** Creates the store in the app files folder. Call once per process. */
        fun create(context: Context, scope: CoroutineScope): DataStoreAlertSettingsStore =
            create(File(context.applicationContext.filesDir, "datastore/$FILE_NAME"), scope)

        internal fun create(file: File, scope: CoroutineScope): DataStoreAlertSettingsStore =
            DataStoreAlertSettingsStore(
                DataStoreFactory.create(
                    serializer = AlertSettingsSerializer,
                    corruptionHandler = ReplaceFileCorruptionHandler { AlertSettingsSerializer.defaultValue },
                    scope = scope,
                    produceFile = { file },
                ),
            )
    }
}
