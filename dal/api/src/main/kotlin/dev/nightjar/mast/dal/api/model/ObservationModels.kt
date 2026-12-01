package dev.nightjar.mast.dal.api.model

import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The input of a capability probe.
 *
 * @property installLevel The install level that is active now.
 * @property sims The SIM slots to probe. Device-wide capabilities are probed in all cases.
 * @property profile The matched device profile, or null when no profile matches this device.
 * @property timeout The maximum time for the full probe. A probe that does not finish in time
 *   reports the remaining capabilities as unverified.
 * @since apiLevel 1
 */
public data class ProbeContext(
    public val installLevel: InstallLevel,
    public val sims: List<SimSlot>,
    public val profile: DeviceProfileView?,
    public val timeout: Duration = 10.seconds,
)

/**
 * The settings that start an observation provider.
 *
 * @property maskSet The named set of modem log masks to apply.
 * @property streams The observation capabilities to stream. An empty set means all available.
 * @property sims The SIM slots to observe. An empty set means all slots.
 * @property fromSeq The first source sequence number to deliver after a restart, or null to start
 *   with the next new event.
 * @since apiLevel 1
 */
public data class ObservationConfig(
    public val maskSet: MaskSet,
    public val streams: Set<CapabilityId> = emptySet(),
    public val sims: Set<SimSlot> = emptySet(),
    public val fromSeq: Long? = null,
)

/**
 * The name of a set of modem log masks. The device profile defines the masks in each set.
 *
 * @property name A lower-case name of letters, digits and underscores.
 * @since apiLevel 1
 */
@JvmInline
public value class MaskSet(public val name: String) {
    init {
        require(name.isNotEmpty() && name.all { it in 'a'..'z' || it in '0'..'9' || it == '_' }) {
            "A mask set name must use only a-z, 0-9 and _: $name"
        }
    }

    public companion object {
        /** The masks for continuous detection. */
        public val BASELINE: MaskSet = MaskSet("baseline")

        /** More masks for a short period after a possible incident. */
        public val EXTENDED: MaskSet = MaskSet("extended")

        /** The masks for a full capture window that the user starts. */
        public val CAPTURE: MaskSet = MaskSet("capture")
    }
}

/**
 * The health of an observation provider.
 *
 * @property state The run state of the provider.
 * @property eventsDelivered The number of events delivered since the last start.
 * @property eventsDropped The number of events dropped since the last start.
 * @property lastEventWallMs The wall-clock time of the last delivered event, or null when no event
 *   was delivered since the last start.
 * @property reasonKey A string resource key that tells why the provider is degraded or failed, or
 *   null when the provider runs normally.
 * @since apiLevel 1
 */
public data class ProviderHealth(
    public val state: State,
    public val eventsDelivered: Long = 0,
    public val eventsDropped: Long = 0,
    public val lastEventWallMs: Long? = null,
    public val reasonKey: String? = null,
) {
    /**
     * The run state of an observation provider.
     *
     * @since apiLevel 1
     */
    public enum class State {
        /** The provider is not started. */
        STOPPED,

        /** The provider is starting. */
        STARTING,

        /** The provider delivers events. */
        RUNNING,

        /** The provider delivers some events, but a part of its sources does not work. */
        DEGRADED,

        /** The provider does not deliver events. */
        FAILED,
    }

    public companion object {
        /** The health of a provider that is not started. */
        public val STOPPED: ProviderHealth = ProviderHealth(State.STOPPED)
    }
}

/**
 * The fields of the matched device profile that plug-ins can read.
 *
 * @property profileId The identifier of the device profile.
 * @property manufacturer The device manufacturer as the system reports it.
 * @property model The device model as the system reports it.
 * @property device The device code name as the system reports it.
 * @property sdkInt The Android SDK level of the device.
 * @since apiLevel 1
 */
public data class DeviceProfileView(
    public val profileId: String,
    public val manufacturer: String,
    public val model: String,
    public val device: String,
    public val sdkInt: Int,
)
