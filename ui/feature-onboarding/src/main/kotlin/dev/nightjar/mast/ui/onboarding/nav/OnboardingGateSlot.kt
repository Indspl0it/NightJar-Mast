package dev.nightjar.mast.ui.onboarding.nav

import androidx.compose.runtime.Composable
import dev.nightjar.mast.core.api.ui.StateSlotKey
import dev.nightjar.mast.core.api.ui.StateSlotProvider
import dev.nightjar.mast.ui.onboarding.di.FirstRunStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The first-run gate. It fills the Status content slot with the onboarding flow until the
 * first-run flag is stored.
 *
 * The shell always starts on Status. While the flag is not stored, this slot is visible, so the
 * user sees Welcome first. When the level is written, the gate stores the flag, the slot hides, and
 * the Status content shows in place: Status is then the only back stack entry. System back on
 * Welcome leaves Status, so the shell closes the app without storing the flag.
 *
 * @param scope a long-lived scope for the flag write, so leaving the screen cannot cancel it.
 */
class OnboardingGateSlot(
    private val store: FirstRunStore,
    private val scope: CoroutineScope,
) : StateSlotProvider {
    override val id: String = "onboarding.first_run"
    override val slot: StateSlotKey = StateSlotKey.STATUS_CONTENT

    /** Below the emergency states only: an emergency screen still shows over onboarding. */
    override val priority: Int = PRIORITY

    override val visible: Flow<Boolean> = store.complete.map { complete -> !complete }

    @Composable
    override fun Content() {
        OnboardingFlow(
            start = OnboardingStep.WELCOME,
            replay = false,
            onFinished = { scope.launch { store.markComplete() } },
            // Back on Welcome is not handled by the flow, so this never runs in the first run.
            onLeave = {},
        )
    }

    private companion object {
        /** Above every other provider in the slot, so the first-run flow is always shown first. */
        const val PRIORITY: Int = Int.MAX_VALUE - 1
    }
}
