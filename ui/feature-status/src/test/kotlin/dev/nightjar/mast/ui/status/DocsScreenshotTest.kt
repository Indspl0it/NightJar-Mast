package dev.nightjar.mast.ui.status

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.ComponentCarrier
import dev.nightjar.mast.core.api.read.NeighbourCell
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.core.api.read.SimServices
import dev.nightjar.mast.core.api.read.StatusSummary
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NJ_DOCS_TALL_QUALIFIERS
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.test.njDocsScreenshot
import dev.nightjar.mast.ui.status.check.CheckFixtures
import dev.nightjar.mast.ui.status.check.ui.CheckContent
import dev.nightjar.mast.ui.status.check.ui.MuteSheetContent
import dev.nightjar.mast.ui.status.check.vm.CheckScreenState
import dev.nightjar.mast.ui.status.check.vm.CheckUiState
import dev.nightjar.mast.ui.status.check.vm.MuteChoice
import dev.nightjar.mast.ui.status.check.vm.MuteSheetState
import dev.nightjar.mast.ui.status.check.vm.MuteStep
import dev.nightjar.mast.ui.status.radio.ui.RadioContent
import dev.nightjar.mast.ui.status.radio.vm.RadioRules
import dev.nightjar.mast.ui.status.radio.vm.RadioUiState
import dev.nightjar.mast.ui.status.ui.StatusContent
import dev.nightjar.mast.ui.status.vm.RecordingNavigator
import dev.nightjar.mast.ui.status.vm.StatusFixtures
import dev.nightjar.mast.ui.status.vm.StatusRules
import dev.nightjar.mast.ui.status.vm.StatusUiState
import nightjar.contract.v1.NetType
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The images of the documentation website for the Status, Check and SIM screens: one phone screen each, in
 * the dark theme, through the shared harness. The state is fake and fixed: the test network 001-01, made-up
 * carriers and cells, and the clock of the design data.
 *
 * Plain test and verify runs skip this class. To write the images to `build/outputs/docs-screens/`, run the
 * record task with a filter on this class, then the website copy script.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], qualifiers = DesignFixtures.QUALIFIERS)
class DocsScreenshotTest {
    @get:Rule
    val screenshots = NjScreenshotRule()

    private val fx = StatusFixtures
    private val cf = CheckFixtures

    /** The made-up carrier of each SIM. The shared fixtures carry other names for the existing goldens. */
    private val carriers: Map<SimSlot, String> = mapOf(fx.SIM_1 to CARRIER_1, fx.SIM_2 to CARRIER_2)

    private fun withCarriers(summary: StatusSummary): StatusSummary =
        summary.copy(sims = summary.sims.map { it.copy(carrierName = carriers[it.sim]) })

    private fun day(): TimelineDay = fx.day().let { day ->
        day.copy(tracks = day.tracks.map { it.copy(carrierName = carriers[it.sim]) })
    }

    /** The screen state of [summary], built as the shared fixture builds it, with the made-up carriers. */
    private fun state(summary: StatusSummary): StatusUiState = StatusRules.build(
        summary = withCarriers(summary),
        week = StatusRules.week(
            days = (6 downTo 0).map { back -> fx.TODAY.minusDays(back.toLong()) to (if (back == 0) day() else null) },
            nowMs = fx.NOW_MS,
            today = fx.TODAY,
        ),
        health = fx.health(),
        radio = listOf(fx.SIM_1, fx.SIM_2).associateWith { sim ->
            StatusRules.radioOf(fx.live(sim).copy(carrierName = carriers[sim]), fx.samples(sim), fx.NOW_MS)
        },
        guard = fx.guard(),
        off = emptySet(),
        todayDate = fx.TODAY,
        nowMs = fx.NOW_MS,
        lockdown = false,
    )

    private fun status(name: String, state: StatusUiState) = screenshots.njDocsScreenshot(name) {
        StatusContent(state, RecordingNavigator(), zone = fx.ZONE)
    }

    @Test
    fun statusClear() = status("status-clear", state(fx.allClear()))

    @Test
    fun statusSuspicious() = status("status-suspicious", state(fx.watch()))

    @Test
    fun statusAlert() = status("status-alert", state(fx.attack()))

