package dev.nightjar.mast.app.wiring.recorder

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.ElementsIntoSet
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.recorder.budget.RecorderStorage
import dev.nightjar.mast.recorder.events.RecordedEventWriter
import dev.nightjar.mast.recorder.health.ModemHealthRecorder
import dev.nightjar.mast.recorder.health.ModemHealthWriter
import dev.nightjar.mast.recorder.location.LocationFixWriter
import dev.nightjar.mast.recorder.nettypespan.NetTypeSpanWriter
import dev.nightjar.mast.recorder.rollup.RollupStore
import dev.nightjar.mast.recorder.sampler.neighbour.NeighbourSampleWriter
import dev.nightjar.mast.recorder.sampler.serving.ServingSampleWriter
import dev.nightjar.mast.store.api.RetentionRule
import kotlinx.coroutines.Dispatchers
import java.io.File
import javax.inject.Singleton

/**
 * Joins the recorder writer ports to the store, and binds the platform clock and the settings.
 *
 * Bound ports: the event sink, the serving-cell and neighbour samplers, the location and
 * network type span recorders, the modem health recorder, the storage budget and the rollup.
 * Rows that the batching writer has a type for go to it with their priority class. The other
 * writes (span changes, neighbour cell updates) go to one sequential queue, whose
 * drops are reported as writer overflow gaps like the drops of the batching writer.
 *
 * The recorder retention rules join the store's retention rule set. The set is built again for
 * each retention run, so a new Keep history choice applies at the next run.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RecorderWiringModule {

    @Binds
    abstract fun recordedEventWriter(writer: StoreEventWriter): RecordedEventWriter

    @Binds
    abstract fun servingSampleWriter(writer: StoreServingSampleWriter): ServingSampleWriter

    @Binds
    abstract fun modemHealthWriter(writer: StoreModemHealthWriter): ModemHealthWriter

    @Binds
    abstract fun recorderStorage(storage: StoreRecorderStorage): RecorderStorage

    @Binds
    abstract fun neighbourSampleWriter(writer: StoreNeighbourSampleWriter): NeighbourSampleWriter

    @Binds
    abstract fun locationFixWriter(writer: StoreLocationFixWriter): LocationFixWriter

    @Binds
    abstract fun netTypeSpanWriter(writer: StoreNetTypeSpanWriter): NetTypeSpanWriter

    @Binds
    abstract fun rollupStore(store: StoreRollupStore): RollupStore

    companion object {

        @Provides
        @Singleton
        fun clock(): Clock = SystemPlatformClock

        @Provides
        @Singleton
        fun preferenceStore(@ApplicationContext context: Context): PreferenceStore {
            // Device-protected storage: the settings can be read before the first unlock.
            // The same folder as noBackupFilesDir, but only the path: noBackupFilesDir creates the folder on
            // disk, and this provider can run on the main thread. The store creates the folder on its first
            // write, on its I/O dispatcher.
            val noBackup = File(context.createDeviceProtectedStorageContext().dataDir, NO_BACKUP_DIR)
            val folder = File(noBackup, SETTINGS_FOLDER)
            return FilePreferenceStore(file = File(folder, SETTINGS_FILE), ioDispatcher = Dispatchers.IO)
        }

        @Provides
        @Singleton
        fun sequentialStoreQueue(health: ModemHealthRecorder): SequentialStoreQueue = SequentialStoreQueue(
            scope = RecorderWiring.processScope(),
            onDrop = { tsMs -> health.onWriterOverflow(tsMs, tsMs) },
        )

        @Provides
        @ElementsIntoSet
        fun recorderRetentionRules(choice: KeepHistoryChoice, preferences: PreferenceStore): Set<RetentionRule> {
            // The retention worker can start in a fresh process before the recorder follows the
            // settings: read the saved Keep history choice first (never on the main thread).
            choice.ensureLoaded(preferences, onMainThread = { Looper.myLooper() == Looper.getMainLooper() })
            return choice.rules()
        }

        private const val SETTINGS_FOLDER = "settings"
        private const val NO_BACKUP_DIR = "no_backup"
        private const val SETTINGS_FILE = "settings.properties"
    }
}

/** The platform clocks: elapsed real time (deep sleep included) and the wall clock. */
internal object SystemPlatformClock : Clock {
    override fun elapsedNs(): Long = SystemClock.elapsedRealtimeNanos()

    override fun wallMs(): Long = System.currentTimeMillis()
}
