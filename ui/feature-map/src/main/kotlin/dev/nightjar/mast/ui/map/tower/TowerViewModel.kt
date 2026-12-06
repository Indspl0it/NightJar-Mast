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
import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter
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

    /**
     * Removes the untrusted mark that the app made for [cellKey] from evidence. The avoidance of the
     * app ends. The tower gets no trusted mark, and only evidence that is newer than this call marks
     * it again. Throws when the store cannot save it.
     */
    suspend fun dismissAppMark(cellKey: String)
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
 * Tells the cell screen whether the modem logs of this phone are encrypted. Then the cipher of a
 * connection is out of sight, and the encryption row says so as a neutral fact. The app binds it from
 * the matched device profile.
 */
fun interface CellModemLogsSource {
    /** True while the modem logs of this phone are encrypted. */
    fun encrypted(): Flow<Boolean>
}

/**
 * One trust check row.
 *
 * @property notMeasuredOn5g true when the distance check is not measured because the 5G cell gave no
 *   timing advance: the row reads "Unavailable on 5G".
 * @property neighbourCount the neighbour row only: the most neighbour cells that the phone saw with
 *   the cell, from the live cell report while the cell serves a SIM and from the stored reports of the
 *   last use. 0 is a measured value. Null when nothing is known.
 * @property modemLogsEncrypted the encryption row only: true when the cipher is unknown because the
 *   modem logs of this phone are encrypted. The row reads "Modem logs encrypted", a neutral fact.
 */
