package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.NetType

// Synthetic values only: test network 001-01, no real cell or subscriber.

internal val SIM0 = SimSlot(0)
internal val SIM1 = SimSlot(1)
internal const val TEST_CELL_KEY = "lte:001-01:1:256"

/** 2026-11-21 14:02 UTC, the attack time of the synthetic day. */
internal const val ATTACK_MS = 1_795_269_720_000L

internal fun testTower(
    cellKey: String = TEST_CELL_KEY,
    placeName: String? = "Home",
    state: TowerState? = TowerState.KNOWN,
): TowerRef = TowerRef(
    cellKey = cellKey,
    netType = NetType.NET_TYPE_LTE,
    placeName = placeName,
    state = state,
)

internal fun testSimStatus(sim: SimSlot = SIM0): SimStatus = SimStatus(
    sim = sim,
    subId = 1,
    carrierName = "Test carrier",
    netType = NetType.NET_TYPE_NR_SA,
    encrypted = true,
    inService = true,
)

internal fun testIncident(
    id: Long = 1,
    verdict: Verdict = Verdict.LIKELY_ATTACK,
    open: Boolean = true,
): Incident = Incident(
    id = IncidentId(id),
    type = IncidentType.ENCRYPTION_OFF,
    verdict = verdict,
    verdictBeforeGates = verdict,
    sims = setOf(SIM0),
    cells = emptyList(),
    startNs = 1_000L,
    endNs = 2_000L,
    startEpochMs = ATTACK_MS,
    endEpochMs = ATTACK_MS + 180_000,
    open = open,
    foldCount = 1,
    signals = emptyList(),
    gatesApplied = emptySet(),
    actionsTaken = emptyList(),
    userVerdict = UserVerdict.NONE,
    reviewed = false,
)
