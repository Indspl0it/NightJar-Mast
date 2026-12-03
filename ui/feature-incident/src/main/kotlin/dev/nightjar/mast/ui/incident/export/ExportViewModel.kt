package dev.nightjar.mast.ui.incident.export

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.core.api.service.platform.ExportRequest
import dev.nightjar.mast.core.api.service.platform.ExportResult
import dev.nightjar.mast.core.api.service.platform.Exporter
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.ui.design.component.sheet.ExportFormat
import dev.nightjar.mast.ui.incident.detail.vm.IncidentClock
import dev.nightjar.mast.ui.incident.detail.vm.IncidentSources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.Optional
import javax.inject.Inject

/**
 * What the report covers. The sheet offers [INCIDENT] only when it opens for an incident, and
 * [SHOWN] only when it opens with a range from the caller.
 */
enum class ExportRange {
    /** The incident that the sheet opened for. */
    INCIDENT,

    /** The range that the caller showed, for example the window of the Timeline. */
    SHOWN,

    /** The local day of the incident, or today when the sheet opens without an incident. */
    DAY,

    /** The 7 days that end now. */
    WEEK,
}

/** What the report covers: one incident, one day or the last 7 days. */
sealed interface ExportScope {
    /**
     * One incident. The type, verdict, time and SIM are null while the incident is not known.
     */
    data class OneIncident(
        val id: Long,
        val type: IncidentType?,
        val startMs: Long?,
        val simIndex: Int?,
        val verdict: Verdict? = null,
    ) : ExportScope

    /** One local day, from [fromMs] to [toMs]. The end is never after now. */
    data class OneDay(val fromMs: Long, val toMs: Long) : ExportScope

    /** The 7 days that end now. */
    data class LastWeek(val fromMs: Long, val toMs: Long) : ExportScope

    /** The range that the caller showed, from [fromMs] to [toMs]. */
    data class Shown(val fromMs: Long, val toMs: Long) : ExportScope
}

/** The ranges the sheet offers for an incident (or none) and a caller range (or none), in order. */
internal fun offeredRanges(hasIncident: Boolean, hasShown: Boolean): List<ExportRange> = buildList {
    if (hasIncident) add(ExportRange.INCIDENT)
    if (hasShown) add(ExportRange.SHOWN)
    add(ExportRange.DAY)
    add(ExportRange.WEEK)
}

/**
 * Why the evidence pack (a pcap of the radio messages) is not offered on this phone. Only a phone
 * of data-source tier T2 has plain radio and network messages in its modem log.
 */
enum class PcapBlock {
    /** The modem log holds the radio messages encrypted (tiers T1 and T3). */
    ENCRYPTED_LOGS,

    /** The phone gives no modem log: no root or no diagnostic port (tiers T4 and T5). */
    NO_MODEM_LOG,

    /** The capability check has not given a tier yet. */
    TIER_UNKNOWN,
    ;

    companion object {
        /** The block for [tier], or null when the tier can make a pcap. */
        fun of(tier: Tier?): PcapBlock? = when (tier) {
            Tier.T2 -> null
            Tier.T1, Tier.T3 -> ENCRYPTED_LOGS
            Tier.T4, Tier.T5 -> NO_MODEM_LOG
            null -> TIER_UNKNOWN
        }
    }
}

/** The progress of "Share". */
sealed interface ShareState {
    /** Nothing started. */
    data object Idle : ShareState

    /** NightJar builds the file. */
    data object Building : ShareState

    /** The file is ready: the screen opens the Android share sheet once, then calls back. */
    data class Ready(val location: String, val bytes: Long) : ShareState

    /** The share sheet opened. */
    data class Shared(val bytes: Long) : ShareState

    /** Nothing to export in the scope. */
    data object Empty : ShareState

    /** The exporter refused, failed, or the share sheet could not open. */
    data class Failed(val reason: String?) : ShareState

    /** No exporter on this build. */
    data object Unavailable : ShareState
}

/**
 * The state of the export sheet.
 *
 * @property estimate the size of the file before it is made, or null while it is not known.
 * @property pcapBlock why the evidence pack is not offered, or null when it is. [format] is never
 *   the evidence pack while this is set.
 * @property recent the newest earlier exports with the state of their files. Empty while not known.
 * @property ranges the ranges the sheet offers, in order. Empty hides the range control.
 * @property range the range in use. It is one of [ranges] when [ranges] is not empty.
 * @property progress the step of the file in progress, or the end of the save into Documents. Null
 *   when the build has no progress source or no file was made yet.
 */
