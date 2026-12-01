package dev.nightjar.mast.ui.status.check

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.CheckDetail
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckMute
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.DetectorRow
import dev.nightjar.mast.core.api.read.DetectorSource
import dev.nightjar.mast.core.api.read.DetectorState
import dev.nightjar.mast.core.api.read.HourBand
import dev.nightjar.mast.core.api.read.HourCount
import dev.nightjar.mast.core.api.read.IdentityRateBaseline
import dev.nightjar.mast.core.api.read.NormalBand
import dev.nightjar.mast.core.api.read.UnavailableReason
import dev.nightjar.mast.ui.status.check.vm.CheckModel
import dev.nightjar.mast.ui.status.check.vm.CheckRules
import dev.nightjar.mast.ui.status.vm.StatusFixtures
import java.time.ZoneId

/** Synthetic Check fixtures. No real identifiers. */
internal object CheckFixtures {
    private val fx = StatusFixtures
    val ZONE: ZoneId = fx.ZONE

    val RUNNING_IDENTITY = DetectorRow("identity-request-rate", DetectorSource.ANDROID_RADIO, DetectorState.RUNNING)
    val RUNNING_EVENTS = DetectorRow("identity-security-events", DetectorSource.SECURITY_EVENTS, DetectorState.RUNNING)
    val NEEDS_LOGS = DetectorRow(
        "identity-before-auth",
        DetectorSource.MODEM_LOGS,
        DetectorState.NOT_AVAILABLE,
        UnavailableReason.NEEDS_PLAINTEXT_MODEM_LOGS,
    )
    val NEEDS_LSPOSED = DetectorRow(
        "identity-android-radio",
        DetectorSource.FRAMEWORK,
        DetectorState.NOT_AVAILABLE,
        UnavailableReason.NEEDS_LSPOSED,
    )
    val SWITCHED_OFF = DetectorRow("identity-request-rate", DetectorSource.ANDROID_RADIO, DetectorState.OFF)

    fun incident(id: Long, type: IncidentType, verdict: Verdict, atMs: Long, sim: Int = 0) = Incident(
        id = IncidentId(id),
        type = type,
        verdict = verdict,
        verdictBeforeGates = verdict,
        sims = setOf(dev.nightjar.mast.dal.api.plugin.SimSlot(sim)),
        cells = emptyList(),
        startNs = atMs * 1_000_000L,
        endNs = atMs * 1_000_000L,
        startEpochMs = atMs,
        endEpochMs = atMs,
        open = false,
        foldCount = 1,
        signals = emptyList(),
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    val INCIDENTS = listOf(
        incident(1, IncidentType.SIM_ID_REQUESTED, Verdict.WORTH_A_LOOK, fx.at(11, 40), sim = 1),
        incident(2, IncidentType.SIM_ID_REQUESTED, Verdict.INFO, fx.TODAY.minusDays(3).atTime(9, 5).atZone(ZONE).toInstant().toEpochMilli()),
    )

    fun detail(
        kind: CheckKind = CheckKind.IDENTITY_REQUESTS,
        state: CheckState = CheckState.CLEAR,
        detectors: List<DetectorRow> = listOf(RUNNING_IDENTITY, RUNNING_EVENTS, NEEDS_LOGS, NEEDS_LSPOSED),
        incidents: List<IncidentId> = emptyList(),
        related: List<String> = listOf("hide-sim-id"),
        mute: CheckMute? = null,
    ) = CheckDetail(kind, state, detectors, incidents, related, mute)

    val APPLIED = listOf(
        AppliedRow(featureId = "hide-sim-id", state = AppliedState.APPLIED, sinceMs = fx.at(8, 0), readbackMs = fx.at(8, 0)),
    )

    /** Seven days of hourly counts and a usual band, for SIM 1. */
    fun baseline(learning: Boolean = false): IdentityRateBaseline {
        val bands = (0..23).map { HourBand(it, NormalBand(low = 0.0, high = if (it in 8..20) 2.0 else 1.0)) }
        val firstDay = fx.TODAY.minusDays(6).atStartOfDay(ZONE).toInstant().toEpochMilli()
        val observed = (0 until 6 * 24 + 12).map { hour ->
            HourCount(firstDay + hour * 3_600_000L, if (hour % 11 == 0) 3 else (hour % 3) / 2)
        }
        return IdentityRateBaseline(
            sim = fx.SIM_1,
            normal = if (learning) emptyList() else bands,
            observed = if (learning) emptyList() else observed,
            learningDays = if (learning) 2 else 7,
            learning = learning,
        )
    }

    fun model(
        detail: CheckDetail = detail(),
        incidents: List<Incident> = emptyList(),
        applied: List<AppliedRow> = APPLIED,
        rates: Boolean = false,
        learning: Boolean = false,
        canMute: Boolean = true,
    ): CheckModel = CheckRules.model(
        detail = detail,
        incidents = incidents,
        applied = applied,
        titles = emptyMap(),
        rates = if (rates) listOf(CheckRules.rate(1, baseline(), fx.NOW_MS, ZONE)) else emptyList(),
        learning = if (learning) listOf(dev.nightjar.mast.ui.status.check.vm.RateLearning(1, 2)) else emptyList(),
        canMute = canMute,
    )
}
