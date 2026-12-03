package dev.nightjar.mast.research

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.research.livelog.data.ConsoleLine
import dev.nightjar.mast.research.livelog.data.ConsoleSource
import dev.nightjar.mast.research.livelog.ui.LineSnapshot
import dev.nightjar.mast.research.livelog.ui.LiveLogActions
import dev.nightjar.mast.research.livelog.ui.LiveLogScreen
import dev.nightjar.mast.research.livelog.ui.LiveLogUiState
import dev.nightjar.mast.research.masks.ui.MaskEditorContent
import dev.nightjar.mast.research.masks.ui.MaskEditorUiState
import dev.nightjar.mast.research.nv.DirState
import dev.nightjar.mast.research.nv.EfsEntry
import dev.nightjar.mast.research.nv.FileState
import dev.nightjar.mast.research.nv.NvExplorerScreen
import dev.nightjar.mast.research.nv.NvExplorerUiState
import dev.nightjar.mast.research.nv.NvPolicy
import dev.nightjar.mast.research.plugins.PluginsTab
import dev.nightjar.mast.research.plugins.PluginsUiState
import dev.nightjar.mast.research.probe.ProbeActions
import dev.nightjar.mast.research.probe.ProbeWizardScreen
import dev.nightjar.mast.research.probe.ProbeWizardUiState
import dev.nightjar.mast.research.probe.WizardPage
import dev.nightjar.mast.research.qmi.QmiActions
import dev.nightjar.mast.research.qmi.QmiConsoleScreen
import dev.nightjar.mast.research.qmi.QmiConsoleUiState
import dev.nightjar.mast.research.qmi.QmiMessage
import dev.nightjar.mast.research.qmi.QmiService
import dev.nightjar.mast.research.replay.ui.ReplayActions
import dev.nightjar.mast.research.replay.ui.ReplayScreen
import dev.nightjar.mast.research.replay.ui.ReplayUiState
import dev.nightjar.mast.research.testrule.corpus.CorpusUiState
import dev.nightjar.mast.research.testrule.ui.CorpusTab
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneOffset

