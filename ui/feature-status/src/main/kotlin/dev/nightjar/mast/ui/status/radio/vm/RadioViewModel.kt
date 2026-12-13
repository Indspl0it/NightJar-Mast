package dev.nightjar.mast.ui.status.radio.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.HealthStatus
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.core.api.read.RadioLiveFeed
import dev.nightjar.mast.core.api.read.SignalSteps
import dev.nightjar.mast.core.api.read.SimServices
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.TimelineEventKind
import dev.nightjar.mast.core.api.read.TimelineReader
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.status.vm.LaneSegment
import dev.nightjar.mast.ui.status.vm.StatusModemLogsSource
import dev.nightjar.mast.ui.status.vm.StatusRules
import dev.nightjar.mast.ui.status.vm.WeekMark
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Optional
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn

/** The SIM detail screen of one SIM. */
sealed interface RadioUiState {
    /** The first values are not in yet. */
    data object Loading : RadioUiState

    /** This build has no live radio source. */
    data class Unavailable(val simNumber: Int) : RadioUiState

    /** The source has no data for this SIM, for example an empty slot. */
    data class NoSim(val simNumber: Int) : RadioUiState

    /** The live source failed (for example the modem link dropped). It says nothing about the SIM. */
    data class NoData(val simNumber: Int) : RadioUiState

    /** Live values. */
    data class Live(val radio: RadioModel) : RadioUiState
}

/** The serving cell as the header facts show it. [quality] runs from 0 (poor) to 1 (good). */
data class TowerLine(
    val cellKey: String?,
    val name: String?,
    val state: TowerState?,
    val encrypted: Boolean?,
    val quality: Float?,
)

/** The grouped rows of the serving cell. A null value is not shown. */
data class ServingCell(
    val plmn: String?,
    val cellId: Long?,
    val pci: Int?,
    val tac: Long?,
    val band: String?,
)

/**
 * The last 60 minutes of signal, one value per minute. Each list has [MINUTES] entries. A minute with
 * no service or no monitoring is null. [cellChanges] holds the minute indexes where the serving cell changed.
 */
data class SignalMinutes(
    val startMs: Long,
    val endMs: Long,
    val rsrp: List<Int?>,
    val rsrq: List<Int?>,
    val sinr: List<Int?>,
    val networks: List<ChartNetworkType?>,
    val cellChanges: List<Int>,
) {
    val hasData: Boolean get() = rsrp.any { it != null } || rsrq.any { it != null } || sinr.any { it != null }

    companion object {
        const val MINUTES: Int = 60
    }
}

/**
 * One component carrier. [bandwidthMhz] is null when the modem does not report it: a framework
 * value of 0 counts as not reported.
 */
data class CarrierLine(
    val netType: ChartNetworkType?,
    val band: String,
    val bandwidthMhz: Int?,
    val primary: Boolean = false,
)

/** One neighbour cell. */
data class NeighbourLine(val name: String, val band: String, val netType: ChartNetworkType?, val dbm: Int?)

/** The distance to the cell. It comes from the timing advance, which 5G does not give. */
data class DistanceLine(val ta: Int?, val metres: Int?, val notMeasuredOn5G: Boolean)

/** The network ladder of today for this SIM. */
data class LadderLine(
    val date: LocalDate,
    val zone: ZoneId,
    val nowMs: Long,
    val spans: List<LaneSegment>,
    val incidents: List<WeekMark>,
    val cellChanges: List<Long>,
    val nightJarChanges: List<Long>,
)

/** Everything the SIM detail draws. */
data class RadioModel(
    val simNumber: Int,
    val carrier: String?,
    val netType: ChartNetworkType?,
    val stale: Boolean,
    val tower: TowerLine,
    val serving: ServingCell,
    val history: SignalMinutes,
    val rsrp: Double?,
    val rsrq: Double?,
    val sinr: Double?,
    val distance: DistanceLine,
    val carriers: List<CarrierLine>,
    val neighbours: List<NeighbourLine>?,
    val identifiers: List<Pair<IdentifierKind, String>>,
    val today: LadderLine? = null,
    /** What the carrier could change remotely on this SIM. Null when the app has no value for this SIM. */
    val services: SimServices? = null,
    /** True when the modem logs of this phone are encrypted: an unseen cipher reads "Modem logs encrypted". */
    val modemLogsEncrypted: Boolean = false,
    /**
     * The number of neighbour cells that the last cell report of the serving cell listed, at least the
     * size of [neighbours]. Null when the report gives no count.
     */
    val neighbourCount: Int? = null,
)

