package dev.nightjar.mast.research

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.research.livelog.data.ConsoleLine
import dev.nightjar.mast.research.livelog.data.ConsoleSource
import dev.nightjar.mast.research.livelog.ui.LineSnapshot
import dev.nightjar.mast.research.livelog.ui.LiveLogActions
import dev.nightjar.mast.research.livelog.ui.LiveLogScreen
import dev.nightjar.mast.research.livelog.ui.LiveLogUiState
import dev.nightjar.mast.research.masks.data.DiagMask
import dev.nightjar.mast.research.masks.data.EventRange
import dev.nightjar.mast.research.masks.data.LogCodeRange
import dev.nightjar.mast.research.masks.data.MaskPreset
import dev.nightjar.mast.research.masks.data.PresetOrigin
import dev.nightjar.mast.research.masks.data.RateEstimate
import dev.nightjar.mast.research.masks.data.SsidRange
import dev.nightjar.mast.research.masks.ui.MaskEditorContent
import dev.nightjar.mast.research.masks.ui.MaskEditorUiState
import dev.nightjar.mast.research.nv.EfsEntry
import dev.nightjar.mast.research.nv.FileState
import dev.nightjar.mast.research.nv.NvExplorerScreen
import dev.nightjar.mast.research.nv.NvExplorerUiState
import dev.nightjar.mast.research.nv.NvPolicy
import dev.nightjar.mast.research.probe.ProbeActions
import dev.nightjar.mast.research.probe.ProbeCapability
import dev.nightjar.mast.research.probe.ProbeStep
import dev.nightjar.mast.research.probe.ProbeWizardScreen
import dev.nightjar.mast.research.probe.ProbeWizardUiState
import dev.nightjar.mast.research.probe.SaveState
import dev.nightjar.mast.research.probe.StepRow
import dev.nightjar.mast.research.probe.StepStatus
import dev.nightjar.mast.research.probe.WizardPage
import dev.nightjar.mast.research.qmi.MandatoryTlv
import dev.nightjar.mast.research.qmi.QmiActions
import dev.nightjar.mast.research.qmi.QmiConsoleScreen
import dev.nightjar.mast.research.qmi.QmiConsoleUiState
import dev.nightjar.mast.research.qmi.QmiExchange
import dev.nightjar.mast.research.qmi.QmiMessage
import dev.nightjar.mast.research.qmi.QmiService
import dev.nightjar.mast.research.qmi.TlvOption
import dev.nightjar.mast.research.qmi.TlvDraft
import dev.nightjar.mast.research.replay.data.AnalyzerVersion
import dev.nightjar.mast.research.replay.data.ReplayFinding
import dev.nightjar.mast.research.replay.data.ReplayRequest
import dev.nightjar.mast.research.replay.data.ReplaySource
import dev.nightjar.mast.research.replay.data.ReplayVerdict
import dev.nightjar.mast.research.replay.data.RunState
import dev.nightjar.mast.research.replay.data.VersionOrigin
import dev.nightjar.mast.research.replay.data.VersionResult
import dev.nightjar.mast.research.replay.ui.ReplayActions
import dev.nightjar.mast.research.replay.ui.ReplayForm
import dev.nightjar.mast.research.replay.ui.ReplayScreen
import dev.nightjar.mast.research.replay.ui.ReplayUiState
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneOffset

/**
 * Goldens of the research screens with real-looking synthetic data, so the images show the full layouts and
 * not only the empty and limit states. Every value is synthetic: the test network 001-01, made-up file names
 * and made-up message text. Each is in the shared matrix (dark and light). The rule fixes the zone and the
 * locale, so the times do not depend on the machine.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1400dp-xxhdpi")
class ResearchRichScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = 1400.dp) { content() }

    @Test
    fun liveLogBusy() = golden("research_rich_livelog") {
        val lines = LOG_LINES.mapIndexed { index, (source, sim, text) ->
            ConsoleLine(index + 1L, BASE_MS + index * 1_250L, sim, source, text)
        }
        LiveLogScreen(
            state = LiveLogUiState(
                available = true,
                snapshot = LineSnapshot(lines, stored = lines.size),
                paused = true,
                canSlice = true,
            ),
            onBack = {},
            actions = LiveLogActions({}, {}, {}, {}, {}, {}, {}, {}, {}),
            zone = ZoneOffset.UTC,
        )
    }

    @Test
    fun nvFileWithPolicy() = golden("research_rich_nv_file") {
        NvExplorerScreen(
            state = NvExplorerUiState(
                available = true,
                path = "/nv/item_files/modem",
                openFile = EfsEntry("lte_band_pref", "/nv/item_files/modem/lte_band_pref", false, 8L),
                file = FileState.Read(
                    bytes = byteArrayOf(0x01, 0x00, 0x00, 0x00, 0x0F, 0x00, 0x00, 0x00),
                    truncated = false,
                    policy = NvPolicy(
                        allowListed = true,
                        encoding = null,
                        label = "Band preference",
                    ),
                    decoded = "Bands 1, 2, 3, 4",
                ),
            ),
            onBack = {},
            onOpenDir = {},
            onOpenFile = {},
            onRefresh = {},
        )
    }

    @Test
    fun probeRunning() = golden("research_rich_probe_run") {
        probe(
            ProbeWizardUiState(
                available = true,
                page = WizardPage.RUN,
                running = true,
                rows = ProbeStep.entries.mapIndexed { index, step ->
                    StepRow(
                        step,
                        when (index) {
                            0, 1 -> StepStatus.FOUND
                            2 -> StepStatus.NOT_FOUND
                            3 -> StepStatus.RUNNING
                            else -> StepStatus.WAITING
                        },
                    )
                },
            ),
        )
    }

    @Test
    fun probeCapabilities() = golden("research_rich_probe_capabilities") {
        probe(
            ProbeWizardUiState(
                available = true,
                page = WizardPage.CAPABILITIES,
                rows = ProbeStep.entries.map { StepRow(it, StepStatus.FOUND) },
                capabilities = listOf(
                    ProbeCapability("obs.qmi.console", "L1", available = true, reason = null),
                    ProbeCapability("obs.raw.diag", "L1", available = true, reason = null),
                    ProbeCapability("obs.efs.read", "L1", available = false, reason = "efs_not_readable"),
                ),
            ),
        )
    }

    @Test
    fun probeSaved() = golden("research_rich_probe_saved") {
        probe(
            ProbeWizardUiState(
                available = true,
                page = WizardPage.SAVE,
                rows = ProbeStep.entries.map { StepRow(it, StepStatus.FOUND) },
                yaml = "id: example_phone\nname: Example phone\nplmn: 001-01\ntier: T1\n",
                save = SaveState.SAVED,
            ),
        )
    }

    @Composable
    private fun probe(state: ProbeWizardUiState) {
        ProbeWizardScreen(
            state = state,
            onBack = {},
            actions = ProbeActions({}, {}, {}, {}, {}, {}),
        )
    }

    @Test
    fun qmiAnswered() = golden("research_rich_qmi") {
        QmiConsoleScreen(
            state = QmiConsoleUiState(
                available = true,
                services = listOf(
                    QmiService(
                        id = 3,
                        name = "nas",
                        title = "Network access",
                        messages = listOf(
                            QmiMessage(id = 0x24, name = "Get serving system", readOnly = true),
                            QmiMessage(id = 0x22, name = "Set system selection", readOnly = false),
                        ),
                    ),
                ),
                serviceId = 3,
                messageId = 0x24,
                tlvs = listOf(TlvDraft(type = "01", value = "00")),
                exchange = QmiExchange.Answered(
                    title = "Serving system, network 001-01",
                    bytes = byteArrayOf(0x02, 0x24, 0x00, 0x0A, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00),
                ),
            ),
            onBack = {},
            actions = QmiActions({}, {}, {}, { _, _ -> }, {}, {}, {}),
        )
    }

    private fun operatingModeState(value: String, exchange: QmiExchange? = null) = QmiConsoleUiState(
        available = true,
        writeAvailable = true,
        researchOn = true,
        services = listOf(
            QmiService(
                id = 2,
                name = "DMS",
                title = "Device management",
                messages = listOf(
                    QmiMessage(id = 0x24, name = "Get MSISDN", readOnly = true, errorHints = mapOf(0x10 to "No MSISDN stored on the SIM.")),
                    QmiMessage(
                        id = 0x2E,
                        name = "Set Operating Mode",
                        readOnly = false,
                        mandatory = listOf(
                            MandatoryTlv(
                                1, "Operating mode", 1,
                                listOf(TlvOption(0, "Online"), TlvOption(1, "Low power"), TlvOption(3, "Offline")),
                            ),
                        ),
                    ),
                ),
            ),
        ),
        serviceId = 2,
        messageId = 0x2E,
        tlvs = listOf(TlvDraft(type = "0x01", value = value)),
        exchange = exchange,
    )

    @Test
    fun qmiRequiredTlvNotSet() = golden("research_rich_qmi_required_unset") {
        QmiConsoleScreen(state = operatingModeState(""), onBack = {}, actions = QmiActions({}, {}, {}, { _, _ -> }, {}, {}, {}))
    }

    @Test
    fun qmiRequiredTlvSet() = golden("research_rich_qmi_required_set") {
        QmiConsoleScreen(state = operatingModeState("01"), onBack = {}, actions = QmiActions({}, {}, {}, { _, _ -> }, {}, {}, {}))
    }

    @Test
    fun qmiNotProvisioned() = golden("research_rich_qmi_not_provisioned") {
        val state = operatingModeState("01").copy(
            messageId = 0x24,
            tlvs = emptyList(),
            exchange = QmiExchange.Answered(
                title = "DMS Get MSISDN",
                bytes = byteArrayOf(0x02, 0x04, 0x00, 0x01, 0x00, 0x10, 0x00),
                errorHints = mapOf(0x10 to "No MSISDN stored on the SIM."),
            ),
        )
        QmiConsoleScreen(state = state, onBack = {}, actions = QmiActions({}, {}, {}, { _, _ -> }, {}, {}, {}))
    }

    @Test
    fun replayDone() = golden("research_rich_replay") {
        val first = AnalyzerVersion("null_cipher", "Null cipher", "2", VersionOrigin.BUNDLED)
        val second = AnalyzerVersion("null_cipher", "Null cipher", "1", VersionOrigin.PREVIOUS)
        val request = ReplayRequest(
            ReplaySource.RecorderRange(fromMs = BASE_MS - DAY_MS, toMs = BASE_MS),
            listOf(first, second),
        )
        ReplayScreen(
            state = ReplayUiState(
                loading = false,
                runnerAvailable = true,
                catalogAvailable = true,
                versions = listOf(first, second),
                form = ReplayForm(selected = listOf(first.key, second.key)),
                run = RunState.Done(
                    request,
                    listOf(
                        VersionResult(
                            first,
                            listOf(
                                ReplayFinding("f1", BASE_MS - 3_600_000, "Encryption turned off", ReplayVerdict.LIKELY),
                                ReplayFinding("f2", BASE_MS - 7_200_000, "Odd cell change", ReplayVerdict.WORTH_A_LOOK),
                            ),
                        ),
                        VersionResult(
                            second,
                            listOf(
                                ReplayFinding("f1", BASE_MS - 3_600_000, "Encryption turned off", ReplayVerdict.LIKELY),
                            ),
                        ),
                    ),
                ),
                canRun = true,
            ),
            onBack = {},
            actions = ReplayActions({}, {}, { _, _ -> }, {}, {}, {}, {}, { _, _ -> }, {}, {}, {}),
            zone = ZoneOffset.UTC,
        )
    }

    @Test
    fun maskEditorFilled() = golden("research_rich_masks") {
        val draft = DiagMask(
            name = "draft",
            logCodes = listOf(LogCodeRange(0xB0C0, 0xB0CF)),
            ssids = listOf(SsidRange(first = 1, last = 4, levels = 1)),
            events = listOf(EventRange(0, 31)),
        )
        MaskEditorContent(
            state = MaskEditorUiState(
                loading = false,
                presets = listOf(MaskPreset("Minimal", PresetOrigin.BUILT_IN, draft)),
                selectedPresetId = "Minimal",
                draft = draft,
                estimate = RateEstimate(framesPerSecond = 120.0, unknownCodes = 2),
                ratesAvailable = true,
                templatesAvailable = true,
                templates = listOf("Signalling set"),
                applyAvailable = true,
                trialBlock = null,
            ),
            onBack = {},
            onPreset = {},
            onAdd = { _, _, _ -> true },
            onRemoveLog = {},
            onRemoveSsid = {},
            onRemoveEvent = {},
            onImport = {},
        )
    }

    private companion object {
        const val BASE_MS = 1_764_000_000_000L
        const val DAY_MS = 24L * 60 * 60 * 1000

        val LOG_LINES = listOf(
            Triple(ConsoleSource.F3, 0, "RRC connection setup complete, network 001-01"),
            Triple(ConsoleSource.EVENT, 0, "Serving cell change, cell 4721"),
            Triple(ConsoleSource.QMI, 0, "NAS get serving system answered"),
            Triple(ConsoleSource.META, 1, "SIM 2 registered, IMSI ***...0001"),
            Triple(ConsoleSource.F3, 1, "Security mode command received"),
            Triple(ConsoleSource.QMI, 0, "Measurement report, 3 neighbour cells"),
            Triple(ConsoleSource.EVENT, 1, "Cipher algorithm 128-EEA2"),
            Triple(ConsoleSource.F3, 0, "Paging received, 2 records"),
        )
    }
}