/**
 * Goldens of the research screens and tabs that had none: the home screen, live log, NV explorer, probe
 * wizard, QMI console, replay, mask editor and the plugin and corpus tabs. Each is in the shared matrix
 * (dark and light). The states are synthetic, with fixed times, and the rule fixes the zone and the locale,
 * so the images do not depend on the machine.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1400dp-xxhdpi")
class ResearchScreensScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = 1400.dp) { content() }

    @Test
    fun liveLogNotAvailable() = golden("research_livelog_not_available") { liveLog(LiveLogUiState()) }

    @Test
    fun liveLogLines() = golden("research_livelog_lines") {
        liveLog(
            LiveLogUiState(
                available = true,
                snapshot = LineSnapshot(
                    lines = listOf(
                        ConsoleLine(1, 1_700_000_000_000, 0, ConsoleSource.F3, "RRC connection setup complete"),
                        ConsoleLine(2, 1_700_000_001_000, 0, ConsoleSource.QMI, "NAS get serving system"),
                        ConsoleLine(3, 1_700_000_002_000, 1, ConsoleSource.EVENT, "network_type · qualcomm · seq 1175"),
                        ConsoleLine(4, 1_700_000_003_000, 0, ConsoleSource.F3, "RRC measurement report sent"),
                        ConsoleLine(5, 1_700_000_003_200, 0, ConsoleSource.F3, "RRC measurement report sent"),
                        ConsoleLine(6, 1_700_000_003_400, 0, ConsoleSource.F3, "RRC measurement report sent"),
                    ),
                    stored = 6,
                ),
            ),
        )
    }

    @Composable
    private fun liveLog(state: LiveLogUiState) {
        LiveLogScreen(
            state = state,
            onBack = {},
            actions = LiveLogActions(
                onToggleSource = {},
                onSim = {},
                onText = {},
                onCode = {},
                onRegex = {},
                onPaused = {},
                onShowIdentifiers = {},
                onSave = {},
                onSliceShown = {},
            ),
            zone = ZoneOffset.UTC,
        )
    }

    @Test
    fun nvNotAvailable() = golden("research_nv_not_available") { nv(NvExplorerUiState()) }

    @Test
    fun nvDirectory() = golden("research_nv_directory") {
        nv(
            NvExplorerUiState(
                available = true,
                dir = DirState.Listed(
                    listOf(
                        EfsEntry("nv", "/nv", isDirectory = true, size = null),
                        EfsEntry("config.bin", "/config.bin", isDirectory = false, size = 32L),
                    ),
                ),
            ),
        )
    }

    @Test
    fun nvFile() = golden("research_nv_file") {
        val entry = EfsEntry("config.bin", "/config.bin", isDirectory = false, size = 4L)
        nv(
            NvExplorerUiState(
                available = true,
                path = "/",
                openFile = entry,
                file = FileState.Read(
                    bytes = byteArrayOf(0, 1, 2, 3),
                    truncated = false,
                    policy = NvPolicy(allowListed = false, encoding = null, label = null),
                    decoded = null,
                ),
            ),
        )
    }

    @Composable
    private fun nv(state: NvExplorerUiState) {
        NvExplorerScreen(
            state = state,
            onBack = {},
            onOpenDir = {},
            onOpenFile = {},
            onRefresh = {},
        )
    }

    @Test
    fun probeIntro() = golden("research_probe_intro") { probe(ProbeWizardUiState(available = true)) }

    @Test
    fun probeNotAvailable() = golden("research_probe_not_available") { probe(ProbeWizardUiState()) }

    @Test
    fun probeRun() = golden("research_probe_run") {
        probe(ProbeWizardUiState(available = true, page = WizardPage.RUN, running = true))
    }

    @Composable
    private fun probe(state: ProbeWizardUiState) {
        ProbeWizardScreen(
            state = state,
            onBack = {},
            actions = ProbeActions(
                onNext = {},
                onRerun = {},
                onCancel = {},
                onSave = {},
                onShare = {},
                onDone = {},
            ),
        )
    }

    @Test
    fun qmiNotAvailable() = golden("research_qmi_not_available") { qmi(QmiConsoleUiState()) }

    @Test
    fun qmiReady() = golden("research_qmi_ready") {
        qmi(
            QmiConsoleUiState(
                available = true,
                services = listOf(
                    QmiService(
                        id = 3,
                        name = "nas",
                        title = "Network access",
                        messages = listOf(QmiMessage(id = 0x24, name = "Get serving system", readOnly = true)),
                    ),
                ),
                serviceId = 3,
                messageId = 0x24,
            ),
        )
    }

    @Composable
    private fun qmi(state: QmiConsoleUiState) {
        QmiConsoleScreen(
            state = state,
            onBack = {},
            actions = QmiActions(
                onService = {},
                onMessage = {},
                onAddTlv = {},
                onEditTlv = { _, _ -> },
                onRemoveTlv = {},
                onReveal = {},
                onSend = {},
            ),
        )
    }

    @Test
    fun replayNotAvailable() = golden("research_replay_not_available") {
        replay(ReplayUiState(loading = false))
    }

    @Test
    fun replayReady() = golden("research_replay_ready") {
        replay(ReplayUiState(loading = false, runnerAvailable = true, catalogAvailable = true, canRun = false))
    }

    @Composable
    private fun replay(state: ReplayUiState) {
        ReplayScreen(
            state = state,
            onBack = {},
            actions = ReplayActions(
                onKind = {},
                onQuick = {},
                onRange = { _, _ -> },
                onSim = {},
                onPickFile = {},
                onCapture = {},
                onVersion = {},
                onCompare = { _, _ -> },
                onRun = {},
                onCancel = {},
                onClear = {},
            ),
            zone = ZoneOffset.UTC,
        )
    }

    @Test
    fun maskEditor() = golden("research_masks") {
        MaskEditorContent(
            state = MaskEditorUiState(loading = false),
            onBack = {},
            onPreset = {},
            onAdd = { _, _, _ -> true },
            onRemoveLog = {},
            onRemoveSsid = {},
            onRemoveEvent = {},
            onImport = {},
        )
    }

    @Test
    fun pluginsTab() = golden("research_plugins_tab") {
        tabColumn { PluginsTab(
            state = PluginsUiState(loading = false, runtimeAvailable = true),
            onImport = {},
            onTemplate = {},
            onExport = {},
            onWrite = {},
            onCancelWrite = {},
            onDisabled = { _, _ -> },
            onDelete = {},
            onDismiss = {},
        ) }
    }

    @Test
    fun corpusTab() = golden("research_corpus_tab") {
        tabColumn { CorpusTab(
            state = CorpusUiState(),
            onImport = {},
            onToggle = {},
            onRun = {},
            onExport = {},
            onExportHandled = {},
            onDismiss = {},
        ) }
    }

    /** The column that the real screen puts around a tab: its parts stack, they do not overlap. */
    @Composable
    private fun tabColumn(content: @Composable () -> Unit) {
        Column(
            modifier = Modifier.padding(horizontal = NjMastTheme.spacing.screenSide),
            verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.screenGap),
        ) { content() }
    }
}
