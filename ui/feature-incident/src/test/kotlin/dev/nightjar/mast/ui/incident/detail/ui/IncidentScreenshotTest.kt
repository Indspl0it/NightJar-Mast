package dev.nightjar.mast.ui.incident.detail.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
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
import dev.nightjar.mast.ui.incident.port.IncidentPrimaryAction
import nightjar.contract.v1.NetType
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneOffset

/**
 * Goldens of the Incident screen in the shared matrix (dark and light): every state of the screen,
 * from loading to the technical details, and the rules for the verdict words.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h2200dp-xxhdpi")
class IncidentScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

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
        RawEvent(start + 2 * minute + 5_000L, EventSource.JOURNAL, RawEvent.JOURNAL_APPLIED, flagged = false, detail = "Lockdown"),
        RawEvent(start + 3 * minute, EventSource.ANDROID, "service_state_changed", flagged = false),
    )

    private val sequence = listOf(
        SequenceMessage(start, MessageWay.CELL_TO_PHONE, "security_mode_observed", flagged = true),
        SequenceMessage(start + minute, MessageWay.PHONE_TO_CELL, "cell_changed", flagged = false),
        SequenceMessage(start + 2 * minute, MessageWay.CELL_TO_PHONE, "network_type_changed", flagged = false),
    )

    private val detail = IncidentDetail(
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
            ReasonItem("New cell", ReasonStrength.WEAK, start + minute),
        ),
        steps = listOf(
            StepItem(start, StepKind.FLAGGED, text = "Forced to 2G", cellId = 5678),
            StepItem(start + minute, StepKind.EVENT, text = "New cell", cellId = 5678),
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

    private fun ready(
        d: IncidentDetail = detail,
        markSafe: SaveState = SaveState.IDLE,
        trust: SaveState = SaveState.IDLE,
        trustChoice: Boolean? = null,
        encryptedLogs: Boolean = false,
    ) = IncidentUiState.Ready(
        detail = d,
        zone = ZoneOffset.UTC,
        nowMs = start + 60 * minute,
        markSafe = markSafe,
        trust = trust,
        trustChoice = trustChoice,
        encryptedLogs = encryptedLogs,
    )

    private val actions = IncidentActions({}, {}, {}, {}, {})

    private fun golden(
        name: String,
        state: IncidentUiState,
        technicalExpanded: Boolean = false,
        height: Int = 2200,
    ) = screenshots.njScreenshot(name, height = height.dp) {
        Screen(state, technicalExpanded)
    }

    @Composable
    private fun Screen(state: IncidentUiState, technicalExpanded: Boolean) {
        IncidentScreen(state, actions, technicalExpanded = technicalExpanded)
    }

    private val changed = StepItem(start + 2 * minute + 5_000L, StepKind.CHANGE, featureName = "Lockdown")

    private val worthALook = detail.copy(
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

    private val note = detail.copy(
        verdict = Verdict.INFO,
        reasons = listOf(ReasonItem("New cell", ReasonStrength.WEAK, start)),
        steps = listOf(StepItem(start, StepKind.EVENT, text = "New cell", cellId = 5678)),
        primary = null,
    )

    @Test fun loading() = golden("incident_loading", IncidentUiState.Loading, height = 600)

    @Test fun unavailable() = golden("incident_unavailable", IncidentUiState.Unavailable, height = 600)

    @Test fun notFound() = golden("incident_not_found", IncidentUiState.NotFound, height = 600)

    @Test fun likelyAttackEnded() = golden("incident_likely_attack", ready())

    @Test
    fun likelyAttackWithChange() = golden(
        "incident_likely_attack_change",
        ready(detail.copy(change = changed, steps = detail.steps + changed)),
    )

    @Test
    fun likelyAttackOngoing() = golden(
        "incident_likely_attack_ongoing",
        ready(detail.copy(open = true, endMs = start + 3 * minute, steps = detail.steps.dropLast(1))),
    )

    @Test fun worthALookIdentityRate() = golden("incident_worth_a_look", ready(worthALook))

    @Test fun note() = golden("incident_note", ready(note))

    /** The SIM sends its identity in clear: a SIM setting, so no request rate, no cell and no cell action. */
    private val suciClear = note.copy(
        type = IncidentType.SIM_ID_REQUESTED,
        reasons = listOf(ReasonItem("Identity sent in clear (null scheme)", ReasonStrength.WEAK, start, "suci_null_scheme")),
        steps = listOf(StepItem(start, StepKind.EVENT, text = "Identity sent in clear (null scheme)")),
        cell = null,
        network = emptyList(),
        rate = null,
        primary = null,
        checkKey = null,
        simSetting = true,
    )

    @Test
    fun suciClearNote() = golden("incident_suci_clear", ready(suciClear), height = 1800)

    @Test
    fun suciClearWorthALook() = golden(
        "incident_suci_clear_worth_a_look",
        ready(suciClear.copy(verdict = Verdict.WORTH_A_LOOK)),
        height = 1800,
    )

    @Test
    fun `a SIM setting incident has its own title and harmless causes`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        for (verdict in Verdict.entries) {
            val own = context.getString(kindRes(IncidentType.SIM_ID_REQUESTED, verdict, simSetting = true))
            val requests = context.getString(kindRes(IncidentType.SIM_ID_REQUESTED, verdict))
            assertThat(own).isEqualTo("Identity sent in clear")
            assertThat(own).isNotEqualTo(requests)
        }
        val causes = context.resources.getStringArray(harmlessRes(IncidentType.SIM_ID_REQUESTED, Verdict.INFO, simSetting = true))
        assertThat(causes).isNotEmpty()
        assertThat(causes.toList()).isNotEqualTo(
            context.resources.getStringArray(harmlessRes(IncidentType.SIM_ID_REQUESTED, Verdict.INFO)).toList(),
        )
    }

    @Test
    fun encryptionOffLadder() = golden(
        "incident_encryption_off",
        ready(detail.copy(type = IncidentType.ENCRYPTION_OFF, notEncrypted = listOf(start..(start + 3 * minute)))),
    )

    @Test
    fun noCell() = golden(
        "incident_no_cell",
        ready(detail.copy(cell = null, steps = detail.steps.map { it.copy(cellId = null) })),
    )

    @Test
    fun noNetworkHistory() = golden("incident_no_network_history", ready(detail.copy(network = emptyList())))

    @Test
    fun cellWithoutPosition() = golden(
        "incident_cell_no_position",
        ready(detail.copy(cell = cell.copy(latitude = null, longitude = null, uncertaintyM = null, placeName = null))),
    )

    @Test
    fun cellUntrusted() = golden(
        "incident_cell_untrusted",
        ready(worthALook, trust = SaveState.SAVED, trustChoice = true),
    )

    @Test
    fun untrustedFailed() = golden("incident_untrusted_failed", ready(worthALook, trust = SaveState.FAILED))

    @Test
    fun falseAlarmSaved() = golden("incident_false_alarm_saved", ready(markSafe = SaveState.SAVED))

    @Test
    fun falseAlarmFailed() = golden("incident_false_alarm_failed", ready(markSafe = SaveState.FAILED))

    @Test
    fun falseAlarmUnavailable() = golden("incident_false_alarm_unavailable", ready(markSafe = SaveState.UNAVAILABLE))

    @Test
    fun technicalExpanded() = golden("incident_technical", ready(), technicalExpanded = true, height = 3200)

    @Test
    fun technicalEncryptedLogs() =
        golden("incident_technical_encrypted", ready(encryptedLogs = true), technicalExpanded = true, height = 3200)

    @Test
    fun technicalNoEventStore() = golden(
        "incident_technical_no_events",
        ready(detail.copy(technical = TechnicalDetails(available = false, events = emptyList(), sequence = emptyList()))),
        technicalExpanded = true,
        height = 2400,
    )

    @Test
    fun technicalRowsCut() = golden(
        "incident_technical_more_rows",
        ready(detail.copy(technical = detail.technical.copy(moreRows = 37))),
        technicalExpanded = true,
        height = 3200,
    )

    @Test
    fun `every incident type has a title for each verdict`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        for (type in IncidentType.entries) {
            for (verdict in Verdict.entries) {
                assertThat(context.getString(kindRes(type, verdict))).isNotEmpty()
            }
        }
    }
}
