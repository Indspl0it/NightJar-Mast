package dev.nightjar.mast.backend.aosp.inputs

import dev.nightjar.mast.backend.aosp.nfw.EventStamper
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import nightjar.contract.v1.ForwardingState
import nightjar.contract.v1.ImsStatus
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RadioPowerChanged
import nightjar.contract.v1.ThroughputObserved

/**
 * The detector inputs that the Android framework gives without hooks, and the pure mappings from
 * framework values to events. The Android reads are in [AndroidFrameworkInputs]; this object holds
 * no Android call, so unit tests cover every mapping.
 */
internal object FrameworkInputs {
    val RADIO_POWER: CapabilityId = CapabilityId("obs.radio.power")
    val NETWORK_NAME: CapabilityId = CapabilityId("obs.netname")
    val ESIM_PROFILES: CapabilityId = CapabilityId("obs.esim.profiles")
    val FORWARDING: CapabilityId = CapabilityId("obs.ss.forwarding_query")
    val IMS_REGISTRATION: CapabilityId = CapabilityId("obs.ims.registration")
    val THROUGHPUT: CapabilityId = CapabilityId("obs.throughput")
    val PACKAGE_PERMISSIONS: CapabilityId = CapabilityId("obs.fw.package_permissions")
    val IKE: CapabilityId = CapabilityId("obs.ims.ike")

    /** Values of `ImsRegistrationAttributes.getRegistrationTechnology()`. */
    const val IMS_TECH_NONE: Int = -1
    const val IMS_TECH_LTE: Int = 0
    const val IMS_TECH_IWLAN: Int = 1
    const val IMS_TECH_CROSS_SIM: Int = 2
    const val IMS_TECH_NR: Int = 3

    private const val DEVICE_SIM: Int = -1
    private const val BITS_PER_BYTE: Long = 8L
    private const val NANOS_PER_MILLI: Long = 1_000_000L

    /** The availability of [id] with [status] from a check that ran now. */
    fun probed(id: CapabilityId, status: AvailabilityStatus): Availability = Availability(
        status = status,
        reasonKey = CapabilityCatalog.descriptionKeyFor(id),
        requiredLevel = null,
        confidence = AvailabilityConfidence.PROBED,
    )

    /** Airplane mode on means the radio is off. The cause is not known to the framework read. */
    fun radioPowerEvent(stamper: EventStamper, airplaneMode: Boolean): NormalizedEvent =
        stamper.envelope(DEVICE_SIM).copy(
            radio_power_changed = RadioPowerChanged(
                airplane_mode = airplaneMode,
                radio_on = !airplaneMode,
                cause = RadioPowerChanged.Cause.CAUSE_UNSPECIFIED,
            ),
        )

    /**
     * The framework reports only the call forwarding indicator of the network: unconditional
     * forwarding on or off. It does not query the other services or the target number.
     *
     * [userInitiated] is true while the screen is on and the user can use the phone: a change then
     * most likely comes from the dialer or the settings, and the event says so with the user
     * trigger. Otherwise the trigger is unknown.
     */
    fun forwardingEvent(stamper: EventStamper, slot: Int, active: Boolean, userInitiated: Boolean = false): NormalizedEvent =
        stamper.envelope(slot).copy(
            forwarding_state = ForwardingState(
                service = ForwardingState.Service.SERVICE_CFU,
                active = active,
                path = ForwardingState.Path.PATH_UNSPECIFIED,
                result = ForwardingState.Result.RESULT_OK,
                trigger = if (userInitiated) ForwardingState.Trigger.TRIGGER_USER else ForwardingState.Trigger.TRIGGER_UNSPECIFIED,
            ),
        )

    fun imsTech(registrationTechnology: Int): ImsStatus.Tech = when (registrationTechnology) {
        IMS_TECH_LTE -> ImsStatus.Tech.TECH_LTE
        IMS_TECH_NR -> ImsStatus.Tech.TECH_NR
        IMS_TECH_IWLAN -> ImsStatus.Tech.TECH_IWLAN
        IMS_TECH_NONE -> ImsStatus.Tech.TECH_NONE
        // Cross-SIM calling uses the data of the other SIM; no access technology of this SIM.
        IMS_TECH_CROSS_SIM -> ImsStatus.Tech.TECH_UNSPECIFIED
        else -> ImsStatus.Tech.TECH_UNSPECIFIED
    }

    /** IMS registration of one SIM. The Wi-Fi network is not read here, so it is never trusted. */
    fun imsEvent(stamper: EventStamper, slot: Int, registered: Boolean, registrationTechnology: Int): NormalizedEvent =
        stamper.envelope(slot).copy(
            ims_status = ImsStatus(
                registered = registered,
                tech = if (registered) imsTech(registrationTechnology) else ImsStatus.Tech.TECH_NONE,
            ),
        )

    /**
     * Turns the mobile byte counters into throughput events, one per window with traffic. A
     * counter that goes back (a reset) or a window of zero length gives no event.
     */
    class ThroughputMeter {
        private var last: Sample? = null

        private data class Sample(val rxBytes: Long, val txBytes: Long, val elapsedNs: Long)

        /** Returns the throughput since the last sample, or null when there was no traffic. */
        fun sample(rxBytes: Long, txBytes: Long, elapsedNs: Long): ThroughputObserved? {
            val previous = last
            last = Sample(rxBytes, txBytes, elapsedNs)
            if (previous == null || rxBytes < 0 || txBytes < 0) return null
            val rx = rxBytes - previous.rxBytes
            val tx = txBytes - previous.txBytes
            val windowMs = (elapsedNs - previous.elapsedNs) / NANOS_PER_MILLI
            if (rx < 0 || tx < 0 || windowMs <= 0 || (rx == 0L && tx == 0L)) return null
            return ThroughputObserved(
                dl_kbps = kbps(rx, windowMs),
                ul_kbps = kbps(tx, windowMs),
                window_ms = windowMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            )
        }

        /** Bytes over milliseconds to kilobits per second: bytes * 8 / ms. */
        private fun kbps(bytes: Long, windowMs: Long): Int {
            val bits = if (bytes > Long.MAX_VALUE / BITS_PER_BYTE) Long.MAX_VALUE else bytes * BITS_PER_BYTE
            return (bits / windowMs).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }
}
