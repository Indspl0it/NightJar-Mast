package dev.nightjar.mast.dal.api.plugin

import dev.nightjar.mast.dal.api.capability.CapabilityId

/**
 * The base of every plug-in: providers, analyzers, actions, triggers and UI contributions.
 *
 * It lives in the device layer API, because providers extend it. The core API gets it through
 * its dependency on the device layer API. The device layer API never depends on the core API.
 *
 * A module contributes a plug-in through a Hilt `@IntoSet` binding of its interface type.
 * No plug-in is added to a central list.
 *
 * @since apiLevel 1
 */
public interface Plugin {
    /** The identity, version, supported API levels and capabilities of this plug-in. */
    public val meta: PluginMeta
}

/**
 * The registration data of a plug-in.
 *
 * @property id A stable, descriptive name for the plug-in, for example `block_2g`.
 * @property version The plug-in version. A higher value is a newer plug-in.
 * @property apiLevels The core API levels that the plug-in supports. The registry refuses the
 *   plug-in when this range does not contain [CORE_API_LEVEL].
 * @property requires The capabilities that must be available before the plug-in can run.
 * @property provides The capabilities that the plug-in supplies when it runs.
 * @since apiLevel 1
 */
public data class PluginMeta(
    public val id: String,
    public val version: Int,
    public val apiLevels: IntRange,
    public val requires: Set<CapabilityId>,
    public val provides: Set<CapabilityId>,
)