enum class IdentifierKind { CELL_KEY, ARFCN, PCI, TAC, RSRP, TA }

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class RadioViewModel internal constructor(
    private val feed: RadioLiveFeed?,
    private val neighboursProven: Boolean,
    private val clock: () -> Long,
    private val neighbourCapability: Flow<Boolean> = flowOf(false),
    private val staleTick: Flow<Unit> = emptyFlow(),
    private val timeline: TimelineReader? = null,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val health: HealthFeed? = null,
    private val modemLogs: StatusModemLogsSource? = null,
) : ViewModel() {
    @Inject
    constructor(
        feed: Optional<RadioLiveFeed>,
        registry: Optional<CapabilityRegistry>,
        timeline: Optional<TimelineReader>,
        health: Optional<HealthFeed>,
        modemLogs: Optional<StatusModemLogsSource>,
    ) : this(
        feed = feed.orElse(null),
        neighboursProven = false,
        clock = System::currentTimeMillis,
        neighbourCapability = registry.map { neighbourCapabilityOf(it) }.orElse(flowOf(false)),
        staleTick = statusTick(),
        timeline = timeline.orElse(null),
        health = health.orElse(null),
        modemLogs = modemLogs.orElse(null),
    )

    private val sim = MutableStateFlow<SimSlot?>(null)

    val uiState: StateFlow<RadioUiState> = sim.filterNotNull().flatMapLatest { slot -> stateFor(slot) }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
        initialValue = RadioUiState.Loading,
    )

    fun show(simSlot: Int) {
        sim.value = SimSlot(simSlot.coerceAtLeast(0))
    }

    private fun slid(window: TimeSpan): TimeSpan {
        val end = maxOf(window.endMs, clock())
        return TimeSpan(maxOf(0L, end - (window.endMs - window.startMs)), end)
    }

    private fun stateFor(slot: SimSlot): Flow<RadioUiState> {
        val number = slot.index + 1
        val source = feed ?: return flowOf(RadioUiState.Unavailable(number))
        val now = clock()
        val window = TimeSpan(maxOf(0L, now - WINDOW_MS), maxOf(0L, now))
        val live: Flow<Any?> = source.live(slot).map<RadioLive, Any?> { it }.catch { e ->
            if (e is CancellationException) throw e
            emit(FAILED)
        }
        val history: Flow<SignalSteps> = source.signalSteps(slot, window).catch { e ->
            if (e is CancellationException) throw e
            emit(SignalSteps())
        }.onStart { emit(SignalSteps()) }
        val capability = neighbourCapability.catch { e ->
            if (e is CancellationException) throw e
            emit(false)
        }.onStart { emit(false) }
        val zoneId = zone()
        val date = LocalDate.ofInstant(Instant.ofEpochMilli(now), zoneId)
        val day: Flow<TimelineDay?> = timeline?.day(date)
            ?.map<TimelineDay, TimelineDay?> { it }
            ?.catch { e ->
                if (e is CancellationException) throw e
                emit(null)
            }
            ?.onStart { emit(null) }
            ?: flowOf(null)
        // The SIM services of this SIM. A failed or missing feed reads as no value, never as a fault.
        val services: Flow<SimServices?> = health?.health()
            ?.map<HealthStatus, SimServices?> { status -> status.simServices.firstOrNull { it.sim == slot } }
            ?.catch { e ->
                if (e is CancellationException) throw e
                emit(null)
            }
            ?.onStart { emit(null) }
            ?: flowOf(null)
        val built = combine(live, history, capability, day, services) { value, steps, capable, today, sims ->
            when {
                value === FAILED -> Built(RadioUiState.NoData(number), 0L)
                value !is RadioLive || (value.serving == null && steps.isEmpty) ->
                    Built(RadioUiState.NoSim(number), 0L)
                else -> {
                    // A cell report with a neighbour count shows that the phone gives neighbour cells, also when it lists 0.
                    val proven = neighboursProven || capable || value.neighbours.isNotEmpty() || value.neighbourCount != null
                    val at = clock()
                    Built(
                        RadioUiState.Live(
                            RadioRules.model(value, steps.samples, slid(window), proven, today, zoneId, at, steps.before, steps.gaps)
                                .copy(services = sims),
                        ),
                        value.updatedMs,
                    )
                }
            }
        }
        val tick = staleTick.onStart { emit(Unit) }
        // The modem log state. A failed or missing source reads as not encrypted, never as a fault.
        val logsEncrypted: Flow<Boolean> = (modemLogs?.encrypted() ?: flowOf(false))
            .catch { e ->
                if (e is CancellationException) throw e
                emit(false)
            }
            .onStart { emit(false) }
            .distinctUntilChanged()
        return combine(built, tick, logsEncrypted) { item, _, encryptedLogs ->
            val state = item.state
            if (state is RadioUiState.Live) {
                val stale = state.radio.stale || clock() - item.updatedMs > STALE_AFTER_MS
                if (stale == state.radio.stale && encryptedLogs == state.radio.modemLogsEncrypted) {
                    state
                } else {
                    RadioUiState.Live(state.radio.copy(stale = stale, modemLogsEncrypted = encryptedLogs))
                }
            } else {
                state
            }
        }
    }

    private class Built(val state: RadioUiState, val updatedMs: Long)

    internal companion object {
        val NEIGHBOUR_CELLS: CapabilityId = CapabilityId("obs.cell.neighbours")

        /** True while the capability for neighbour cells is available or degraded. */
        fun neighbourCapabilityOf(registry: CapabilityRegistry): Flow<Boolean> = registry.availability
            .map { all ->
                val status = all[NEIGHBOUR_CELLS]?.status
                status == AvailabilityStatus.AVAILABLE || status == AvailabilityStatus.DEGRADED
            }
            .distinctUntilChanged()

        val FAILED = Any()
        const val STALE_AFTER_MS = 120_000L

        /** The 1 s status tick while the screen is open (an accepted timer). It marks old data as stale. */
        fun statusTick(): Flow<Unit> = flow {
            while (true) {
                delay(TICK_MS)
                emit(Unit)
            }
        }

        private const val TICK_MS = 1_000L
        const val STOP_TIMEOUT_MS = 5_000L
        const val WINDOW_MS = 60L * 60 * 1000
    }
}

