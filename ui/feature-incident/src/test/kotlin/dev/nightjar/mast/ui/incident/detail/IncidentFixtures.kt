package dev.nightjar.mast.ui.incident.detail

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.incident.detail.vm.IncidentClock
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import java.time.ZoneId
import java.time.ZoneOffset

/** Synthetic incidents for the incident screen tests. Test network 001-01 only. */
object IncidentFixtures {
    /** Saturday 2026-11-21 14:02 UTC. */
    const val START_MS: Long = 1_795_269_720_000L

    val clock: IncidentClock = object : IncidentClock {
        override fun nowMillis(): Long = START_MS + 3_600_000L

        override fun zone(): ZoneId = ZoneOffset.UTC
    }

    val cell: CellKey =
        CellKey(net_type = NetType.NET_TYPE_GSM, mcc = "001", mnc = "01", tac_or_lac = 1234, cell_id = 5678)

    fun finding(
        reason: String,
        confidence: Confidence,
        atMs: Long,
        seq: Long = 1,
        type: IncidentType = IncidentType.FORCED_2G,
        signalClass: SignalClass = SignalClass.STRONG,
    ) = Finding(
        analyzerId = "forced_2g",
        analyzerVersion = 1,
        sim = SimSlot(0),
        rawSeverity = RawSeverity.HIGH,
        signalClass = signalClass,
        incidentType = type,
        reason = reason,
        signalKey = "key",
        phenomenon = "downgrade",
        tags = emptyList(),
        clusterKey = "cluster",
        evidenceSeqs = listOf(seq),
        gatesEvaluated = emptyList(),
        rateBased = false,
        confidence = confidence,
        cellKey = cell,
        tsElapsedNs = 0L,
        tsEpochMs = atMs,
    )

    fun incident(
        id: Long = 1,
        type: IncidentType = IncidentType.FORCED_2G,
        verdict: Verdict = Verdict.LIKELY_ATTACK,
        userVerdict: UserVerdict = UserVerdict.NONE,
        reviewed: Boolean = false,
        signals: List<Finding> = listOf(
            finding("cipher_off", Confidence.CONFIDENCE_MEDIUM, START_MS + 120_000L, seq = 3, signalClass = SignalClass.MEDIUM),
            finding("forced to 2G", Confidence.CONFIDENCE_HIGH, START_MS, seq = 1, signalClass = SignalClass.STRONG),
            finding("new_tower", Confidence.CONFIDENCE_LOW, START_MS + 60_000L, seq = 2, signalClass = SignalClass.WEAK),
            finding(
                "no_neighbours",
                Confidence.CONFIDENCE_LOW,
                START_MS + 180_000L,
                seq = 4,
                signalClass = SignalClass.CORROBORATION,
            ),
        ),
    ) = Incident(
        id = IncidentId(id),
        type = type,
        verdict = verdict,
        verdictBeforeGates = verdict,
        sims = setOf(SimSlot(0)),
        cells = listOf(cell),
        startNs = 0L,
        endNs = 1L,
        startEpochMs = START_MS,
        endEpochMs = START_MS + 180_000L,
        open = false,
        foldCount = 1,
        signals = signals,
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = userVerdict,
        reviewed = reviewed,
    )
}
