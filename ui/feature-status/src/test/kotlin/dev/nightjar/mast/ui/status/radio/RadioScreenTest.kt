package dev.nightjar.mast.ui.status.radio

import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.ComponentCarrier
import dev.nightjar.mast.core.api.read.NeighbourCell
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.core.api.read.SimServices
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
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

/** SIM detail: one golden per state through the shared harness (dark and light), fake and fixed data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], qualifiers = "en-rGB-w390dp-h1800dp-xxhdpi")
class RadioScreenTest {
    @get:Rule
    val screenshots = NjScreenshotRule()
    private val compose get() = screenshots.compose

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
        carrierName = "Airtel",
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

    private val neighbourCells = listOf(
        NeighbourCell(NetType.NET_TYPE_NR_NSA, band = "n78", pci = 113, rsrp = -101.0),
        NeighbourCell(NetType.NET_TYPE_LTE, band = "B3", pci = 7, rsrp = -108.0),
    )

    @Test
    fun theTitleNamesTheSimAndTheCarrierAndTheTimelineOpens() {
        val navigator = RecordingNavigator()
        compose.setContent {
            NjMastTheme(dark = true) { RadioContent(live(), 1, navigator, zone = fx.ZONE) }
        }
        compose.onNodeWithText("SIM 1 · Airtel").assertExists()
        compose.onNodeWithContentDescription("Timeline").performClick()
        assertEquals(listOf<Route>(Route.Timeline(simSlot = 0)), navigator.routes)
    }

    @Test
    fun withoutASourceTheScreenSaysSo() {
        compose.setContent {
            NjMastTheme(dark = true) { RadioContent(RadioUiState.Unavailable(2), 2, RecordingNavigator()) }
        }
        compose.onNodeWithText("SIM 2").assertExists()
        compose.onNodeWithText("Radio data source on this phone: none.").assertExists()
    }

    @Test
    fun neighboursThatThePhoneDoesNotExposeAreNotVisibleNotEmpty() {
        compose.setContent {
            NjMastTheme(dark = true) { RadioContent(live(proven = false), 1, RecordingNavigator(), zone = fx.ZONE) }
        }
        compose.onNodeWithText("Neighbour towers are not visible on this phone.").assertExists()
    }

    private fun golden(name: String, value: RadioUiState, sim: Int = 1, width: Dp = 390.dp) =
        screenshots.njScreenshot(name, width = width, height = TALL) {
            RadioContent(value, sim, RecordingNavigator(), zone = fx.ZONE)
        }

    @Test
    fun goldenLive() = golden("radio", live(neighbours = neighbourCells, proven = true))

    @Test
    fun goldenSimServices() = golden(
        "radio_sim_services",
        live(neighbours = neighbourCells, proven = true).let {
            RadioUiState.Live(it.radio.copy(services = SimServices(fx.SIM_1, callForwarding = true, simAppsChanged = true, voicemailChanged = false)))
        },
    )

    @Test
    fun goldenSimServicesNotSeen() = golden(
        "radio_sim_services_not_seen",
        live(proven = true).let { RadioUiState.Live(it.radio.copy(services = SimServices(fx.SIM_1))) },
    )

    @Test
    fun goldenNeighboursNotVisible() = golden("radio_neighbours_not_visible", live(proven = false))

    @Test
    fun goldenNoNeighboursHeard() = golden("radio_neighbours_none", live(proven = true))

    @Test
    fun goldenNoSignalHistory() = golden("radio_no_history", live(history = emptyList(), withDay = false))

    @Test
    fun goldenStale() = golden("radio_stale", live().let { RadioUiState.Live(it.radio.copy(stale = true)) })

    @Test
    fun goldenUnavailable() = golden("radio_unavailable", RadioUiState.Unavailable(2), sim = 2)

    @Test
    fun goldenNoSim() = golden("radio_no_sim", RadioUiState.NoSim(2), sim = 2)

    @Test
    fun goldenNoData() = golden("radio_no_data", RadioUiState.NoData(2), sim = 2)

    @Test
    fun goldenLoading() = golden("radio_loading", RadioUiState.Loading)

    @Test
    fun goldenSmallPhone() = golden("radio_small", live(neighbours = neighbourCells, proven = true), width = 360.dp)

    @Test
    @Config(sdk = [DesignFixtures.SDK], qualifiers = "en-rGB-w840dp-h2000dp-xxhdpi")
    fun goldenTablet() = golden("radio_tablet", live(neighbours = neighbourCells, proven = true), width = 840.dp)

    private companion object {
        const val HOUR_MS = 60L * 60 * 1000
        val TALL = 1800.dp
    }
}