data class ExportUiState(
    val scope: ExportScope,
    val format: ExportFormat,
    val maskIdentifiers: Boolean,
    val includeLocation: Boolean,
    val share: ShareState,
    val estimate: ExportSizeEstimate? = null,
    val pcapBlock: PcapBlock? = null,
    val recent: List<RecentExport> = emptyList(),
    val ranges: List<ExportRange> = emptyList(),
    val range: ExportRange = ExportRange.WEEK,
    val progress: ExportProgress? = null,
) {
    /** The size of the last built file, when known. */
    val bytes: Long?
        get() = when (val s = share) {
            is ShareState.Ready -> s.bytes
            is ShareState.Shared -> s.bytes
            else -> null
        }
}

/**
 * The export sheet: format, masking and location choices, a size estimate, and "Share", which asks
 * the exporter to make the file of the chosen format ([ExportFormatIds]) and then opens the
 * Android share sheet. The file leaves the phone only through that share sheet.
 *
 * The evidence pack is offered only when the data-source tier of the capability registry can make
 * a pcap ([PcapBlock]). Without a registry in the build, every format is offered.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ExportViewModel @Inject constructor(
    private val sources: IncidentSources,
    exporter: Optional<Exporter>,
    private val clock: IncidentClock,
    estimator: Optional<ExportSizeEstimator> = Optional.empty(),
    registry: Optional<CapabilityRegistry> = Optional.empty(),
    recentExports: Optional<RecentExports> = Optional.empty(),
    progressSource: Optional<ExportProgressSource> = Optional.empty(),
) : ViewModel() {
    private val progressFlow: Flow<ExportProgress?> = progressSource.orElse(null)?.progress ?: flowOf(null)
    private val exporter = exporter.orElse(null)
    private val recentSource = recentExports.orElse(null)
    private val recent = MutableStateFlow<List<RecentExport>>(emptyList())
    private val estimator = estimator.orElse(null)
    private val incidentId = MutableStateFlow<Long?>(null)
    private val shown = MutableStateFlow<Route.ExportRange?>(null)
    private val opened = MutableStateFlow(false)
    private val chosenFormat = MutableStateFlow(ExportFormat.Summary)

    /** Why the evidence pack is off now, or null. No registry in the build: never off. */
    private val pcapBlock: StateFlow<PcapBlock?> = registry.orElse(null)?.let { source ->
        source.tier.map { PcapBlock.of(it) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), PcapBlock.of(source.tier.value))
    } ?: MutableStateFlow(null)

    /** The format in use: the chosen one, or the summary when the evidence pack is off. */
    private val format = combine(chosenFormat, pcapBlock) { chosen, block -> effectiveFormat(chosen, block) }
        .distinctUntilChanged()
    private val mask = MutableStateFlow(true)
    private val location = MutableStateFlow(false)
    private val share = MutableStateFlow(if (this.exporter == null) ShareState.Unavailable else ShareState.Idle)

    /** The build in progress, or null. Main thread only. */
    private var build: Job? = null

    /** The number of the newest build, so an older build that ends late never sets the state. Main thread only. */
    private var buildSeq = 0L

    private val chosenRange = MutableStateFlow<ExportRange?>(null)

    /** The ranges on offer: the incident and the caller range when there are ones, then the day and the week. */
    private val ranges = combine(incidentId, shown) { id, span -> offeredRanges(id != null, span != null) }

    /**
     * The range in use: the chosen one while it is on offer, else the incident, else the caller
     * range, else the week.
     */
    private val range = combine(incidentId, shown, chosenRange) { id, span, chosen ->
        when {
            chosen != null && chosen in offeredRanges(id != null, span != null) -> chosen
            id != null -> ExportRange.INCIDENT
            span != null -> ExportRange.SHOWN
            else -> ExportRange.WEEK
        }
    }.distinctUntilChanged()

    private data class ScopeKey(val id: Long?, val span: Route.ExportRange?, val open: Boolean, val range: ExportRange)

    private val scope = combine(incidentId, shown, opened, range) { id, span, isOpen, r -> ScopeKey(id, span, isOpen, r) }
        .flatMapLatest { (id, span, isOpen, r) ->
            when {
                !isOpen -> flowOf(null)
                r == ExportRange.WEEK -> flowOf(weekScope())
                r == ExportRange.SHOWN && span != null -> flowOf(ExportScope.Shown(span.fromMs, span.toMs))
                id == null -> flowOf(dayScope(clock.nowMillis()))
                else -> {
                    val reader = sources.incidents
                    val unknown = ExportScope.OneIncident(id, null, null, null)
                    val fallback = if (r == ExportRange.INCIDENT) unknown else dayScope(clock.nowMillis())
                    if (reader == null) {
                        flowOf(fallback)
                    } else {
                        reader.incident(IncidentId(id))
                            .map { incident ->
                                when (r) {
                                    ExportRange.INCIDENT -> incident.toScope(id)
                                    else -> dayScope(incident?.startEpochMs ?: clock.nowMillis())
                                }
                            }
                            .catch { emit(fallback) }
                    }
                }
            }
        }

    private fun weekScope(): ExportScope.LastWeek {
        val now = clock.nowMillis()
        return ExportScope.LastWeek((now - WEEK_MS).coerceAtLeast(0L), now)
    }

    /** The local day of [atMs], from midnight to midnight, and never after now. */
    private fun dayScope(atMs: Long): ExportScope.OneDay {
        val zone = clock.zone()
        val day = Instant.ofEpochMilli(atMs).atZone(zone).toLocalDate()
        val from = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val to = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        return ExportScope.OneDay(from, minOf(to, clock.nowMillis()).coerceAtLeast(from))
    }

    private data class Choices(
        val format: ExportFormat,
        val mask: Boolean,
        val location: Boolean,
        val block: PcapBlock?,
    )

    private data class EstimateKey(
        val scope: ExportScope?,
        val format: ExportFormat,
        val mask: Boolean,
        val location: Boolean,
    )

    private val choices = combine(format, mask, location, pcapBlock) { f, m, l, b -> Choices(f, m, l, b) }

    /**
     * The size estimate of the chosen file. A new scope, format or mask choice starts a new
     * estimate and drops the old one. An estimate that fails is not known.
     */
    private val estimate = combine(scope, format, mask, location) { s, f, m, l -> EstimateKey(s, f, m, l) }
        .distinctUntilChanged()
        .mapLatest { (s, f, m, l) ->
            val source = this.estimator
            if (s == null || source == null) {
                null
            } else {
                try {
                    source.estimate(requestOf(s, f, m, l))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }
        }
        .onStart { emit(null) }

    /** The one state of the sheet, or null before [open]. */
    val uiState: StateFlow<ExportUiState?> =
        combine(combine(scope, choices, share, estimate, recent) { s, c, sh, e, r ->
            s?.let { ExportUiState(it, c.format, c.mask, c.location, sh, e, c.block, r) }
        }, ranges, range, progressFlow) { base, offered, current, step ->
            base?.copy(ranges = offered, range = current, progress = step)
        }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    /**
     * Opens the sheet for an incident, or with the range [span] that the caller showed, or for the
     * last 7 days when both are null. The incident comes first in the range control when both are set.
     */
    fun open(id: Long?, span: Route.ExportRange? = null) {
        if (incidentId.value != id || shown.value != span) chosenRange.value = null
        incidentId.value = id
        shown.value = span
        opened.value = true
        refreshRecent()
    }

    /** Chooses what the file covers. A range that is not on offer is ignored. A new choice drops a built file. */
    fun selectRange(value: ExportRange) {
        if (value !in offeredRanges(incidentId.value != null, shown.value != null)) return
        chosenRange.value = value
        resetBuilt()
    }

    /**
     * Reads the recent exports again, for example after a share: a file can be removed at any time
     * (the export folder keeps files for 24 hours). A read that fails keeps the old list.
     */
    fun refreshRecent() {
        val source = recentSource ?: return
        viewModelScope.launch {
            try {
                recent.value = source.recent(RECENT_LIMIT)
            } catch (e: CancellationException) {
                throw e
            } catch (ignored: Exception) {
                // The list stays as it was.
            }
        }
    }

    /** Chooses a format. A new choice drops a built file. The evidence pack is ignored while it is off. */
    fun selectFormat(value: ExportFormat) {
        if (effectiveFormat(value, pcapBlock.value) != value) return
        chosenFormat.value = value
        resetBuilt()
    }

    /** Hides or shows the SIM ID and phone ID. A new choice drops a built file. */
    fun setMask(on: Boolean) {
        mask.value = on
        resetBuilt()
    }

    /**
     * Adds or leaves out the location of the incident: its stored position fixes and learned place.
     * It is off by default. A new choice drops a built file.
     */
    fun setLocation(on: Boolean) {
        location.value = on
        resetBuilt()
    }

    /**
     * Builds the file. The screen shares it when the state is [ShareState.Ready].
     *
     * The build uses the choices of this moment. A format or mask change during the build cancels
     * it (see [resetBuilt]), and a result whose choices no longer match is dropped, so the screen
     * never shares a file that the user did not choose (for example an unmasked file after the
     * user turned the mask on).
     */
    fun share() {
        val export = exporter ?: return
        val current = uiState.value ?: return
        if (share.value == ShareState.Building) return
        val frozenFormat = current.format
        val frozenMask = current.maskIdentifiers
        val frozenLocation = current.includeLocation
        share.value = ShareState.Building
        val seq = ++buildSeq
        build = viewModelScope.launch {
            var settled = false
            try {
                val outcome = try {
                    when (val result = export.export(requestOf(current.scope, frozenFormat, frozenMask, frozenLocation))) {
                        is ExportResult.Written -> ShareState.Ready(result.location, result.bytes)
                        ExportResult.Empty -> ShareState.Empty
                        is ExportResult.Refused -> ShareState.Failed(result.detail)
                        is ExportResult.Failed -> ShareState.Failed(result.error)
                    }
                } catch (e: CancellationException) {
                    // Only a cancel of this build (a new choice, or the sheet closing) ends it quietly.
                    // A cancellation thrown from below while this build still runs is a failed export.
                    ensureActive()
                    ShareState.Failed(e.message)
                } catch (e: Exception) {
                    ShareState.Failed(e.message)
                }
                // An exporter can finish after a cancel. A cancelled build never sets the state.
                ensureActive()
                val formatNow = effectiveFormat(chosenFormat.value, pcapBlock.value)
                share.value = if (formatNow == frozenFormat && mask.value == frozenMask && location.value == frozenLocation) outcome else ShareState.Idle
                settled = true
                refreshRecent()
            } finally {
                // Every way out of the newest build leaves Building, including an Error and a cancel.
                if (!settled && seq == buildSeq && share.value == ShareState.Building) {
                    share.value = if (isActive) ShareState.Failed(null) else ShareState.Idle
                }
            }
        }
    }

    /** The screen opened the share sheet, or could not. */
    fun onShareSheet(opened: Boolean) {
        val ready = share.value as? ShareState.Ready ?: return
        share.value = if (opened) ShareState.Shared(ready.bytes) else ShareState.Failed(null)
    }

    private fun resetBuilt() {
        if (share.value == ShareState.Building) {
            // The file in progress has the old choices: stop it and drop its result.
            build?.cancel()
            build = null
            share.value = ShareState.Idle
            return
        }
        if (share.value is ShareState.Ready || share.value is ShareState.Shared || share.value is ShareState.Failed ||
            share.value == ShareState.Empty
        ) {
            share.value = ShareState.Idle
        }
    }

    /**
     * The request of [scope] in [format]. Only the evidence pack needs the raw modem log: the pcap
     * is made from it. The summary and the full log are made from the records.
     */
    private fun requestOf(scope: ExportScope, format: ExportFormat, mask: Boolean, withLocation: Boolean): ExportRequest {
        val now = clock.nowMillis()
        val raw = format == ExportFormat.EvidencePack
        val formatId = ExportFormatIds.of(format)
        return when (scope) {
            is ExportScope.OneIncident -> ExportRequest(
                fromMs = ((scope.startMs ?: now) - INCIDENT_MARGIN_MS).coerceAtLeast(0L),
                toMs = now,
                incidentIds = setOf(IncidentId(scope.id)),
                includeRaw = raw,
                redact = mask,
                includeLocation = withLocation,
                formatId = formatId,
            )
            is ExportScope.OneDay -> ExportRequest(
                fromMs = scope.fromMs,
                toMs = scope.toMs,
                includeRaw = raw,
                redact = mask,
                includeLocation = withLocation,
                formatId = formatId,
            )
            is ExportScope.LastWeek -> ExportRequest(
                fromMs = scope.fromMs,
                toMs = scope.toMs,
                includeRaw = raw,
                redact = mask,
                includeLocation = withLocation,
                formatId = formatId,
            )
            is ExportScope.Shown -> ExportRequest(
                fromMs = scope.fromMs,
                toMs = scope.toMs,
                includeRaw = raw,
                redact = mask,
                includeLocation = withLocation,
                formatId = formatId,
            )
        }
    }

    private companion object {
        fun effectiveFormat(chosen: ExportFormat, block: PcapBlock?): ExportFormat =
            if (block != null && chosen == ExportFormat.EvidencePack) ExportFormat.Summary else chosen

        const val STOP_TIMEOUT_MS = 5_000L
        const val RECENT_LIMIT = 5
        const val WEEK_MS = 7L * 86_400_000L
        const val INCIDENT_MARGIN_MS = 10L * 60_000L
    }
}

private fun Incident?.toScope(id: Long): ExportScope.OneIncident = if (this == null) {
    ExportScope.OneIncident(id, null, null, null)
} else {
    ExportScope.OneIncident(id, type, startEpochMs, sims.firstOrNull { !it.isDevice }?.index, verdict)
}

/** The exporter and the size estimator are optional until the app binds them. */
@Module
@InstallIn(SingletonComponent::class)
abstract class ExportModule {
    @BindsOptionalOf
    abstract fun exporter(): Exporter

    @BindsOptionalOf
    abstract fun sizeEstimator(): ExportSizeEstimator

    @BindsOptionalOf
    abstract fun capabilityRegistry(): CapabilityRegistry

    @BindsOptionalOf
    abstract fun recentExports(): RecentExports

    @BindsOptionalOf
    abstract fun progressSource(): ExportProgressSource
}
