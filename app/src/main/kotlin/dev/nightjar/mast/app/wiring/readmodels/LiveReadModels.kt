package dev.nightjar.mast.app.wiring.readmodels

import dev.nightjar.mast.app.wiring.health.RegistryHealthFeed
import dev.nightjar.mast.app.wiring.readers.ReadTables
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.CheckSummary
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.core.api.read.RadioLiveFeed
import dev.nightjar.mast.core.api.read.SignalSteps
import dev.nightjar.mast.core.api.read.SimStatus
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.StatusSummary
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.VerdictFeed
import dev.nightjar.mast.core.api.service.detection.FeatureAvailability
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.checks.CheckFamilies
import dev.nightjar.mast.store.radio.TableChanges
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import nightjar.contract.v1.NetType
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The live radio state of the process: one [RadioFold] fed from the event bus. [start] begins the
 * collection at app start, so the screens have the latest cell when they open.
 */
class LiveRadioState(
    private val bus: EventBus,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val log: (String) -> Unit = {},
) {
    private val lock = Any()
    private val fold = RadioFold()
    private var lastSummary: String? = null
    private val version = MutableStateFlow(0L)
    private val started = AtomicBoolean(false)

    /** Changes each time the state of a SIM changes. */
    val changes: StateFlow<Long> = version.asStateFlow()

    /** Starts the collection. Returns false when it was already started. */
    fun start(): Boolean {
        if (!started.compareAndSet(false, true)) return false
        scope.launch {
            bus.events().collect { event ->
                val changed = synchronized(lock) { fold.apply(event, clock()) }
                if (changed) {
                    version.update { it + 1 }
                    // One log line per change of a network type or a registration state, so a SIM
                    // without radio data shows in the log.
                    val summary = synchronized(lock) {
                        fold.summary().takeIf { it != lastSummary }?.also { lastSummary = it }
                    }
                    if (summary != null) log("Radio: $summary")
                }
            }
        }
        return true
    }

    /** Reads the fold under its lock. */
    fun <T> read(block: (RadioFold) -> T): T = synchronized(lock) { block(fold) }
}

/**
 * The stored gaps of [sim] that overlap `[fromMs, toMs]`: the times with no service and the times
 * in which NightJar did not monitor. A gap that is still open ends at `toMs`.
 */
typealias SimGaps = suspend (sim: SimSlot, fromMs: Long, toMs: Long) -> List<TimeSpan>

/**
 * [RadioLiveFeed] on the live radio state (from the event bus) and the stored samples.
 *
 * - [live] emits the state of the SIM at each change and when a collector starts. The stale mark
 *   (no report for [staleAfterMs]) is worked out at that read. No timer runs. A SIM with no report
 *   emits nothing.
 * - [signalHistory] reads the stored samples of the span, again when the sample tables change (the
 *   store tells the app) and at each [refreshOn] event. A read that fails emits nothing, so it never
 *   reads as "no signal". No timer runs.
 * - [signalSteps] adds the sample that holds at the start of the window (one row) and the stored
 *   gaps of the SIM from that sample on. It reads again when a gap is written too. A read of these
 *   that fails gives the samples alone.
 */
