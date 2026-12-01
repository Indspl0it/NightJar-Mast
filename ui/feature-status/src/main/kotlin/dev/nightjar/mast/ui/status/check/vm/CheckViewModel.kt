package dev.nightjar.mast.ui.status.check.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.BaselineReader
import dev.nightjar.mast.core.api.read.CheckDetail
import dev.nightjar.mast.core.api.read.CheckDetailReader
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.IdentityRateBaseline
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.StatusSummary
import dev.nightjar.mast.core.api.read.VerdictFeed
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.time.ZoneId
import java.util.Optional
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Writes the mute of one check family. The app binds it to the mute store. When no binding exists the
 * screen shows no mute row: it never offers a control that does nothing.
 */
interface CheckMuteControl {
    /** Mutes [kind] until [untilMs], or until the user unmutes when [untilMs] is null. True when saved. */
    suspend fun mute(kind: CheckKind, untilMs: Long?): Boolean

    /** Ends the mute of [kind]. True when saved. */
    suspend fun unmute(kind: CheckKind): Boolean
}

/**
 * The Check screen model for one family. It reads the check detail (detectors, incidents, related
 * protections, mute), the incidents, the applied changes, the feature titles and, for the identity
 * requests, the usual rate of each SIM. A source that is not bound reads as no data.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class CheckViewModel internal constructor(
    private val reader: CheckDetailReader?,
    private val incidents: IncidentReader?,
    private val journal: JournalReadModel?,
    private val features: FeatureDescriptorSource?,
    private val baseline: BaselineReader?,
    private val verdicts: VerdictFeed?,
    private val muteControl: CheckMuteControl?,
    private val clock: () -> Long,
    private val zone: () -> ZoneId,
) : ViewModel() {
    @Inject
    @Suppress("LongParameterList")
    constructor(
        reader: Optional<CheckDetailReader>,
        incidents: Optional<IncidentReader>,
        journal: Optional<JournalReadModel>,
        features: Optional<FeatureDescriptorSource>,
        baseline: Optional<BaselineReader>,
        verdicts: Optional<VerdictFeed>,
        muteControl: Optional<CheckMuteControl>,
    ) : this(
        reader.orElse(null),
        incidents.orElse(null),
        journal.orElse(null),
        features.orElse(null),
        baseline.orElse(null),
        verdicts.orElse(null),
        muteControl.orElse(null),
        System::currentTimeMillis,
        ZoneId::systemDefault,
    )

    private val kind = MutableStateFlow<CheckKind?>(null)
    private val unmuteFailed = MutableStateFlow(false)

    val uiState: StateFlow<CheckScreenState> = kind.filterNotNull()
        .flatMapLatest { k -> combine(stateFor(k), unmuteFailed) { state, failed -> CheckScreenState(state, failed) } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            initialValue = CheckScreenState(CheckUiState.Loading, unmuteFailed = false),
        )

    /** Shows the check with this key. An unknown key shows nothing. */
    fun show(checkId: String) {
        kind.value = CheckKind.fromKey(checkId)
    }

    /** Ends the mute. A failed save is shown as a state, and the mute stays. */
    fun unmute() {
        val k = kind.value ?: return
        val control = muteControl ?: return
        viewModelScope.launch {
            val saved = try {
                control.unmute(k)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            unmuteFailed.value = !saved
        }
    }

    private fun stateFor(k: CheckKind): Flow<CheckUiState> {
        val source = reader ?: return flowOf(CheckUiState.Unavailable(k))
        return source.check(k)
            .map<CheckDetail, CheckDetail?> { it }
            .catch { e ->
                if (e is CancellationException) throw e
                emit(null)
            }
            .flatMapLatest { detail ->
                if (detail == null) flowOf(CheckUiState.Unavailable(k)) else readyFor(detail)
            }
    }

    private fun readyFor(detail: CheckDetail): Flow<CheckUiState> {
        val rates = ratesFlow(detail.kind)
        return combine(incidentsFlow(detail.incidents), appliedFlow(), titlesFlow(), rates) { list, applied, titles, rate ->
            CheckUiState.Ready(
                CheckRules.model(
                    detail = detail,
                    incidents = list,
                    applied = applied,
                    titles = titles,
                    rates = rate.first,
                    learning = rate.second,
                    canMute = muteControl != null,
                ),
            )
        }
    }

    private fun incidentsFlow(ids: List<IncidentId>): Flow<List<Incident>> {
        val reader = incidents ?: return flowOf(emptyList())
        if (ids.isEmpty()) return flowOf(emptyList())
        val flows = ids.take(MAX_INCIDENT_READS).map { id ->
            reader.incident(id).map<Incident?, Incident?> { it }.safeWithStart(null)
        }
        return combine(flows) { items -> items.filterNotNull() }
    }

    private fun appliedFlow(): Flow<List<AppliedRow>> {
        val model = journal ?: return flowOf(emptyList())
        return model.appliedNow().safeWithStart(emptyList())
    }

    private fun titlesFlow(): Flow<Map<String, Pair<StringRef?, StringRef?>>> {
        val source = features ?: return flowOf(emptyMap())
        return flow {
            emit(source.descriptors().associate { it.id to (it.title to it.summary) })
        }.safeWithStart(emptyMap())
    }

    /** The usual rate of each SIM. Only the identity requests have one. */
    private fun ratesFlow(k: CheckKind): Flow<Pair<List<RateModel>, List<RateLearning>>> {
        val empty = emptyList<RateModel>() to emptyList<RateLearning>()
        val reader = baseline
        val feed = verdicts
        if (k != CheckKind.IDENTITY_REQUESTS || reader == null || feed == null) return flowOf(empty)
        return feed.status()
            .map<StatusSummary, List<SimSlot>> { s -> s.sims.map { it.sim }.filter { !it.isDevice }.sortedBy { it.index } }
            .distinctUntilChanged()
            .flatMapLatest { sims ->
                if (sims.isEmpty()) {
                    flowOf(empty)
                } else {
                    combine(
                        sims.map { sim ->
                            reader.identityRequests(sim).map<IdentityRateBaseline, IdentityRateBaseline?> { it }.safeWithStart(null)
                        },
                    ) { items ->
                        val at = clock()
                        val zoneId = zone()
                        val models = ArrayList<RateModel>()
                        val learning = ArrayList<RateLearning>()
                        items.forEachIndexed { index, item ->
                            val number = sims[index].index + 1
                            when {
                                item == null -> Unit
                                item.learning -> learning += RateLearning(number, item.learningDays)
                                else -> models += CheckRules.rate(number, item, at, zoneId)
                            }
                        }
                        models to learning
                    }
                }
            }
            .safeWithStart(empty)
    }

    private fun <T> Flow<T>.safeWithStart(fallback: T): Flow<T> = catch { e ->
        if (e is CancellationException) throw e
        emit(fallback)
    }.onStart { emit(fallback) }

    internal companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val MAX_INCIDENT_READS = 50
    }
}

/** The screen state with the one transient failure flag. */
data class CheckScreenState(val ui: CheckUiState, val unmuteFailed: Boolean)
