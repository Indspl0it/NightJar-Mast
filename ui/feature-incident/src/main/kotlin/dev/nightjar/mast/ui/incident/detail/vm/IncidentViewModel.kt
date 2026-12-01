package dev.nightjar.mast.ui.incident.detail.vm

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.read.BaselineReader
import dev.nightjar.mast.core.api.read.IdentityRateBaseline
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.JournalReader
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.TimelineReader
import dev.nightjar.mast.core.api.read.TowerDetail
import dev.nightjar.mast.core.api.read.TowerReader
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.core.api.store.EventStore
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.ui.incident.port.IncidentCellTrust
import dev.nightjar.mast.ui.incident.port.IncidentTexts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.util.Optional
import javax.inject.Inject

/** The wall clock and zone of the incident screens. Tests give a fixed one. */
interface IncidentClock {
    /** Now, in UTC epoch milliseconds. */
    fun nowMillis(): Long

    /** The local zone. */
    fun zone(): ZoneId
}

/** The system clock and zone. */
class SystemIncidentClock @Inject constructor() : IncidentClock {
    override fun nowMillis(): Long = System.currentTimeMillis()

    override fun zone(): ZoneId = ZoneId.systemDefault()
}

/**
 * The incident screen. It restores from the incident ID alone (the route argument), so it survives
 * process death. Opening the incident marks it as read.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class IncidentViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val sources: IncidentSources,
    private val clock: IncidentClock,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {
    private val incidentId = MutableStateFlow(savedState.get<Long>(INCIDENT_ID_KEY))
    private val markSafe = MutableStateFlow(if (sources.store == null) SaveState.UNAVAILABLE else SaveState.IDLE)
    private val trust = MutableStateFlow(if (sources.trust == null) SaveState.UNAVAILABLE else SaveState.IDLE)
    private val trustChoice = MutableStateFlow<Boolean?>(null)
    private var markedRead: Long? = null

    private val encryptedLogs: Flow<Boolean> = sources.registry?.tier?.map { it == Tier.T1 || it == Tier.T3 }
        ?: flowOf(false)

    private val detail: Flow<IncidentUiState> = incidentId.filterNotNull().flatMapLatest { id ->
        val reader = sources.incidents ?: return@flatMapLatest flowOf(IncidentUiState.Unavailable)
        flow {
            emitAll(
                reader.incident(IncidentId(id)).flatMapLatest { incident ->
                    if (incident == null) {
                        flowOf(IncidentUiState.NotFound)
                    } else {
                        markRead(incident)
                        detailOf(incident).map { it as IncidentUiState }
                    }
                },
            )
        }
            .onStart { emit(IncidentUiState.Loading) }
            .catch { error ->
                NjLog.w(TAG, "The incident could not be read.", error)
                emit(IncidentUiState.Unavailable)
            }
    }

    /** The one state of the screen. */
    val uiState: StateFlow<IncidentUiState> =
        combine(detail, markSafe, trust, trustChoice, encryptedLogs) { state, save, trustSave, choice, encrypted ->
            if (state is IncidentUiState.Ready) {
                state.copy(markSafe = save, trust = trustSave, trustChoice = choice, encryptedLogs = encrypted)
            } else {
                state
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), IncidentUiState.Loading)

    /** Loads the incident of the route. The ID is kept for process death. */
    fun load(id: Long) {
        if (incidentId.value != id) {
            trustChoice.value = null
            trust.value = if (sources.trust == null) SaveState.UNAVAILABLE else SaveState.IDLE
        }
        incidentId.value = id
    }

    /** Stores the user verdict "false alarm". */
    fun markFalseAlarm() = save(markSafe) { store, id -> store.setUserVerdict(IncidentId(id), UserVerdict.FALSE_ALARM) }

    /** Marks the cell of the incident as untrusted. NightJar then avoids it while the mark stays. */
    fun markUntrusted() = changeTrust(untrusted = true)

    /** Removes the untrusted mark of the cell of the incident. */
    fun clearUntrusted() = changeTrust(untrusted = false)

    private fun changeTrust(untrusted: Boolean) {
        val port = sources.trust ?: return
        val cell = (uiState.value as? IncidentUiState.Ready)?.detail?.cell ?: return
        if (trust.value == SaveState.SAVING) return
        trust.value = SaveState.SAVING
        viewModelScope.launch {
            try {
                if (untrusted) port.markUntrusted(cell.cellKey) else port.clearUntrusted(cell.cellKey)
                trustChoice.value = untrusted
                trust.value = SaveState.SAVED
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                NjLog.w(TAG, "The untrusted mark could not be saved.", e)
                trust.value = SaveState.FAILED
            }
        }
    }

    private fun save(state: MutableStateFlow<SaveState>, write: suspend (IncidentStore, Long) -> Unit) {
        val store = sources.store ?: return
        val id = incidentId.value ?: return
        if (state.value == SaveState.SAVING) return
        state.value = SaveState.SAVING
        viewModelScope.launch {
            state.value = try {
                write(store, id)
                SaveState.SAVED
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                NjLog.w(TAG, "The user verdict could not be saved.", e)
                SaveState.FAILED
            }
        }
    }

    private fun markRead(incident: Incident) {
        val store = sources.store ?: return
        if (incident.reviewed || markedRead == incident.id.value) return
        markedRead = incident.id.value
        viewModelScope.launch {
            try {
                store.markReviewed(incident.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A read mark is a convenience. A failure leaves the badge as it was.
                NjLog.w(TAG, "The read mark could not be saved.", e)
                markedRead = null
            }
        }
    }

    private fun detailOf(incident: Incident): Flow<IncidentUiState.Ready> {
        val zone = clock.zone()
        val window = TimeSpan(
            (incident.startEpochMs - LADDER_MARGIN_MS).coerceAtLeast(0L),
            incident.endEpochMs.coerceAtLeast(incident.startEpochMs) + LADDER_MARGIN_MS,
        )
        val cellKey = incident.cells.firstNotNullOfOrNull { CellKeys.fromProto(it) }
        val towerFlow: Flow<TowerDetail?> = optional(cellKey?.let { key -> sources.towers?.tower(key) })
        val journalFlow = sources.journal?.forIncident(incident.id)?.catch { emit(emptyList()) } ?: flowOf(emptyList())
        val day = java.time.Instant.ofEpochMilli(incident.startEpochMs).atZone(zone).toLocalDate()
        val dayFlow: Flow<TimelineDay?> = optional(sources.timeline?.day(day))
        val sim = incident.sims.firstOrNull { !it.isDevice }
        val rateFlow: Flow<IdentityRateBaseline?> =
            optional(if (sim != null) sources.baseline?.identityRequests(sim) else null)
        val eventsFlow: Flow<EventSnapshot> = flow { emit(loadEvents(incident)) }.catch { error ->
            NjLog.w(TAG, "The modem events could not be read.", error)
            emit(EventSnapshot(available = true, items = emptyList()))
        }
        // The mapping reads reason strings and analyzer descriptors, which can read files: not on the main thread.
        return combine(towerFlow, journalFlow, dayFlow, rateFlow, eventsFlow) { tower, journal, timeline, rate, events ->
            IncidentUiState.Ready(
                detail = incident.toDetail(
                    IncidentInputs(tower, journal, timeline, window, rate, events, sources.texts, zone),
                ),
                zone = zone,
                nowMs = clock.nowMillis(),
                markSafe = SaveState.IDLE,
            )
        }.flowOn(ioDispatcher)
    }

    /** The modem events from the first to the last one that a finding cites. */
    private suspend fun loadEvents(incident: Incident): EventSnapshot {
        val store = sources.events ?: return EventSnapshot.UNAVAILABLE
        val cited = incident.signals.flatMap { it.evidenceSeqs }.toSet()
        if (cited.isEmpty()) return EventSnapshot(available = true, items = emptyList())
        val items = store.bySeqRange(cited.min(), cited.max(), MAX_EVENTS)
            .sortedBy { it.seq }
            .map { it.toItem(highlight = it.seq in cited) }
        return EventSnapshot(available = true, items = items)
    }

    private fun <T> optional(source: Flow<T>?): Flow<T?> =
        source?.map<T, T?> { it }?.catch { emit(null) } ?: flowOf(null)

    companion object {
        /** The saved state key of the incident ID; the navigation argument has the same name. */
        const val INCIDENT_ID_KEY: String = "incidentId"
        private const val TAG = "IncidentViewModel"
        private const val STOP_TIMEOUT_MS = 5_000L
        private const val LADDER_MARGIN_MS = 10L * 60_000L
        private const val MAX_EVENTS = 500
    }
}

