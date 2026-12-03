package dev.nightjar.mast.app.wiring.towers

import android.content.Context
import android.telephony.SubscriptionManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.R
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.sim.SimIdLookup
import dev.nightjar.mast.core.api.read.MapPathReader
import dev.nightjar.mast.core.api.read.PlaceReader
import dev.nightjar.mast.core.api.read.PositionedIncidentReader
import dev.nightjar.mast.core.api.read.RangeSummaryReader
import dev.nightjar.mast.core.api.service.dispatch.DefaultDispatcher
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.policy.triggers.place.AndroidPlacePermission
import dev.nightjar.mast.policy.triggers.place.FilePlaceStore
import dev.nightjar.mast.policy.triggers.place.Place
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.IncidentDao
import dev.nightjar.mast.store.api.JournalDao
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.SampleDao
import dev.nightjar.mast.store.api.TimelineDao
import dev.nightjar.mast.store.radio.TableChanges
import dev.nightjar.mast.store.read.map.MapPathQuery
import dev.nightjar.mast.store.read.map.MapSimDirectory
import dev.nightjar.mast.store.read.map.PositionedIncidentQuery
import dev.nightjar.mast.store.read.range.RangeSummaryQuery
import java.time.ZoneId
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map

/**
 * Binds the read models of the Map tab and the range summary: the path and the hex layer of the
 * phone, the summary of a run of days with the change against the days before, and the places that
 * the user marked. The queries that build them are in the store module.
 *
 * The positioned incidents of the map are read through [PositionedIncidentReader].
 */
@Module
@InstallIn(SingletonComponent::class)
object MapReadersWiringModule {
    private val wallClock: () -> Long = System::currentTimeMillis

    @Provides
    @Singleton
    fun mapSimDirectory(events: EventDao, lookup: SimIdLookup): MapSimDirectory =
        StoreMapSimDirectory(events, lookup, { defaultDataSlot() }, wallClock)

    @Provides
    @Singleton
    fun mapPathQuery(
        @ApplicationContext context: Context,
        locations: LocationDao,
        samples: SampleDao,
        sims: MapSimDirectory,
    ): MapPathQuery {
        val permission = AndroidPlacePermission(context)
        return MapPathQuery(locations, samples, sims, wallClock, locationAvailable = permission::granted)
    }

    @Provides
    @Singleton
    fun rangeSummaryQuery(
        timeline: TimelineDao,
        cells: CellDao,
        journal: JournalDao,
        sims: MapSimDirectory,
    ): RangeSummaryQuery = RangeSummaryQuery(
        timeline = timeline,
        cells = cells,
        journal = journal,
        nowMs = wallClock,
        // Read at each query, so a time zone change applies at once.
        zone = ZoneId::systemDefault,
        slotOf = sims::slotOf,
    )

    @Provides
    @Singleton
    fun positionedIncidentQuery(
        incidents: IncidentDao,
        locations: LocationDao,
        cells: CellDao,
    ): PositionedIncidentQuery = PositionedIncidentQuery(incidents, locations, cells)

    @Provides
    @Singleton
    fun positionedIncidentReader(
        query: PositionedIncidentQuery,
        changes: TableChanges,
        @DefaultDispatcher dispatcher: CoroutineDispatcher,
        store: IncidentStore,
    ): PositionedIncidentReader = StorePositionedIncidentReader(query, changes, dispatcher, store)

    @Provides
    @Singleton
    fun mapPathReader(
        @ApplicationContext context: Context,
        query: MapPathQuery,
        changes: TableChanges,
        @DefaultDispatcher dispatcher: CoroutineDispatcher,
    ): MapPathReader = StoreMapPathReader(
        query = query,
        changes = changes,
        permissionChanges = AndroidPlacePermission(context).changes(),
        clock = wallClock,
        context = dispatcher,
    )

    @Provides
    @Singleton
    fun rangeSummaryReader(
        query: RangeSummaryQuery,
        changes: TableChanges,
        resume: ResumeSignal,
        @DefaultDispatcher dispatcher: CoroutineDispatcher,
    ): RangeSummaryReader = StoreRangeSummaryReader(
        query = query,
        changes = changes,
        alsoOn = resume.generation.drop(1).map { },
        context = dispatcher,
    )

    @Provides
    @Singleton
    fun placeReader(@ApplicationContext context: Context, store: FilePlaceStore): PlaceReader =
        StorePlaceReader(store) { place ->
            // The name that the user typed. A place with no name shows "Place <n>" from its store ID,
            // and never the ID itself.
            place.name ?: StorePlaceReader.numberOf(place.id)
                ?.takeIf { place.id.startsWith(Place.ID_PREFIX) }
                ?.let { context.getString(R.string.place_default_name, it) }
                ?: context.getString(R.string.place_unnamed)
        }

    /** The SIM slot of the default data subscription, or null when no SIM carries data. */
    private fun defaultDataSlot(): Int? {
        val subId = SubscriptionManager.getDefaultDataSubscriptionId()
        if (!SubscriptionManager.isValidSubscriptionId(subId)) return null
        return SubscriptionManager.getSlotIndex(subId).takeIf { it >= 0 }
    }
}