class BusRadioLiveFeed(
    private val state: LiveRadioState,
    private val samples: SampleStore,
    private val clock: () -> Long,
    private val changes: TableChanges,
    private val refreshOn: Flow<Unit> = emptyFlow(),
    private val staleAfterMs: Long = DEFAULT_STALE_MS,
    private val gaps: SimGaps = { _, _, _ -> emptyList() },
) : RadioLiveFeed {
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun live(sim: SimSlot): Flow<RadioLive> =
        state.changes.transformLatest {
            // The stale mark is worked out here, when the state is read: at each change and each
            // time a screen starts to collect. No timer moves it between.
            val now = clock()
            state.read { fold -> fold.live(sim, now, staleAfterMs) }?.let { emit(it) }
        }.distinctUntilChanged()

    override fun signalHistory(sim: SimSlot, span: TimeSpan): Flow<List<CellSample>> =
        reads(sim, span, ReadTables.RADIO_SAMPLES).map { it.samples }.distinctUntilChanged()

    override fun signalSteps(sim: SimSlot, span: TimeSpan): Flow<SignalSteps> =
        reads(sim, span, ReadTables.RADIO_STEPS).map { read ->
            val before = quietly { samples.lastSampleBefore(sim, read.fromMs, CARRY_IN_MS) }
            // A gap that ended before the window still ends the hold of an older sample.
            val since = before?.tsMs ?: read.fromMs
            SignalSteps(read.samples, before, quietly { gaps(sim, since, read.toMs) }.orEmpty())
        }.distinctUntilChanged()

    private suspend fun <T> quietly(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        null
    }

    /** One read of the window: its limits and its samples. */
    private data class HistoryRead(val fromMs: Long, val toMs: Long, val samples: List<CellSample>)

    private fun reads(sim: SimSlot, span: TimeSpan, tables: Set<String>): Flow<HistoryRead> = flow {
        // A span that ends now is a window that moves with the clock. Without this, a screen that
        // stays open never reads a sample that is stored after it opened.
        val length = span.endMs - span.startMs
        val follows = clock() - span.endMs <= FOLLOW_SLACK_MS
        // The window is read once. A refresh then reads only the rows from just before the newest
        // one, so an hour of 1 Hz samples is not read again every few seconds. The overlap covers
        // rows that the store writer commits late. The whole window is read again every
        // FULL_READ_MS and when the clock moves back.
        var window = ArrayList<CellSample>()
        var fullReadAt = Long.MIN_VALUE
        val triggers = merge(changes.observe(tables), refreshOn).conflate()
        triggers.collect {
            val now = clock()
            val to = if (follows) maxOf(span.endMs, now) else span.endMs
            val from = if (follows) maxOf(0L, to - length) else span.startMs
            val newest = window.lastOrNull()?.tsMs
            val incremental = newest != null && now >= fullReadAt && now - fullReadAt < FULL_READ_MS
            val readFrom = if (incremental) maxOf(from, newest - OVERLAP_MS) else from
            val read = try {
                samples.samples(sim, readFrom, to).sortedBy { it.tsMs }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (read != null) {
                val next = ArrayList<CellSample>(window.size + read.size)
                if (incremental) window.filterTo(next) { it.tsMs < readFrom && it.tsMs >= from } else fullReadAt = now
                next += read
                window = if (next.size > MAX_SAMPLES) ArrayList(next.subList(next.size - MAX_SAMPLES, next.size)) else next
                emit(HistoryRead(from, to, window.toList()))
            }
        }
    }

    companion object {
        const val DEFAULT_STALE_MS: Long = 120_000L
        const val MAX_SAMPLES: Int = 5_000

        /** A span that ended at most this long before the read counts as "up to now". */
        const val FOLLOW_SLACK_MS: Long = 60_000L

        /** A refresh reads from this long before the newest stored row. */
        const val OVERLAP_MS: Long = 30_000L

        /** The whole window is read again after this long. */
        const val FULL_READ_MS: Long = 5 * 60_000L

        /** How far before the window the sample that holds at its start can be. */
        const val CARRY_IN_MS: Long = 24L * 60 * 60_000L
    }
}

/**
 * [VerdictFeed] on the open incidents of the store, the live radio state and the bridge state.
 *
 * - Verdict: the strongest open incident, newest first on a tie. No open incident: no verdict.
 * - Monitoring: taken from the health feed ([RegistryHealthFeed.monitoringView]), the one rule that
 *   Health, the tile and the widget use too, so no two screens disagree on the monitoring word.
 * - Checks: 9 families. A check is flagged by an open incident of its family ([CheckFamilies]: the
 *   family of the strongest finding of the incident). The flagged check holds the SIM, the time, how
 *   long it lasted and, for a network type drop, the type before and after, so the live sentence has
 *   no empty field. A check reads clear only when this phone can see the family and the data is
 *   there now. The phone can see a family when the capability registry makes the needs of at least
 *   one detector of the family available ([capable], from the bundled detector descriptors), so the
 *   rule follows the phone and never a fixed list. The data is there when: encryption has a
 *   reported ciphering state with none off, the network type is known, the modem data source sends
 *   data or this phone has no modem data source (then the capabilities alone decide), the cell
 *   check has a serving cell, the service check has a registration state, and the SIM and call
 *   forwarding checks have a SIM. Else the check is "not seen", never clear and never a fault.
 * - Starting: while the monitoring is starting and the radio sent nothing yet, the SIM rows hold the
 *   last values of the store and [StatusSummary.updatedMs] is the time of those values. The screen
 *   shows them as the last known values, never as live data.
 */
class StoreVerdictFeed(
    private val incidents: IncidentStore,
    private val radio: LiveRadioState,
    private val monitoring: Flow<RegistryHealthFeed.MonitoringView>,
    private val clock: () -> Long,
    private val samples: SampleStore? = null,
    private val knownSlots: List<SimSlot> = listOf(SimSlot(0), SimSlot(1)),
    private val log: (String) -> Unit = {},
    /** The families that this phone can see by its capabilities ([capableFamilies]). */
    private val capable: Flow<Set<CheckKind>> = flowOf(CheckKind.entries.toSet()),
) : VerdictFeed {

    /** One read of the inputs, taken together so that they agree. */
    private class Reading(
        val open: List<Incident>,
        val sims: List<SimStatus>,
        val seen: RadioSeen,
        val view: RegistryHealthFeed.MonitoringView,
        val capable: Set<CheckKind>,
    )

    /** The network type before a drop, or null when it is not known. Kept per incident: it never changes. */
    private class Resolved(val netType: NetType?)

    private val resolved: MutableMap<IncidentId, Resolved> = Collections.synchronizedMap(
        object : LinkedHashMap<IncidentId, Resolved>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<IncidentId, Resolved>): Boolean =
                size > MAX_RESOLVED
        },
    )

    override fun status(): Flow<StatusSummary> {
        val open = incidents.observeOpen()
            .onStart { emit(emptyList()) }
            .catch {
                log("Open incidents could not be read (${it.javaClass.simpleName}); the status shows none.")
                emit(emptyList())
            }
        val families = capable
            .catch {
                log("The capable check families could not be read (${it.javaClass.simpleName}); every check shows not seen.")
                emit(emptySet())
            }
            .distinctUntilChanged()
        // No timer: the summary changes only with the incidents, the radio state, the monitoring and
        // the capabilities.
        return combine(open, radio.changes, monitoring, families) { list, _, view, kinds ->
            radio.read { fold -> Reading(list, fold.slots.map { simStatus(fold, it) }, radioSeen(fold), view, kinds) }
        }
            .conflate()
            .map { build(it) }
            .distinctUntilChanged { a, b -> sameStatus(a, b) }
    }

    /** The updated time is not part of the change, except while starting, where it is the time of the last values. */
    private fun sameStatus(a: StatusSummary, b: StatusSummary): Boolean {
        val starting = a.monitoring == MonitoringState.STARTING || b.monitoring == MonitoringState.STARTING
        return if (starting) a == b else a.copy(updatedMs = 0) == b.copy(updatedMs = 0)
    }

    private suspend fun build(reading: Reading): StatusSummary {
        val previous = LinkedHashMap<IncidentId, NetType>()
        for (incident in reading.open) {
            if (!incident.open) continue
            previousNetType(incident, reading.sims)?.let { previous[incident.id] = it }
        }
        val starting = reading.view.monitoring == MonitoringState.STARTING && reading.sims.isEmpty()
        return summarize(
            open = reading.open,
            sims = reading.sims,
            view = reading.view,
            nowMs = clock(),
            seen = reading.seen,
            previousNet = previous,
            lastKnown = if (starting) lastKnown() else null,
            capable = reading.capable,
        )
    }

    private fun radioSeen(fold: RadioFold): RadioSeen {
        val now = clock()
        val slots = fold.slots
        return RadioSeen(
            serving = slots.any { fold.live(it, now, Long.MAX_VALUE)?.serving != null },
            registration = slots.any { fold.inService(it) != null },
        )
    }

    /**
     * The network type of the SIM just before the drop of [incident]: the newest stored sample that
     * is older than the incident and has another type than the type after the drop. Null when the
     * incident is not a network type drop, about no single SIM, or the samples do not show it. The
     * answer is kept per incident, also a failed read (logged once), so the read runs once.
     */
    private suspend fun previousNetType(incident: Incident, sims: List<SimStatus>): NetType? {
        val store = samples ?: return null
        if (CheckFamilies.familyOf(incident) != CheckKind.NETWORK_TYPE) return null
        val sim = incident.sims.singleOrNull()?.takeIf { !it.isDevice } ?: return null
        resolved[incident.id]?.let { return it.netType }
        val after = droppedTo(incident, sims, sim)
        val start = incident.startEpochMs
        val read = try {
            store.samples(sim, maxOf(0L, start - LOOK_BACK_MS), start)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("The samples before a network type drop could not be read (${e.javaClass.simpleName}).")
            null
        }
        val before = read?.filter { it.tsMs <= start && it.netType != after }?.maxByOrNull { it.tsMs }?.netType
        resolved[incident.id] = Resolved(before)
        return before
    }

    /** The newest stored values of each SIM, or null when the store has none. */
    private suspend fun lastKnown(): LastKnown? {
        val store = samples ?: return null
        val now = clock()
        val found = ArrayList<Pair<SimStatus, Long>>()
        for (slot in knownSlots) {
            val buckets = try {
                store.rollups(slot, maxOf(0L, now - LAST_KNOWN_WINDOW_MS), now, LAST_KNOWN_BUCKET_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("The last values could not be read (${e.javaClass.simpleName}).")
                continue
            }
            val newest = buckets.filter { it.samples > 0 }.maxByOrNull { it.bucketStartMs } ?: continue
            val type = dominantType(newest.msByNetType) ?: continue
            // The SIM had a serving cell then, so it had service.
            found += SimStatus(sim = slot, netType = type, encrypted = null, inService = true) to newest.bucketStartMs
        }
        if (found.isEmpty()) return null
        return LastKnown(found.map { it.first }, found.maxOf { it.second })
    }

    private fun simStatus(fold: RadioFold, sim: SimSlot): SimStatus = SimStatus(
        sim = sim,
        carrierName = fold.live(sim, clock(), Long.MAX_VALUE)?.carrierName,
        netType = fold.netType(sim),
        encrypted = fold.live(sim, clock(), Long.MAX_VALUE)?.encrypted,
        inService = fold.inService(sim) == true,
    )

    companion object {
        /** How many network type drops keep their resolved "type before". */
        const val MAX_RESOLVED: Int = 64

        /** A drop is compared with the samples of this long before the incident. */
        const val LOOK_BACK_MS: Long = 30 * 60_000L

        /** The last values are searched in this long before now. */
        const val LAST_KNOWN_WINDOW_MS: Long = 6 * 60 * 60_000L

        /** The last values are read in minute buckets, so the time shows to the minute. */
        const val LAST_KNOWN_BUCKET_MS: Long = 60_000L

        /**
         * The capability needs of the detectors of each family, from the bundled detector
         * [descriptors]. Only the newest version of each detector counts. A detector that no family
         * lists is left out.
         */
        fun familyRequirements(descriptors: List<AnalyzerDescriptor>): Map<CheckKind, List<CapabilityRequirement>> =
            descriptors.groupBy { it.id }
                .mapNotNull { (id, versions) ->
                    val kind = CheckFamilies.familyOf(id) ?: return@mapNotNull null
                    kind to versions.maxBy { it.version }.requires
                }
                .groupBy({ it.first }, { it.second })

        /**
         * The families that this phone can see: a family is capable when [resolve] makes the needs
         * of at least one of its detectors available. Unknown (before the first capability merge)
         * and unavailable are not capable, so the check shows "not seen", which is neutral.
         */
        fun capableFamilies(
            requirements: Map<CheckKind, List<CapabilityRequirement>>,
            resolve: (CapabilityRequirement) -> FeatureAvailability,
        ): Set<CheckKind> =
            requirements.filterValues { needs -> needs.any { resolve(it) is FeatureAvailability.Available } }.keys

        /** The network type that a rollup key (`lte`, `nr_sa`) names, or null for a key that is no cellular type. */
        internal fun typeOfRollupKey(key: String): NetType? =
            NetType.entries.firstOrNull { it.name.removePrefix("NET_TYPE_").lowercase() == key }
                ?.takeIf { it != NetType.NET_TYPE_UNSPECIFIED && it != NetType.NET_TYPE_NONE && it != NetType.NET_TYPE_IWLAN }

        /** The network type with the most time in a rollup bucket, or null when no key is a cellular type. */
        internal fun dominantType(msByNetType: Map<String, Long>): NetType? =
            msByNetType.entries.mapNotNull { (key, ms) -> typeOfRollupKey(key)?.let { it to ms } }
                .maxByOrNull { it.second }?.first

        /** The network type after a drop: the type of the newest cell of the incident, else the type of the SIM now. */
        internal fun droppedTo(incident: Incident, sims: List<SimStatus>, sim: SimSlot?): NetType? {
            val fromCell = incident.cells.asReversed()
                .map { it.net_type }
                .firstOrNull { it != NetType.NET_TYPE_UNSPECIFIED && it != NetType.NET_TYPE_NONE && it != NetType.NET_TYPE_IWLAN }
            return fromCell ?: sims.firstOrNull { it.sim == sim }?.netType
        }

        /**
         * Builds the summary. Pure, for tests.
         *
         * @param seen what the radio shows now; by default worked out from [sims].
         * @param previousNet the network type before the drop, for each network type incident.
         * @param lastKnown the last stored values, used for the SIM rows while [sims] is empty and the
         *   monitoring is starting.
         * @param capable the families that this phone can see by its capabilities ([capableFamilies]).
         */
        @Suppress("LongParameterList")
        fun summarize(
            open: List<Incident>,
            sims: List<SimStatus>,
            view: RegistryHealthFeed.MonitoringView,
            nowMs: Long,
            seen: RadioSeen = RadioSeen.of(sims),
            previousNet: Map<IncidentId, NetType> = emptyMap(),
            lastKnown: LastKnown? = null,
            capable: Set<CheckKind> = CheckKind.entries.toSet(),
        ): StatusSummary {
            // An incident that the user marked as a false alarm no longer counts: not for the verdict, not for a check.
            val ranked = open.filter { it.open && it.userVerdict != UserVerdict.FALSE_ALARM }.sortedWith(
                compareByDescending<Incident> { it.verdict.code }.thenByDescending { it.startEpochMs },
            )
            val lead = ranked.firstOrNull()
            val monitoring = view.monitoring
            // An Info incident names its real type and so has a family, but it never flags a check.
            val families = ranked.filter { it.verdict != Verdict.INFO }.map { it to CheckFamilies.familyOf(it) }
            val checks = CheckKind.entries.map { kind ->
                val flagged = families.firstOrNull { it.second == kind }?.first
                if (flagged != null) {
                    flaggedCheck(kind, flagged, sims, previousNet[flagged.id])
                } else {
                    // The encryption family needs no capable detector: the live modem data is its data source.
                    // A phone with encrypted modem logs has no capable encryption detector, and its check still
                    // reads clear while the modem data is live (or a SIM reports ciphering on) and no SIM reports
                    // ciphering off. Only a clear report of a plain link takes the check out of clear.
                    val there = (kind in capable || kind == CheckKind.ENCRYPTION) && dataIsThere(kind, sims, view, seen)
                    CheckSummary(kind = kind, state = if (there) CheckState.CLEAR else CheckState.NOT_SEEN)
                }
            }
            val showLast = monitoring == MonitoringState.STARTING && sims.isEmpty() && lastKnown != null
            return StatusSummary(
                verdict = lead?.verdict,
                leadIncident = lead?.id,
                protectedByAction = lead != null && lead.actionsTaken.isNotEmpty(),
                checks = checks,
                sims = if (showLast) lastKnown.sims else sims,
                monitoring = monitoring,
                updatedMs = (if (showLast) lastKnown.atMs else nowMs).coerceAtLeast(0L),
            )
        }

        /** The flagged result of [kind] with the SIM, the time, the duration and the network types of [incident]. */
        private fun flaggedCheck(kind: CheckKind, incident: Incident, sims: List<SimStatus>, before: NetType?): CheckSummary {
            val sim = incident.sims.singleOrNull()?.takeIf { !it.isDevice }
            val after = if (kind == CheckKind.NETWORK_TYPE) droppedTo(incident, sims, sim) else null
            val lasted = (incident.endEpochMs - incident.startEpochMs).takeIf {
                incident.startEpochMs >= 0 && it > 0 && (kind == CheckKind.ENCRYPTION || kind == CheckKind.SERVICE)
            }
            return CheckSummary(
                kind = kind,
                state = CheckState.FLAGGED,
                verdict = incident.verdict,
                sim = sim,
                incidentId = incident.id,
                atMs = incident.startEpochMs.takeIf { it >= 0 },
                durationMs = lasted,
                fromNetType = before?.takeIf { kind == CheckKind.NETWORK_TYPE && it != after },
                toNetType = after,
            )
        }

        /**
         * True when the data of a family that this phone can see is there now. The capability
         * check comes first ([capableFamilies]); this adds only what the live data shows.
         */
        private fun dataIsThere(
            kind: CheckKind,
            sims: List<SimStatus>,
            view: RegistryHealthFeed.MonitoringView,
            seen: RadioSeen,
        ): Boolean =
            when (kind) {
                // The radio checks follow the radio data, which is real in every monitoring state
                // (the framework reports it also while the bridge starts, stops or is missing).
                // A 4G or 5G radio often names no cipher algorithm, so the state of a SIM can stay unknown
                // while the modem data is live and the detectors run. Unknown is not a fault: the check
                // reads clear then, and only a SIM that shows ciphering off blocks it.
                CheckKind.ENCRYPTION ->
                    sims.none { it.encrypted == false } &&
                        (sims.any { it.encrypted == true } || view.modemData == SourceState.LIVE)
                CheckKind.NETWORK_TYPE -> sims.any { it.netType != null }
                // These families read the modem data where the phone has a modem data source. While that
                // source starts, stops or is down, its capabilities can still be declared, so the check
                // waits for its data. A phone without a modem data source (not available) has no such
                // wait: its capabilities alone decide. Not seen is neutral: it is a limit, never a fault.
                // An open incident of the family still marks it flagged above.
                CheckKind.IDENTITY_REQUESTS,
                CheckKind.LOCATION_REQUESTS,
                CheckKind.MODEM,
                -> view.modemData == SourceState.LIVE || view.modemData == SourceState.NOT_AVAILABLE
                // These follow Android data, so a phone without root sees them.
                CheckKind.CELL_IDENTITY -> seen.serving
                CheckKind.SERVICE -> seen.registration
                CheckKind.SIM,
                CheckKind.CALL_FORWARDING,
                -> sims.isNotEmpty()
            }
    }
}

/**
 * What the radio shows now, for the checks that follow Android data.
 *
 * @property serving true when a SIM has a serving cell.
 * @property registration true when a SIM reported a registration state (in service or not).
 */
data class RadioSeen(val serving: Boolean, val registration: Boolean) {
    companion object {
        /** What [sims] show: a known network type means a serving cell, a SIM in service means a registration. */
        fun of(sims: List<SimStatus>): RadioSeen =
            RadioSeen(serving = sims.any { it.netType != null }, registration = sims.any { it.inService })
    }
}

/**
 * The last stored values of the SIMs, for the status while the monitoring starts.
 *
 * @property sims the SIM rows. They carry the network type only, never an encryption state.
 * @property atMs the time of the newest values, in UTC epoch milliseconds.
 */
data class LastKnown(val sims: List<SimStatus>, val atMs: Long)
