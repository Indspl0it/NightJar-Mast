package dev.nightjar.mast.ui.protect.rules

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.read.MapTower
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TowerDetail
import dev.nightjar.mast.core.api.read.TowerFilter
import dev.nightjar.mast.core.api.read.TowerReader
import dev.nightjar.mast.core.api.read.TowerRef
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.protect.R
import dev.nightjar.mast.ui.protect.rules.untrusted.CellGeneration
import dev.nightjar.mast.ui.protect.rules.untrusted.UntrustedCellsScreen
import dev.nightjar.mast.ui.protect.rules.untrusted.UntrustedCellsUiState
import dev.nightjar.mast.ui.protect.rules.untrusted.UntrustedCellsViewModel
import dev.nightjar.mast.ui.protect.rules.untrusted.untrustedCellOf
import dev.nightjar.mast.ui.protect.rules.wifi.VOWIFI_ALLOWED
import dev.nightjar.mast.ui.protect.rules.wifi.VOWIFI_FAMILIAR_ONLY
import dev.nightjar.mast.ui.protect.rules.wifi.VOWIFI_OFF
import dev.nightjar.mast.ui.protect.rules.wifi.choiceRes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import nightjar.contract.v1.NetType
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The untrusted cells model and screen, and the wording of the Wi-Fi calling choices. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1400dp-xxhdpi")
class RulesNewScreensTest {
    @get:Rule val screenshots = NjScreenshotRule()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = 900.dp) { content() }

    private fun tower(key: String, state: TowerState?) =
        MapTower(TowerRef(cellKey = key, netType = NetType.NET_TYPE_GSM, state = state))

    private class Towers(private val list: Flow<List<MapTower>>) : TowerReader {
        override fun tower(cellKey: String): Flow<TowerDetail?> = flowOf(null)
        override fun towers(filter: TowerFilter, span: TimeSpan): Flow<List<MapTower>> = list
    }

    @Test
    fun `each Wi-Fi calling value has its own label, so none reads inverted`() {
        assertThat(choiceRes(null)).isEqualTo(R.string.rules_wifi_choice_level)
        assertThat(choiceRes(VOWIFI_FAMILIAR_ONLY)).isEqualTo(R.string.rules_wifi_choice_familiar)
        // The stored value "off" means the Wi-Fi calling kill switch is off: Wi-Fi calling works everywhere.
        assertThat(choiceRes(VOWIFI_ALLOWED)).isEqualTo(R.string.rules_wifi_choice_allowed)
        assertThat(choiceRes(VOWIFI_OFF)).isEqualTo(R.string.rules_wifi_choice_off)
        assertThat(choiceRes("unknown_value")).isEqualTo(R.string.rules_wifi_choice_other)
    }

    @Test
    fun `a global key gives the cell ID and the PLMN and a local key gives the channel`() {
        val global = untrustedCellOf(CellKeys.global("gsm", "001", "01", 4_321L, 50_117L))
        assertThat(global.generation).isEqualTo(CellGeneration.G2)
        assertThat(global.cellId).isEqualTo("50117")
        assertThat(global.plmn).isEqualTo("001-01")
        assertThat(global.arfcn).isNull()
        val local = untrustedCellOf(CellKeys.local("lte", 1_300, 211))
        assertThat(local.generation).isEqualTo(CellGeneration.G4)
        assertThat(local.cellId).isNull()
        assertThat(local.arfcn).isEqualTo("1300")
    }

    @Test
    fun `a key of an unknown form still gives a row`() {
        val cell = untrustedCellOf("odd")
        assertThat(cell.generation).isEqualTo(CellGeneration.OTHER)
        assertThat(cell.cellKey).isEqualTo("odd")
    }

    @Test
    fun `only cells marked untrusted are listed`() = runTest {
        val gsm = CellKeys.global("gsm", "001", "01", 1L, 11L)
        val lte = CellKeys.global("gsm", "001", "01", 1L, 12L)
        val vm = UntrustedCellsViewModel(
            Towers(flowOf(listOf(tower(gsm, TowerState.UNTRUSTED), tower(lte, TowerState.KNOWN)))),
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        val ui = vm.uiState.first { it.available }
        assertThat(ui.cells.map { it.cellKey }).containsExactly(gsm)
    }

    @Test
    fun `no tower source and a failing tower source are not visible and not a fault`() = runTest {
        val none = UntrustedCellsViewModel(null)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { none.uiState.collect {} }
        assertThat(none.uiState.first { !it.loading }.available).isFalse()
        val failing = UntrustedCellsViewModel(Towers(flow { throw IllegalStateException("read failed") }))
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { failing.uiState.collect {} }
        assertThat(failing.uiState.first { !it.loading }.available).isFalse()
    }

    @Test
    fun untrustedLoading() = golden("rules_untrusted_loading") { untrusted(UntrustedCellsUiState(loading = true)) }

    @Test
    fun untrustedNotVisible() = golden("rules_untrusted_not_visible") {
        untrusted(UntrustedCellsUiState(loading = false, available = false))
    }

    @Test
    fun untrustedEmpty() = golden("rules_untrusted_empty") {
        untrusted(UntrustedCellsUiState(loading = false, available = true))
    }

    @Test
    fun untrustedCells() = golden("rules_untrusted_cells") {
        untrusted(
            UntrustedCellsUiState(
                loading = false,
                available = true,
                cells = listOf(
                    untrustedCellOf(CellKeys.global("gsm", "001", "01", 4_321L, 50_117L)),
                    untrustedCellOf(CellKeys.local("lte", 1_300, 211)),
                ),
            ),
        )
    }

    @Composable
    private fun untrusted(state: UntrustedCellsUiState) {
        UntrustedCellsScreen(state = state, onBack = {})
    }
}
