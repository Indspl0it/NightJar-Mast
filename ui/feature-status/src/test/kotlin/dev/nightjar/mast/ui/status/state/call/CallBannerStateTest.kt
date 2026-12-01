package dev.nightjar.mast.ui.status.state.call

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.cash.turbine.test
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CallBannerStateTest {

    @get:Rule
    val compose = createComposeRule()

    private class TestCalls(initial: CallActivity = CallActivity.IDLE) : CallContext {
        val mutable = MutableStateFlow(initial)
        override val state: StateFlow<CallActivity> = mutable.asStateFlow()
        override val ended: SharedFlow<Unit> = MutableSharedFlow<Unit>().asSharedFlow()
    }

    @Test
    fun showsForACallAndForAnEmergencyCallAndHidesWhenIdle() = runTest {
        val calls = TestCalls()
        val provider = CallBannerProvider(calls)

        provider.visible.test {
            assertEquals(false, awaitItem())
            calls.mutable.value = CallActivity.CALL
            assertEquals(true, awaitItem())
            // A call that turns into an emergency call keeps the banner: no new value.
            calls.mutable.value = CallActivity.EMERGENCY_CALL
            expectNoEvents()
            calls.mutable.value = CallActivity.IDLE
            assertEquals(false, awaitItem())
        }
    }

    @Test
    fun theSlotIsTheStatusBanner() {
        val provider = CallBannerProvider(TestCalls())
        assertEquals("call", provider.id)
        assertEquals(450, provider.priority)
    }

    @Test
    fun theToggleFoldsAndOpensTheNote() {
        val provider = CallBannerProvider(TestCalls(CallActivity.CALL))
        compose.setContent { NjMastTheme(dark = false) { provider.Content() } }

        val body = "NightJar changes nothing during a call. Monitoring keeps running."
        compose.onNodeWithText("Call active").assertExists()
        compose.onNodeWithText(body).assertExists()

        compose.onNodeWithContentDescription("Fold").performClick()
        compose.onNodeWithText(body).assertDoesNotExist()
        compose.onNodeWithContentDescription("Expand").assertExists()

        compose.onNodeWithContentDescription("Expand").performClick()
        compose.onNodeWithText(body).assertExists()
        compose.onNodeWithContentDescription("Fold").assertExists()
    }
}
