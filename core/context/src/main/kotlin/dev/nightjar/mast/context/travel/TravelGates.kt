package dev.nightjar.mast.context.travel

import dev.nightjar.mast.context.gates.ExtraGate
import dev.nightjar.mast.context.gates.GateKeys
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * The `arrival` gate: it fires in the arrival window after a flight landing or a long trip.
 *
 * The analyzer descriptors list this gate for the signals that are normal after a landing: the
 * first IMSI identity request, re-attach rejects that were retried with success, and unknown
 * towers. The verdict engine then lowers them one step. It never applies to a null cipher, so a
 * null cipher with a second Strong signal still gives Suspicious.
 *
 * An IMSI identity request that is not the first one in the window does not fire the gate.
 * The evidence holds no position: only the reason, the window and the distance in kilometres.
 */
class ArrivalGate(private val travel: TravelContext) : ExtraGate {
    override val id: GateId = GateId.ARRIVAL

    override fun evaluate(sim: SimSlot, atElapsedNs: Long): GateResult {
        if (!travel.known()) return unknown(id, "no_context")
        val window = travel.arrivalAt(atElapsedNs) ?: return notFired(id)
        if (travel.repeatedIdentityRequestAt(sim, atElapsedNs)) {
            return notFired(id, "reason" to "repeated_identity_request")
        }
        val evidence = buildList {
            add("reason" to window.reason.key)
            add("off_min" to window.offMinutes.toString())
            add("age_min" to ((atElapsedNs - window.openedNs).coerceAtLeast(0L) / TravelTiming.MINUTE_NS).toString())
            window.distanceKm?.let { add("distance_km" to it.toString()) }
        }
        return fired(id, *evidence.toTypedArray())
    }
}

/**
 * The `inflight_maritime` gate: it fires while the SIM is on a network of an aircraft or a ship
 * (mobile country code 901). Familiar-cell, distance and neighbour checks skip such a network, and
 * the status check list says "On-board network".
 */
class OnBoardGate(private val travel: TravelContext) : ExtraGate {
    override val id: GateId = GateId.INFLIGHT_MARITIME

    override fun evaluate(sim: SimSlot, atElapsedNs: Long): GateResult = when (travel.onBoard(sim, atElapsedNs)) {
        null -> unknown(id, "network_unknown")
        true -> fired(id, "mcc" to TravelTiming.ON_BOARD_MCC)
        false -> notFired(id)
    }
}

/** The travel gates over [travel], for the gate checks of the context. */
fun travelGates(travel: TravelContext): List<ExtraGate> = listOf(ArrivalGate(travel), OnBoardGate(travel))

private fun fired(gate: GateId, vararg evidence: Pair<String, String>): GateResult =
    GateResult(gate, fired = true, explanationKey = GateKeys.fired(gate), evidence = mapOf(*evidence))

private fun notFired(gate: GateId, vararg evidence: Pair<String, String>): GateResult =
    GateResult(gate, fired = false, explanationKey = GateKeys.notFired(gate), evidence = mapOf(*evidence))

private fun unknown(gate: GateId, reason: String): GateResult =
    GateResult(gate, fired = false, explanationKey = GateKeys.UNKNOWN, evidence = mapOf("reason" to reason))
