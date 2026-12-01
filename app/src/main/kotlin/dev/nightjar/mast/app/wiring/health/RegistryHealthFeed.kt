package dev.nightjar.mast.app.wiring.health

import dev.nightjar.mast.core.api.read.Coverage
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.app.wiring.bringup.InstallFacts
import dev.nightjar.mast.core.api.read.ModemRestart
import dev.nightjar.mast.core.api.read.MonitoringProblem
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.SimServices
import dev.nightjar.mast.core.api.read.SourceHealth
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.service.detection.BlindSpot
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The health feed of the health screen, read from the [HealthRegistry].
 *
 * - [health] gives the bridge and modem-data states ([BridgeHealthSources]), every component as a
 *   source, and the monitoring state ([monitoringState]). A component that is not known reads
 *   unknown. The monitoring state starts OK: it leaves live only on a proven fault (a degraded
 *   component or degraded modem data). Capabilities that this phone does not have (for example
 *   future standards), and capabilities that are not known yet, stay on the blind-spot list of the
 *   registry, but do not make the monitoring state degraded.
 * - [health] also gives the typed problems ([MonitoringProblems]: part, cause, start time, one action),
 *   the time monitoring started, and the boot module and LSPosed hook as sources (from [access]).
 *   The saved-data warning is advisory: it never changes the monitoring state.
 * - [coverage] gives when the app could see the modem: the time when the modem data was live,
 *   which the app records in memory while it runs ([start]), plus the stored seen time from
 *   [seenHistory] (time with serving cell samples), so a restart of the app process does not make
 *   the past blind. Time that neither holds reads as blind, never as seen. Time in the future is
 *   neither.
 * - The bridge can be up while its DIAG probe never answers. The modem data then stays unknown.
 *   That reads as starting until the probe result event: when the probe finds no DIAG, the
 *   registry reports the modem data as not available. That is a limit of this phone, not a fault:
 *   the monitoring state is live (unless a component is degraded), and the screens show the modem
 *   data row as not available. No timer ends "starting".
 * - [restarts] gives the modem restarts of the last 7 days from the store. They are read again at
 *   when the feed is collected, at each change of the modem data state (a restart changes it) and
 *   at each [refreshOn] event. A failed read keeps the last list.
 * - [simServices] gives the remote-change state of each SIM. It is read again with each change of
 *   the health. A source that fails gives no list, never a made-up value.
 * - The battery use is not part of [health]: it needs a root dump, so only the Health screen reads
 *   it, once per opening ([RootBatteryUseSource]). [health] always gives it as null (not known).
 * - [health] is one flow per process when [shareScope] is set: every collector (Status, Health,
 *   Settings, the banners) shares one collection, so the restart list and the SIM services are read
 *   once for all. It stops 5 s after the last collector leaves and keeps its last value for the
 *   next one.
 * - [monitoringView] and [monitoring] are light flows on the registry states only (no store read,
 *   no root call), for the tile, the widget and the Status verdict. They use the same rule as
 *   [health] ([monitoringState]), so no two screens can disagree on the monitoring word.
 * - Nothing runs on a timer. [coverage] gives a value when it is collected, at each change of the
 *   seen time and at each [refreshOn] event (the app comes to the foreground, the phone unlocks,
 *   the bridge session comes up), so the open end of the seen time moves at those events.
 *
 * @param registry the health registry.
 * @param wallMs the wall clock, in milliseconds since the epoch.
 * @param zone the time zone of the device.
 * @param refreshOn the events after which [coverage] and the restart list read again.
 * @param restarts the stored modem restarts from `fromMs` (inclusive) to `toMs` (exclusive).
 * @param seenHistory the stored seen time from `fromMs` to `toMs`. A failed read adds nothing.
 * @param simServices the SIM services at `nowMs`; the flag says that the modem data is live.
 * @param monitoringSinceMs when NightJar could first watch the phone (the install time). Time before
 *   it is neither seen nor blind: the app was not there, so it reads as not known.
 * @param shareScope the process scope that shares [health] among its collectors, or null to give
 *   each collector its own collection (tests).
 */