@Module
@InstallIn(SingletonComponent::class)
interface RadioCapabilityInputs {
    @BindsOptionalOf
    fun capabilityRegistry(): CapabilityRegistry

    @BindsOptionalOf
    fun healthFeed(): HealthFeed

    @BindsOptionalOf
    fun statusModemLogsSource(): StatusModemLogsSource
}

/** The pure rules of the SIM detail. */
object RadioRules {
    @Suppress("LongParameterList")
    fun model(
        live: RadioLive,
        history: List<CellSample>,
        window: TimeSpan,
        neighboursProven: Boolean,
        day: TimelineDay? = null,
        zone: ZoneId = ZoneId.of("UTC"),
        nowMs: Long = window.endMs,
        before: CellSample? = null,
        gaps: List<TimeSpan> = emptyList(),
    ): RadioModel {
        val serving = live.serving
        val netType = StatusRules.chartType(serving?.netType)
        val samples = history.filter { it.tsMs in window }.sortedBy { it.tsMs }
        val key = live.tower?.cellKey ?: serving?.cellKey
        return RadioModel(
            simNumber = live.sim.index + 1,
            carrier = live.carrierName?.takeIf { it.isNotBlank() },
            netType = netType,
            stale = live.stale,
            tower = TowerLine(
                cellKey = key,
                name = live.tower?.placeName ?: live.tower?.localityName,
                state = live.tower?.state,
                encrypted = live.encrypted,
                quality = quality(serving?.rsrp),
            ),
            serving = servingCell(key, serving),
            history = minutes(samples, window, before, gaps),
            rsrp = serving?.rsrp?.takeIf { it.isFinite() },
            rsrq = serving?.rsrq?.takeIf { it.isFinite() },
            sinr = serving?.sinr?.takeIf { it.isFinite() },
            distance = distance(netType, serving?.ta),
            carriers = live.carriers.map { carrier ->
                CarrierLine(
                    netType = StatusRules.chartType(carrier.netType),
                    band = carrier.band?.takeIf { it.isNotBlank() } ?: carrier.arfcn?.toString().orEmpty(),
                    bandwidthMhz = carrier.bandwidthKhz
                        ?.takeIf { it > 0 }
                        ?.let { (it + KHZ_PER_MHZ / 2) / KHZ_PER_MHZ },
                    primary = carrier.primary,
                )
            },
            neighbours = if (neighboursProven) {
                live.neighbours.map { cell ->
                    NeighbourLine(
                        name = cell.tower?.placeName ?: cell.pci?.let { "PCI $it" }.orEmpty(),
                        band = cell.band.orEmpty(),
                        netType = StatusRules.chartType(cell.netType),
                        dbm = cell.rsrp?.takeIf { it.isFinite() }?.toInt(),
                    )
                }
            } else {
                null
            },
            identifiers = identifiers(serving),
            today = day?.let { ladder(it, live.sim, zone, nowMs) },
            neighbourCount = live.neighbourCount?.let { maxOf(it, live.neighbours.size) }.takeIf { neighboursProven },
        )
    }

