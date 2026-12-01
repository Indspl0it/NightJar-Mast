package dev.nightjar.mast.ui.protect.shield.logs

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.core.api.store.EventQuery
import dev.nightjar.mast.core.api.store.EventStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Clock
import java.util.Optional
import javax.inject.Inject

/** The state of a detector log. */
sealed interface DetectorLogState {
    /** The log is loading. */
    data object Loading : DetectorLogState

    /** No event source is bound in this build. */
    data object NotAvailable : DetectorLogState

    /** The event source failed. */
    data object NotKnown : DetectorLogState

    /** The forwarding log: the current state per type and the history, newest first. */
    data class Forwarding(val current: List<ForwardingCurrent>, val history: List<ForwardingEntry>) : DetectorLogState

    /** The location request log, newest first. */
    data class Locations(val entries: List<LocationEntry>) : DetectorLogState
}

/** The result of an action in a log. */
enum class LogNotice {
    /** No policy engine in this build: nothing changed. */
    NOT_AVAILABLE_YET,

    /** "Cancel forwarding" asked the policy engine to remove the unconditional forwarding. */
    REVERT_STARTED,

    /** No SIM has unconditional forwarding on. Only that type can be removed. */
    NO_ALWAYS_FORWARDING,

    /** The policy engine refused the change or failed. Nothing changed. */
    FAILED,
}

/**
 * The log and its notice.
 *
 * @property coarseLocationOn The setting "Send only coarse location" for the whole phone, or null
 *   when no policy engine is bound.
 * @property saving True while a change goes to the policy engine.
 * @property forwardingKeptOff The SIMs on which NightJar keeps unconditional forwarding off (the
 *   forwarding revert feature is on). Empty without a policy engine.
 */
data class DetectorLogUiState(
    val log: DetectorLog? = null,
    val state: DetectorLogState = DetectorLogState.Loading,
    val notice: LogNotice? = null,
    val coarseLocationOn: Boolean? = null,
    val saving: Boolean = false,
    val forwardingKeptOff: Set<Int> = emptySet(),
)

