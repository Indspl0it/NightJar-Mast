package dev.nightjar.mast.ui.status.radio

import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.ComponentCarrier
import dev.nightjar.mast.core.api.read.NeighbourCell
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NjComposeRule
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.status.radio.ui.RadioContent
import dev.nightjar.mast.ui.status.radio.vm.RadioRules
import dev.nightjar.mast.ui.status.radio.vm.RadioUiState
import dev.nightjar.mast.ui.status.vm.RecordingNavigator
import dev.nightjar.mast.ui.status.vm.StatusFixtures
import kotlin.test.assertEquals
import nightjar.contract.v1.NetType
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** SIM detail: the title, the timeline link and the neighbour cell texts, with fake and fixed data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], qualifiers = "en-rGB-w390dp-h1800dp-xxhdpi")
class RadioScreenTest {
    @get:Rule
    val rule = NjComposeRule()
    private val compose get() = rule.compose

    private val fx = StatusFixtures

    private val serving = CellSample(
        tsMs = fx.NOW_MS,
        sim = fx.SIM_1,
        netType = NetType.NET_TYPE_NR_NSA,
        band = "n78",
        arfcn = 627_264,
        pci = 112,
        rsrp = -92.0,
        rsrq = -11.0,
        sinr = 13.0,
        screenOn = true,
    )

    private fun radio(neighbours: List<NeighbourCell> = emptyList()) = RadioLive(
        sim = fx.SIM_1,
        carrierName = "Carrier A",
        serving = serving,
        encrypted = true,
        carriers = listOf(
            ComponentCarrier(NetType.NET_TYPE_NR_NSA, band = "n78", bandwidthKhz = 100_000, primary = true),
            ComponentCarrier(NetType.NET_TYPE_LTE, band = "B3", bandwidthKhz = 20_000),
        ),
        neighbours = neighbours,
        updatedMs = fx.NOW_MS,
    )

    private fun live(
        neighbours: List<NeighbourCell> = emptyList(),
        proven: Boolean = false,
        history: List<CellSample> = fx.samples(fx.SIM_1),
        withDay: Boolean = true,
    ): RadioUiState.Live {
        val window = TimeSpan(fx.NOW_MS - HOUR_MS, fx.NOW_MS)
        return RadioUiState.Live(
            RadioRules.model(radio(neighbours), history, window, proven, if (withDay) fx.day() else null, fx.ZONE, fx.NOW_MS),
        )
    }

    @Test
    fun theTitleNamesTheSimAndTheCarrierAndTheTimelineOpens() {
        val navigator = RecordingNavigator()
        compose.setContent {
            NjMastTheme(dark = true) { RadioContent(live(), 1, navigator, zone = fx.ZONE) }
        }
        compose.onNodeWithText("SIM 1 · Carrier A").assertExists()
        compose.onNodeWithContentDescription("Timeline").performClick()
        assertEquals(listOf<Route>(Route.Timeline(simSlot = 0)), navigator.routes)
    }

    @Test
    fun withoutASourceTheScreenSaysSo() {
        compose.setContent {
            NjMastTheme(dark = true) { RadioContent(RadioUiState.Unavailable(2), 2, RecordingNavigator()) }
        }
        compose.onNodeWithText("SIM 2").assertExists()
        compose.onNodeWithText("No radio data source on this phone.").assertExists()
    }

    @Test
    fun neighboursThatThePhoneDoesNotExposeAreNotVisibleNotEmpty() {
        compose.setContent {
            NjMastTheme(dark = true) { RadioContent(live(proven = false), 1, RecordingNavigator(), zone = fx.ZONE) }
        }
        compose.onNodeWithText("Neighbour cells are not visible on this phone.").assertExists()
    }

    private companion object {
        const val HOUR_MS = 60L * 60 * 1000
    }
}
