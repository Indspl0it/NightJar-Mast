package dev.nightjar.mast.ui.onboarding.check.module

import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the boot module Install hand-off in the shared matrix (dark and light): ready, no installer in
 * this build, working, installed and installed with a restart needed. The failed state has its own goldens.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class BootModuleInstallScreenshotTest {
    @get:Rule
    val screenshots = NjScreenshotRule()

    private fun golden(name: String, state: ModuleInstallUiState, present: Boolean? = false) =
        screenshots.njScreenshot("boot_module_install_$name", height = null) {
            BootModuleInstallAction(state = state, present = present, onInstall = {}, onDismiss = {})
        }

    @Test
    fun ready() = golden("ready", ModuleInstallUiState.Ready)

    @Test
    fun notAvailable() = golden("not_available", ModuleInstallUiState.NotAvailable)

    @Test
    fun working() = golden("working", ModuleInstallUiState.Working)

    @Test
    fun installed() = golden("installed", ModuleInstallUiState.Installed(restartNeeded = false), present = true)

    @Test
    fun installedRestartNeeded() =
        golden("installed_restart", ModuleInstallUiState.Installed(restartNeeded = true), present = true)
}
