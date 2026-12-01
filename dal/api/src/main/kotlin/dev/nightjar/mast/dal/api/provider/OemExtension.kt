package dev.nightjar.mast.dal.api.provider

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.model.DeviceProfileView
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.plugin.Plugin
import kotlinx.coroutines.flow.Flow
import nightjar.contract.v1.NormalizedEvent

/**
 * Extra observations and actions that only one device family supplies.
 *
 * It serves the device-family capabilities. Each extension is contributed through a Hilt
 * `@IntoSet` binding of this interface and is active only when [matches] is true.
 *
 * @since apiLevel 1
 */
public interface OemExtension : Plugin {
    /** The device family name as a value for logs and the capability report. */
    public val vendor: String

    /** True when this extension supports the device of [profile]. */
    public fun matches(profile: DeviceProfileView): Boolean

    /** Probes which device-family capabilities are available now. */
    public suspend fun probe(ctx: ProbeContext): Map<CapabilityId, Availability>

    /** The normalized events from the device-family sources. Detectors read them like other events. */
    public fun events(): Flow<NormalizedEvent>

    /**
     * The protective actions of this extension. Each element is an action plug-in of the core
     * API. The device layer API does not depend on the core API, so the element type is [Plugin].
     * The action registry keeps only elements that are action plug-ins.
     */
    public fun actions(): List<Plugin>

    /** The identifiers of the UI contributions of this extension. The UI part is bound separately. */
    public fun uiContributionIds(): Set<String>
}
