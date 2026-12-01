package dev.nightjar.mast.app.wiring.health

import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.DiagPresence
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.PipelineHealth

/**
 * Turns the bridge availability into two health reports: the root bridge, and the modem data
 * that comes through it.
 *
 * Unknown stays unknown: a state that the monitor does not know yet, or a DIAG presence that no
 * probe confirmed, never reads live.
 */
object BridgeHealthSources {
    /** The component of the root bridge. */
    const val BRIDGE: String = "bridge"

    /** The component of the modem data stream. */
    const val MODEM_DATA: String = "modem_data"

    const val REASON_BRIDGE_UNKNOWN: String = "health_source_bridge_unknown"
    const val REASON_BRIDGE_NO_ROOT: String = "health_source_bridge_no_root"
    const val REASON_BRIDGE_CONNECTING: String = "health_source_bridge_connecting"
    const val REASON_BRIDGE_DOWN: String = "health_source_bridge_down"
    const val REASON_BRIDGE_REFUSED: String = "health_source_bridge_refused"
    const val REASON_BRIDGE_STOPPED: String = "health_source_bridge_stopped"
    const val REASON_MODEM_UNKNOWN: String = "health_source_modem_unknown"
    const val REASON_MODEM_NO_DIAG: String = "health_source_modem_no_diag"
    const val REASON_MODEM_OFF: String = "health_source_modem_off"

    /** The health of the root bridge in [availability]. */
    fun bridge(availability: BridgeAvailability): PipelineHealth = when (availability.state) {
        BridgeAvailabilityState.UP, BridgeAvailabilityState.NO_DIAG -> PipelineHealth(SourceState.LIVE)
        BridgeAvailabilityState.UNKNOWN -> PipelineHealth(SourceState.UNKNOWN, REASON_BRIDGE_UNKNOWN)
        BridgeAvailabilityState.NO_ROOT -> PipelineHealth(SourceState.NOT_AVAILABLE, REASON_BRIDGE_NO_ROOT)
        BridgeAvailabilityState.CONNECTING -> PipelineHealth(SourceState.OFF, REASON_BRIDGE_CONNECTING)
        BridgeAvailabilityState.DOWN -> PipelineHealth(SourceState.OFF, REASON_BRIDGE_DOWN)
        BridgeAvailabilityState.REFUSED -> PipelineHealth(SourceState.OFF, REASON_BRIDGE_REFUSED)
        BridgeAvailabilityState.STOPPED -> PipelineHealth(SourceState.OFF, REASON_BRIDGE_STOPPED)
    }

    /**
     * The health of the modem data in [availability]. It is live when the bridge is up and the DIAG
     * service is not proven absent: a probe that has no answer yet is not a fault, and the first
     * decoder frames show that the data flows. It is not available only when the probe proved that
     * the service is absent.
     */
    fun modemData(availability: BridgeAvailability): PipelineHealth = when (availability.state) {
        BridgeAvailabilityState.UP -> when (availability.diag) {
            DiagPresence.PRESENT -> PipelineHealth(SourceState.LIVE)
            DiagPresence.ABSENT -> PipelineHealth(SourceState.NOT_AVAILABLE, REASON_MODEM_NO_DIAG)
            DiagPresence.UNKNOWN -> PipelineHealth(SourceState.UNKNOWN, REASON_MODEM_UNKNOWN)
            DiagPresence.NO_ANSWER -> PipelineHealth(SourceState.LIVE)
        }
        BridgeAvailabilityState.NO_DIAG -> PipelineHealth(SourceState.NOT_AVAILABLE, REASON_MODEM_NO_DIAG)
        BridgeAvailabilityState.NO_ROOT -> PipelineHealth(SourceState.NOT_AVAILABLE, REASON_BRIDGE_NO_ROOT)
        BridgeAvailabilityState.UNKNOWN -> PipelineHealth(SourceState.UNKNOWN, REASON_MODEM_UNKNOWN)
        BridgeAvailabilityState.CONNECTING,
        BridgeAvailabilityState.DOWN,
        BridgeAvailabilityState.REFUSED,
        BridgeAvailabilityState.STOPPED,
        -> PipelineHealth(SourceState.OFF, REASON_MODEM_OFF)
    }

    /** Reports both components of [availability] to [registry]. */
    fun report(registry: HealthRegistry, availability: BridgeAvailability) {
        registry.report(BRIDGE, bridge(availability))
        registry.report(MODEM_DATA, modemData(availability))
    }
}
