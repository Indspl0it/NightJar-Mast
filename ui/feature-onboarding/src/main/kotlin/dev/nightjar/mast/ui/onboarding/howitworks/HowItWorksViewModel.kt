package dev.nightjar.mast.ui.onboarding.howitworks

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckSource
import dev.nightjar.mast.ui.onboarding.check.model.ProbeSnapshot
import dev.nightjar.mast.ui.onboarding.di.FirstRunStore
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The pages of "How NightJar works", in order. */
enum class HowItWorksPage {
    WELCOME,
    DEVICE_CHECK,
    LEVEL,
    LIMITS,
    ;

    /** The next page, or null after the last page. */
    fun next(): HowItWorksPage? = entries.getOrNull(ordinal + 1)

    /** The previous page, or null on the first page. */
    fun previous(): HowItWorksPage? = entries.getOrNull(ordinal - 1)
}

/**
 * Opens "How NightJar works" on a page. The routes are frozen and have no page parameter, so the
 * request waits here until the flow reads it once.
 */
object HowItWorksEntry {
    private val pending = AtomicReference<HowItWorksPage?>(null)

    /**
     * Asks for [page] and opens the replay through [navigate], which gets the route to open. For
     * example `HowItWorksEntry.open(HowItWorksPage.LIMITS) { navigator.navigate(it) }`.
     */
    fun open(page: HowItWorksPage, navigate: (Route) -> Unit) {
        pending.set(page)
        navigate(Route.Welcome)
    }

    /** The asked page, once. Later calls give null until the next [open]. */
    fun consume(): HowItWorksPage? = pending.getAndSet(null)
}

/**
 * The state of "How NightJar works".
 *
 * @property firstRunComplete null while not known. The replay shows only when it is true.
 * @property level the current device-wide level, or null when not known.
 * @property probe the device probe, or null when this build has no probe.
 */
data class HowItWorksUiState(
    val firstRunComplete: Boolean?,
    val level: Level?,
    val probe: ProbeSnapshot?,
)

/**
 * Reads what the replay shows. The replay is read-only: this view model has no method that writes
 * the level, the permissions or the first-run flag. Only [completeFirstRun] writes, and only when
 * the first run is not complete (a route opened before onboarding finished).
 */
@HiltViewModel
class HowItWorksViewModel internal constructor(
    private val firstRun: FirstRunStore,
    policy: PolicyEngineApi?,
    probe: DeviceCheckSource?,
) : ViewModel() {

    @Inject
    constructor(
        firstRun: FirstRunStore,
        policy: Optional<PolicyEngineApi>,
        probe: Optional<DeviceCheckSource>,
    ) : this(firstRun, policy.orElse(null), probe.orElse(null))

    private val complete: Flow<Boolean?> = firstRun.complete.map<Boolean, Boolean?> { it }.safe(false)
    private val level: Flow<Level?> =
        (policy?.level(SimSlot.DEVICE)?.map<_, Level?> { it.effectiveLevel } ?: flowOf(null)).safe(null)
    private val probeState: Flow<ProbeSnapshot?> = (probe?.probe?.map<_, ProbeSnapshot?> { it } ?: flowOf(null))
        .safe(ProbeSnapshot.Failed(""))

    /** The screen state. */
    val uiState: StateFlow<HowItWorksUiState> = combine(complete, level, probeState) { done, current, snapshot ->
        HowItWorksUiState(done, current, snapshot)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
        initialValue = HowItWorksUiState(null, null, null),
    )

    /** Stores that the first run finished. Does nothing when it is already complete. */
    fun completeFirstRun() {
        if (uiState.value.firstRunComplete == true) return
        viewModelScope.launch {
            try {
                firstRun.markComplete()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The flag stays unset, so onboarding shows again on the next start.
            }
        }
    }

    private fun <T> Flow<T>.safe(onError: T): Flow<T> = catch { e ->
        if (e is CancellationException) throw e
        emit(onError)
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