    /** The PLMN, cell ID, PCI, TAC and band of the serving cell. Values the phone does not give are null. */
    private fun servingCell(key: String?, serving: CellSample?): ServingCell {
        val proto = key?.takeIf { CellKeys.isValid(it) }?.let { CellKeys.toProto(it) }
        val plmn = proto?.takeIf { it.mcc.isNotBlank() && it.mnc.isNotBlank() }?.let { "${it.mcc}-${it.mnc}" }
        return ServingCell(
            plmn = plmn,
            cellId = proto?.cell_id?.takeIf { it > 0L },
            pci = serving?.pci ?: proto?.pci?.takeIf { it > 0 },
            tac = serving?.tac ?: proto?.tac_or_lac?.toLong()?.takeIf { it > 0L },
            band = serving?.band?.takeIf { it.isNotBlank() },
        )
    }

    /**
     * One value per minute for the 60 minutes of [window]. A minute holds the mean of its samples and the
     * network type of its last sample. A cell change is marked at the minute of the first sample of the new
     * cell.
     *
     * A sample holds until the next one: the phone reports the signal only when it changes, and not while
     * the screen is off. Thus a minute with no sample holds the sample that was current at its start
     * ([before] for the first minutes). Only a minute in or after a gap of [gaps] (no service, monitoring
     * off) has no value.
     */
    internal fun minutes(
        samples: List<CellSample>,
        window: TimeSpan,
        before: CellSample? = null,
        gaps: List<TimeSpan> = emptyList(),
    ): SignalMinutes {
        val count = SignalMinutes.MINUTES
        val start = window.endMs - count * MINUTE_MS
        // Of the time before the hour only [before] holds into it.
        val steps = SignalSteps(samples.filter { it.tsMs >= start }, before, gaps)
        val read = List(count) { mutableListOf<CellSample>() }
        for (sample in samples) {
            val index = ((sample.tsMs - start) / MINUTE_MS).toInt()
            if (index in 0 until count && sample.tsMs >= start) read[index] += sample
        }
        val buckets: List<List<CellSample>> = read.mapIndexed { index, bucket ->
            if (bucket.isNotEmpty()) bucket else listOfNotNull(steps.heldAt(start + index * MINUTE_MS))
        }
        fun mean(pick: (CellSample) -> Double?): List<Int?> = buckets.map { bucket ->
            val values = bucket.mapNotNull { pick(it)?.takeIf { value -> value.isFinite() } }
            values.takeIf { it.isNotEmpty() }?.average()?.let { Math.round(it).toInt() }
        }
        val changes = ArrayList<Int>()
        var lastKey: String? = steps.heldAt(start - 1)?.cellKey
        buckets.forEachIndexed { index, bucket ->
            for (sample in bucket) {
                val key = sample.cellKey ?: continue
                if (lastKey != null && lastKey != key && changes.lastOrNull() != index) changes += index
                lastKey = key
            }
        }
        return SignalMinutes(
            startMs = start,
            endMs = window.endMs,
            rsrp = mean { it.rsrp },
            rsrq = mean { it.rsrq },
            sinr = mean { it.sinr },
            networks = buckets.map { bucket -> bucket.lastOrNull()?.let { StatusRules.chartType(it.netType) } },
            cellChanges = changes,
        )
    }

