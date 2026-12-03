package dev.nightjar.mast.app.nav

import android.app.Application
import androidx.compose.material3.Text
import dev.nightjar.mast.store.lock.LockState
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the app lock cover in the shared matrix (dark and light), one for each kind of credential
 * setup: the prompt is ready, the prompt may still work, no credential is enrolled, and no screen lock is
 * set. The app is locked from a cold start in all four, so no content is behind the cover. The fake unlock
 * does nothing.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], application = Application::class, qualifiers = DesignFixtures.QUALIFIERS)
class ShellLockCoverScreenshotTest {
    @get:Rule
    val screenshots = NjScreenshotRule()

    private fun cover(name: String, setup: CredentialSetup) = screenshots.njScreenshot("app_lock_cover_$name") {
        ShellLockGate(
            lockState = LockState.Locked,
            credentialSetup = setup,
            onUnlock = {},
            onOpenSecuritySettings = {},
        ) {
            Text("The app content")
        }
    }

    @Test
    fun ready() = cover("ready", CredentialSetup.READY)

    @Test
    fun mayStillWork() = cover("try", CredentialSetup.TRY)

    @Test
    fun noCredentialEnrolled() = cover("enroll", CredentialSetup.ENROLL)

    @Test
    fun noScreenLock() = cover("set_screen_lock", CredentialSetup.SET_SCREEN_LOCK)
}
