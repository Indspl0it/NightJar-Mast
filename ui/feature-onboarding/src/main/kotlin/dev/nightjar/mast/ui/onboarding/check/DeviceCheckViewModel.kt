package dev.nightjar.mast.ui.onboarding.check

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckRules
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckSource
import dev.nightjar.mast.ui.onboarding.check.model.DeviceCheckUiState
import dev.nightjar.mast.ui.onboarding.check.model.DeviceInfo
import dev.nightjar.mast.ui.onboarding.check.model.PermissionStates
import dev.nightjar.mast.ui.onboarding.check.model.ProbeSnapshot
import java.util.Optional
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * The device check: the probe result, the root grant, the permissions and the add-ons, as one
 * [uiState].
 *
 * The probe source is optional. When this build has none, the state says so and Continue stays
 * open (root is not known, so it is not refused). A probe flow that fails gives the "Couldn't
 * check this phone" state.
 */
@HiltViewModel
class DeviceCheckViewModel internal constructor(
    private val source: DeviceCheckSource?,
    private val device: DeviceInfo,
) : ViewModel() {

    @Inject
    constructor(
        source: Optional<DeviceCheckSource>,
    ) : this(source.orElse(null), currentDevice())

    private val permissions = MutableStateFlow(PermissionStates(notifications = false, location = false))

    private val probe = source?.probe?.catch { e ->
        if (e is CancellationException) throw e
        emit(ProbeSnapshot.Failed(e.message))
    } ?: flowOf(null)

    /** The screen state. */
    val uiState: StateFlow<DeviceCheckUiState> = combine(probe, permissions) { snapshot, granted ->
        DeviceCheckRules.build(snapshot, granted, device)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
        initialValue = DeviceCheckRules.build(
            if (source == null) null else ProbeSnapshot.Running,
            permissions.value,
            device,
        ),
    )

    /** The screen reports the Android permission states, at start and after each request. */
    fun onPermissions(states: PermissionStates) {
        permissions.value = states
    }

    /** Asks for root. The result arrives through the probe. */
    fun grantRoot() {
        val probeSource = source ?: return
        viewModelScope.launch { runSafely { probeSource.requestRoot() } }
    }

    /** Runs the probe again. */
    fun retry() {
        val probeSource = source ?: return
        viewModelScope.launch { runSafely { probeSource.rerun() } }
    }

    private suspend fun runSafely(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            // The probe flow reports the state. A failed request leaves the rows as they are.
            return
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L

        fun currentDevice(): DeviceInfo {
            val maker = Build.MANUFACTURER.orEmpty().trim()
            val model = Build.MODEL.orEmpty().trim()
            val name = if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model".trim()
            return DeviceInfo(phoneName = name.ifBlank { Build.DEVICE.orEmpty() }, build = Build.DISPLAY.orEmpty())
        }
    }
}