    @Test
    @Config(sdk = [DesignFixtures.SDK], qualifiers = NJ_DOCS_TALL_QUALIFIERS)
    fun statusClearWhole() = screenshots.njDocsScreenshot("status-clear-whole", tall = true) {
        StatusContent(state(fx.allClear()), RecordingNavigator(), zone = fx.ZONE)
    }

    // The Check screen of one check family.

    private val flagged = CheckScreenState(
        CheckUiState.Ready(
            cf.model(
                detail = cf.detail(state = CheckState.FLAGGED, incidents = listOf(IncidentId(1), IncidentId(2))),
                incidents = cf.INCIDENTS,
                rates = true,
            ),
        ),
        false,
    )

    private fun check(name: String, state: CheckScreenState, tall: Boolean = false) =
        screenshots.njDocsScreenshot(name, tall = tall) {
            CheckContent(state, CheckKind.IDENTITY_REQUESTS, RecordingNavigator(), zone = fx.ZONE)
        }

    @Test
    fun checkClear() = check("check-clear", CheckScreenState(CheckUiState.Ready(cf.model()), false))

    @Test
    fun checkFlagged() = check("check-flagged", flagged)

    @Test
    @Config(sdk = [DesignFixtures.SDK], qualifiers = NJ_DOCS_TALL_QUALIFIERS)
    fun checkFlaggedWhole() = check("check-flagged-whole", flagged, tall = true)

    @Test
    fun checkMuteSheet() = screenshots.njDocsScreenshot("check-mute-sheet") {
        MuteSheetContent(
            MuteSheetState(CheckKind.IDENTITY_REQUESTS, MuteChoice.ONE_HOUR, MuteStep.IDLE, true, fx.NOW_MS, fx.ZONE),
            onChoose = {},
            onSave = {},
            onDismiss = {},
        )
    }

    // The SIM screen. Synthetic radio values: band, channel and physical cell numbers only, no cell identity.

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

    private val neighbours = listOf(
        NeighbourCell(NetType.NET_TYPE_NR_NSA, band = "n78", pci = 113, rsrp = -101.0),
        NeighbourCell(NetType.NET_TYPE_LTE, band = "B3", pci = 7, rsrp = -108.0),
    )

    private fun simLive(services: SimServices? = null): RadioUiState {
        val radio = RadioLive(
            sim = fx.SIM_1,
            carrierName = CARRIER_1,
            serving = serving,
            encrypted = true,
            carriers = listOf(
                ComponentCarrier(NetType.NET_TYPE_NR_NSA, band = "n78", bandwidthKhz = 100_000, primary = true),
                ComponentCarrier(NetType.NET_TYPE_LTE, band = "B3", bandwidthKhz = 20_000),
            ),
            neighbours = neighbours,
            updatedMs = fx.NOW_MS,
        )
        val window = TimeSpan(fx.NOW_MS - HOUR_MS, fx.NOW_MS)
        val model = RadioRules.model(radio, fx.samples(fx.SIM_1), window, true, day(), fx.ZONE, fx.NOW_MS)
        return RadioUiState.Live(if (services == null) model else model.copy(services = services))
    }

    @Test
    fun sim() = screenshots.njDocsScreenshot("sim") {
        RadioContent(simLive(), 1, RecordingNavigator(), zone = fx.ZONE)
    }

    @Test
    @Config(sdk = [DesignFixtures.SDK], qualifiers = NJ_DOCS_TALL_QUALIFIERS)
    fun simWhole() = screenshots.njDocsScreenshot("sim-whole", tall = true) {
        val services = SimServices(fx.SIM_1, callForwarding = true, simAppsChanged = true, voicemailChanged = false)
        RadioContent(simLive(services), 1, RecordingNavigator(), zone = fx.ZONE)
    }

    @Test
    fun simUnavailable() = screenshots.njDocsScreenshot("sim-unavailable") {
        RadioContent(RadioUiState.Unavailable(2), 2, RecordingNavigator(), zone = fx.ZONE)
    }

    private companion object {
        const val HOUR_MS = 60L * 60 * 1000
        const val CARRIER_1 = "Test Net"
        const val CARRIER_2 = "Test Net 2"
    }
}
