package dev.nightjar.mast.app.nav

import android.app.Application
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import dev.nightjar.mast.R
import dev.nightjar.mast.store.lock.AuthResult
import dev.nightjar.mast.store.lock.LockState
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ShellLockGateTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var lockState by mutableStateOf<LockState>(LockState.Locked)
    private var credentialSetup by mutableStateOf(CredentialSetup.READY)
    private var unlockCalls = 0
    private var settingsCalls = 0
    private var contentCompositions = 0
    private var contentDisposals = 0
    private var contentClicks = 0
    private var context: Context? = null

    private fun setGate() {
        composeRule.setContent {
            NjMastTheme {
                context = LocalContext.current
                ShellLockGate(
                    lockState = lockState,
                    credentialSetup = credentialSetup,
                    onUnlock = { unlockCalls++ },
                    onOpenSecuritySettings = { settingsCalls++ },
                ) {
                    contentCompositions++
                    DisposableEffect(Unit) { onDispose { contentDisposals++ } }
                    Box(Modifier.fillMaxSize().testTag("app-content").clickable { contentClicks++ })
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun string(id: Int): String = checkNotNull(context).getString(id)

    @Test
    fun lockedColdStartShowsOnlyTheCoverAndAsksOnce() {
        setGate()

        composeRule.onNodeWithTag(LOCK_COVER_TAG).assertExists()
        composeRule.onNodeWithTag("app-content").assertDoesNotExist()
        assertEquals(0, contentCompositions)
        composeRule.runOnIdle { assertEquals(1, unlockCalls) }
    }

    @Test
    fun unlockButtonAsksAgain() {
        setGate()

        composeRule.onNodeWithText(string(R.string.app_lock_unlock)).performClick()

        composeRule.runOnIdle { assertEquals(2, unlockCalls) }
    }

    @Test
    fun unlockShowsTheContent() {
        setGate()

        composeRule.runOnIdle { lockState = LockState.Unlocked }

        composeRule.onNodeWithTag("app-content").assertExists()
        composeRule.onNodeWithTag(LOCK_COVER_TAG).assertDoesNotExist()
    }

    @Test
    fun relockCoversTheContentWithoutRemovingIt() {
        setGate()
        composeRule.runOnIdle { lockState = LockState.Unlocked }
        composeRule.onNodeWithTag("app-content").assertExists()

        composeRule.runOnIdle { lockState = LockState.Locked }

        composeRule.onNodeWithTag(LOCK_COVER_TAG).assertExists()
        // The content stays composed, but accessibility services cannot reach it.
        composeRule.onNodeWithTag("app-content").assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(0, contentDisposals) }
        composeRule.runOnIdle { assertEquals(2, unlockCalls) }
    }

    @Test
    fun theCoverKeepsEveryTouchFromTheContentBelow() {
        setGate()
        composeRule.runOnIdle { lockState = LockState.Unlocked }
        // Control: with no cover, a tap at the corner reaches the content.
        composeRule.onNodeWithTag(LOCK_CONTENT_TAG).performTouchInput { click(Offset(1f, 1f)) }
        composeRule.runOnIdle { assertEquals(1, contentClicks) }

        composeRule.runOnIdle { lockState = LockState.Locked }
        composeRule.onNodeWithTag(LOCK_COVER_TAG).performTouchInput { click(Offset(1f, 1f)) }
        composeRule.onNodeWithTag(LOCK_COVER_TAG).performTouchInput { swipeDown() }

        composeRule.runOnIdle { assertEquals(1, contentClicks) }
    }

    @Test
    fun lockOffShowsTheContentAndNeverAsks() {
        lockState = LockState.Off
        setGate()

        composeRule.onNodeWithTag("app-content").assertExists()
        composeRule.onNodeWithTag(LOCK_COVER_TAG).assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(0, unlockCalls) }
    }

    @Test
    fun missingEnrolmentAsksForAScreenLockAndNeverPrompts() {
        assertSetupCover(CredentialSetup.ENROLL)
    }

    @Test
    fun missingScreenLockAsksForAScreenLockAndNeverPrompts() {
        assertSetupCover(CredentialSetup.SET_SCREEN_LOCK)
    }

    private fun assertSetupCover(setup: CredentialSetup) {
        credentialSetup = setup
        setGate()

        composeRule.onNodeWithText(string(R.string.app_lock_setup_body)).assertExists()
        composeRule.onNodeWithText(string(R.string.app_lock_unlock)).assertDoesNotExist()
        composeRule.onNodeWithTag("app-content").assertDoesNotExist()
        composeRule.onNodeWithText(string(R.string.app_lock_setup_open_settings)).performClick()
        composeRule.runOnIdle {
            assertEquals(0, unlockCalls)
            assertEquals(1, settingsCalls)
        }
    }

    @Test
    fun credentialThatBecomesReadyAsksOnceAndKeepsTheLock() {
        credentialSetup = CredentialSetup.SET_SCREEN_LOCK
        setGate()
        composeRule.runOnIdle { assertEquals(0, unlockCalls) }

        // The user sets a screen lock in Settings. The activity reads the setup again on start.
        composeRule.runOnIdle { credentialSetup = CredentialSetup.READY }

        composeRule.onNodeWithText(string(R.string.app_lock_unlock)).assertExists()
        composeRule.onNodeWithTag("app-content").assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(1, unlockCalls) }
    }

    @Test
    fun tryShowsBothButtonsAndPromptsOnce() {
        credentialSetup = CredentialSetup.TRY
        setGate()

        composeRule.onNodeWithText(string(R.string.app_lock_limit)).assertExists()
        composeRule.onNodeWithText(string(R.string.app_lock_unlock)).assertExists()
        composeRule.onNodeWithText(string(R.string.app_lock_setup_open_settings)).assertExists()
        composeRule.onNodeWithTag("app-content").assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(1, unlockCalls) }

        composeRule.onNodeWithText(string(R.string.app_lock_setup_open_settings)).performClick()
        composeRule.runOnIdle {
            assertEquals(1, settingsCalls)
            assertEquals(1, unlockCalls)
        }
        composeRule.onNodeWithText(string(R.string.app_lock_unlock)).performClick()
        composeRule.runOnIdle { assertEquals(2, unlockCalls) }
    }

    @Test
    fun tryThatTurnsOutUnavailableShowsTheSetupText() {
        credentialSetup = CredentialSetup.TRY
        setGate()
        composeRule.runOnIdle { assertEquals(1, unlockCalls) }

        // The prompt reported unavailable, so the activity moves the state to screen lock setup.
        composeRule.runOnIdle { credentialSetup = setupAfterPrompt(CredentialSetup.TRY, AuthResult.Unavailable) }

        composeRule.onNodeWithText(string(R.string.app_lock_setup_body)).assertExists()
        composeRule.onNodeWithText(string(R.string.app_lock_unlock)).assertDoesNotExist()
        composeRule.onNodeWithText(string(R.string.app_lock_setup_open_settings)).assertExists()
        composeRule.onNodeWithTag("app-content").assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(1, unlockCalls) }
    }

    @Test
    fun readyCredentialShowsTheUnlockButtonNotTheSettingsButton() {
        setGate()

        composeRule.onNodeWithText(string(R.string.app_lock_limit)).assertExists()
        composeRule.onNodeWithText(string(R.string.app_lock_setup_open_settings)).assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(0, settingsCalls) }
    }
}
