package dev.nightjar.mast.ui.health

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.health.state.modemdown.ModemDownHealthCard
import dev.nightjar.mast.ui.health.state.modemdown.ModemDownView
import dev.nightjar.mast.ui.health.state.storekey.StartFreshStep
import dev.nightjar.mast.ui.health.state.storekey.StoreKeyLostHealthCard
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the cards that the Monitoring screen shows in its banner slot: the paused-decoding banner
 * and the lost store key banner. Each is in the shared matrix (dark and light). The states are synthetic.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1400dp-xxhdpi")
class HealthStateCardsScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = null) {
            Column(
                modifier = Modifier.padding(NjMastTheme.spacing.screenSide),
                verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.screenGap),
            ) { content() }
        }

    @Test
    fun modemDownLinkStopped() = golden("health_card_modem_down") {
        ModemDownHealthCard(ModemDownView.LinkStopped, busy = false, onRestart = {}, onExtract = null)
    }

    @Test
    fun modemDownBusy() = golden("health_card_modem_down_busy") {
        ModemDownHealthCard(ModemDownView.LinkStopped, busy = true, onRestart = {}, onExtract = null)
    }

    @Test
    fun modemTableMismatch() = golden("health_card_modem_table") {
        ModemDownHealthCard(
            ModemDownView.TableMismatch(canExtract = true),
            busy = false,
            onRestart = null,
            onExtract = {},
        )
    }

    @Test
    fun storeKeyLost() = golden("health_card_store_key_lost") {
        StoreKeyLostHealthCard(StartFreshStep.READY, onStartFresh = {})
    }

    @Test
    fun storeKeyLostRunning() = golden("health_card_store_key_lost_running") {
        StoreKeyLostHealthCard(StartFreshStep.RUNNING, onStartFresh = {})
    }

    @Test
    fun storeKeyLostNotAuthorized() = golden("health_card_store_key_lost_not_authorized") {
        StoreKeyLostHealthCard(StartFreshStep.NOT_AUTHORIZED, onStartFresh = {})
    }

    @Test
    fun storeKeyLostFailed() = golden("health_card_store_key_lost_failed") {
        StoreKeyLostHealthCard(StartFreshStep.FAILED, onStartFresh = {})
    }
}
