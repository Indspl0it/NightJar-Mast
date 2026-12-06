package dev.nightjar.mast.detection.runtime.exec

import dev.nightjar.mast.core.api.analyzer.descriptor.EventTypeNames
import dev.nightjar.mast.core.api.event.EventType
import nightjar.contract.v1.NormalizedEvent

/**
 * Marks a Kotlin analyzer that makes findings from device-wide events of the types in
 * [DeviceEventRouting.STATE_FAN_OUT_TYPES] (for example a modem restart). Such an analyzer gets the
 * event on the reporting SIM lane only, the open lane with the lowest SIM index, so a finding does
 * not repeat for each SIM. An analyzer without this mark only keeps state from the event (it clears
 * a history, or it keeps quiet after a restart) and gets the event on every open SIM lane.
 */
interface DeviceEventReporter

/**
 * Decides which SIM lanes get a device-wide event (SIM index -1). The device lane always gets it.
 *
 * - A context event (enforcement, network type, SIM, radio power, registration, monitoring gap)
 *   reaches every open SIM lane. Each lane keeps a machine state per SIM, and each one needs the
 *   change of the phone state.
 * - A state fan-out event ([STATE_FAN_OUT_TYPES], now the modem restart) reaches every open SIM
 *   lane too, because an analyzer on any SIM lane must see it to clear its history or to keep
 *   quiet. The lane with the lowest SIM index is the reporting lane: it gives the event to every
 *   analyzer. Every other lane gives it only to the analyzers that are not a [DeviceEventReporter],
 *   see [isStateOnlyCopy]. So one event makes one set of findings, and no SIM lane misses it.
 * - A phone position and the network time ([EVERY_SIM_TYPES]) reach every open SIM lane in full, so
 *   each SIM compares them with its own cells.
 * - Any other device-wide event reaches one SIM lane only: the open lane with the lowest SIM index.
 *   A Kotlin analyzer needs a SIM context, so it cannot run on the device lane. Giving the event
 *   to every SIM lane made each such analyzer report the same event once for each SIM.
 * - With no open SIM lane, nobody gets it but the device lane. A lane that opens later did not see
 *   the earlier events.
 * - An event of a type that this app version does not know goes to no SIM lane. The device lane
 *   counts it.
 */
object DeviceEventRouting {
    /**
     * The device-wide event types that every open SIM lane gets as state, and that only the
     * reporting lane gives to a [DeviceEventReporter]. They are not context types: the descriptor
     * `min_confidence` still filters them.
     */
    val STATE_FAN_OUT_TYPES: Set<String> = setOf(
        EventTypeNames.nameOf(EventType.MODEM_CRASH),
    )

    /**
     * The device-wide event types that every open SIM lane gets in full. A phone position and the
     * network time hold for every SIM, and each SIM lane compares them with the cells of its own SIM
     * (location mismatch, short-lived cell, clock jump). A finding names the SIM of its own lane, so
     * one event makes one finding for each SIM it applies to. These types are not context types: the
     * descriptor `min_confidence` still filters them.
     */
    val EVERY_SIM_TYPES: Set<String> = setOf(
        EventTypeNames.nameOf(EventType.POSITION_OBSERVED),
        EventTypeNames.nameOf(EventType.NETWORK_TIME_OBSERVED),
    )

    /**
     * The SIM lanes, in SIM order, that get the device-wide [event]. The live scheduler and the
     * replay engine both use it, so a replay routes as the live app does.
     */
    fun simLanesFor(event: NormalizedEvent, openSimLanes: List<Int>): List<Int> =
        simLanesFor(typeNameOf(event), openSimLanes)

    /** The SIM lanes, in SIM order, that get a device-wide event of type [typeName]. */
    fun simLanesFor(typeName: String?, openSimLanes: List<Int>): List<Int> {
        if (typeName == null || openSimLanes.isEmpty()) return emptyList()
        return if (typeName in CONTEXT_EVENT_TYPES || typeName in STATE_FAN_OUT_TYPES || typeName in EVERY_SIM_TYPES) {
            openSimLanes
        } else {
            listOf(openSimLanes.min())
        }
    }

    /**
     * True when [simLane] gets the device-wide event of type [typeName] as a state-only copy: the
     * type is a state fan-out type and [simLane] is not the reporting lane (the lowest open SIM
     * lane). A [DeviceEventReporter] skips such a copy.
     */
    fun isStateOnlyCopy(typeName: String?, simLane: Int, openSimLanes: List<Int>): Boolean =
        typeName != null && typeName in STATE_FAN_OUT_TYPES &&
            openSimLanes.isNotEmpty() && simLane != openSimLanes.min()

    /** The event of [event] as a type name, or null when this app version does not know the type. */
    fun typeNameOf(event: NormalizedEvent): String? = EventType.of(event)?.let(EventTypeNames::nameOf)
}
