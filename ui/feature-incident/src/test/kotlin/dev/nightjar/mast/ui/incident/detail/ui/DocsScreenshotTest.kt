package dev.nightjar.mast.ui.incident.detail.ui

import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.ui.design.component.sheet.ExportFormat
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NJ_DOCS_TALL_QUALIFIERS
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.test.njDocsScreenshot
import dev.nightjar.mast.ui.incident.detail.IncidentFixtures
import dev.nightjar.mast.ui.incident.detail.vm.EventSource
import dev.nightjar.mast.ui.incident.detail.vm.IncidentCell
import dev.nightjar.mast.ui.incident.detail.vm.IncidentDetail
import dev.nightjar.mast.ui.incident.detail.vm.IncidentUiState
import dev.nightjar.mast.ui.incident.detail.vm.MessageWay
import dev.nightjar.mast.ui.incident.detail.vm.NetSpan
import dev.nightjar.mast.ui.incident.detail.vm.PrimaryActionItem
import dev.nightjar.mast.ui.incident.detail.vm.RateHistory
import dev.nightjar.mast.ui.incident.detail.vm.RawEvent
import dev.nightjar.mast.ui.incident.detail.vm.ReasonItem
import dev.nightjar.mast.ui.incident.detail.vm.ReasonStrength
import dev.nightjar.mast.ui.incident.detail.vm.SaveState
import dev.nightjar.mast.ui.incident.detail.vm.SequenceMessage
import dev.nightjar.mast.ui.incident.detail.vm.StepItem
import dev.nightjar.mast.ui.incident.detail.vm.StepKind
import dev.nightjar.mast.ui.incident.detail.vm.TechnicalDetails
import dev.nightjar.mast.ui.incident.export.ExportRange
import dev.nightjar.mast.ui.incident.export.ExportScope
import dev.nightjar.mast.ui.incident.export.ExportSheetContent
import dev.nightjar.mast.ui.incident.export.ExportSizeEstimate
import dev.nightjar.mast.ui.incident.export.ExportUiState
import dev.nightjar.mast.ui.incident.export.ShareState
import dev.nightjar.mast.ui.incident.port.IncidentPrimaryAction
import java.time.ZoneOffset
import nightjar.contract.v1.NetType
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The images of the documentation website for the alert screen and the export sheet: one phone screen
 * each, in the dark theme, through the shared harness, plus tall images of the whole alert with its
 * evidence. Every value is synthetic: the test network 001-01, made-up cell numbers and no real place.
 *
 * Plain test and verify runs skip this class. The record task with a filter on this class writes the images
 * to `build/outputs/docs-screens/`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], qualifiers = DesignFixtures.QUALIFIERS)
class DocsScreenshotTest {
    @get:Rule
    val screenshots = NjScreenshotRule()

    private val start = IncidentFixtures.START_MS
    private val minute = 60_000L

    private val cell = IncidentCell(
        cellKey = "gsm:001-01:1234:5678",
        cellId = 5678,
        netType = NetType.NET_TYPE_GSM,
        placeName = "Test Road",
        state = TowerState.NEW,
        latitude = 0.5,
        longitude = 0.5,
        firstSeenMs = start - 60_000L,
        uncertaintyM = 400,
        mcc = "001",
        mnc = "01",
        area = 1234,
        arfcn = 62,
        band = "GSM 900",
    )

    private val events = listOf(
        RawEvent(start, EventSource.MODEM, "network_type_changed", flagged = true),
        RawEvent(start + minute, EventSource.MODEM, "cell_changed", flagged = false),
        RawEvent(start + 2 * minute, EventSource.MODEM, "security_mode_observed", flagged = true),
        RawEvent(
            start + 2 * minute + 5_000L,
            EventSource.JOURNAL,
            RawEvent.JOURNAL_APPLIED,
            flagged = false,
            detail = "Lockdown",
        ),
        RawEvent(start + 3 * minute, EventSource.ANDROID, "service_state_changed", flagged = false),
    )

    private val sequence = listOf(
        SequenceMessage(start, MessageWay.CELL_TO_PHONE, "security_mode_observed", flagged = true),
        SequenceMessage(start + minute, MessageWay.PHONE_TO_CELL, "cell_changed", flagged = false),
        SequenceMessage(start + 2 * minute, MessageWay.CELL_TO_PHONE, "network_type_changed", flagged = false),
    )