class RegistryHealthFeed(
    private val registry: HealthRegistry,
    private val wallMs: () -> Long,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val refreshOn: Flow<Unit> = emptyFlow(),
    private val restarts: suspend (fromMs: Long, toMs: Long) -> List<ModemRestart> = { _, _ -> emptyList() },
    private val seenHistory: suspend (fromMs: Long, toMs: Long) -> List<TimeSpan> = { _, _ -> emptyList() },
    private val simServices: suspend (nowMs: Long, modemLive: Boolean) -> List<SimServices> = { _, _ -> emptyList() },
    private val monitoringSinceMs: () -> Long = { 0L },
    private val shareScope: CoroutineScope? = null,
    private val access: Flow<InstallFacts?> = flowOf(null),
) : HealthFeed {

    /** Remembers when each problem began and when monitoring started. */
    private val tracker = ProblemTracker(::nowMs)

    /** The monitoring state with the two states that it comes from. */
    data class MonitoringView(
        val monitoring: MonitoringState,
        val bridge: SourceState,
        val modemData: SourceState,
    )

    /** The seen spans in time order, and the start of the open span (null when the modem is not seen). */
    data class SeenTimeline(val closed: List<TimeSpan> = emptyList(), val openSinceMs: Long? = null)

    private val started = AtomicBoolean(false)
    private val lock = Any()
    private val timeline = MutableStateFlow(SeenTimeline())

    /** The recorded seen time. For tests and diagnostics. */
    val seen: StateFlow<SeenTimeline> = timeline.asStateFlow()

    /**
     * Starts the coverage record and the problem tracker in [scope]. The tracker sees each registry
     * change for the life of the process, so the start times of the problems and of monitoring are
     * right also when no screen collects [health]. Returns null when it was already started.
     */
    fun start(scope: CoroutineScope): Job? {
        if (!started.compareAndSet(false, true)) return null
        return scope.launch {
            launch {
                registry.statuses
                    .map { it[BridgeHealthSources.MODEM_DATA]?.state == SourceState.LIVE }
                    .distinctUntilChanged()
                    .collect { onSeen(it) }
            }
            launch {
                combine(registry.statuses, registry.blindSpots) { statuses, spots -> statuses to spots }
                    .collect { (statuses, spots) -> track(statuses, spots) }
            }
        }
    }

    /** Settles the problems and the monitoring start time of one registry state. No I/O, no lock. */
    private fun track(statuses: Map<String, PipelineHealth>, spots: List<BlindSpot>): ResolvedProblems {
        // The cause is logged here, not in the health snapshot: the tracker runs for the life of the process,
        // while a snapshot exists only while a screen collects the health.
        logCause(viewOf(statuses).monitoring, statuses, spots)
        return tracker.resolve(
            MonitoringProblems.faultsOf(statuses, spots),
            bridgeLive = statuses[BridgeHealthSources.BRIDGE]?.state == SourceState.LIVE,
        )
    }

    /** Records that the modem is seen ([seen] true) or not, from now on. */
    fun onSeen(seen: Boolean): Unit = synchronized(lock) {
        val now = wallMs().coerceAtLeast(0L)
        val current = timeline.value
        val open = current.openSinceMs
        timeline.value = when {
            seen && open == null -> current.copy(openSinceMs = now)
            !seen && open != null -> {
                val end = maxOf(open, now)
                val closed = if (end > open) current.closed + TimeSpan(open, end) else current.closed
                SeenTimeline(closed.takeLast(MAX_SPANS), null)
            }
            else -> current
        }
    }

    /** The one shared health flow of the process, made on first use. Null without [shareScope]. */
    private val sharedHealth: Flow<HealthStatus>? by lazy {
        shareScope?.let { scope ->
            coldHealth()
                // A failure ends this collection normally (logged once), so it never kills the sharing
                // coroutine: the next subscription after the stop time collects again. No retry loop.
                .catch { e -> NjLog.w(LOG_TAG, "The shared health flow stopped (${e.javaClass.simpleName}).", e) }
                .shareIn(scope, SharingStarted.WhileSubscribed(SHARE_STOP_MS), replay = 1)
        }
    }

    override fun health(): Flow<HealthStatus> = sharedHealth ?: coldHealth()

    /**
     * The monitoring state and the bridge and modem data states, from the registry states only. It
     * reads no store and runs no root call, and it uses the same rule as [health].
     */
    fun monitoringView(): Flow<MonitoringView> = registry.statuses
        .map { statuses -> viewOf(statuses) }
        .distinctUntilChanged()

    /** The monitoring state alone: the light flow for the tile, the widget and the banners. */
    fun monitoring(): Flow<MonitoringState> = monitoringView().map { it.monitoring }.distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun coldHealth(): Flow<HealthStatus> {
        val snapshots = combine(registry.statuses, registry.blindSpots) { statuses, spots -> snapshot(statuses, spots) }
            // A screen that opens logs the current cause again, so the line is fresh in the system log
            // when someone looks at the phone, not only at the change that happened long before.
            .onStart { loggedCause.set(null) }
            .distinctUntilChanged()
        return combine(snapshots, restartList(), accessFacts()) { snapshot, list, facts -> Triple(snapshot, list, facts) }
            .transformLatest { (snapshot, list, facts) ->
                // "Starting" stays until the probe result event: the registry then reports the modem
                // data as present (live) or as not available (a limit). No timer ends it.
                emit(snapshot.toStatus(nowMs(), list, services(snapshot), AccessSources.sourcesOf(facts)))
            }
    }

    /**
     * The install facts, with an unknown first: the root read behind them can be slow, and the health
     * must not wait for it. A failed flow logs once and reads as unknown.
     */
    private fun accessFacts(): Flow<InstallFacts?> = access
        .onStart { emit(null) }
        .catch { e ->
            NjLog.w(LOG_TAG, "The install facts stopped (${e.javaClass.simpleName}).", e)
            emit(null)
        }
        .distinctUntilChanged()

    /** The SIM services for [snapshot]. A failed read gives no list. */
    private suspend fun services(snapshot: Snapshot): List<SimServices> = try {
        simServices(nowMs(), snapshot.modemData == SourceState.LIVE)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(LOG_TAG, "The SIM services read failed (${e.javaClass.simpleName}).", e)
        emptyList()
    }

    /** The stored restarts of the last 7 days, in time order, read again at each event of [restartReads]. */
    private fun restartList(): Flow<List<ModemRestart>> = flow {
        var last = emptyList<ModemRestart>()
        restartReads().collect {
            val now = nowMs()
            last = try {
                restarts((now - RESTART_WINDOW_MS).coerceAtLeast(0L), now).sortedBy { it.atMs }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                NjLog.w(LOG_TAG, "The modem restart read failed (${e.javaClass.simpleName}).", e)
                last
            }
            emit(last)
        }
    }.distinctUntilChanged()

    /**
     * One value when the restart list is collected, at each change of the modem data state and at
     * each [refreshOn] event. The state flow gives its current value at once, which is the first
     * read, so it is dropped here to read only once at the start.
     */
    private fun restartReads(): Flow<Unit> = merge(
        flowOf(Unit),
        registry.statuses.map { it[BridgeHealthSources.MODEM_DATA]?.state }.distinctUntilChanged().drop(1).map { },
        refreshOn,
    )

    private fun nowMs(): Long = wallMs().coerceAtLeast(0L)

    override fun coverage(from: LocalDate, to: LocalDate): Flow<Coverage> {
        ReadLimits.days(from, to)
        // One value when the flow is collected, then one at each refresh event. The seen time also
        // moves it through the combine below.
        val ticks = merge(flowOf(Unit), refreshOn)
        // One cache per collector: the stored seen time is read in full once, then only its newest part.
        val cache = StoredSeenCache()
        return combine(timeline, ticks) { seen, _ ->
            val now = wallMs()
            val z = zone()
            val stored = storedSeen(from, to, now, z, cache)
            coverageOf(from, to, seen.copy(closed = stored + seen.closed), now, z, monitoringSinceMs())
        }.distinctUntilChanged()
    }

    /** The stored seen time inside the days [from] to [to] before [nowMs]. A failed read is none. */
    private suspend fun storedSeen(
        from: LocalDate,
        to: LocalDate,
        nowMs: Long,
        zone: ZoneId,
        cache: StoredSeenCache,
    ): List<TimeSpan> {
        val start = from.atStartOfDay(zone).toInstant().toEpochMilli().coerceAtLeast(0L)
        val end = minOf(to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(), nowMs).coerceAtLeast(0L)
        if (end <= start) return emptyList()
        return cache.read(start, end, nowMs)
    }

    /**
     * The stored seen time of one range, kept between ticks. The range is read in full at first, and
     * again every [FULL_READ_MS] and when the clock moves back. A tick between reads only the last
     * [RECENT_MS] and adds it to the kept spans; the spans are merged later, so an overlap is safe.
     * A failed read keeps the spans of the last good read: it never turns seen time into blind time.
     */
    private inner class StoredSeenCache {
        private var rangeStart: Long? = null
        private var spans: List<TimeSpan> = emptyList()
        private var coveredUpTo = 0L
        private var fullAt = Long.MIN_VALUE

        suspend fun read(start: Long, end: Long, nowMs: Long): List<TimeSpan> {
            try {
                val fresh = rangeStart == start && nowMs >= fullAt && nowMs - fullAt < FULL_READ_MS
                if (!fresh) {
                    spans = seenHistory(start, end)
                    rangeStart = start
                    fullAt = nowMs
                } else {
                    val from = maxOf(start, coveredUpTo - RECENT_MS)
                    val kept = spans.mapNotNull { span ->
                        when {
                            span.endMs <= from -> span
                            span.startMs < from -> TimeSpan(span.startMs, from)
                            else -> null
                        }
                    }
                    spans = kept + seenHistory(from, end)
                }
                coveredUpTo = end
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep the last good spans.
                NjLog.w(LOG_TAG, "The seen time read failed (${e.javaClass.simpleName}).", e)
            }
            return spans
        }
    }

    /** The health without its update time, so that equal states are not sent twice. */
    private data class Snapshot(
        val monitoring: MonitoringState,
        val bridge: SourceState,
        val modemData: SourceState,
        val sources: List<SourceHealth>,
        val problems: List<MonitoringProblem> = emptyList(),
        val monitoringSinceMs: Long? = null,
    ) {
        fun toStatus(
            nowMs: Long,
            restarts: List<ModemRestart>,
            services: List<SimServices>,
            access: List<SourceHealth> = emptyList(),
        ) = HealthStatus(
            monitoring = monitoring,
            bridge = bridge,
            modemData = modemData,
            // The registry sources win: an access source never replaces a component with the same ID.
            sources = (sources + access.filter { extra -> sources.none { it.sourceId == extra.sourceId } })
                .sortedBy { it.sourceId },
            problems = problems,
            monitoringSinceMs = monitoringSinceMs,
            restarts = restarts,
            // Read only by the Health screen, once per opening: it needs a root dump.
            batteryPercentPerDay = null,
            simServices = services,
            updatedMs = nowMs,
        )
    }

    private fun snapshot(statuses: Map<String, PipelineHealth>, spots: List<BlindSpot>): Snapshot {
        val view = viewOf(statuses)
        val sources = statuses.entries
            .sortedBy { it.key }
            .map { (id, health) -> SourceHealth(id, health.state, health.lastDataMs) }
        val resolved = track(statuses, spots)
        return Snapshot(view.monitoring, view.bridge, view.modemData, sources, resolved.problems, resolved.monitoringSinceMs)
    }

    /** The last logged cause, so a cause is logged once when it changes and not at each tick. */
    private val loggedCause = AtomicReference<String?>(null)

    /**
     * Logs once, when it changes, which components and spots keep the monitoring state from live:
     * the degraded components and the spots that are not a component. No identifier is in the line.
     */
    private fun logCause(monitoring: MonitoringState, statuses: Map<String, PipelineHealth>, spots: List<BlindSpot>) {
        val cause = if (monitoring == MonitoringState.LIVE) {
            "live"
        } else {
            val modemLive = statuses[BridgeHealthSources.MODEM_DATA]?.state == SourceState.LIVE
            val degraded = statuses.filter { (id, health) -> MonitoringProblems.isFault(id, health, modemLive) }
                .entries.sortedBy { it.key }
                .joinToString(",") { (id, health) -> "$id:${health.reasonKey ?: "none"}" }
            val other = spots.filter { it.capability == null && it.component !in statuses }
                .map { "${it.component}:${it.reasonKey}" }.sorted().joinToString(",")
            "$monitoring degraded=[$degraded] spots=[$other]"
        }
        // One log line for each change, also when two collectors see the same change at once.
        if (loggedCause.getAndSet(cause) == cause) return
        NjLog.i(LOG_TAG, "Monitoring state: $cause")
    }

    companion object {
        private const val LOG_TAG: String = "NightJarHealth"

        /** The restarts of this time before now go into the health status: 7 days. */
        const val RESTART_WINDOW_MS: Long = 7L * 24L * 60L * 60L * 1000L

        /** The stored seen time is read in full again after this long: 15 minutes. */
        const val FULL_READ_MS: Long = 15L * 60L * 1000L

        /** A tick reads the stored seen time from this long before the end of the last read: 15 minutes. */
        const val RECENT_MS: Long = 15L * 60L * 1000L

        /** The most seen spans kept. Older ones are dropped and read as blind. */
        const val MAX_SPANS: Int = 2_000

        /** The components of the bridge itself: they do not count as "another part still runs". */
        private val BRIDGE_PARTS: Set<String> = setOf(BridgeHealthSources.BRIDGE, BridgeHealthSources.MODEM_DATA)

        /** The shared health flow stops this long after its last collector leaves: 5 s. */
        const val SHARE_STOP_MS: Long = 5_000L

        /** The monitoring view of the registry [statuses]: one rule for every screen. */
        fun viewOf(statuses: Map<String, PipelineHealth>): MonitoringView {
            val bridge = statuses[BridgeHealthSources.BRIDGE]?.state ?: SourceState.UNKNOWN
            val modem = statuses[BridgeHealthSources.MODEM_DATA]?.state ?: SourceState.UNKNOWN
            return MonitoringView(monitoringState(bridge, modem, statuses), bridge, modem)
        }

        /**
         * The monitoring state. It starts OK: only a proven fault keeps it from live.
         * - [MonitoringState.LIVE] when the modem data is live, or the bridge is live and this phone has
         *   no modem data (not available, for example no DIAG), and no component reports a fault. A
         *   component that is not available on this phone, or whose state is not known, is not a
         *   fault. Capabilities that are not known yet (the "capabilities not known" blind spot of the
         *   registry, open until the first capability state) are not a fault either: they are an
         *   unknown, which stays a limit line on the Health screen and never blocks "Secure";
         * - [MonitoringState.DEGRADED] when the modem data is live but a component reports a fault
         *   (it is degraded), or when the modem data itself is degraded (it came through partly);
         * - [MonitoringState.STARTING] when the modem data or the bridge is not known yet, or while
         *   the bridge connects;
         * - [MonitoringState.DEGRADED] (Limited) also when the bridge is off (not connecting) or not
         *   available (no root) while another component is still live, for example the Android
         *   signals and the detectors;
         * - [MonitoringState.BLIND] only when nothing is live and the modem data is off (a part that should run has
         *   stopped), or when the bridge itself is not available (no root);
         * - [MonitoringState.BLIND] also when the user stopped the monitor, by choice and with no problem row,
         *   also while the Android signals run.
         *
         * The blind spots of the registry do not enter the state: each spot of a component is judged
         * through the state of that component, a capability that this phone does not have is a limit,
         * and the only other spot ("capabilities not known") is an unknown.
         */
        fun monitoringState(
            bridge: SourceState,
            modemData: SourceState,
            components: Map<String, PipelineHealth>,
        ): MonitoringState = when {
            // The bridge runs, and the modem data is live or this phone has no modem data (no DIAG):
            // NightJar watches all that this phone can give. "Not available on this phone" is a limit
            // line, never a fault and never "Not monitored".
            modemData == SourceState.LIVE || (modemData == SourceState.NOT_AVAILABLE && bridge == SourceState.LIVE) -> {
                // An off component is not judged here: the bridge and the modem data are off in their own
                // states, and a monitor that the user turned off is not a fault of the data.
                // An advisory component (saved data above its limit) is a warning, never a fault.
                // A lost modem log stream while the modem data is live, a lost store and a check lane
                // that stopped after failures are faults too (see MonitoringProblems.judge).
                val modemLive = modemData == SourceState.LIVE
                val fault = components.any { (id, health) -> MonitoringProblems.isFault(id, health, modemLive) }
                if (fault) MonitoringState.DEGRADED else MonitoringState.LIVE
            }
            // The modem data came through partly: NightJar still sees some.
            modemData == SourceState.DEGRADED -> MonitoringState.DEGRADED
            modemData == SourceState.UNKNOWN || bridge == SourceState.UNKNOWN -> MonitoringState.STARTING
            // The bridge connects: nothing is checked yet, which is not a fault.
            components[BridgeHealthSources.BRIDGE]?.reasonKey == BridgeHealthSources.REASON_BRIDGE_CONNECTING ->
                MonitoringState.STARTING
            // The user stopped the monitor: Not watching by choice. The Android signals may still run,
            // but that is no fault and no problem row comes with it, so it never reads Limited.
            components[BridgeHealthSources.BRIDGE]?.let {
                it.state == SourceState.OFF && it.reasonKey == BridgeHealthSources.REASON_BRIDGE_STOPPED
            } == true ->
                MonitoringState.BLIND
            // The bridge stopped, was refused or has no root, but another part (the Android signals,
            // the detectors) still runs: NightJar sees part of what happens. That is Limited.
            components.any { (id, health) ->
                id !in BRIDGE_PARTS && id !in MonitoringProblems.ADVISORY_COMPONENTS && health.state == SourceState.LIVE
            } ->
                MonitoringState.DEGRADED
            // Nothing runs: Not watching.
            else -> MonitoringState.BLIND
        }

        /**
         * The coverage of the days [from] to [to] in [zone] at [nowMs]: the seen time of [seen]
         * inside the past part of the range, and the rest of the past part as blind spans. The
         * measured window runs from the later of the range start and [sinceMs] to now (or the range
         * end). Time before it is unknown: NightJar was not installed.
         */
        fun coverageOf(
            from: LocalDate,
            to: LocalDate,
            seen: SeenTimeline,
            nowMs: Long,
            zone: ZoneId,
            sinceMs: Long = 0L,
        ): Coverage {
            val start = maxOf(from.atStartOfDay(zone).toInstant().toEpochMilli(), sinceMs).coerceAtLeast(0L)
            val end = to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli().coerceAtLeast(0L)
            val pastEnd = minOf(end, nowMs.coerceAtLeast(0L))
            if (pastEnd <= start) return Coverage(from, to, 0L, emptyList(), start, start)

            val spans = seen.closed + listOfNotNull(seen.openSinceMs?.let { TimeSpan(it, maxOf(it, pastEnd)) })
            val clipped = spans
                .mapNotNull { span ->
                    val s = maxOf(span.startMs, start)
                    val e = minOf(span.endMs, pastEnd)
                    if (e > s) TimeSpan(s, e) else null
                }
                .sortedBy { it.startMs }
            val merged = ArrayList<TimeSpan>()
            for (span in clipped) {
                val last = merged.lastOrNull()
                if (last != null && span.startMs <= last.endMs) {
                    merged[merged.lastIndex] = TimeSpan(last.startMs, maxOf(last.endMs, span.endMs))
                } else {
                    merged += span
                }
            }
            val blind = ArrayList<TimeSpan>()
            var cursor = start
            for (span in merged) {
                if (span.startMs > cursor) blind += TimeSpan(cursor, span.startMs)
                cursor = maxOf(cursor, span.endMs)
            }
            if (cursor < pastEnd) blind += TimeSpan(cursor, pastEnd)
            return Coverage(from, to, merged.sumOf { it.durationMs }, blind, start, pastEnd)
        }
    }
}
