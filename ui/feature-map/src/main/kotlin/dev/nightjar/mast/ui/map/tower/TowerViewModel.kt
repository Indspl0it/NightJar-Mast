package dev.nightjar.mast.ui.map.tower

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.CheckResult
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.PositionSource
import dev.nightjar.mast.core.api.read.RadioLiveFeed
import dev.nightjar.mast.core.api.read.TowerDetail
import dev.nightjar.mast.core.api.read.TowerReader
import dev.nightjar.mast.core.api.read.TowerTrust
import dev.nightjar.mast.core.api.read.TrustCheckKind
import dev.nightjar.mast.core.api.read.VerdictFeed
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.map.vm.MapClock
import java.util.Locale
import java.util.Optional
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nightjar.contract.v1.NetType

/**
 * Stores and removes the user trust choice for one tower. The choice is one of trusted or
 * untrusted. A new choice replaces the old one. The app binds the store.
 */
interface TowerTrustOverrides {
    /** Marks [cellKey] as trusted by the user. Throws when the store cannot save it. */
    suspend fun markTrusted(cellKey: String)

    /** Removes the trusted choice of [cellKey]. Throws when the store cannot save it. */
    suspend fun clearTrusted(cellKey: String)

    /**
     * Marks [cellKey] as untrusted by the user. NightJar then avoids the tower while the mark
     * stays. Throws when the store cannot save it.
     */
    suspend fun markUntrusted(cellKey: String)

    /** Removes the untrusted choice of [cellKey]. The avoidance ends. Throws when the store cannot save it. */
    suspend fun clearUntrusted(cellKey: String)
}

/** The trust check stages in the order the screen shows them. */
val TRUST_ORDER: List<TrustCheckKind> = listOf(
    TrustCheckKind.SEEN_BEFORE,
    TrustCheckKind.DISTANCE,
    TrustCheckKind.BAND,
    TrustCheckKind.NEIGHBOURS,
    TrustCheckKind.ENCRYPTION,
)

/**
 * One trust check row.
 *
 * @property notMeasuredOn5g true when the distance check is not measured because 5G has no timing
 *   advance: the row reads "Not measured on 5G".
 */
@Immutable
data class TrustRow(val kind: TrustCheckKind, val result: CheckResult, val notMeasuredOn5g: Boolean = false)

/** One use of the tower. */
@Immutable
data class TowerUseItem(val simIndex: Int, val startMs: Long, val endMs: Long, val netType: NetType)

/**
 * The identifiers of the tower, from its cell key and its record. A null field is not known.
 *
 * @property timingAdvanceMetres the distance the timing advance gives, or null.
 */
@Immutable
data class TowerIdentifiers(
    val netType: NetType,
    val plmn: String?,
    val area: Long?,
    val cellId: Long?,
    val arfcn: Int?,
    val pci: Int?,
    val timingAdvanceMetres: Int?,
    val firstSeenMs: Long?,
)

/** The choice that the user made for a tower. */
enum class UserChoice {
    /** The user made no choice. */
    NONE,

    /** The user marked the tower as trusted. */
    TRUSTED,

    /** The user marked the tower as untrusted. NightJar avoids it. */
    UNTRUSTED,
}

/** What happened to the last trust choice change. The choice itself shows in the read-back. */
enum class TrustSave {
    IDLE,
    SAVING,

    /** The last change did not save: the screen says so and allows another try. */
    FAILED,
}

/**
 * The incident that names the cell, as the cell screen lists it.
 *
 * @property endMs The end of the incident, or null while it is still open.
 * @property sims The SIM slot indexes of the incident, in slot order.
 */
@Immutable
data class LinkedIncident(
    val id: Long,
    val type: IncidentType,
    val verdict: Verdict,
    val startMs: Long,
    val endMs: Long?,
    val sims: List<Int>,
)

/** The verdict line of the tower screen. */
enum class TowerVerdict {
    /** The tower is trusted. */
    TRUSTED,

    /** At least one check failed. */
    UNTRUSTED,

    /** The phone saw the tower for the first time, and no check failed. */
    NEW,

    /** No check result, or too little to decide. Neutral. */
    NOT_CHECKED,
}

/** The state of the tower screen. */
sealed interface TowerUiState {
    /** The tower is loading. */
    data object Loading : TowerUiState

    /** No tower source on this build, or the source failed. */
    data object Unavailable : TowerUiState

    /** The key is not a cell key, or this phone never saw the tower. */
    data object NotFound : TowerUiState

