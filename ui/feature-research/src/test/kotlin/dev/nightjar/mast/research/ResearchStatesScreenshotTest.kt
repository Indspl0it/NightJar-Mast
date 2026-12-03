package dev.nightjar.mast.research

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.research.livelog.data.ConsoleLine
import dev.nightjar.mast.research.livelog.data.ConsoleSource
import dev.nightjar.mast.research.livelog.ui.LineSnapshot
import dev.nightjar.mast.research.livelog.ui.LiveLogActions
import dev.nightjar.mast.research.livelog.ui.LiveLogScreen
import dev.nightjar.mast.research.livelog.ui.LiveLogUiState
import dev.nightjar.mast.research.nv.DirState
import dev.nightjar.mast.research.nv.EfsEntry
import dev.nightjar.mast.research.nv.EfsFailure
import dev.nightjar.mast.research.nv.FileState
import dev.nightjar.mast.research.nv.NvExplorerScreen
import dev.nightjar.mast.research.nv.NvExplorerUiState
import dev.nightjar.mast.research.nv.NvPolicy
import dev.nightjar.mast.research.nv.NvWriteContent
import dev.nightjar.mast.research.plugins.PendingWrite
import dev.nightjar.mast.research.plugins.PluginAvailability
import dev.nightjar.mast.research.plugins.PluginImport
import dev.nightjar.mast.research.plugins.PluginNotice
import dev.nightjar.mast.research.plugins.PluginProblem
import dev.nightjar.mast.research.plugins.PluginRow
import dev.nightjar.mast.research.plugins.PluginsTab
import dev.nightjar.mast.research.plugins.PluginsUiState
import dev.nightjar.mast.research.qmi.QmiActions
import dev.nightjar.mast.research.qmi.QmiConsoleScreen
import dev.nightjar.mast.research.qmi.QmiConsoleUiState
import dev.nightjar.mast.research.qmi.QmiExchange
import dev.nightjar.mast.research.qmi.QmiMessage
import dev.nightjar.mast.research.qmi.QmiRefusal
import dev.nightjar.mast.research.qmi.QmiService
import dev.nightjar.mast.research.replay.data.AnalyzerVersion
import dev.nightjar.mast.research.replay.data.CaptureFormat
import dev.nightjar.mast.research.replay.data.ImportedCapture
import dev.nightjar.mast.research.replay.data.ReplayFinding
import dev.nightjar.mast.research.replay.data.ReplayRequest
import dev.nightjar.mast.research.replay.data.ReplaySource
import dev.nightjar.mast.research.replay.data.ReplayVerdict
import dev.nightjar.mast.research.replay.data.RunState as ReplayRun
import dev.nightjar.mast.research.replay.data.VersionOrigin
import dev.nightjar.mast.research.replay.data.VersionResult
import dev.nightjar.mast.research.replay.ui.ImportState as ReplayImport
import dev.nightjar.mast.research.replay.ui.ReplayActions
import dev.nightjar.mast.research.replay.ui.ReplayForm
import dev.nightjar.mast.research.replay.ui.ReplayScreen
import dev.nightjar.mast.research.replay.ui.ReplayUiState
import dev.nightjar.mast.research.replay.ui.SourceKind
import dev.nightjar.mast.research.testrule.corpus.AnalyzerVersion as CorpusAnalyzer
import dev.nightjar.mast.research.testrule.corpus.CaptureFormat as CorpusFormat
import dev.nightjar.mast.research.testrule.corpus.CorpusAvailability
import dev.nightjar.mast.research.testrule.corpus.CorpusLabel
import dev.nightjar.mast.research.testrule.corpus.CorpusRun
import dev.nightjar.mast.research.testrule.corpus.CorpusScore
import dev.nightjar.mast.research.testrule.corpus.CorpusTrace
import dev.nightjar.mast.research.testrule.corpus.CorpusUiState
import dev.nightjar.mast.research.testrule.corpus.ImportState
import dev.nightjar.mast.research.testrule.corpus.RunState
import dev.nightjar.mast.research.testrule.corpus.TraceOrigin
import dev.nightjar.mast.research.testrule.ui.CorpusTab
import dev.nightjar.mast.research.unlock.CheckResult
import dev.nightjar.mast.research.unlock.CheckStatus
import dev.nightjar.mast.research.unlock.UnlockCheck
import dev.nightjar.mast.research.unlock.UnlockReason
import dev.nightjar.mast.research.unlock.WriteReadinessUiState
import dev.nightjar.mast.research.write.RefusalReason
import dev.nightjar.mast.research.write.ResearchWriteOutcome
import dev.nightjar.mast.research.write.ResearchWriteUiState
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
 * Goldens of the remaining states of the Research screens: the live log, replay, NV explorer and its
 * write part, QMI console, and the rule test and plug-in tabs. Each is in the shared matrix (dark and
 * light). The data is synthetic with fixed times. The rule fixes the zone and the locale.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1400dp-xxhdpi")
class ResearchStatesScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = 1400.dp) { content() }

    // Live log

    private val noLiveLogActions = LiveLogActions({}, {}, {}, {}, {}, {}, {}, {}, {})

    private fun lines(count: Int) = List(count) { i ->
        ConsoleLine(
            id = i + 1L,
            atMs = 1_700_000_000_000 + i * 700L,
            sim = i % 2,
            source = ConsoleSource.entries[i % ConsoleSource.entries.size],
            text = "Measurement report, ${i % 4} neighbour cells",
        )
    }

    @Test
    fun liveLogEmpty() = golden("research_livelog_empty") {
        LiveLogScreen(LiveLogUiState(available = true, canSlice = true), {}, noLiveLogActions, ZoneOffset.UTC)
    }

    @Test
    fun liveLogPausedNoSlicer() = golden("research_livelog_paused_no_slicer") {
        LiveLogScreen(
            LiveLogUiState(available = true, paused = true, snapshot = LineSnapshot(lines(14), 120), canSlice = false),
            {},
            noLiveLogActions,
            ZoneOffset.UTC,
        )
    }

    @Test
    fun liveLogShowingIdentifiers() = golden("research_livelog_show_identifiers") {
        LiveLogScreen(
            LiveLogUiState(available = true, showIdentifiers = true, snapshot = LineSnapshot(lines(10), 10), canSlice = true),
            {},
            noLiveLogActions,
            ZoneOffset.UTC,
        )
    }

    // Replay

    private val noReplayActions = ReplayActions({}, {}, { _, _ -> }, {}, {}, {}, {}, { _, _ -> }, {}, {}, {})

    private val versions = listOf(
        AnalyzerVersion("null-cipher", "Null cipher", "3", VersionOrigin.PLUGIN),
        AnalyzerVersion("null-cipher", "Null cipher", "2", VersionOrigin.BUNDLED),
        AnalyzerVersion("null-cipher", "Null cipher", "1", VersionOrigin.PREVIOUS),
    )

    private val capture = ImportedCapture("cap-1", "lab-run-26.qmdl", CaptureFormat.QMDL, 11_600_000, "ab12".repeat(16), 1_700_000_000_000)

    private fun replayState(form: ReplayForm = ReplayForm(selected = versions.take(2).map { it.key }), run: ReplayRun = ReplayRun.Idle, decode: Boolean = true) =
        ReplayUiState(
            loading = false,
            runnerAvailable = true,
            catalogAvailable = true,
            canDecodeFiles = decode,
            versions = versions,
            captures = listOf(capture),
            form = form,
            run = run,
            canRun = run !is ReplayRun.Running,
        )

    private val request = ReplayRequest(ReplaySource.RecorderRange(1_700_000_000_000, 1_700_086_400_000), versions.take(2))

    @Composable
    private fun replay(state: ReplayUiState) = ReplayScreen(state, {}, noReplayActions, ZoneOffset.UTC)

    @Test
    fun replayFileSource() = golden("research_replay_file") {
        replay(replayState(ReplayForm(kind = SourceKind.FILE, captureId = "cap-1", selected = listOf(versions[0].key))))
    }

    @Test
    fun replayFileNeedsBridge() = golden("research_replay_file_no_bridge") {
        replay(replayState(ReplayForm(kind = SourceKind.FILE, selected = emptyList()), decode = false))
    }

    @Test
    fun replayFileImportFailed() = golden("research_replay_file_import_failed") {
        replay(
            replayState(
                ReplayForm(kind = SourceKind.FILE, import = ReplayImport.Failed(dev.nightjar.mast.research.replay.data.CaptureImport.UnknownFormat)),
            ),
        )
    }

    @Test
    fun replayRunning() = golden("research_replay_running") { replay(replayState(run = ReplayRun.Running(request, 0.42f))) }

    @Test
    fun replayFailed() = golden("research_replay_failed") {
        replay(replayState(run = ReplayRun.Failed(request, "decode", decodeError = true)))
    }

    @Test
    fun replayCancelled() = golden("research_replay_cancelled") { replay(replayState(run = ReplayRun.Cancelled(request))) }

    @Test
    fun replayDone() = golden("research_replay_done") {
        val a = VersionResult(
            versions[0],
            listOf(
                ReplayFinding("k1", 1_700_000_100_000, "Identity requests", ReplayVerdict.WORTH_A_LOOK, listOf("NAS identity request 0x55")),
                ReplayFinding("k2", 1_700_030_000_000, "Null cipher", ReplayVerdict.LIKELY),
            ),
        )
        val b = VersionResult(versions[1], listOf(ReplayFinding("k1", 1_700_000_100_000, "Identity requests", ReplayVerdict.INFO)))
        replay(replayState(run = ReplayRun.Done(request, listOf(a, b))))
    }

    @Test
    fun replayDoneNoFindings() = golden("research_replay_done_empty") {
        replay(replayState(run = ReplayRun.Done(request, versions.take(2).map { VersionResult(it, emptyList()) })))
    }

    // NV explorer

    @Composable
    private fun nv(state: NvExplorerUiState, write: @Composable (EfsEntry, FileState.Read) -> Unit = { _, _ -> }) =
        NvExplorerScreen(state, {}, {}, {}, {}, write)

    @Test
    fun nvLoading() = golden("research_nv_loading") { nv(NvExplorerUiState(available = true, path = "/nv")) }

    @Test
    fun nvEmptyFolder() = golden("research_nv_empty") {
        nv(NvExplorerUiState(available = true, path = "/nv", dir = DirState.Listed(emptyList())))
    }

    @Test
    fun nvFolderFailed() = golden("research_nv_folder_failed") {
        nv(NvExplorerUiState(available = true, path = "/nv", dir = DirState.Failed(EfsFailure.NOT_ALLOWED)))
    }

    @Test
    fun nvFolderNoAnswer() = golden("research_nv_folder_no_answer") {
        nv(NvExplorerUiState(available = true, path = "/nv", dir = DirState.Failed(EfsFailure.NO_ANSWER)))
    }

    private val lteBandPref = EfsEntry("lte_band_pref", "/nv/item_files/modem/lte_band_pref", false, 8L)

    private fun fileState(file: FileState) =
        NvExplorerUiState(available = true, path = "/nv/item_files/modem", openFile = lteBandPref, file = file)

    @Test
    fun nvFileLoading() = golden("research_nv_file_loading") { nv(fileState(FileState.Loading)) }

    @Test
    fun nvFileFailed() = golden("research_nv_file_failed") { nv(fileState(FileState.Failed(EfsFailure.MODEM_REFUSED))) }

    @Test
    fun nvFileTruncated() = golden("research_nv_file_truncated") {
        nv(
            fileState(
                FileState.Read(
                    ByteArray(96) { it.toByte() },
                    truncated = true,
                    policy = NvPolicy(allowListed = false, encoding = null, label = null),
                    decoded = null,
                ),
            ),
        )
    }

    private val readBytes = byteArrayOf(0x95.toByte(), 0, 0, 0, 0x80.toByte(), 1, 0, 0)

    @Composable
    private fun nvWrite(readiness: WriteReadinessUiState, write: ResearchWriteUiState, writable: Boolean = true) = nv(
        fileState(
            FileState.Read(
                readBytes,
                truncated = !writable,
                policy = NvPolicy(allowListed = true, encoding = null, label = "Band preference"),
                decoded = null,
            ),
        ),
    ) { _, file -> NvWriteContent(file.bytes, readiness, write, writable, onWrite = {}) }

    private val ready = WriteReadinessUiState(
        loading = false,
        checks = listOf(CheckResult(UnlockCheck.RESEARCH_MODE, CheckStatus.MET, UnlockReason.RESEARCH_ON)),
    )
    private val researchOff = WriteReadinessUiState(
        loading = false,
        checks = listOf(CheckResult(UnlockCheck.RESEARCH_MODE, CheckStatus.NOT_MET, UnlockReason.RESEARCH_OFF)),
    )

    @Test
    fun nvWriteReady() = golden("research_nv_write_ready") { nvWrite(ready, ResearchWriteUiState(available = true)) }

    @Test
    fun nvWriteResearchOff() = golden("research_nv_write_research_off") { nvWrite(researchOff, ResearchWriteUiState(available = true)) }

    @Test
    fun nvWriteChecking() = golden("research_nv_write_checking") { nvWrite(WriteReadinessUiState(), ResearchWriteUiState(available = true)) }

    @Test
    fun nvWriteNoBridge() = golden("research_nv_write_no_bridge") { nvWrite(ready, ResearchWriteUiState(available = false)) }

    @Test
    fun nvWriteRunning() = golden("research_nv_write_running") {
        nvWrite(ready, ResearchWriteUiState(available = true, submitting = true))
    }

    @Test
    fun nvWriteApplied() = golden("research_nv_write_applied") {
        nvWrite(ready, ResearchWriteUiState(available = true, lastOutcome = ResearchWriteOutcome.Applied(TxnId(7), "95 00 00 00 80 01 00 00")))
    }

    @Test
    fun nvWriteAppliedOldValueNotSaved() = golden("research_nv_write_applied_unsaved") {
        nvWrite(
            ready,
            ResearchWriteUiState(available = true, lastOutcome = ResearchWriteOutcome.Applied(TxnId(7), null, oldValueNotSaved = true)),
        )
    }

    @Test
    fun nvWriteRefusedImei() = golden("research_nv_write_refused") {
        nvWrite(
            ready,
            ResearchWriteUiState(available = true, lastOutcome = ResearchWriteOutcome.Refused(RefusalReason.HARD_BAN, "imei")),
        )
    }

    @Test
    fun nvWriteFailed() = golden("research_nv_write_failed") {
        nvWrite(ready, ResearchWriteUiState(available = true, lastOutcome = ResearchWriteOutcome.Failed(TxnId(8), "read-back differs")))
    }

    @Test
    fun nvWritePending() = golden("research_nv_write_pending") {
        nvWrite(ready, ResearchWriteUiState(available = true, lastOutcome = ResearchWriteOutcome.Pending(TxnId(9), "stopped")))
    }

    @Test
    fun nvWriteNotWritable() = golden("research_nv_write_too_large") { nvWrite(ready, ResearchWriteUiState(available = true), writable = false) }

    // QMI console

    private val noQmiActions = QmiActions({}, {}, {}, { _, _ -> }, {}, {}, {})

    private val services = listOf(
        QmiService(
            3,
            "NAS",
            "Network access",
            listOf(
                QmiMessage(0x24, "Get serving system", true),
                QmiMessage(0x4F, "Get signal info", true),
                QmiMessage(0x33, "Set system selection", false),
            ),
        ),
        QmiService(2, "DMS", "Device management", listOf(QmiMessage(0x25, "Get device info", true))),
    )

    private fun qmiState(
        messageId: Int,
        exchange: QmiExchange? = null,
        available: Boolean = true,
        researchOn: Boolean = false,
    ) = QmiConsoleUiState(
        available = available,
        writeAvailable = available,
        researchOn = researchOn,
        services = services,
        serviceId = 3,
        messageId = messageId,
        exchange = exchange,
    )

    @Test
    fun qmiWriteMessageSelected() = golden("research_qmi_write_selected") {
        QmiConsoleScreen(qmiState(0x33), {}, noQmiActions)
    }

    @Test
    fun qmiWriteReady() = golden("research_qmi_write_ready") {
        QmiConsoleScreen(qmiState(0x33, researchOn = true), {}, noQmiActions)
    }

    @Test
    fun qmiWriteRefusedImei() = golden("research_qmi_write_refused_imei") {
        QmiConsoleScreen(qmiState(0x33, QmiExchange.Refused(QmiRefusal.HARD_BAN), researchOn = true), {}, noQmiActions)
    }

    @Test
    fun qmiWriteRefusedLocked() = golden("research_qmi_write_refused_locked") {
        QmiConsoleScreen(qmiState(0x33, QmiExchange.Refused(QmiRefusal.LOCKED)), {}, noQmiActions)
    }

    @Test
    fun qmiWriteRefusedNotAllowed() = golden("research_qmi_write_refused_not_allowed") {
        QmiConsoleScreen(qmiState(0x33, QmiExchange.Refused(QmiRefusal.NOT_ALLOWED), researchOn = true), {}, noQmiActions)
    }

    @Test
    fun qmiWriteOutcomeUnknown() = golden("research_qmi_write_outcome_unknown") {
        QmiConsoleScreen(qmiState(0x33, QmiExchange.OutcomeUnknown, researchOn = true), {}, noQmiActions)
    }

    @Test
    fun qmiWriteAnswered() = golden("research_qmi_write_answered") {
        QmiConsoleScreen(
            qmiState(0x33, QmiExchange.Answered("NAS Set system selection", byteArrayOf(0x02, 4, 0, 0, 0, 0, 0)), researchOn = true),
            {},
            noQmiActions,
        )
    }

    @Test
    fun qmiWriteModemError() = golden("research_qmi_write_modem_error") {
        QmiConsoleScreen(
            qmiState(0x33, QmiExchange.ModemError("NAS Set system selection", byteArrayOf(0x02, 4, 0, 1, 0, 0x1A, 0)), researchOn = true),
            {},
            noQmiActions,
        )
    }

    @Test
    fun qmiTimedOut() = golden("research_qmi_timed_out") {
        QmiConsoleScreen(qmiState(0x24, QmiExchange.TimedOut), {}, noQmiActions)
    }

    @Test
    fun qmiFailed() = golden("research_qmi_failed") { QmiConsoleScreen(qmiState(0x24, QmiExchange.Failed), {}, noQmiActions) }

    @Test
    fun qmiSending() = golden("research_qmi_sending") { QmiConsoleScreen(qmiState(0x24, QmiExchange.Sending), {}, noQmiActions) }

    @Test
    fun qmiNoCatalogue() = golden("research_qmi_no_catalogue") {
        QmiConsoleScreen(QmiConsoleUiState(available = true), {}, noQmiActions)
    }

    // Rule test and plug-ins

    @Composable
    private fun tabColumn(content: @Composable () -> Unit) {
        Column(
            modifier = Modifier.padding(horizontal = NjMastTheme.spacing.screenSide),
            verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
        ) { content() }
    }

    private val corpusVersions = listOf(
        CorpusAnalyzer("null-cipher", 3, setOf("null_cipher")),
        CorpusAnalyzer("null-cipher", 2, setOf("null_cipher")),
    )

    private val trace = CorpusTrace(
        id = 1,
        name = "srsran-null-cipher.qmdl",
        origin = TraceOrigin.SRSRAN,
        format = CorpusFormat.QMDL,
        sha256 = "cd34".repeat(16),
        labels = listOf(
            CorpusLabel(1_000, 9_000, true, listOf("null_cipher")),
            CorpusLabel(10_000, 20_000, false, emptyList()),
        ),
        importedMs = 1_700_000_000_000,
    )

    @Composable
    private fun corpus(state: CorpusUiState) = tabColumn {
        CorpusTab(state, {}, {}, {}, {}, {}, {})
    }

    @Test
    fun corpusFull() = golden("research_corpus_full") {
        corpus(
            CorpusUiState(
                availability = CorpusAvailability.READY,
                runnerAvailable = true,
                traces = listOf(trace),
                analyzers = corpusVersions,
                selected = setOf(corpusVersions[0].key),
                lastRun = CorpusRun(1, 1_700_000_100_000, listOf(1), listOf(CorpusScore("null-cipher", 3, 4, 1, 0), CorpusScore("null-cipher", 2, 0, 0, 0))),
            ),
        )
    }

    @Test
    fun corpusRunning() = golden("research_corpus_running") {
        corpus(
            CorpusUiState(
                availability = CorpusAvailability.READY,
                runnerAvailable = true,
                traces = listOf(trace),
                analyzers = corpusVersions,
                selected = setOf(corpusVersions[0].key),
                run = RunState.Running(1, 3),
            ),
        )
    }

    @Test
    fun corpusImportDone() = golden("research_corpus_import_done") {
        corpus(CorpusUiState(availability = CorpusAvailability.READY, import = ImportState.Done("srsran-null-cipher.qmdl", 1, 1)))
    }

    @Test
    fun corpusImportDuplicate() = golden("research_corpus_import_duplicate") {
        corpus(CorpusUiState(availability = CorpusAvailability.READY, import = ImportState.Duplicate("srsran-null-cipher.qmdl")))
    }

    @Test
    fun corpusRunFailed() = golden("research_corpus_run_failed") {
        corpus(
            CorpusUiState(
                availability = CorpusAvailability.READY,
                runnerAvailable = true,
                traces = listOf(trace),
                run = RunState.Failed(listOf("srsran-null-cipher.qmdl")),
            ),
        )
    }

    @Test
    fun corpusNotAvailable() = golden("research_corpus_not_available") {
        corpus(CorpusUiState(availability = CorpusAvailability.NOT_AVAILABLE))
    }

    @Composable
    private fun plugins(state: PluginsUiState) = tabColumn {
        PluginsTab(state, {}, {}, {}, {}, {}, { _, _ -> }, {}, {})
    }

    private val installed = listOf(
        PluginRow("null-cipher-plus", 3, listOf("obs.raw.diag"), emptyList(), PluginAvailability.AVAILABLE, disabled = false, valid = true),
        PluginRow("paging-burst", 1, listOf("obs.ota.plaintext"), listOf("obs.ota.plaintext"), PluginAvailability.MISSING_CAPABILITY, disabled = true, valid = true),
        PluginRow("broken-plugin", null, emptyList(), emptyList(), PluginAvailability.UNKNOWN, disabled = false, valid = false),
    )

    @Test
    fun pluginsList() = golden("research_plugins_list") {
        plugins(PluginsUiState(loading = false, runtimeAvailable = true, plugins = installed))
    }

    @Test
    fun pluginsNoRuntime() = golden("research_plugins_no_runtime") {
        plugins(PluginsUiState(loading = false, runtimeAvailable = false, plugins = installed.take(1)))
    }

    @Test
    fun pluginsLoading() = golden("research_plugins_loading") { plugins(PluginsUiState(loading = true)) }

    @Test
    fun pluginsImportInvalid() = golden("research_plugins_import_invalid") {
        plugins(
            PluginsUiState(
                loading = false,
                runtimeAvailable = true,
                import = PluginImport.Invalid(listOf(PluginProblem(4, "requires", "unknown capability"), PluginProblem(null, "", "no id"))),
            ),
        )
    }

    @Test
    fun pluginsImportDone() = golden("research_plugins_import_done") {
        plugins(PluginsUiState(loading = false, runtimeAvailable = true, import = PluginImport.Done("null-cipher-plus", 3, 2), plugins = installed.take(1)))
    }

    @Test
    fun pluginsNotNewer() = golden("research_plugins_not_newer") {
        plugins(PluginsUiState(loading = false, runtimeAvailable = true, import = PluginImport.NotNewer("null-cipher-plus", 3, 3)))
    }

    @Test
    fun pluginsNotice() = golden("research_plugins_notice") {
        plugins(PluginsUiState(loading = false, runtimeAvailable = true, notice = PluginNotice.DELETE_FAILED, plugins = installed.take(1)))
    }

    @Test
    fun pluginsImportWorking() = golden("research_plugins_working") {
        plugins(PluginsUiState(loading = false, runtimeAvailable = true, import = PluginImport.Working))
    }

    @Test
    fun pluginsWritePending() = golden("research_plugins_pending_write") {
        plugins(PluginsUiState(loading = false, runtimeAvailable = true, pendingWrite = PendingWrite("template.yaml", "id: x")))
    }
}
