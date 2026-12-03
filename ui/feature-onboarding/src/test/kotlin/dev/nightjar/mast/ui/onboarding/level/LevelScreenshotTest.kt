package dev.nightjar.mast.ui.onboarding.level

import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the level choice in the shared matrix (dark and light): the design state, unknown towers not yet
 * proven, saving, and a failed save. The failed state carries a raw code on purpose: the screen must show its plain sentence only.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h1200dp-xxhdpi")
class LevelScreenshotTest {
    @get:Rule
    val screenshots = NjScreenshotRule()

    private val base = LevelUiState(LevelPolicies.options(), Level.GUARD, unknownTowersProven = true)

    private fun golden(name: String, state: LevelUiState) =
        screenshots.njScreenshot("level_$name", height = 1200.dp) {
            LevelContent(state, {}, {}, {}, animate = false)
        }

    @Test
    fun default() = golden("default", base)

    @Test
    fun detect() = golden("detect", base.copy(selected = Level.WATCH))

    @Test
    fun lockdown() = golden("lockdown", base.copy(selected = Level.LOCKDOWN))

    @Test
    fun unproven() = golden("unproven", base.copy(unknownTowersProven = false))

    @Test
    fun saving() = golden("saving", base.copy(saving = true))

    @Test
    fun failed() = golden("failed", base.copy(error = "did_not_run"))
}