    /**
     * One tower and its trust check.
     *
     * @property trusted true only when the tower is trusted. Unknown never shows as trusted.
     * @property userTrusted true when the user marked the tower as trusted. The user can remove the mark.
     * @property userUntrusted true when the user marked the tower as untrusted. NightJar avoids the
     *   tower while the mark stays. The user can remove the mark.
     * @property checks one row per stage, in [TRUST_ORDER]. A missing stage is not measured.
     * @property linkedIncident the most recent linked incident, or null.
     * @property claimedMetres the distance the tower claims, or null.
     * @property measuredMetres the distance the signal timing gives, or null.
     * @property incident the type, verdict and time of [linkedIncident], or null while it loads, when
     *   there is none, or when the incident cannot be read. The row then opens the incident by ID.
     * @property servingSims the SIM slot indexes that use the cell now, from the live serving cell of
     *   each SIM. Empty when no SIM uses it now. Null when this build has no live radio feed: the
     *   screen then falls back to the last sighting.
     */
    data class Ready(
        val cellKey: String,
        val trusted: Boolean,
        val userTrusted: Boolean = false,
        val userUntrusted: Boolean = false,
        val isNew: Boolean,
        val placeName: String?,
        val checks: List<TrustRow>,
        val linkedIncident: Long?,
        val uses: List<TowerUseItem>,
        val claimedMetres: Int?,
        val measuredMetres: Int?,
        val identifiers: TowerIdentifiers,
        val trustSave: TrustSave,
        val nowMs: Long,
        val position: MapPosition? = null,
        val positionSource: PositionSource? = null,
        val band: String? = null,
        val uncertaintyM: Int? = null,
        val lastSeenMs: Long? = null,
        val incident: LinkedIncident? = null,
        val servingSims: List<Int>? = null,
    ) : TowerUiState {
        /** The number of failed stages. */
        val failed: Int
            get() = checks.count { it.result == CheckResult.FAIL }

        /** True when no stage has a result yet. */
        val nothingMeasured: Boolean
            get() = checks.all { it.result == CheckResult.NOT_CHECKED }

        /**
         * The one verdict of the screen. It follows the evidence: only a failed stage gives
         * [TowerVerdict.UNTRUSTED] (or the user's untrusted mark), and a tower with no result at all
         * is [TowerVerdict.NOT_CHECKED].
         */
        val verdict: TowerVerdict
            get() = when {
                trusted -> TowerVerdict.TRUSTED
                userUntrusted || failed > 0 -> TowerVerdict.UNTRUSTED
                nothingMeasured -> TowerVerdict.NOT_CHECKED
                isNew -> TowerVerdict.NEW
                else -> TowerVerdict.NOT_CHECKED
            }

        /** True when the distance stage has a result, so the distance card shows. */
        val distanceMeasured: Boolean
            get() = checks.any { it.kind == TrustCheckKind.DISTANCE && it.result != CheckResult.NOT_CHECKED } &&
                measuredMetres != null && claimedMetres != null

        /** The total time on this tower. */
        val usedMs: Long
            get() = uses.sumOf { (it.endMs - it.startMs).coerceAtLeast(0L) }
    }
}

