package dev.nightjar.mast.app.wiring.contextbus

import android.content.Context
import android.os.SystemClock
import android.telephony.TelephonyManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.bringup.appStops
import dev.nightjar.mast.context.enrich.ContextEnrichmentStage
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.ContextSnapshotStore
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.bus.BusClock
import dev.nightjar.mast.detection.bus.BusConfig
import dev.nightjar.mast.detection.bus.BusLog
import dev.nightjar.mast.detection.bus.ReorderingEventBus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import javax.inject.Qualifier
import javax.inject.Singleton

/** Marks the event bus as the analyzers see it: every event went through the context stage. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class AnalyzerEventBus

/**
 * Binds the event bus and the context service into the app.
 *
 * - [EventBus]: the ordering bus.
 * - [AnalyzerEventBus] [EventBus]: the same events after the context stage, for the analyzers.
 * - [ContextSnapshotStore]: snapshot files in device-protected storage. The home network is never
 *   stored.
 *
 * Everything starts when the joined parts are first built.
 */
@Module
@InstallIn(SingletonComponent::class)
object ContextBusWiringModule {

    @Provides
    @Singleton
    fun contextRecords(@ApplicationContext context: Context): ContextRecords = ContextRecords(simSlots(context))

    @Provides
    @Singleton
    fun contextEnrichmentStage(records: ContextRecords): ContextEnrichmentStage = ContextEnrichmentStage(records)

    @Provides
    @Singleton
    fun contextSnapshotStore(@ApplicationContext context: Context): ContextSnapshotStore = FileContextSnapshotStore(
        // Device-protected storage: the context can come back before the first unlock.
        // The same folder as noBackupFilesDir, but only the path: noBackupFilesDir creates the folder on
        // disk, and this provider can run on the main thread. The store creates the folder on its first
        // write, on its I/O dispatcher.
        folder = File(File(context.createDeviceProtectedStorageContext().dataDir, NO_BACKUP_DIR), CONTEXT_FOLDER),
        ioDispatcher = Dispatchers.IO,
    )

    @Provides
    @Singleton
    fun contextBusWiring(
        records: ContextRecords,
        stage: ContextEnrichmentStage,
        store: ContextSnapshotStore,
    ): ContextBusWiring {
        val config = BusConfig()
        val wiring = ContextBusWiring.create(
            records = records,
            stage = stage,
            store = store,
            busScope = scope(Dispatchers.Default),
            busClock = BusClock { SystemClock.elapsedRealtimeNanos() },
            // One serial dispatcher per SIM lane, plus the device and overflow lanes.
            laneDispatcher = LaneDispatchers(Dispatchers.Default, config.maxLanes + EXTRA_LANES),
            log = BusLog { message, error -> NjLog.w(TAG, message, error) },
            wallMs = System::currentTimeMillis,
            elapsedNs = SystemClock::elapsedRealtimeNanos,
            busConfig = config,
            stops = appStops(),
        )
        wiring.start(workScope = scope(Dispatchers.Default))
        return wiring
    }

    @Provides
    fun reorderingEventBus(wiring: ContextBusWiring): ReorderingEventBus = wiring.bus

    @Provides
    fun eventBus(wiring: ContextBusWiring): EventBus = wiring.bus

    @Provides
    @AnalyzerEventBus
    fun analyzerEventBus(wiring: ContextBusWiring): EventBus = wiring.analyzerBus

    private const val TAG = "NightJarContextBus"
    private const val CONTEXT_FOLDER = "context"
    private const val NO_BACKUP_DIR = "no_backup"
    private const val EXTRA_LANES = 2

    /** A process-long scope. A failed job is logged and never cancels the other jobs. */
    private fun scope(dispatcher: CoroutineDispatcher): CoroutineScope = CoroutineScope(
        SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, error ->
            NjLog.e(TAG, "A context bus job failed.", error)
        },
    )

    /**
     * The SIM slots of the phone: one per active modem, at least one, at most
     * [ContextRecords.MAX_SLOTS]. One slot when the count cannot be read.
     */
    private fun simSlots(context: Context): List<SimSlot> {
        val count = try {
            context.getSystemService(TelephonyManager::class.java)?.activeModemCount ?: 1
        } catch (_: RuntimeException) {
            1
        }
        return (0 until count.coerceIn(1, ContextRecords.MAX_SLOTS)).map(::SimSlot)
    }
}
