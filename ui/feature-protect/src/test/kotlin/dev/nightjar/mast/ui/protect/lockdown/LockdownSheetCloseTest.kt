package dev.nightjar.mast.ui.protect.lockdown

import android.app.Application
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.protect.RecordingPolicyEngine
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The lockdown sheet closes only when the Lockdown is saved during this opening. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class LockdownSheetCloseTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var closes = 0

    private fun open(model: LockdownViewModel) {
        composeRule.setContent {
            NjMastTheme { LockdownSheetHost(route = Route.LockdownSheet(), onClose = { closes++ }, viewModel = model) }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun aModelThatAlreadyFinishedALockdownDoesNotCloseTheNewOpening() {
        val model = LockdownViewModel(null, RecordingPolicyEngine())
        model.onLockDown()
        composeRule.waitForIdle()

        open(model)

        assertThat(closes).isEqualTo(0)
        assertThat(model.uiState.value.done).isFalse()
    }

    @Test
    fun theSheetClosesOnceWhenTheLockdownIsSavedDuringThisOpening() {
        val engine = RecordingPolicyEngine()
        val model = LockdownViewModel(null, engine)
        open(model)
        assertThat(closes).isEqualTo(0)

        composeRule.runOnIdle { model.onLockDown() }
        composeRule.waitForIdle()

        assertThat(engine.lockdowns).hasSize(1)
        assertThat(closes).isEqualTo(1)
    }
}