/**
 * The tower screen: a plain trust check for one tower from this phone's own history.
 *
 * Call [load] with the route cell key.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class TowerViewModel @Inject constructor(
    towerReader: Optional<TowerReader>,
    private val overrides: TowerTrustOverrides,
    private val clock: MapClock,
    incidentReader: Optional<IncidentReader> = Optional.empty(),
    radioFeed: Optional<RadioLiveFeed> = Optional.empty(),
    verdictFeed: Optional<VerdictFeed> = Optional.empty(),
) : ViewModel() {
    private val reader = towerReader.orElse(null)
    private val incidents: IncidentReader? = incidentReader.orElse(null)
    private val radio: RadioLiveFeed? = radioFeed.orElse(null)
    private val verdicts: VerdictFeed? = verdictFeed.orElse(null)
    private val cellKey = MutableStateFlow<String?>(null)
    private val trustSave = MutableStateFlow(TrustSave.IDLE)

    /** The choice that the store accepted, shown until the read-back shows the same choice. */
    private val confirmed = MutableStateFlow<UserChoice?>(null)

    private sealed interface Load {
        data object Loading : Load
        data object Failed : Load
        data class Found(val detail: TowerDetail?) : Load
    }

    private val detail: Flow<Load> = cellKey.filterNotNull().flatMapLatest { key ->
        val source = reader ?: return@flatMapLatest flowOf(Load.Failed)
        if (!CellKeys.isValid(key)) return@flatMapLatest flowOf(Load.Found(null))
        source.tower(key)
            .map<TowerDetail?, Load> { Load.Found(it) }
            .onStart { emit(Load.Loading) }
            .catch { emit(Load.Failed) }
    }.onEach { load ->
        val want = confirmed.value
        if (want != null && load is Load.Found && load.detail != null && TowerTrustJson.userChoice(load.detail.record?.trust) == want) {
            confirmed.value = null
        }
    }

    /** One read of the tower for the whole screen: the state and the extras below share it. */
    private val shared: Flow<Load> = detail.shareIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), replay = 1)

    /** What the extras read: the cell, its newest linked incident and the SIMs that used it. */
    private data class ExtrasKey(val cellKey: String, val incidentId: Long?, val usedBy: List<SimSlot>)

    /** The linked incident and the live serving SIMs of one cell. */
    private data class Extras(val cellKey: String, val incident: LinkedIncident?, val serving: List<Int>?)

    /**
     * The linked incident (type, verdict, time) and the SIMs that use the cell now. Each read starts
     * again only when the cell, its newest incident or the SIMs that used it change, not on every
     * new sample of the cell.
     */
    private val extras: Flow<Extras?> = shared
        .map { load ->
            (load as? Load.Found)?.detail?.let { d ->
                ExtrasKey(d.tower.cellKey, d.linkedIncidents.maxOfOrNull { it.value }, d.uses.map { it.sim }.distinct())
            }
        }
        .distinctUntilChanged()
        .flatMapLatest { key ->
            if (key == null) {
                flowOf(null)
            } else {
                combine(incidentOf(key.incidentId), servingOf(key.cellKey, key.usedBy)) { incident, serving ->
                    Extras(key.cellKey, incident, serving)
                }
            }
        }
        .onStart { emit(null) }

    private fun incidentOf(id: Long?): Flow<LinkedIncident?> {
        val source = incidents ?: return flowOf(null)
        if (id == null) return flowOf(null)
        return source.incident(IncidentId(id))
            .map<Incident?, LinkedIncident?> { it?.toLinked() }
            .onStart { emit(null) }
            .catch { e ->
                NjLog.w(TAG, "The linked incident could not be read. The row opens it by ID.", e)
                emit(null)
            }
    }

    /**
     * The slot indexes of the SIMs whose live serving cell is [cellKey]. The SIMs are the SIMs in the
     * phone now (from the status feed), with the SIMs that used the cell, so a new cell that serves
     * now counts before its first stored use. A SIM whose live state is stale or cannot be read does
     * not count. Null when this build has no live radio feed.
     */
    private fun servingOf(cellKey: String, usedBy: List<SimSlot>): Flow<List<Int>?> {
        val feed = radio ?: return flowOf(null)
        val present: Flow<List<SimSlot>> = verdicts?.status()
            ?.map { summary -> summary.sims.map { it.sim } }
            ?.onStart { emit(emptyList()) }
            ?.catch { e ->
                NjLog.w(TAG, "The SIM list could not be read. The SIMs that used the cell are checked.", e)
                emit(emptyList())
            }
            ?: flowOf(emptyList())
        return present
            .map { sims -> (sims + usedBy).filter { !it.isDevice }.distinct().sortedBy { it.index } }
            .distinctUntilChanged()
            .flatMapLatest { sims ->
                if (sims.isEmpty()) {
                    flowOf(emptyList())
                } else {
                    combine(
                        sims.map { sim ->
                            feed.live(sim)
                                .map { live -> if (!live.stale && live.tower?.cellKey == cellKey) sim.index else NOT_SERVING }
                                // A SIM with no live state yet must not hold the other SIMs back.
                                .onStart { emit(LIVE_UNKNOWN) }
                                .catch { e ->
                                    NjLog.w(TAG, "The live serving cell of a SIM could not be read.", e)
                                    emit(NOT_SERVING)
                                }
                        },
                    ) { states -> servingFrom(states.toList()) }
                }
            }
    }

    /** The one state of the screen. */
    val uiState: StateFlow<TowerUiState> = combine(shared, trustSave, confirmed, extras) { load, save, choice, extra ->
        when (load) {
            Load.Loading -> TowerUiState.Loading
            Load.Failed -> TowerUiState.Unavailable
            is Load.Found -> load.detail?.let { d ->
                val forCell = extra?.takeIf { it.cellKey == d.tower.cellKey }
                d.toState(save, clock.nowMillis(), choice).copy(
                    incident = forCell?.incident,
                    servingSims = forCell?.serving,
                )
            } ?: TowerUiState.NotFound
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), TowerUiState.Loading)

    /** Loads the tower of the route. */
    fun load(key: String) {
        if (cellKey.value != key) {
            confirmed.value = null
            trustSave.value = TrustSave.IDLE
        }
        cellKey.value = key
    }

    /** Stores the user's choice to trust this tower. Does nothing while a change saves. */
    fun markTrusted() = change(UserChoice.TRUSTED) { overrides.markTrusted(it) }

    /** Removes the user's choice to trust this tower. Does nothing while a change saves. */
    fun clearTrusted() = change(UserChoice.NONE) { overrides.clearTrusted(it) }

    /** Stores the user's choice not to trust this tower. NightJar avoids it. Does nothing while a change saves. */
    fun markUntrusted() = change(UserChoice.UNTRUSTED) { overrides.markUntrusted(it) }

    /** Removes the user's choice not to trust this tower. Does nothing while a change saves. */
    fun clearUntrusted() = change(UserChoice.NONE) { overrides.clearUntrusted(it) }

    private fun change(result: UserChoice, store: suspend (String) -> Unit) {
        val key = cellKey.value ?: return
        if (trustSave.value == TrustSave.SAVING) return
        trustSave.value = TrustSave.SAVING
        viewModelScope.launch {
            try {
                store(key)
                confirmed.value = result
                trustSave.value = TrustSave.IDLE
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                trustSave.value = TrustSave.FAILED
            }
        }
    }

    private companion object {
        const val TAG = "CellScreen"
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

/** A live state that says the SIM does not use the cell now. */
private const val NOT_SERVING = -1

/** A SIM whose live state has not come yet. */
private const val LIVE_UNKNOWN = -2

/**
 * The serving SIM slots from one live state per SIM: the slots that use the cell now. Null while no
 * SIM uses it and at least one SIM has no live state yet, so the screen does not say "not now" too
 * early.
 */
internal fun servingFrom(states: List<Int>): List<Int>? {
    val serving = states.filter { it >= 0 }
    return if (serving.isEmpty() && states.any { it == LIVE_UNKNOWN }) null else serving
}

/** The linked incident row of [this] incident. */
internal fun Incident.toLinked(): LinkedIncident = LinkedIncident(
    id = id.value,
    type = type,
    verdict = verdict,
    startMs = startEpochMs,
    endMs = if (open) null else endEpochMs,
    sims = sims.filter { !it.isDevice }.map { it.index }.sorted(),
)

/**
 * Builds the screen state from the read model. [choice] is the user choice that the store accepted
 * and the read model does not show yet, or null.
 */
internal fun TowerDetail.toState(save: TrustSave, nowMs: Long, choice: UserChoice? = null): TowerUiState.Ready {
    val stored = TowerTrustJson.userChoice(record?.trust)
    val user = choice ?: stored
    val userTrusted = user == UserChoice.TRUSTED
    val userUntrusted = user == UserChoice.UNTRUSTED
    val is5g = tower.netType == NetType.NET_TYPE_NR_SA || tower.netType == NetType.NET_TYPE_NR_NSA
    val byKind = checks.associateBy { it.kind }
    val rows = TRUST_ORDER.map { kind ->
        val result = byKind[kind]?.result ?: CheckResult.NOT_CHECKED
        val on5g = kind == TrustCheckKind.DISTANCE && is5g && result == CheckResult.NOT_CHECKED
        TrustRow(kind, result, on5g)
    }
    val proto = CellKeys.toProto(tower.cellKey)
    val plmn = proto?.takeIf { it.mcc.isNotBlank() && it.mnc.isNotBlank() }?.let { "${it.mcc}-${it.mnc}" }
        ?: record?.let { String.format(Locale.ROOT, "%03d-%02d", it.mcc, it.mnc) }
    val ids = TowerIdentifiers(
        netType = tower.netType,
        plmn = plmn,
        area = proto?.tac_or_lac?.let { it.toLong() and UINT32_MAX }?.takeIf { it > 0 } ?: record?.area,
        cellId = proto?.cell_id?.takeIf { it > 0 } ?: record?.cid,
        arfcn = proto?.arfcn,
        pci = proto?.pci,
        timingAdvanceMetres = measuredDistanceM,
        firstSeenMs = record?.firstSeenMs,
    )
    return TowerUiState.Ready(
        cellKey = tower.cellKey,
        trusted = userTrusted || (tower.trust == TowerTrust.TRUSTED && stored == UserChoice.NONE && !userUntrusted),
        userTrusted = userTrusted,
        userUntrusted = userUntrusted,
        isNew = tower.trust == TowerTrust.NEW,
        placeName = tower.placeName ?: tower.localityName,
        checks = rows,
        linkedIncident = linkedIncidents.maxOfOrNull { it.value },
        uses = uses.map { TowerUseItem(it.sim.index, it.span.startMs, it.span.endMs, it.netType) },
        claimedMetres = claimedDistanceM,
        measuredMetres = measuredDistanceM,
        identifiers = ids,
        trustSave = save,
        nowMs = nowMs,
        position = position,
        positionSource = positionSource,
        band = band,
        uncertaintyM = positionUncertaintyM,
        lastSeenMs = record?.lastSeenMs,
    )
}

private const val UINT32_MAX = 0xFFFF_FFFFL
