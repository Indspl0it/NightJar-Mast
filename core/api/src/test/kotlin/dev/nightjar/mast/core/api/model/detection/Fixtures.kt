package dev.nightjar.mast.core.api.model.detection

import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.NetType
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.SecurityState

// Synthetic values only: test network 001-01, no real cell or subscriber.
// 2026-01-01T00:00:00Z.
internal const val TEST_EPOCH_MS: Long = 1_767_225_600_000L

internal val TEST_PLMN = Plmn(mcc = "001", mnc = "01")

internal val TEST_CELL = CellKey(
    net_type = NetType.NET_TYPE_LTE,
    mcc = "001",
    mnc = "01",
    tac_or_lac = 1,
    cell_id = 256L,
    pci = 1,
    arfcn = 1300,
    band = "B3",
)

internal fun testFinding(
    sim: SimSlot = SimSlot(0),
    rawSeverity: RawSeverity = RawSeverity.HIGH,
    tsElapsedNs: Long = 1_000L,
): Finding = Finding(
    analyzerId = "null_cipher",
    analyzerVersion = 1,
    sim = sim,
    rawSeverity = rawSeverity,
    signalClass = defaultSignalClass(rawSeverity),
    incidentType = IncidentType.ENCRYPTION_OFF,
    reason = "reason_null_cipher",
    signalKey = "null_cipher",
    phenomenon = "ciphering_off",
    tags = listOf("encryption"),
    clusterKey = "lte:001-01:1",
    evidenceSeqs = listOf(10L, 11L),
    gatesEvaluated = listOf(
        GateResult(
            GateId.ATTACH_WINDOW,
            fired = false,
            explanationKey = "gate_attach_window",
            evidence = emptyMap(),
        ),
        GateResult(
            GateId.TWO_G_NORMAL_HERE,
            fired = true,
            explanationKey = "gate_two_g_normal_here",
            evidence = mapOf("reason" to "days_used", "days_seen" to "4"),
        ),
    ),
    rateBased = false,
    confidence = Confidence.CONFIDENCE_HIGH,
    cellKey = TEST_CELL,
    tsElapsedNs = tsElapsedNs,
    tsEpochMs = TEST_EPOCH_MS,
)

internal fun testSimContext(otherSim: SimContextSummary? = null): SimContext = SimContext(
    sim = SimSlot(0),
    homePlmn = TEST_PLMN,
    servingPlmn = TEST_PLMN,
    netType = NetType.NET_TYPE_LTE,
    cellKey = TEST_CELL,
    tac = 1L,
    arfcn = 1300,
    band = "B3",
    rsrpDbm = -95,
    sinrDb = 12.5,
    roaming = false,
    countryMcc = "001",
    twoGPresence = TwoGPresence.NOT_LEARNED,
    securityState = SecurityState.SECURITY_STATE_AS_SECURE,
    algorithms = NegotiatedAlgorithms(CipherAlg.CIPHER_ALG_EEA2, IntegrityAlg.INTEGRITY_ALG_EIA2),
    registrationState = RegistrationState.State.STATE_REGISTERED_HOME,
    lastReject = LastReject(
        cause = 15,
        isProtected = false,
        procedure = RejectReceived.Procedure.PROCEDURE_TAU,
        tsElapsedNs = 500L,
    ),
    disconnectionHistory = DisconnectionHistory(
        lastLongDisconnectEndNs = null,
        lastLongDisconnectDurationNs = null,
        disconnectsLastHour = 0,
    ),
    familiarity = Familiarity(cellDaysSeen = 4, familiarArea = true, familiarWifiInRange = false),
    otherSim = otherSim,
)