    private val threat = IncidentDetail(
        id = 1,
        type = IncidentType.FORCED_2G,
        verdict = Verdict.LIKELY_ATTACK,
        simIndex = 0,
        actionSimIndex = 0,
        startMs = start,
        endMs = start + 3 * minute,
        open = false,
        foldCount = 1,
        reasons = listOf(
            ReasonItem("Forced to 2G", ReasonStrength.STRONG, start),
            ReasonItem("Cipher off", ReasonStrength.MEDIUM, start + 2 * minute),
            ReasonItem("New tower", ReasonStrength.WEAK, start + minute),
        ),
        steps = listOf(
            StepItem(start, StepKind.FLAGGED, text = "Forced to 2G", cellId = 5678),
            StepItem(start + minute, StepKind.EVENT, text = "New tower", cellId = 5678),
            StepItem(start + 2 * minute, StepKind.EVENT, text = "Cipher off"),
            StepItem(start + 3 * minute, StepKind.RETURN, net = NetType.NET_TYPE_LTE),
        ),
        cell = cell,
        change = null,
        network = listOf(
            NetSpan(start - 10 * minute, start, NetType.NET_TYPE_LTE),
            NetSpan(start, start + 3 * minute, NetType.NET_TYPE_GSM),
            NetSpan(start + 3 * minute, start + 13 * minute, NetType.NET_TYPE_LTE),
        ),
        notEncrypted = emptyList(),
        rate = null,
        primary = PrimaryActionItem(IncidentPrimaryAction.LOCKDOWN_FEATURE, "Turn on Lockdown"),
        checkKey = null,
        userVerdict = UserVerdict.NONE,
        technical = TechnicalDetails(available = true, events = events, sequence = sequence),
    )

    private val suspicious = threat.copy(
        type = IncidentType.SIM_ID_REQUESTED,
        verdict = Verdict.WORTH_A_LOOK,
        reasons = listOf(ReasonItem("SIM ID requested", ReasonStrength.MEDIUM, start)),
        steps = listOf(StepItem(start, StepKind.EVENT, text = "SIM ID requested", cellId = 5678)),
        network = emptyList(),
        primary = PrimaryActionItem(IncidentPrimaryAction.MARK_UNTRUSTED_FEATURE, "Mark untrusted"),
        checkKey = "identity_requests",
        rate = RateHistory(
            dayStartsMs = (6 downTo 0).map { start - it * 86_400_000L },
            counts = List(56) { index -> if (index % 9 == 0) 2 else 1 },
            usualLow = 0,
            usualHigh = 3,
            incidentBin = 52,
        ),
    )

    private fun ready(detail: IncidentDetail) = IncidentUiState.Ready(
        detail = detail,
        zone = ZoneOffset.UTC,
        nowMs = start + 60 * minute,
        markSafe = SaveState.IDLE,
        trust = SaveState.IDLE,
        trustChoice = null,
        encryptedLogs = false,
    )

    private val actions = IncidentActions({}, {}, {}, {}, {})

    @Test
    fun alertThreat() = screenshots.njDocsScreenshot("alert") {
        IncidentScreen(ready(threat), actions, technicalExpanded = false)
    }

    @Test
    fun alertSuspicious() = screenshots.njDocsScreenshot("alert-suspicious") {
        IncidentScreen(ready(suspicious), actions, technicalExpanded = false)
    }

    @Test
    @Config(sdk = [DesignFixtures.SDK], qualifiers = NJ_DOCS_TALL_QUALIFIERS)
    fun alertWhole() = screenshots.njDocsScreenshot("alert-whole", tall = true) {
        IncidentScreen(ready(threat), actions, technicalExpanded = false)
    }

    @Test
    @Config(sdk = [DesignFixtures.SDK], qualifiers = NJ_DOCS_TALL_QUALIFIERS)
    fun alertEvidence() = screenshots.njDocsScreenshot("alert-evidence", tall = true) {
        IncidentScreen(ready(threat), actions, technicalExpanded = true)
    }

    @Test
    fun exportSheet() = screenshots.njDocsScreenshot("export-sheet") {
        ExportSheetContent(
            state = ExportUiState(
                scope = ExportScope.OneIncident(1, IncidentType.ENCRYPTION_OFF, start, 0, Verdict.LIKELY_ATTACK),
                format = ExportFormat.Summary,
                maskIdentifiers = true,
                includeLocation = false,
                share = ShareState.Idle,
                estimate = ExportSizeEstimate(bytes = 180_000L, upperBound = false),
                ranges = ExportRange.entries.toList(),
                range = ExportRange.INCIDENT,
            ),
            onRange = {},
            onFormat = {},
            onMask = {},
            onLocation = {},
            onShare = {},
            onDismiss = {},
        )
    }
}