    private fun ladder(day: TimelineDay, sim: SimSlot, zone: ZoneId, nowMs: Long): LadderLine {
        val track = day.tracks.firstOrNull { it.sim == sim }
        val mine = day.events.filter { it.sim == sim || it.sim.isDevice }
        return LadderLine(
            date = day.day,
            zone = zone,
            nowMs = nowMs,
            spans = track?.segments.orEmpty().map {
                LaneSegment(it.span.startMs, it.span.endMs, StatusRules.chartType(it.netType))
            },
            incidents = mine
                .filter { it.kind == TimelineEventKind.INCIDENT && it.verdict != null && it.verdict != Verdict.INFO }
                .mapNotNull { event -> event.verdict?.let { WeekMark(event.atMs, it) } },
            cellChanges = mine.filter { it.kind == TimelineEventKind.TOWER_CHANGE }.map { it.atMs },
            nightJarChanges = mine.filter { it.kind == TimelineEventKind.NIGHTJAR_CHANGE }.map { it.atMs },
        )
    }

    fun quality(rsrp: Double?): Float? {
        val value = rsrp?.takeIf { it.isFinite() } ?: return null
        return ((value - RSRP_POOR) / (RSRP_GOOD - RSRP_POOR)).toFloat().coerceIn(0f, 1f)
    }

    fun distance(netType: ChartNetworkType?, ta: Int?): DistanceLine {
        if (netType == ChartNetworkType.FiveG) return DistanceLine(ta = null, metres = null, notMeasuredOn5G = true)
        val step = when (netType) {
            ChartNetworkType.FourG -> LTE_TA_METRES
            ChartNetworkType.TwoG -> GSM_TA_METRES
            else -> null
        }
        val valid = ta?.takeIf { it >= 0 }
        val metres = if (valid != null && step != null) valid * step else null
        return DistanceLine(ta = valid, metres = metres, notMeasuredOn5G = false)
    }

    private fun identifiers(serving: CellSample?): List<Pair<IdentifierKind, String>> {
        if (serving == null) return emptyList()
        return listOfNotNull(
            serving.cellKey?.let { IdentifierKind.CELL_KEY to it },
            serving.arfcn?.let { arfcn ->
                IdentifierKind.ARFCN to (serving.band?.let { "$arfcn ($it)" } ?: arfcn.toString())
            },
            serving.pci?.let { IdentifierKind.PCI to it.toString() },
            serving.tac?.let { IdentifierKind.TAC to it.toString() },
            serving.rsrp?.takeIf { it.isFinite() }?.let { IdentifierKind.RSRP to Math.round(it).toString() },
            serving.ta?.let { IdentifierKind.TA to it.toString() },
        )
    }

    private const val RSRP_POOR = -125.0
    private const val RSRP_GOOD = -75.0
    private const val KHZ_PER_MHZ = 1_000
    private const val LTE_TA_METRES = 78
    private const val GSM_TA_METRES = 550
    private const val MINUTE_MS = 60_000L
}
