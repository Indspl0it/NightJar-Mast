package dev.nightjar.mast.app.wiring.towers

import dev.nightjar.mast.app.wiring.readmodels.readsOnChange
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.HexLayer
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.detection.checks.CheckFamilies
import kotlinx.coroutines.CancellationException
import dev.nightjar.mast.core.api.read.MapPath
import dev.nightjar.mast.core.api.read.MapPathReader
import dev.nightjar.mast.core.api.read.PositionedIncidentReader
import dev.nightjar.mast.core.api.read.PositionedIncidents
import dev.nightjar.mast.core.api.read.RangeSummary
import dev.nightjar.mast.core.api.read.RangeSummaryReader
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.radio.TableChanges
import dev.nightjar.mast.store.read.map.MapPathQuery
import dev.nightjar.mast.store.read.map.PositionedIncidentQuery
import dev.nightjar.mast.store.read.range.RangeSummaryQuery
import java.time.LocalDate
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf

/** The tables that the map and range reads depend on. A change of one of them reads again. */
internal object MapReadTables {
    val PATH: Set<String> = setOf("location_fixes", "net_type_spans", "cell_samples", "sims")

    /**
     * The tables that a live path or hex layer reads again on: a new fix, the end of a network-type
     * span (it ends the time of the last fix) and the SIM rows. A new serving sample alone adds no
     * point, so `cell_samples` is left out: it changes every few seconds.
     */
    val LIVE_PATH: Set<String> = setOf("location_fixes", "net_type_spans", "sims")
    val INCIDENTS: Set<String> = setOf("incidents", "location_fixes", "cells")
    val RANGE: Set<String> = setOf("net_type_spans", "monitoring_gaps", "incidents", "cells", "journal", "sims")
}

/**
 * The map path and the hex layer over the store.
 *
 * A span that ends in the future (today) reads the whole span once, then after each new fix it
 * appends only the new fixes (see [MapPathQuery.livePath]). It reads the whole span again when the
 * SIMs change, when the location permission comes back and on the first change of a new day. A span
 * that has ended cannot change: it reads once, and again only when the location permission changes
 * (the path is empty and says so without the permission). No timer runs.
 *
 * @param permissionChanges Emits at each change of the location permission.
 */
internal class StoreMapPathReader(
    private val query: MapPathQuery,
    private val changes: TableChanges,
    private val permissionChanges: Flow<Unit>,
    private val clock: () -> Long,
    private val context: CoroutineContext,
) : MapPathReader {

    override fun path(span: TimeSpan, sim: SimSlot?): Flow<MapPath> {
        if (sim != null) ReadLimits.oneSim(sim)
        return reading(span, once = { query.path(span, sim) }, live = { query.livePath(span, sim)::read })
    }

    override fun hexes(span: TimeSpan, sim: SimSlot?): Flow<HexLayer> {
        if (sim != null) ReadLimits.oneSim(sim)
        return reading(span, once = { query.hexes(span, sim) }, live = { query.liveHexes(span, sim)::read })
    }

    /**
     * A span that has ended reads with [once]. An open span gets a new live reader from [live] for
     * each collection, so two collectors never share the held state.
     */
    private fun <T> reading(span: TimeSpan, once: suspend () -> T, live: () -> (suspend () -> T)): Flow<T> {
        if (span.endMs <= clock()) {
            return ONCE.readsOnChange(MapReadTables.PATH, alsoOn = permissionChanges, context = context, read = once)
        }
        return flow {
            val read = live()
            emitAll(changes.readsOnChange(MapReadTables.LIVE_PATH, alsoOn = permissionChanges, context = context, read = read))
        }
    }

    private companion object {
        /** One value at collection, no later change: a span in the past does not change. */
        val ONCE: TableChanges = TableChanges { flowOf(Unit) }
    }
}

/**
 * The incidents with a position over the store. It reads again after each change of the incident,
 * location fix or cell tables. A position is never sent anywhere: the data stays on the phone.
 *
 * Each incident gets its check family from [families], the same rule as the Status screen, so the
 * map check filter and the Status check list agree. The families come from one read of the pinned
 * incidents by ID (their findings in one statement). A failed family read logs once and leaves the
 * family null: the map then falls back to the incident type and the pins still show.
 *
 * @param store the incident store, read for the findings that decide the family.
 * @param families the check family of an incident, null for a note.
 */
internal class StorePositionedIncidentReader(
    private val query: PositionedIncidentQuery,
    private val changes: TableChanges,
    private val context: CoroutineContext,
    private val store: IncidentStore,
    private val families: (Incident) -> CheckKind? = CheckFamilies::familyOf,
) : PositionedIncidentReader {

    override fun incidents(span: TimeSpan): Flow<PositionedIncidents> =
        changes.readsOnChange(MapReadTables.INCIDENTS, context = context) { withFamilies(query.incidents(span)) }

    private suspend fun withFamilies(read: PositionedIncidents): PositionedIncidents {
        if (read.incidents.isEmpty()) return read
        return try {
            // One read of the pinned incidents by ID (the findings of all of them in one statement),
            // not a list of the whole span and one read more for each incident that the list missed.
            val loaded = store
                .getMany(read.incidents.map { IncidentId(it.incidentId) })
                .associateBy { it.id.value }
            read.copy(
                incidents = read.incidents.map { positioned ->
                    val incident = loaded[positioned.incidentId]
                    if (incident == null) positioned else positioned.copy(family = families(incident))
                },
            )
        } catch (error: CancellationException) {
            throw error
        } catch (@Suppress("TooGenericExceptionCaught") error: Exception) {
            NjLog.w(LOG_TAG, "The incident family read failed (${error.javaClass.simpleName}).", error)
            read
        }
    }

    private companion object {
        const val LOG_TAG: String = "NightJarMap"
    }
}

/**
 * The summary of a run of days over the store. It reads again after each change of the tables that
 * it depends on, and after each event of [alsoOn] (the app comes to the front, which also covers the
 * change of the day).
 */
internal class StoreRangeSummaryReader(
    private val query: RangeSummaryQuery,
    private val changes: TableChanges,
    private val alsoOn: Flow<Unit> = emptyFlow(),
    private val context: CoroutineContext,
) : RangeSummaryReader {

    override fun summary(from: LocalDate, days: Int): Flow<RangeSummary> {
        require(days >= 1 && days <= ReadLimits.MAX_DAYS) {
            "A range covers 1 to ${ReadLimits.MAX_DAYS} days: $days"
        }
        return changes.readsOnChange(MapReadTables.RANGE, alsoOn = alsoOn, context = context) {
            query.summary(from, days)
        }
    }
}
