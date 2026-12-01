package dev.nightjar.mast.app.wiring.capability2

import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.core.api.service.detection.FeatureAvailability
import dev.nightjar.mast.core.api.service.detection.RefusedPlugin
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.model.DeviceProfileView
import dev.nightjar.mast.dal.registry.capability.InstallState
import dev.nightjar.mast.dal.registry.capability.MergeInputs
import dev.nightjar.mast.dal.registry.capability.MergeReasons
import dev.nightjar.mast.dal.registry.capability.MergedAvailability
import dev.nightjar.mast.dal.registry.capability.PluginRejected
import dev.nightjar.mast.dal.registry.capability.ProfileInput
import dev.nightjar.mast.dal.registry.resolve.ResolveReasons
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry as MergedRegistry

/**
 * The capability registry of the app interface, read from the merged registry of the data layer.
 *
 * It only reads: it never changes the merged registry. Unknown stays unknown:
 * - [resolve] gives [FeatureAvailability.Unknown] while the merged registry has had no input yet;
 * - a capability that the map does not hold blocks a requirement, it never counts as available;
 * - [tier] stays null: no probe service gives a tier to the app yet;
 * - [installLevels] is empty while the install level is not known;
 * - [profile] is null while no device profile matched.
 *
 * [installLevels] and [profile] are read from the merged inputs each time the merged map or the
 * merge report changes. An input change that changes neither shows at the next change.
 *
 * @param merged the merged registry.
 * @param scope the scope that keeps the derived state flows up to date.
 * @param wallMs the wall clock, for the time when a refused plug-in was first seen.
 * @param device the facts of this phone for a matched profile (maker, model, device, SDK level).
 */
class CoreCapabilityRegistry(
    private val merged: MergedRegistry,
    scope: CoroutineScope,
    private val wallMs: () -> Long,
    private val device: (profileId: String) -> DeviceProfileView,
) : CapabilityRegistry {

    private val lock = Any()

    // Guarded by lock: the first time each refused plug-in was seen, by plug-in ID.
    private val refusedSince = LinkedHashMap<String, Long>()

    override val availability: StateFlow<Map<CapabilityId, Availability>> = merged.availability
        .map(::plain)
        .stateIn(scope, SharingStarted.Eagerly, plain(merged.availability.value))

    private val tierState = MutableStateFlow<Tier?>(null)

    override val tier: StateFlow<Tier?> = tierState.asStateFlow()

    override val installLevels: StateFlow<Set<InstallLevel>> =
        combine(merged.availability, merged.report) { _, _ -> levels(merged.inputs.install) }
            .stateIn(scope, SharingStarted.Eagerly, levels(merged.inputs.install))

    override val refusedPlugins: StateFlow<List<RefusedPlugin>> = merged.report
        .map { refused(it.rejectedPlugins) }
        .stateIn(scope, SharingStarted.Eagerly, refused(merged.report.value.rejectedPlugins))

    override val profile: StateFlow<DeviceProfileView?> =
        combine(merged.availability, merged.report) { _, _ -> profileOf(merged.inputs.profile) }
            .stateIn(scope, SharingStarted.Eagerly, profileOf(merged.inputs.profile))

    override fun availabilityOf(id: CapabilityId): Availability? = merged[id]?.availability

    override fun resolve(requirement: CapabilityRequirement): FeatureAvailability =
        resolve(requirement, merged.availability.value, merged.inputs == MergeInputs.EMPTY)

    private fun refused(rejected: List<PluginRejected>): List<RefusedPlugin> = synchronized(lock) {
        val now = wallMs().coerceAtLeast(0L)
        val ids = rejected.map { it.id.take(RefusedPlugin.MAX_ID_LENGTH) }.filter { it.isNotBlank() }.distinct()
        for (id in ids) refusedSince.putIfAbsent(id, now)
        refusedSince.keys.retainAll(ids.toSet())
        refusedSince.entries
            .map { (id, since) -> RefusedPlugin(id, REASON_PLUGIN_API_LEVEL, since) }
            .takeLast(CapabilityRegistry.MAX_REFUSED_PLUGINS)
    }

    private fun profileOf(input: ProfileInput?): DeviceProfileView? = input?.let { device(it.profileId) }

    companion object {
        /** The reason of a plug-in that the core refused for its API level. */
        const val REASON_PLUGIN_API_LEVEL: String = "cap_reason_plugin_api_level"

        /** [merged] without the merge details. */
        fun plain(merged: Map<CapabilityId, MergedAvailability>): Map<CapabilityId, Availability> =
            merged.mapValues { (_, value) -> value.availability }

        /**
         * The install levels present for [install]: each level up to the installed one (L1 is
         * root with the bridge, L2 adds the boot module, L3 adds the LSPosed module). Empty when
         * the level is not known.
         */
        fun levels(install: InstallState): Set<InstallLevel> {
            val level = install.level ?: return emptySet()
            return InstallLevel.entries.filter { it <= level }.toSet()
        }

        /**
         * Resolves [requirement] against [map]. [nothingKnown] gives [FeatureAvailability.Unknown].
         * Each capability of `all`, in order, must work (available or degraded). When `any` is not
         * empty, one of its capabilities must work; if none does, the first one blocks. A
         * capability that [map] does not hold blocks with "not provided".
         */
        fun resolve(
            requirement: CapabilityRequirement,
            map: Map<CapabilityId, MergedAvailability>,
            nothingKnown: Boolean,
        ): FeatureAvailability {
            if (nothingKnown) return FeatureAvailability.Unknown
            for (id in requirement.all) {
                val entry = map[id]
                if (entry == null || !entry.isUsable) return blockedBy(id, entry)
            }
            if (requirement.any.isNotEmpty() && requirement.any.none { map[it]?.isUsable == true }) {
                val first = requirement.any.first()
                return blockedBy(first, map[first])
            }
            val degraded = requirement.ids.filter { map[it]?.status == AvailabilityStatus.DEGRADED }.toSet()
            return FeatureAvailability.Available(degraded)
        }

        private fun blockedBy(id: CapabilityId, entry: MergedAvailability?): FeatureAvailability.Unavailable {
            if (entry == null) {
                return FeatureAvailability.Unavailable(
                    blockedBy = id,
                    status = AvailabilityStatus.UNAVAILABLE,
                    reasonKey = MergeReasons.NOT_PROVIDED,
                    requiredLevel = null,
                )
            }
            val state = entry.availability
            return FeatureAvailability.Unavailable(
                blockedBy = id,
                status = state.status,
                reasonKey = ResolveReasons.displayable(state.reasonKey, state.status, state.requiredLevel),
                requiredLevel = state.requiredLevel,
            )
        }
    }
}
