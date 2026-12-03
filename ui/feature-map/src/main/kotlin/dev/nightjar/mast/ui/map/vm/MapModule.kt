package dev.nightjar.mast.ui.map.vm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.MapDataStatusFeed
import dev.nightjar.mast.core.api.read.RadioLiveFeed
import dev.nightjar.mast.core.api.read.TowerReader
import dev.nightjar.mast.core.api.read.VerdictFeed
import dev.nightjar.mast.ui.map.tower.CellModemLogsSource
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.emptyFlow

/** The wall clock and local zone of the map screens. Tests give a fixed one. */
interface MapClock {
    /** Now, in UTC epoch milliseconds. */
    fun nowMillis(): Long

    /** The local time zone. */
    fun zone(): ZoneId

    /**
     * Emits when the local date can have changed: the system midnight roll-over, a clock set and a
     * time zone change. The map reads its range again on each one. Without such events the range
     * moves to the new day at the next collection.
     */
    fun dateChanges(): Flow<Unit> = emptyFlow()
}

/**
 * The system clock and zone. The date changes come from the protected system broadcasts, so no
 * other app can send them and no timer runs. The receiver exists only while the map state is collected.
 */
class SystemMapClock @Inject constructor(@ApplicationContext private val context: Context) : MapClock {
    override fun nowMillis(): Long = System.currentTimeMillis()

    override fun zone(): ZoneId = ZoneId.systemDefault()

    override fun dateChanges(): Flow<Unit> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                trySend(Unit)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        awaitClose {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
                // The receiver was not registered any more. Nothing to release.
            }
        }
    }.buffer(1, BufferOverflow.DROP_OLDEST)
}

/**
 * The bindings of the map screens. The app binds every optional reader. A build without the cell
 * reader shows the map as not available on this phone.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class MapModule {
    @BindsOptionalOf
    abstract fun towerReader(): TowerReader

    /** The state of the map data. Without a feed the map shows no data line. */
    @BindsOptionalOf
    abstract fun mapDataStatusFeed(): MapDataStatusFeed

    /** Adds a place at a point. Without a writer the add-place sheet says it cannot save. */
    @BindsOptionalOf
    abstract fun mapPlaceWriter(): MapPlaceWriter

    /** The linked incident row of the cell screen. Without a reader the row opens the incident by ID. */
    @BindsOptionalOf
    abstract fun incidentReader(): IncidentReader

    /** The "used now" line of the cell screen. Without a feed the screen uses the last sighting. */
    @BindsOptionalOf
    abstract fun radioLiveFeed(): RadioLiveFeed

    /** The SIMs in the phone, for the "used now" line. Without a feed the SIMs that used the cell count. */
    @BindsOptionalOf
    abstract fun verdictFeed(): VerdictFeed

    /** The modem log state, for the encryption row of the cell screen. Without it the row shows the check result. */
    @BindsOptionalOf
    abstract fun cellModemLogsSource(): CellModemLogsSource

    @Binds
    abstract fun mapLayerStore(store: SharedPreferencesMapLayerStore): MapLayerStore

    @Binds
    abstract fun mapClock(clock: SystemMapClock): MapClock
}