@Immutable
data class TrustRow(
    val kind: TrustCheckKind,
    val result: CheckResult,
    val notMeasuredOn5g: Boolean = false,
    val neighbourCount: Int? = null,
    val modemLogsEncrypted: Boolean = false,
)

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

    /** At least one check failed, the user marked the tower as untrusted, or the evidence is Threat level. */
    UNTRUSTED,

    /** Suspicious-level evidence names the tower. NightJar shows it and never avoids it. */
    SUSPECT,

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
     * @property checks one row per stage that the reader runs, in [TRUST_ORDER]. A stage that the reader
     *   leaves out has no row.
     * @property linkedIncident the most recent linked incident, or null.
     * @property claimedMetres the distance the tower claims, or null.
     * @property measuredMetres the distance the signal timing gives, or null.
     * @property incident the type, verdict and time of [linkedIncident], or null while it loads, when
     *   there is none, or when the incident cannot be read. The row then opens the incident by ID.
     * @property servingSims the SIM slot indexes that use the cell now, from the live serving cell of
     *   each SIM. Empty when no SIM uses it now. Null when this build has no live radio feed: the
     *   screen then falls back to the last sighting.
     * @property state the state of the tower in the list of known towers, or null when the reader gave none.
     * @property stateSetBy who set [state]: the user with an own mark, else the app. Null with [state].
     * @property seenDays the calendar days on which the phone saw the tower, or null when not known.
     * @property stateArea the area where the app marked the tower as untrusted, or null.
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
        val state: TowerState? = null,
        val stateSetBy: TowerStateSetter? = null,
        val seenDays: Int? = null,
        val stateArea: AreaKey? = null,
    ) : TowerUiState {
        /**
         * True when NightJar marked the tower as untrusted from evidence and the user made no mark of
         * their own. The user can take this mark off ([TowerViewModel.dismissAppMark]).
         */
        val appUntrusted: Boolean
            get() = state == TowerState.UNTRUSTED && stateSetBy == TowerStateSetter.APP && !userTrusted && !userUntrusted

        /** The number of failed stages. */
        val failed: Int
            get() = checks.count { it.result == CheckResult.FAIL }

        /**
         * True when no stage has a measured result yet: every stage is "not checked" or a limit of the
         * phone.
         */
        val nothingMeasured: Boolean
            get() = checks.all { it.result == CheckResult.NOT_CHECKED || it.result == CheckResult.UNAVAILABLE }

        /**
         * The one verdict of the screen. It follows the state of the tower and the evidence: an untrusted
         * state (the user's mark, the app's stored mark or Threat-level evidence) or the user's untrusted
         * mark gives [TowerVerdict.UNTRUSTED]. A trusted tower is [TowerVerdict.TRUSTED]. A tower with
         * Suspicious-level evidence is [TowerVerdict.SUSPECT]. Else a failed stage gives
         * [TowerVerdict.UNTRUSTED]. A cell that is new and has no failed stage is [TowerVerdict.NEW],
         * also while no stage is measured yet. Else a tower with no result at all is
         * [TowerVerdict.NOT_CHECKED].
         */
        val verdict: TowerVerdict
            get() = when {
                state == TowerState.UNTRUSTED || userUntrusted -> TowerVerdict.UNTRUSTED
                trusted -> TowerVerdict.TRUSTED
                state == TowerState.SUSPECT -> TowerVerdict.SUSPECT
                failed > 0 -> TowerVerdict.UNTRUSTED
                isNew -> TowerVerdict.NEW
                else -> TowerVerdict.NOT_CHECKED
            }

        /** True when the distance stage passed or failed, so the distance card shows. */
        val distanceMeasured: Boolean
            get() = checks.any {
                it.kind == TrustCheckKind.DISTANCE && (it.result == CheckResult.PASS || it.result == CheckResult.FAIL)
            } && measuredMetres != null && claimedMetres != null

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
    modemLogs: Optional<CellModemLogsSource> = Optional.empty(),
) : ViewModel() {
    private val reader = towerReader.orElse(null)
    private val incidents: IncidentReader? = incidentReader.orElse(null)
    private val radio: RadioLiveFeed? = radioFeed.orElse(null)
    private val verdicts: VerdictFeed? = verdictFeed.orElse(null)

    /** True while the modem logs are encrypted. False until the source answers, and when it fails. */
    private val logsEncrypted: Flow<Boolean> = (modemLogs.orElse(null)?.encrypted() ?: flowOf(false))
        .onStart { emit(false) }
        .catch { e ->
            NjLog.w(TAG, "The modem log state could not be read.", e)
            emit(false)
        }
        .distinctUntilChanged()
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

    /** The linked incident and the live use of one cell. */
    private data class Extras(val cellKey: String, val incident: LinkedIncident?, val live: LiveUse)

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
                combine(incidentOf(key.incidentId), servingOf(key.cellKey, key.usedBy)) { incident, live ->
                    Extras(key.cellKey, incident, live)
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
     * The live use of [cellKey]: the slot indexes of the SIMs whose live serving cell it is, with their
     * live neighbour count and cipher state. The SIMs are the SIMs in the phone now (from the status
     * feed), with the SIMs that used the cell, so a new cell that serves now counts before its first
     * stored use. A SIM whose live state is stale or cannot be read does not count. All unknown when
     * this build has no live radio feed.
     */
    private fun servingOf(cellKey: String, usedBy: List<SimSlot>): Flow<LiveUse> {
        val feed = radio ?: return flowOf(LiveUse.NONE)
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
                    flowOf(LiveUse(serving = emptyList(), neighbourCount = null, encrypted = null))
                } else {
                    combine(
                        sims.map { sim ->
                            feed.live(sim)
                                .map { live ->
                                    if (!live.stale && live.tower?.cellKey == cellKey) {
                                        SimLive(sim.index, live.neighbourCount, live.encrypted)
                                    } else {
                                        SimLive(NOT_SERVING)
                                    }
                                }
                                // A SIM with no live state yet must not hold the other SIMs back.
                                .onStart { emit(SimLive(LIVE_UNKNOWN)) }
                                .catch { e ->
                                    NjLog.w(TAG, "The live serving cell of a SIM could not be read.", e)
                                    emit(SimLive(NOT_SERVING))
                                }
                        },
                    ) { states -> liveUseFrom(states.toList()) }
                }
            }
    }

    /** The one state of the screen. */
    val uiState: StateFlow<TowerUiState> = combine(
        shared,
        trustSave,
        confirmed,
        extras,
        logsEncrypted,
    ) { load, save, choice, extra, encryptedLogs ->
        when (load) {
            Load.Loading -> TowerUiState.Loading
            Load.Failed -> TowerUiState.Unavailable
            is Load.Found -> load.detail?.let { d ->
                val forCell = extra?.takeIf { it.cellKey == d.tower.cellKey }
                d.toState(save, clock.nowMillis(), choice, forCell?.live ?: LiveUse.NONE, encryptedLogs).copy(
                    incident = forCell?.incident,
                    servingSims = forCell?.live?.serving,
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

    /**
     * Removes the untrusted mark that the app made from evidence. The user's own marks stay as they
     * are, so no choice is shown ahead of the read-back. Does nothing while a change saves.
     */
    fun dismissAppMark() = change(null) { overrides.dismissAppMark(it) }

    private fun change(result: UserChoice?, store: suspend (String) -> Unit) {
        val key = cellKey.value ?: return
        if (trustSave.value == TrustSave.SAVING) return
        trustSave.value = TrustSave.SAVING
        viewModelScope.launch {
            try {
                store(key)
                if (result != null) confirmed.value = result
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

/**
 * The live state of one SIM for one cell.
 *
 * @property state the slot index when the SIM uses the cell now, else [NOT_SERVING] or [LIVE_UNKNOWN].
 * @property neighbourCount the neighbour count of the live cell report, or null.
 * @property encrypted the live cipher state, or null when it is out of sight.
 */
internal data class SimLive(val state: Int, val neighbourCount: Int? = null, val encrypted: Boolean? = null)

/**
 * The live use of one cell.
 *
 * @property serving the slot indexes of the SIMs that use the cell now, or null (see [servingFrom]).
 * @property neighbourCount the most neighbour cells that a serving SIM's live report lists, or null
 *   when no SIM uses the cell now or no report gives a count.
 * @property encrypted false when a serving SIM's connection is unencrypted, true when every serving
 *   SIM with a known state is encrypted, null when no serving SIM shows the cipher.
 */
internal data class LiveUse(val serving: List<Int>?, val neighbourCount: Int?, val encrypted: Boolean?) {
    companion object {
        /** No live radio feed, or no live state yet. */
        val NONE: LiveUse = LiveUse(serving = null, neighbourCount = null, encrypted = null)
    }
}

/** The live use of a cell from the live state of each SIM. */
internal fun liveUseFrom(states: List<SimLive>): LiveUse {
    val using = states.filter { it.state >= 0 }
    val ciphers = using.mapNotNull { it.encrypted }
    return LiveUse(
        serving = servingFrom(states.map { it.state }),
        neighbourCount = using.mapNotNull { it.neighbourCount }.maxOrNull(),
        encrypted = when {
            ciphers.isEmpty() -> null
            false in ciphers -> false
            else -> true
        },
    )
}

/**
 * The neighbour row. The count is the larger of the live count (while the cell serves a SIM) and the
 * stored count of the last use. A count above 0 passes the check by the same rule as a stored report:
 * the phone measured neighbours. A count of 0 never fails it: the row stays neutral and shows the
 * fact. An advertised list from modem logs keeps its own pass or fail.
 */
internal fun neighbourRow(stored: CheckResult, liveCount: Int?, storedCount: Int?): TrustRow {
    val count = listOfNotNull(liveCount, storedCount).maxOrNull()
    val result = if (stored == CheckResult.NOT_CHECKED && count != null && count > 0) CheckResult.PASS else stored
    return TrustRow(TrustCheckKind.NEIGHBOURS, result, neighbourCount = count)
}

/**
 * The encryption row. Encryption is on by default. A failed check stays failed, and a live state of
 * unencrypted keeps the stored result. Every other case, including a cipher out of sight, passes.
 */
internal fun encryptionRow(stored: CheckResult, liveEncrypted: Boolean?, logsEncrypted: Boolean): TrustRow = when {
    stored == CheckResult.FAIL -> TrustRow(TrustCheckKind.ENCRYPTION, CheckResult.FAIL)
    liveEncrypted == false -> TrustRow(TrustCheckKind.ENCRYPTION, stored)
    else -> TrustRow(TrustCheckKind.ENCRYPTION, CheckResult.PASS)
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
 * and the read model does not show yet, or null. [live] is the live use of the cell, and
 * [logsEncrypted] is true while the modem logs of this phone are encrypted.
 */
internal fun TowerDetail.toState(
    save: TrustSave,
    nowMs: Long,
    choice: UserChoice? = null,
    live: LiveUse = LiveUse.NONE,
    logsEncrypted: Boolean = false,
): TowerUiState.Ready {
    val stored = TowerTrustJson.userChoice(record?.trust)
    val user = choice ?: stored
    val userTrusted = user == UserChoice.TRUSTED
    val userUntrusted = user == UserChoice.UNTRUSTED
    val is5g = tower.netType == NetType.NET_TYPE_NR_SA || tower.netType == NetType.NET_TYPE_NR_NSA
    val byKind = checks.associateBy { it.kind }
    // Only the checks that the reader runs get a row. A check that the reader leaves out (the band
    // check has no data to run on) is not shown as "not measured".
    val rows = TRUST_ORDER.filter { it in byKind }.map { kind ->
        val result = byKind.getValue(kind).result
        when (kind) {
            TrustCheckKind.NEIGHBOURS -> neighbourRow(result, live.neighbourCount, neighbourCount)
            TrustCheckKind.ENCRYPTION -> encryptionRow(result, live.encrypted, logsEncrypted)
            else -> {
                // 5G with no timing advance: the phone gives no distance, so the row says so.
                val on5g = kind == TrustCheckKind.DISTANCE && is5g && result == CheckResult.NOT_CHECKED &&
                    measuredDistanceM == null
                TrustRow(kind, result, on5g)
            }
        }
    }
    val proto = CellKeys.toProto(tower.cellKey)
    val plmn = proto?.takeIf { it.mcc.isNotBlank() && it.mnc.isNotBlank() }?.let { "${it.mcc}-${it.mnc}" }
        ?: record?.let { String.format(Locale.ROOT, "%03d-%02d", it.mcc, it.mnc) }
    val ids = TowerIdentifiers(
        netType = tower.netType,
        plmn = plmn,
        area = proto?.tac_or_lac?.let { it.toLong() and UINT32_MAX }?.takeIf { it > 0 } ?: record?.area,
        cellId = proto?.cell_id?.takeIf { it > 0 } ?: record?.cid,
        // From the stored samples of the cell. A global 5G cell key has no channel or cell identity.
        arfcn = arfcn ?: proto?.arfcn,
        pci = pci ?: proto?.pci,
        timingAdvanceMetres = measuredDistanceM,
        firstSeenMs = record?.firstSeenMs,
    )
    return TowerUiState.Ready(
        cellKey = tower.cellKey,
        trusted = userTrusted || (tower.state == TowerState.KNOWN && stored == UserChoice.NONE && !userUntrusted),
        userTrusted = userTrusted,
        userUntrusted = userUntrusted,
        isNew = tower.state == TowerState.NEW,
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
        state = tower.state,
        stateSetBy = tower.stateSetBy,
        seenDays = seenDays,
        stateArea = stateAreaKey,
    )
}

private const val UINT32_MAX = 0xFFFF_FFFFL
