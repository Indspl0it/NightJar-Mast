package dev.nightjar.mast.ui.map.location

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.ui.map.vm.MapClock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** What "Centre on me" does now. */
enum class CameraMode {
    /** The user moves the map. */
    FREE,

    /** The map centred on the phone once. */
    CENTRED,

    /** The map follows the phone until the user pans. */
    FOLLOW,
}

/** The location state of the map. */
sealed interface LocationUiState {
    /** Location is not granted: "Centre on me" is hidden and the map centre is used. */
    data object NoPermission : LocationUiState

    /**
     * No fix yet. While the satellite receiver searches (the system satellite status says so), the
     * button reads "Waiting for GPS" with the last fix and its age. No timer decides this.
     *
     * @property lastFix the last fix the phone holds, or null.
     * @property longWait true while the receiver searches and has no fix.
     * @property mode the camera mode.
     */
    data class Waiting(val lastFix: LocationFix?, val longWait: Boolean, val mode: CameraMode) : LocationUiState

    /** A current fix. */
    data class Fixed(val fix: LocationFix, val mode: CameraMode) : LocationUiState
}

/**
 * The phone position for the map: the GPS fix, the 20 s wait and the camera mode of
 * "Centre on me" (first tap centres, second tap follows, a pan stops following).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class LocationViewModel @Inject constructor(
    private val source: LocationSource,
    private val clock: MapClock,
) : ViewModel() {
    private val mode = MutableStateFlow(CameraMode.FREE)
    private val permission = MutableStateFlow(source.hasPermission())

    private sealed interface Event {
        data class Fix(val fix: LocationFix) : Event
        data class Searching(val searching: Boolean) : Event
        data object Start : Event
    }

    private val events = permission.flatMapLatest { granted ->
        if (!granted) {
            flowOf<Event?>(null)
        } else {
            merge<Event?>(
                flowOf(Event.Start),
                source.fixes().map { Event.Fix(it) }.catch { },
                source.searching().map { Event.Searching(it) }.catch { },
            )
        }
    }

    /** The one state of the location controls. */
    val uiState: StateFlow<LocationUiState> = flow {
        var lastFix: LocationFix? = null
        var current: LocationFix? = null
        var longWait = false
        emitAll(
            combine(events, mode) { event, m ->
                when (event) {
                    null -> return@combine LocationUiState.NoPermission
                    Event.Start -> lastFix = source.lastFix()
                    is Event.Searching -> longWait = event.searching
                    is Event.Fix -> {
                        current = event.fix
                        longWait = false
                    }
                }
                val fix = current
                if (fix != null) LocationUiState.Fixed(fix, m) else LocationUiState.Waiting(lastFix, longWait, m)
            },
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), LocationUiState.NoPermission)

    /** The age of [fix] now, in milliseconds. */
    fun ageMillis(fix: LocationFix): Long = (clock.nowMillis() - fix.timeMillis).coerceAtLeast(0L)

    /** Checks the permission again, for example after the system dialog. */
    fun refreshPermission() {
        permission.value = source.hasPermission()
    }

    /** "Centre on me": the first tap centres, the second follows. */
    fun onCentreTap() {
        mode.value = when (mode.value) {
            CameraMode.FREE -> CameraMode.CENTRED
            CameraMode.CENTRED, CameraMode.FOLLOW -> CameraMode.FOLLOW
        }
    }

    /** The user panned: the camera stops following. */
    fun onUserPan() {
        mode.value = CameraMode.FREE
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
