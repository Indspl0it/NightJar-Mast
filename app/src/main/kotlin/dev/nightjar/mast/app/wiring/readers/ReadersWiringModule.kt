package dev.nightjar.mast.app.wiring.readers

import android.content.Context
import android.content.pm.PackageManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.readmodels.LiveRadioState
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.app.wiring.sim.SimIdLookup
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.JournalReader
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineReader
import dev.nightjar.mast.core.api.read.TowerReader
import dev.nightjar.mast.core.api.read.WeekSummaryReader
import dev.nightjar.mast.core.api.store.ArrivalStore
import dev.nightjar.mast.core.api.store.CellStore
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.core.api.store.TowerStateStore
import dev.nightjar.mast.core.api.store.TowerStore
import dev.nightjar.mast.core.api.service.dispatch.DefaultDispatcher
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.ModemHealthDao
import dev.nightjar.mast.store.api.SampleDao
import dev.nightjar.mast.store.radio.TableChanges
import java.time.ZoneId
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map

/**
 * Binds the store-backed read models: the timeline, the week summary, the towers, the incidents and
 * the change journal. Each screen module declares its port as an optional binding, so binding it
 * here replaces the screen's "not available" state with stored data.
 *
 * The resume signal is a state flow, so it gives its current value to each collector at once. The
 * readers skip that value (`drop(1)`): their first read comes from the table observer, and the
 * current value would make every screen read twice at start.
 */
@Module
@InstallIn(SingletonComponent::class)
object ReadersWiringModule {
    private val wallClock: () -> Long = System::currentTimeMillis

    /** When the app was first installed on this phone, from Android, or null when Android does not say. */
    internal fun installedMsOf(context: Context): () -> Long? = {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).firstInstallTime.takeIf { it > 0L }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    /** The stored monitoring gaps in a range. A gap that is still open lasts to the end of the range. */
    internal fun blindSpansOf(health: Provider<ModemHealthDao>): BlindSpans = { fromMs, toMs ->
        health.get().gaps(fromMs, toMs).mapNotNull { gap ->
            val end = gap.endMs ?: toMs
            if (end > gap.startMs) TimeSpan(gap.startMs, end) else null
        }
    }

    /**
     * The cipher state of a SIM in a range, from the stored network type spans. The SIM row is looked
     * up at both ends of the range, so a SIM swap inside the range reads both SIMs of the slot.
     */
    internal fun cipherSpansOf(spans: Provider<SampleDao>, sims: SimIdLookup): CipherSpans = { sim, fromMs, toMs ->
        val ids = listOfNotNull(sims.simIdForSlot(sim, fromMs), sims.simIdForSlot(sim, toMs - 1)).distinct()
        val dao = spans.get()
        val rows = ids.flatMap { id -> dao.spans(id, fromMs, toMs) }.sortedBy { it.startMs }
        cipherOf(rows.map { Triple(it.startMs, it.endMs, it.cipher) }, fromMs, toMs)
    }

    /** The own position fixes in a range, for the distance check of the cell screen. */
    internal fun phoneFixesOf(locations: Provider<LocationDao>): suspend (Long, Long) -> List<PhoneFix> =
        { fromMs, toMs ->
            locations.get().fixes(fromMs, toMs).map { row ->
                PhoneFix(row.tsMs, row.lat, row.lon, row.accM, row.moving)
            }
        }

    @Provides
    @Singleton
    fun timelineReader(
        @ApplicationContext context: Context,
        samples: SampleStore,
        incidents: IncidentStore,
        arrivals: ArrivalStore,
        cells: CellStore,
        radio: LiveRadioState,
        health: Provider<ModemHealthDao>,
        spans: Provider<SampleDao>,
        eventDao: Provider<EventDao>,
        sims: SimIdLookup,
        changes: TableChanges,
        resume: ResumeSignal,
        @DefaultDispatcher dispatcher: CoroutineDispatcher,
    ): TimelineReader = StoreTimelineReader(
        samples,
        incidents,
        arrivals,
        radio,
        ZoneId::systemDefault,
        wallClock,
        changes,
        resume.generation.drop(1).map { },
        blindSpansOf(health),
        dispatcher,
        cipherSpansOf(spans, sims),
        installedMsOf(context),
        { key -> cells.firstSighting(key)?.tsMs },
        { fromMs, toMs -> health.get().restarts(fromMs, toMs).map { it.tsMs } },
        ServiceLosses.reader({ eventDao.get() }, sims::simIdForSlot),
    )

    @Provides
    @Singleton
    fun weekSummaryReader(
        samples: SampleStore,
        incidents: IncidentStore,
        cells: CellStore,
        radio: LiveRadioState,
        health: Provider<ModemHealthDao>,
        changes: TableChanges,
        resume: ResumeSignal,
        @DefaultDispatcher dispatcher: CoroutineDispatcher,
    ): WeekSummaryReader = StoreWeekSummaryReader(
        samples,
        incidents,
        cells,
        radio,
        ZoneId::systemDefault,
        wallClock,
        changes,
        resume.generation.drop(1).map { },
        blindSpansOf(health),
        dispatcher,
    )

    @Provides
    @Singleton
    fun towerReader(
        samples: SampleStore,
        cells: CellStore,
        towers: TowerStore,
        incidents: IncidentStore,
        towerStates: TowerStateStore,
        radio: LiveRadioState,
        changes: TableChanges,
        resume: ResumeSignal,
        locations: Provider<LocationDao>,
        @DefaultDispatcher dispatcher: CoroutineDispatcher,
    ): TowerReader = StoreTowerReader(
        samples,
        cells,
        towers,
        incidents,
        towerStates,
        radio,
        wallClock,
        changes,
        resume.generation.drop(1).map { },
        context = dispatcher,
        fixes = phoneFixesOf(locations),
    )

    @Provides
    @Singleton
    fun incidentReader(
        incidents: IncidentStore,
        changes: TableChanges,
        @DefaultDispatcher dispatcher: CoroutineDispatcher,
    ): IncidentReader = StoreIncidentReader(incidents, wallClock, changes, dispatcher)

    @Provides
    @Singleton
    fun journalReader(journal: JournalStore, incidents: IncidentStore, changes: TableChanges): JournalReader =
        StoreJournalReader(journal, incidents, changes)
}