/** The optional sources of the incident screens, in one place. */
class IncidentSources @Inject constructor(
    incidents: Optional<IncidentReader>,
    journal: Optional<JournalReader>,
    towers: Optional<TowerReader>,
    timeline: Optional<TimelineReader>,
    store: Optional<IncidentStore>,
    baseline: Optional<BaselineReader> = Optional.empty(),
    texts: Optional<IncidentTexts> = Optional.empty(),
    trust: Optional<IncidentCellTrust> = Optional.empty(),
    events: Optional<EventStore> = Optional.empty(),
    registry: Optional<CapabilityRegistry> = Optional.empty(),
) {
    val incidents: IncidentReader? = incidents.orElse(null)
    val journal: JournalReader? = journal.orElse(null)
    val towers: TowerReader? = towers.orElse(null)
    val timeline: TimelineReader? = timeline.orElse(null)
    val store: IncidentStore? = store.orElse(null)
    val baseline: BaselineReader? = baseline.orElse(null)
    val texts: IncidentTexts? = texts.orElse(null)
    val trust: IncidentCellTrust? = trust.orElse(null)
    val events: EventStore? = events.orElse(null)
    val registry: CapabilityRegistry? = registry.orElse(null)
}

/** The optional bindings of the incident screens. */
@Module
@InstallIn(SingletonComponent::class)
abstract class IncidentModule {
    @BindsOptionalOf
    abstract fun incidentReader(): IncidentReader

    @BindsOptionalOf
    abstract fun journalReader(): JournalReader

    @BindsOptionalOf
    abstract fun towerReader(): TowerReader

    @BindsOptionalOf
    abstract fun timelineReader(): TimelineReader

    @BindsOptionalOf
    abstract fun incidentStore(): IncidentStore

    @BindsOptionalOf
    abstract fun eventStore(): EventStore

    @Binds
    abstract fun clock(clock: SystemIncidentClock): IncidentClock
}