/**
 * Reads the events of one detector log from the event store, when a module binds it. It reads the
 * last 30 days and at most [MAX_LOG_ROWS] rows.
 *
 * The two actions go to the policy engine as user overrides, the same as a shield switch:
 * - "Cancel forwarding" sets the forwarding revert feature to on for each SIM whose newest check
 *   shows unconditional forwarding. The engine then removes it, and the journal can restore it.
 * - "Send only coarse location" sets the coarse location feature for the whole phone.
 * Without a policy engine an action changes nothing and says so.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class DetectorLogViewModel internal constructor(
    private val store: EventStore?,
    private val clock: Clock,
    private val engine: PolicyEngineApi? = null,
) : ViewModel() {

    @Inject
    internal constructor(store: Optional<EventStore>, engine: Optional<PolicyEngineApi>) :
        this(store.orElse(null), Clock.systemUTC(), engine.orElse(null))

    private val target = MutableStateFlow<Target?>(null)
    private val notice = MutableStateFlow<LogNotice?>(null)
    private val saving = MutableStateFlow(false)

    private val states = target.flatMapLatest { t ->
        if (t == null) flowOf(DetectorLogState.Loading) else load(t)
    }

    private val coarseLocation: Flow<Boolean?> = engine?.desired
        ?.map<List<DesiredStateEntry>, Boolean?> { list ->
            list.firstOrNull { it.featureId == FEATURE_COARSE_LOCATION && it.sim == SimSlot.DEVICE }?.value == VALUE_ON
        }
        ?.catch { error ->
            if (error is CancellationException) throw error
            emit(null)
        }
        ?: flowOf(null)

    private val keptOff: Flow<Set<Int>> = engine?.desired
        ?.map { list ->
            list.filter { it.featureId == FEATURE_FORWARDING_REVERT && it.value == VALUE_ON && it.sim != SimSlot.DEVICE }
                .map { it.sim.index }
                .toSet()
        }
        ?.catch { error ->
            if (error is CancellationException) throw error
            emit(emptySet())
        }
        ?: flowOf(emptySet())

    /** The single log state. */
    val uiState: StateFlow<DetectorLogUiState> =
        combine(combine(target, states, notice) { t, state, n -> Triple(t, state, n) }, coarseLocation, saving, keptOff) {
                (t, state, n), coarse, busy, kept ->
            DetectorLogUiState(
                log = t?.log,
                state = state,
                notice = n,
                coarseLocationOn = coarse,
                saving = busy,
                forwardingKeptOff = kept,
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), DetectorLogUiState())

    /** Sets the log and the SIM. A null SIM reads all SIMs. */
    fun show(log: DetectorLog, simIndex: Int?) {
        val hadNotice = notice.value != null
        notice.value = null
        target.update { Target(log, simIndex) }
        NjLog.i(TAG, "detector log: open sim=${simIndex?.let { it + 1 } ?: "all"} stale_notice=${if (hadNotice) "yes" else "no"}")
    }

    /** "Cancel forwarding": removes the unconditional forwarding of each SIM that has it on. */
    fun onRevertForwarding() {
        val policy = engine
        if (policy == null) {
            notice.value = LogNotice.NOT_AVAILABLE_YET
            return
        }
        val forwarding = uiState.value.state as? DetectorLogState.Forwarding ?: return
        val sims = simsWithAlwaysForwarding(forwarding.history)
        if (sims.isEmpty()) {
            notice.value = LogNotice.NO_ALWAYS_FORWARDING
            return
        }
        change(done = LogNotice.REVERT_STARTED) {
            sims.forEach { sim -> policy.setOverride(SimSlot(sim), FEATURE_FORWARDING_REVERT, VALUE_ON) }
        }
    }

    /** "Allow forwarding again": removes the override, so the protection level applies again. */
    fun onAllowForwarding() {
        val policy = engine ?: return
        val sims = uiState.value.forwardingKeptOff
        if (sims.isEmpty()) return
        change(done = null) { sims.forEach { sim -> policy.setOverride(SimSlot(sim), FEATURE_FORWARDING_REVERT, null) } }
    }

    /** Runs [write], one change at a time. The notice becomes [done], or [LogNotice.FAILED]. */
    private fun change(done: LogNotice?, write: suspend () -> Unit) {
        if (!saving.compareAndSet(expect = false, update = true)) return
        notice.value = null
        viewModelScope.launch {
            val result = try {
                write()
                done
            } catch (error: CancellationException) {
                saving.value = false
                throw error
            } catch (_: Exception) {
                LogNotice.FAILED
            }
            notice.value = result
            saving.value = false
        }
    }

    private fun load(t: Target) = flow {
        if (store == null) {
            emit(DetectorLogState.NotAvailable)
            return@flow
        }
        emit(DetectorLogState.Loading)
        val now = clock.millis()
        val events = try {
            store.query(
                EventQuery(
                    fromWallMs = (now - WINDOW_MS).coerceAtLeast(0),
                    toWallMs = now,
                    sims = t.simIndex?.takeIf { it >= 0 }?.let { setOf(SimSlot(it)) }.orEmpty(),
                    types = setOf(t.log.eventType),
                    limit = QUERY_LIMIT,
                ),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        emit(if (events == null) DetectorLogState.NotKnown else stateOf(t.log, events))
    }

    private data class Target(val log: DetectorLog, val simIndex: Int?)

    internal companion object {
        private const val TAG = "NjPolicy"

        /** The feature that removes unconditional forwarding (per SIM). */
        const val FEATURE_FORWARDING_REVERT = "forwarding_revert"

        /** The feature that sends only a coarse location outside emergencies (whole phone). */
        const val FEATURE_COARSE_LOCATION = "coarse_location"

        const val VALUE_ON = "on"
        const val VALUE_OFF = "off"
        const val STOP_TIMEOUT_MS = 5_000L
        const val WINDOW_MS = 30L * 24 * 60 * 60 * 1000
        const val QUERY_LIMIT = 1_000
    }
}

/**
 * The SIMs whose newest unconditional forwarding check says on. A failed check (unknown) does not
 * count.
 */
fun simsWithAlwaysForwarding(history: List<ForwardingEntry>): Set<Int> =
    history.filter { it.kind == ForwardingKind.ALWAYS && it.active != null && it.simIndex >= 0 }
        .groupBy { it.simIndex }
        .filterValues { entries -> entries.maxBy { it.atMs }.active == true }
        .keys

/** Builds the log state of [log] from [events]. Each list keeps the newest [MAX_LOG_ROWS] rows. */
fun stateOf(log: DetectorLog, events: List<nightjar.contract.v1.NormalizedEvent>): DetectorLogState = when (log) {
    DetectorLog.FORWARDING -> {
        val entries = forwardingEntries(events)
        DetectorLogState.Forwarding(forwardingCurrent(entries), entries.take(MAX_LOG_ROWS))
    }
    DetectorLog.LOCATION_REQUESTS -> DetectorLogState.Locations(locationEntries(events).take(MAX_LOG_ROWS))
}

/** Declares the optional event store. The detection store module binds it when it is present. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class DetectorLogSourcesModule {
    @BindsOptionalOf
    abstract fun eventStore(): EventStore
}
